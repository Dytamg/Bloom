use jiff::civil::Date;
use serde::{Deserialize, Serialize};

pub const MAX_NOTE_CHARS: usize = 500;
pub const MAX_SYMPTOMS_CHARS: usize = 200;
pub const MAX_SHORT_TEXT_CHARS: usize = 50;
pub const MAX_TEST_RESULT_CHARS: usize = 100;

/// Strips `<...>` HTML tag spans in linear time without regex, leaving bare `<`
/// (e.g., `"pain < 3"`) untouched.
#[must_use]
pub fn strip_html_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(open) = rest.find('<') {
        out.push_str(&rest[..open]);
        let after_open = &rest[open + 1..];
        if let Some(close) = after_open.find('>') {
            rest = &after_open[close + 1..];
        } else {
            out.push('<');
            rest = after_open;
        }
    }
    out.push_str(rest);
    out
}

/// Strips HTML tags, truncates to `max_chars` Unicode scalar values, and trims whitespace.
#[must_use]
pub fn sanitize_text_internal(value: Option<&str>, max_chars: usize) -> Option<String> {
    let raw = value?;
    let stripped = strip_html_tags(raw);
    let truncated: String = stripped.chars().take(max_chars).collect();
    let trimmed = truncated.trim().to_owned();
    Some(trimmed)
}

#[must_use]
pub fn sanitize_non_empty_text(value: Option<&str>, max_chars: usize) -> Option<String> {
    sanitize_text_internal(value, max_chars).filter(|s| !s.is_empty())
}

#[must_use]
pub fn sanitize_note_internal(note: Option<&str>) -> Option<String> {
    sanitize_non_empty_text(note, MAX_NOTE_CHARS)
}

fn canonical_symptom_label(token: &str) -> Option<&'static str> {
    match token.trim().to_lowercase().as_str() {
        "cramps" => Some("Cramps"),
        "headaches" => Some("Headaches"),
        "breast pain" => Some("Breast Pain"),
        "back pain" => Some("Back Pain"),
        "nausea" => Some("Nausea"),
        _ => None,
    }
}

/// Filters and deduplicates comma-separated symptoms against the canonical allowlist.
#[must_use]
pub fn sanitize_symptoms_internal(symptoms: Option<&str>) -> Option<String> {
    let raw = symptoms?;
    let mut kept: Vec<&'static str> = Vec::new();
    for part in raw.split(',') {
        if let Some(label) = canonical_symptom_label(part) {
            if !kept.contains(&label) {
                kept.push(label);
            }
        }
    }
    if kept.is_empty() {
        None
    } else {
        Some(kept.join(","))
    }
}

/// Strictly validates `YYYY-MM-DD` calendar dates (including leap-year rules).
#[must_use]
pub fn is_valid_calendar_date(date_str: &str) -> bool {
    let bytes = date_str.as_bytes();
    if bytes.len() != 10 || bytes[4] != b'-' || bytes[7] != b'-' {
        return false;
    }
    let digits_ok = bytes
        .iter()
        .enumerate()
        .all(|(i, b)| i == 4 || i == 7 || b.is_ascii_digit());
    digits_ok && date_str.parse::<Date>().is_ok()
}

#[derive(Deserialize, Serialize, Default, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SanitizedEntryInput {
    #[serde(default)]
    pub intensity: i32,
    #[serde(default)]
    pub notes: Option<String>,
    #[serde(default)]
    pub sexual_relations: Option<String>,
    #[serde(default)]
    pub pain_level: Option<i32>,
    #[serde(default)]
    pub symptoms: Option<String>,
}

#[must_use]
pub fn sanitize_entry_input_internal(entry_json: &str) -> String {
    let raw: SanitizedEntryInput = serde_json::from_str(entry_json).unwrap_or_default();
    let cleaned = SanitizedEntryInput {
        intensity: raw.intensity.clamp(0, 5),
        notes: sanitize_note_internal(raw.notes.as_deref()),
        sexual_relations: sanitize_non_empty_text(
            raw.sexual_relations.as_deref(),
            MAX_SHORT_TEXT_CHARS,
        ),
        pain_level: raw.pain_level.map(|p| p.clamp(0, 10)),
        symptoms: sanitize_symptoms_internal(raw.symptoms.as_deref()),
    };
    serde_json::to_string(&cleaned).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_strip_html_and_sanitize_text_preserves_bare_angle_and_utf8() {
        assert_eq!(strip_html_tags("<b>hi</b>"), "hi");
        assert_eq!(strip_html_tags("<script>alert(1)</script>ok"), "alert(1)ok");
        assert_eq!(strip_html_tags("pain < 3"), "pain < 3");
        assert_eq!(
            sanitize_text_internal(Some("  <b>héllo wörld</b>  "), 6),
            Some("héll".to_owned())
        );
        assert_eq!(sanitize_note_internal(Some("   <b></b>  ")), None);
        assert_eq!(sanitize_note_internal(Some("  ok  ")), Some("ok".to_owned()));
        assert_eq!(sanitize_note_internal(None), None);
    }

    #[test]
    fn test_sanitize_symptoms_allowlist_and_dedup() {
        assert_eq!(
            sanitize_symptoms_internal(Some("cramps, Unknown, BACK PAIN, cramps, nausea")),
            Some("Cramps,Back Pain,Nausea".to_owned())
        );
        assert_eq!(sanitize_symptoms_internal(Some("foo,bar")), None);
        assert_eq!(sanitize_symptoms_internal(Some("   ")), None);
        assert_eq!(sanitize_symptoms_internal(None), None);
    }

    #[test]
    fn test_is_valid_calendar_date_strict() {
        assert!(is_valid_calendar_date("2024-02-29"));
        assert!(!is_valid_calendar_date("2026-02-29"));
        assert!(!is_valid_calendar_date("2026-2-01"));
        assert!(!is_valid_calendar_date("2026-13-01"));
        assert!(!is_valid_calendar_date("not-a-date"));
        assert!(!is_valid_calendar_date("2026-02-01T00:00:00Z"));
    }

    #[test]
    fn test_sanitize_entry_input_clamps_and_cleans_fields() {
        let input = r#"{"intensity":9,"notes":"<i>ouch</i>","sexualRelations":"Protected","painLevel":15,"symptoms":"cramps,bad,Cramps"}"#;
        let out: SanitizedEntryInput =
            serde_json::from_str(&sanitize_entry_input_internal(input)).unwrap();
        assert_eq!(out.intensity, 5);
        assert_eq!(out.notes.as_deref(), Some("ouch"));
        assert_eq!(out.sexual_relations.as_deref(), Some("Protected"));
        assert_eq!(out.pain_level, Some(10));
        assert_eq!(out.symptoms.as_deref(), Some("Cramps"));
    }
}
