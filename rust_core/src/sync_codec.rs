use serde::{Deserialize, Serialize};

use crate::crypto::MAX_JNI_INPUT_BYTES;
use crate::domain::{
    deserialize_permissions, PartnerPermissions, SyncBirthControl, SyncEntry, SyncPregnancyTest,
    SyncReminder,
};
use crate::validation::{
    is_valid_calendar_date, sanitize_non_empty_text, sanitize_text_internal, MAX_NOTE_CHARS,
    MAX_SHORT_TEXT_CHARS, MAX_SYMPTOMS_CHARS, MAX_TEST_RESULT_CHARS,
};

const MAX_SYNC_ENTRIES: usize = 5000;
const MAX_SYNC_TESTS: usize = 1000;
const MAX_SYNC_REMINDERS: usize = 100;
const MAX_CLOCK_SKEW_MS: i64 = 300_000;
const MAX_FUTURE_MS: i64 = 86_400_000;

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct FullSyncPayload {
    #[serde(alias = "last_updated")]
    pub last_updated: i64,
    #[serde(alias = "birth_control", default)]
    pub birth_control: Option<SyncBirthControl>,
    #[serde(default)]
    pub entries: Vec<SyncEntry>,
    #[serde(alias = "pregnancy_tests", default)]
    pub pregnancy_tests: Vec<SyncPregnancyTest>,
    #[serde(default)]
    pub reminders: Vec<SyncReminder>,
    #[serde(default, deserialize_with = "deserialize_permissions")]
    pub permissions: Option<PartnerPermissions>,
    #[serde(alias = "payload_version", default)]
    pub payload_version: i64,
    #[serde(alias = "owner_user_id", default)]
    pub owner_user_id: Option<String>,
    #[serde(alias = "is_full_owner_backup", default)]
    pub is_full_owner_backup: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ValidateSyncRequest {
    raw_json: String,
    #[serde(default)]
    force_resync: bool,
    #[serde(default)]
    last_imported_version: i64,
    #[serde(default)]
    last_sync_timestamp: i64,
    #[serde(default)]
    now_ms: i64,
    #[serde(default = "default_true")]
    validate_header: bool,
}

const fn default_true() -> bool {
    true
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ValidateSyncResponse {
    status: &'static str,
    message: Option<&'static str>,
    payload: Option<FullSyncPayload>,
}

fn error_response(status: &'static str, message: &'static str) -> String {
    serde_json::to_string(&ValidateSyncResponse {
        status,
        message: Some(message),
        payload: None,
    })
    .unwrap_or_default()
}

fn check_timestamp(
    payload: &FullSyncPayload,
    force_resync: bool,
    last_ts: i64,
    now_ms: i64,
) -> Option<&'static str> {
    if payload.last_updated <= 0 {
        return Some("Sync payload has an invalid timestamp.");
    }
    if force_resync {
        return None;
    }
    if last_ts > 0 && payload.last_updated < last_ts.saturating_sub(MAX_CLOCK_SKEW_MS) {
        return Some("Sync skipped: remote timestamp is older than last sync (possible clock skew). Use force resync if clocks changed.");
    }
    if now_ms > 0 && payload.last_updated > now_ms.saturating_add(MAX_FUTURE_MS) {
        return Some("Sync skipped: remote timestamp is more than 24 hours in the future (check device clock).");
    }
    None
}

fn exceeds_item_limits(payload: &FullSyncPayload) -> bool {
    payload.entries.len() > MAX_SYNC_ENTRIES
        || payload.pregnancy_tests.len() > MAX_SYNC_TESTS
        || payload.reminders.len() > MAX_SYNC_REMINDERS
}

fn validate_single_entry(entry: SyncEntry) -> Option<SyncEntry> {
    if !is_valid_calendar_date(&entry.date) {
        return None;
    }
    Some(SyncEntry {
        date: entry.date,
        intensity: entry.intensity.clamp(0, 5),
        notes: sanitize_text_internal(entry.notes.as_deref(), MAX_NOTE_CHARS),
        sexual_relations: sanitize_text_internal(
            entry.sexual_relations.as_deref(),
            MAX_SHORT_TEXT_CHARS,
        ),
        pain_level: entry.pain_level.map(|p| p.clamp(0, 10)),
        symptoms: sanitize_text_internal(entry.symptoms.as_deref(), MAX_SYMPTOMS_CHARS),
    })
}

fn validate_single_test(pt: SyncPregnancyTest) -> Option<SyncPregnancyTest> {
    if !is_valid_calendar_date(&pt.date) {
        return None;
    }
    let result = sanitize_non_empty_text(Some(&pt.result), MAX_TEST_RESULT_CHARS)?;
    Some(SyncPregnancyTest {
        date: pt.date,
        result,
    })
}

fn validate_single_reminder(rm: SyncReminder) -> Option<SyncReminder> {
    let clean_type = sanitize_non_empty_text(Some(&rm.r#type), MAX_SHORT_TEXT_CHARS)?;
    let clean_freq = sanitize_text_internal(Some(&rm.frequency), MAX_SHORT_TEXT_CHARS)
        .unwrap_or_default();
    let clean_time = sanitize_text_internal(rm.time_of_day.as_deref(), MAX_SHORT_TEXT_CHARS);
    let valid_next = rm.next_date.filter(|d| is_valid_calendar_date(d));
    Some(SyncReminder {
        r#type: clean_type,
        frequency: clean_freq,
        time_of_day: clean_time,
        next_date: valid_next,
        is_active: rm.is_active,
    })
}

fn sanitize_payload_items(mut payload: FullSyncPayload) -> FullSyncPayload {
    payload.birth_control = payload.birth_control.and_then(|bc| {
        let clean_type = sanitize_non_empty_text(Some(&bc.r#type), MAX_SHORT_TEXT_CHARS)?;
        Some(SyncBirthControl {
            r#type: clean_type,
            is_active: bc.is_active,
            reminder_time: sanitize_text_internal(
                bc.reminder_time.as_deref(),
                MAX_SHORT_TEXT_CHARS,
            ),
        })
    });
    payload.entries = payload
        .entries
        .into_iter()
        .filter_map(validate_single_entry)
        .collect();
    payload.pregnancy_tests = payload
        .pregnancy_tests
        .into_iter()
        .filter_map(validate_single_test)
        .collect();
    payload.reminders = payload
        .reminders
        .into_iter()
        .filter_map(validate_single_reminder)
        .collect();
    payload
}

/// Decodes, header-validates, bounds-checks, and sanitizes an untrusted incoming sync payload JSON.
#[must_use]
pub fn validate_sync_payload_internal(request_json: &str) -> String {
    if request_json.is_empty() || request_json.len() > MAX_JNI_INPUT_BYTES * 2 {
        return error_response("warning", "Received malformed sync payload.");
    }
    let Ok(req) = serde_json::from_str::<ValidateSyncRequest>(request_json) else {
        return error_response("warning", "Received malformed sync payload.");
    };
    let Ok(payload) = serde_json::from_str::<FullSyncPayload>(&req.raw_json) else {
        return error_response("warning", "Received malformed sync payload.");
    };
    if req.validate_header {
        if !req.force_resync
            && payload.payload_version > 0
            && payload.payload_version < req.last_imported_version
        {
            return error_response(
                "stale",
                "Sync skipped: remote payload version is older than last imported version.",
            );
        }
        if let Some(msg) = check_timestamp(
            &payload,
            req.force_resync,
            req.last_sync_timestamp,
            req.now_ms,
        ) {
            return error_response("warning", msg);
        }
    }
    if exceeds_item_limits(&payload) {
        return error_response("warning", "Sync payload exceeds item count limits.");
    }
    let cleaned = sanitize_payload_items(payload);
    serde_json::to_string(&ValidateSyncResponse {
        status: "ok",
        message: None,
        payload: Some(cleaned),
    })
    .unwrap_or_default()
}

fn redacted_intensity(original: i32, perms: PartnerPermissions) -> i32 {
    if !perms.share_cycle_phase {
        return 0;
    }
    if perms.share_flow_intensity {
        return original;
    }
    i32::from(original > 0)
}

fn has_shared_content(entry: &SyncEntry) -> bool {
    entry.intensity > 0
        || entry.notes.as_deref().is_some_and(|n| !n.trim().is_empty())
        || entry.symptoms.as_deref().is_some_and(|s| !s.is_empty())
        || entry.pain_level.unwrap_or(0) > 0
        || entry
            .sexual_relations
            .as_deref()
            .is_some_and(|s| !s.is_empty())
}

/// Applies partner outbound privacy redaction matching `SyncPayloadMapper.buildPartnerPayload`.
#[must_use]
pub fn redact_partner_entry(entry: &SyncEntry, perms: PartnerPermissions) -> Option<SyncEntry> {
    let candidate = SyncEntry {
        date: entry.date.clone(),
        intensity: redacted_intensity(entry.intensity, perms),
        notes: perms.share_notes.then(|| entry.notes.clone()).flatten(),
        sexual_relations: perms
            .share_sexual_activity
            .then(|| entry.sexual_relations.clone())
            .flatten(),
        pain_level: perms
            .share_symptoms_moods
            .then_some(entry.pain_level)
            .flatten(),
        symptoms: perms
            .share_symptoms_moods
            .then(|| entry.symptoms.clone())
            .flatten(),
    };
    has_shared_content(&candidate).then_some(candidate)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BuildPartnerPayloadRequest {
    last_updated: i64,
    #[serde(default)]
    payload_version: i64,
    permissions: PartnerPermissions,
    #[serde(default)]
    birth_control: Option<SyncBirthControl>,
    #[serde(default)]
    entries: Vec<SyncEntry>,
    #[serde(default)]
    pregnancy_tests: Vec<SyncPregnancyTest>,
    #[serde(default)]
    reminders: Vec<SyncReminder>,
}

/// Builds a redacted outbound partner `SyncPayload` JSON inside Rust.
#[must_use]
pub fn build_partner_payload_internal(request_json: &str) -> String {
    if request_json.is_empty() || request_json.len() > MAX_JNI_INPUT_BYTES * 2 {
        return String::new();
    }
    let Ok(req) = serde_json::from_str::<BuildPartnerPayloadRequest>(request_json) else {
        return String::new();
    };
    let perms = req.permissions;
    let payload = FullSyncPayload {
        last_updated: req.last_updated,
        birth_control: if perms.share_birth_control {
            req.birth_control
        } else {
            None
        },
        entries: req
            .entries
            .iter()
            .filter_map(|e| redact_partner_entry(e, perms))
            .collect(),
        pregnancy_tests: if perms.share_pregnancy_tests {
            req.pregnancy_tests
        } else {
            Vec::new()
        },
        reminders: if perms.share_reminders {
            req.reminders
        } else {
            Vec::new()
        },
        permissions: Some(perms),
        payload_version: req.payload_version,
        owner_user_id: None,
        is_full_owner_backup: false,
    };
    serde_json::to_string(&payload).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_validate_sync_payload_sanitizes_items_and_accepts_bitmask_permissions() {
        let raw = r#"{
            "lastUpdated": 1700000000000,
            "payloadVersion": 5,
            "permissions": 5,
            "birthControl": {"type": "<b>Mirena</b>", "isActive": true, "reminderTime": "08:00"},
            "entries": [
                {"date": "2026-02-01", "intensity": 9, "notes": "<i>hi</i>", "painLevel": 12, "symptoms": "<b>Cramps</b>"},
                {"date": "2026-02-30", "intensity": 3}
            ],
            "pregnancyTests": [
                {"date": "2026-02-02", "result": "<b>Negative</b>"},
                {"date": "bad-date", "result": "Positive"}
            ],
            "reminders": [
                {"type": "<b>Pill</b>", "frequency": "Daily", "timeOfDay": "09:00", "nextDate": "bad", "isActive": true},
                {"type": "<b></b>", "frequency": "Daily"}
            ]
        }"#;
        let req = serde_json::json!({
            "rawJson": raw,
            "forceResync": false,
            "lastImportedVersion": 4,
            "lastSyncTimestamp": 1_699_999_999_000_i64,
            "nowMs": 1_700_000_001_000_i64,
            "validateHeader": true
        })
        .to_string();
        let out: serde_json::Value =
            serde_json::from_str(&validate_sync_payload_internal(&req)).unwrap();
        assert_eq!(out["status"], "ok");
        let p = &out["payload"];
        assert_eq!(p["birthControl"]["type"], "Mirena");
        assert_eq!(p["entries"].as_array().unwrap().len(), 1);
        assert_eq!(p["entries"][0]["intensity"], 5);
        assert_eq!(p["entries"][0]["notes"], "hi");
        assert_eq!(p["entries"][0]["painLevel"], 10);
        assert_eq!(p["entries"][0]["symptoms"], "Cramps");
        assert_eq!(p["pregnancyTests"].as_array().unwrap().len(), 1);
        assert_eq!(p["pregnancyTests"][0]["result"], "Negative");
        assert_eq!(p["reminders"].as_array().unwrap().len(), 1);
        assert_eq!(p["reminders"][0]["type"], "Pill");
        assert!(p["reminders"][0]["nextDate"].is_null());
        assert_eq!(p["permissions"]["share_cycle_phase"], true);
        assert_eq!(p["permissions"]["share_symptoms_moods"], true);
        assert_eq!(p["permissions"]["share_flow_intensity"], false);
    }

    #[test]
    fn test_validate_sync_payload_rejects_stale_skew_future_and_limits() {
        let stale_req = serde_json::json!({
            "rawJson": r#"{"lastUpdated":1700000000000,"payloadVersion":2}"#,
            "forceResync": false,
            "lastImportedVersion": 5,
            "lastSyncTimestamp": 1_700_000_000_000_i64,
            "nowMs": 1_700_000_000_000_i64,
            "validateHeader": true
        })
        .to_string();
        let stale: serde_json::Value =
            serde_json::from_str(&validate_sync_payload_internal(&stale_req)).unwrap();
        assert_eq!(stale["status"], "stale");

        let skew_req = serde_json::json!({
            "rawJson": r#"{"lastUpdated":1000,"payloadVersion":6}"#,
            "forceResync": false,
            "lastImportedVersion": 5,
            "lastSyncTimestamp": 500_000_i64,
            "nowMs": 500_000_i64,
            "validateHeader": true
        })
        .to_string();
        let skew: serde_json::Value =
            serde_json::from_str(&validate_sync_payload_internal(&skew_req)).unwrap();
        assert_eq!(skew["status"], "warning");
        assert!(skew["message"].as_str().unwrap().contains("clock skew"));

        let future_req = serde_json::json!({
            "rawJson": r#"{"lastUpdated":200000000,"payloadVersion":6}"#,
            "forceResync": false,
            "lastImportedVersion": 5,
            "lastSyncTimestamp": 1000_i64,
            "nowMs": 1000_i64,
            "validateHeader": true
        })
        .to_string();
        let future: serde_json::Value =
            serde_json::from_str(&validate_sync_payload_internal(&future_req)).unwrap();
        assert_eq!(future["status"], "warning");
        assert!(future["message"].as_str().unwrap().contains("24 hours"));

        let too_many_tests: Vec<serde_json::Value> = (0..101)
            .map(|_| serde_json::json!({"type":"Pill","frequency":"Daily"}))
            .collect();
        let raw_over = serde_json::json!({"lastUpdated": 1000, "reminders": too_many_tests}).to_string();
        let over_req = serde_json::json!({
            "rawJson": raw_over,
            "validateHeader": false
        })
        .to_string();
        let over: serde_json::Value =
            serde_json::from_str(&validate_sync_payload_internal(&over_req)).unwrap();
        assert_eq!(over["status"], "warning");
        assert!(over["message"].as_str().unwrap().contains("limits"));
    }

    #[test]
    fn test_build_partner_payload_redacts_intensity_and_drops_empty_entries() {
        let req = serde_json::json!({
            "lastUpdated": 1_700_000_000_000_i64,
            "payloadVersion": 3,
            "permissions": {
                "share_cycle_phase": true,
                "share_flow_intensity": false,
                "share_symptoms_moods": false,
                "share_birth_control": false,
                "share_pregnancy_tests": false,
                "share_sexual_activity": false,
                "share_notes": false,
                "share_reminders": false
            },
            "birthControl": {"type": "Mirena", "isActive": true},
            "entries": [
                {"date": "2026-02-01", "intensity": 4, "notes": "secret", "painLevel": 6, "symptoms": "Cramps"},
                {"date": "2026-02-02", "intensity": 0, "notes": "secret only", "painLevel": 5}
            ],
            "pregnancyTests": [{"date": "2026-02-03", "result": "Negative"}],
            "reminders": [{"type": "Pill", "frequency": "Daily"}]
        })
        .to_string();
        let out: FullSyncPayload =
            serde_json::from_str(&build_partner_payload_internal(&req)).unwrap();
        assert!(out.birth_control.is_none());
        assert_eq!(out.pregnancy_tests, []);
        assert_eq!(out.reminders, []);
        assert_eq!(out.entries.len(), 1);
        assert_eq!(out.entries[0].intensity, 1);
        assert!(out.entries[0].notes.is_none());
        assert!(out.entries[0].symptoms.is_none());
        assert!(out.entries[0].pain_level.is_none());
    }
}
