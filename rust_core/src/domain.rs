use chrono::{Duration, NaiveDate, Utc};
use serde::{Deserialize, Serialize};
use std::sync::Mutex;
use zeroize::Zeroizing;
use base64::{Engine as _, engine::general_purpose};
use crate::prediction_engine;

fn default_true() -> bool {
    true
}

#[derive(Serialize, Deserialize, Default, Clone, Debug, PartialEq)]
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
}

impl PartnerPermissions {
    pub fn to_bitmask(&self) -> i32 {
        let mut mask = 0i32;
        if self.share_cycle_phase {
            mask |= 0x01;
        }
        if self.share_flow_intensity {
            mask |= 0x02;
        }
        if self.share_symptoms_moods {
            mask |= 0x04;
        }
        if self.share_sexual_activity {
            mask |= 0x08;
        }
        if self.share_birth_control {
            mask |= 0x10;
        }
        if self.share_pregnancy_tests {
            mask |= 0x20;
        }
        mask
    }

    pub fn from_bitmask(mask: i32) -> Self {
        Self {
            share_cycle_phase: (mask & 0x01) != 0,
            share_flow_intensity: (mask & 0x02) != 0,
            share_symptoms_moods: (mask & 0x04) != 0,
            share_sexual_activity: (mask & 0x08) != 0,
            share_birth_control: (mask & 0x10) != 0,
            share_pregnancy_tests: (mask & 0x20) != 0,
        }
    }
}

pub fn deserialize_permissions<'de, D>(deserializer: D) -> Result<Option<PartnerPermissions>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    let value = serde_json::Value::deserialize(deserializer)?;
    match value {
        serde_json::Value::Null => Ok(None),
        serde_json::Value::Number(num) => {
            Ok(Some(PartnerPermissions::from_bitmask(num.as_i64().unwrap_or(0) as i32)))
        }
        serde_json::Value::Object(_) => {
            let p: PartnerPermissions = serde_json::from_value(value).unwrap_or_default();
            Ok(Some(p))
        }
        _ => Ok(None),
    }
}

lazy_static::lazy_static! {
    pub static ref PARTNER_PERMISSIONS: Mutex<PartnerPermissions> = Mutex::new(PartnerPermissions::default());
}

pub fn save_partner_permissions_internal(perms: PartnerPermissions) {
    let mut guard = match PARTNER_PERMISSIONS.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    *guard = perms;
}

pub fn get_partner_permissions_internal() -> PartnerPermissions {
    let guard = match PARTNER_PERMISSIONS.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    guard.clone()
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct SyncEntry {
    pub date: String,
    pub intensity: i32,
    pub notes: Option<String>,
    #[serde(rename = "sexualRelations", alias = "sexual_relations", default)]
    pub sexual_relations: Option<String>,
    #[serde(rename = "painLevel", alias = "pain_level", default)]
    pub pain_level: Option<i32>,
    #[serde(default)]
    pub symptoms: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct SyncBirthControl {
    #[serde(rename = "type")]
    pub r#type: String,
    #[serde(rename = "isActive", alias = "is_active", default = "default_true")]
    pub is_active: bool,
    #[serde(rename = "reminderTime", alias = "reminder_time", default, skip_serializing_if = "Option::is_none")]
    pub reminder_time: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
pub struct SyncPregnancyTest {
    pub date: String,
    pub result: String,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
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

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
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
    #[serde(rename = "partnerPermissions", alias = "partner_permissions", deserialize_with = "deserialize_permissions", default)]
    pub partner_permissions: Option<PartnerPermissions>,
}

/// Maps a 1-based cycle day to its cycle phase label.
fn classify_cycle_day(day_of_cycle: i64, ovulation_day: i64, cycle_length: i64) -> &'static str {
    if day_of_cycle <= 5 {
        return "Menstrual";
    }
    if day_of_cycle < ovulation_day - 3 {
        return "Follicular";
    }
    if day_of_cycle <= ovulation_day + 2 {
        return "Ovulation";
    }
    if day_of_cycle <= cycle_length {
        return "Luteal";
    }
    "Unknown"
}

pub fn calculate_phase_internal(last_period_date: &str, avg_cycle_length: i32, today: NaiveDate) -> String {
    if last_period_date.is_empty() || last_period_date.len() > 64 {
        return "Unknown".to_string();
    }
    let parsed_date = match NaiveDate::parse_from_str(last_period_date, "%Y-%m-%d") {
        Ok(d) => d,
        Err(_) => return "Unknown".to_string(),
    };
    let cycle_length = avg_cycle_length.clamp(15, 90) as i64;
    let diff = today.signed_duration_since(parsed_date).num_days();
    if diff < 0 {
        return "Unknown".to_string();
    }
    let day_of_cycle = (diff % cycle_length) + 1;
    let ovulation_day = cycle_length - 14;
    classify_cycle_day(day_of_cycle, ovulation_day, cycle_length).to_string()
}

pub fn predict_next_period_internal(last_period_date: &str, avg_cycle_length: i32) -> String {
    if last_period_date.is_empty() || last_period_date.len() > 64 {
        return "".to_string();
    }
    let parsed_date = match NaiveDate::parse_from_str(last_period_date, "%Y-%m-%d") {
        Ok(d) => d,
        Err(_) => return "".to_string(),
    };
    let cycle_length = avg_cycle_length.clamp(15, 90);
    let next_date = parsed_date + Duration::days(cycle_length as i64);
    next_date.format("%Y-%m-%d").to_string()
}

/// Computes the rounded average period duration in days, clamped to `1..=10` (default `5`).
fn compute_avg_period_days(durations: &[u32]) -> u32 {
    if durations.is_empty() {
        return 5;
    }
    let sum: f64 = durations.iter().map(|&d| d as f64).sum();
    (sum / durations.len() as f64).round().clamp(1.0, 10.0) as u32
}

/// Computes valid inter-cycle lengths in days (`15..=120`) from consecutive cycle start dates.
fn compute_cycle_lengths(cycle_starts: &[NaiveDate]) -> Vec<u32> {
    cycle_starts
        .windows(2)
        .filter_map(|w| {
            let diff = (w[1] - w[0]).num_days();
            if (15..=120).contains(&diff) {
                Some(diff as u32)
            } else {
                None
            }
        })
        .collect()
}

/// Groups sorted, deduplicated bleeding dates into period clusters (>7 day gap starts a new cycle)
/// and returns `(cycle_starts, cycle_lengths, avg_period_days)`.
pub fn extract_cycle_starts_and_lengths(
    sorted_bleeding_dates: &[NaiveDate],
) -> (Vec<NaiveDate>, Vec<u32>, u32) {
    if sorted_bleeding_dates.is_empty() {
        return (Vec::new(), Vec::new(), 5);
    }

    let mut cycle_starts = vec![sorted_bleeding_dates[0]];
    let mut cluster_durations: Vec<u32> = Vec::new();
    let mut cluster_start = sorted_bleeding_dates[0];
    let mut prev_date = sorted_bleeding_dates[0];

    for &date in sorted_bleeding_dates.iter().skip(1) {
        if (date - prev_date).num_days() > 7 {
            cluster_durations.push(((prev_date - cluster_start).num_days() + 1) as u32);
            cycle_starts.push(date);
            cluster_start = date;
        }
        prev_date = date;
    }
    cluster_durations.push(((prev_date - cluster_start).num_days() + 1) as u32);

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

/// Parses, filters (`intensity > 0`), sorts ascending, and deduplicates bleeding dates from JSON.
fn parse_sorted_bleeding_dates(history_json: &str) -> Vec<NaiveDate> {
    if history_json.is_empty() || history_json.len() > crate::crypto::MAX_JNI_INPUT_BYTES {
        return Vec::new();
    }
    let entries: Vec<SyncEntry> = match serde_json::from_str(history_json) {
        Ok(e) => e,
        Err(_) => return Vec::new(),
    };
    let mut dates: Vec<NaiveDate> = entries
        .iter()
        .filter(|e| e.intensity > 0)
        .filter_map(|e| NaiveDate::parse_from_str(&e.date, "%Y-%m-%d").ok())
        .collect();
    dates.sort_unstable();
    dates.dedup();
    dates
}

/// Formats a sequence of day offsets from `anchor` as `YYYY-MM-DD` strings.
fn format_date_offsets(anchor: NaiveDate, offsets: impl Iterator<Item = i64>) -> Vec<String> {
    offsets
        .map(|offset| (anchor + Duration::days(offset)).format("%Y-%m-%d").to_string())
        .collect()
}

pub fn analyze_cycle_history_internal(dates_csv: &str) -> String {
    if dates_csv.is_empty() || dates_csv.len() > 1024 * 64 {
        return serde_json::to_string(&prediction_engine::predict_irregular_cycle(&[]))
            .unwrap_or_default();
    }
    let mut dates: Vec<NaiveDate> = dates_csv
        .split(',')
        .map(|s| s.trim())
        .filter(|s| !s.is_empty())
        .filter_map(|s| NaiveDate::parse_from_str(s, "%Y-%m-%d").ok())
        .collect();
    dates.sort_unstable();
    dates.dedup();

    let (_, lengths, _) = extract_cycle_starts_and_lengths(&dates);
    let prediction = prediction_engine::predict_irregular_cycle(&lengths);
    serde_json::to_string(&prediction).unwrap_or_default()
}

/// Calculates next-cycle predictions relative to an explicit `reference_date`.
pub fn calculate_next_cycle_at_date(history_json: &str, reference_date: NaiveDate) -> String {
    let dates = parse_sorted_bleeding_dates(history_json);
    let (cycle_starts, lengths, avg_period_days) = extract_cycle_starts_and_lengths(&dates);
    let Some(&latest_start) = cycle_starts.last() else {
        return serde_json::to_string(&NextCycleResult::default()).unwrap_or_default();
    };

    let prediction = prediction_engine::predict_irregular_cycle(&lengths);
    let estimated_length = prediction.estimated_length_days.clamp(21, 60);
    let current_day = ((reference_date - latest_start).num_days() + 1).max(1);
    let next_period_start = latest_start + Duration::days(estimated_length as i64);
    let ovulation_date = next_period_start - Duration::days(14);

    let res = NextCycleResult {
        expected_period_days: format_date_offsets(next_period_start, 0..(avg_period_days as i64)),
        fertile_window: format_date_offsets(ovulation_date, -5..=0),
        current_day_of_cycle: current_day,
        estimated_length,
        is_irregular: prediction.is_irregular,
    };
    serde_json::to_string(&res).unwrap_or_default()
}

pub fn calculate_next_cycle_native_internal(history_json: &str) -> String {
    calculate_next_cycle_at_date(history_json, Utc::now().date_naive())
}

pub fn generate_filtered_payload_internal(
    last_updated: i64,
    birth_control_json: Option<String>,
    entries_json: String,
    partner_id: &str,
    shared_key_base64: &str,
) -> Vec<u8> {
    generate_filtered_payload_with_extras_internal(
        last_updated,
        birth_control_json,
        entries_json,
        None,
        None,
        partner_id,
        shared_key_base64,
    )
}

/// Filters and redacts cycle entries according to the active `PartnerPermissions`.
fn filter_entries_for_partner(entries_json: &str, perms: &PartnerPermissions) -> Vec<SyncEntry> {
    let can_share_any = perms.share_cycle_phase
        || perms.share_flow_intensity
        || perms.share_symptoms_moods
        || perms.share_sexual_activity;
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
                e.notes = None;
            }
            if !perms.share_sexual_activity {
                e.sexual_relations = None;
            }
            e
        })
        .collect()
}

pub fn generate_filtered_payload_with_extras_internal(
    last_updated: i64,
    birth_control_json: Option<String>,
    entries_json: String,
    reminders_json: Option<String>,
    pregnancy_tests_json: Option<String>,
    partner_id: &str,
    shared_key_base64: &str,
) -> Vec<u8> {
    if entries_json.len() > crate::crypto::MAX_JNI_INPUT_BYTES
        || partner_id.len() > 256
        || shared_key_base64.len() > 256
    {
        return vec![];
    }
    let perms = get_partner_permissions_internal();

    let bc: Option<SyncBirthControl> = if perms.share_birth_control {
        birth_control_json.and_then(|s| serde_json::from_str(&s).ok())
    } else {
        None
    };

    let entries = filter_entries_for_partner(&entries_json, &perms);

    let reminders: Vec<SyncReminder> = reminders_json
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default();

    let pregnancy_tests: Vec<SyncPregnancyTest> = if perms.share_pregnancy_tests {
        pregnancy_tests_json
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default()
    } else {
        vec![]
    };

    let payload = SyncPayload {
        last_updated,
        birth_control: bc,
        entries,
        reminders,
        pregnancy_tests,
        partner_permissions: Some(perms),
    };

    let json_str = match serde_json::to_string(&payload) {
        Ok(s) => s,
        Err(_) => return vec![],
    };

    let key_vec = match general_purpose::STANDARD.decode(shared_key_base64) {
        Ok(v) => Zeroizing::new(v),
        Err(_) => return vec![],
    };
    if key_vec.len() != 32 {
        return vec![];
    }
    crate::crypto::encrypt_data(&json_str, partner_id, &key_vec)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::crypto::{decrypt_payload_internal, generate_random_key_internal};
    use crate::tests::TEST_MUTEX;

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
        let ref_date = NaiveDate::from_ymd_opt(2026, 2, 10).unwrap();
        let res_json = calculate_next_cycle_at_date(history_json, ref_date);
        let parsed: serde_json::Value = serde_json::from_str(&res_json).unwrap();

        assert_eq!(parsed["currentDayOfCycle"], 11);
        assert_eq!(parsed["estimatedLength"], 30);
        assert_eq!(parsed["isIrregular"], false);

        let expected_days: Vec<&str> = parsed["expectedPeriodDays"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(
            expected_days,
            vec!["2026-03-02", "2026-03-03", "2026-03-04", "2026-03-05"]
        );

        let fertile_days: Vec<&str> = parsed["fertileWindow"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap())
            .collect();
        assert_eq!(fertile_days.len(), 6);
        assert_eq!(
            fertile_days,
            vec![
                "2026-02-11",
                "2026-02-12",
                "2026-02-13",
                "2026-02-14",
                "2026-02-15",
                "2026-02-16"
            ]
        );
    }

    #[test]
    fn test_calculate_next_cycle_at_date_malformed_empty_and_zero_intensity_safety() {
        let ref_date = NaiveDate::from_ymd_opt(2026, 2, 10).unwrap();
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
        // Day 1..=5 -> Menstrual
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 1).unwrap()),
            "Menstrual"
        );
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 5).unwrap()),
            "Menstrual"
        );
        // Day 6..10 -> Follicular (ovulation_day = 14, < 11)
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 6).unwrap()),
            "Follicular"
        );
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 10).unwrap()),
            "Follicular"
        );
        // Day 11..=16 -> Ovulation
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 11).unwrap()),
            "Ovulation"
        );
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 16).unwrap()),
            "Ovulation"
        );
        // Day 17..=28 -> Luteal
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 17).unwrap()),
            "Luteal"
        );
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2026, 1, 28).unwrap()),
            "Luteal"
        );
        // Invalid / future date
        assert_eq!(
            calculate_phase_internal("", 28, NaiveDate::from_ymd_opt(2026, 1, 10).unwrap()),
            "Unknown"
        );
        assert_eq!(
            calculate_phase_internal(start, 28, NaiveDate::from_ymd_opt(2025, 12, 31).unwrap()),
            "Unknown"
        );
    }

    #[test]
    fn test_predict_next_period_internal() {
        assert_eq!(predict_next_period_internal("2026-01-01", 28), "2026-01-29");
        assert_eq!(predict_next_period_internal("2026-01-01", 5), "2026-01-16"); // clamped min 15
        assert_eq!(predict_next_period_internal("2026-01-01", 120), "2026-04-01"); // clamped max 90
        assert_eq!(predict_next_period_internal("", 28), "");
        assert_eq!(predict_next_period_internal("bad-date", 28), "");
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
        assert!(!encrypted.is_empty());
        let decrypted = decrypt_payload_internal(&encrypted, "partner_x", &key).unwrap();
        serde_json::from_str(&decrypted).unwrap()
    }

    #[test]
    fn test_generate_filtered_payload_every_permission_toggle() {
        let _lock = TEST_MUTEX.lock().unwrap_or_else(|e| e.into_inner());

        // 1. All toggles off -> empty entries, no birth control, no pregnancy tests
        let none_payload = decrypt_filtered_with_perms(PartnerPermissions::default());
        assert!(none_payload.birth_control.is_none());
        assert!(none_payload.entries.is_empty());
        assert!(none_payload.pregnancy_tests.is_empty());

        // 2. Only share_cycle_phase -> dates kept, intensity 0, notes/symptoms/pain/sexual stripped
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

        // 3. Only share_flow_intensity -> intensity kept, notes/symptoms/pain/sexual stripped
        let flow_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_flow_intensity: true,
            ..Default::default()
        });
        assert_eq!(flow_payload.entries[0].intensity, 4);
        assert!(flow_payload.entries[0].notes.is_none());

        // 4. Only share_sexual_activity -> sexual_relations kept, intensity 0, notes/symptoms/pain stripped
        let sex_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_sexual_activity: true,
            ..Default::default()
        });
        assert_eq!(sex_payload.entries[0].sexual_relations.as_deref(), Some("protected"));
        assert_eq!(sex_payload.entries[0].intensity, 0);
        assert!(sex_payload.entries[0].notes.is_none());

        // 5. Only share_birth_control -> birth_control kept, entries empty
        let bc_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_birth_control: true,
            ..Default::default()
        });
        assert!(bc_payload.birth_control.is_some());
        assert!(bc_payload.entries.is_empty());

        // 6. Only share_pregnancy_tests -> pregnancy_tests kept, entries empty
        let pt_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_pregnancy_tests: true,
            ..Default::default()
        });
        assert_eq!(pt_payload.pregnancy_tests.len(), 1);
        assert!(pt_payload.entries.is_empty());

        // 7. All toggles enabled EXCEPT share_symptoms_moods -> notes/symptoms/pain stripped
        let no_symptoms_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_cycle_phase: true,
            share_flow_intensity: true,
            share_symptoms_moods: false,
            share_birth_control: true,
            share_pregnancy_tests: true,
            share_sexual_activity: true,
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

        // 8. share_symptoms_moods enabled -> symptoms & pain_level shared
        let sym_payload = decrypt_filtered_with_perms(PartnerPermissions {
            share_symptoms_moods: true,
            ..Default::default()
        });
        assert_eq!(sym_payload.entries[0].symptoms.as_deref(), Some("Cramps"));
        assert_eq!(sym_payload.entries[0].pain_level, Some(6));
    }
}
