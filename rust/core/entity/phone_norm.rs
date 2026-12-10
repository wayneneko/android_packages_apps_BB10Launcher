// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Fast, zero-regex phone normalization, candidate extraction, and whitespace-collapsed
//! snippet generation matching `HubDeduplicator` 1:1.

/// Extracts up to the last 10 ASCII digits (`'0'..='9'`) from `raw`, matching
/// `HubDeduplicator.normalizePhoneDigits` 1:1.
pub fn normalize_phone_digits(raw: &str) -> String {
    let mut rev: smallvec::SmallVec<[u8; 10]> =
        raw.bytes().rev().filter(u8::is_ascii_digit).take(10).collect();
    rev.reverse();
    rev.into_iter().map(char::from).collect()
}

/// Fast state-machine phone candidate extractor matching `HubDeduplicator.extractPhoneCandidates`
/// semantics (`\+?[0-9][0-9\s\-().]{5,}[0-9]` + whole-field check, normalized to trailing 7..=10
/// digits and deduplicated in deterministic encounter order).
pub fn extract_phone_candidates(fields: &[&str]) -> Vec<String> {
    let mut candidates: Vec<String> = Vec::new();
    let mut seen: Option<rustc_hash::FxHashSet<String>> = None;

    for &field in fields {
        if field.trim().is_empty() {
            continue;
        }

        // 1. Direct whole-field check: `direct.length in 7..10 && field.all { it in '0'..'9' || it in "+- ()\t" }`
        if field
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'+' | b'-' | b' ' | b'(' | b')' | b'\t'))
        {
            let direct = normalize_phone_digits(field);
            if (7..=10).contains(&direct.len()) {
                push_unique(&mut candidates, &mut seen, direct);
            }
        }

        // 2. Token scan matching `\+?[0-9][0-9\s\-().]{5,}[0-9]` greedily.
        // Note: optional leading `+` adds no digits and does not count toward the `[0-9]..[0-9]`
        // length >= 7 requirement. Any maximal run in `[0-9\s\-().]` starting with `[0-9]` and
        // trimmed back to its last `[0-9]` that contains >= 7 ASCII digits automatically has
        // run length >= 7.
        let mut iter = field.char_indices().peekable();
        while let Some((start_idx, ch)) = iter.next() {
            if !ch.is_ascii_digit() {
                continue;
            }

            let mut last_digit_end = start_idx + 1;
            let mut digit_count = 1usize;

            while let Some(&(idx, next_ch)) = iter.peek() {
                if next_ch.is_ascii_digit() {
                    digit_count += 1;
                    last_digit_end = idx + 1;
                    iter.next();
                } else if is_phone_token_sep(next_ch) {
                    iter.next();
                } else {
                    break;
                }
            }

            if digit_count >= 7 && (last_digit_end - start_idx) >= 7 {
                let norm = normalize_phone_digits(field.get(start_idx..last_digit_end).unwrap_or(""));
                if norm.len() >= 7 {
                    push_unique(&mut candidates, &mut seen, norm);
                }
            }
        }
    }

    candidates
}

#[inline]
fn is_phone_token_sep(ch: char) -> bool {
    ch.is_whitespace() || matches!(ch, '-' | '(' | ')' | '.')
}

fn push_unique(
    vec: &mut Vec<String>,
    seen: &mut Option<rustc_hash::FxHashSet<String>>,
    item: String,
) {
    if let Some(set) = seen {
        if set.insert(item.clone()) {
            vec.push(item);
        }
        return;
    }
    if vec.iter().any(|existing| existing == &item) {
        return;
    }
    vec.push(item);
    if vec.len() == 16 {
        let mut set = rustc_hash::FxHashSet::with_capacity_and_hasher(32, Default::default());
        for existing in vec.iter() {
            set.insert(existing.clone());
        }
        *seen = Some(set);
    }
}

/// Trims leading/trailing whitespace, collapses any contiguous whitespace run to a single `' '`,
/// lowercases ASCII & Unicode characters, and truncates at `max_chars` Unicode scalar values
/// without compiling any regex (matching `HubDeduplicator.normalizeSnippet`).
pub fn collapse_whitespace_snippet(text: &str, max_chars: usize) -> String {
    if max_chars == 0 || text.is_empty() {
        return String::new();
    }

    let cap = text.len().min(max_chars.saturating_mul(4));
    let mut out = String::with_capacity(cap);
    let mut char_count = 0usize;
    let mut started = false;
    let mut pending_space = false;

    for ch in text.chars() {
        if ch.is_whitespace() {
            if started {
                pending_space = true;
            }
            continue;
        }

        if pending_space {
            if char_count >= max_chars {
                break;
            }
            out.push(' ');
            char_count += 1;
            pending_space = false;
        }

        started = true;
        if ch.is_ascii() {
            if char_count >= max_chars {
                break;
            }
            out.push(ch.to_ascii_lowercase());
            char_count += 1;
        } else {
            for lc in ch.to_lowercase() {
                if char_count >= max_chars {
                    return out;
                }
                out.push(lc);
                char_count += 1;
            }
        }
    }

    out
}
