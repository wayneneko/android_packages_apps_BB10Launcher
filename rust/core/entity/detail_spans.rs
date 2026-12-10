// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! CJK-aware single-pass UTF-16 entity span scanner for `HubItemDetailView` (replacing Android `Linkify`).
//!
//! Detects non-overlapping `Url`, `Email`, `PickupCode`, `OtpCode`, and `Phone` spans with exact
//! UTF-16 code-unit offsets (handling surrogate pairs for emojis accurately) and resolves overlaps
//! strictly by priority: `Url` / `Email` > `PickupCode` / `OtpCode` > `Phone`.

use memchr::memchr_iter;
use smallvec::SmallVec;

use super::smart_code::{
    extract_smart_code_with_span, has_immediate_negative_prefix, has_negative_unit_suffix,
    is_all_digits, is_structured_hyphen_pickup_code, is_url_stop_char, parse_u32,
    slice_chars_after, slice_chars_before,
};
use super::{DetectedEntity, EntityKind, SmartCodeKind};

#[derive(Debug, Clone)]
struct ByteEntity {
    kind: EntityKind,
    priority: u8,
    start_byte: usize,
    end_byte: usize,
    action_value: String,
}

#[inline]
fn kind_priority(kind: EntityKind) -> u8 {
    match kind {
        EntityKind::Url | EntityKind::Email => 3,
        EntityKind::PickupCode | EntityKind::OtpCode => 2,
        EntityKind::Phone => 1,
    }
}

/// Scans `text` for clickable `Url`, `Email`, `PickupCode`, `OtpCode`, and `Phone` spans,
/// resolving overlaps by priority and returning entities sorted by `start_utf16`.
pub fn scan_detail_entities(text: &str) -> Vec<DetectedEntity> {
    if text.is_empty() {
        return Vec::new();
    }

    let mut raw: SmallVec<[ByteEntity; 12]> = SmallVec::new();

    // 1. Scan URLs (`https://`, `http://`, `www.`)
    scan_urls(text, &mut raw);

    // 2. Scan Emails (`local@domain.tld`) via SIMD `memchr`
    scan_emails(text, &mut raw);

    // 3. Scan SmartCode (`OtpCode` / `PickupCode`) in body text
    if let Some(sc) = extract_smart_code_with_span("", text) {
        let kind = match sc.kind {
            SmartCodeKind::Otp => EntityKind::OtpCode,
            SmartCodeKind::PickupCode => EntityKind::PickupCode,
        };
        let span = sc
            .body_byte_span
            .or_else(|| text.find(&sc.code).map(|s| (s, s + sc.code.len())));
        if let Some((start_byte, end_byte)) = span {
            if start_byte < end_byte {
                raw.push(ByteEntity {
                    kind,
                    priority: kind_priority(kind),
                    start_byte,
                    end_byte,
                    action_value: sc.code,
                });
            }
        }
    }

    // 4. Scan strictly callable Phone numbers
    scan_phones(text, &mut raw);

    if raw.is_empty() {
        return Vec::new();
    }

    // 5. Resolve overlaps by `(priority DESC, start_byte ASC, byte_len DESC)`
    raw.sort_by(|a, b| {
        b.priority
            .cmp(&a.priority)
            .then_with(|| a.start_byte.cmp(&b.start_byte))
            .then_with(|| {
                b.end_byte
                    .saturating_sub(b.start_byte)
                    .cmp(&a.end_byte.saturating_sub(a.start_byte))
            })
    });

    let mut accepted: SmallVec<[ByteEntity; 12]> = SmallVec::new();
    for cand in raw {
        if cand.start_byte >= cand.end_byte {
            continue;
        }
        let overlaps = accepted
            .iter()
            .any(|acc| cand.start_byte < acc.end_byte && acc.start_byte < cand.end_byte);
        if !overlaps {
            accepted.push(cand);
        }
    }

    accepted.sort_by_key(|e| e.start_byte);

    // 6. Single-pass exact UTF-8 byte -> UTF-16 code-unit offset conversion (emoji surrogate safe!)
    convert_byte_entities_to_utf16(text, accepted.into_vec())
}

fn convert_byte_entities_to_utf16(text: &str, entities: Vec<ByteEntity>) -> Vec<DetectedEntity> {
    let mut out = Vec::with_capacity(entities.len());
    let mut starts_utf16 = vec![0u32; entities.len()];
    let mut ends_utf16 = vec![0u32; entities.len()];

    let mut ent_idx = 0usize;
    let mut utf16_pos = 0u32;

    for (byte_idx, ch) in text.char_indices() {
        while ent_idx < entities.len() && entities[ent_idx].end_byte == byte_idx {
            ends_utf16[ent_idx] = utf16_pos;
            ent_idx += 1;
        }
        if ent_idx < entities.len() && entities[ent_idx].start_byte == byte_idx {
            starts_utf16[ent_idx] = utf16_pos;
        }
        utf16_pos += ch.len_utf16() as u32;
    }

    while ent_idx < entities.len() && entities[ent_idx].end_byte == text.len() {
        ends_utf16[ent_idx] = utf16_pos;
        ent_idx += 1;
    }

    for (i, e) in entities.into_iter().enumerate() {
        out.push(DetectedEntity {
            kind: e.kind,
            start_utf16: starts_utf16[i],
            end_utf16: ends_utf16[i],
            action_value: e.action_value,
        });
    }

    out
}

// ============================================================================
// a) URL Scanner
// ============================================================================

fn scan_urls(text: &str, out: &mut SmallVec<[ByteEntity; 12]>) {
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;

    while i < len {
        let rem = &bytes[i..];
        let scheme_len = if rem.len() >= 8 && rem[..8].eq_ignore_ascii_case(b"https://") {
            if i > 0 && is_url_invalid_prev_for_http(bytes[i - 1]) {
                i += 1;
                continue;
            }
            8usize
        } else if rem.len() >= 7 && rem[..7].eq_ignore_ascii_case(b"http://") {
            if i > 0 && is_url_invalid_prev_for_http(bytes[i - 1]) {
                i += 1;
                continue;
            }
            7usize
        } else if rem.len() >= 4 && rem[..4].eq_ignore_ascii_case(b"www.") {
            if i > 0 && is_url_invalid_prev_for_www(bytes[i - 1]) {
                i += 1;
                continue;
            }
            4usize
        } else {
            i += 1;
            continue;
        };

        let start = i;
        let mut raw_end = start + scheme_len;
        let Some(after_scheme) = text.get(raw_end..) else {
            i += 1;
            continue;
        };
        for (rel, ch) in after_scheme.char_indices() {
            if is_url_stop_char(ch) {
                break;
            }
            raw_end = start + scheme_len + rel + ch.len_utf8();
        }

        let trimmed_end = trim_unbalanced_url_tail(text, start, raw_end, scheme_len);
        let Some(url_slice) = text.get(start..trimmed_end) else {
            i = start + scheme_len;
            continue;
        };
        let is_www = scheme_len == 4;

        let after_scheme = url_slice.get(if is_www { 0 } else { scheme_len }..).unwrap_or("");
        if is_valid_url_after_scheme(after_scheme) {
            let action_value = if is_www {
                let mut s = String::with_capacity(8 + url_slice.len());
                s.push_str("https://");
                s.push_str(url_slice);
                s
            } else {
                url_slice.to_owned()
            };

            out.push(ByteEntity {
                kind: EntityKind::Url,
                priority: kind_priority(EntityKind::Url),
                start_byte: start,
                end_byte: trimmed_end,
                action_value,
            });
            i = trimmed_end;
        } else {
            i = start + scheme_len;
        }
    }
}

#[inline]
fn is_url_invalid_prev_for_http(prev: u8) -> bool {
    prev.is_ascii_alphanumeric() || matches!(prev, b'/' | b'.' | b'_')
}

#[inline]
fn is_url_invalid_prev_for_www(prev: u8) -> bool {
    prev.is_ascii_alphanumeric() || matches!(prev, b'/' | b'.' | b'_' | b'@' | b'-' | b':')
}

fn trim_unbalanced_url_tail(
    text: &str,
    start: usize,
    mut end: usize,
    scheme_len: usize,
) -> usize {
    let min_end = start + scheme_len;
    while end > min_end {
        let Some(slice) = text.get(start..end) else {
            break;
        };
        let Some(last_ch) = slice.chars().next_back() else {
            break;
        };
        let should_strip = match last_ch {
            '.' | ',' | ';' | ':' | '!' | '?' => true,
            ')' => {
                let opens = slice.bytes().filter(|&b| b == b'(').count();
                let closes = slice.bytes().filter(|&b| b == b')').count();
                closes > opens
            }
            ']' => {
                let opens = slice.bytes().filter(|&b| b == b'[').count();
                let closes = slice.bytes().filter(|&b| b == b']').count();
                closes > opens
            }
            _ => false,
        };
        if should_strip {
            end -= last_ch.len_utf8();
        } else {
            break;
        }
    }
    end
}

fn is_valid_url_after_scheme(after_scheme: &str) -> bool {
    if after_scheme.is_empty() {
        return false;
    }
    let host_port = after_scheme
        .split(&['/', '?', '#'][..])
        .next()
        .unwrap_or("");
    let host = if host_port.starts_with('[') {
        // IPv6 literal `[::1]:8080`
        return host_port.contains(']');
    } else {
        host_port.split(':').next().unwrap_or("")
    };

    if host.len() < 3
        || host.starts_with('.')
        || host.ends_with('.')
        || host.starts_with('-')
        || host.ends_with('-')
        || !host.contains('.')
    {
        return false;
    }

    host.split('.').all(|label| {
        !label.is_empty()
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-')
    })
}

// ============================================================================
// b) Email Scanner
// ============================================================================

fn scan_emails(text: &str, out: &mut SmallVec<[ByteEntity; 12]>) {
    let bytes = text.as_bytes();
    let len = bytes.len();

    for at_idx in memchr_iter(b'@', bytes) {
        if at_idx == 0 || at_idx + 3 >= len {
            continue;
        }

        // Expand `local` left across `[A-Za-z0-9._%+-]`
        let mut l = at_idx;
        while l > 0 && is_email_local_byte(bytes[l - 1]) {
            l -= 1;
        }
        // Trim leading dots/hyphens
        while l < at_idx && matches!(bytes[l], b'.') {
            l += 1;
        }
        if l == at_idx || (at_idx - l) > 64 {
            continue;
        }
        // Ensure clean left boundary (not preceded by `/` inside URL userinfo)
        if l > 0 && matches!(bytes[l - 1], b'/') {
            continue;
        }

        let Some(local) = text.get(l..at_idx) else {
            continue;
        };
        if local.ends_with('.')
            || local.contains("..")
            || !local.bytes().any(|b| b.is_ascii_alphanumeric())
        {
            continue;
        }

        // Expand `domain` right across `[A-Za-z0-9.-]`
        let dom_start = at_idx + 1;
        let mut r = dom_start;
        while r < len && is_email_domain_byte(bytes[r]) {
            r += 1;
        }
        while r > dom_start && matches!(bytes[r - 1], b'.' | b'-') {
            r -= 1;
        }
        if r <= dom_start + 2 || (r - dom_start) > 253 {
            continue;
        }

        let Some(domain) = text.get(dom_start..r) else {
            continue;
        };
        if !is_valid_email_domain(domain) {
            continue;
        }

        let Some(email) = text.get(l..r) else {
            continue;
        };
        out.push(ByteEntity {
            kind: EntityKind::Email,
            priority: kind_priority(EntityKind::Email),
            start_byte: l,
            end_byte: r,
            action_value: email.to_owned(),
        });
    }
}

#[inline]
fn is_email_local_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'%' | b'+' | b'-')
}

#[inline]
fn is_email_domain_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-')
}

fn is_valid_email_domain(domain: &str) -> bool {
    let mut count = 0usize;
    let mut last_label = "";
    for label in domain.split('.') {
        if label.is_empty()
            || label.len() > 63
            || label.starts_with('-')
            || label.ends_with('-')
            || !label.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        {
            return false;
        }
        count += 1;
        last_label = label;
    }
    count >= 2
        && (2..=24).contains(&last_label.len())
        && last_label.bytes().all(|b| b.is_ascii_alphabetic())
}

// ============================================================================
// d) Strictly Callable Phone Scanner
// ============================================================================

fn scan_phones(text: &str, out: &mut SmallVec<[ByteEntity; 12]>) {
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;

    while i < len {
        let b = bytes[i];
        if !(b == b'+' || b == b'(' || b.is_ascii_digit()) {
            i += 1;
            continue;
        }

        // Left boundary check: never start inside an alphanumeric/hyphenated/decimal/time token
        if i > 0 && is_phone_invalid_left_boundary(bytes, i) {
            i += 1;
            continue;
        }

        if let Some((end, dialable)) = match_callable_phone_at(text, i) {
            let before_18 = slice_chars_before(text, i, 18);
            let after_8 = slice_chars_after(text, end, 8);

            if !has_phone_negative_context(before_18, after_8) {
                out.push(ByteEntity {
                    kind: EntityKind::Phone,
                    priority: kind_priority(EntityKind::Phone),
                    start_byte: i,
                    end_byte: end,
                    action_value: dialable,
                });
                i = end;
                continue;
            }
        }

        i += 1;
    }
}

fn is_phone_invalid_left_boundary(bytes: &[u8], pos: usize) -> bool {
    let prev = bytes[pos - 1];
    if prev.is_ascii_alphanumeric() || prev == b'+' {
        return true;
    }
    if matches!(prev, b'-' | b'.' | b':' | b'/')
        && pos >= 2
        && bytes[pos - 2].is_ascii_alphanumeric()
    {
        return true;
    }
    false
}

fn is_phone_valid_right_boundary(bytes: &[u8], end: usize) -> bool {
    if end >= bytes.len() {
        return true;
    }
    let next = bytes[end];
    if next.is_ascii_alphanumeric() {
        return false;
    }
    if matches!(next, b'-' | b'.' | b':')
        && end + 1 < bytes.len()
        && bytes[end + 1].is_ascii_alphanumeric()
    {
        return false;
    }
    true
}

fn has_phone_negative_context(before_18: &str, after_8: &str) -> bool {
    const BAD_PHONE_PREFIXES: &[&str] = &[
        "尾号", "末四位", "后四位", "卡号", "账号", "订单", "运单", "单号", "快递单", "流水",
        "金额", "消费", "支出", "余额", "人民币", "取件码", "提货码", "取货码", "验证码",
        "动态码", "校验码", "确认码", "¥", "$", "￥",
    ];

    // Check immediate same-clause segment before the phone candidate
    let mut cut = 0usize;
    for (idx, ch) in before_18.char_indices() {
        if matches!(
            ch,
            ',' | '，' | '。' | ';' | '；' | '!' | '！' | '?' | '？' | '\n' | '\r' | '【' | '】'
        ) || ch.is_ascii_digit()
        {
            cut = idx + ch.len_utf8();
        }
    }
    let local_before = before_18.get(cut..).unwrap_or("");
    for &bad in BAD_PHONE_PREFIXES {
        if local_before.contains(bad) {
            return true;
        }
    }
    // Check `编号` unless preceded by `电话`/`客服`
    if local_before.contains("编号") && !local_before.contains("电话") {
        return true;
    }

    if has_immediate_negative_prefix(before_18, false)
        && !local_before.contains("客服")
        && !local_before.contains("热线")
        && !local_before.contains("详询")
        && !local_before.contains("致电")
        && !local_before.contains("电话")
    {
        return true;
    }

    has_negative_unit_suffix(after_8)
}

fn match_callable_phone_at(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let first = bytes[start];

    // 1. International / `+` prefixed phone (`+86 138 0013 8000`, `+852 9123 4567`, `+1 (415) 555-2671`)
    if first == b'+' {
        return match_intl_plus_phone(text, start);
    }

    // 2. Parenthesized area-code landline `(0755) 88886666` / `(010)12345678`
    if first == b'(' {
        return match_paren_landline(text, start);
    }

    // Must start with ASCII digit from here on
    // 3. Mainland Mobile `1[3-9]\d{9}` or `1[3-9]\d-\d{4}-\d{4}` or `1[3-9]\d \d{4} \d{4}`
    if first == b'1' {
        if let Some(res) = match_mainland_mobile(text, start) {
            return Some(res);
        }
    }

    // 4. 400 / 800 Toll-Free Service Numbers (`400-xxx-xxxx`, `800-xxx-xxxx`, `400xxxxxxx`)
    if first == b'4' || first == b'8' {
        if let Some(res) = match_400_800_phone(text, start) {
            return Some(res);
        }
    }

    // 5. Area-code Landline (`010-12345678`, `0755-88886666`, or contiguous with phone label)
    if first == b'0' {
        if let Some(res) = match_zero_landline(text, start) {
            return Some(res);
        }
    }

    // 6. Known Carrier / Bank / Public Short Service Numbers (`10086`, `10010`, `10000`, `955xx`, `95xxx`, `123xx`)
    if first == b'1' || first == b'9' {
        if let Some(res) = match_short_service_phone(text, start) {
            return Some(res);
        }
    }

    None
}

fn match_intl_plus_phone(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let len = bytes.len();
    if start + 8 > len || !matches!(bytes[start + 1], b'1'..=b'9') {
        return None;
    }

    // Fast structured path for `+86` Mainland China numbers so `+86 13800138000 10086` stops
    // cleanly right after the 11-digit mobile instead of consuming a following number.
    // Compare raw bytes (never `&text[..]`): `+8` may be directly followed by a multi-byte CJK char.
    if start + 3 < len && &bytes[start + 1..start + 3] == b"86" {
        let mut after_cc = start + 3;
        if after_cc < len && matches!(bytes[after_cc], b' ' | b'-') {
            after_cc += 1;
        }
        if let Some((mob_end, mob_digits)) = match_mainland_mobile(text, after_cc) {
            let mut dialable = String::with_capacity(14);
            dialable.push_str("+86");
            dialable.push_str(&mob_digits);
            return Some((mob_end, dialable));
        }
    }

    let mut i = start + 1;
    let mut last_valid_end = start + 1;
    let mut digit_count = 0usize;
    let mut open_parens = 0i32;

    while i < len {
        let b = bytes[i];
        if b.is_ascii_digit() {
            digit_count += 1;
            i += 1;
            if open_parens == 0 {
                last_valid_end = i;
            }
            if digit_count > 15 {
                return None;
            }
        } else if matches!(b, b' ' | b'-') {
            if i > start + 1 && matches!(bytes[i - 1], b' ' | b'-') {
                break;
            }
            // Before crossing a space when we already have a full international phone length,
            // peek at the next contiguous digit run; if adding it would exceed E.164 or start a
            // separate number after >= 11 digits, stop here.
            if b == b' ' && open_parens == 0 && digit_count >= 11 {
                break;
            }
            i += 1;
        } else if b == b'(' && open_parens == 0 {
            open_parens += 1;
            i += 1;
        } else if b == b')' && open_parens == 1 {
            open_parens -= 1;
            i += 1;
            last_valid_end = i;
        } else {
            break;
        }
    }

    let end = last_valid_end;
    if !is_phone_valid_right_boundary(bytes, end) {
        return None;
    }

    let slice = text.get(start..end)?;
    let mut dialable = String::with_capacity(16);
    dialable.push('+');
    for b in slice.bytes() {
        if b.is_ascii_digit() {
            dialable.push(b as char);
        }
    }
    let digits = &dialable[1..];

    if let Some(cn_rest) = digits.strip_prefix("86") {
        if !(9..=12).contains(&cn_rest.len()) {
            return None;
        }
    } else if !(8..=15).contains(&digits.len()) {
        return None;
    }

    Some((end, dialable))
}

fn match_paren_landline(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let rem = text.get(start..)?;
    if !rem.starts_with("(0") {
        return None;
    }
    let close_rel = rem.find(')')?;
    let area = rem.get(1..close_rel)?;
    if !is_valid_cn_area_code(area) {
        return None;
    }
    let mut pos = start + close_rel + 1;
    if pos < bytes.len() && matches!(bytes[pos], b' ' | b'-') {
        pos += 1;
    }
    let local_start = pos;
    while pos < bytes.len() && bytes[pos].is_ascii_digit() {
        pos += 1;
    }
    let local_len = pos - local_start;
    if !(7..=8).contains(&local_len) || !is_phone_valid_right_boundary(bytes, pos) {
        return None;
    }
    let mut dialable = String::with_capacity(area.len() + local_len);
    dialable.push_str(area);
    dialable.push_str(text.get(local_start..pos)?);
    Some((pos, dialable))
}

fn match_mainland_mobile(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let len = bytes.len();
    if start + 11 > len || bytes[start] != b'1' || !matches!(bytes[start + 1], b'3'..=b'9') {
        return None;
    }
    if !bytes[start + 2].is_ascii_digit() {
        return None;
    }

    // Contiguous 11 digits: `1[3-9]\d{9}`
    if bytes[start..start + 11].iter().all(|b| b.is_ascii_digit())
        && is_phone_valid_right_boundary(bytes, start + 11)
    {
        return Some((start + 11, text.get(start..start + 11)?.to_owned()));
    }

    // Grouped `138-0013-8000` or `138 0013 8000` (matching separator at idx +3 and +8)
    if start + 13 <= len {
        let sep = bytes[start + 3];
        if matches!(sep, b'-' | b' ')
            && bytes[start + 8] == sep
            && bytes[start + 4..start + 8].iter().all(|b| b.is_ascii_digit())
            && bytes[start + 9..start + 13].iter().all(|b| b.is_ascii_digit())
            && is_phone_valid_right_boundary(bytes, start + 13)
        {
            let mut dialable = String::with_capacity(11);
            dialable.push_str(text.get(start..start + 3)?);
            dialable.push_str(text.get(start + 4..start + 8)?);
            dialable.push_str(text.get(start + 9..start + 13)?);
            return Some((start + 13, dialable));
        }
    }

    None
}

fn match_400_800_phone(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let len = bytes.len();
    if start + 10 > len {
        return None;
    }
    // Compare raw bytes first: `&text[start..start + 3]` panics when e.g. `48元` puts `start + 3`
    // inside a multi-byte UTF-8 char. Once matched, the 3 bytes are ASCII so `prefix` is safe.
    let prefix_bytes = &bytes[start..start + 3];
    if prefix_bytes != b"400" && prefix_bytes != b"800" {
        return None;
    }
    let prefix = text.get(start..start + 3)?;

    // Grouped `400-xxx-xxxx` or `400 xxx xxxx`
    if start + 12 <= len {
        let sep = bytes[start + 3];
        if matches!(sep, b'-' | b' ')
            && bytes[start + 7] == sep
            && bytes[start + 4..start + 7].iter().all(|b| b.is_ascii_digit())
            && bytes[start + 8..start + 12].iter().all(|b| b.is_ascii_digit())
            && is_phone_valid_right_boundary(bytes, start + 12)
        {
            let mut dialable = String::with_capacity(10);
            dialable.push_str(prefix);
            dialable.push_str(text.get(start + 4..start + 7)?);
            dialable.push_str(text.get(start + 8..start + 12)?);
            return Some((start + 12, dialable));
        }
    }

    // Contiguous 10-digit `400xxxxxxx` / `800xxxxxxx`
    if bytes[start + 3..start + 10].iter().all(|b| b.is_ascii_digit())
        && is_phone_valid_right_boundary(bytes, start + 10)
    {
        return Some((start + 10, text.get(start..start + 10)?.to_owned()));
    }

    None
}

fn match_zero_landline(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let len = bytes.len();
    if start + 10 > len || bytes[start] != b'0' {
        return None;
    }

    // Try 3-digit (`010`, `02x`) and 4-digit (`0[3-9]xx`) area codes
    for area_len in [3usize, 4usize] {
        if start + area_len >= len {
            continue;
        }
        // ROOT CAUSE of Hub SMS-open SIGABRT: `&text[start..start + area_len]` panicked for bank SMS
        // like `12月10日01时10分` / `12月09日18:17` where `start + 3` lands inside `时` / `日`. Verify the
        // whole area-code range is ASCII digits BEFORE slicing (`get` as belt-and-braces).
        if !bytes[start..start + area_len].iter().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let Some(area) = text.get(start..start + area_len) else {
            continue;
        };
        if !is_valid_cn_area_code(area) {
            continue;
        }

        let after_area = start + area_len;
        let sep = bytes[after_area];
        if matches!(sep, b'-' | b' ') {
            let local_start = after_area + 1;
            let mut end = local_start;
            while end < len && bytes[end].is_ascii_digit() {
                end += 1;
            }
            let local_len = end - local_start;
            if (7..=8).contains(&local_len) && is_phone_valid_right_boundary(bytes, end) {
                // Ensure it is not a structured pickup code (though valid area codes start with `0` + 7..8 digits)
                if text
                    .get(start..end)
                    .is_some_and(|c| !is_structured_hyphen_pickup_code(c))
                {
                    let mut dialable = String::with_capacity(area_len + local_len);
                    dialable.push_str(area);
                    dialable.push_str(text.get(local_start..end)?);
                    return Some((end, dialable));
                }
            }
        } else if sep.is_ascii_digit() {
            // Contiguous landline without hyphen ONLY when preceded closely by explicit phone cue
            let before_10 = slice_chars_before(text, start, 10);
            let has_phone_cue = ["电话", "致电", "详询", "热线", "客服", "座机", "联系"]
                .iter()
                .any(|cue| before_10.contains(cue));
            if has_phone_cue {
                let mut end = after_area;
                while end < len && bytes[end].is_ascii_digit() {
                    end += 1;
                }
                let local_len = end - after_area;
                if (7..=8).contains(&local_len) && is_phone_valid_right_boundary(bytes, end) {
                    return Some((end, text.get(start..end)?.to_owned()));
                }
            }
        }
    }

    None
}

fn is_valid_cn_area_code(area: &str) -> bool {
    if !is_all_digits(area) {
        return false;
    }
    match area.len() {
        3 => area == "010" || matches!(area.as_bytes()[1], b'2'),
        4 => matches!(area.as_bytes()[1], b'3'..=b'9') && parse_u32(area).is_some(),
        _ => false,
    }
}

fn match_short_service_phone(text: &str, start: usize) -> Option<(usize, String)> {
    let bytes = text.as_bytes();
    let len = bytes.len();
    let mut end = start;
    while end < len && bytes[end].is_ascii_digit() {
        end += 1;
    }
    let dlen = end - start;
    if !(5..=6).contains(&dlen) || !is_phone_valid_right_boundary(bytes, end) {
        return None;
    }
    // Also reject if preceded or followed by `'-'` even when non-digit on other side
    if (start > 0 && bytes[start - 1] == b'-') || (end < len && bytes[end] == b'-') {
        return None;
    }

    let cand = text.get(start..end)?;
    let is_known = match dlen {
        5 => {
            matches!(
                cand,
                "10086"
                    | "10085"
                    | "10010"
                    | "10015"
                    | "10016"
                    | "10000"
                    | "10001"
                    | "10099"
                    | "11183"
                    | "11185"
            ) || cand.starts_with("95")
                || cand.starts_with("123")
        }
        6 => matches!(cand, "950616" | "951058" | "951059"),
        _ => false,
    };

    if is_known {
        Some((end, cand.to_owned()))
    } else {
        None
    }
}
