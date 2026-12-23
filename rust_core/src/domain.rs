use base64::{engine::general_purpose, Engine as _};
use jiff::{civil::Date, ToSpan, Zoned};
use serde::{de::DeserializeOwned, Deserialize, Serialize};
use std::sync::Mutex;
use zeroize::Zeroizing;

use crate::prediction_engine;

const fn default_true() -> bool {
    true
}

#[allow(clippy::struct_excessive_bools)]
#[derive(Serialize, Deserialize, Default, Clone, Copy, Debug, PartialEq, Eq)]
pub struct PartnerPermissions {
    #[serde(rename = "share_cycle_phase", alias = "shareCyclePhase", default)]
    pub share_cycle_phase: bool,
    #[serde(rename = "share_flow_intensity", alias = "shareFlowIntensity", default)]
    pub share_flow_intensity: bool,
    #[serde(rename = "share_symptoms_moods", alias = "shareSymptomsMoods", default)]
    pub share_symptoms_moods: bool,
    #[serde(rename = "share_birth_control", alias = "shareBirthControl", default)]
    pub share_birth_control: bool,
    #[serde(rename = "share_pregnancy_tests", alias = "sharePregnancyTests", default)]
    pub share_pregnancy_tests: bool,
    #[serde(rename = "share_sexual_activity", alias = "shareSexualActivity", default)]
    pub share_sexual_activity: bool,
    #[serde(rename = "share_notes", alias = "shareNotes", default)]
    pub share_notes: bool,
    #[serde(rename = "share_reminders", alias = "shareReminders", default)]
    pub share_reminders: bool,
}

impl PartnerPermissions {
    #[must_use]
    pub const fn none() -> Self {
        Self {
            share_cycle_phase: false,
            share_flow_intensity: false,
            share_symptoms_moods: false,
            share_birth_control: false,
            share_pregnancy_tests: false,
            share_sexual_activity: false,
            share_notes: false,
            share_reminders: false,
        }
    }

    #[must_use]
    pub const fn from_bitmask(mask: i32) -> Self {
        Self {
            share_cycle_phase: (mask & 0x01) != 0,
            share_flow_intensity: (mask & 0x02) != 0,
            share_symptoms_moods: (mask & 0x04) != 0,
            share_sexual_activity: (mask & 0x08) != 0,
            share_birth_control: (mask & 0x10) != 0,
            share_pregnancy_tests: (mask & 0x20) != 0,
            share_notes: (mask & 0x40) != 0,
            share_reminders: (mask & 0x80) != 0,
        }
    }
}

#[derive(Deserialize)]
#[serde(untagged)]
enum PermissionsWire {
    Bitmask(i32),
    Object(PartnerPermissions),
}

/// Deserializes `PartnerPermissions` from either a JSON object or a legacy integer bitmask.
///
/// # Errors
/// Returns a Serde deserialization error if the JSON token is neither null, an integer, nor a valid permissions object.
pub fn deserialize_permissions<'de, D>(
    deserializer: D,
) -> Result<Option<PartnerPermissions>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let wire = Option::<PermissionsWire>::deserialize(deserializer)?;
    Ok(wire.map(|w| match w {
        PermissionsWire::Bitmask(mask) => PartnerPermissions::from_bitmask(mask),
        PermissionsWire::Object(perms) => perms,
    }))
}

pub static PARTNER_PERMISSIONS: Mutex<PartnerPermissions> =
    Mutex::new(PartnerPermissions::none());

pub fn save_partner_permissions_internal(perms: PartnerPermissions) {
    let mut guard = match PARTNER_PERMISSIONS.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    *guard = perms;
}

#[must_use]
pub fn get_partner_permissions_internal() -> PartnerPermissions {
    let guard = match PARTNER_PERMISSIONS.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    *guard
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SyncEntry {
    pub date: String,
    pub intensity: i32,
    #[serde(default)]
    pub notes: Option<String>,
    #[serde(rename = "sexualRelations", alias = "sexual_relations", default)]
    pub sexual_relations: Option<String>,
    #[serde(rename = "painLevel", alias = "pain_level", default)]
    pub pain_level: Option<i32>,
    #[serde(default)]
    pub symptoms: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SyncBirthControl {
    #[serde(rename = "type")]
    pub r#type: String,
    #[serde(rename = "isActive", alias = "is_active", default = "default_true")]
    pub is_active: bool,
    #[serde(
        rename = "reminderTime",
        alias = "reminder_time",
        default,
        skip_serializing_if = "Option::is_none"
    )]
    pub reminder_time: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SyncPregnancyTest {
    pub date: String,
    pub result: String,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SyncReminder {
    #[serde(rename = "type")]
    pub r#type: String,
    #[serde(default)]
    pub frequency: String,
    #[serde(rename = "timeOfDay", alias = "time_of_day", default)]
    pub time_of_day: Option<String>,
    #[serde(rename = "nextDate", alias = "next_date", default)]
    pub next_date: Option<String>,
    #[serde(rename = "isActive", alias = "is_active", default = "default_true")]
    pub is_active: bool,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct SyncPayload {
    #[serde(rename = "lastUpdated", alias = "last_updated")]
    pub last_updated: i64,
    #[serde(rename = "birthControl", alias = "birth_control", default)]
    pub birth_control: Option<SyncBirthControl>,
    #[serde(default)]
    pub entries: Vec<SyncEntry>,
    #[serde(default)]
    pub reminders: Vec<SyncReminder>,
    #[serde(rename = "pregnancyTests", alias = "pregnancy_tests", default)]
    pub pregnancy_tests: Vec<SyncPregnancyTest>,
    #[serde(
        rename = "partnerPermissions",
        alias = "partner_permissions",
        deserialize_with = "deserialize_permissions",
        default
    )]
    pub partner_permissions: Option<PartnerPermissions>,
}

pub(crate) fn parse_iso_date(s: &str) -> Option<Date> {
    if s.len() != 10 {
        return None;
    }
    s.parse::<Date>().ok()
}

pub(crate) fn days_between(start: Date, end: Date) -> i64 {
    start.until(end).map_or(0, |span| i64::from(span.get_days()))
}

fn add_days(date: Date, days: i64) -> Option<Date> {
    date.checked_add(days.days()).ok()
}

/// Returns the clinically calibrated luteal phase duration (Bull et al., 2019).
#[must_use]
pub const fn calibrated_luteal_days(estimated_cycle_len: u32) -> i64 {
    match estimated_cycle_len {
        0..=23 => 11,
        24..=26 => 12,
        27..=31 => 13,
        _ => 14,
    }
}

/// Maps a 1-based cycle day to its cycle phase label without modulo wrapping overdue cycles.
fn classify_cycle_day(day: i64, cycle_len: u32) -> &'static str {
    let cycle_len_i64 = i64::from(cycle_len);
    if day <= cycle_len_i64 {
        let ovulation_day = (cycle_len_i64 - calibrated_luteal_days(cycle_len)).max(6);
        if day <= 5 {
            "Menstrual"
        } else if day < ovulation_day - 3 {
            "Follicular"
        } else if day <= ovulation_day + 1 {
            "Ovulation"
        } else {
            "Luteal"
        }
    } else if day <= cycle_len_i64 + 14 {
        "Luteal"
    } else {
        "Unlogged Gap"
    }
}

#[must_use]
pub fn calculate_phase_internal(
    last_period_date: &str,
    avg_cycle_length: i32,
    today: Date,
) -> String {
    if last_period_date.is_empty() || last_period_date.len() > 64 {
        return "Unknown".to_string();
    }
    let Some(parsed_date) = parse_iso_date(last_period_date) else {
        return "Unknown".to_string();
    };
    let cycle_len = u32::try_from(avg_cycle_length.clamp(15, 90)).unwrap_or(28);
    let diff = days_between(parsed_date, today);
    if diff < 0 {
        return "Unknown".to_string();
    }
    classify_cycle_day(diff + 1, cycle_len).to_string()
}

#[must_use]
pub fn predict_next_period_internal(last_period_date: &str, avg_cycle_length: i32) -> String {
    if last_period_date.is_empty() || last_period_date.len() > 64 {
        return String::new();
    }
    let Some(parsed_date) = parse_iso_date(last_period_date) else {
        return String::new();
    };
    let cycle_length = i64::from(avg_cycle_length.clamp(15, 90));
    add_days(parsed_date, cycle_length).map_or_else(String::new, |d| d.to_string())
}

/// Computes the rounded average period duration in days, clamped to `1..=10` (default `5`).
#[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
fn compute_avg_period_days(durations: &[u32]) -> u32 {
    if durations.is_empty() {
        return 5;
    }
    let count = f64::from(u32::try_from(durations.len()).unwrap_or(u32::MAX));
    let sum: f64 = durations.iter().copied().map(f64::from).sum();
    (sum / count).round().clamp(1.0, 10.0) as u32
}

/// Computes valid inter-cycle lengths in days (`15..=120`) from consecutive cycle start dates.
fn compute_cycle_lengths(cycle_starts: &[Date]) -> Vec<u32> {
    cycle_starts
        .windows(2)
        .filter_map(|w| {
            let diff = days_between(w[0], w[1]);
            if (15..=120).contains(&diff) {
                u32::try_from(diff).ok()
            } else {
                None
            }
        })
        .collect()
}

/// Groups sorted, deduplicated bleeding dates into period clusters (>7 day gap starts a new cycle)
/// and returns `(cycle_starts, cycle_lengths, avg_period_days)`.
#[must_use]
pub fn extract_cycle_starts_and_lengths(
    sorted_bleeding_dates: &[Date],
) -> (Vec<Date>, Vec<u32>, u32) {
    if sorted_bleeding_dates.is_empty() {
        return (Vec::new(), Vec::new(), 5);
    }

    let mut cycle_starts = vec![sorted_bleeding_dates[0]];
    let mut cluster_durations: Vec<u32> = Vec::new();
    let mut cluster_start = sorted_bleeding_dates[0];
    let mut prev_date = sorted_bleeding_dates[0];

    for &date in sorted_bleeding_dates.iter().skip(1) {
        if days_between(prev_date, date) > 7 {
            let duration = u32::try_from(days_between(cluster_start, prev_date) + 1).unwrap_or(1);
            cluster_durations.push(duration);
            cycle_starts.push(date);
            cluster_start = date;
        }
        prev_date = date;
    }
    let last_duration = u32::try_from(days_between(cluster_start, prev_date) + 1).unwrap_or(1);
    cluster_durations.push(last_duration);

    let avg_period_days = compute_avg_period_days(&cluster_durations);
    let lengths = compute_cycle_lengths(&cycle_starts);
    (cycle_starts, lengths, avg_period_days)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct NextCycleResult {
    expected_period_days: Vec<String>,
    fertile_window: Vec<String>,
    current_day_of_cycle: i64,
    estimated_length: u32,
    is_irregular: bool,
}

impl Default for NextCycleResult {
    fn default() -> Self {
        Self {
            expected_period_days: Vec::new(),
            fertile_window: Vec::new(),
            current_day_of_cycle: 1,
            estimated_length: 28,
            is_irregular: false,
        }
    }
}

#[derive(Deserialize)]
struct BleedingRow<'a> {
    #[serde(borrow)]
    date: &'a str,
    intensity: i32,
}

/// Parses, filters (`intensity > 0`), sorts ascending, and deduplicates bleeding dates from JSON.
fn parse_sorted_bleeding_dates(history_json: &str) -> Vec<Date> {
    if history_json.is_empty() || history_json.len() > crate::crypto::MAX_JNI_INPUT_BYTES {
        return Vec::new();
    }
    let Ok(rows) = serde_json::from_str::<Vec<BleedingRow<'_>>>(history_json) else {
        return Vec::new();
    };
    let mut dates: Vec<Date> = rows
        .into_iter()
        .filter(|r| r.intensity > 0)
        .filter_map(|r| parse_iso_date(r.date))
        .collect();
    dates.sort_unstable();
    dates.dedup();
    dates
}

/// Advances `first_projected_start` into the upcoming cycle when `days_elapsed` exceeds `estimated_length + 14`.
fn compute_first_projected_start(
    latest_start: Date,
    reference_date: Date,
    estimated_length: i64,
) -> Option<Date> {
    let days_elapsed = days_between(latest_start, reference_date);
    let offset = if days_elapsed > estimated_length + 14 {
        let cycles_ahead = (days_elapsed / estimated_length) + 1;
        cycles_ahead * estimated_length
    } else {
        estimated_length
    };
    add_days(latest_start, offset)
}

/// Formats sorted, deduplicated `Date` entries as `YYYY-MM-DD` strings.
fn format_sorted_dates(mut dates: Vec<Date>) -> Vec<String> {
    dates.sort_unstable();
    dates.dedup();
    dates.into_iter().map(|d| d.to_string()).collect()
}

/// Builds 2 consecutive projected cycles of expected period days and calibrated fertile windows.
fn build_projected_windows(
    first_projected_start: Date,
    estimated_length: u32,
    avg_period_days: u32,
    prediction: &prediction_engine::CyclePrediction,
) -> (Vec<String>, Vec<String>) {
    let mut expected_dates = Vec::new();
    let mut fertile_dates = Vec::new();
    let luteal_days = calibrated_luteal_days(estimated_length);
    let extra_spread = if prediction.is_irregular || prediction.variance_days >= 2 {
        i64::from(prediction.variance_days.min(2))
    } else {
        0
    };

    for cycle_offset in 0..=1_i64 {
        let Some(proj_start) =
            add_days(first_projected_start, cycle_offset * i64::from(estimated_length))
        else {
            continue;
        };
        for d in 0..i64::from(avg_period_days) {
            if let Some(day) = add_days(proj_start, d) {
                expected_dates.push(day);
            }
        }
        if let Some(ovulation_date) = add_days(proj_start, -luteal_days) {
            for d in (-5 - extra_spread)..=extra_spread {
                if let Some(day) = add_days(ovulation_date, d) {
                    fertile_dates.push(day);
                }
            }
        }
    }

    (
        format_sorted_dates(expected_dates),
        format_sorted_dates(fertile_dates),
    )
}

#[must_use]
pub fn analyze_cycle_history_internal(dates_csv: &str) -> String {
    if dates_csv.is_empty() || dates_csv.len() > 1024 * 64 {
        return serde_json::to_string(&prediction_engine::predict_irregular_cycle(&[]))
            .unwrap_or_default();
    }
    let mut dates: Vec<Date> = dates_csv
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .filter_map(parse_iso_date)
        .collect();
    dates.sort_unstable();
    dates.dedup();

    let (_, lengths, _) = extract_cycle_starts_and_lengths(&dates);
    let prediction = prediction_engine::predict_irregular_cycle(&lengths);
    serde_json::to_string(&prediction).unwrap_or_default()
}

/// Calculates next-cycle predictions relative to an explicit `reference_date`.
#[must_use]
pub fn calculate_next_cycle_at_date(history_json: &str, reference_date: Date) -> String {
    let dates = parse_sorted_bleeding_dates(history_json);
    let (cycle_starts, lengths, avg_period_days) = extract_cycle_starts_and_lengths(&dates);
    let Some(&latest_start) = cycle_starts.last() else {
        return serde_json::to_string(&NextCycleResult::default()).unwrap_or_default();
    };

    let prediction = prediction_engine::predict_irregular_cycle(&lengths);
    let estimated_length = prediction.estimated_length_days.clamp(21, 60);
    let current_day = (days_between(latest_start, reference_date) + 1).max(1);
    let Some(first_projected_start) =
        compute_first_projected_start(latest_start, reference_date, i64::from(estimated_length))
    else {
        return serde_json::to_string(&NextCycleResult::default()).unwrap_or_default();
    };
    let (expected_period_days, fertile_window) =
        build_projected_windows(first_projected_start, estimated_length, avg_period_days, &prediction);

    let res = NextCycleResult {
        expected_period_days,
        fertile_window,
        current_day_of_cycle: current_day,
        estimated_length,
        is_irregular: prediction.is_irregular,
    };
    serde_json::to_string(&res).unwrap_or_default()
}

#[must_use]
pub fn calculate_next_cycle_native_internal(history_json: &str) -> String {
    calculate_next_cycle_at_date(history_json, Zoned::now().date())
}

/// Filters and redacts cycle entries according to the active `PartnerPermissions`.
fn filter_entries_for_partner(entries_json: &str, perms: PartnerPermissions) -> Vec<SyncEntry> {
    let can_share_any = perms.share_cycle_phase
        || perms.share_flow_intensity
        || perms.share_symptoms_moods
        || perms.share_sexual_activity
        || perms.share_notes;
    if !can_share_any {
        return Vec::new();
    }
    let raw_entries: Vec<SyncEntry> = serde_json::from_str(entries_json).unwrap_or_default();
    raw_entries
        .into_iter()
        .map(|mut e| {
            if !perms.share_flow_intensity {
                e.intensity = 0;
            }
            if !perms.share_symptoms_moods {
                e.symptoms = None;
                e.pain_level = None;
            }
            if !perms.share_notes {
                e.notes = None;
            }
            if !perms.share_sexual_activity {
                e.sexual_relations = None;
            }
            e
        })
        .collect()
}

fn parse_gated_json<T: DeserializeOwned>(allowed: bool, raw: Option<&Zeroizing<String>>) -> Option<T> {
    if !allowed {
        return None;
    }
    raw.and_then(|s| serde_json::from_str(s).ok())
}

fn parse_gated_vec<T: DeserializeOwned>(allowed: bool, raw: Option<&Zeroizing<String>>) -> Vec<T> {
    if !allowed {
        return Vec::new();
    }
    raw.and_then(|s| serde_json::from_str(s).ok())
        .unwrap_or_default()
}

fn decode_and_encrypt_payload(
    payload: &SyncPayload,
    partner_id: &str,
    shared_key_base64: &str,
) -> Vec<u8> {
    let Ok(serialized) = serde_json::to_string(payload) else {
        return Vec::new();
    };
    let json_str = Zeroizing::new(serialized);
    let Ok(raw_key) = general_purpose::STANDARD.decode(shared_key_base64) else {
        return Vec::new();
    };
    let key_vec = Zeroizing::new(raw_key);
    if key_vec.len() != 32 {
        return Vec::new();
    }
    crate::crypto::encrypt_data(&json_str, partner_id, &key_vec)
}

#[must_use]
pub fn generate_filtered_payload_with_extras_internal(
    last_updated: i64,
    birth_control_json: Option<String>,
    entries_json: String,
    reminders_json: Option<String>,
    pregnancy_tests_json: Option<String>,
    partner_id: &str,
    shared_key_base64: &str,
) -> Vec<u8> {
    let entries_json = Zeroizing::new(entries_json);
    let birth_control_json = birth_control_json.map(Zeroizing::new);
    let reminders_json = reminders_json.map(Zeroizing::new);
    let pregnancy_tests_json = pregnancy_tests_json.map(Zeroizing::new);

    if entries_json.len() > crate::crypto::MAX_JNI_INPUT_BYTES
        || partner_id.len() > 256
        || shared_key_base64.len() > 256
    {
        return Vec::new();
    }

    let perms = get_partner_permissions_internal();
    let payload = SyncPayload {
        last_updated,
        birth_control: parse_gated_json(perms.share_birth_control, birth_control_json.as_ref()),
        entries: filter_entries_for_partner(&entries_json, perms),
        reminders: parse_gated_vec(perms.share_reminders, reminders_json.as_ref()),
        pregnancy_tests: parse_gated_vec(perms.share_pregnancy_tests, pregnancy_tests_json.as_ref()),
        partner_permissions: Some(perms),
    };

    decode_and_encrypt_payload(&payload, partner_id, shared_key_base64)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::{decrypt_payload_internal, generate_random_key_internal};
    use crate::tests::TEST_MUTEX;
    use jiff::civil::date;

    #[test]
    fn test_analyze_cycle_history_descending_multiday_csv_returns_30() {
        let csv = "2026-03-05,2026-03-04,2026-03-03,2026-03-02,2026-02-03,2026-02-02,2026-02-01,2026-01-31,2026-01-04,2026-01-03,2026-01-02,2026-01-01";
        let res_json = analyze_cycle_history_internal(csv);
        let pred: prediction_engine::CyclePrediction = serde_json::from_str(&res_json).unwrap();
        assert_eq!(pred.estimated_length_days, 30);
        assert!(!pred.is_irregular);
    }

    #[test]
    fn test_calculate_next_cycle_at_date_ignores_zero_intensity_and_computes_windows() {
        let history_json = r#"[
            {"date":"2026-02-15","intensity":0,"notes":"ovulation check-in"},
            {"date":"2026-02-03","intensity":2},
            {"date":"2026-02-02","intensity":4},
            {"date":"2026-02-01","intensity":5},
            {"date":"2026-01-31","intensity":3},
            {"date":"2026-01-04","intensity":1},
            {"date":"2026-01-03","intensity":3},
            {"date":"2026-01-02","intensity":4},
            {"date":"2026-01-01","intensity":3},
            {"date":"2026-01-18","intensity":0}
        ]"#;
        let ref_date = date(2026, 2, 10);
        let res_json = calculate_next_cycle_at_date(history_json, ref_date);
        let parsed: serde_json::Value = serde_json::from_str(&res_json).unwrap();

        assert_eq!(parsed["currentDayOfCycle"], 11);
        assert_eq!(parsed["estimatedLength"], 29);
        assert_eq!(parsed["isIrregular"], false);

        let expected_days: Vec<&str> = parsed["expectedPeriodDays"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(
            expected_days,
            vec![
                "2026-03-01", "2026-03-02", "2026-03-03", "2026-03-04",
                "2026-03-30", "2026-03-31", "2026-04-01", "2026-04-02"
            ]
        );

        let fertile_days: Vec<&str> = parsed["fertileWindow"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(fertile_days.len(), 12);
        assert_eq!(
            fertile_days,
            vec![
                "2026-02-11",
                "2026-02-12",
                "2026-02-13",
                "2026-02-14",
                "2026-02-15",
                "2026-02-16",
                "2026-03-12",
                "2026-03-13",
                "2026-03-14",
                "2026-03-15",
                "2026-03-16",
                "2026-03-17"
            ]
        );
    }

    #[test]
    fn test_calculate_next_cycle_at_date_malformed_empty_and_zero_intensity_safety() {
        let ref_date = date(2026, 2, 10);
        let cases = [
            "",
            "{not valid json",
            "[]",
            r#"[{"date":"2026-02-01","intensity":0,"notes":"cramps"}]"#,
        ];
        for input in cases {
            let res = calculate_next_cycle_at_date(input, ref_date);
            let parsed: serde_json::Value = serde_json::from_str(&res).unwrap();
            assert_eq!(parsed["expectedPeriodDays"], serde_json::json!([]));
            assert_eq!(parsed["fertileWindow"], serde_json::json!([]));
            assert_eq!(parsed["currentDayOfCycle"], 1);
            assert_eq!(parsed["estimatedLength"], 28);
            assert_eq!(parsed["isIrregular"], false);
        }
    }

    #[test]
    fn test_calculate_phase_internal_all_four_phases_and_invalid() {
        let start = "2026-01-01";
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 1)), "Menstrual");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 5)), "Menstrual");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 6)), "Follicular");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 11)), "Follicular");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 12)), "Ovulation");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 16)), "Ovulation");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 17)), "Luteal");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 1, 28)), "Luteal");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 2, 11)), "Luteal");
        assert_eq!(calculate_phase_internal(start, 28, date(2026, 2, 12)), "Unlogged Gap");
        assert_eq!(calculate_phase_internal("", 28, date(2026, 1, 10)), "Unknown");
        assert_eq!(calculate_phase_internal(start, 28, date(2025, 12, 31)), "Unknown");
    }

    #[test]
    fn test_jiff_date_arithmetic_and_leap_year_boundaries() {
        assert_eq!(predict_next_period_internal("2024-02-01", 28), "2024-02-29");
        assert_eq!(predict_next_period_internal("2024-02-29", 28), "2024-03-28");
        assert_eq!(predict_next_period_internal("2025-02-01", 28), "2025-03-01");
        assert_eq!(
            calculate_phase_internal("2024-02-28", 28, date(2024, 2, 29)),
            "Menstrual"
        );
        assert_eq!(
            calculate_phase_internal("2024-01-01", 28, date(2025, 1, 1)),
            "Unlogged Gap"
        );
        assert_eq!(
            days_between(date(2024, 1, 1), date(2025, 1, 1)),
            366
        );
        assert_eq!(predict_next_period_internal("2024-2-1", 28), "");
    }

    #[test]
    fn test_calibrated_luteal_days_exact_boundaries() {
        assert_eq!(calibrated_luteal_days(22), 11);
        assert_eq!(calibrated_luteal_days(23), 11);
        assert_eq!(calibrated_luteal_days(24), 12);
        assert_eq!(calibrated_luteal_days(25), 12);
        assert_eq!(calibrated_luteal_days(26), 12);
        assert_eq!(calibrated_luteal_days(27), 13);
        assert_eq!(calibrated_luteal_days(28), 13);
        assert_eq!(calibrated_luteal_days(31), 13);
        assert_eq!(calibrated_luteal_days(32), 14);
        assert_eq!(calibrated_luteal_days(34), 14);
    }

    #[test]
    fn test_extract_cycle_starts_seven_day_cluster_boundary() {
        let same_cluster = [date(2026, 1, 1), date(2026, 1, 8)];
        let (starts_same, lengths_same, avg_same) =
            extract_cycle_starts_and_lengths(&same_cluster);
        assert_eq!(starts_same, vec![date(2026, 1, 1)]);
        assert_eq!(lengths_same, Vec::<u32>::new());
        assert_eq!(avg_same, 8);

        let split_cluster = [date(2026, 1, 1), date(2026, 1, 9), date(2026, 1, 25)];
        let (starts_split, lengths_split, avg_split) =
            extract_cycle_starts_and_lengths(&split_cluster);
        assert_eq!(starts_split, vec![date(2026, 1, 1), date(2026, 1, 9), date(2026, 1, 25)]);
        assert_eq!(lengths_split, vec![16]);
        assert_eq!(avg_split, 1);
    }

    #[test]
    fn test_day_120_unlogged_gap_and_forward_projection() {
        let day_120_date = date(2026, 4, 30);
        assert_eq!(
            calculate_phase_internal("2026-01-01", 28, day_120_date),
            "Unlogged Gap"
        );

        let history_json = r#"[
            {"date":"2025-12-04","intensity":3},
            {"date":"2026-01-01","intensity":4}
        ]"#;
        let res_json = calculate_next_cycle_at_date(history_json, day_120_date);
        let parsed: serde_json::Value = serde_json::from_str(&res_json).unwrap();
        assert_eq!(parsed["currentDayOfCycle"], 120);
        assert_eq!(parsed["estimatedLength"], 28);

        let expected_days: Vec<&str> = parsed["expectedPeriodDays"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(expected_days, vec!["2026-05-21", "2026-06-18"]);

        let fertile_days: Vec<&str> = parsed["fertileWindow"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(fertile_days.first().copied(), Some("2026-05-03"));
        assert_eq!(fertile_days.last().copied(), Some("2026-06-05"));
    }

    #[test]
    fn test_aug_oct_skipped_sep_backfill_next_cycle() {
        let history_json = r#"[
            {"date":"2026-08-01","intensity":3},
            {"date":"2026-08-02","intensity":4},
            {"date":"2026-08-03","intensity":3},
            {"date":"2026-08-04","intensity":2},
            {"date":"2026-09-30","intensity":3},
            {"date":"2026-10-01","intensity":4},
            {"date":"2026-10-02","intensity":3},
            {"date":"2026-10-03","intensity":2}
        ]"#;
        let ref_date = date(2026, 10, 10);
        let res_json = calculate_next_cycle_at_date(history_json, ref_date);
        let parsed: serde_json::Value = serde_json::from_str(&res_json).unwrap();

        assert_eq!(parsed["currentDayOfCycle"], 11);
        assert_eq!(parsed["estimatedLength"], 29);
        assert_eq!(parsed["isIrregular"], false);
        let expected_days: Vec<&str> = parsed["expectedPeriodDays"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(expected_days[0], "2026-10-29");
        assert_eq!(expected_days[4], "2026-11-27");
        assert_eq!(expected_days.len(), 8);
    }

    #[test]
    fn test_predict_next_period_internal() {
        assert_eq!(predict_next_period_internal("2026-01-01", 28), "2026-01-29");
        assert_eq!(predict_next_period_internal("2026-01-01", 5), "2026-01-16");
        assert_eq!(predict_next_period_internal("2026-01-01", 120), "2026-04-01");
        assert_eq!(predict_next_period_internal("", 28), "");
        assert_eq!(predict_next_period_internal("bad-date", 28), "");
    }

    #[test]
    fn test_deserialize_permissions_bitmask_object_and_defaults() {
        let bitmask_json = r#"{"lastUpdated":1,"partnerPermissions":33}"#;
        let p_bit: SyncPayload = serde_json::from_str(bitmask_json).unwrap();
        let perms = p_bit.partner_permissions.unwrap();
        assert!(perms.share_cycle_phase);
        assert!(perms.share_pregnancy_tests);
        assert!(!perms.share_notes);
        assert!(!perms.share_reminders);

        let extended_mask_json = r#"{"lastUpdated":1,"partnerPermissions":192}"#;
        let p_ext: SyncPayload = serde_json::from_str(extended_mask_json).unwrap();
        let ext = p_ext.partner_permissions.unwrap();
        assert!(ext.share_notes);
        assert!(ext.share_reminders);
        assert!(!ext.share_cycle_phase);

        let obj_json = r#"{"lastUpdated":1,"partnerPermissions":{"shareCyclePhase":true}}"#;
        let p_obj: SyncPayload = serde_json::from_str(obj_json).unwrap();
        let obj = p_obj.partner_permissions.unwrap();
        assert!(obj.share_cycle_phase);
        assert!(!obj.share_notes);
        assert!(!obj.share_reminders);

        let null_json = r#"{"lastUpdated":1,"partnerPermissions":null}"#;
        let p_null: SyncPayload = serde_json::from_str(null_json).unwrap();
        assert!(p_null.partner_permissions.is_none());
    }

    fn decrypt_filtered_with_perms(perms: PartnerPermissions) -> SyncPayload {
        save_partner_permissions_internal(perms);
        let key = generate_random_key_internal();
        let key_b64 = general_purpose::STANDARD.encode(&*key);
        let bc_json = r#"{"type":"IUD","isActive":true}"#;
        let entries_json = r#"[{"date":"2026-01-01","intensity":4,"notes":"private diary","symptoms":"Cramps","painLevel":6,"sexualRelations":"protected"}]"#;
        let reminders_json = r#"[{"type":"Pill","frequency":"daily","isActive":true}]"#;
        let tests_json = r#"[{"date":"2026-01-20","result":"Negative"}]"#;

        let encrypted = generate_filtered_payload_with_extras_internal(
            999,
            Some(bc_json.to_string()),
            entries_json.to_string(),
            Some(reminders_json.to_string()),
            Some(tests_json.to_string()),
            "partner_x",
            &key_b64,
        );
        assert_ne!(encrypted, Vec::<u8>::new());
        let decrypted = decrypt_payload_internal(&encrypted, "partner_x", &key).unwrap();
        serde_json::from_str(&decrypted).unwrap()
    }

    #[test]
    fn test_generate_filtered_payload_every_permission_toggle() {
        let _lock = TEST_MUTEX.lock().unwrap_or_else(std::sync::PoisonError::into_inner);

        let none_payload = decrypt_filtered_with_perms(PartnerPermissions::default());
        assert!(none_payload.birth_control.is_none());
        assert_eq!(none_payload.entries, Vec::new());
        assert_eq!(none_payload.reminders, Vec::new());
        assert_eq!(none_payload.pregnancy_tests, Vec::new());

        let phase_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_cycle_phase: true,
            ..Default::default()
        });
        assert_eq!(phase_payload.entries.len(), 1);
        assert_eq!(phase_payload.entries[0].intensity, 0);
        assert!(phase_payload.entries[0].notes.is_none());
        assert!(phase_payload.entries[0].symptoms.is_none());
        assert!(phase_payload.entries[0].pain_level.is_none());
        assert!(phase_payload.entries[0].sexual_relations.is_none());

        let flow_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_flow_intensity: true,
            ..Default::default()
        });
        assert_eq!(flow_payload.entries[0].intensity, 4);
        assert!(flow_payload.entries[0].notes.is_none());

        let sex_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_sexual_activity: true,
            ..Default::default()
        });
        assert_eq!(
            sex_payload.entries[0].sexual_relations.as_deref(),
            Some("protected")
        );
        assert_eq!(sex_payload.entries[0].intensity, 0);
        assert!(sex_payload.entries[0].notes.is_none());

        let bc_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_birth_control: true,
            ..Default::default()
        });
        assert!(bc_payload.birth_control.is_some());
        assert_eq!(bc_payload.entries, Vec::new());

        let pt_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_pregnancy_tests: true,
            ..Default::default()
        });
        assert_eq!(pt_payload.pregnancy_tests.len(), 1);
        assert_eq!(pt_payload.entries, Vec::new());

        let no_symptoms_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_cycle_phase: true,
            share_flow_intensity: true,
            share_symptoms_moods: false,
            share_birth_control: true,
            share_pregnancy_tests: true,
            share_sexual_activity: true,
            share_notes: false,
            share_reminders: false,
        });
        assert!(no_symptoms_payload.birth_control.is_some());
        assert_eq!(no_symptoms_payload.pregnancy_tests.len(), 1);
        assert_eq!(no_symptoms_payload.entries[0].intensity, 4);
        assert_eq!(
            no_symptoms_payload.entries[0].sexual_relations.as_deref(),
            Some("protected")
        );
        assert!(no_symptoms_payload.entries[0].notes.is_none());
        assert!(no_symptoms_payload.entries[0].symptoms.is_none());
        assert!(no_symptoms_payload.entries[0].pain_level.is_none());
        assert_eq!(no_symptoms_payload.reminders, Vec::new());

        // share_symptoms_moods=true, share_notes=false -> symptoms shared, notes stripped!
        let sym_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_symptoms_moods: true,
            share_notes: false,
            ..Default::default()
        });
        assert_eq!(sym_payload.entries[0].symptoms.as_deref(), Some("Cramps"));
        assert_eq!(sym_payload.entries[0].pain_level, Some(6));
        assert!(sym_payload.entries[0].notes.is_none());

        // share_notes=true, share_reminders=true -> notes & reminders shared, symptoms stripped!
        let notes_rem_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_notes: true,
            share_reminders: true,
            ..Default::default()
        });
        assert_eq!(notes_rem_payload.entries.len(), 1);
        assert_eq!(
            notes_rem_payload.entries[0].notes.as_deref(),
            Some("private diary")
        );
        assert!(notes_rem_payload.entries[0].symptoms.is_none());
        assert!(notes_rem_payload.entries[0].pain_level.is_none());
        assert_eq!(notes_rem_payload.reminders.len(), 1);
    }
}
