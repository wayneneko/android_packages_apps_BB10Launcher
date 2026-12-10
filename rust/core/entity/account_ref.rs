// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! `AccountRef` suppressor recognizer: account / card / contract / order references (`尾号7391`, `(合同尾号4729)`, `账户8342`).
//!
//! Emits non-emitted [`CandidateKind::AccountRef`] suppressor candidates (`Candidate::suppressor`)
//! that win overlaps against `Phone` / `Otp` / `Pickup` candidates (see the score bands in
//! [`super::arbiter`]).
//!
//! Rule: a reference cue directly followed (optionally through up to three separator tokens such as
//! optional space + `:` `：` `#` `＃` `.` + optional space) by a reference body. The body is a
//! contiguous run of digit / ASCII-letter / mask (`*` `＊` `•` `●`) tokens with `-` between body
//! segments (plus formatted `3..=4`-digit space-separated card groups of 3+ groups / 12–19 total
//! digits after full card/account cues, never after `尾号`); it must contain at least one digit.
//!
//! Cues:
//! - Explicit CJK reference cues (`SCORE_SUPPRESS_STRONG`): a CJK run ENDING with `尾号 卡号 账号
//!   账户 帐号 帐户 合同号 单号 工号 编号 证件号 证件号码 身份证 身份证号 身份证号码 户号 会员号
//!   客户号 保单号 流水号 交易号` (an optional trailing `为` / `是` is ignored). `编号` / `单号`
//!   immediately modified by a code / pickup word (`取件编号`, `自提单号` …) are excluded, and bare
//!   `编号` (never compounds like `售后编号` / `会员编号`) is waived in parcel-station context
//!   (`驿站` `快递柜` …) where it labels a pickup code.
//! - Generic `<CJK>号` fallback (`SCORE_SUPPRESS_WEAK`): any other 2+ char CJK run ending with `号`
//!   (`房间号` `座位号`), unless it ends with a dialable-number label (`固话号` `总机号` `分机号`
//!   `备用号` `拨号` …) or its immediate modifier before `号` is a call cue (`电话` `手机` `客服` …)
//!   or a code / locker word (`验证` `自提` `取件` `柜` `格口` …).
//! - ASCII cues (`SCORE_SUPPRESS_STRONG`): `No` / `Nr` followed by `.` `:` or `#`, or `ID` / `Acct`
//!   / `Account` / `Order` / `Ref` / `Invoice` / `Tracking` (case-insensitive, whole token).

use super::arbiter::{
    contains_keyword, ends_with_keyword, left_window, Candidate, CandidateKind, Recognizer, PHONE_CUES,
    SCORE_SUPPRESS_STRONG, SCORE_SUPPRESS_WEAK,
};
use super::tokenizer::{Token, TokenKind};

/// Explicit CJK reference cues (`SCORE_SUPPRESS_STRONG`).
const CJK_CUES: &[&str] = &[
    "尾号", "卡号", "账号", "账户", "帐号", "帐户", "合同号", "单号", "工号", "编号", "证件号", "证件号码", "身份证",
    "身份证号", "身份证号码", "户号", "会员号", "客户号", "保单号", "流水号", "交易号",
];
/// Full card / account cues that allow formatted space-separated card digit groups (`6222 0212 3456 7890`).
const CARD_GROUP_CJK_CUES: &[&str] = &["卡号", "账号", "账户", "帐号", "帐户"];
/// Immediate modifiers before `编号` or `<CJK>号` that label a code / pickup token rather than a reference.
const CUE_BLOCKERS: &[&str] = &[
    "验证", "动态", "校验", "取件", "取货", "提货", "取餐", "自提", "开箱", "开柜", "出库",
];
/// Immediate pickup modifiers before `单号` (`取件单号`, `自提单号`).
const PICKUP_MODIFIERS: &[&str] = &["取件", "取货", "提货", "取餐", "自提", "开箱", "开柜", "出库"];
/// Generic `<CJK>号` suffixes that label a dialable / short / virtual phone number, not a reference.
const GENERIC_HAO_EXCLUDE: &[&str] = &[
    "拨号", "短号", "长号", "备用号", "新号", "换号", "隐私号", "虚拟号", "固话号", "总机号", "分机号",
];
/// Immediate modifiers before trailing `号` that label a parcel locker slot or pickup token.
const GENERIC_HAO_BLOCKERS: &[&str] = &[
    "柜", "格口", "货架", "驿站", "自提", "开箱", "开柜", "出库",
];
/// Parcel-station context in which bare `编号` labels a pickup code.
const PARCEL_CONTEXT: &[&str] = &["驿站", "快递柜", "丰巢", "包裹", "货架", "取件", "自提"];
/// Copulas stripped from the end of a cue run (`尾号为4729`).
const CUE_COPULAS: &[char] = &['为', '是'];
/// ASCII cues that require a following `.` / `:` / `#` (`No.12345`).
const ALPHA_CUES_PUNCT: &[&str] = &["no", "nr"];
/// ASCII cues (whole token, case-insensitive).
const ALPHA_CUES: &[&str] = &["id", "acct", "account", "order", "ref", "invoice", "tracking"];
/// Separators allowed between a cue and the body.
const CUE_SEPS: &[char] = &[':', '：', '#', '＃', '.'];
/// Mask chars inside a reference body (`●` is U+25CF, tokenized as `TokenKind::Other('●')`).
const MASKS: &[char] = &['*', '＊', '•', '●'];

/// Matched cue metadata at a token position.
#[derive(Debug, Clone, Copy)]
struct CueMatch {
    needs_punct: bool,
    allow_card_groups: bool,
    score: i32,
}

/// Suppressor recognizer for account / card / contract / order references (`尾号7391`, `(合同尾号4729)`, `账户8342`).
pub(crate) struct AccountRefRecognizer;

impl Recognizer for AccountRefRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let mut j = 0usize;
        while j < toks.len() {
            let Some(cue) = cue_at(src, toks, j) else {
                j += 1;
                continue;
            };
            let (body_start, saw_punct) = skip_seps(src, toks, j + 1);
            if cue.needs_punct && !saw_punct {
                j += 1;
                continue;
            }
            match match_body(src, toks, body_start, cue.allow_card_groups) {
                Some(end) => {
                    out.push(Candidate::suppressor(
                        CandidateKind::AccountRef,
                        body_start,
                        end,
                        cue.score,
                    ));
                    j = end;
                }
                None => j += 1,
            }
        }
    }
}

/// If token `j` is a reference cue, returns its matching rules and suppressor score.
fn cue_at(src: &str, toks: &[Token], j: usize) -> Option<CueMatch> {
    let t = toks.get(j)?;
    let text = t.text(src);
    match t.kind {
        TokenKind::Cjk => {
            let s = text.trim_end_matches(CUE_COPULAS);
            if let Some(cue) = CJK_CUES
                .iter()
                .copied()
                .filter(|c| s.ends_with(*c))
                .max_by_key(|c| c.len())
            {
                let prefix = s.strip_suffix(cue).unwrap_or("");
                if cue == "编号" {
                    if CUE_BLOCKERS.iter().any(|b| prefix.ends_with(b)) {
                        return None;
                    }
                    // Only bare `编号` is waived in parcel context; compounds like `售后编号` /
                    // `会员编号` / `工单编号` remain account/order references.
                    if s == "编号" && contains_keyword(left_window(src, toks, j + 1, 8, false), PARCEL_CONTEXT) {
                        return None;
                    }
                } else if cue == "单号" && PICKUP_MODIFIERS.iter().any(|b| prefix.ends_with(b)) {
                    return None;
                }
                return Some(CueMatch {
                    needs_punct: false,
                    allow_card_groups: CARD_GROUP_CJK_CUES.contains(&cue),
                    score: SCORE_SUPPRESS_STRONG,
                });
            }

            let stem = s.strip_suffix('号')?;
            if stem.is_empty()
                || GENERIC_HAO_EXCLUDE.iter().any(|x| s.ends_with(x))
                || CUE_BLOCKERS.iter().any(|b| stem.ends_with(b))
                || GENERIC_HAO_BLOCKERS.iter().any(|b| stem.ends_with(b))
                || ends_with_keyword(stem, PHONE_CUES)
            {
                return None;
            }
            Some(CueMatch {
                needs_punct: false,
                allow_card_groups: false,
                score: SCORE_SUPPRESS_WEAK,
            })
        }
        TokenKind::Alpha => {
            if ALPHA_CUES_PUNCT.iter().any(|c| text.eq_ignore_ascii_case(c)) {
                Some(CueMatch {
                    needs_punct: true,
                    allow_card_groups: false,
                    score: SCORE_SUPPRESS_STRONG,
                })
            } else if ALPHA_CUES.iter().any(|c| text.eq_ignore_ascii_case(c)) {
                let allow_card_groups =
                    text.eq_ignore_ascii_case("acct") || text.eq_ignore_ascii_case("account");
                Some(CueMatch {
                    needs_punct: false,
                    allow_card_groups,
                    score: SCORE_SUPPRESS_STRONG,
                })
            } else {
                None
            }
        }
        _ => None,
    }
}

/// Skips up to three separator tokens (e.g. optional space + `:` `：` `#` `＃` `.` + optional
/// same-line space) from `k`. Returns the body start and whether a punctuation separator was seen.
fn skip_seps(src: &str, toks: &[Token], mut k: usize) -> (usize, bool) {
    let mut saw_punct = false;
    let mut saw_dot = false;
    for _ in 0..3 {
        let Some(t) = toks.get(k) else { break };
        if t.is_punct_in(CUE_SEPS) {
            if t.is_punct('.') && saw_dot {
                break;
            }
            saw_dot |= t.is_punct('.');
            saw_punct = true;
        } else if !t.is_space() || t.text(src).contains(['\n', '\r']) {
            break;
        }
        k += 1;
    }
    (k, saw_punct)
}

#[inline]
fn is_mask_tok(t: &Token) -> bool {
    matches!(t.kind, TokenKind::Punct(c) | TokenKind::Other(c) if MASKS.contains(&c))
}

#[inline]
fn is_body_alnum_or_mask(t: &Token) -> bool {
    matches!(t.kind, TokenKind::Digits | TokenKind::WideDigits | TokenKind::Alpha) || is_mask_tok(t)
}

/// Length of a `3..=4`-digit card group at `idx`, rejecting hyphenated pickup segments (`105-2-3048`).
fn card_group_len(src: &str, toks: &[Token], idx: usize) -> Option<usize> {
    let t = toks.get(idx)?;
    if !matches!(t.kind, TokenKind::Digits | TokenKind::WideDigits) {
        return None;
    }
    if toks.get(idx + 1).is_some_and(|n| n.is_punct('-')) {
        return None;
    }
    let len = t.char_len(src);
    (3..=4).contains(&len).then_some(len)
}

/// Formatted space-separated card number (`6222 0212 3456 7890`): `>= 3` groups of `3..=4` digits,
/// total `12..=19` digits, none followed by `'-'`.
fn match_card_groups(src: &str, toks: &[Token], k: usize) -> Option<usize> {
    let first_len = card_group_len(src, toks, k)?;
    let mut end = k + 1;
    let mut groups = 1usize;
    let mut total_digits = first_len;
    while toks.get(end).is_some_and(|t| t.is_single_ascii_space(src)) {
        let Some(next_len) = card_group_len(src, toks, end + 1) else {
            break;
        };
        if total_digits + next_len > 19 {
            break;
        }
        total_digits += next_len;
        groups += 1;
        end += 2;
    }
    (groups >= 3 && (12..=19).contains(&total_digits)).then_some(end)
}

/// Reference body starting at `k`; returns its exclusive end token.
fn match_body(src: &str, toks: &[Token], k: usize, allow_card_groups: bool) -> Option<usize> {
    if allow_card_groups {
        if let Some(card_end) = match_card_groups(src, toks, k) {
            return Some(card_end);
        }
    }
    let mut end = k;
    let mut has_digit = false;
    while let Some(t) = toks.get(end) {
        let take = match t.kind {
            TokenKind::Digits | TokenKind::WideDigits => {
                has_digit = true;
                true
            }
            TokenKind::Alpha => true,
            TokenKind::Punct(c) | TokenKind::Other(c) if MASKS.contains(&c) => true,
            TokenKind::Punct('-') => {
                end > k
                    && end
                        .checked_sub(1)
                        .and_then(|p| toks.get(p))
                        .is_some_and(is_body_alnum_or_mask)
                    && toks.get(end + 1).is_some_and(is_body_alnum_or_mask)
            }
            _ => false,
        };
        if !take {
            break;
        }
        end += 1;
    }
    (has_digit && end > k).then_some(end)
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::string_slice)]
mod tests {
    use super::super::amount::testutil::{all_substrings_safe, emitted, spans};
    use super::super::arbiter::CandidateKind;
    use super::super::tokenizer::tokenize;
    use super::*;

    fn refs(src: &str) -> Vec<String> {
        spans(&AccountRefRecognizer, src)
    }

    fn scores(src: &str) -> Vec<i32> {
        let toks = tokenize(src);
        let mut out = Vec::new();
        AccountRefRecognizer.scan(src, &toks, &mut out);
        out.into_iter().map(|c| c.score).collect()
    }

    #[test]
    fn cjk_cues_and_masks() {
        assert_eq!(refs("您的快享贷(合同尾号4729)于"), vec!["4729"]);
        assert_eq!(refs("还款账户尾号7391,本期"), vec!["7391"]);
        assert_eq!(refs("您账户8342于"), vec!["8342"]);
        assert_eq!(refs("卡尾号为：**7391的"), vec!["**7391"]);
        assert_eq!(refs("工号：●●10010"), vec!["●●10010"]);
        assert_eq!(refs("房间号：●●●●10086"), vec!["●●●●10086"]);
        assert_eq!(refs("工号 : 10010"), vec!["10010"]);
        assert_eq!(refs("卡号 6222 0212 3456 7890 已"), vec!["6222 0212 3456 7890"]);
        assert_eq!(refs("订单号SF1234567890，"), vec!["SF1234567890"]);
        assert_eq!(refs("运单号：YT-2026-001"), vec!["YT-2026-001"]);
        assert_eq!(refs("客服工号8823为您服务"), vec!["8823"]);
        assert_eq!(refs("身份证号１１０１"), vec!["１１０１"]);
        assert_eq!(refs("手机尾号5678"), vec!["5678"]);
        assert_eq!(refs("房间号10086，合同号4008001234，工号10010"), vec!["10086", "4008001234", "10010"]);
        assert_eq!(
            scores("房间号10086，合同号4008001234"),
            vec![SCORE_SUPPRESS_WEAK, SCORE_SUPPRESS_STRONG]
        );
        assert_eq!(refs("座位号为 12"), vec!["12"]);
    }

    #[test]
    fn space_separated_digits_only_merge_formatted_cards() {
        assert_eq!(refs("尾号4729 13800138000"), vec!["4729"]);
        assert_eq!(refs("【示例银行】账户8342 9527 为您的验证码"), vec!["8342"]);
        assert_eq!(refs("【菜鸟驿站】尾号8912 105-2-3048"), vec!["8912"]);
        assert_eq!(refs("账号 1234 5678 105-2-3048"), vec!["1234"]);
        assert_eq!(refs("账号 6222 0212 3456"), vec!["6222 0212 3456"]);
    }

    #[test]
    fn parcel_waiver_and_merged_cjk_clauses() {
        // Bare `编号` in parcel context is waived, but compound `*编号` is still suppressed.
        assert!(refs("您的包裹已到驿站，编号 3-2-1048").is_empty());
        assert_eq!(refs("【菜鸟驿站】您的包裹已到站，售后编号 12-3456"), vec!["12-3456"]);
        assert_eq!(refs("【菜鸟驿站】取件码请看小程序，会员编号 654321"), vec!["654321"]);
        assert_eq!(refs("【菜鸟驿站】工单编号 889900"), vec!["889900"]);
        // Earlier words in an unpunctuated CJK clause do not disable the trailing cue.
        assert_eq!(refs("请验证您的合同号4008001234"), vec!["4008001234"]);
        assert_eq!(refs("请电话联系确认房间号10086"), vec!["10086"]);
        assert_eq!(refs("请前往菜鸟驿站核实房间号10086"), vec!["10086"]);
        assert_eq!(refs("【示例】验证码，请验证您的工号10010"), vec!["10010"]);
    }

    #[test]
    fn ascii_cues_and_spaced_colons() {
        assert_eq!(refs("Order No.12345 shipped"), vec!["12345"]);
        assert_eq!(refs("Order No. 12345 shipped"), vec!["12345"]);
        assert_eq!(refs("ID: 998877"), vec!["998877"]);
        assert_eq!(refs("ID : 12345"), vec!["12345"]);
        assert_eq!(refs("acct #4321"), vec!["4321"]);
        assert!(refs("no 12345").is_empty());
        assert!(refs("Apple ID code is 123456").is_empty());
        assert!(refs("PAID 1234").is_empty());
    }

    #[test]
    fn never_touches_codes_or_phones() {
        assert!(refs("").is_empty());
        assert!(refs("尾号").is_empty());
        assert!(refs("尾号，1234").is_empty());
        assert!(refs("验证码123456").is_empty());
        assert!(refs("动态码：8899").is_empty());
        assert!(refs("取件码12-3-4567").is_empty());
        assert!(refs("取件编号3-2-1048").is_empty());
        assert!(refs("取货编号3-2-1048").is_empty());
        assert!(refs("【菜鸟驿站】您的自提号：3-2-1048").is_empty());
        assert!(refs("开箱号123456，开柜号654321，出库号889900").is_empty());
        assert!(refs("账号登录验证码654321").is_empty());
        assert!(refs("手机号码13800138000").is_empty());
        assert!(refs("手机号13800138000，电话号 01012345678，客服号95555").is_empty());
        assert!(refs("固话号：010-12345678").is_empty());
        assert!(refs("备用号：13800138000").is_empty());
        assert!(refs("请致电A座总机号010-12345678").is_empty());
        assert!(refs("分机号8001，新号13800138000，隐私号13900139000，虚拟号95013").is_empty());
        assert!(refs("柜号 12-3-4567，格口号 0815，拨号 12345").is_empty());
        assert!(refs("12月10号 8号").is_empty());
        assert!(refs("请致电95555").is_empty());
        assert!(refs("账号\n1234").is_empty());
        assert_eq!(refs("资产编号A-1"), vec!["A-1"]);
    }

    #[test]
    fn arbitration_keeps_real_codes() {
        assert_eq!(
            emitted("您尾号1234的卡验证码654321"),
            vec![(CandidateKind::Otp, "654321".to_owned())]
        );
        assert!(emitted("您的快享贷(合同尾号4729)还款账户尾号7391").is_empty());
    }

    #[test]
    fn bank_sms_end_to_end_with_naive_digits() {
        let bank_a = "【甲银行】您的快享贷(合同尾号4729)于08月15日09时30分还款4120.50元,还款账户尾号7391,本期贷款还款成功。";
        assert!(emitted(bank_a).is_empty(), "{:?}", emitted(bank_a));
        let bank_b = "【乙银行】您账户8342于11月20日14:25消费人民币68.40元，如有疑问请致电95555";
        assert_eq!(emitted(bank_b), vec![(CandidateKind::Phone, "95555".to_owned())]);
        let bank_c = "【丙银行】您尾号8899的储蓄卡06月18日09:30支出10000元，余额2,345.67元。";
        assert!(emitted(bank_c).is_empty(), "{:?}", emitted(bank_c));
    }

    #[test]
    fn no_panic_on_every_substring() {
        all_substrings_safe("(合同尾号4729)账户8342，ID : 12，工号：●●10010，卡号 6222 0212 3456 7890，订单号SF-12");
    }
}
