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
const PRIMARY_BLEED_WEIGHT: f64 = 2.0;
const SPOTTING_WEIGHT: f64 = 0.85;
const MAX_PMS_LEAD_DAYS: i64 = 5;
const PRIOR_SIGMA_DAYS: f64 = 6.0;
const PRIOR_WEIGHT: f64 = 0.25;
const DEFAULT_PRIOR_DAYS: f64 = 28.5;

pub(crate) struct SymptomRowInput<'a> {
    pub date: &'a str,
    pub intensity: i32,
    pub pain_level: Option<i32>,
    pub symptoms: Option<&'a str>,
}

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

#[derive(Clone, Debug)]
struct CycleAnchor {
    display_date: Date,
    aligned_date: Date,
    weight: f64,
}

#[derive(Serialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SymptomCycleAnalysis {
    pub episodes_tracked: u32,
    pub anchor_episodes: u32,
    pub bleeding_anchors: u32,
    pub symptom_only_anchors: u32,
    pub pms_lead_days: u32,
    pub has_recent_symptom_trigger: bool,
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
            bleeding_anchors: 0,
            symptom_only_anchors: 0,
            pms_lead_days: 0,
            has_recent_symptom_trigger: false,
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

struct ParsedTimeline {
    primary_bleed_dates: Vec<Date>,
    spotting_dates: Vec<Date>,
    symptom_days: Vec<WeightedDay>,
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

fn record_timeline_row(
    row: &SymptomRowInput<'_>,
    primary_bleed: &mut BTreeSet<Date>,
    spotting: &mut BTreeSet<Date>,
    symptoms: &mut BTreeMap<Date, (i32, BTreeSet<String>)>,
) {
    let Some(date) = parse_iso_date(row.date) else {
        return;
    };
    if row.intensity >= 2 {
        primary_bleed.insert(date);
    } else if row.intensity == 1 {
        spotting.insert(date);
    } else {
        let pain = row.pain_level.unwrap_or(0).clamp(0, 10);
        let entry = symptoms.entry(date).or_insert_with(|| (0, BTreeSet::new()));
        entry.0 = entry.0.max(pain);
        collect_symptom_tokens(row.symptoms, &mut entry.1);
    }
}

fn parse_timeline_from_rows(rows: &[SymptomRowInput<'_>]) -> ParsedTimeline {
    let mut primary_bleed = BTreeSet::new();
    let mut spotting = BTreeSet::new();
    let mut symptoms = BTreeMap::new();
    for row in rows {
        record_timeline_row(row, &mut primary_bleed, &mut spotting, &mut symptoms);
    }
    let symptom_days = symptoms
        .into_iter()
        .filter(|(_, (pain, tokens))| *pain > 0 || !tokens.is_empty())
        .map(|(date, (pain, tokens))| WeightedDay {
            date,
            weight: compute_day_weight(pain, &tokens),
        })
        .collect();
    ParsedTimeline {
        primary_bleed_dates: primary_bleed.into_iter().collect(),
        spotting_dates: spotting.into_iter().collect(),
        symptom_days,
    }
}

fn parse_row_inputs(history_json: &str) -> Vec<SymptomEntryRow<'_>> {
    if history_json.is_empty() || history_json.len() > MAX_JNI_INPUT_BYTES {
        return Vec::new();
    }
    serde_json::from_str::<Vec<SymptomEntryRow<'_>>>(history_json).unwrap_or_default()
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

fn cluster_dates_as_anchors(dates: &[Date], weight: f64) -> Vec<SymptomEpisode> {
    let weighted: Vec<WeightedDay> = dates.iter().map(|&date| WeightedDay { date, weight }).collect();
    cluster_weighted_episodes(&weighted)
}

fn is_near_any_start(date: Date, starts: &[SymptomEpisode]) -> bool {
    starts
        .iter()
        .any(|ep| days_between(ep.start, date).abs() <= CLUSTER_GAP_DAYS)
}

fn learn_pms_lead_days(bleed_starts: &[SymptomEpisode], symptom_days: &[WeightedDay]) -> i64 {
    let mut leads = Vec::new();
    for bleed in bleed_starts {
        let earliest_pms = symptom_days
            .iter()
            .filter(|d| d.weight >= ANCHOR_MIN_WEIGHT)
            .map(|d| days_between(d.date, bleed.start))
            .filter(|&lead| (1..=MAX_PMS_LEAD_DAYS).contains(&lead))
            .max();
        if let Some(lead) = earliest_pms {
            leads.push(lead);
        }
    }
    if leads.is_empty() {
        return 0;
    }
    leads.sort_unstable();
    leads[leads.len() / 2]
}

fn shift_date_forward(date: Date, days: i64) -> Date {
    if days <= 0 {
        return date;
    }
    date.checked_add(jiff::ToSpan::days(days)).unwrap_or(date)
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
    anchors: &[CycleAnchor],
    origin: Date,
    period: u32,
    prior_mu: f64,
) -> (f64, PeriodScanResult) {
    let p_f = f64::from(period);
    let mut sum_w = 0.0_f64;
    let mut sum_w2 = 0.0_f64;
    let mut sum_cos = 0.0_f64;
    let mut sum_sin = 0.0_f64;

    for anchor in anchors {
        let t = days_between(origin, anchor.aligned_date) as f64;
        let angle = TAU * (t / p_f);
        sum_w += anchor.weight;
        sum_w2 += anchor.weight * anchor.weight;
        sum_cos += anchor.weight * angle.cos();
        sum_sin += anchor.weight * angle.sin();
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

fn scan_best_period(anchors: &[CycleAnchor], prior_mu: f64) -> PeriodScanResult {
    let Some(first) = anchors.first() else {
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
        let (score, candidate) = evaluate_period(anchors, first.aligned_date, period, prior_mu);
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

fn select_symptom_anchors(
    non_overlap_days: &[WeightedDay],
    fallback: &[SymptomEpisode],
    allow_weak_fallback: bool,
) -> Vec<SymptomEpisode> {
    let high_days: Vec<WeightedDay> = non_overlap_days
        .iter()
        .filter(|d| d.weight >= ANCHOR_MIN_WEIGHT)
        .cloned()
        .collect();
    let anchored = cluster_weighted_episodes(&high_days);
    if anchored.len() >= 2 || !allow_weak_fallback {
        anchored
    } else {
        fallback.to_vec()
    }
}

fn build_unified_anchors(
    bleed_eps: &[SymptomEpisode],
    spotting_eps: &[SymptomEpisode],
    symptom_eps: &[SymptomEpisode],
    pms_lead_days: i64,
) -> Vec<CycleAnchor> {
    let mut anchors = Vec::new();
    for ep in bleed_eps {
        anchors.push(CycleAnchor {
            display_date: ep.start,
            aligned_date: ep.start,
            weight: ep.weight,
        });
    }
    for ep in spotting_eps {
        anchors.push(CycleAnchor {
            display_date: ep.start,
            aligned_date: ep.start,
            weight: ep.weight,
        });
    }
    for ep in symptom_eps {
        anchors.push(CycleAnchor {
            display_date: ep.start,
            aligned_date: shift_date_forward(ep.start, pms_lead_days),
            weight: ep.weight,
        });
    }
    anchors.sort_by_key(|a| a.display_date);
    anchors
}

fn normalize_prior_length(prior_cycle_length: i32) -> f64 {
    if (15..=90).contains(&prior_cycle_length) {
        f64::from(prior_cycle_length).clamp(f64::from(MIN_PERIOD_DAYS), f64::from(MAX_PERIOD_DAYS))
    } else {
        DEFAULT_PRIOR_DAYS
    }
}

fn has_symptom_trigger_after_latest_bleed(
    bleed_eps: &[SymptomEpisode],
    symptom_eps: &[SymptomEpisode],
) -> bool {
    let Some(latest_symptom) = symptom_eps.last() else {
        return false;
    };
    let Some(latest_bleed) = bleed_eps.last() else {
        return true;
    };
    days_between(latest_bleed.start, latest_symptom.start) > CLUSTER_GAP_DAYS
}

fn latest_display_date(
    unified_anchors: &[CycleAnchor],
    all_symptom_eps: &[SymptomEpisode],
    fallback: Date,
) -> Date {
    unified_anchors
        .last()
        .map(|a| a.display_date)
        .or_else(|| all_symptom_eps.last().map(|e| e.start))
        .unwrap_or(fallback)
}

fn round_4(value: f64) -> f64 {
    (value * 10_000.0).round() / 10_000.0
}

fn to_u32_len(len: usize) -> u32 {
    u32::try_from(len).unwrap_or(u32::MAX)
}

struct AnalysisInputs<'a> {
    bleed_eps: &'a [SymptomEpisode],
    symptom_anchor_eps: &'a [SymptomEpisode],
    all_symptom_eps: &'a [SymptomEpisode],
    unified_anchors: &'a [CycleAnchor],
    timeline: &'a ParsedTimeline,
    pms_lead_days: i64,
    prior_cycle_length: i32,
    reference_date: Date,
}

fn build_analysis(inputs: &AnalysisInputs<'_>) -> SymptomCycleAnalysis {
    let scan = scan_best_period(
        inputs.unified_anchors,
        normalize_prior_length(inputs.prior_cycle_length),
    );
    let (confidence, has_predicted_interval) =
        classify_confidence(inputs.unified_anchors.len(), &scan);
    let anchor_start = latest_display_date(
        inputs.unified_anchors,
        inputs.all_symptom_eps,
        inputs.reference_date,
    );
    let current_day = (days_between(anchor_start, inputs.reference_date) + 1).max(1);
    let last_symptom_date = inputs
        .timeline
        .symptom_days
        .last()
        .map_or(inputs.reference_date, |d| d.date);
    let days_since_symptom = days_between(last_symptom_date, inputs.reference_date);
    let duration_source = if inputs.symptom_anchor_eps.is_empty() {
        inputs.all_symptom_eps
    } else {
        inputs.symptom_anchor_eps
    };
    SymptomCycleAnalysis {
        episodes_tracked: to_u32_len(inputs.bleed_eps.len() + inputs.all_symptom_eps.len()),
        anchor_episodes: to_u32_len(inputs.unified_anchors.len()),
        bleeding_anchors: to_u32_len(inputs.bleed_eps.len()),
        symptom_only_anchors: to_u32_len(inputs.symptom_anchor_eps.len()),
        pms_lead_days: u32::try_from(inputs.pms_lead_days.max(0)).unwrap_or(0),
        has_recent_symptom_trigger: has_symptom_trigger_after_latest_bleed(
            inputs.bleed_eps,
            inputs.symptom_anchor_eps,
        ),
        total_symptom_days: to_u32_len(inputs.timeline.symptom_days.len()),
        avg_episode_duration_days: avg_episode_duration(duration_source),
        current_day_of_symptom_cycle: current_day,
        estimated_length_days: scan.period,
        has_predicted_interval,
        is_in_active_episode: !inputs.timeline.symptom_days.is_empty()
            && (0..=1).contains(&days_since_symptom),
        days_until_next_expected: has_predicted_interval
            .then(|| i64::from(scan.period) - current_day),
        rayleigh_r: round_4(scan.r),
        rayleigh_z: round_4(scan.z),
        p_value: round_4(scan.p_value),
        confidence,
    }
}

/// Typed internal entry point avoiding JSON re-serialization from `dashboard_metrics`.
#[must_use]
pub(crate) fn analyze_symptom_cycle_rows(
    rows: &[SymptomRowInput<'_>],
    prior_cycle_length: i32,
    reference_date: Date,
) -> SymptomCycleAnalysis {
    let timeline = parse_timeline_from_rows(rows);
    if timeline.symptom_days.is_empty() && timeline.spotting_dates.is_empty() {
        return SymptomCycleAnalysis::default();
    }

    let bleed_eps = cluster_dates_as_anchors(&timeline.primary_bleed_dates, PRIMARY_BLEED_WEIGHT);
    let isolated_spotting: Vec<Date> = timeline
        .spotting_dates
        .iter()
        .copied()
        .filter(|&d| !is_near_any_start(d, &bleed_eps))
        .collect();
    let spotting_eps = cluster_dates_as_anchors(&isolated_spotting, SPOTTING_WEIGHT);
    let pms_lead_days = learn_pms_lead_days(&bleed_eps, &timeline.symptom_days);

    let non_overlap_days: Vec<WeightedDay> = timeline
        .symptom_days
        .iter()
        .filter(|d| !is_near_any_start(d.date, &bleed_eps))
        .cloned()
        .collect();
    let all_symptom_eps = cluster_weighted_episodes(&non_overlap_days);
    let allow_weak = bleed_eps.is_empty() && spotting_eps.is_empty();
    let symptom_anchor_eps = select_symptom_anchors(&non_overlap_days, &all_symptom_eps, allow_weak);
    let unified_anchors =
        build_unified_anchors(&bleed_eps, &spotting_eps, &symptom_anchor_eps, pms_lead_days);

    build_analysis(&AnalysisInputs {
        bleed_eps: &bleed_eps,
        symptom_anchor_eps: &symptom_anchor_eps,
        all_symptom_eps: &all_symptom_eps,
        unified_anchors: &unified_anchors,
        timeline: &timeline,
        pms_lead_days,
        prior_cycle_length,
        reference_date,
    })
}

/// Unified hierarchical hybrid cycle engine for hormonal IUD/progestin users.
/// Combines primary bleeding starts (`intensity >= 2`, weight 2.0), isolated spotting
/// (`intensity == 1`, weight 0.85), and non-overlapping high-specificity Flow-0 symptom
/// episodes (shifted by learned PMS lead time) inside a single circular/Rayleigh scan.
#[must_use]
pub fn analyze_symptom_cycle_at_date(
    history_json: &str,
    _latest_bleeding_date: &str,
    prior_cycle_length: i32,
    reference_date: Date,
) -> String {
    let raw_rows = parse_row_inputs(history_json);
    let typed: Vec<SymptomRowInput<'_>> = raw_rows
        .iter()
        .map(|r| SymptomRowInput {
            date: r.date,
            intensity: r.intensity,
            pain_level: r.pain_level,
            symptoms: r.symptoms,
        })
        .collect();
    let result = analyze_symptom_cycle_rows(&typed, prior_cycle_length, reference_date);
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
        assert_eq!(v["bleedingAnchors"], 1);
        assert_eq!(v["symptomOnlyAnchors"], 3);
        assert_eq!(v["pmsLeadDays"], 2);
        assert_eq!(v["episodesTracked"], 4);
        assert_eq!(v["anchorEpisodes"], 4);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["confidence"], "High");
        let len = v["estimatedLengthDays"].as_i64().unwrap();
        assert!((29..=30).contains(&len), "Expected 29..=30, got {len}");
        assert_eq!(v["currentDayOfSymptomCycle"], 8);
        assert_eq!(v["daysUntilNextExpected"], len - 8);
        assert!(v["rayleighR"].as_f64().unwrap() > 0.98);
        assert!(v["pValue"].as_f64().unwrap() < 0.05);
    }

    #[test]
    fn test_skipped_month_folds_cleanly_onto_28_day_period() {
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

    #[test]
    fn test_intermittent_iud_unifies_bleeding_and_symptom_only_months() {
        let history = r#"[
            {"date":"2026-01-03","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-01-05","intensity":3},
            {"date":"2026-02-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-02","intensity":3},
            {"date":"2026-04-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-05-01","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-06-01","intensity":3},
            {"date":"2026-07-01","intensity":0,"painLevel":5,"symptoms":"Cramps"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "2026-06-01", 29, date(2026, 7, 8)));
        assert_eq!(v["bleedingAnchors"], 3);
        assert_eq!(v["symptomOnlyAnchors"], 4);
        assert_eq!(v["anchorEpisodes"], 7);
        assert_eq!(v["pmsLeadDays"], 2);
        assert_eq!(v["hasRecentSymptomTrigger"], true);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["confidence"], "High");
        let len = v["estimatedLengthDays"].as_i64().unwrap();
        assert!((29..=30).contains(&len), "Expected 29..=30 across 7 unified months, got {len}");
        assert_eq!(v["currentDayOfSymptomCycle"], 8);
        assert_eq!(v["daysUntilNextExpected"], len - 8);
        assert!(v["rayleighR"].as_f64().unwrap() > 0.90);
    }

    #[test]
    fn test_pms_before_bleed_merges_without_double_counting_and_learns_offset() {
        let history = r#"[
            {"date":"2026-01-02","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-01-05","intensity":3},
            {"date":"2026-02-01","intensity":0,"painLevel":4,"symptoms":"Cramps"},
            {"date":"2026-02-04","intensity":3},
            {"date":"2026-03-03","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-03-06","intensity":3},
            {"date":"2026-04-02","intensity":0,"painLevel":5,"symptoms":"Cramps"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "2026-03-06", 30, date(2026, 4, 5)));
        assert_eq!(v["bleedingAnchors"], 3);
        assert_eq!(v["symptomOnlyAnchors"], 1);
        assert_eq!(v["anchorEpisodes"], 4);
        assert_eq!(v["pmsLeadDays"], 3);
        assert_eq!(v["hasRecentSymptomTrigger"], true);
        assert_eq!(v["hasPredictedInterval"], true);
        assert_eq!(v["estimatedLengthDays"], 30);
        assert_eq!(v["confidence"], "High");
    }

    #[test]
    fn test_isolated_spotting_has_lower_weight_and_does_not_mask_symptom_trigger() {
        let history = r#"[
            {"date":"2026-01-01","intensity":3},
            {"date":"2026-01-31","intensity":3},
            {"date":"2026-02-15","intensity":1},
            {"date":"2026-03-02","intensity":0,"painLevel":5,"symptoms":"Cramps"},
            {"date":"2026-04-01","intensity":3}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "2026-04-01", 30, date(2026, 4, 10)));
        assert_eq!(v["bleedingAnchors"], 3);
        assert_eq!(v["symptomOnlyAnchors"], 1);
        assert_eq!(v["hasRecentSymptomTrigger"], false);
        assert_eq!(v["hasPredictedInterval"], true);
        let len = v["estimatedLengthDays"].as_i64().unwrap();
        assert!((29..=31).contains(&len), "Expected 29..=31 despite mid-cycle spotting, got {len}");
    }

    #[test]
    fn test_weak_headache_does_not_fire_early_symptom_trigger() {
        let history = r#"[
            {"date":"2026-01-01","intensity":3},
            {"date":"2026-01-29","intensity":0,"painLevel":0,"symptoms":"Headaches"}
        ]"#;
        let v = parse(&analyze_symptom_cycle_at_date(history, "2026-01-01", 28, date(2026, 1, 30)));
        assert_eq!(v["bleedingAnchors"], 1);
        assert_eq!(v["hasRecentSymptomTrigger"], false);
    }
}
