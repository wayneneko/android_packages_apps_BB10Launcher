// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Context-aware Offline Smart Code recognizer (`SmartCodeKind::Otp` & `SmartCodeKind::PickupCode`).
//!
//! A single lazily-initialized `aho_corasick::AhoCorasick` automaton (`OnceLock`) locates pickup and
//! OTP trigger keywords. Candidate code tokens are merged from the shared token stream
//! ([`super::tokenizer`]) and scored with bidirectional context windows (~18 chars before, ~8 chars
//! after). Every scored candidate becomes an arbiter [`Candidate`]; the amount / date-time /
//! account-reference suppressors run in the same pipeline, so card tails (`尾号6789`), amounts
//! (`1200元`), dates and times can never be chosen as a code.

use std::sync::OnceLock;

use aho_corasick::{AhoCorasick, MatchKind as AcMatchKind};
use smallvec::SmallVec;

use super::arbiter::{
    classify_ascii_unit_word, classify_right_unit, code_score, run_pipeline,
    suppressor_recognizers, Candidate, CandidateKind, Recognizer, SCORE_CODE_FALLBACK,
    SCORE_CODE_PREFERRED,
};
use super::detail_spans::{is_url_stop_tok, url_scheme_len, EmailRecognizer, UrlRecognizer};
use super::tokenizer::{chars_before, range_text, tokenize, Token};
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
    KeywordDef { pattern: "自提号", class: KeywordClass::PickupLabel, ascii_word_boundary: false },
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

/// Keyword hit byte span `[start, end)` (char boundaries: produced by Aho-Corasick on `&str`).
type Hit = (usize, usize);

/// Keyword hits of one text, split by class and sorted by position, plus the sorted byte offsets of
/// every clause delimiter so "same clause" checks are `O(log n)` instead of rescanning gaps.
#[derive(Default)]
struct KeywordIndex {
    pickup_label: SmallVec<[Hit; 4]>,
    otp_strong: SmallVec<[Hit; 4]>,
    otp_weak: SmallVec<[Hit; 4]>,
    has_pickup_ctx: bool,
    breaks: Vec<usize>,
}

impl KeywordIndex {
    fn new(text: &str) -> Self {
        let mut idx = KeywordIndex::default();
        if text.is_empty() {
            return idx;
        }
        let bytes = text.as_bytes();
        for m in keyword_automaton().find_iter(text) {
            let Some(def) = KEYWORDS.get(m.pattern().as_usize()) else {
                continue;
            };
            let (start, end) = (m.start(), m.end());
            if def.ascii_word_boundary {
                let left_word = start > 0 && bytes.get(start - 1).copied().is_some_and(is_ascii_word_char);
                let right_word = bytes.get(end).copied().is_some_and(is_ascii_word_char);
                if left_word || right_word {
                    continue;
                }
            }
            if def.class == KeywordClass::OtpWeak && is_non_otp_english_code_prefix(text, start) {
                continue;
            }
            match def.class {
                KeywordClass::PickupLabel => idx.pickup_label.push((start, end)),
                KeywordClass::PickupContext => idx.has_pickup_ctx = true,
                KeywordClass::OtpStrong => idx.otp_strong.push((start, end)),
                KeywordClass::OtpWeak => idx.otp_weak.push((start, end)),
            }
        }
        if !idx.is_empty() {
            idx.breaks = text
                .char_indices()
                .filter(|&(i, c)| is_clause_delimiter(c) || is_sentence_dot(text, i, c))
                .map(|(i, _)| i)
                .collect();
        }
        idx
    }

    fn is_empty(&self) -> bool {
        self.pickup_label.is_empty() && self.otp_strong.is_empty() && self.otp_weak.is_empty() && !self.has_pickup_ctx
    }

    fn has_any_otp(&self) -> bool {
        !self.otp_strong.is_empty() || !self.otp_weak.is_empty()
    }

    /// `true` if a clause delimiter lies in `[a, b)`.
    fn has_break(&self, a: usize, b: usize) -> bool {
        let i = self.breaks.partition_point(|&p| p < a);
        self.breaks.get(i).is_some_and(|&p| p < b)
    }

    /// Nearest hit of `list` ending at or before `pos`.
    fn nearest_before(list: &[Hit], pos: usize) -> Option<Hit> {
        let i = list.partition_point(|h| h.1 <= pos);
        if i == 0 {
            None
        } else {
            list.get(i - 1).copied()
        }
    }

    /// Nearest hit of `list` starting at or after `pos`.
    fn nearest_after(list: &[Hit], pos: usize) -> Option<Hit> {
        let i = list.partition_point(|h| h.0 < pos);
        list.get(i).copied()
    }
}

/// Char distance cap: every distance threshold used below is `<= 28`, so counting at most
/// `GAP_CAP` chars keeps scoring exact while bounding work on long texts.
const GAP_CAP: usize = 64;

#[inline]
fn gap_chars(text: &str, a: usize, b: usize) -> Option<usize> {
    text.get(a..b).map(|g| g.chars().take(GAP_CAP).count())
}

/// Title-derived routing context and optional precomputed [`KeywordIndex`] passed to the body
/// recognizer so `extract_smart_code` never indexes `title` or `body` twice.
#[derive(Default)]
pub(crate) struct SmartCodeRecognizer<'a> {
    precomputed_idx: Option<&'a KeywordIndex>,
    ext_pickup_label: bool,
    ext_pickup_ctx: bool,
    ext_otp: bool,
}

impl<'a> SmartCodeRecognizer<'a> {
    /// Recognizer for a body scanned without any title context.
    pub(crate) fn body_only() -> Self {
        SmartCodeRecognizer::default()
    }

    fn with_index(idx: &'a KeywordIndex) -> Self {
        SmartCodeRecognizer {
            precomputed_idx: Some(idx),
            ..SmartCodeRecognizer::default()
        }
    }
}

/// A merged candidate code run (`3-2-1048`, `A82910`, `G-482910`, `2026.11.25`, `12:30` …).
#[derive(Debug, Clone, Copy)]
struct CodeRun {
    tok_start: usize,
    tok_end: usize,
    byte_start: usize,
    byte_end: usize,
}

impl Recognizer for SmartCodeRecognizer<'_> {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let owned_idx;
        let idx = if let Some(pre) = self.precomputed_idx {
            pre
        } else {
            owned_idx = KeywordIndex::new(src);
            &owned_idx
        };
        if idx.is_empty() && !(self.ext_pickup_label || self.ext_pickup_ctx || self.ext_otp) {
            return;
        }
        let has_pickup_label = self.ext_pickup_label || !idx.pickup_label.is_empty();
        let has_pickup_ctx = has_pickup_label || self.ext_pickup_ctx || idx.has_pickup_ctx;
        let has_otp_any = self.ext_otp || idx.has_any_otp();

        let runs = code_runs(src, toks);
        if runs.is_empty() {
            return;
        }

        // Routing: an explicit pickup label, or pickup context without any OTP keyword, prefers
        // pickup codes (note: `【顺丰速运】您的登录验证码为482910` has an OTP keyword and no pickup
        // label, so it routes to OTP first). The other class is the fallback band.
        if has_pickup_label || (has_pickup_ctx && !has_otp_any) {
            push_pickup_candidates(src, toks, &runs, idx, has_pickup_label, SCORE_CODE_PREFERRED, out);
            if has_otp_any {
                push_otp_candidates(src, toks, &runs, idx, self.ext_otp, SCORE_CODE_FALLBACK, out);
            }
        } else {
            if has_otp_any {
                push_otp_candidates(src, toks, &runs, idx, self.ext_otp, SCORE_CODE_PREFERRED, out);
            }
            if has_pickup_ctx {
                push_pickup_candidates(src, toks, &runs, idx, false, SCORE_CODE_FALLBACK, out);
            }
        }
    }
}

/// Extracts the primary OTP verification code or parcel pickup code from `(title, body)`.
pub fn extract_smart_code(title: &str, body: &str) -> Option<SmartCode> {
    let title_empty = title.trim().is_empty();
    let body_empty = body.trim().is_empty();
    if title_empty && body_empty {
        return None;
    }
    if body_empty {
        let title_idx = KeywordIndex::new(title);
        if title_idx.is_empty() {
            return None;
        }
        return evaluate_text(title, SmartCodeRecognizer::with_index(&title_idx));
    }

    // Fast path: index `title` and `body` upfront via Aho-Corasick and bail out immediately before
    // tokenization / recognizers / arbitration when neither contains any trigger keyword.
    let title_idx = KeywordIndex::new(title);
    let body_idx = KeywordIndex::new(body);
    if title_idx.is_empty() && body_idx.is_empty() {
        return None;
    }

    let ext = SmartCodeRecognizer {
        precomputed_idx: Some(&body_idx),
        ext_pickup_label: !title_idx.pickup_label.is_empty(),
        ext_pickup_ctx: !title_idx.pickup_label.is_empty() || title_idx.has_pickup_ctx,
        ext_otp: title_idx.has_any_otp(),
    };
    if let Some(sc) = evaluate_text(body, ext) {
        return Some(sc);
    }
    // Fallback to `title` only if `title` itself contains trigger keywords (so numeric sender IDs
    // like `95555` or `10086` in `title` are never mistaken for codes when `body` is a warning).
    if !title_idx.is_empty() {
        return evaluate_text(title, SmartCodeRecognizer::with_index(&title_idx));
    }
    None
}

/// Runs URL/email blockers, the code recognizer, and the suppressors over `text`, returning the
/// winning code (so numeric email local parts like `482913.user@example.com` are blocked by
/// `EmailRecognizer` identically to `scan_detail_entities`).
fn evaluate_text(text: &str, rec: SmartCodeRecognizer<'_>) -> Option<SmartCode> {
    let toks = tokenize(text);
    let [amount, datetime, account] = suppressor_recognizers();
    let recognizers: [&dyn Recognizer; 6] = [
        &UrlRecognizer,
        &EmailRecognizer,
        &rec,
        amount,
        datetime,
        account,
    ];
    run_pipeline(text, &toks, &recognizers)
        .into_iter()
        .find(|c| c.emit && c.kind.is_code())
        .map(|c| SmartCode {
            kind: if c.kind == CandidateKind::Pickup {
                SmartCodeKind::PickupCode
            } else {
                SmartCodeKind::Otp
            },
            code: c.value,
        })
}

#[inline]
fn is_ascii_word_char(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

fn is_non_otp_english_code_prefix(text: &str, code_start: usize) -> bool {
    let before = chars_before(text, code_start, 14).trim_end().as_bytes();
    const NON_OTP_MODIFIERS: &[&str] = &[
        "error", "status", "zip", "postal", "area", "country", "promo", "discount", "coupon",
        "dress", "source", "qr", "bar", "stock", "swift",
    ];
    NON_OTP_MODIFIERS.iter().any(|bad| {
        let Some(prefix_len) = before.len().checked_sub(bad.len()) else {
            return false;
        };
        // Raw byte comparison: `before` may end in CJK (`您的code`).
        before
            .get(prefix_len..)
            .is_some_and(|tail| tail.eq_ignore_ascii_case(bad.as_bytes()))
            && (prefix_len == 0 || !before.get(prefix_len - 1).copied().is_some_and(is_ascii_word_char))
    })
}

/// Merges maximal ASCII candidate runs from the token stream, skipping URLs (numbers inside links
/// are never codes) and discarding email addresses. Runs join adjacent letters/digits, `-`/`:`
/// followed by an alphanumeric (`3-2-1048`, `12:30`), and `.` between digits (`1200.50`).
fn code_runs(src: &str, toks: &[Token]) -> SmallVec<[CodeRun; 12]> {
    let mut out = SmallVec::new();
    let n = toks.len();
    let alnum = |i: usize| toks.get(i).is_some_and(Token::is_ascii_alnum);
    let mut i = 0usize;
    while i < n {
        let Some(t) = toks.get(i) else { break };
        if url_scheme_len(src, t).is_some() {
            i += 1;
            while toks.get(i).is_some_and(|x| !is_url_stop_tok(x)) {
                i += 1;
            }
            continue;
        }
        if !t.is_ascii_alnum() {
            i += 1;
            continue;
        }
        let start = i;
        let mut last = i;
        let mut is_email = false;
        while let Some(next) = toks.get(last + 1) {
            let joins_hyphen_colon = next.is_punct_in(&['-', ':']) && alnum(last + 2);
            let joins_decimal = next.is_punct('.')
                && toks.get(last).is_some_and(Token::is_digits)
                && toks.get(last + 2).is_some_and(Token::is_digits);
            if next.is_ascii_alnum() {
                last += 1;
            } else if joins_hyphen_colon || joins_decimal {
                last += 2;
            } else if next.is_punct('@') && alnum(last + 2) {
                // Email address (`user123@domain.com`): consume the domain and discard.
                last += 2;
                while toks
                    .get(last + 1)
                    .is_some_and(|x| x.is_ascii_alnum() || x.is_punct_in(&['.', '-', '_']))
                {
                    last += 1;
                }
                is_email = true;
                break;
            } else {
                break;
            }
        }
        i = last + 1;
        if is_email {
            continue;
        }
        if let (Some(a), Some(b)) = (toks.get(start), toks.get(last)) {
            out.push(CodeRun {
                tok_start: start,
                tok_end: last + 1,
                byte_start: a.byte_start,
                byte_end: b.byte_end,
            });
        }
    }
    out
}

#[inline]
pub(crate) fn is_url_stop_char(ch: char) -> bool {
    if ch.is_whitespace() || ch.is_control() {
        return true;
    }
    if matches!(ch, '<' | '>' | '"' | '\'' | '`' | '\\' | '^' | '|' | '{' | '}') {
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

/// `true` if `run` is a fused `[Digits, Alpha]` quantity token like `1024MB`, `10000mAh`, `10000m`,
/// or `36000s` (rather than an alphanumeric code like `A8F92K` or `48291S`).
fn is_fused_digits_unit_run(src: &str, toks: &[Token], run: &CodeRun) -> bool {
    if run.tok_end != run.tok_start + 2 {
        return false;
    }
    if !toks.get(run.tok_start).is_some_and(Token::is_digits) {
        return false;
    }
    let Some(alpha) = toks.get(run.tok_start + 1).filter(|t| t.is_alpha()) else {
        return false;
    };
    let s = alpha.text(src);
    classify_ascii_unit_word(s).is_some() || matches!(s, "m" | "h" | "s")
}

/// Checks the unified right-side unit token after `run.tok_end`: unambiguous strong units (`元`,
/// `%`, `分钟`, `km`, `days` …) always block codes; ambiguous single-char counters (`个`, `件`,
/// `套` …) block only when `explicitly_labeled` is `false`.
fn is_blocked_by_right_unit(
    src: &str,
    toks: &[Token],
    run: &CodeRun,
    explicitly_labeled: bool,
) -> bool {
    if is_fused_digits_unit_run(src, toks, run) {
        return true;
    }
    match classify_right_unit(src, toks, run.tok_end) {
        Some(u) if u.is_strong() => true,
        Some(_) => !explicitly_labeled,
        None => false,
    }
}

/// Tie-break inside one raw score: earlier candidates win (matches "first best" selection).
#[inline]
fn ranked_score(band: i32, raw: i32, rank: usize) -> i32 {
    code_score(band, raw) + (999 - rank.min(999) as i32)
}

// ============================================================================
// Parcel Pickup Code Scoring & Validation
// ============================================================================

fn push_pickup_candidates(
    src: &str,
    toks: &[Token],
    runs: &[CodeRun],
    idx: &KeywordIndex,
    has_pickup_label: bool,
    band: i32,
    out: &mut Vec<Candidate>,
) {
    for (rank, run) in runs.iter().enumerate() {
        let cand = range_text(src, toks, run.tok_start, run.tok_end);
        if cand.is_empty() || cand.contains(':') || cand.contains('.') {
            continue;
        }
        let before_18 = chars_before(src, run.byte_start, 18);
        if has_immediate_negative_prefix(before_18, true) {
            continue;
        }

        let (near_label, clean_adjacent_label) =
            nearest_pickup_label_before_info(src, idx, run.byte_start);
        if is_blocked_by_right_unit(src, toks, run, clean_adjacent_label) {
            continue;
        }
        let preceded_by_ping = immediate_clause_before(before_18).contains('凭');
        let mut score: i32;
        if is_structured_hyphen_pickup_code(cand) {
            // Structured shelf-layer-number pattern (`3-2-1048`, `A05-2319`, `B2-6018`, `A-12-305`, `88-2910`)
            score = 110;
        } else if !cand.contains('-') && is_plain_pickup_token(cand) {
            // Pure 6-8 digit / alphanumeric code (or 4-5 digit right after explicit `取件码`/`提货码`)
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

        if let Some(dist) = near_label {
            if dist <= 6 {
                score += 60 - (dist as i32 * 3);
            } else if dist <= 18 {
                score += 35 - dist as i32;
            }
        } else if preceded_by_ping {
            score += 35;
        }

        if score >= 65 {
            out.push(Candidate::new(
                CandidateKind::Pickup,
                run.tok_start,
                run.tok_end,
                cand.to_owned(),
                ranked_score(band, score, rank),
            ));
        }
    }
}

/// Returns `(char distance, clean_adjacent_label)` from the nearest same-clause pickup label before
/// `cand_start`. Only the nearest label can be the minimum: any farther label's gap contains the
/// nearer label's gap.
fn nearest_pickup_label_before_info(
    text: &str,
    idx: &KeywordIndex,
    cand_start: usize,
) -> (Option<usize>, bool) {
    let Some(h) = KeywordIndex::nearest_before(&idx.pickup_label, cand_start) else {
        return (None, false);
    };
    if idx.has_break(h.1, cand_start) {
        return (None, false);
    }
    let dist = gap_chars(text, h.1, cand_start);
    let clean = dist.is_some_and(|d| d <= 6)
        && text.get(h.1..cand_start).is_some_and(is_clean_label_connector);
    (dist, clean)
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

    let is_year = |p: &str| p.len() == 4 && is_all_digits(p) && parse_u32(p).is_some_and(|y| (1900..=2100).contains(&y));
    match parts.as_slice() {
        [p1, p2, p3] => {
            // Exclude ISO date `YYYY-MM-DD` (e.g. `2026-11-25`)
            if is_year(p1) {
                return false;
            }
            // Exclude 400/800 service numbers (`400-800-8888`, `800-820-1234`)
            if (*p1 == "400" || *p1 == "800") && p2.len() == 3 && p3.len() == 4 {
                return false;
            }
            // Exclude mobile `1[3-9]x-xxxx-xxxx`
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
            let valid_p2 = (1..=3).contains(&p2.len()) && p2.bytes().any(|b| b.is_ascii_digit());
            let valid_p3 = (2..=6).contains(&p3.len()) && is_all_digits(p3);
            valid_p1 && valid_p2 && valid_p3
        }
        [p1, p2] => {
            // Exclude area-code landlines (`010-12345678`, `0755-88886666`)
            if p1.starts_with('0') && (3..=4).contains(&p1.len()) && is_all_digits(p1) && p2.len() >= 7 {
                return false;
            }
            // Exclude `YYYY-MM`
            if is_year(p1) {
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
        // Pure digits: exclude 4-digit years `2018..=2035` and well-known 5-digit service hotlines
        if cand.len() == 4 && parse_u32(cand).is_some_and(|y| (2018..=2035).contains(&y)) {
            return false;
        }
        return !is_well_known_short_hotline(cand);
    }
    // Alphanumeric pickup code (e.g. `A82910`): 6..=8 chars, >= 3 digits, not currency/tracking prefix
    (6..=8).contains(&cand.len()) && digits >= 3 && !has_non_code_alpha_prefix(cand)
}

// ============================================================================
// OTP Verification Code Scoring & Disambiguation
// ============================================================================

fn push_otp_candidates(
    src: &str,
    toks: &[Token],
    runs: &[CodeRun],
    idx: &KeywordIndex,
    ext_otp: bool,
    band: i32,
    out: &mut Vec<Candidate>,
) {
    for (rank, run) in runs.iter().enumerate() {
        let cand = range_text(src, toks, run.tok_start, run.tok_end);
        // Reject time (`12:30`), dates (`2026.11.25`), and decimals (`1200.50`)
        if cand.is_empty() || cand.contains(':') || cand.contains('.') {
            continue;
        }
        let before_18 = chars_before(src, run.byte_start, 18);
        if has_immediate_negative_prefix(before_18, false) {
            continue;
        }

        let (kw_score, adjacent_explicit_label, preceded_within_4_by_otp) =
            score_otp_keyword_proximity(src, idx, run.byte_start, run.byte_end, ext_otp);
        if kw_score <= 0 {
            continue;
        }
        if is_blocked_by_right_unit(
            src,
            toks,
            run,
            adjacent_explicit_label || preceded_within_4_by_otp,
        ) {
            continue;
        }
        let Some(format_score) = classify_otp_token_shape(cand, adjacent_explicit_label, preceded_within_4_by_otp)
        else {
            continue;
        };
        let total = kw_score + format_score;
        if total >= 45 {
            out.push(Candidate::new(
                CandidateKind::Otp,
                run.tok_start,
                run.tok_end,
                cand.to_owned(),
                ranked_score(band, total, rank),
            ));
        }
    }
}

fn classify_otp_token_shape(cand: &str, adjacent_explicit_label: bool, preceded_within_4_by_otp: bool) -> Option<i32> {
    if is_all_digits(cand) {
        if !(4..=8).contains(&cand.len()) {
            return None;
        }
        // Reject 4-digit years `2018..=2035` unless explicitly preceded within 4 chars by `验证码` / `code`!
        if cand.len() == 4 && parse_u32(cand).is_some_and(|y| (2018..=2035).contains(&y)) && !preceded_within_4_by_otp {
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
            && prefix.bytes().next().is_some_and(|b| b.is_ascii_uppercase())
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
        && cand.bytes().filter(|b| b.is_ascii_digit()).count() >= 2
    {
        return Some(24);
    }
    None
}

/// Returns `(best proximity score, adjacent explicit strong label, preceded within 4 chars)`.
///
/// Only the nearest hit of each class on each side can maximize the score: a farther hit has a
/// larger distance and its gap contains the nearer hit (so it is never "same clause" or a clean
/// connector when the nearer one is not).
fn score_otp_keyword_proximity(
    text: &str,
    idx: &KeywordIndex,
    cand_start: usize,
    cand_end: usize,
    ext_otp: bool,
) -> (i32, bool, bool) {
    let mut best_score = if ext_otp { 40 } else { 0 };
    let mut adjacent_explicit_label = false;
    let mut preceded_within_4 = false;

    for (list, strong) in [(&idx.otp_strong[..], true), (&idx.otp_weak[..], false)] {
        let strong_bonus = if strong { 20 } else { 0 };

        if let Some(h) = KeywordIndex::nearest_before(list, cand_start) {
            if let Some(dist) = gap_chars(text, h.1, cand_start) {
                let same_clause = !idx.has_break(h.1, cand_start);
                let clean = dist <= 6 && text.get(h.1..cand_start).is_some_and(is_clean_label_connector);
                if same_clause && dist <= 4 && clean {
                    preceded_within_4 = true;
                }
                if same_clause && strong && clean {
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
            }
        }

        if let Some(h) = KeywordIndex::nearest_after(list, cand_end) {
            if let Some(dist) = gap_chars(text, cand_end, h.0) {
                let same_clause = !idx.has_break(cand_end, h.0);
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
        "金额", "消费", "支出", "收入", "还款", "退款", "扣款", "入账", "转账", "到账", "付款",
        "支付", "充值", "余额", "额度", "年费", "手续费", "利息", "转出", "转入", "人民币",
        "客服", "热线", "详询", "致电", "电话", "编号", "¥", "$", "￥", "＄", "€", "£", "￡",
    ];
    const NEG_ASCII_PREFIXES: &[&str] = &[
        "rmb", "usd", "hkd", "cny", "eur", "gbp", "jpy", "ending in", "ending", "last 4",
        "order #", "order", "amount", "balance",
    ];
    const POSITIVE_HEAD_LABELS: &[&str] = &[
        "验证码", "校验码", "动态密码", "动态码", "确认码", "安全码", "认证码", "随机码", "登录码",
        "交易码", "授权码", "取件验证码", "取件编号", "取货编号", "取件码", "提货码", "取货码",
        "出库码", "包裹码", "自提码", "自提号", "开柜码", "开箱码",
    ];

    let mut latest_neg_end: Option<usize> = None;
    for &neg in NEG_PREFIXES {
        if let Some(pos) = local.rfind(neg) {
            // In parcel context, waive `编号` ONLY when it is bare `编号` (`驿站，编号 3-2-1048`)
            // or explicitly `取件编号` / `取货编号` / `凭编号` — never waive compound modifiers
            // like `售后编号`, `会员编号`, `工单编号`, or `订单编号`.
            if for_pickup && neg == "编号" && is_allowed_pickup_bianhao(local, pos) {
                continue;
            }
            let end = pos + neg.len();
            latest_neg_end = Some(latest_neg_end.map_or(end, |cur| cur.max(end)));
        }
    }

    let local_lower = local.to_ascii_lowercase();
    for &neg_ascii in NEG_ASCII_PREFIXES {
        if let Some(pos) = local_lower.rfind(neg_ascii) {
            let valid_left = pos == 0 || !local_lower.as_bytes().get(pos - 1).copied().is_some_and(is_ascii_word_char);
            if valid_left {
                let end = pos + neg_ascii.len();
                latest_neg_end = Some(latest_neg_end.map_or(end, |cur| cur.max(end)));
            }
        }
    }

    let Some(neg_end) = latest_neg_end else {
        return false;
    };

    // An explicit code label (`验证码`, `动态码`, `取件码`, `code`, `otp`) AFTER the negative noun
    // right before the candidate (e.g. `"账号登录验证码：482910"`) wins.
    let after_neg = local.get(neg_end..).unwrap_or("");
    if POSITIVE_HEAD_LABELS.iter().any(|lbl| after_neg.contains(lbl)) {
        return false;
    }
    let after_neg_lower = local_lower.get(neg_end..).unwrap_or("");
    if after_neg_lower.contains("code") || after_neg_lower.contains("otp") || after_neg_lower.contains("passcode") {
        return false;
    }
    true
}

fn is_allowed_pickup_bianhao(local: &str, pos: usize) -> bool {
    let before = local.get(..pos).unwrap_or("");
    match before.chars().next_back() {
        None => true,
        Some(ch) if !is_cjk_ideograph(ch) => true,
        _ => ["取件", "取货", "提货", "自提", "凭"]
            .iter()
            .any(|ok| before.ends_with(ok)),
    }
}

#[inline]
fn is_cjk_ideograph(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x3134F
    )
}

#[inline]
fn is_sentence_dot(text: &str, byte_idx: usize, ch: char) -> bool {
    ch == '.'
        && text
            .get(byte_idx + 1..)
            .and_then(|s| s.chars().next())
            .is_none_or(char::is_whitespace)
}

/// Returns the sub-slice of `before` after the most recent clause delimiter or earlier ASCII digit.
fn immediate_clause_before(before: &str) -> &str {
    let mut cut = 0usize;
    for (idx, ch) in before.char_indices() {
        if is_clause_delimiter(ch) || ch.is_ascii_digit() || is_sentence_dot(before, idx, ch) {
            cut = idx + ch.len_utf8();
        }
    }
    before.get(cut..).unwrap_or("")
}

#[inline]
fn is_clause_delimiter(ch: char) -> bool {
    matches!(
        ch,
        ',' | '，' | '。' | ';' | '；' | '!' | '！' | '?' | '？' | '\n' | '\r' | '【' | '】'
    )
}

fn has_non_code_alpha_prefix(cand: &str) -> bool {
    const BAD_PREFIXES: &[&str] = &["rmb", "usd", "hkd", "cny", "eur", "vip", "http", "www"];
    let b = cand.as_bytes();
    BAD_PREFIXES.iter().any(|p| {
        b.len() > p.len() && b.get(..p.len()).is_some_and(|w| w.eq_ignore_ascii_case(p.as_bytes()))
    })
}

fn is_well_known_short_hotline(cand: &str) -> bool {
    cand.len() == 5 && super::detail_spans::is_known_service_number(cand)
}

#[inline]
pub(crate) fn is_all_digits(s: &str) -> bool {
    !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit())
}

#[inline]
pub(crate) fn parse_u32(s: &str) -> Option<u32> {
    s.parse::<u32>().ok()
}
