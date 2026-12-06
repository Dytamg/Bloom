use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize, Debug)]
pub struct CyclePrediction {
    pub estimated_length_days: u32,
    pub variance_days: u32,
    pub is_irregular: bool,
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

/// Computes a conservative clamped mean prediction when fewer than 3 cycles exist.
fn predict_short_history(historical_lengths: &[u32]) -> CyclePrediction {
    let n = historical_lengths.len() as f64;
    let sum: f64 = historical_lengths.iter().map(|&x| x as f64).sum();
    let mean = (sum / n).round() as u32;
    let estimated = mean.clamp(21, 45);
    let max = *historical_lengths.iter().max().unwrap_or(&28);
    let min = *historical_lengths.iter().min().unwrap_or(&28);
    CyclePrediction {
        estimated_length_days: estimated,
        variance_days: 0,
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

    let alpha = 0.4;
    let mut ema = (historical_lengths[0] as f64).clamp(lower_bound, upper_bound);
    for &len in historical_lengths.iter().skip(1) {
        let clipped_len = (len as f64).clamp(lower_bound, upper_bound);
        ema = (alpha * clipped_len) + ((1.0 - alpha) * ema);
    }
    ema
}

/// Implements a robust statistical engine combining Exponential Moving Average (EMA)
/// and Median Absolute Deviation (MAD) for over-dispersed (irregular) cycle data.
/// This approach gives more weight to recent cycles while clipping extreme outliers.
pub fn predict_irregular_cycle(historical_lengths: &[u32]) -> CyclePrediction {
    if historical_lengths.is_empty() {
        return CyclePrediction {
            estimated_length_days: 28,
            variance_days: 0,
            is_irregular: false,
        };
    }

    if historical_lengths.len() < 3 {
        return predict_short_history(historical_lengths);
    }

    let n = historical_lengths.len() as f64;
    let mean = historical_lengths.iter().map(|&x| x as f64).sum::<f64>() / n;
    let variance = historical_lengths
        .iter()
        .map(|&x| {
            let diff = (x as f64) - mean;
            diff * diff
        })
        .sum::<f64>()
        / n;
    let std_dev = variance.sqrt();

    let dispersion_index = if mean > 0.0 { variance / mean } else { 0.0 };
    let is_irregular = dispersion_index > 1.5 || std_dev > 7.0;

    let (median, mad) = compute_median_and_mad(historical_lengths);
    let ema = compute_winsorized_ema(historical_lengths, median, mad);

    let prediction = if is_irregular {
        (ema * 0.6) + (median * 0.4)
    } else {
        ema
    };

    CyclePrediction {
        estimated_length_days: prediction.round().clamp(15.0, 90.0) as u32,
        variance_days: std_dev.round() as u32,
        is_irregular,
    }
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
        assert_eq!(pred.estimated_length_days, 31);
        assert!(!pred.is_irregular);

        let low = predict_irregular_cycle(&[16]);
        assert_eq!(low.estimated_length_days, 21);

        let high = predict_irregular_cycle(&[60]);
        assert_eq!(high.estimated_length_days, 45);

        let two_varied = predict_irregular_cycle(&[22, 35]);
        assert!(two_varied.is_irregular);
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
        assert!(pred.variance_days > 7);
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
