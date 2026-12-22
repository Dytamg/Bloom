use jiff::{civil::Date, Zoned};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::f64::consts::TAU;

use crate::crypto::MAX_JNI_INPUT_BYTES;
use crate::domain::{days_between, parse_iso_date};

const CLUSTER_GAP_DAYS: i64 = 7;
const MIN_PERIOD_DAYS: u32 = 21;
const MAX_PERIOD_DAYS: u32 = 40;
const ANCHOR_MIN_WEIGHT: f64 = 0.55;
const PRIOR_SIGMA_DAYS: f64 = 6.0;
const PRIOR_WEIGHT: f64 = 0.25;
const DEFAULT_PRIOR_DAYS: f64 = 28.5;

#[derive(Deserialize)]
struct SymptomEntryRow<'a> {
    #[serde(borrow)]
    date: &'a str,
    #[serde(default)]
    intensity: i32,
    #[serde(rename = "painLevel", alias = "pain_level", default)]
    pain_level: Option<i32>,
    #[serde(default)]
    symptoms: Option<&'a str>,
}

#[derive(Clone, Debug)]
struct WeightedDay {
    date: Date,
    weight: f64,
}

#[derive(Clone, Debug)]
struct SymptomEpisode {
    start: Date,
    duration_days: u32,
    weight: f64,
}

#[derive(Serialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SymptomCycleAnalysis {
    pub episodes_tracked: u32,
    pub anchor_episodes: u32,
    pub total_symptom_days: u32,
    pub avg_episode_duration_days: u32,
    pub current_day_of_symptom_cycle: i64,
    pub estimated_length_days: u32,
    pub has_predicted_interval: bool,
    pub is_in_active_episode: bool,
    pub days_until_next_expected: Option<i64>,
    pub rayleigh_r: f64,
    pub rayleigh_z: f64,
    pub p_value: f64,
    pub confidence: &'static str,
}

impl Default for SymptomCycleAnalysis {
    fn default() -> Self {
        Self {
            episodes_tracked: 0,
            anchor_episodes: 0,
            total_symptom_days: 0,
            avg_episode_duration_days: 0,
            current_day_of_symptom_cycle: 0,
            estimated_length_days: 28,
            has_predicted_interval: false,
            is_in_active_episode: false,
            days_until_next_expected: None,
            rayleigh_r: 0.0,
            rayleigh_z: 0.0,
            p_value: 1.0,
            confidence: "None",
        }
    }
}

struct PeriodScanResult {
    period: u32,
    r: f64,
    z: f64,
    p_value: f64,
    n_eff: f64,
}

fn symptom_token_weight(token: &str) -> f64 {
    match token {
        "cramps" => 1.0,
        "breast pain" => 0.75,
        "back pain" => 0.55,
        "nausea" => 0.35,
        "headaches" => 0.30,
        _ => 0.25,
    }
}

fn compute_day_weight(pain_level: i32, tokens: &BTreeSet<String>) -> f64 {
    let mut max_token = 0.0_f64;
    for token in tokens {
        max_token = max_token.max(symptom_token_weight(token));
    }
    let extra_count = u32::try_from(tokens.len().saturating_sub(1)).unwrap_or(0);
    let extra_bonus = (f64::from(extra_count) * 0.15).min(0.25);
    let base = (max_token + extra_bonus).min(1.25);
    let pain_bonus = (f64::from(pain_level.clamp(0, 10)) / 10.0) * 0.75;
    (base + pain_bonus).clamp(0.15, 2.0)
}

fn collect_symptom_tokens(raw: Option<&str>, into: &mut BTreeSet<String>) {
    let Some(s) = raw else {
        return;
    };
    for part in s.split(',') {
        let cleaned = part.trim().to_lowercase();
        if !cleaned.is_empty() {
            into.insert(cleaned);
        }
    }
}

fn parse_weighted_post_bleed_days(
    history_json: &str,
    latest_bleeding: Option<Date>,
) -> Vec<WeightedDay> {
    if history_json.is_empty() || history_json.len() > MAX_JNI_INPUT_BYTES {
        return Vec::new();
    }
    let Ok(rows) = serde_json::from_str::<Vec<SymptomEntryRow<'_>>>(history_json) else {
        return Vec::new();
    };
    let mut by_date: BTreeMap<Date, (i32, BTreeSet<String>)> = BTreeMap::new();
    for row in rows {
        if row.intensity != 0 {
            continue;
        }
        let Some(date) = parse_iso_date(row.date) else {
            continue;
        };
        if latest_bleeding.is_some_and(|b| date <= b) {
            continue;
        }
        let pain = row.pain_level.unwrap_or(0).clamp(0, 10);
        let entry = by_date.entry(date).or_insert_with(|| (0, BTreeSet::new()));
        entry.0 = entry.0.max(pain);
        collect_symptom_tokens(row.symptoms, &mut entry.1);
    }

    by_date
        .into_iter()
        .filter(|(_, (pain, tokens))| *pain > 0 || !tokens.is_empty())
        .map(|(date, (pain, tokens))| WeightedDay {
            date,
            weight: compute_day_weight(pain, &tokens),
        })
        .collect()
}

fn cluster_weighted_episodes(days: &[WeightedDay]) -> Vec<SymptomEpisode> {
    let Some(first) = days.first() else {
        return Vec::new();
    };
    let mut episodes = Vec::new();
    let mut start = first.date;
    let mut prev = first.date;
    let mut max_w = first.weight;

    for day in days.iter().skip(1) {
        if days_between(prev, day.date) > CLUSTER_GAP_DAYS {
            let dur = u32::try_from((days_between(start, prev) + 1).max(1)).unwrap_or(1);
            episodes.push(SymptomEpisode {
                start,
                duration_days: dur,
                weight: max_w,
            });
            start = day.date;
            max_w = day.weight;
        } else {
            max_w = max_w.max(day.weight);
        }
        prev = day.date;
    }
    let last_dur = u32::try_from((days_between(start, prev) + 1).max(1)).unwrap_or(1);
    episodes.push(SymptomEpisode {
        start,
        duration_days: last_dur,
        weight: max_w,
    });
    episodes
}

#[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
fn avg_episode_duration(episodes: &[SymptomEpisode]) -> u32 {
    if episodes.is_empty() {
        return 0;
    }
    let sum: f64 = episodes.iter().map(|e| f64::from(e.duration_days)).sum();
    let count = f64::from(u32::try_from(episodes.len()).unwrap_or(u32::MAX));
    (sum / count).round().clamp(1.0, 30.0) as u32
}

/// Finite-sample Greenwood-Durand / Wilkie Rayleigh p-value approximation.
fn rayleigh_p_value(n_eff: f64, r: f64) -> f64 {
    if n_eff <= 0.0 {
        return 1.0;
    }
    let nr = n_eff * r;
    let inner = 1.0 + 4.0 * n_eff + 4.0 * (n_eff * n_eff - nr * nr).max(0.0);
    (inner.sqrt() - (1.0 + 2.0 * n_eff)).exp().clamp(0.0, 1.0)
}

#[allow(clippy::cast_precision_loss)]
fn evaluate_period(
    episodes: &[SymptomEpisode],
    origin: Date,
    period: u32,
    prior_mu: f64,
) -> (f64, PeriodScanResult) {
    let p_f = f64::from(period);
    let mut sum_w = 0.0_f64;
    let mut sum_w2 = 0.0_f64;
    let mut sum_cos = 0.0_f64;
    let mut sum_sin = 0.0_f64;

    for ep in episodes {
        let t = days_between(origin, ep.start) as f64;
        let angle = TAU * (t / p_f);
        sum_w += ep.weight;
        sum_w2 += ep.weight * ep.weight;
        sum_cos += ep.weight * angle.cos();
        sum_sin += ep.weight * angle.sin();
    }

    let n_eff = if sum_w2 > 0.0 { (sum_w * sum_w) / sum_w2 } else { 0.0 };
    let c_bar = if sum_w > 0.0 { sum_cos / sum_w } else { 0.0 };
    let s_bar = if sum_w > 0.0 { sum_sin / sum_w } else { 0.0 };
    let r = c_bar.hypot(s_bar).clamp(0.0, 1.0);
    let z = n_eff * r * r;
    let diff = (p_f - prior_mu) / PRIOR_SIGMA_DAYS;
    let prior_term = -0.5 * PRIOR_WEIGHT * diff * diff;
    let result = PeriodScanResult {
        period,
        r,
        z,
        p_value: rayleigh_p_value(n_eff, r),
        n_eff,
    };
    (z + prior_term, result)
}

fn scan_best_period(episodes: &[SymptomEpisode], prior_mu: f64) -> PeriodScanResult {
    let Some(first) = episodes.first() else {
        return PeriodScanResult {
            period: 28,
            r: 0.0,
            z: 0.0,
            p_value: 1.0,
            n_eff: 0.0,
        };
    };
    let mut best_score = f64::NEG_INFINITY;
    let mut best = PeriodScanResult {
        period: 28,
        r: 0.0,
        z: 0.0,
        p_value: 1.0,
        n_eff: 0.0,
    };
    for period in MIN_PERIOD_DAYS..=MAX_PERIOD_DAYS {
        let (score, candidate) = evaluate_period(episodes, first.start, period, prior_mu);
        if score > best_score {
            best_score = score;
            best = candidate;
        }
    }
    best
}

fn is_high_confidence(scan: &PeriodScanResult) -> bool {
    let high_large = scan.n_eff >= 3.5 && scan.r >= 0.78 && scan.p_value <= 0.03;
    let high_tight = scan.n_eff >= 2.8 && scan.r >= 0.92 && scan.p_value <= 0.05;
    high_large || high_tight
}

fn is_moderate_confidence(scan: &PeriodScanResult) -> bool {
    scan.n_eff >= 2.5 && scan.r >= 0.72 && scan.p_value <= 0.08
}

fn classify_confidence(anchor_count: usize, scan: &PeriodScanResult) -> (&'static str, bool) {
    if anchor_count < 3 || scan.n_eff < 2.5 {
        return ("None", false);
    }
    if is_high_confidence(scan) {
        return ("High", true);
    }
    if is_moderate_confidence(scan) {
        return ("Moderate", true);
    }
    if scan.r >= 0.55 && scan.p_value <= 0.18 {
        return ("Low", false);
    }
    ("None", false)
}

fn select_anchor_episodes(weighted_days: &[WeightedDay], fallback: &[SymptomEpisode]) -> Vec<SymptomEpisode> {
    let high_weight_days: Vec<WeightedDay> = weighted_days
        .iter()
        .filter(|d| d.weight >= ANCHOR_MIN_WEIGHT)
        .cloned()
        .collect();
    let anchored = cluster_weighted_episodes(&high_weight_days);
    if anchored.len() >= 2 {
        anchored
    } else {
        fallback.to_vec()
    }
}

fn normalize_prior_length(prior_cycle_length: i32) -> f64 {
    if (15..=90).contains(&prior_cycle_length) {
        f64::from(prior_cycle_length).clamp(f64::from(MIN_PERIOD_DAYS), f64::from(MAX_PERIOD_DAYS))
    } else {
        DEFAULT_PRIOR_DAYS
    }
}

/// Runs weighted circular/Rayleigh periodicity analysis over post-bleed Flow-0 symptoms
/// relative to an explicit `reference_date`, preventing flare pseudoreplication and
/// gating predictions behind a finite-sample Rayleigh significance check.
#[must_use]
pub fn analyze_symptom_cycle_at_date(
    history_json: &str,
    latest_bleeding_date: &str,
    prior_cycle_length: i32,
    reference_date: Date,
) -> String {
    let latest_bleed = parse_iso_date(latest_bleeding_date);
    let weighted_days = parse_weighted_post_bleed_days(history_json, latest_bleed);
    if weighted_days.is_empty() {
        return serde_json::to_string(&SymptomCycleAnalysis::default()).unwrap_or_default();
    }

    let all_episodes = cluster_weighted_episodes(&weighted_days);
    let anchor_episodes = select_anchor_episodes(&weighted_days, &all_episodes);
    let scan = scan_best_period(&anchor_episodes, normalize_prior_length(prior_cycle_length));
    let (confidence, has_predicted_interval) = classify_confidence(anchor_episodes.len(), &scan);

    let latest_anchor_start = anchor_episodes.last().map_or(reference_date, |e| e.start);
    let last_day = weighted_days.last().map_or(reference_date, |d| d.date);
    let current_day = (days_between(latest_anchor_start, reference_date) + 1).max(1);
    let days_since_last = days_between(last_day, reference_date);

    let result = SymptomCycleAnalysis {
        episodes_tracked: u32::try_from(all_episodes.len()).unwrap_or(u32::MAX),
        anchor_episodes: u32::try_from(anchor_episodes.len()).unwrap_or(u32::MAX),
        total_symptom_days: u32::try_from(weighted_days.len()).unwrap_or(u32::MAX),
        avg_episode_duration_days: avg_episode_duration(&anchor_episodes),
        current_day_of_symptom_cycle: current_day,
        estimated_length_days: scan.period,
        has_predicted_interval,
        is_in_active_episode: (0..=1).contains(&days_since_last),
        days_until_next_expected: has_predicted_interval
            .then(|| i64::from(scan.period) - current_day),
        rayleigh_r: (scan.r * 10_000.0).round() / 10_000.0,
        rayleigh_z: (scan.z * 10_000.0).round() / 10_000.0,
        p_value: (scan.p_value * 10_000.0).round() / 10_000.0,
        confidence,
    };
    serde_json::to_string(&result).unwrap_or_default()
}

#[must_use]
pub fn analyze_symptom_cycle_native_internal(
    history_json: &str,
    latest_bleeding_date: &str,
    prior_cycle_length: i32,
) -> String {
    analyze_symptom_cycle_at_date(
        history_json,
        latest_bleeding_date,
        prior_cycle_length,
        Zoned::now().date(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use jiff::civil::date;

    fn parse(json: &str) -> serde_json::Value {
        serde_json::from_str(json).unwrap()
    }

    #[test]
    fn test_empty_and_malformed_inputs_return_none_confidence() {
        let today = date(2026, 4, 15);
        for input in ["", "{bad", "[]", r#"[{"date":"2026-04-01","intensity":3,"symptoms":"Cramps"}]"#] {
            let v = parse(&analyze_symptom_cycle_at_date(input, "", 28, today));
            assert_eq!(v["episodesTracked"], 0);
            assert_eq!(v["hasPredictedInterval"], false);
            assert_eq!(v["confidence"], "None");
            assert!(v["daysUntilNextExpected"].is_null());
        }
    }

    #[test]
    fn test_one_and_two_episodes_do_not_fabricate_prediction() {
        let today = date(2026, 4, 15);
        let one = r#"[{"date":"2026-04-10","intensity":0,"painLevel":5,"symptoms":"Cramps"}]"#;
        let v1 = parse(&analyze_symptom_cycle_at_date(one, "", 28, today));
        assert_eq!(v1["episodesTracked"], 1);
        assert_eq!(v1["currentDayOfSymptomCycle"], 6);
        assert_eq!(v1["hasPredictedInterval"], false);
        assert_eq!(v1["confidence"], "None");

        // Pseudoreplication guard: 3-day flares x 2 episodes MUST count as 2 episodes, not 6
        let two_multiday = r#"[
            {"date":"2026-03-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-02","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-03-03","intensity":0,"painLevel":3,"symptoms":"Cramps"},
            {"date":"2026-03-29","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-30","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-03-31","intensity":0,"painLevel":3,"symptoms":"Cramps"}
        ]"#;
        let v2 = parse(&analyze_symptom_cycle_at_date(two_multiday, "", 28, today));
        assert_eq!(v2["episodesTracked"], 2);
        assert_eq!(v2["anchorEpisodes"], 2);
        assert_eq!(v2["totalSymptomDays"], 6);
        assert_eq!(v2["avgEpisodeDurationDays"], 3);
        assert_eq!(v2["hasPredictedInterval"], false);
        assert_eq!(v2["confidence"], "None");
    }

    #[test]
    fn test_regular_three_episodes_pass_rayleigh_gate_with_high_confidence() {
        let history = r#"[
            {"date":"2026-01-03","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-01-05","intensity":3},
            {"date":"2026-02-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-02","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-04-01","intensity":0,"painLevel":6,"symptoms":"Cramps,Breast Pain"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "2026-01-05", 29, date(2026, 4, 8)));
        assert_eq!(v["episodesTracked"], 3);
        assert_eq!(v["anchorEpisodes"], 3);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["confidence"], "High");
        let len = v["estimatedLengthDays"].as_i64().unwrap();
        assert!((29..=30).contains(&len), "Expected 29..=30 for [29, 30] intervals, got {len}");
        assert_eq!(v["currentDayOfSymptomCycle"], 8);
        assert_eq!(v["daysUntilNextExpected"], len - 8);
        assert!(v["rayleighR"].as_f64().unwrap() > 0.98);
        assert!(v["pValue"].as_f64().unwrap() < 0.05);
    }

    #[test]
    fn test_skipped_month_folds_cleanly_onto_28_day_period() {
        // User logs day 0, skips day 28, logs day 56 and day 84
        let history = r#"[
            {"date":"2026-01-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-02-26","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-26","intensity":0,"painLevel":5,"symptoms":"Cramps"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "", 28, date(2026, 4, 1)));
        assert_eq!(v["anchorEpisodes"], 3);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["estimatedLengthDays"], 28);
        assert_eq!(v["confidence"], "High");
        assert!(v["rayleighR"].as_f64().unwrap() > 0.99);
    }

    #[test]
    fn test_mid_cycle_random_headache_does_not_corrupt_cramp_period() {
        let history = r#"[
            {"date":"2026-02-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-02-02","intensity":0,"painLevel":3,"symptoms":"Back Pain"},
            {"date":"2026-02-15","intensity":0,"painLevel":0,"symptoms":"Headaches"},
            {"date":"2026-03-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-30","intensity":0,"painLevel":6,"symptoms":"Cramps,Breast Pain"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "", 28, date(2026, 4, 5)));
        assert_eq!(v["anchorEpisodes"], 3);
        assert_eq!(v["totalSymptomDays"], 5);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["confidence"], "High");
        let len = v["estimatedLengthDays"].as_i64().unwrap();
        assert!((28..=29).contains(&len), "Expected 28..=29, got {len}");
    }

    #[test]
    fn test_non_periodic_random_cramps_fail_significance_gate() {
        // Chaotic spacing: gaps 12, 16, 20, 11 -> no coherent cycle in 21..=40
        let history = r#"[
            {"date":"2026-01-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-01-13","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-01-29","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-02-18","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-01","intensity":0,"painLevel":5,"symptoms":"Cramps"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "", 28, date(2026, 3, 10)));
        assert_eq!(v["anchorEpisodes"], 5);
        assert_eq!(v["hasPredictedInterval"], false);
        assert!(v["daysUntilNextExpected"].is_null());
    }

    #[test]
    fn test_duplicate_dates_are_deduplicated_and_headache_only_fallback_works() {
        let history = r#"[
            {"date":"2026-01-01","intensity":0,"painLevel":0,"symptoms":"Headaches"},
            {"date":"2026-01-01","intensity":0,"painLevel":0,"symptoms":"Headaches"},
            {"date":"2026-01-29","intensity":0,"painLevel":0,"symptoms":"Headaches"},
            {"date":"2026-02-26","intensity":0,"painLevel":0,"symptoms":"Headaches"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "", 28, date(2026, 3, 1)));
        assert_eq!(v["totalSymptomDays"], 3);
        assert_eq!(v["anchorEpisodes"], 3);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["estimatedLengthDays"], 28);
    }
}
