use jiff::{civil::Date, Zoned};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

use crate::crypto::MAX_JNI_INPUT_BYTES;
use crate::domain::{
    calculate_next_cycle_from_dates, calculate_phase_internal,
    filter_bleeding_dates_ignoring_isolated_spotting, PartnerPermissions,
};
use crate::symptom_cycle::{
    analyze_symptom_cycle_rows, SymptomCycleAnalysis, SymptomRowInput,
};

const CLUSTER_GAP_DAYS: i64 = 7;
const UNLOGGED_GAP_EXTRA_DAYS: i32 = 14;
const SYMPTOM_EARLY_TRIGGER_LEAD_DAYS: i32 = 3;
const COPPER_IUD_MISSED_PERIOD_DAYS: i32 = 7;
const MIN_VALID_CYCLE_DAYS: i64 = 15;
const MAX_VALID_CYCLE_DAYS: i64 = 90;
const MAX_PREGNANCY_DAYS: i64 = 280;

const HORMONAL_AMENORRHEIC_TOKENS: &[&str] = &[
    "hormonal iud",
    "diu hormonal",
    "lng-ius",
    "mirena",
    "liletta",
    "kyleena",
    "skyla",
    "jaydess",
    "implant",
    "implante",
    "nexplanon",
    "injection",
    "inyecci",
    "depo",
];

const PAUSED_MODE_TOKENS: &[&str] = &[
    "pause",
    "pausa",
    "postpartum",
    "posparto",
    "breastfeed",
    "lactancia",
    "amenorrhea",
    "amenorrea",
];

const FERTILITY_SUPPRESSING_TOKENS: &[&str] = &[
    "pill",
    "píldora",
    "pildora",
    "mini-pill",
    "minipill",
    "patch",
    "parche",
    "ring",
    "anillo",
    "hormonal",
];

fn active_normalized_method(bc_type: Option<&str>, is_active: Option<bool>) -> Option<String> {
    if is_active == Some(false) {
        return None;
    }
    let normalized = bc_type?.trim().to_lowercase();
    (!normalized.is_empty() && normalized != "none").then_some(normalized)
}

#[must_use]
pub fn is_copper_iud_method_internal(bc_type: Option<&str>, is_active: Option<bool>) -> bool {
    let Some(normalized) = active_normalized_method(bc_type, is_active) else {
        return false;
    };
    let has_iud = normalized.contains("iud")
        || normalized.contains("diu")
        || normalized.contains("paragard");
    let is_copper = normalized.contains("copper")
        || normalized.contains("cobre")
        || normalized.contains("paragard")
        || normalized.contains("non-hormonal")
        || normalized.contains("no hormonal");
    has_iud && is_copper
}

#[must_use]
pub fn is_amenorrheic_birth_control_internal(
    bc_type: Option<&str>,
    is_active: Option<bool>,
) -> bool {
    if is_copper_iud_method_internal(bc_type, is_active) {
        return false;
    }
    let Some(normalized) = active_normalized_method(bc_type, is_active) else {
        return false;
    };
    HORMONAL_AMENORRHEIC_TOKENS
        .iter()
        .any(|token| normalized.contains(token))
}

#[must_use]
pub fn is_paused_mode_internal(bc_type: Option<&str>, is_active: Option<bool>) -> bool {
    let Some(normalized) = active_normalized_method(bc_type, is_active) else {
        return false;
    };
    PAUSED_MODE_TOKENS
        .iter()
        .any(|token| normalized.contains(token))
}

#[must_use]
pub fn suppresses_fertility_internal(bc_type: Option<&str>, is_active: Option<bool>) -> bool {
    if is_copper_iud_method_internal(bc_type, is_active) {
        return false;
    }
    if is_amenorrheic_birth_control_internal(bc_type, is_active)
        || is_paused_mode_internal(bc_type, is_active)
    {
        return true;
    }
    let Some(normalized) = active_normalized_method(bc_type, is_active) else {
        return false;
    };
    FERTILITY_SUPPRESSING_TOKENS
        .iter()
        .any(|token| normalized.contains(token))
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct BirthControlInput {
    #[serde(default, alias = "type")]
    pub bc_type: Option<String>,
    #[serde(default)]
    pub is_active: Option<bool>,
}

#[allow(clippy::struct_excessive_bools)]
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BirthControlClassification {
    pub is_copper_iud: bool,
    pub is_amenorrheic: bool,
    pub suppresses_fertility: bool,
    pub is_paused_mode: bool,
}

#[must_use]
pub fn classify_birth_control_internal(input_json: &str) -> String {
    let input: BirthControlInput = serde_json::from_str(input_json).unwrap_or_default();
    let bc_type = input.bc_type.as_deref();
    let is_active = input.is_active;
    let result = BirthControlClassification {
        is_copper_iud: is_copper_iud_method_internal(bc_type, is_active),
        is_amenorrheic: is_amenorrheic_birth_control_internal(bc_type, is_active),
        suppresses_fertility: suppresses_fertility_internal(bc_type, is_active),
        is_paused_mode: is_paused_mode_internal(bc_type, is_active),
    };
    serde_json::to_string(&result).unwrap_or_default()
}

#[derive(Deserialize, Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct DashboardEntryInput {
    pub date: String,
    #[serde(default)]
    pub intensity: i32,
    #[serde(default)]
    pub notes: Option<String>,
    #[serde(default)]
    pub pain_level: Option<i32>,
    #[serde(default)]
    pub symptoms: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct CycleStatsDto {
    pub sorted_bleeding_dates: Vec<String>,
    pub cycle_starts: Vec<String>,
    pub latest_cycle_start_date: Option<String>,
    pub latest_bleeding_date: Option<String>,
    pub cycles_tracked: u32,
    pub avg_period_duration: String,
    pub accuracy_status: String,
    pub accuracy_percent: String,
    pub current_bleeding_day: i32,
    pub days_since_last_bleeding: Option<i32>,
}

fn days_between(start: Date, end: Date) -> i64 {
    i64::from(start.until(end).map_or(0, |s| s.get_days()))
}

fn parse_iso_date(raw: &str) -> Option<Date> {
    raw.parse::<Date>().ok()
}

fn cluster_starts_by_prev_gap(sorted_unique_dates: &[Date]) -> Vec<Date> {
    let mut starts = Vec::new();
    let mut prev: Option<Date> = None;
    for &date in sorted_unique_dates {
        if prev.is_none_or(|p| days_between(p, date) > CLUSTER_GAP_DAYS) {
            starts.push(date);
        }
        prev = Some(date);
    }
    starts
}

fn compute_avg_duration(sorted_unique_dates: &[Date]) -> String {
    let Some(&first) = sorted_unique_dates.first() else {
        return "--".to_owned();
    };
    let mut durations = Vec::new();
    let mut current = 1_i64;
    let mut prev = first;
    for &date in &sorted_unique_dates[1..] {
        let gap = days_between(prev, date);
        if (1..=CLUSTER_GAP_DAYS).contains(&gap) {
            current += gap;
        } else {
            durations.push(current);
            current = 1;
        }
        prev = date;
    }
    durations.push(current);
    let total: i64 = durations.iter().sum();
    let count = i64::try_from(durations.len()).unwrap_or(1).max(1);
    (total / count).to_string()
}

fn compute_valid_lengths(cycle_starts: &[Date]) -> Vec<i64> {
    cycle_starts
        .windows(2)
        .map(|w| days_between(w[0], w[1]))
        .filter(|len| (MIN_VALID_CYCLE_DAYS..=MAX_VALID_CYCLE_DAYS).contains(len))
        .collect()
}

#[allow(clippy::cast_precision_loss)]
fn compute_accuracy(lengths: &[i64], has_entries: bool) -> (&'static str, &'static str) {
    if lengths.is_empty() {
        return if has_entries {
            ("Learning", "70%")
        } else {
            ("Pending", "--%")
        };
    }
    if lengths.len() == 1 {
        return if (24..=35).contains(&lengths[0]) {
            ("Good", "85%")
        } else {
            ("Moderate", "75%")
        };
    }
    let avg = lengths.iter().map(|&v| v as f64).sum::<f64>() / lengths.len() as f64;
    let mean_dev =
        lengths.iter().map(|&v| (v as f64 - avg).abs()).sum::<f64>() / lengths.len() as f64;
    if mean_dev <= 1.5 {
        ("High", "98%")
    } else if mean_dev <= 3.0 {
        ("Good", "90%")
    } else if mean_dev <= 5.0 {
        ("Moderate", "80%")
    } else {
        ("Low", "65%")
    }
}

fn current_day_from(start: Date, today: Date) -> i32 {
    i32::try_from((days_between(start, today) + 1).max(1)).unwrap_or(i32::MAX)
}

fn days_since_from(last: Date, today: Date) -> i32 {
    i32::try_from(days_between(last, today).max(0)).unwrap_or(i32::MAX)
}

fn to_u32(len: usize) -> u32 {
    u32::try_from(len).unwrap_or(u32::MAX)
}

fn compute_cycle_stats_internal(
    entries: &[DashboardEntryInput],
    today: Date,
) -> (CycleStatsDto, i32, Vec<Date>) {
    let bleeding_set: BTreeSet<Date> = entries
        .iter()
        .filter(|e| e.intensity > 0)
        .filter_map(|e| parse_iso_date(&e.date))
        .collect();
    let sorted_dates: Vec<Date> = bleeding_set.into_iter().collect();
    let primary_set: BTreeSet<Date> = entries
        .iter()
        .filter(|e| e.intensity >= 2)
        .filter_map(|e| parse_iso_date(&e.date))
        .collect();
    let primary_dates: Vec<Date> = primary_set.into_iter().collect();
    let effective_dates =
        filter_bleeding_dates_ignoring_isolated_spotting(&primary_dates, &sorted_dates);
    let cycle_starts = cluster_starts_by_prev_gap(&effective_dates);
    let primary_starts = cluster_starts_by_prev_gap(&primary_dates);
    let latest_start = cycle_starts.last().copied();
    let latest_bleed = sorted_dates.last().copied();
    let (accuracy_status, accuracy_percent) =
        compute_accuracy(&compute_valid_lengths(&cycle_starts), !entries.is_empty());
    let current_bleeding_day = latest_start.map_or(0, |s| current_day_from(s, today));
    let trigger_day = primary_starts
        .last()
        .copied()
        .map_or(current_bleeding_day, |s| current_day_from(s, today));
    let stats = CycleStatsDto {
        sorted_bleeding_dates: sorted_dates.iter().map(ToString::to_string).collect(),
        cycle_starts: cycle_starts.iter().map(ToString::to_string).collect(),
        latest_cycle_start_date: latest_start.map(|d| d.to_string()),
        latest_bleeding_date: latest_bleed.map(|d| d.to_string()),
        cycles_tracked: to_u32(cycle_starts.len()),
        avg_period_duration: compute_avg_duration(&effective_dates),
        accuracy_status: accuracy_status.to_owned(),
        accuracy_percent: accuracy_percent.to_owned(),
        current_bleeding_day,
        days_since_last_bleeding: latest_bleed.map(|d| days_since_from(d, today)),
    };
    (stats, trigger_day, effective_dates)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ComputeStatsRequest {
    entries: Vec<DashboardEntryInput>,
    today: String,
}

#[must_use]
pub fn compute_cycle_stats_json_internal(request_json: &str) -> String {
    let Ok(req) = serde_json::from_str::<ComputeStatsRequest>(request_json) else {
        return String::new();
    };
    let today = parse_iso_date(&req.today).unwrap_or_else(|| Zoned::now().date());
    let (stats, _, _) = compute_cycle_stats_internal(&req.entries, today);
    serde_json::to_string(&stats).unwrap_or_default()
}

#[allow(clippy::struct_excessive_bools)]
struct SymptomModeInputs {
    is_amenorrheic: bool,
    has_latest_cycle_start: bool,
    current_bleeding_day: i32,
    bleeding_avg_length: i32,
    is_partner_view: bool,
    share_cycle_phase: bool,
    has_recent_symptom_trigger: bool,
}

fn should_use_symptom_cycle_mode_internal(inp: &SymptomModeInputs) -> bool {
    if inp.is_partner_view && !inp.share_cycle_phase {
        return false;
    }
    if !inp.is_amenorrheic {
        return false;
    }
    if !inp.has_latest_cycle_start {
        return true;
    }
    let safe_len = inp.bleeding_avg_length.clamp(15, 90);
    if inp.current_bleeding_day > safe_len + UNLOGGED_GAP_EXTRA_DAYS {
        return true;
    }
    inp.has_recent_symptom_trigger
        && inp.current_bleeding_day >= safe_len - SYMPTOM_EARLY_TRIGGER_LEAD_DAYS
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct VisualStateDto {
    pub kind: String,
    pub phase: Option<String>,
    pub current_day: Option<i32>,
    pub total_days: Option<i32>,
    pub days_late: Option<i32>,
    pub days_since_last_bleeding: Option<i32>,
    pub is_partner_view: bool,
}

fn non_active_visual_state(
    has_entries: bool,
    has_latest_start: bool,
    is_partner_view: bool,
) -> VisualStateDto {
    let kind = if !has_entries {
        "empty"
    } else if !has_latest_start {
        "awaiting_period"
    } else {
        "not_shared"
    };
    VisualStateDto {
        kind: kind.to_owned(),
        phase: None,
        current_day: None,
        total_days: None,
        days_late: None,
        days_since_last_bleeding: None,
        is_partner_view,
    }
}

fn make_visual_state(kind: &str, is_partner_view: bool) -> VisualStateDto {
    VisualStateDto {
        kind: kind.to_owned(),
        phase: None,
        current_day: None,
        total_days: None,
        days_late: None,
        days_since_last_bleeding: None,
        is_partner_view,
    }
}

fn is_active_bleeding_phase(phase: &str) -> bool {
    phase != "Invalid Date" && phase != "Hidden" && phase != "Unknown"
}

#[allow(clippy::struct_excessive_bools)]
struct VisualStateInputs<'a> {
    is_partner_view: bool,
    share_cycle_phase: bool,
    has_entries: bool,
    phase: &'a str,
    stats: &'a CycleStatsDto,
    bleeding_avg_length: i32,
    use_symptom_mode: bool,
    is_copper_iud: bool,
    is_paused_mode: bool,
    active_pregnancy_day: Option<i32>,
}

fn resolve_override_visual_state(inp: &VisualStateInputs<'_>) -> Option<VisualStateDto> {
    if inp.is_partner_view && !inp.share_cycle_phase {
        return Some(make_visual_state("hidden_by_partner", true));
    }
    if let Some(day) = inp.active_pregnancy_day {
        let mut s = make_visual_state("positive_pregnancy", inp.is_partner_view);
        s.current_day = Some(day);
        return Some(s);
    }
    if inp.is_paused_mode {
        return Some(make_visual_state("predictions_paused", inp.is_partner_view));
    }
    if inp.use_symptom_mode {
        let mut s = make_visual_state("non_bleeding", inp.is_partner_view);
        s.days_since_last_bleeding = inp.stats.days_since_last_bleeding;
        return Some(s);
    }
    None
}

fn resolve_visual_state_internal(inp: &VisualStateInputs<'_>) -> VisualStateDto {
    if let Some(override_state) = resolve_override_visual_state(inp) {
        return override_state;
    }
    if inp.is_copper_iud && inp.stats.latest_cycle_start_date.is_some() {
        let days_late = inp.stats.current_bleeding_day - inp.bleeding_avg_length.clamp(15, 90);
        if days_late >= COPPER_IUD_MISSED_PERIOD_DAYS {
            let mut s = make_visual_state("copper_iud_missed", inp.is_partner_view);
            s.days_late = Some(days_late);
            s.days_since_last_bleeding = inp.stats.days_since_last_bleeding;
            return s;
        }
    }
    if inp.phase == "Unlogged Gap" {
        return make_visual_state("unlogged_gap", inp.is_partner_view);
    }
    if is_active_bleeding_phase(inp.phase) {
        let mut s = make_visual_state("active_bleeding", inp.is_partner_view);
        s.phase = Some(inp.phase.to_owned());
        s.current_day = Some(inp.stats.current_bleeding_day);
        s.total_days = Some(inp.bleeding_avg_length);
        return s;
    }
    non_active_visual_state(
        inp.has_entries,
        inp.stats.latest_cycle_start_date.is_some(),
        inp.is_partner_view,
    )
}

#[derive(Deserialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct PregnancyTestInput {
    pub date: String,
    pub result: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DashboardSnapshotRequest {
    entries: Vec<DashboardEntryInput>,
    #[serde(default)]
    birth_control: Option<BirthControlInput>,
    #[serde(default)]
    pregnancy_tests: Vec<PregnancyTestInput>,
    #[serde(default)]
    is_partner_view: bool,
    #[serde(default)]
    permissions: PartnerPermissions,
    today: String,
}

#[allow(clippy::struct_excessive_bools)]
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DashboardSnapshotResponse {
    average_length: i32,
    variance_days: u32,
    is_irregular: bool,
    cycle_stats: CycleStatsDto,
    current_phase: String,
    use_symptom_cycle_mode: bool,
    symptom_analysis: serde_json::Value,
    is_copper_iud: bool,
    is_amenorrheic: bool,
    suppresses_fertility: bool,
    is_paused_mode: bool,
    has_active_positive_pregnancy: bool,
    visual_state: VisualStateDto,
}

fn is_positive_result(raw: &str) -> bool {
    let norm = raw.trim().to_lowercase();
    norm.starts_with("positive") || norm.starts_with("positivo")
}

fn active_positive_pregnancy_days(
    tests: &[PregnancyTestInput],
    effective_bleed_dates: &[Date],
    today: Date,
    allowed: bool,
) -> Option<i32> {
    if !allowed {
        return None;
    }
    let (latest_date, latest_res) = tests
        .iter()
        .filter_map(|t| parse_iso_date(&t.date).map(|d| (d, t.result.as_str())))
        .filter(|(d, _)| *d <= today)
        .max_by_key(|(d, _)| *d)?;
    if !is_positive_result(latest_res) {
        return None;
    }
    let age_days = days_between(latest_date, today);
    if !(0..=MAX_PREGNANCY_DAYS).contains(&age_days) {
        return None;
    }
    if effective_bleed_dates.iter().any(|&b| b > latest_date) {
        return None;
    }
    i32::try_from(age_days + 1).ok()
}

fn remap_phase_label(
    phase: String,
    use_symptom_mode: bool,
    suppresses_fertility: bool,
    is_irregular: bool,
) -> String {
    if !use_symptom_mode
        && suppresses_fertility
        && matches!(phase.as_str(), "Follicular" | "Ovulation" | "Luteal")
    {
        return "Hormonal Cycle".to_owned();
    }
    if is_irregular && phase == "Ovulation" {
        return "Mid-Cycle".to_owned();
    }
    phase
}

fn empty_symptom_analysis_value() -> serde_json::Value {
    serde_json::to_value(SymptomCycleAnalysis::default()).unwrap_or(serde_json::Value::Null)
}

fn build_symptom_rows(req: &DashboardSnapshotRequest) -> Vec<SymptomRowInput<'_>> {
    // When flow intensity is withheld from Partner, sync_codec redacts every
    // bleeding day (2..=5) to 1. Treat those redacted rows as primary bleeds
    // inside the analyzer so bleeding anchors and PMS lead time match Owner.
    let promote_redacted_flow = req.is_partner_view
        && req.permissions.share_cycle_phase
        && !req.permissions.share_flow_intensity;
    req.entries
        .iter()
        .map(|e| SymptomRowInput {
            date: &e.date,
            intensity: if promote_redacted_flow && e.intensity == 1 {
                2
            } else {
                e.intensity
            },
            pain_level: e.pain_level,
            symptoms: e.symptoms.as_deref(),
        })
        .collect()
}

fn resolve_phase_and_symptoms(
    req: &DashboardSnapshotRequest,
    stats: &CycleStatsDto,
    avg_len: i32,
    is_amenorrheic: bool,
    today: Date,
) -> (String, serde_json::Value, bool, bool) {
    let phase = if req.is_partner_view && !req.permissions.share_cycle_phase {
        "Hidden".to_owned()
    } else if let Some(ref start) = stats.latest_cycle_start_date {
        calculate_phase_internal(start, avg_len, today)
    } else {
        "Hidden".to_owned()
    };
    let include_symptoms = !req.is_partner_view || req.permissions.share_symptoms_moods;
    let can_run_symptom = is_amenorrheic
        && (!req.is_partner_view || (req.permissions.share_cycle_phase && include_symptoms));
    let (analysis_val, has_trigger) = if can_run_symptom {
        let rows = build_symptom_rows(req);
        let analysis = analyze_symptom_cycle_rows(&rows, avg_len, today);
        let trigger = analysis.has_recent_symptom_trigger;
        let val = serde_json::to_value(analysis).unwrap_or_else(|_| empty_symptom_analysis_value());
        (val, trigger)
    } else {
        (empty_symptom_analysis_value(), false)
    };
    (phase, analysis_val, include_symptoms, has_trigger)
}

/// Computes the complete dashboard state in a single coarse-grained Rust call.
#[must_use]
pub fn compute_dashboard_snapshot_internal(request_json: &str) -> String {
    if request_json.is_empty() || request_json.len() > MAX_JNI_INPUT_BYTES * 2 {
        return String::new();
    }
    let Ok(req) = serde_json::from_str::<DashboardSnapshotRequest>(request_json) else {
        return String::new();
    };
    let today = parse_iso_date(&req.today).unwrap_or_else(|| Zoned::now().date());
    let (stats, trigger_day, effective_dates) = compute_cycle_stats_internal(&req.entries, today);
    let (next_cycle, _) = calculate_next_cycle_from_dates(&effective_dates, false, false, today);
    let avg_len = i32::try_from(next_cycle.estimated_length).unwrap_or(28).clamp(15, 90);
    let is_irregular = next_cycle.is_irregular;
    let variance_days = next_cycle.variance_days;
    let bc_type = req.birth_control.as_ref().and_then(|b| b.bc_type.as_deref());
    let bc_active = req.birth_control.as_ref().and_then(|b| b.is_active);
    let is_copper_iud = is_copper_iud_method_internal(bc_type, bc_active);
    let is_amenorrheic = is_amenorrheic_birth_control_internal(bc_type, bc_active);
    let suppresses_fertility = suppresses_fertility_internal(bc_type, bc_active);
    let is_paused_mode = is_paused_mode_internal(bc_type, bc_active);
    let allow_tests = !req.is_partner_view || req.permissions.share_pregnancy_tests;
    let active_pregnancy_day =
        active_positive_pregnancy_days(&req.pregnancy_tests, &effective_dates, today, allow_tests);
    let (raw_phase, symptom_analysis, include_symptoms, has_trigger) =
        resolve_phase_and_symptoms(&req, &stats, avg_len, is_amenorrheic, today);
    let use_symptom_mode = !is_paused_mode
        && active_pregnancy_day.is_none()
        && should_use_symptom_cycle_mode_internal(&SymptomModeInputs {
            is_amenorrheic,
            has_latest_cycle_start: stats.latest_cycle_start_date.is_some(),
            current_bleeding_day: trigger_day,
            bleeding_avg_length: avg_len,
            is_partner_view: req.is_partner_view,
            share_cycle_phase: req.permissions.share_cycle_phase,
            has_recent_symptom_trigger: has_trigger,
        });
    let phase = remap_phase_label(raw_phase, use_symptom_mode, suppresses_fertility, is_irregular);
    let visual_state = resolve_visual_state_internal(&VisualStateInputs {
        is_partner_view: req.is_partner_view,
        share_cycle_phase: req.permissions.share_cycle_phase,
        has_entries: !req.entries.is_empty(),
        phase: &phase,
        stats: &stats,
        bleeding_avg_length: avg_len,
        use_symptom_mode,
        is_copper_iud,
        is_paused_mode,
        active_pregnancy_day,
    });
    serde_json::to_string(&DashboardSnapshotResponse {
        average_length: avg_len,
        variance_days,
        is_irregular,
        cycle_stats: stats,
        current_phase: phase,
        use_symptom_cycle_mode: use_symptom_mode,
        symptom_analysis: if use_symptom_mode && include_symptoms {
            symptom_analysis
        } else {
            empty_symptom_analysis_value()
        },
        is_copper_iud,
        is_amenorrheic,
        suppresses_fertility,
        is_paused_mode,
        has_active_positive_pregnancy: active_pregnancy_day.is_some(),
        visual_state,
    })
    .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_birth_control_classification_excludes_copper_and_unspecified() {
        assert!(is_amenorrheic_birth_control_internal(
            Some("Hormonal IUD (Mirena/Liletta)"),
            Some(true)
        ));
        assert!(is_amenorrheic_birth_control_internal(
            Some("DIU hormonal"),
            None
        ));
        assert!(!is_amenorrheic_birth_control_internal(
            Some("Copper IUD"),
            Some(true)
        ));
        assert!(!is_amenorrheic_birth_control_internal(
            Some("IUD"),
            Some(true)
        ));
        assert!(is_copper_iud_method_internal(Some("DIU de cobre"), Some(true)));
        assert!(!is_copper_iud_method_internal(
            Some("Copper IUD"),
            Some(false)
        ));
    }

    #[test]
    fn test_isolated_spotting_does_not_block_early_symptom_trigger() {
        let req = serde_json::json!({
            "today": "2026-03-01",
            "birthControl": {"type": "Hormonal IUD (Mirena)", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": [
                {"date": "2026-01-01", "intensity": 3},
                {"date": "2026-01-31", "intensity": 3},
                {"date": "2026-02-15", "intensity": 1},
                {"date": "2026-03-01", "intensity": 0, "painLevel": 5, "symptoms": "Cramps"}
            ]
        })
        .to_string();
        let snap: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req)).unwrap();
        assert_eq!(snap["useSymptomCycleMode"], true);
        assert_eq!(snap["visualState"]["kind"], "non_bleeding");
        assert_eq!(snap["symptomAnalysis"]["hasRecentSymptomTrigger"], true);
    }

    #[test]
    fn test_partner_without_symptoms_permission_cannot_trigger_early_mode() {
        let req = serde_json::json!({
            "today": "2026-02-27",
            "birthControl": {"type": "Hormonal IUD (Mirena)", "isActive": true},
            "isPartnerView": true,
            "permissions": {"share_cycle_phase": true, "share_symptoms_moods": false},
            "entries": [
                {"date": "2026-01-01", "intensity": 3},
                {"date": "2026-01-30", "intensity": 3},
                {"date": "2026-02-27", "intensity": 0, "painLevel": 6, "symptoms": "Cramps"}
            ]
        })
        .to_string();
        let snap: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req)).unwrap();
        assert_eq!(snap["useSymptomCycleMode"], false);
        assert_eq!(snap["symptomAnalysis"]["episodesTracked"], 0);
    }

    #[test]
    fn test_partner_with_redacted_flow_preserves_bleeding_anchors_and_lead_time() {
        let req = serde_json::json!({
            "today": "2026-04-05",
            "birthControl": {"type": "Hormonal IUD (Mirena)", "isActive": true},
            "isPartnerView": true,
            "permissions": {
                "share_cycle_phase": true,
                "share_flow_intensity": false,
                "share_symptoms_moods": true,
                "share_birth_control": true
            },
            "entries": [
                {"date": "2026-01-03", "intensity": 0, "painLevel": 4, "symptoms": "Cramps"},
                {"date": "2026-01-05", "intensity": 1},
                {"date": "2026-02-01", "intensity": 0, "painLevel": 5, "symptoms": "Cramps"},
                {"date": "2026-03-02", "intensity": 1},
                {"date": "2026-04-01", "intensity": 0, "painLevel": 5, "symptoms": "Cramps"}
            ]
        })
        .to_string();
        let snap: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req)).unwrap();
        assert_eq!(snap["useSymptomCycleMode"], true);
        assert_eq!(snap["visualState"]["kind"], "non_bleeding");
        assert_eq!(snap["symptomAnalysis"]["bleedingAnchors"], 2);
        assert_eq!(snap["symptomAnalysis"]["symptomOnlyAnchors"], 2);
        assert_eq!(snap["symptomAnalysis"]["pmsLeadDays"], 2);
        assert_eq!(snap["symptomAnalysis"]["confidence"], "High");
    }

    #[test]
    fn test_hormonal_contraceptives_and_pause_mode_classification() {
        let cases = [
            ("Combined Oral Pill", Some(true), false, true, false),
            ("Mini-Pill", Some(true), false, true, false),
            ("Contraceptive Patch", Some(true), false, true, false),
            ("Vaginal Ring", Some(true), false, true, false),
            ("Hormonal IUD (Mirena/Liletta)", Some(true), true, true, false),
            ("Arm Implant", Some(true), true, true, false),
            ("Contraceptive Injection", Some(true), true, true, false),
            (
                "Pause Predictions (Postpartum / Amenorrhea)",
                Some(true),
                false,
                true,
                true,
            ),
            ("Copper IUD", Some(true), false, false, false),
            ("Barrier Methods", Some(true), false, false, false),
            ("None", Some(true), false, false, false),
            ("Combined Oral Pill", Some(false), false, false, false),
        ];
        for (bc_type, is_active, exp_amen, exp_supp, exp_pause) in cases {
            let req = serde_json::json!({"type": bc_type, "isActive": is_active}).to_string();
            let out: serde_json::Value =
                serde_json::from_str(&classify_birth_control_internal(&req)).unwrap();
            assert_eq!(out["isAmenorrheic"], exp_amen, "{bc_type} isAmenorrheic");
            assert_eq!(
                out["suppressesFertility"], exp_supp,
                "{bc_type} suppressesFertility"
            );
            assert_eq!(out["isPausedMode"], exp_pause, "{bc_type} isPausedMode");
        }
    }

    #[test]
    fn test_positive_pregnancy_test_pauses_alerts_until_negative_or_subsequent_bleed() {
        let base_entries = serde_json::json!([
            {"date": "2026-01-01", "intensity": 3},
            {"date": "2026-01-29", "intensity": 3}
        ]);
        let req_pos = serde_json::json!({
            "today": "2026-03-19",
            "birthControl": {"type": "Copper IUD", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": base_entries,
            "pregnancyTests": [{"date": "2026-03-05", "result": "Positive"}]
        })
        .to_string();
        let snap_pos: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req_pos)).unwrap();
        assert_eq!(snap_pos["visualState"]["kind"], "positive_pregnancy");
        assert_eq!(snap_pos["visualState"]["currentDay"], 15);
        assert_eq!(snap_pos["hasActivePositivePregnancy"], true);

        let req_neg = serde_json::json!({
            "today": "2026-03-19",
            "birthControl": {"type": "Copper IUD", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": base_entries,
            "pregnancyTests": [
                {"date": "2026-03-05", "result": "Positive"},
                {"date": "2026-03-10", "result": "Negative"}
            ]
        })
        .to_string();
        let snap_neg: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req_neg)).unwrap();
        assert_eq!(snap_neg["visualState"]["kind"], "copper_iud_missed");
        assert_eq!(snap_neg["hasActivePositivePregnancy"], false);

        let req_bleed = serde_json::json!({
            "today": "2026-03-19",
            "birthControl": {"type": "Copper IUD", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": [
                {"date": "2026-01-01", "intensity": 3},
                {"date": "2026-01-29", "intensity": 3},
                {"date": "2026-03-15", "intensity": 3}
            ],
            "pregnancyTests": [{"date": "2026-03-05", "result": "Positive"}]
        })
        .to_string();
        let snap_bleed: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req_bleed)).unwrap();
        assert_eq!(snap_bleed["visualState"]["kind"], "active_bleeding");
        assert_eq!(snap_bleed["hasActivePositivePregnancy"], false);

        let req_partner_hidden = serde_json::json!({
            "today": "2026-03-19",
            "birthControl": {"type": "Copper IUD", "isActive": true},
            "isPartnerView": true,
            "permissions": {"share_cycle_phase": true, "share_pregnancy_tests": false},
            "entries": base_entries,
            "pregnancyTests": [{"date": "2026-03-05", "result": "Positive"}]
        })
        .to_string();
        let snap_partner: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req_partner_hidden))
                .unwrap();
        assert_eq!(snap_partner["visualState"]["kind"], "copper_iud_missed");
        assert_eq!(snap_partner["hasActivePositivePregnancy"], false);
    }

    #[test]
    fn test_pause_mode_returns_predictions_paused_visual_state() {
        let req = serde_json::json!({
            "today": "2026-03-19",
            "birthControl": {"type": "Pause Predictions (Postpartum / Amenorrhea)", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": [
                {"date": "2026-01-01", "intensity": 3},
                {"date": "2026-01-29", "intensity": 3}
            ]
        })
        .to_string();
        let snap: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req)).unwrap();
        assert_eq!(snap["isPausedMode"], true);
        assert_eq!(snap["suppressesFertility"], true);
        assert_eq!(snap["visualState"]["kind"], "predictions_paused");
    }

    #[test]
    fn test_chc_pill_maps_ovulation_phase_label_to_hormonal_cycle_and_exposes_variance() {
        let req = serde_json::json!({
            "today": "2026-03-11",
            "birthControl": {"type": "Combined Oral Pill", "isActive": true},
            "isPartnerView": false,
            "permissions": {},
            "entries": [
                {"date": "2026-01-01", "intensity": 3},
                {"date": "2026-01-29", "intensity": 3},
                {"date": "2026-02-26", "intensity": 3}
            ]
        })
        .to_string();
        let snap: serde_json::Value =
            serde_json::from_str(&compute_dashboard_snapshot_internal(&req)).unwrap();
        assert_eq!(snap["suppressesFertility"], true);
        assert_eq!(snap["currentPhase"], "Hormonal Cycle");
        assert_eq!(snap["visualState"]["phase"], "Hormonal Cycle");
        assert!(snap["varianceDays"].as_u64().is_some());
    }
}
