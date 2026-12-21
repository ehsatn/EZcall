//! Phone number normalization and input validation helpers.
//!
//! Privacy note: error values never carry the rejected input back to callers,
//! log lines, or JSON error bodies.
//!
//! Parity note: `trim_number` and the 64-byte length cap are mirrored in the
//! Cloudflare Worker (`services/guard-edge/src/index.js`). Shared cases live in
//! `testdata/normalize_cases.json` and are exercised by both test suites.

pub const MAX_NUMBERS_PER_LOOKUP: usize = 100;
pub const MAX_NUMBERS_DIGITS: usize = 15;
pub const MIN_NUMBERS_DIGITS: usize = 7;

/// Trim ASCII whitespace only, matching the Worker implementation.
fn trim_ascii(input: &str) -> &str {
    input.trim_matches(|c: char| matches!(c, ' ' | '\t' | '\n' | '\r' | '\u{000B}' | '\u{000C}'))
}

/// Map Persian (U+06F0..U+06F9) and Arabic-Indic (U+0660..U+0669) digits to ASCII.
fn fold_digit(ch: char) -> Option<char> {
    match ch {
        '\u{06F0}'..='\u{06F9}' => char::from_u32(u32::from(ch) - 0x06F0 + u32::from('0')),
        '\u{0660}'..='\u{0669}' => char::from_u32(u32::from(ch) - 0x0660 + u32::from('0')),
        _ => None,
    }
}

/// Normalize a phone number to E.164 shape (`+` followed by 7..=15 ASCII digits).
///
/// Accepted input after digit folding:
/// - optional leading `+` (or leading `00` international prefix)
/// - ASCII digits
/// - common visual separators: space, `-`, `(`, `)`, `.`
///
/// The trimmed input is capped at 64 UTF-8 bytes (not characters), matching the
/// Worker. Anything else (letters, extension text, a misplaced `+`, control
/// characters) is rejected.
pub fn normalize_number(input: &str) -> Result<String, ()> {
    let trimmed = trim_ascii(input);
    if trimmed.is_empty() || trimmed.len() > 64 {
        return Err(());
    }

    let mut had_plus = false;
    let mut digits = String::with_capacity(16);
    let mut leading = true;

    for ch in trimmed.chars() {
        if leading && ch == '+' && !had_plus {
            had_plus = true;
            leading = false;
            continue;
        }
        if matches!(ch, ' ' | '-' | '(' | ')' | '.') {
            // Leading decoration (including `+` after decoration) is rejected.
            if leading {
                return Err(());
            }
            continue;
        }
        leading = false;
        let ascii = if ch.is_ascii_digit() {
            ch
        } else if let Some(d) = fold_digit(ch) {
            d
        } else {
            return Err(());
        };
        digits.push(ascii);
    }

    if !had_plus && digits.starts_with("00") {
        digits.drain(..2);
    }
    if digits.len() < MIN_NUMBERS_DIGITS || digits.len() > MAX_NUMBERS_DIGITS {
        return Err(());
    }
    if digits.starts_with('0') {
        // E.164 country codes never begin with zero.
        return Err(());
    }
    if !digits.bytes().all(|b| b.is_ascii_digit()) {
        return Err(());
    }
    Ok(format!("+{digits}"))
}

/// True when `value` is already canonical E.164 (`+` + 7..=15 digits, non-zero first).
pub fn is_canonical_number(value: &str) -> bool {
    let Some(digits) = value.strip_prefix('+') else {
        return false;
    };
    if !(MIN_NUMBERS_DIGITS..=MAX_NUMBERS_DIGITS).contains(&digits.len()) {
        return false;
    }
    let bytes = digits.as_bytes();
    if !bytes.iter().all(u8::is_ascii_digit) {
        return false;
    }
    bytes[0] != b'0'
}

/// Normalize and de-duplicate preserving first occurrence order.
pub fn normalize_batch(inputs: &[String]) -> Result<Vec<String>, usize> {
    let mut seen = std::collections::HashSet::with_capacity(inputs.len());
    let mut out = Vec::with_capacity(inputs.len());
    for (idx, raw) in inputs.iter().enumerate() {
        let number = normalize_number(raw).map_err(|_| idx)?;
        if seen.insert(number.clone()) {
            out.push(number);
        }
    }
    Ok(out)
}

/// Validate an optional label: 1..=64 Unicode scalar values, no control chars.
/// Control characters are checked before trimming so edge control chars cannot
/// be silently stripped.
pub fn validate_label(raw: Option<String>) -> Result<Option<String>, ()> {
    let Some(raw) = raw else { return Ok(None) };
    if raw.chars().any(|c| c.is_control()) {
        return Err(());
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.chars().count() > 64 {
        return Err(());
    }
    Ok(Some(trimmed.to_string()))
}

/// Validate an optional category, lowercased, `[a-z0-9_.-]{1,32}`.
pub fn validate_category(raw: Option<String>) -> Result<Option<String>, ()> {
    let Some(raw) = raw else { return Ok(None) };
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let lower = trimmed.to_ascii_lowercase();
    if lower.len() > 32
        || !lower.bytes().all(|b| {
            b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-' | b'.')
        })
    {
        return Err(());
    }
    Ok(Some(lower))
}

/// Validate an optional free-form note. Stored in SQLite, never logged.
pub fn validate_note(raw: Option<String>) -> Result<Option<String>, ()> {
    let Some(raw) = raw else { return Ok(None) };
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    if trimmed.chars().count() > 500 || trimmed.len() > 2048 {
        return Err(());
    }
    if trimmed
        .chars()
        .any(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'))
    {
        return Err(());
    }
    Ok(Some(trimmed.to_string()))
}

/// Validate an idempotency key: 1..=128 printable ASCII token characters.
pub fn validate_report_key(raw: &str) -> Result<String, ()> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err(());
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b':' | b'-'))
    {
        return Err(());
    }
    Ok(trimmed.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_iranian_and_arabic_digits() {
        assert_eq!(
            normalize_number("+۹۸ ۹۱۲ ۳۴۵ ۶۷۸۹").unwrap(),
            "+989123456789"
        );
        assert_eq!(normalize_number("+٩٨٩١٢٣٤٥٦٧٨٩").unwrap(), "+989123456789");
        assert_eq!(
            normalize_number("0098-912-345-6789").unwrap(),
            "+989123456789"
        );
        assert_eq!(
            normalize_number(" +98 (912) 345.6789 ").unwrap(),
            "+989123456789"
        );
        assert_eq!(normalize_number("989123456789").unwrap(), "+989123456789");
    }

    #[test]
    fn rejects_malformed_numbers() {
        for bad in [
            "",
            "   ",
            "123",
            "+0123456789",
            "++989123456789",
            "+98 912 abc 6789",
            "+98-912-345-6789 extension 4",
            "+1234567890123456",
            "9891+23456789",
            "(+98) 9123456789",
            "+98\t9123456789",
            "not a phone",
            "+98/9123456789",
            "+98\u{00A0}9123456789",
        ] {
            assert!(normalize_number(bad).is_err(), "expected reject: {bad:?}");
        }
    }

    #[test]
    fn length_limit_is_utf8_bytes() {
        // 15 Persian digits (30 bytes) + '+' (1) + 34 internal spaces (34) = 65 bytes.
        // It is <= 64 UTF-16 code units, so the Worker must match by UTF-8 bytes.
        let too_long = format!("+{}{}{}", "۹".repeat(7), " ".repeat(34), "۹".repeat(8));
        assert_eq!(too_long.len(), 65);
        assert!(normalize_number(&too_long).is_err());

        let ok = format!("+{}{}{}", "۹".repeat(7), " ".repeat(33), "۹".repeat(8));
        assert_eq!(ok.len(), 64);
        assert_eq!(
            normalize_number(&ok).unwrap(),
            format!("+{}", "9".repeat(15))
        );
    }

    #[test]
    fn batch_dedupes_and_reports_bad_index() {
        let out = normalize_batch(&[
            "+98 912 345 6789".into(),
            "+989123456789".into(),
            "+۹۸۹۱۲۳۴۵۶۷۸۹".into(),
        ])
        .unwrap();
        assert_eq!(out, vec!["+989123456789".to_string()]);
        let err = normalize_batch(&["+989123456789".into(), "nope".into()]).unwrap_err();
        assert_eq!(err, 1);
    }

    #[test]
    fn canonical_number_check() {
        assert!(is_canonical_number("+989123456789"));
        assert!(is_canonical_number("+1234567"));
        assert!(!is_canonical_number("989123456789"));
        assert!(!is_canonical_number("+0123456789"));
        assert!(!is_canonical_number("+123456"));
        assert!(!is_canonical_number("+1234567890123456"));
        assert!(!is_canonical_number("+98 9123456789"));
    }

    #[test]
    fn validates_labels_categories_notes_keys() {
        assert_eq!(
            validate_label(Some("  Bank  ".into())).unwrap().as_deref(),
            Some("Bank")
        );
        assert_eq!(validate_label(Some("   ".into())).unwrap(), None);
        assert!(validate_label(Some("x".repeat(65))).is_err());
        assert!(validate_label(Some("bad\nlabel".into())).is_err());
        // Control characters are rejected before trimming.
        assert!(validate_label(Some("\nBank\n".into())).is_err());
        assert!(validate_label(Some("\tBank".into())).is_err());

        assert_eq!(
            validate_category(Some("Telemarketer".into()))
                .unwrap()
                .as_deref(),
            Some("telemarketer")
        );
        assert!(validate_category(Some("bad category".into())).is_err());
        assert!(validate_category(Some("x".repeat(33))).is_err());

        assert_eq!(
            validate_note(Some(" hello \nworld ".into()))
                .unwrap()
                .as_deref(),
            Some("hello \nworld")
        );
        assert!(validate_note(Some("x".repeat(501))).is_err());
        assert!(validate_note(Some("null\0byte".into())).is_err());

        assert_eq!(
            validate_report_key("  abc-123:x.y_z ").unwrap(),
            "abc-123:x.y_z"
        );
        assert!(validate_report_key("").is_err());
        assert!(validate_report_key("has space").is_err());
        assert!(validate_report_key(&"a".repeat(129)).is_err());
    }

    #[test]
    fn shared_fixture_cases() {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/testdata/normalize_cases.json");
        let raw = std::fs::read_to_string(path).expect("fixture readable");
        let cases: Vec<serde_json::Value> = serde_json::from_str(&raw).expect("fixture json");
        assert!(!cases.is_empty());
        for case in cases {
            let input = case["input"].as_str().unwrap();
            let expected = case["output"].as_str();
            let got = normalize_number(input).ok();
            assert_eq!(got.as_deref(), expected, "fixture input {input:?}");
        }
    }
}
