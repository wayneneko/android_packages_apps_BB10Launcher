// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Single-pass, char-boundary-safe tokenizer shared by every entity recognizer.
//!
//! Recognizers never compute raw byte offsets into the scanned text. They address text only through
//! [`Token`]s (whose byte offsets always lie on UTF-8 char boundaries, as they come straight from
//! `char_indices()`) and the safe helpers below, which use `str::get` and therefore can never panic.
//!
//! Token kinds:
//! - [`TokenKind::Digits`]: maximal run of ASCII digits `0-9`.
//! - [`TokenKind::WideDigits`]: maximal run of full-width digits `０-９`.
//! - [`TokenKind::Alpha`]: maximal run of ASCII letters `A-Za-z`.
//! - [`TokenKind::Cjk`]: maximal run of CJK ideographs.
//! - [`TokenKind::Space`]: maximal run of Unicode whitespace.
//! - [`TokenKind::Punct`]: exactly one ASCII / CJK / full-width / general punctuation or currency char.
//! - [`TokenKind::Other`]: exactly one other char (emoji, kana, non-ASCII letters, control chars …).

/// Category of a [`Token`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TokenKind {
    /// Maximal run of ASCII digits (`0-9`).
    Digits,
    /// Maximal run of full-width digits (`０-９`, U+FF10..=U+FF19).
    WideDigits,
    /// Maximal run of ASCII letters (`A-Za-z`).
    Alpha,
    /// Maximal run of CJK ideographs.
    Cjk,
    /// Maximal run of Unicode whitespace.
    Space,
    /// A single punctuation / symbol / currency char (ASCII, Latin-1, general, CJK or full-width).
    Punct(char),
    /// A single other char (emoji, kana, non-ASCII letters, control chars …).
    Other(char),
}

/// Token with exact UTF-8 byte and UTF-16 code-unit offsets (`start` inclusive, `end` exclusive).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Token {
    /// Token category.
    pub kind: TokenKind,
    /// Inclusive UTF-8 byte start (always a char boundary).
    pub byte_start: usize,
    /// Exclusive UTF-8 byte end (always a char boundary).
    pub byte_end: usize,
    /// Inclusive UTF-16 code-unit start.
    pub utf16_start: u32,
    /// Exclusive UTF-16 code-unit end.
    pub utf16_end: u32,
}

impl Token {
    /// Returns this token's text in `src` (`""` if `src` is not the tokenized string).
    #[inline]
    pub fn text<'a>(&self, src: &'a str) -> &'a str {
        src.get(self.byte_start..self.byte_end).unwrap_or("")
    }

    /// Byte length of the token.
    #[inline]
    pub fn len(&self) -> usize {
        self.byte_end.saturating_sub(self.byte_start)
    }

    /// `true` for zero-length tokens (never produced by [`tokenize`]).
    #[inline]
    pub fn is_empty(&self) -> bool {
        self.byte_end <= self.byte_start
    }

    /// `true` for an ASCII digit run.
    #[inline]
    pub fn is_digits(&self) -> bool {
        self.kind == TokenKind::Digits
    }

    /// `true` for an ASCII letter run.
    #[inline]
    pub fn is_alpha(&self) -> bool {
        self.kind == TokenKind::Alpha
    }

    /// `true` for an ASCII digit or ASCII letter run.
    #[inline]
    pub fn is_ascii_alnum(&self) -> bool {
        matches!(self.kind, TokenKind::Digits | TokenKind::Alpha)
    }

    /// `true` for a CJK ideograph run.
    #[inline]
    pub fn is_cjk(&self) -> bool {
        self.kind == TokenKind::Cjk
    }

    /// `true` for a whitespace run.
    #[inline]
    pub fn is_space(&self) -> bool {
        self.kind == TokenKind::Space
    }

    /// `true` if this token is the single punctuation char `c`.
    #[inline]
    pub fn is_punct(&self, c: char) -> bool {
        self.kind == TokenKind::Punct(c)
    }

    /// `true` if this token is a single punctuation char contained in `set`.
    #[inline]
    pub fn is_punct_in(&self, set: &[char]) -> bool {
        matches!(self.kind, TokenKind::Punct(c) if set.contains(&c))
    }

    /// The single char of a `Punct` / `Other` token.
    #[inline]
    pub fn single_char(&self) -> Option<char> {
        match self.kind {
            TokenKind::Punct(c) | TokenKind::Other(c) => Some(c),
            _ => None,
        }
    }

    /// `true` for exactly one ASCII space `' '` (the only space accepted inside grouped numbers).
    #[inline]
    pub fn is_single_ascii_space(&self, src: &str) -> bool {
        self.is_space() && self.text(src) == " "
    }

    /// Number of chars in this token.
    #[inline]
    pub fn char_len(&self, src: &str) -> usize {
        self.text(src).chars().count()
    }
}

/// Tokenizes `src` in a single pass over `char_indices()`.
pub fn tokenize(src: &str) -> Vec<Token> {
    let mut out: Vec<Token> = Vec::with_capacity(src.len() / 3 + 1);
    let mut utf16 = 0u32;
    for (byte_idx, ch) in src.char_indices() {
        let kind = classify_char(ch);
        let ch_utf16 = ch.len_utf16() as u32;
        let byte_end = byte_idx + ch.len_utf8();
        if is_run_kind(kind) {
            if let Some(last) = out.last_mut() {
                if last.kind == kind && last.byte_end == byte_idx {
                    last.byte_end = byte_end;
                    last.utf16_end = utf16 + ch_utf16;
                    utf16 += ch_utf16;
                    continue;
                }
            }
        }
        out.push(Token {
            kind,
            byte_start: byte_idx,
            byte_end,
            utf16_start: utf16,
            utf16_end: utf16 + ch_utf16,
        });
        utf16 += ch_utf16;
    }
    out
}

#[inline]
fn is_run_kind(kind: TokenKind) -> bool {
    matches!(
        kind,
        TokenKind::Digits | TokenKind::WideDigits | TokenKind::Alpha | TokenKind::Cjk | TokenKind::Space
    )
}

/// Classifies one char into its [`TokenKind`].
pub fn classify_char(ch: char) -> TokenKind {
    if ch.is_ascii_digit() {
        return TokenKind::Digits;
    }
    if ch.is_ascii_alphabetic() {
        return TokenKind::Alpha;
    }
    if ch.is_whitespace() {
        return TokenKind::Space;
    }
    if ch.is_ascii_punctuation() {
        return TokenKind::Punct(ch);
    }
    let cp = ch as u32;
    match cp {
        0xFF10..=0xFF19 => TokenKind::WideDigits,
        0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x3134F => TokenKind::Cjk,
        0x00A1..=0x00BF
        | 0x00D7
        | 0x00F7
        | 0x2000..=0x206F
        | 0x20A0..=0x20CF
        | 0x3000..=0x303F
        | 0xFE30..=0xFE6F
        | 0xFF01..=0xFF0F
        | 0xFF1A..=0xFF20
        | 0xFF3B..=0xFF40
        | 0xFF5B..=0xFF65
        | 0xFFE0..=0xFFEF => TokenKind::Punct(ch),
        _ => TokenKind::Other(ch),
    }
}

/// Returns the token at `idx` if any.
#[inline]
pub fn tok_at(toks: &[Token], idx: usize) -> Option<&Token> {
    toks.get(idx)
}

/// Index of the nearest token before `idx` that is not whitespace.
pub fn prev_non_space(toks: &[Token], idx: usize) -> Option<usize> {
    let mut i = idx;
    while i > 0 {
        i -= 1;
        if !toks.get(i)?.is_space() {
            return Some(i);
        }
    }
    None
}

/// Index of the nearest token after `idx` that is not whitespace.
pub fn next_non_space(toks: &[Token], idx: usize) -> Option<usize> {
    let mut i = idx.checked_add(1)?;
    while let Some(t) = toks.get(i) {
        if !t.is_space() {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Text of the token range `[tok_start, tok_end)` (`""` when the range is empty / invalid).
pub fn range_text<'a>(src: &'a str, toks: &[Token], tok_start: usize, tok_end: usize) -> &'a str {
    if tok_start >= tok_end {
        return "";
    }
    match (toks.get(tok_start), toks.get(tok_end - 1)) {
        (Some(a), Some(b)) => src.get(a.byte_start..b.byte_end).unwrap_or(""),
        _ => "",
    }
}

/// Byte range `[start, end)` covered by the token range `[tok_start, tok_end)`.
pub fn range_bytes(toks: &[Token], tok_start: usize, tok_end: usize) -> Option<(usize, usize)> {
    if tok_start >= tok_end {
        return None;
    }
    Some((toks.get(tok_start)?.byte_start, toks.get(tok_end - 1)?.byte_end))
}

/// UTF-16 range `[start, end)` covered by the token range `[tok_start, tok_end)`.
pub fn range_utf16(toks: &[Token], tok_start: usize, tok_end: usize) -> Option<(u32, u32)> {
    if tok_start >= tok_end {
        return None;
    }
    Some((toks.get(tok_start)?.utf16_start, toks.get(tok_end - 1)?.utf16_end))
}

/// Index of the token starting exactly at byte `byte_pos` (binary search).
pub fn token_starting_at(toks: &[Token], byte_pos: usize) -> Option<usize> {
    toks.binary_search_by(|t| t.byte_start.cmp(&byte_pos)).ok()
}

/// Index of the token ending exactly at byte `byte_pos` (binary search).
pub fn token_ending_at(toks: &[Token], byte_pos: usize) -> Option<usize> {
    toks.binary_search_by(|t| t.byte_end.cmp(&byte_pos)).ok()
}

/// Index of the token containing byte `byte_pos` (binary search).
pub fn token_containing(toks: &[Token], byte_pos: usize) -> Option<usize> {
    let idx = toks.partition_point(|t| t.byte_end <= byte_pos);
    toks.get(idx)
        .filter(|t| t.byte_start <= byte_pos && byte_pos < t.byte_end)
        .map(|_| idx)
}

/// Up to `max_chars` chars of `src` immediately before byte `byte_pos` (never panics; `""` on an
/// invalid position).
pub fn chars_before(src: &str, byte_pos: usize, max_chars: usize) -> &str {
    let Some(prefix) = src.get(..byte_pos) else {
        return "";
    };
    if max_chars == 0 {
        return "";
    }
    let mut start = byte_pos;
    for (count, (idx, _)) in prefix.char_indices().rev().enumerate() {
        start = idx;
        if count + 1 >= max_chars {
            break;
        }
    }
    prefix.get(start..).unwrap_or("")
}

/// Up to `max_chars` chars of `src` starting at byte `byte_pos` (never panics; `""` on an invalid
/// position).
pub fn chars_after(src: &str, byte_pos: usize, max_chars: usize) -> &str {
    let Some(suffix) = src.get(byte_pos..) else {
        return "";
    };
    if max_chars == 0 {
        return "";
    }
    let mut end_rel = suffix.len();
    for (count, (idx, ch)) in suffix.char_indices().enumerate() {
        if count + 1 >= max_chars {
            end_rel = idx + ch.len_utf8();
            break;
        }
    }
    suffix.get(..end_rel).unwrap_or("")
}

/// Up to `max_chars` chars before token `tok_idx` (window ends at the token's first byte).
#[inline]
pub fn text_before_tok<'a>(src: &'a str, toks: &[Token], tok_idx: usize, max_chars: usize) -> &'a str {
    toks.get(tok_idx)
        .map_or("", |t| chars_before(src, t.byte_start, max_chars))
}

/// Up to `max_chars` chars after the token range ending (exclusively) at token `tok_end`.
#[inline]
pub fn text_after_tok_end<'a>(src: &'a str, toks: &[Token], tok_end: usize, max_chars: usize) -> &'a str {
    if tok_end == 0 {
        return chars_after(src, 0, max_chars);
    }
    toks.get(tok_end - 1)
        .map_or("", |t| chars_after(src, t.byte_end, max_chars))
}

/// A run of ASCII digit groups joined by a single repeated separator, e.g. `12-3-4567`,
/// `010-12345678`, `138 0013 8000`, `18:17`, or a single `13800138000`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DigitRun {
    /// Token index of the first digit group.
    pub tok_start: usize,
    /// Exclusive token index after the last digit group.
    pub tok_end: usize,
    /// Token indices of each digit group, in order.
    pub groups: smallvec::SmallVec<[usize; 4]>,
    /// The separator joining the groups (`None` for a single group). `' '` means exactly one ASCII
    /// space.
    pub sep: Option<char>,
}

impl DigitRun {
    /// Digit-group lengths (bytes == chars, ASCII).
    pub fn group_lens(&self, toks: &[Token]) -> smallvec::SmallVec<[usize; 4]> {
        self.groups
            .iter()
            .map(|&g| toks.get(g).map_or(0, Token::len))
            .collect()
    }

    /// Concatenated digits of all groups.
    pub fn digits(&self, src: &str, toks: &[Token]) -> String {
        let mut s = String::new();
        for &g in &self.groups {
            if let Some(t) = toks.get(g) {
                s.push_str(t.text(src));
            }
        }
        s
    }

    /// Total number of digits in all groups.
    pub fn digit_count(&self, toks: &[Token]) -> usize {
        self.group_lens(toks).iter().sum()
    }
}

/// Merges the digit groups starting at `Digits` token `start` that are joined by ONE consistent
/// separator from `seps` (a single `Punct` char, or `' '` meaning exactly one ASCII space), up to
/// `max_groups` groups. Returns `None` if `start` is not a `Digits` token.
pub fn merge_digit_run(
    src: &str,
    toks: &[Token],
    start: usize,
    seps: &[char],
    max_groups: usize,
) -> Option<DigitRun> {
    if max_groups == 0 || !toks.get(start)?.is_digits() {
        return None;
    }
    let mut groups: smallvec::SmallVec<[usize; 4]> = smallvec::SmallVec::new();
    groups.push(start);
    let mut sep: Option<char> = None;
    let mut i = start;
    while groups.len() < max_groups {
        let Some(sep_tok) = toks.get(i + 1) else { break };
        let this_sep = if sep_tok.is_single_ascii_space(src) {
            ' '
        } else if let TokenKind::Punct(c) = sep_tok.kind {
            c
        } else {
            break;
        };
        if !seps.contains(&this_sep) || sep.is_some_and(|s| s != this_sep) {
            break;
        }
        if !toks.get(i + 2).is_some_and(Token::is_digits) {
            break;
        }
        sep = Some(this_sep);
        i += 2;
        groups.push(i);
    }
    Some(DigitRun {
        tok_start: start,
        tok_end: i + 1,
        groups,
        sep,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kinds(src: &str) -> Vec<(TokenKind, String)> {
        tokenize(src)
            .iter()
            .map(|t| (t.kind, t.text(src).to_owned()))
            .collect()
    }

    #[test]
    fn tokenizes_mixed_cjk_digits_punct_emoji() {
        let src = "于12月10日01时10分，📦A-1 ３";
        let k = kinds(src);
        assert_eq!(
            k,
            vec![
                (TokenKind::Cjk, "于".to_owned()),
                (TokenKind::Digits, "12".to_owned()),
                (TokenKind::Cjk, "月".to_owned()),
                (TokenKind::Digits, "10".to_owned()),
                (TokenKind::Cjk, "日".to_owned()),
                (TokenKind::Digits, "01".to_owned()),
                (TokenKind::Cjk, "时".to_owned()),
                (TokenKind::Digits, "10".to_owned()),
                (TokenKind::Cjk, "分".to_owned()),
                (TokenKind::Punct('，'), "，".to_owned()),
                (TokenKind::Other('📦'), "📦".to_owned()),
                (TokenKind::Alpha, "A".to_owned()),
                (TokenKind::Punct('-'), "-".to_owned()),
                (TokenKind::Digits, "1".to_owned()),
                (TokenKind::Space, " ".to_owned()),
                (TokenKind::WideDigits, "３".to_owned()),
            ]
        );
        let toks = tokenize(src);
        let emoji = toks.iter().find(|t| t.kind == TokenKind::Other('📦')).unwrap();
        assert_eq!(emoji.utf16_end - emoji.utf16_start, 2);
        assert_eq!(toks.last().unwrap().utf16_end as usize, src.encode_utf16().count());
    }

    #[test]
    fn empty_and_neighbors() {
        assert!(tokenize("").is_empty());
        let src = "a  1";
        let toks = tokenize(src);
        assert_eq!(next_non_space(&toks, 0), Some(2));
        assert_eq!(prev_non_space(&toks, 2), Some(0));
        assert_eq!(prev_non_space(&toks, 0), None);
        assert_eq!(next_non_space(&toks, 2), None);
        assert_eq!(next_non_space(&toks, usize::MAX), None);
    }

    #[test]
    fn digit_runs_merge_consistent_separators() {
        let src = "12-3-4567 010-12345678 +86 138 0013 8000 18:17 1-2 3";
        let toks = tokenize(src);
        let r = merge_digit_run(src, &toks, 0, &['-'], 4).unwrap();
        assert_eq!(r.digits(src, &toks), "1234567");
        assert_eq!(r.group_lens(&toks).as_slice(), &[2, 1, 4]);
        assert_eq!(range_text(src, &toks, r.tok_start, r.tok_end), "12-3-4567");

        let i = token_starting_at(&toks, src.find("010").unwrap()).unwrap();
        let r = merge_digit_run(src, &toks, i, &['-', ' '], 4).unwrap();
        assert_eq!(range_text(src, &toks, r.tok_start, r.tok_end), "010-12345678");

        let i = token_starting_at(&toks, src.find("138").unwrap()).unwrap();
        let r = merge_digit_run(src, &toks, i, &['-', ' '], 3).unwrap();
        assert_eq!(r.sep, Some(' '));
        assert_eq!(r.digits(src, &toks), "13800138000");

        let i = token_starting_at(&toks, src.find("18:").unwrap()).unwrap();
        let r = merge_digit_run(src, &toks, i, &[':'], 3).unwrap();
        assert_eq!(range_text(src, &toks, r.tok_start, r.tok_end), "18:17");

        // Mixed separators stop the run.
        let i = token_starting_at(&toks, src.find("1-2 3").unwrap()).unwrap();
        let r = merge_digit_run(src, &toks, i, &['-', ' '], 4).unwrap();
        assert_eq!(range_text(src, &toks, r.tok_start, r.tok_end), "1-2");
        assert!(merge_digit_run(src, &toks, 0, &['-'], 0).is_none());
    }

    #[test]
    fn char_windows_never_panic() {
        let src = "致电😀95555";
        for b in 0..=src.len() + 2 {
            let _ = chars_before(src, b, 3);
            let _ = chars_after(src, b, 3);
        }
        assert_eq!(chars_before(src, src.len(), 2), "55");
        assert_eq!(chars_after(src, 0, 2), "致电");
        let toks = tokenize(src);
        assert_eq!(token_containing(&toks, 7), Some(1));
        assert_eq!(token_ending_at(&toks, src.len()), Some(2));
        assert_eq!(text_before_tok(src, &toks, 2, 1), "😀");
        assert_eq!(text_after_tok_end(src, &toks, 1, 2), "😀9");
    }
}
