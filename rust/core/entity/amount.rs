// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! `Amount` suppressor recognizer: money amounts and unit quantities (`4120.50元`, `¥99`, `1,280.00元`, `25%`).
//!
//! Emits non-emitted [`CandidateKind::Amount`] suppressor candidates (`Candidate::suppressor`) that
//! win overlaps against `Phone` / `Otp` / `Pickup` candidates when the context fits (see the score
//! bands and shared [`RightUnit`] classification in [`super::arbiter`]).
//!
//! A number is `NUM := DIGITS (',' DDD)* ('.' DIGITS)?` (ASCII or full-width digits; `'.'` or `'．'`).
//! Dotted runs with more than one `.` group (`1.2.3`, `192.168.1.1`) are versions / addresses and
//! never amounts. A number is an amount when ONE of these category rules holds:
//!
//! | rule | example | score |
//! |------|---------|-------|
//! | currency / percent unit right after (optional single space) | `68.40元` `10000元` `1.5万` `25%` `3 USD` | strong |
//! | currency symbol / code / amount verb right before (optional `:`, space, unary `+/-`) | `¥99` `¥-10000` `GBP: 10000` `人民币68.40` `还款为-5000` | strong |
//! | `X分` right after a `元` / `角` / `块` money unit | `3元5角2分` | strong |
//! | ordinal `第` right before | `第10086期` `第3` | strong |
//! | multi-char / ASCII measure unit right after, no code / call cue nearby | `10000积分` `50kg` | strong |
//! | bare decimal (1–2 fraction digits) or `,`-grouped number, no code / pickup cue nearby | `68.40` `1,280` | strong |
//! | bare single-char counter / measure unit right after, no code / call cue nearby | `2笔` `12期` `95555人` `12306步` `10000克` `12345天` | weak |
//!
//! Every candidate covers only the number tokens (never the marker or unary sign), so it can only
//! ever block a phone / code candidate built from those digits.

use super::arbiter::{
    classify_right_unit, contains_keyword, left_window, Candidate, CandidateKind, Recognizer, RightUnit, CODE_CUES,
    PHONE_CUES, SCORE_SUPPRESS_STRONG, SCORE_SUPPRESS_WEAK, UNIT_SUFFIX_EXCEPTIONS,
};
use super::tokenizer::{Token, TokenKind};

/// Pickup-code / parcel cues (in addition to [`CODE_CUES`]) that make an adjacent number a code.
pub(super) const PICKUP_CUES: &[&str] = &[
    "取件码", "取货码", "提货码", "取餐码", "自提码", "出库码", "包裹码", "取件", "取货", "提货", "取餐", "柜号",
    "pickup",
];

/// Currency symbols that may directly precede an amount.
const SYMBOL_PREFIXES: &[char] = &['¥', '￥', '$', '＄', '€', '£', '￡'];
/// ASCII currency codes that may precede an amount (case-insensitive, whole token).
const ALPHA_CURRENCY: &[&str] = &["rmb", "cny", "usd", "hkd", "eur", "gbp", "jpy"];
/// Amount verbs / bank nouns / currency words a CJK run may END with, directly before an amount.
const CJK_PREFIXES: &[&str] = &[
    "人民币", "美元", "港币", "港元", "欧元", "金额", "支出", "收入", "消费", "还款", "转账", "转出", "转入",
    "余额", "扣款", "入账", "到账", "付款", "支付", "退款", "充值", "额度", "可用额度", "信用额度", "年费",
    "手续费", "利息", "共计", "合计", "总计", "累计", "总额", "一共", "总共",
];
/// Single-char amount words that must form the WHOLE CJK run (`共68元`, `计 300`), since as a run
/// suffix they are ambiguous (`公共`, `设计`).
const CJK_PREFIXES_EXACT: &[&str] = &["共", "计"];
/// Ordinal marker a CJK run may END with (`第10086期`).
const ORDINAL_PREFIX: &str = "第";
/// Copulas stripped from the end of a prefix run (`金额为68.40`, `余额是100`).
const PREFIX_COPULAS: &[char] = &['为', '是', '约'];
/// Decimal points.
const DECIMAL_POINTS: &[char] = &['.', '．'];
/// Separators that make a number token the continuation of a preceding number (note `','` is
/// deliberately omitted so spaceless comma-separated clauses like `尾号4729,10000元` still scan
/// the second number).
const CONTINUATION_SEPS: &[char] = &['.', '．', ':', '：', '-', '/'];
/// Unary signs allowed between a left currency/amount marker and the digits (`还款为-5000`, `¥-10000`).
const UNARY_SIGNS: &[char] = &['-', '+', '－'];

/// Suppressor recognizer for money amounts and unit quantities (`4120.50元`, `¥99`, `1,280.00元`, `25%`).
pub(crate) struct AmountRecognizer;

impl Recognizer for AmountRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let mut i = 0usize;
        while i < toks.len() {
            let is_start = toks.get(i).is_some_and(is_num) && !is_continuation(toks, i);
            if !is_start {
                i += 1;
                continue;
            }
            match parse_number(src, toks, i) {
                Ok(n) => {
                    if let Some(score) = classify(src, toks, &n) {
                        out.push(Candidate::suppressor(CandidateKind::Amount, n.start, n.end, score));
                    }
                    i = n.end.max(i + 1);
                }
                Err(skip_to) => {
                    i = skip_to.max(i + 1);
                }
            }
        }
    }
}

// ============================================================================
// Shared numeric / context helpers (also used by `datetime` and `account_ref`)
// ============================================================================

/// `true` for an ASCII or full-width digit run.
#[inline]
pub(super) fn is_num(t: &Token) -> bool {
    matches!(t.kind, TokenKind::Digits | TokenKind::WideDigits)
}

/// Numeric value of a digit run (ASCII or full-width); `None` for non-digit tokens or overflow.
pub(super) fn num_value(src: &str, t: &Token) -> Option<u32> {
    if !is_num(t) {
        return None;
    }
    let mut v: u32 = 0;
    let mut any = false;
    for ch in t.text(src).chars() {
        let d = ch
            .to_digit(10)
            .or_else(|| (ch as u32).checked_sub(0xFF10).filter(|d| *d <= 9))?;
        v = v.checked_mul(10)?.checked_add(d)?;
        any = true;
    }
    any.then_some(v)
}

/// `true` if the digit run at `i` continues a dotted / time / hyphenated run directly before it
/// (`18:30` → `30`, `12-3-4567` → `3`), or directly follows another digit run.
pub(super) fn is_continuation(toks: &[Token], i: usize) -> bool {
    let Some(p) = i.checked_sub(1).and_then(|p| toks.get(p)) else {
        return false;
    };
    if is_num(p) {
        return true;
    }
    p.is_punct_in(CONTINUATION_SEPS) && i.checked_sub(2).and_then(|pp| toks.get(pp)).is_some_and(is_num)
}

/// `true` if a verification-code or pickup-code cue occurs within 3 non-space tokens left of
/// `tok_start` in the same clause.
pub(super) fn code_cue_near(src: &str, toks: &[Token], tok_start: usize) -> bool {
    let w = left_window(src, toks, tok_start, 3, true);
    contains_keyword(w, CODE_CUES) || contains_keyword(w, PICKUP_CUES)
}

/// Index of the token after `i`, skipping one optional single ASCII space.
#[inline]
pub(super) fn adj_next(src: &str, toks: &[Token], i: usize) -> usize {
    if toks.get(i).is_some_and(|t| t.is_single_ascii_space(src)) {
        i + 1
    } else {
        i
    }
}

/// Index of the token before `i`, skipping one optional single ASCII space.
#[inline]
pub(super) fn adj_prev(src: &str, toks: &[Token], i: usize) -> Option<usize> {
    let p = i.checked_sub(1)?;
    if toks.get(p)?.is_single_ascii_space(src) {
        p.checked_sub(1)
    } else {
        Some(p)
    }
}

/// A parsed number spanning tokens `[start, end)`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct NumSpan {
    /// First token (a digit run).
    pub start: usize,
    /// Exclusive end token.
    pub end: usize,
    /// Number of fraction digits (`0` without a decimal point).
    pub frac_len: usize,
    /// `true` if `,` thousands groups were present.
    pub grouped: bool,
}

/// Parses `DIGITS (',' DDD)* ('.' DIGITS)?` starting at digit run `i`. Returns `Err(skip_to)` for
/// a non-digit token or a multi-dot run (`1.2.3`, `192.168.1.1`, `1,111,...,111.2.3`), advancing
/// past every consumed `,DDD` group and `.DIGITS` segment so `AmountRecognizer::scan` stays `O(N)`.
pub(super) fn parse_number(src: &str, toks: &[Token], i: usize) -> Result<NumSpan, usize> {
    let Some(first) = toks.get(i).filter(|t| is_num(t)) else {
        return Err(i.saturating_add(1));
    };
    let mut end = i + 1;
    let mut grouped = false;
    if first.is_digits() && (1..=3).contains(&first.len()) {
        while toks.get(end).is_some_and(|t| t.is_punct(','))
            && toks.get(end + 1).is_some_and(|t| t.is_digits() && t.len() == 3)
        {
            end += 2;
            grouped = true;
        }
    }
    let mut frac_len = 0usize;
    if toks.get(end).is_some_and(|t| t.is_punct_in(DECIMAL_POINTS)) {
        if let Some(f) = toks.get(end + 1).filter(|t| is_num(t)) {
            let more_dots = toks.get(end + 2).is_some_and(|t| t.is_punct_in(DECIMAL_POINTS))
                && toks.get(end + 3).is_some_and(is_num);
            if more_dots {
                let mut skip = end + 4;
                while toks.get(skip).is_some_and(|t| t.is_punct_in(DECIMAL_POINTS))
                    && toks.get(skip + 1).is_some_and(is_num)
                {
                    skip += 2;
                }
                return Err(skip);
            }
            frac_len = f.char_len(src);
            end += 2;
        }
    }
    Ok(NumSpan { start: i, end, frac_len, grouped })
}

// ============================================================================
// Amount classification
// ============================================================================

fn strip_copulas(s: &str) -> &str {
    s.trim_end_matches(PREFIX_COPULAS)
}

fn is_cjk_amount_prefix(run: &str) -> bool {
    let s = strip_copulas(run);
    CJK_PREFIXES.iter().any(|p| s.ends_with(p)) || CJK_PREFIXES_EXACT.contains(&s) || s.ends_with(ORDINAL_PREFIX)
}

/// `true` if a currency symbol / code or an amount verb directly precedes token `start`
/// (optionally separated by unary `'-'`/`'+'`, `:` / `：`, and / or single ASCII spaces).
fn has_left_marker(src: &str, toks: &[Token], start: usize) -> bool {
    let Some(mut j) = adj_prev(src, toks, start) else {
        return false;
    };
    if toks.get(j).is_some_and(|t| t.is_punct_in(UNARY_SIGNS)) {
        let Some(prev_j) = adj_prev(src, toks, j) else {
            return false;
        };
        j = prev_j;
    }
    if toks.get(j).is_some_and(|t| t.is_punct_in(&[':', '：'])) {
        let Some(prev_j) = adj_prev(src, toks, j) else {
            return false;
        };
        let Some(tk) = toks.get(prev_j) else {
            return false;
        };
        if !matches!(tk.kind, TokenKind::Cjk | TokenKind::Alpha) {
            return false;
        }
        j = prev_j;
    }
    let Some(t) = toks.get(j) else {
        return false;
    };
    match t.kind {
        TokenKind::Punct(c) => SYMBOL_PREFIXES.contains(&c),
        TokenKind::Alpha => {
            let s = t.text(src);
            ALPHA_CURRENCY.iter().any(|a| s.eq_ignore_ascii_case(a))
        }
        TokenKind::Cjk => is_cjk_amount_prefix(t.text(src)),
        _ => false,
    }
}

/// `X分` (fen) directly after a `元` / `角` / `块` money unit that itself follows a number
/// (`3元5角2分`).
fn is_fen_after_money(src: &str, toks: &[Token], n: &NumSpan) -> bool {
    let fen = toks.get(n.end).is_some_and(|t| {
        let s = t.text(src);
        t.is_cjk()
            && s.starts_with('分')
            && !s.starts_with("分钟")
            && !UNIT_SUFFIX_EXCEPTIONS.iter().any(|x| s.starts_with(x))
    });
    if !fen {
        return false;
    }
    let Some(p) = n.start.checked_sub(1) else {
        return false;
    };
    let money_unit = toks
        .get(p)
        .is_some_and(|t| t.is_cjk() && matches!(t.text(src), "元" | "角" | "块" | "毛"));
    money_unit && p.checked_sub(1).and_then(|pp| toks.get(pp)).is_some_and(is_num)
}

fn classify(src: &str, toks: &[Token], n: &NumSpan) -> Option<i32> {
    let unit = classify_right_unit(src, toks, n.end);
    if matches!(unit, Some(RightUnit::Currency | RightUnit::Percent)) || is_fen_after_money(src, toks, n) {
        return Some(SCORE_SUPPRESS_STRONG);
    }
    if has_left_marker(src, toks, n.start) {
        return Some(SCORE_SUPPRESS_STRONG);
    }
    if code_cue_near(src, toks, n.start) {
        return None;
    }
    if (1..=2).contains(&n.frac_len) || n.grouped {
        return Some(SCORE_SUPPRESS_STRONG);
    }
    match unit {
        Some(RightUnit::Measure)
            if !contains_keyword(left_window(src, toks, n.start, 3, true), PHONE_CUES) =>
        {
            Some(SCORE_SUPPRESS_STRONG)
        }
        Some(RightUnit::WeakCounter | RightUnit::DayWeek)
            if !contains_keyword(left_window(src, toks, n.start, 3, true), PHONE_CUES) =>
        {
            Some(SCORE_SUPPRESS_WEAK)
        }
        _ => None,
    }
}

// ============================================================================
// Shared test utilities (used by the `amount`, `datetime` and `account_ref` tests)
// ============================================================================

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::string_slice)]
pub(super) mod testutil {
    use super::super::account_ref::AccountRefRecognizer;
    use super::super::arbiter::{
        code_score, run_pipeline, Candidate, CandidateKind, Recognizer, SCORE_CODE_FALLBACK, SCORE_PHONE,
        SCORE_PHONE_CUED,
    };
    use super::super::datetime::DateTimeRecognizer;
    use super::super::tokenizer::{range_text, tokenize, Token};
    use super::AmountRecognizer;

    /// Texts of every candidate `rec` produces for `src` (asserting they are valid suppressors).
    pub fn spans(rec: &dyn Recognizer, src: &str) -> Vec<String> {
        let toks = tokenize(src);
        let mut out = Vec::new();
        rec.scan(src, &toks, &mut out);
        for c in &out {
            assert!(c.kind.is_suppressor(), "{c:?}");
            assert!(!c.emit, "{c:?}");
            assert!(c.tok_start < c.tok_end && c.tok_end <= toks.len(), "{c:?} in {src:?}");
        }
        out.iter()
            .map(|c| range_text(src, &toks, c.tok_start, c.tok_end).to_owned())
            .collect()
    }

    /// Naive stand-in for the real phone / code recognizers: every ASCII digit run of 3+ digits is
    /// a phone (cued when preceded by a call cue) and every un-cued 4..=8 digit run is also a
    /// fallback OTP.
    pub struct NaiveDigits;

    impl Recognizer for NaiveDigits {
        fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
            for (i, t) in toks.iter().enumerate() {
                if !t.is_digits() || t.len() < 3 {
                    continue;
                }
                let v = t.text(src).to_owned();
                let before = super::super::tokenizer::text_before_tok(src, toks, i, 4);
                let cued = super::super::arbiter::contains_keyword(before, super::super::arbiter::PHONE_CUES);
                let ps = if cued { SCORE_PHONE_CUED } else { SCORE_PHONE };
                out.push(Candidate::new(CandidateKind::Phone, i, i + 1, v.clone(), ps));
                if !cued && (4..=8).contains(&t.len()) {
                    out.push(Candidate::new(CandidateKind::Otp, i, i + 1, v, code_score(SCORE_CODE_FALLBACK, 10)));
                }
            }
        }
    }

    /// Emitted `(kind, value)` winners of the three suppressors + [`NaiveDigits`] over `src`.
    pub fn emitted(src: &str) -> Vec<(CandidateKind, String)> {
        let toks = tokenize(src);
        run_pipeline(
            src,
            &toks,
            &[&AmountRecognizer, &DateTimeRecognizer, &AccountRefRecognizer, &NaiveDigits],
        )
        .into_iter()
        .filter(|c| c.emit)
        .map(|c| (c.kind, c.value))
        .collect()
    }

    /// Runs all three suppressors over every char-boundary substring of `src` (never panics, all
    /// ranges valid).
    pub fn all_substrings_safe(src: &str) {
        let bounds: Vec<usize> = src.char_indices().map(|(i, _)| i).chain([src.len()]).collect();
        for (ai, &a) in bounds.iter().enumerate() {
            for &b in bounds.iter().skip(ai) {
                let s = src.get(a..b).unwrap();
                let _ = spans(&AmountRecognizer, s);
                let _ = spans(&DateTimeRecognizer, s);
                let _ = spans(&AccountRefRecognizer, s);
            }
        }
    }
}

/// End-to-end checks of all three suppressors through the public `scan_detail_entities` /
/// `extract_smart_code` entry points.
#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::string_slice)]
mod e2e_tests {
    use super::super::{extract_smart_code, scan_detail_entities, EntityKind, SmartCodeKind};

    /// `(kind, action_value)` of every emitted phone / code span.
    fn numeric_links(text: &str) -> Vec<(EntityKind, String)> {
        scan_detail_entities(text)
            .into_iter()
            .filter(|e| matches!(e.kind, EntityKind::Phone | EntityKind::OtpCode | EntityKind::PickupCode))
            .map(|e| (e.kind, e.action_value))
            .collect()
    }

    fn code(body: &str) -> Option<(SmartCodeKind, String)> {
        extract_smart_code("", body).map(|c| (c.kind, c.code))
    }

    const BANK_A: &str = "【甲银行】您的快享贷(合同尾号4729)于08月15日09时30分还款4120.50元,还款账户尾号7391,本期贷款还款成功。";
    const BANK_B: &str = "【乙银行】您账户8342于11月20日14:25在示例商户快捷支付扣款人民币68.40元，如有疑问请致电95555";
    const BANK_C: &str = "【丙银行】您尾号8899的储蓄卡06月18日09:30支出10000元，余额2,345.67元。";

    #[test]
    fn bank_sms_only_real_phone_survives() {
        assert!(numeric_links(BANK_A).is_empty(), "{:?}", numeric_links(BANK_A));
        assert_eq!(numeric_links(BANK_B), vec![(EntityKind::Phone, "95555".to_owned())]);
        assert!(numeric_links(BANK_C).is_empty(), "{:?}", numeric_links(BANK_C));
        assert_eq!(code(BANK_A), None);
        assert_eq!(code(BANK_B), None);
        assert_eq!(code(BANK_C), None);
    }

    #[test]
    fn otp_survives_amounts_dates_durations_and_refs() {
        let otp = "【示例银行】您尾号1234的卡正在支付100.00元，验证码654321，5分钟内有效，08月15日14:25前使用。";
        assert_eq!(code(otp), Some((SmartCodeKind::Otp, "654321".to_owned())));
        assert_eq!(numeric_links(otp), vec![(EntityKind::OtpCode, "654321".to_owned())]);
        let otp2 = "验证码123456，5分钟内有效";
        assert_eq!(code(otp2), Some((SmartCodeKind::Otp, "123456".to_owned())));
    }

    #[test]
    fn references_and_quantities_are_not_phones_but_cued_phones_are() {
        assert!(numeric_links("房间号10086").is_empty(), "{:?}", numeric_links("房间号10086"));
        assert!(numeric_links("工号10010为您服务").is_empty());
        assert!(numeric_links("订单号SF1234567890已发货").is_empty());
        assert!(numeric_links("2026-11-25 14:25 收入1,280.00元").is_empty());
        let phones = numeric_links("请拨打10086，或致电 95555");
        assert_eq!(
            phones,
            vec![(EntityKind::Phone, "10086".to_owned()), (EntityKind::Phone, "95555".to_owned())]
        );
        assert_eq!(numeric_links("手机号13800138000"), vec![(EntityKind::Phone, "13800138000".to_owned())]);
    }

    #[test]
    fn audit_edge_cases_end_to_end() {
        // Shared unit-exception compounds preserve cued phones and labeled OTPs.
        assert_eq!(numeric_links("请致电95555人民银行"), vec![(EntityKind::Phone, "95555".to_owned())]);
        assert_eq!(numeric_links("请拨打12345天津政务热线"), vec![(EntityKind::Phone, "12345".to_owned())]);
        assert_eq!(numeric_links("请拨打10086周边营业厅"), vec![(EntityKind::Phone, "10086".to_owned())]);
        assert_eq!(numeric_links("10086天猫旗舰店"), vec![(EntityKind::Phone, "10086".to_owned())]);
        assert_eq!(numeric_links("10086位于一楼"), vec![(EntityKind::Phone, "10086".to_owned())]);
        assert_eq!(numeric_links("95555名下账户"), vec![(EntityKind::Phone, "95555".to_owned())]);
        assert_eq!(numeric_links("95555人员专线"), vec![(EntityKind::Phone, "95555".to_owned())]);
        assert_eq!(code("【天猫】验证码6521天猫专用"), Some((SmartCodeKind::Otp, "6521".to_owned())));
        assert_eq!(code("验证码482913万一泄露"), Some((SmartCodeKind::Otp, "482913".to_owned())));
        assert_eq!(code("验证码2026元旦快乐"), Some((SmartCodeKind::Otp, "2026".to_owned())));
        assert_eq!(code("验证码482913角色绑定"), Some((SmartCodeKind::Otp, "482913".to_owned())));
        assert_eq!(code("验证码482913周年庆"), Some((SmartCodeKind::Otp, "482913".to_owned())));

        // Space-separated digits after account refs do not swallow phones / OTPs / pickup codes.
        assert_eq!(numeric_links("尾号4729 13800138000"), vec![(EntityKind::Phone, "13800138000".to_owned())]);
        assert_eq!(code("【示例银行】账户8342 9527 为您的验证码"), Some((SmartCodeKind::Otp, "9527".to_owned())));
        assert_eq!(
            code("【菜鸟驿站】尾号8912 105-2-3048"),
            Some((SmartCodeKind::PickupCode, "105-2-3048".to_owned()))
        );

        // Compound `*编号` in parcel SMS does not leak as pickup, while `自提号` / bare `编号` do.
        assert_eq!(code("【菜鸟驿站】您的包裹已到站，售后编号 12-3456"), None);
        assert!(numeric_links("【菜鸟驿站】您的包裹已到站，售后编号 12-3456").is_empty());
        assert_eq!(code("【菜鸟驿站】取件码请看小程序，会员编号 654321"), None);
        assert_eq!(
            code("【菜鸟驿站】您的自提号：3-2-1048"),
            Some((SmartCodeKind::PickupCode, "3-2-1048".to_owned()))
        );

        // Phone-like `<CJK>号` stays callable; geometric dot masks, spaced colons, merged clauses,
        // spaceless commas, signed amounts, and `CURRENCY: N` are suppressed.
        assert_eq!(numeric_links("固话号：010-12345678"), vec![(EntityKind::Phone, "01012345678".to_owned())]);
        assert_eq!(numeric_links("备用号：13800138000"), vec![(EntityKind::Phone, "13800138000".to_owned())]);
        assert_eq!(
            numeric_links("请致电A座总机号010-12345678"),
            vec![(EntityKind::Phone, "01012345678".to_owned())]
        );
        assert!(numeric_links("工号：●●10010").is_empty());
        assert!(numeric_links("房间号：●●●●10086").is_empty());
        assert!(numeric_links("ID : 12345").is_empty());
        assert!(numeric_links("工号 : 10010").is_empty());
        assert!(numeric_links("请验证您的合同号4008001234").is_empty());
        assert!(numeric_links("请前往菜鸟驿站核实房间号10086").is_empty());
        assert_eq!(code("【示例】验证码，请验证您的工号10010"), None);
        assert!(numeric_links("尾号4729,10000元").is_empty());
        assert!(numeric_links("尾号4729,08月15日09时30分").is_empty());
        assert_eq!(code("Card ending 4321,1800 days,keep verification code safe"), None);
        assert_eq!(code("【示例银行】您的还款为-5000，验证码请勿泄露"), None);
        assert!(numeric_links("退款-4008001234").is_empty());
        assert!(numeric_links("¥-10000").is_empty());
        assert!(numeric_links("GBP: 10000").is_empty());
        assert!(numeric_links("JPY: 12345").is_empty());
        assert!(numeric_links("红包10086人民币").is_empty());
        assert!(numeric_links("价值95555人民币").is_empty());
        assert_eq!(code("【示例】您的验证码：10000人民币红包已到账"), None);
    }
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::string_slice)]
mod tests {
    use super::super::arbiter::CandidateKind;
    use super::super::tokenizer::tokenize;
    use super::testutil::{all_substrings_safe, emitted, spans};
    use super::*;

    fn amounts(src: &str) -> Vec<String> {
        spans(&AmountRecognizer, src)
    }

    fn amount_scores(src: &str) -> Vec<i32> {
        let toks = tokenize(src);
        let mut out = Vec::new();
        AmountRecognizer.scan(src, &toks, &mut out);
        out.into_iter().map(|c| c.score).collect()
    }

    #[test]
    fn currency_units_and_symbols() {
        assert_eq!(amounts("还款4120.50元,还款账户"), vec!["4120.50"]);
        assert_eq!(amounts("支出10000元"), vec!["10000"]);
        assert_eq!(amounts("收入1,280.00元"), vec!["1,280.00"]);
        assert_eq!(amounts("仅需¥99"), vec!["99"]);
        assert_eq!(amounts("￥ 1,999"), vec!["1,999"]);
        assert_eq!(amounts("$12.5 or RMB 300 or 20 USD"), vec!["12.5", "300", "20"]);
        assert_eq!(amounts("GBP: 10000, JPY: 12345"), vec!["10000", "12345"]);
        assert_eq!(amounts("奖金1.5万，市值3亿"), vec!["1.5", "3"]);
        assert_eq!(amounts("10 块钱"), vec!["10"]);
        assert_eq!(amounts("３６元"), vec!["３６"]);
        assert_eq!(amounts("3元5角2分"), vec!["3", "5", "2"]);
        assert_eq!(amounts("优惠25%"), vec!["25"]);
        assert_eq!(amounts("优惠25 ％"), vec!["25"]);
        assert_eq!(amounts("红包10086人民币，价值95555人民币"), vec!["10086", "95555"]);
    }

    #[test]
    fn amount_verbs_signed_amounts_and_bare_decimals() {
        assert_eq!(amounts("快捷支付扣款人民币68.40元"), vec!["68.40"]);
        assert_eq!(amounts("消费 300，余额：5000"), vec!["300", "5000"]);
        assert_eq!(amounts("还款为-5000，退款-4008001234，¥-10000"), vec!["5000", "4008001234", "10000"]);
        assert_eq!(
            amounts("可用额度50000，信用额度80000，年费200，手续费15，利息30，转出1000，转入2000"),
            vec!["50000", "80000", "200", "15", "30", "1000", "2000"]
        );
        assert_eq!(amounts("尾号4729,10000元"), vec!["10000"]);
        assert_eq!(amounts("金额为88"), vec!["88"]);
        assert_eq!(amounts("共 12"), vec!["12"]);
        assert_eq!(amounts("合计2000"), vec!["2000"]);
        assert_eq!(amounts("价格 68.40 起"), vec!["68.40"]);
        assert_eq!(amounts("total 1,280"), vec!["1,280"]);
    }

    #[test]
    fn counters_scores_and_shared_unit_exceptions() {
        assert_eq!(amounts("您有2笔待还，分12期"), vec!["2", "12"]);
        assert_eq!(amounts("共3件包裹"), vec!["3"]);
        assert_eq!(amounts("6位验证码"), vec!["6"]);
        assert_eq!(
            amounts("95555人预约，获得10000积分，步数12306步，重量10000克，签到12345天"),
            vec!["95555", "10000", "12306", "10000", "12345"]
        );
        // Single-char counters emit WEAK (200_000); multi-char `积分` / explicit currency emit STRONG (900_000).
        assert_eq!(
            amount_scores("95555人预约，获得10000积分，支出10000元"),
            vec![SCORE_SUPPRESS_WEAK, SCORE_SUPPRESS_STRONG, SCORE_SUPPRESS_STRONG]
        );
        assert_eq!(amounts("第10086期，第12345位，第3"), vec!["10086", "12345", "3"]);
        // Call cues and shared compound exceptions never suppress.
        assert!(amounts("请致电95555人工服务").is_empty());
        assert!(amounts("请致电95555人民银行").is_empty());
        assert!(amounts("10086天猫旗舰店，10086位于一楼，95555名下账户，95555人员专线").is_empty());
        assert!(amounts("拨打 10086 人").is_empty());
        assert!(amounts("动态码123456次日失效").is_empty());
        assert!(amounts("验证码482913角色绑定，验证码482913万一泄露，验证码2026元旦快乐").is_empty());
        assert!(amounts("验证码 8888 个").is_empty());
        assert!(amounts("取件码1234件").is_empty());
        assert!(amounts("1月1日元旦").is_empty());
    }

    #[test]
    fn negatives_and_boundaries() {
        assert!(amounts("").is_empty());
        assert!(amounts("元").is_empty());
        assert!(amounts("¥").is_empty());
        assert!(amounts("请致电95555").is_empty());
        assert!(amounts("验证码123456，请勿泄露").is_empty());
        assert!(amounts("版本1.2.3和192.168.1.1").is_empty());
        assert!(amounts("公共123").is_empty());
        assert!(amounts("设计123").is_empty());
        assert!(amounts("13800138000").is_empty());
        assert!(amounts("验证码12.34").is_empty());
        // Not a thousands group (4 digits), so neither part is an amount.
        assert!(amounts("1,2345").is_empty());
        assert_eq!(amounts("😀99元😀"), vec!["99"]);
        assert_eq!(amounts("99元"), vec!["99"]);
    }

    #[test]
    fn helpers() {
        let src = "１２,3:45";
        let toks = super::super::tokenizer::tokenize(src);
        assert_eq!(num_value(src, &toks[0]), Some(12));
        assert_eq!(num_value(src, &toks[1]), None);
        assert!(!is_continuation(&toks, 2));
        assert!(is_continuation(&toks, 4));
        assert!(!is_continuation(&toks, 0));
        let big = "99999999999999999999";
        let bt = super::super::tokenizer::tokenize(big);
        assert_eq!(num_value(big, &bt[0]), None);
        assert_eq!(parse_number(src, &toks, 1), Err(2));
    }

    #[test]
    fn pathological_comma_groups_with_multi_dot_tail_is_linear() {
        let mut s = String::with_capacity(1 + 4 * 25_000 + 24);
        s.push('1');
        for _ in 0..25_000 {
            s.push_str(",111");
        }
        s.push_str(".2.3");
        let t0 = std::time::Instant::now();
        assert!(amounts(&s).is_empty());
        assert!(t0.elapsed().as_millis() < 500, "took {:?}", t0.elapsed());
        // Spaceless comma after a rejected multi-dot run still scans a trailing real amount.
        s.push_str(",10000元");
        assert_eq!(amounts(&s), vec!["10000"]);
    }

    #[test]
    fn arbitration_blocks_amount_phones_and_codes_only() {
        assert!(emitted("支出10000元").is_empty());
        assert_eq!(
            emitted("您正在支付100.00元，验证码654321，5分钟内有效"),
            vec![(CandidateKind::Otp, "654321".to_owned())]
        );
        let e = emitted("扣款人民币2500元，请致电95555");
        assert!(e.contains(&(CandidateKind::Phone, "95555".to_owned())), "{e:?}");
        assert!(!e.iter().any(|(_, v)| v == "2500"), "{e:?}");
    }

    #[test]
    fn no_panic_on_every_substring() {
        all_substrings_safe("扣款¥1,280.00元，还款为-5000，GBP: 10000，3元5角2分，25%，RMB 300，1.2.3");
    }
}
