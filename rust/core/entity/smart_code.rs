// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Context-aware Offline Smart Code Extractor (`SmartCodeKind::Otp` & `SmartCodeKind::PickupCode`).
//!
//! Uses a single lazily-initialized `aho_corasick::AhoCorasick` automaton (`OnceLock`) to locate
//! pickup and OTP trigger keywords, then evaluates candidate tokens with bidirectional context
//! window disambiguation (~18 chars before, ~8 chars after) to eliminate false positives on bank
//! card tail numbers (`尾号6789`), transaction amounts (`1200元`), dates, times, and distances.

use std::sync::OnceLock;

use aho_corasick::{AhoCorasick, MatchKind as AcMatchKind};
use smallvec::SmallVec;

use super::{SmartCode, SmartCodeKind};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum KeywordClass {
    /// Explicit label right next to a parcel pickup code (`取件码`, `提货码`, `pickup code`, etc.)
    PickupLabel,
    /// Parcel station / locker / carrier context (`菜鸟驿站`, `丰巢`, `快递柜`, `顺丰`, etc.)
    PickupContext,
    /// Strong explicit OTP label (`验证码`, `动态码`, `verification code`, `passcode`, `otp`, etc.)
    OtpStrong,
    /// Weak English `"code"` keyword requiring extra anti-false-positive context check
    OtpWeak,
}

struct KeywordDef {
    pattern: &'static str,
    class: KeywordClass,
    ascii_word_boundary: bool,
}

// Ordered & matched with `MatchKind::LeftmostLongest` so longer phrases like `"取件验证码"` and
// `"pickup code"` win as `PickupLabel` instead of matching sub-patterns `"验证码"` or `"code"`.
const KEYWORDS: &[KeywordDef] = &[
    // --- Strong Pickup Labels ---
    KeywordDef { pattern: "凭取件码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "取件验证码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "取件编号", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "取货编号", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "取件码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "提货码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "取货码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "出库码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "开柜码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "开箱码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "自提码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "包裹码", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
    KeywordDef { pattern: "pickup code", class: KeywordClass::PickupLabel, ascii_word_boundary: true },
    KeywordDef { pattern: "pick-up code", class: KeywordClass::PickupLabel, ascii_word_boundary: true },
    // --- Pickup Venue / Carrier Context ---
    KeywordDef { pattern: "妈妈驿站", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "菜鸟驿站", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "兔喜生活", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "京东快递", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "快递柜", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "丰巢柜", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "智能柜", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "自提柜", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "代收点", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "驿站", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "丰巢", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "菜鸟", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "兔喜", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "快宝", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "顺丰", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "取件", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    KeywordDef { pattern: "包裹", class: KeywordClass::PickupContext, ascii_word_boundary: false },
    // --- Strong OTP Keywords ---
    KeywordDef { pattern: "验证码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "校验码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "动态密码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "动态码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "确认码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "安全码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "认证码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "随机码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "登录码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "交易码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "授权码", class: KeywordClass::OtpStrong, ascii_word_boundary: false },
    KeywordDef { pattern: "verification code", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "security code", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "auth code", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "login code", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "confirmation code", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "verification", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "passcode", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "one-time", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    KeywordDef { pattern: "otp", class: KeywordClass::OtpStrong, ascii_word_boundary: true },
    // --- Weak English OTP Keyword ---
    KeywordDef { pattern: "code", class: KeywordClass::OtpWeak, ascii_word_boundary: true },
];

static KEYWORD_AC: OnceLock<AhoCorasick> = OnceLock::new();

fn keyword_automaton() -> &'static AhoCorasick {
    KEYWORD_AC.get_or_init(|| {
        let patterns: Vec<&'static str> = KEYWORDS.iter().map(|k| k.pattern).collect();
        AhoCorasick::builder()
            .ascii_case_insensitive(true)
            .match_kind(AcMatchKind::LeftmostLongest)
            .build(&patterns)
            .expect("valid static Aho-Corasick patterns")
    })
}

#[derive(Debug, Clone)]
pub(crate) struct SmartCodeMatch {
    pub kind: SmartCodeKind,
    pub code: String,
    /// Exact `[start_byte, end_byte)` in `body` when extracted from `body`.
    pub body_byte_span: Option<(usize, usize)>,
}

#[derive(Debug, Clone, Copy)]
struct KeywordHit {
    start: usize,
    end: usize,
    class: KeywordClass,
}

#[derive(Debug, Clone, Copy)]
struct RawToken {
    start: usize,
    end: usize,
}

/// Extracts the primary OTP verification code or parcel pickup code from `(title, body)`.
pub fn extract_smart_code(title: &str, body: &str) -> Option<SmartCode> {
    extract_smart_code_with_span(title, body).map(|m| SmartCode {
        kind: m.kind,
        code: m.code,
    })
}

pub(crate) fn extract_smart_code_with_span(title: &str, body: &str) -> Option<SmartCodeMatch> {
    let title_trimmed = title.trim();
    let body_trimmed_empty = body.trim().is_empty();

    if title_trimmed.is_empty() && body_trimmed_empty {
        return None;
    }

    if body_trimmed_empty {
        let hits = collect_keyword_hits(title);
        if hits.is_empty() {
            return None;
        }
        return evaluate_target_text(title, &hits, false, false, false).and_then(|(kind, s, e)| {
            Some(SmartCodeMatch {
                kind,
                code: title.get(s..e)?.to_owned(),
                body_byte_span: None,
            })
        });
    }

    let title_hits = collect_keyword_hits(title);
    let body_hits = collect_keyword_hits(body);
    if title_hits.is_empty() && body_hits.is_empty() {
        return None;
    }

    let title_has_pickup_label = title_hits
        .iter()
        .any(|h| h.class == KeywordClass::PickupLabel);
    let title_has_pickup_ctx = title_has_pickup_label
        || title_hits
            .iter()
            .any(|h| h.class == KeywordClass::PickupContext);
    let title_has_otp = title_hits
        .iter()
        .any(|h| matches!(h.class, KeywordClass::OtpStrong | KeywordClass::OtpWeak));

    if let Some((kind, s, e)) = evaluate_target_text(
        body,
        &body_hits,
        title_has_pickup_label,
        title_has_pickup_ctx,
        title_has_otp,
    ) {
        if let Some(code) = body.get(s..e) {
            return Some(SmartCodeMatch {
                kind,
                code: code.to_owned(),
                body_byte_span: Some((s, e)),
            });
        }
    }

    // Fallback to `title` only if `title` itself contains trigger keywords (so numeric sender IDs
    // like `95555` or `10086` in `title` are never mistaken for codes when `body` is a warning).
    if !title_hits.is_empty() {
        if let Some((kind, s, e)) = evaluate_target_text(title, &title_hits, false, false, false) {
            if let Some(code) = title.get(s..e) {
                return Some(SmartCodeMatch {
                    kind,
                    code: code.to_owned(),
                    body_byte_span: None,
                });
            }
        }
    }

    None
}

fn collect_keyword_hits(text: &str) -> SmallVec<[KeywordHit; 8]> {
    let mut hits = SmallVec::new();
    if text.is_empty() {
        return hits;
    }
    let bytes = text.as_bytes();
    let ac = keyword_automaton();

    for m in ac.find_iter(text) {
        let def = &KEYWORDS[m.pattern().as_usize()];
        let start = m.start();
        let end = m.end();

        if def.ascii_word_boundary {
            if start > 0 && is_ascii_word_char(bytes[start - 1]) {
                continue;
            }
            if end < bytes.len() && is_ascii_word_char(bytes[end]) {
                continue;
            }
        }

        if def.class == KeywordClass::OtpWeak && is_non_otp_english_code_prefix(text, start) {
            continue;
        }

        hits.push(KeywordHit {
            start,
            end,
            class: def.class,
        });
    }
    hits
}

#[inline]
fn is_ascii_word_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

fn is_non_otp_english_code_prefix(text: &str, code_start: usize) -> bool {
    let before = slice_chars_before(text, code_start, 14).trim_end();
    const NON_OTP_MODIFIERS: &[&str] = &[
        "error", "status", "zip", "postal", "area", "country", "promo", "discount", "coupon",
        "dress", "source", "qr", "bar", "stock", "swift",
    ];
    for &bad in NON_OTP_MODIFIERS {
        if before.len() >= bad.len() {
            // `before` may end in CJK (`您的code`): `before.len() - bad.len()` can land inside a
            // multi-byte char, so compare raw bytes instead of slicing `&before[..]`.
            let tail = &before.as_bytes()[before.len() - bad.len()..];
            if tail.eq_ignore_ascii_case(bad.as_bytes()) {
                let prefix_len = before.len() - bad.len();
                if prefix_len == 0 || !is_ascii_word_char(before.as_bytes()[prefix_len - 1]) {
                    return true;
                }
            }
        }
    }
    false
}

fn evaluate_target_text(
    text: &str,
    hits: &[KeywordHit],
    ext_pickup_label: bool,
    ext_pickup_ctx: bool,
    ext_otp: bool,
) -> Option<(SmartCodeKind, usize, usize)> {
    let has_pickup_label = ext_pickup_label
        || hits.iter().any(|h| h.class == KeywordClass::PickupLabel);
    let has_pickup_ctx = has_pickup_label
        || ext_pickup_ctx
        || hits.iter().any(|h| h.class == KeywordClass::PickupContext);
    let has_otp_strong = hits.iter().any(|h| h.class == KeywordClass::OtpStrong);
    let has_otp_any = has_otp_strong
        || ext_otp
        || hits.iter().any(|h| h.class == KeywordClass::OtpWeak);

    let tokens = scan_candidate_tokens(text);
    if tokens.is_empty() {
        return None;
    }

    // 1. If explicit pickup label is present, OR pickup context is present without explicit OTP
    //    label (note: carrier signature like `【顺丰】您的登录验证码为482910` has `has_otp_strong`
    //    and `has_pickup_label == false`, so it routes to OTP first!).
    if has_pickup_label || (has_pickup_ctx && !has_otp_any) {
        if let Some((s, e)) = find_best_pickup_code(text, &tokens, hits, has_pickup_label) {
            return Some((SmartCodeKind::PickupCode, s, e));
        }
    }

    // 2. Evaluate OTP candidates.
    if has_otp_any {
        if let Some((s, e)) = find_best_otp_code(text, &tokens, hits, ext_otp) {
            return Some((SmartCodeKind::Otp, s, e));
        }
    }

    // 3. Secondary fallback: if both carrier/station context and weak `"code"` appeared, check pickup.
    if has_pickup_ctx && !has_pickup_label {
        if let Some((s, e)) = find_best_pickup_code(text, &tokens, hits, false) {
            return Some((SmartCodeKind::PickupCode, s, e));
        }
    }

    None
}

/// Scans maximal ASCII candidate tokens while skipping URL and email spans so query parameters,
/// ports, or URL paths are never mistaken for verification or pickup codes.
fn scan_candidate_tokens(text: &str) -> SmallVec<[RawToken; 12]> {
    let mut out = SmallVec::new();
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;

    while i < len {
        // Skip URLs (`http://`, `https://`, `www.`) so numbers inside links are ignored.
        if let Some(url_end) = skip_url_or_email_at(text, i) {
            i = url_end;
            continue;
        }

        if !bytes[i].is_ascii_alphanumeric() {
            i += 1;
            continue;
        }

        let start = i;
        i += 1;
        while i < len {
            let b = bytes[i];
            if b.is_ascii_alphanumeric()
                || ((b == b'-' || b == b':') && i + 1 < len && bytes[i + 1].is_ascii_alphanumeric())
                || (b == b'.'
                    && i > start
                    && bytes[i - 1].is_ascii_digit()
                    && i + 1 < len
                    && bytes[i + 1].is_ascii_digit())
            {
                // Keep hyphen/colon tokens, decimal numbers (`1200.50`), and dotted dates
                // (`2026.11.25`) intact while splitting sentence-ending period `9527.`.
                i += 1;
            } else if b == b'@' && i + 1 < len && bytes[i + 1].is_ascii_alphanumeric() {
                // Email address (`user123@domain.com`): consume whole email and discard.
                i += 1;
                while i < len
                    && (bytes[i].is_ascii_alphanumeric() || matches!(bytes[i], b'.' | b'-' | b'_'))
                {
                    i += 1;
                }
                break;
            } else {
                break;
            }
        }

        let Some(tok_str) = text.get(start..i) else {
            continue;
        };
        if !tok_str.contains('@') {
            out.push(RawToken { start, end: i });
        }
    }

    out
}

fn skip_url_or_email_at(text: &str, pos: usize) -> Option<usize> {
    let rem = &text.as_bytes()[pos..];
    let is_url = (rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"https://"))
        || (rem.len() >= 7 && rem[..7].eq_ignore_ascii_case(b"http://"))
        || (rem.len() >= 4 && rem[..4].eq_ignore_ascii_case(b"www."));
    if !is_url {
        return None;
    }
    let after_pos = text.get(pos..)?;
    let mut end = pos;
    for (rel, ch) in after_pos.char_indices() {
        if is_url_stop_char(ch) {
            return Some(pos + rel);
        }
        end = pos + rel + ch.len_utf8();
    }
    Some(end)
}

#[inline]
pub(crate) fn is_url_stop_char(ch: char) -> bool {
    if ch.is_whitespace() || ch.is_control() {
        return true;
    }
    if matches!(
        ch,
        '<' | '>' | '"' | '\'' | '`' | '\\' | '^' | '|' | '{' | '}'
    ) {
        return true;
    }
    let cp = ch as u32;
    // Stop cleanly before CJK ideographs, CJK symbols/punctuation, fullwidth forms, smart quotes,
    // dashes, and emoji blocks.
    matches!(
        cp,
        0x2000..=0x206F
            | 0x2600..=0x27BF
            | 0x3000..=0x303F
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xF900..=0xFAFF
            | 0xFE30..=0xFE6F
            | 0xFF00..=0xFFEF
            | 0x1F000..=0x1FFFF
    )
}

// ============================================================================
// Parcel Pickup Code Scoring & Validation
// ============================================================================

fn find_best_pickup_code(
    text: &str,
    tokens: &[RawToken],
    hits: &[KeywordHit],
    has_pickup_label: bool,
) -> Option<(usize, usize)> {
    let mut best: Option<(i32, usize, usize)> = None;

    for tok in tokens {
        let Some(cand) = text.get(tok.start..tok.end) else {
            continue;
        };
        if cand.contains(':') || cand.contains('.') {
            continue;
        }

        let before_18 = slice_chars_before(text, tok.start, 18);
        let after_8 = slice_chars_after(text, tok.end, 8);

        if has_immediate_negative_prefix(before_18, true) || has_negative_unit_suffix(after_8) {
            continue;
        }

        let mut score: i32;
        if is_structured_hyphen_pickup_code(cand) {
            // Structured shelf-layer-number pattern (`3-2-1048`, `A05-2319`, `B2-6018`, `A-12-305`, `88-2910`)
            score = 110;
        } else if !cand.contains('-') && is_plain_pickup_token(cand) {
            // Pure 6-8 digit / alphanumeric code (or 4-5 digit right after explicit `取件码`/`提货码`)
            let near_label = nearest_pickup_label_before_dist(text, hits, tok.start);
            let preceded_by_ping = immediate_clause_before(before_18).contains('凭');

            if cand.len() < 6 && near_label.is_none_or(|d| d > 6) {
                continue;
            }
            if !has_pickup_label && !preceded_by_ping {
                continue;
            }
            score = 65;
        } else {
            continue;
        }

        if let Some(dist) = nearest_pickup_label_before_dist(text, hits, tok.start) {
            if dist <= 6 {
                score += 60 - (dist as i32 * 3);
            } else if dist <= 18 {
                score += 35 - dist as i32;
            }
        } else if immediate_clause_before(before_18).contains('凭') {
            score += 35;
        }

        if score >= 65 && best.is_none_or(|(best_score, _, _)| score > best_score) {
            best = Some((score, tok.start, tok.end));
        }
    }

    best.map(|(_, s, e)| (s, e))
}

fn nearest_pickup_label_before_dist(
    text: &str,
    hits: &[KeywordHit],
    cand_start: usize,
) -> Option<usize> {
    let mut best_dist: Option<usize> = None;
    for h in hits {
        if h.class == KeywordClass::PickupLabel && h.end <= cand_start {
            let Some(gap) = text.get(h.end..cand_start) else {
                continue;
            };
            if !contains_clause_break(gap) {
                let d = gap.chars().count();
                best_dist = Some(best_dist.map_or(d, |cur| cur.min(d)));
            }
        }
    }
    best_dist
}

/// Recognizes structured hyphenated shelf-layer-number pickup codes (`3-2-1048`, `12-4-8821`,
/// `A05-2319`, `B2-6018`, `A-12-305`, `88-2910`) while strictly excluding ISO dates
/// (`2026-11-25`), landlines (`0755-88886666`), 400/800 numbers, and 3-4-4 mobile phones.
pub(crate) fn is_structured_hyphen_pickup_code(cand: &str) -> bool {
    if !cand.contains('-') || !(5..=15).contains(&cand.len()) {
        return false;
    }

    let mut parts: SmallVec<[&str; 4]> = SmallVec::new();
    for p in cand.split('-') {
        if p.is_empty() || !p.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return false;
        }
        parts.push(p);
    }

    let total_digits = cand.bytes().filter(|b| b.is_ascii_digit()).count();
    if !(3..11).contains(&total_digits) {
        return false;
    }

    match parts.as_slice() {
        [p1, p2, p3] => {
            // Exclude ISO date `YYYY-MM-DD` (e.g. `2026-11-25`) and `YY-MM-DD` if all short
            if p1.len() == 4
                && is_all_digits(p1)
                && parse_u32(p1).is_some_and(|y| (1900..=2100).contains(&y))
            {
                return false;
            }
            // Exclude 400/800 service numbers (`400-800-8888`, `800-820-1234`)
            if (*p1 == "400" || *p1 == "800") && p2.len() == 3 && p3.len() == 4 {
                return false;
            }
            // Exclude mobile `1[3-9]x-xxxx-xxxx` (already caught by `total_digits >= 11`, keep explicit)
            if p1.len() == 3
                && p1.starts_with('1')
                && p2.len() == 4
                && p3.len() == 4
                && is_all_digits(p1)
                && is_all_digits(p2)
                && is_all_digits(p3)
            {
                return false;
            }

            let valid_p1 = (1..=4).contains(&p1.len()) && has_valid_shelf_prefix(p1);
            let valid_p2 = (1..=3).contains(&p2.len())
                && p2.bytes().any(|b| b.is_ascii_digit());
            let valid_p3 = (2..=6).contains(&p3.len()) && is_all_digits(p3);
            valid_p1 && valid_p2 && valid_p3
        }
        [p1, p2] => {
            // Exclude area-code landlines (`010-12345678`, `0755-88886666`)
            if p1.starts_with('0') && (3..=4).contains(&p1.len()) && is_all_digits(p1) && p2.len() >= 7 {
                return false;
            }
            // Exclude `YYYY-MM`
            if p1.len() == 4
                && is_all_digits(p1)
                && parse_u32(p1).is_some_and(|y| (1900..=2100).contains(&y))
            {
                return false;
            }
            let valid_p1 = (1..=4).contains(&p1.len()) && has_valid_shelf_prefix(p1);
            let valid_p2 = (3..=6).contains(&p2.len()) && is_all_digits(p2);
            valid_p1 && valid_p2
        }
        _ => false,
    }
}

fn has_valid_shelf_prefix(seg: &str) -> bool {
    if is_all_digits(seg) {
        return (1..=3).contains(&seg.len());
    }
    let letters = seg.bytes().filter(|b| b.is_ascii_alphabetic()).count();
    letters <= 2 && seg.bytes().next().is_some_and(|b| b.is_ascii_alphabetic())
}

fn is_plain_pickup_token(cand: &str) -> bool {
    if !(4..=8).contains(&cand.len()) || !cand.bytes().all(|b| b.is_ascii_alphanumeric()) {
        return false;
    }
    let digits = cand.bytes().filter(|b| b.is_ascii_digit()).count();
    if digits == cand.len() {
        // Pure digits: exclude 4-digit years `2018..=2035` and known 5-digit carrier/express hotlines
        if cand.len() == 4 && parse_u32(cand).is_some_and(|y| (2018..=2035).contains(&y)) {
            return false;
        }
        if is_well_known_short_hotline(cand) {
            return false;
        }
        return true;
    }
    // Alphanumeric pickup code (e.g. `A82910`): 6..=8 chars, >= 3 digits, not currency/tracking prefix
    (6..=8).contains(&cand.len()) && digits >= 3 && !has_non_code_alpha_prefix(cand)
}

// ============================================================================
// OTP Verification Code Scoring & Disambiguation
// ============================================================================

fn find_best_otp_code(
    text: &str,
    tokens: &[RawToken],
    hits: &[KeywordHit],
    ext_otp: bool,
) -> Option<(usize, usize)> {
    let mut best: Option<(i32, usize, usize)> = None;

    for tok in tokens {
        let Some(cand) = text.get(tok.start..tok.end) else {
            continue;
        };
        // Reject time (`12:30`), dates (`2026-11-25`), and decimals (`1200.50`)
        if cand.contains(':') || cand.contains('.') {
            continue;
        }

        let before_18 = slice_chars_before(text, tok.start, 18);
        let after_8 = slice_chars_after(text, tok.end, 8);

        // Context window disambiguation (~18 chars before, ~8 chars after)
        if has_immediate_negative_prefix(before_18, false) || has_negative_unit_suffix(after_8) {
            continue;
        }

        // Compute proximity to OTP keywords in `text`
        let (kw_score, adjacent_explicit_label, preceded_within_4_by_otp) =
            score_otp_keyword_proximity(text, hits, tok.start, tok.end, ext_otp);

        if kw_score <= 0 {
            continue;
        }

        // Validate candidate shape & format score
        let format_score = match classify_otp_token_shape(
            cand,
            adjacent_explicit_label,
            preceded_within_4_by_otp,
        ) {
            Some(s) => s,
            None => continue,
        };

        let total_score = kw_score + format_score;
        if total_score >= 45 && best.is_none_or(|(best_score, _, _)| total_score > best_score) {
            best = Some((total_score, tok.start, tok.end));
        }
    }

    best.map(|(_, s, e)| (s, e))
}

fn classify_otp_token_shape(
    cand: &str,
    adjacent_explicit_label: bool,
    preceded_within_4_by_otp: bool,
) -> Option<i32> {
    if is_all_digits(cand) {
        if !(4..=8).contains(&cand.len()) {
            return None;
        }
        // Reject 4-digit years `2018..=2035` unless explicitly preceded within 4 chars by `验证码` / `code`!
        if cand.len() == 4
            && parse_u32(cand).is_some_and(|y| (2018..=2035).contains(&y))
            && !preceded_within_4_by_otp
        {
            return None;
        }
        return Some(match cand.len() {
            6 => 32,
            4 => 22,
            5 | 8 => 18,
            7 => 16,
            _ => 10,
        });
    }

    // `G-123456` style prefix: single uppercase ASCII letter + `'-'` + 4..=8 digits
    if let Some((prefix, digits)) = cand.split_once('-') {
        if prefix.len() == 1
            && prefix.as_bytes()[0].is_ascii_uppercase()
            && (4..=8).contains(&digits.len())
            && is_all_digits(digits)
        {
            return Some(if digits.len() == 6 { 30 } else { 20 });
        }
        return None;
    }

    // 6..=8 alphanumeric with >= 2 digits ONLY when immediately adjacent to explicit OTP label
    // like `验证码：A8F92K` or `verification code: A8F92K`
    if adjacent_explicit_label
        && (6..=8).contains(&cand.len())
        && cand.bytes().all(|b| b.is_ascii_alphanumeric())
        && !has_non_code_alpha_prefix(cand)
    {
        let digits = cand.bytes().filter(|b| b.is_ascii_digit()).count();
        if digits >= 2 {
            return Some(24);
        }
    }

    None
}

fn score_otp_keyword_proximity(
    text: &str,
    hits: &[KeywordHit],
    cand_start: usize,
    cand_end: usize,
    ext_otp: bool,
) -> (i32, bool, bool) {
    let mut best_score = if ext_otp { 40 } else { 0 };
    let mut adjacent_explicit_label = false;
    let mut preceded_within_4 = false;

    for h in hits {
        if !matches!(h.class, KeywordClass::OtpStrong | KeywordClass::OtpWeak) {
            continue;
        }
        let strong_bonus = if h.class == KeywordClass::OtpStrong { 20 } else { 0 };

        if h.end <= cand_start {
            let Some(gap) = text.get(h.end..cand_start) else {
                continue;
            };
            let dist = gap.chars().count();
            let same_clause = !contains_clause_break(gap);

            if same_clause && dist <= 4 && is_clean_label_connector(gap) {
                preceded_within_4 = true;
            }
            if same_clause
                && h.class == KeywordClass::OtpStrong
                && dist <= 6
                && is_clean_label_connector(gap)
            {
                adjacent_explicit_label = true;
            }

            let prox = if same_clause {
                if dist <= 4 {
                    120 - (dist as i32 * 3)
                } else if dist <= 14 {
                    98 - (dist as i32 * 3)
                } else if dist <= 28 {
                    60 - dist as i32
                } else {
                    20
                }
            } else if dist <= 24 {
                18
            } else {
                8
            };
            best_score = best_score.max(prox + strong_bonus);
        } else if cand_end <= h.start {
            let Some(gap) = text.get(cand_end..h.start) else {
                continue;
            };
            let dist = gap.chars().count();
            let same_clause = !contains_clause_break(gap);

            let prox = if same_clause {
                if dist <= 6 {
                    102 - (dist as i32 * 2)
                } else if dist <= 24 {
                    88 - dist as i32
                } else {
                    20
                }
            } else if dist <= 20 {
                12
            } else {
                5
            };
            best_score = best_score.max(prox + strong_bonus);
        }
    }

    (best_score, adjacent_explicit_label, preceded_within_4)
}

fn is_clean_label_connector(gap: &str) -> bool {
    gap.chars().all(|c| {
        c.is_whitespace()
            || matches!(
                c,
                ':' | '：' | '=' | '-' | '是' | '为' | '的' | '[' | '【' | '(' | '（' | '「' | '<' | '《' | '"' | '\''
            )
            || c.eq_ignore_ascii_case(&'i')
            || c.eq_ignore_ascii_case(&'s')
    })
}

// ============================================================================
// Bidirectional Context Window Disambiguation (~18 chars before, ~8 chars after)
// ============================================================================

/// Checks the immediate same-clause context (within `before_18`, after any clause break or
/// previous number) for negative prefixes (`尾号`, `末四位`, `卡号`, `账号`, `订单`, `流水`, `金额`,
/// `消费`, `支出`, `余额`, `人民币`, `¥`, `$`, `￥`, `RMB`, `USD`, phone labels, etc.).
///
/// Crucially, if an explicit OTP/pickup label appears *after* a noun like `账号` or `订单`
/// (e.g. `"账号登录验证码：482910"` or `"订单确认码 9527"`), the head noun immediately labeling
/// the candidate is `验证码`/`确认码`, so it is NOT rejected!
pub(crate) fn has_immediate_negative_prefix(before_18: &str, for_pickup: bool) -> bool {
    let local = immediate_clause_before(before_18);
    if local.is_empty() {
        return false;
    }

    const NEG_PREFIXES: &[&str] = &[
        "尾号", "末四位", "后四位", "卡号", "账号", "账户", "订单", "运单", "单号", "流水",
        "金额", "消费", "支出", "扣款", "入账", "转账", "余额", "人民币", "客服", "热线",
        "详询", "致电", "电话", "编号", "¥", "$", "￥",
    ];
    const NEG_ASCII_PREFIXES: &[&str] = &[
        "rmb", "usd", "hkd", "cny", "eur", "ending in", "ending", "last 4", "order #", "order",
        "amount", "balance",
    ];
    const POSITIVE_HEAD_LABELS: &[&str] = &[
        "验证码", "校验码", "动态码", "确认码", "安全码", "认证码", "随机码", "登录码", "交易码",
        "授权码", "取件码", "提货码", "取货码", "自提码", "开柜码", "开箱码",
    ];

    let mut latest_neg_end: Option<usize> = None;

    for &neg in NEG_PREFIXES {
        if for_pickup && neg == "编号" && local.contains("取件编号") {
            continue;
        }
        if let Some(pos) = local.rfind(neg) {
            let end = pos + neg.len();
            latest_neg_end = Some(latest_neg_end.map_or(end, |cur| cur.max(end)));
        }
    }

    let local_lower = local.to_ascii_lowercase();
    for &neg_ascii in NEG_ASCII_PREFIXES {
        if let Some(pos) = local_lower.rfind(neg_ascii) {
            let valid_left = pos == 0 || !is_ascii_word_char(local_lower.as_bytes()[pos - 1]);
            if valid_left {
                let end = pos + neg_ascii.len();
                latest_neg_end = Some(latest_neg_end.map_or(end, |cur| cur.max(end)));
            }
        }
    }

    let Some(neg_end) = latest_neg_end else {
        return false;
    };

    // Check if an explicit code label (`验证码`, `动态码`, `取件码`, `code`, `otp`) sits AFTER
    // the negative noun right before the candidate (e.g. `"账号登录验证码：482910"`).
    let after_neg = local.get(neg_end..).unwrap_or("");
    for &pos_lbl in POSITIVE_HEAD_LABELS {
        if after_neg.contains(pos_lbl) {
            return false;
        }
    }
    let after_neg_lower = local_lower.get(neg_end..).unwrap_or("");
    if after_neg_lower.contains("code") || after_neg_lower.contains("otp") || after_neg_lower.contains("passcode") {
        return false;
    }

    true
}

/// Returns the sub-slice of `before` after the most recent clause delimiter or earlier ASCII digit.
fn immediate_clause_before(before: &str) -> &str {
    let mut cut = 0usize;
    for (idx, ch) in before.char_indices() {
        if is_clause_delimiter(ch) || ch.is_ascii_digit() {
            cut = idx + ch.len_utf8();
        }
    }
    before.get(cut..).unwrap_or("")
}

pub(crate) fn has_negative_unit_suffix(after_8: &str) -> bool {
    let trimmed = after_8.trim_start_matches([' ', '\t']);
    if trimmed.is_empty() {
        return false;
    }

    const CJK_UNITS: &[&str] = &[
        "元", "块", "圆", "米", "公里", "千米", "分钟", "秒", "小时", "年", "月", "日", "号",
        "%", "‰", "折", "栋", "室", "层", "单元", "楼", "次", "笔",
    ];
    for &u in CJK_UNITS {
        if trimmed.starts_with(u) {
            return true;
        }
    }

    const ASCII_MULTI_UNITS: &[&str] = &[
        "gb", "mb", "kb", "tb", "km", "cm", "rmb", "usd", "hkd", "cny", "hrs", "hr", "min", "mins", "sec",
    ];
    let bytes = trimmed.as_bytes();
    for &u in ASCII_MULTI_UNITS {
        if bytes.len() >= u.len()
            && bytes[..u.len()].eq_ignore_ascii_case(u.as_bytes())
            && (bytes.len() == u.len() || !is_ascii_word_char(bytes[u.len()]))
        {
            return true;
        }
    }

    // Single-letter ASCII units (`500m`, `24h`, `60s`) ONLY when directly attached without space
    // so English prose like `"Your code 123456 may expire"` (`" may"`) never triggers!
    if !after_8.starts_with([' ', '\t']) {
        let raw_bytes = after_8.as_bytes();
        if !raw_bytes.is_empty()
            && matches!(raw_bytes[0].to_ascii_lowercase(), b'm' | b'h' | b's')
            && (raw_bytes.len() == 1 || !is_ascii_word_char(raw_bytes[1]))
        {
            return true;
        }
    }

    false
}

#[inline]
fn contains_clause_break(s: &str) -> bool {
    s.chars().any(is_clause_delimiter)
}

#[inline]
fn is_clause_delimiter(ch: char) -> bool {
    matches!(
        ch,
        ',' | '，' | '。' | ';' | '；' | '!' | '！' | '?' | '？' | '\n' | '\r' | '【' | '】'
    )
}

fn has_non_code_alpha_prefix(cand: &str) -> bool {
    const BAD_PREFIXES: &[&str] = &[
        "rmb", "usd", "hkd", "cny", "eur", "vip", "http", "www",
    ];
    let b = cand.as_bytes();
    BAD_PREFIXES.iter().any(|p| {
        b.len() > p.len() && b[..p.len()].eq_ignore_ascii_case(p.as_bytes())
    })
}

fn is_well_known_short_hotline(cand: &str) -> bool {
    if cand.len() == 5 {
        return matches!(
            cand,
            "10086" | "10085" | "10010" | "10015" | "10016" | "10000" | "10001" | "10099" | "11183" | "11185"
        ) || cand.starts_with("95")
            || cand.starts_with("123");
    }
    false
}

#[inline]
pub(crate) fn is_all_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

#[inline]
pub(crate) fn parse_u32(s: &str) -> Option<u32> {
    s.parse::<u32>().ok()
}

/// Returns up to `max_chars` chars immediately before `byte_pos`. Never panics: an out-of-range
/// or non-char-boundary `byte_pos` yields `""`.
pub(crate) fn slice_chars_before(text: &str, byte_pos: usize, max_chars: usize) -> &str {
    let Some(prefix) = text.get(..byte_pos) else {
        return "";
    };
    let mut start = byte_pos;
    for (count, (idx, _)) in prefix.char_indices().rev().enumerate() {
        start = idx;
        if count + 1 >= max_chars {
            break;
        }
    }
    prefix.get(start..).unwrap_or("")
}

/// Returns up to `max_chars` chars starting at `byte_pos`. Never panics: an out-of-range or
/// non-char-boundary `byte_pos` yields `""`.
pub(crate) fn slice_chars_after(text: &str, byte_pos: usize, max_chars: usize) -> &str {
    let Some(suffix) = text.get(byte_pos..) else {
        return "";
    };
    let mut end_rel = suffix.len();
    for (count, (idx, ch)) in suffix.char_indices().enumerate() {
        if count + 1 >= max_chars {
            end_rel = idx + ch.len_utf8();
            break;
        }
    }
    suffix.get(..end_rel).unwrap_or("")
}
