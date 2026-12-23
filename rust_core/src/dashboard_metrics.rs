use jiff::{civil::Date, Zoned};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;

use crate::crypto::MAX_JNI_INPUT_BYTES;
use crate::domain::{
    calculate_next_cycle_at_date, calculate_phase_internal, PartnerPermissions,
};
use crate::symptom_cycle::{analyze_symptom_cycle_at_date, SymptomCycleAnalysis};

const CLUSTER_GAP_DAYS: i64 = 7;
const UNLOGGED_GAP_EXTRA_DAYS: i32 = 14;
const SYMPTOM_EARLY_TRIGGER_LEAD_DAYS: i32 = 3;
const COPPER_IUD_MISSED_PERIOD_DAYS: i32 = 7;
const MIN_VALID_CYCLE_DAYS: i64 = 15;
const MAX_VALID_CYCLE_DAYS: i64 = 90;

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

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct BirthControlInput {
    #[serde(default, alias = "type")]
    pub bc_type: Option<String>,
    #[serde(default)]
    pub is_active: Option<bool>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BirthControlClassification {
    pub is_copper_iud: bool,
    pub is_amenorrheic: bool,
}

#[must_use]
pub fn classify_birth_control_internal(input_json: &str) -> String {
    let input: BirthControlInput = serde_json::from_str(input_json).unwrap_or_default();
    let result = BirthControlClassification {
        is_copper_iud: is_copper_iud_method_internal(input.bc_type.as_deref(), input.is_active),
        is_amenorrheic: is_amenorrheic_birth_control_internal(
            input.bc_type.as_deref(),
            input.is_active,
        ),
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
) -> (CycleStatsDto, i32) {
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
    let cycle_starts = cluster_starts_by_prev_gap(&sorted_dates);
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
        avg_period_duration: compute_avg_duration(&sorted_dates),
        accuracy_status: accuracy_status.to_owned(),
        accuracy_percent: accuracy_percent.to_owned(),
        current_bleeding_day,
        days_since_last_bleeding: latest_bleed.map(|d| days_since_from(d, today)),
    };
    (stats, trigger_day)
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
    let (stats, _) = compute_cycle_stats_internal(&req.entries, today);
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
}

fn resolve_visual_state_internal(inp: &VisualStateInputs<'_>) -> VisualStateDto {
    if inp.is_partner_view && !inp.share_cycle_phase {
        return make_visual_state("hidden_by_partner", true);
    }
    if inp.use_symptom_mode {
        let mut s = make_visual_state("non_bleeding", inp.is_partner_view);
        s.days_since_last_bleeding = inp.stats.days_since_last_bleeding;
        return s;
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

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DashboardSnapshotRequest {
    entries: Vec<DashboardEntryInput>,
    #[serde(default)]
    birth_control: Option<BirthControlInput>,
    #[serde(default)]
    is_partner_view: bool,
    #[serde(default)]
    permissions: PartnerPermissions,
    today: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NextCycleWire {
    #[serde(default = "default_28")]
    estimated_length: i32,
    #[serde(default)]
    is_irregular: bool,
}

const fn default_28() -> i32 {
    28
}

#[allow(clippy::struct_excessive_bools)]
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DashboardSnapshotResponse {
    average_length: i32,
    is_irregular: bool,
    cycle_stats: CycleStatsDto,
    current_phase: String,
    use_symptom_cycle_mode: bool,
    symptom_analysis: serde_json::Value,
    is_copper_iud: bool,
    is_amenorrheic: bool,
    visual_state: VisualStateDto,
}

fn compute_bleeding_avg_and_irregular(entries: &[DashboardEntryInput], today: Date) -> (i32, bool) {
    let entries_json = serde_json::to_string(entries).unwrap_or_default();
    let pred_json = calculate_next_cycle_at_date(&entries_json, today);
    let parsed: NextCycleWire = serde_json::from_str(&pred_json).unwrap_or(NextCycleWire {
        estimated_length: 28,
        is_irregular: false,
    });
    (parsed.estimated_length.clamp(15, 90), parsed.is_irregular)
}

fn empty_symptom_analysis_value() -> serde_json::Value {
    serde_json::to_value(SymptomCycleAnalysis::default()).unwrap_or(serde_json::Value::Null)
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
        let history_json = serde_json::to_string(&req.entries).unwrap_or_default();
        let bleed_date = stats.latest_bleeding_date.as_deref().unwrap_or("");
        let out = analyze_symptom_cycle_at_date(&history_json, bleed_date, avg_len, today);
        let parsed: serde_json::Value =
            serde_json::from_str(&out).unwrap_or_else(|_| empty_symptom_analysis_value());
        let trigger = parsed["hasRecentSymptomTrigger"]
            .as_bool()
            .unwrap_or(false);
        (parsed, trigger)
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
    let (stats, trigger_day) = compute_cycle_stats_internal(&req.entries, today);
    let (avg_len, is_irregular) = compute_bleeding_avg_and_irregular(&req.entries, today);
    let bc_type = req.birth_control.as_ref().and_then(|b| b.bc_type.as_deref());
    let bc_active = req.birth_control.as_ref().and_then(|b| b.is_active);
    let is_copper_iud = is_copper_iud_method_internal(bc_type, bc_active);
    let is_amenorrheic = is_amenorrheic_birth_control_internal(bc_type, bc_active);
    let (phase, symptom_analysis, include_symptoms, has_trigger) =
        resolve_phase_and_symptoms(&req, &stats, avg_len, is_amenorrheic, today);
    let use_symptom_mode = should_use_symptom_cycle_mode_internal(&SymptomModeInputs {
        is_amenorrheic,
        has_latest_cycle_start: stats.latest_cycle_start_date.is_some(),
        current_bleeding_day: trigger_day,
        bleeding_avg_length: avg_len,
        is_partner_view: req.is_partner_view,
        share_cycle_phase: req.permissions.share_cycle_phase,
        has_recent_symptom_trigger: has_trigger,
    });
    let visual_state = resolve_visual_state_internal(&VisualStateInputs {
        is_partner_view: req.is_partner_view,
        share_cycle_phase: req.permissions.share_cycle_phase,
        has_entries: !req.entries.is_empty(),
        phase: &phase,
        stats: &stats,
        bleeding_avg_length: avg_len,
        use_symptom_mode,
        is_copper_iud,
    });
    serde_json::to_string(&DashboardSnapshotResponse {
        average_length: avg_len,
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
}
