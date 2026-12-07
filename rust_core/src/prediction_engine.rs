use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize, Debug)]
pub struct CyclePrediction {
    pub estimated_length_days: u32,
    pub variance_days: u32,
    pub is_irregular: bool,
}

/// Computes the physiological single-cycle anchor: median of `21..=45` intervals, else `28.5`.
fn compute_anchor(raw_lengths: &[u32]) -> f64 {
    let mut vals: Vec<f64> = raw_lengths
        .iter()
        .copied()
        .filter(|&x| (21..=45).contains(&x))
        .map(|x| x as f64)
        .collect();
    if vals.is_empty() {
        return 28.5;
    }
    vals.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    compute_median(&vals)
}

/// Checks whether a gap `g > 45` matches `k in 2..=6` skipped cycles near `anchor`.
fn match_adherence_gap(gap: u32, anchor: f64) -> Option<(u32, f64)> {
    let mut best: Option<(f64, f64)> = None;
    for k in 2..=6 {
        let per = gap as f64 / k as f64;
        let diff = (per - anchor).abs();
        if diff <= 5.5 && (21.0..=40.0).contains(&per) {
            let is_better = match best {
                None => true,
                Some((_, best_diff)) => diff < best_diff,
            };
            if is_better {
                best = Some((per, diff));
            }
        }
    }
    best.map(|(per, diff)| (per.round() as u32, diff))
}

/// Classifies a gap `> 45` days as a tracking artifact or genuine oligomenorrhea (`46..=90`).
fn classify_long_gap(
    gap: u32,
    anchor: f64,
    has_normal: bool,
    kept: &mut Vec<u32>,
    best_inferred: &mut Option<(u32, f64)>,
) {
    if let Some((inferred, diff)) = match_adherence_gap(gap, anchor) {
        let is_better = match *best_inferred {
            None => true,
            Some((_, best_diff)) => diff < best_diff,
        };
        if !has_normal && is_better {
            *best_inferred = Some((inferred, diff));
        }
    } else if (46..=90).contains(&gap) {
        kept.push(gap);
    }
}

/// Filters out missed-log adherence gaps (*Li & Urteaga, JAMIA 2022*) while keeping genuine
/// normal (`18..=45`) and oligomenorrhea (`46..=90`) intervals intact.
pub fn filter_adherence_gaps(raw_lengths: &[u32]) -> Vec<u32> {
    let anchor = compute_anchor(raw_lengths);
    let has_normal = raw_lengths.iter().any(|&x| (18..=45).contains(&x));
    let mut kept = Vec::with_capacity(raw_lengths.len());
    let mut best_inferred: Option<(u32, f64)> = None;

    for &g in raw_lengths {
        if (18..=45).contains(&g) {
            kept.push(g);
        } else if g > 45 {
            classify_long_gap(g, anchor, has_normal, &mut kept, &mut best_inferred);
        }
    }
    if kept.is_empty() {
        if let Some((inferred, _)) = best_inferred {
            return vec![inferred];
        }
    }
    kept
}

/// Computes the median of a slice of already-sorted floating-point values.
fn compute_median(sorted_values: &[f64]) -> f64 {
    let len = sorted_values.len();
    if len == 0 {
        return 0.0;
    }
    let mid = len / 2;
    if len.is_multiple_of(2) {
        (sorted_values[mid - 1] + sorted_values[mid]) / 2.0
    } else {
        sorted_values[mid]
    }
}

/// Computes an Empirical Bayes Normal-Normal conjugate prediction when fewer than 3 cycles exist.
fn predict_short_history(historical_lengths: &[u32]) -> CyclePrediction {
    const PRIOR_MEAN: f64 = 28.5;
    const PRIOR_VAR: f64 = 10.24;
    const NOISE_VAR: f64 = 6.76;

    let count = historical_lengths.len();
    let n = count as f64;
    let sum: f64 = historical_lengths.iter().map(|&x| x as f64).sum();
    let sample_mean = sum / n;
    let posterior = (PRIOR_VAR * n * sample_mean + NOISE_VAR * PRIOR_MEAN)
        / (PRIOR_VAR * n + NOISE_VAR);
    let estimated = (posterior.round() as u32).clamp(21, 45);
    let max = *historical_lengths.iter().max().unwrap_or(&28);
    let min = *historical_lengths.iter().min().unwrap_or(&28);
    let variance_days = if count == 2 {
        ((max - min) / 2).clamp(1, 7)
    } else {
        1
    };
    CyclePrediction {
        estimated_length_days: estimated,
        variance_days,
        is_irregular: (max - min) > 7,
    }
}

/// Computes the sample median and Median Absolute Deviation (MAD) for cycle lengths.
fn compute_median_and_mad(historical_lengths: &[u32]) -> (f64, f64) {
    let mut sorted: Vec<f64> = historical_lengths.iter().map(|&x| x as f64).collect();
    sorted.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let median = compute_median(&sorted);

    let mut abs_deviations: Vec<f64> = sorted.iter().map(|&x| (x - median).abs()).collect();
    abs_deviations.sort_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal));
    let mad = compute_median(&abs_deviations);
    (median, mad)
}

/// Computes an Exponential Moving Average (EMA) with MAD-based Winsorization bounds.
fn compute_winsorized_ema(historical_lengths: &[u32], median: f64, mad: f64) -> f64 {
    let mad_std_dev = mad * 1.4826;
    let threshold = if mad_std_dev > 2.0 { mad_std_dev * 2.0 } else { 4.0 };
    let lower_bound = (median - threshold).max(15.0);
    let upper_bound = (median + threshold).min(90.0).max(lower_bound);

    let alpha = 0.45;
    let mut ema = (historical_lengths[0] as f64).clamp(lower_bound, upper_bound);
    for &len in historical_lengths.iter().skip(1) {
        let clipped_len = (len as f64).clamp(lower_bound, upper_bound);
        ema = (alpha * clipped_len) + ((1.0 - alpha) * ema);
    }
    ema
}

/// Computes robust EMA + MAD cycle prediction for `>= 3` filtered cycles.
fn predict_long_history(filtered: &[u32]) -> CyclePrediction {
    let n = filtered.len() as f64;
    let mean = filtered.iter().map(|&x| x as f64).sum::<f64>() / n;
    let variance = filtered
        .iter()
        .map(|&x| {
            let diff = (x as f64) - mean;
            diff * diff
        })
        .sum::<f64>()
        / n;
    let std_dev = variance.sqrt();
    let dispersion_index = if mean > 0.0 { variance / mean } else { 0.0 };

    let (median, mad) = compute_median_and_mad(filtered);
    let variance_days = (mad * 1.4826).round().clamp(0.0, 7.0) as u32;
    let is_irregular = variance_days >= 6 || dispersion_index > 1.5 || std_dev > 7.0;
    let ema = compute_winsorized_ema(filtered, median, mad);

    let prediction = if is_irregular {
        (ema * 0.6) + (median * 0.4)
    } else {
        ema
    };

    CyclePrediction {
        estimated_length_days: prediction.round().clamp(15.0, 90.0) as u32,
        variance_days,
        is_irregular,
    }
}

/// Implements a robust statistical engine combining adherence-gap filtering,
/// Empirical Bayes cold-start shrinkage, Winsorized EMA, and MAD dispersion.
pub fn predict_irregular_cycle(historical_lengths: &[u32]) -> CyclePrediction {
    let filtered = filter_adherence_gaps(historical_lengths);
    if filtered.is_empty() {
        return CyclePrediction {
            estimated_length_days: 28,
            variance_days: 0,
            is_irregular: false,
        };
    }

    if filtered.len() < 3 {
        return predict_short_history(&filtered);
    }

    predict_long_history(&filtered)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_empty_slice_returns_28_regular() {
        let pred = predict_irregular_cycle(&[]);
        assert_eq!(pred.estimated_length_days, 28);
        assert_eq!(pred.variance_days, 0);
        assert!(!pred.is_irregular);
    }

    #[test]
    fn test_single_length_clamped_and_regular() {
        let pred = predict_irregular_cycle(&[31]);
        assert_eq!(pred.estimated_length_days, 30);
        assert_eq!(pred.variance_days, 1);
        assert!(!pred.is_irregular);

        let low = predict_irregular_cycle(&[16]);
        assert_eq!(low.estimated_length_days, 28);

        let high = predict_irregular_cycle(&[60]);
        assert_eq!(high.estimated_length_days, 29);

        let two_varied = predict_irregular_cycle(&[22, 35]);
        assert!(two_varied.is_irregular);
        assert_eq!(two_varied.variance_days, 6);
    }

    #[test]
    fn test_aug_oct_60_day_adherence_filter_and_shrinkage() {
        assert_eq!(filter_adherence_gaps(&[60]), vec![30]);
        assert_eq!(filter_adherence_gaps(&[28, 29, 58, 28]), vec![28, 29, 28]);

        let pred = predict_irregular_cycle(&[60]);
        assert_eq!(pred.estimated_length_days, 29);
        assert_eq!(pred.variance_days, 1);
        assert!(!pred.is_irregular);
    }

    #[test]
    fn test_cold_start_empirical_bayes_n1_and_n2() {
        let one_long = predict_irregular_cycle(&[35]);
        assert_eq!(one_long.estimated_length_days, 32);
        assert_eq!(one_long.variance_days, 1);
        assert!(!one_long.is_irregular);

        let one_short = predict_irregular_cycle(&[21]);
        assert_eq!(one_short.estimated_length_days, 24);
        assert_eq!(one_short.variance_days, 1);
        assert!(!one_short.is_irregular);

        let two_regular = predict_irregular_cycle(&[28, 30]);
        assert_eq!(two_regular.estimated_length_days, 29);
        assert_eq!(two_regular.variance_days, 1);
        assert!(!two_regular.is_irregular);
    }

    #[test]
    fn test_genuine_pcos_50d_preserved_and_flagged_irregular() {
        let raw = [34, 50, 35, 52];
        assert_eq!(filter_adherence_gaps(&raw), vec![34, 50, 35, 52]);

        let pred = predict_irregular_cycle(&raw);
        assert!(pred.is_irregular);
        assert!((35..=48).contains(&pred.estimated_length_days));
    }

    #[test]
    fn test_variance_days_mad_clamped_and_irregular_threshold() {
        let tight = predict_irregular_cycle(&[28, 29, 30, 31]);
        assert_eq!(tight.variance_days, 1);
        assert!(!tight.is_irregular);

        let swing_8d = predict_irregular_cycle(&[21, 21, 29, 29]);
        assert_eq!(swing_8d.variance_days, 6);
        assert!(swing_8d.is_irregular);
    }

    #[test]
    fn test_steady_30_day_cycles_regular() {
        let pred = predict_irregular_cycle(&[30, 30, 30, 30]);
        assert_eq!(pred.estimated_length_days, 30);
        assert_eq!(pred.variance_days, 0);
        assert!(!pred.is_irregular);
    }

    #[test]
    fn test_high_variance_irregular_cycles() {
        let pred = predict_irregular_cycle(&[21, 42, 24, 45, 22]);
        assert!(pred.is_irregular);
        assert_eq!(pred.variance_days, 4);
        assert!((21..=45).contains(&pred.estimated_length_days));
    }

    #[test]
    fn test_extreme_outlier_resilience() {
        let pred = predict_irregular_cycle(&[28, 28, 28, 85, 28, 28]);
        assert!(
            (27..=31).contains(&pred.estimated_length_days),
            "Outlier 85 should be winsorized, got {}",
            pred.estimated_length_days
        );
    }
}
