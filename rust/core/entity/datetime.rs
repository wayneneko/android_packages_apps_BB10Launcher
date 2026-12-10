// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! `DateTime` suppressor recognizer: dates, times and validity durations (`08月15日`, `09时30分`, `14:25`, `2026-11-25`, `5分钟内`).
//!
//! Emits non-emitted [`CandidateKind::DateTime`] suppressor candidates (`Candidate::suppressor`)
//! that win overlaps against `Phone` / `Otp` / `Pickup` candidates (see the score bands and shared
//! [`RightUnit`] classification in [`super::arbiter`]). All shapes are range-validated so random
//! digit runs are never swallowed:
//!
//! | shape | example | validation |
//! |-------|---------|------------|
//! | CJK unit chain `[Y年][M月][D日/号][H时/点][M分][S秒]` (units in increasing order, adjacent) | `2026年08月15日` `08月15日09时30分` `15日` `下午3点30分` | Y 2/4 digits, M 1–12, D 1–31/30/29 per month, H 0–23 or 24:00, m/s 0–59; `号` only after `月`; `点` only chained or after 上午/下午/凌晨…; `分` only after `时/点`; `秒` only after `分` |
//! | `HH:MM[:SS]` (`:` or `：`), incl. ranges `10:00-12:00` | `14:25` `09:05:30` `24:00` | H 0–23 (or `24:00[:00]`), M/S 0–59 (2 digits), no 4th group |
//! | `YYYY-MM-DD` / `YYYY/MM/DD` / `YYYY.MM.DD` [+ space/`T` + `HH:MM`], incl. ranges | `2026-11-25 14:25` `2026-12-10/2026-12-12` | Y 1900–2099, M 1–12, D 1–31/30/29 per month |
//! | `MM-DD HH:MM` / `MM/DD HH:MM` | `08-15 08:30` | M 1–12, D 1–31/30/29 per month, valid time required |
//! | duration `N unit` via shared [`classify_right_unit`] (exempting compounds like `天猫` / `周年`) | `5分钟内` `24小时` `1.5小时` `10 mins` `2 yrs` | integer part ≤ 4 digits |
//!
//! A chain may continue into an `HH:MM` across one space (`11月20日 14:25`) and through a time-of-day
//! word (`08月15日下午3点`). Spans cover the digit tokens (and the unit / separator tokens between
//! them), never the trailing unit, so only phone / code candidates built from those digits are
//! blocked. Unambiguous durations are never gated by code cues: in `验证码123456，5分钟内有效` the
//! `5` is a duration and `123456` stays the OTP.

use super::amount::{adj_next, adj_prev, code_cue_near, is_continuation, is_num, num_value};
use super::arbiter::{
    classify_right_unit, contains_keyword, left_window, Candidate, CandidateKind, Recognizer, RightUnit, PHONE_CUES,
    SCORE_SUPPRESS_STRONG, SCORE_SUPPRESS_WEAK,
};
use super::tokenizer::{Token, TokenKind};

/// Time-of-day words a CJK run may END with right before an hour (`下午3点`, `今晚8时`).
const TIME_PREFIXES: &[&str] = &["上午", "下午", "凌晨", "早上", "晚上", "中午", "傍晚", "夜里", "晚", "早"];
/// Date separators accepted in `YYYY-MM-DD` shapes.
const DATE_SEPS: &[char] = &['-', '/', '.'];
/// Date separators accepted in year-less `MM-DD HH:MM` shapes.
const SHORT_DATE_SEPS: &[char] = &['-', '/'];
/// Time separators.
const TIME_SEPS: &[char] = &[':', '：'];
/// Range separators allowed directly between two date/time expressions (`10:00-12:00`, `2026-12-10/2026-12-12`).
const RANGE_SEPS: &[char] = &['-', '/', '~', '～', '—', '–'];

/// CJK chain units that, immediately after a 1..=4-digit number, mean the following digit run is
/// an interior component of an already-evaluated CJK date/time chain (`2月30日`, `2026年13月01日`).
const CHAIN_LINK_UNITS: &[&str] = &["年", "月", "时", "点", "分"];

/// `true` if digit run `i` immediately follows `<1..=4 digits><年|月|时|点|分>`, meaning `i - 2` was
/// already tried (and rejected) as the head of this CJK chain.
fn is_cjk_chain_continuation(src: &str, toks: &[Token], i: usize) -> bool {
    let Some(unit_tok) = i.checked_sub(1).and_then(|u| toks.get(u)) else {
        return false;
    };
    if !unit_tok.is_cjk() || !CHAIN_LINK_UNITS.contains(&unit_tok.text(src)) {
        return false;
    }
    i.checked_sub(2)
        .and_then(|n| toks.get(n))
        .is_some_and(|t| is_num(t) && (1..=4).contains(&t.char_len(src)))
}

/// Suppressor recognizer for dates, times and validity durations (`08月15日`, `09时30分`, `14:25`, `2026-11-25`, `5分钟内`).
pub(crate) struct DateTimeRecognizer;

impl Recognizer for DateTimeRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let mut i = 0usize;
        let mut last_end: Option<usize> = None;
        while i < toks.len() {
            let after_range_sep = last_end.is_some_and(|e| e + 1 == i)
                && i.checked_sub(1)
                    .and_then(|p| toks.get(p))
                    .is_some_and(|t| t.is_punct_in(RANGE_SEPS));
            let is_start = toks.get(i).is_some_and(is_num)
                && (!is_continuation(toks, i) || after_range_sep)
                && !is_cjk_chain_continuation(src, toks, i);
            if is_start {
                if let Some((end, score)) = match_at(src, toks, i) {
                    out.push(Candidate::suppressor(CandidateKind::DateTime, i, end, score));
                    last_end = Some(end);
                    i = end.max(i + 1);
                    continue;
                }
            }
            i += 1;
        }
    }
}

/// Maximum valid day for calendar `month` (`1..=12`): `29` for Feb, `30` for Apr/Jun/Sep/Nov, `31` otherwise.
#[inline]
fn max_days_in_month(month: u32) -> u32 {
    match month {
        2 => 29,
        4 | 6 | 9 | 11 => 30,
        _ => 31,
    }
}

/// Value and char length of the digit run at `i`.
fn num_at(src: &str, toks: &[Token], i: usize) -> Option<(u32, usize)> {
    let t = toks.get(i).filter(|t| is_num(t))?;
    Some((num_value(src, t)?, t.char_len(src)))
}

/// Tries every shape at digit run `i`; returns `(end_tok, score)`.
fn match_at(src: &str, toks: &[Token], i: usize) -> Option<(usize, i32)> {
    match_sep_date(src, toks, i)
        .or_else(|| match_cjk_chain(src, toks, i))
        .or_else(|| match_hhmm(src, toks, i))
        .map(|end| (end, SCORE_SUPPRESS_STRONG))
        .or_else(|| match_duration(src, toks, i))
}

/// `HH:MM[:SS]` at `i` (`00:00`..`23:59:59` or `24:00[:00]`).
fn match_hhmm(src: &str, toks: &[Token], i: usize) -> Option<usize> {
    let (h, hl) = num_at(src, toks, i)?;
    if hl > 2 || h > 24 || !toks.get(i + 1)?.is_punct_in(TIME_SEPS) {
        return None;
    }
    let (m, ml) = num_at(src, toks, i + 2)?;
    if ml != 2 || m > 59 {
        return None;
    }
    let mut sec = 0u32;
    let mut end = i + 3;
    let is_sep = |k: usize| toks.get(k).is_some_and(|t| t.is_punct_in(TIME_SEPS));
    if is_sep(end) {
        if let Some((s, sl)) = num_at(src, toks, end + 1) {
            if sl != 2 || s > 59 {
                return None;
            }
            sec = s;
            end += 2;
            if is_sep(end) && toks.get(end + 1).is_some_and(is_num) {
                return None;
            }
        }
    }
    if h == 24 && (m != 0 || sec != 0) {
        return None;
    }
    Some(end)
}

/// Optional time after a date ending at `end`: one ASCII space or a `T` token, then `HH:MM[:SS]`.
fn extend_with_time(src: &str, toks: &[Token], end: usize) -> usize {
    let t_sep = toks.get(end).is_some_and(|t| t.is_alpha() && t.text(src) == "T");
    let next = if t_sep { end + 1 } else { adj_next(src, toks, end) };
    if next == end {
        return end;
    }
    match_hhmm(src, toks, next).unwrap_or(end)
}

/// Non-recursive check that `i` starts a valid `YYYY<sep>MM<sep>DD` date (used to distinguish a
/// date range `2026-12-10-2026-12-12` from a 4-group code `2026-12-10-5`).
fn is_ymd_at(src: &str, toks: &[Token], i: usize) -> bool {
    let Some((y, yl)) = num_at(src, toks, i) else {
        return false;
    };
    let Some(TokenKind::Punct(sep)) = toks.get(i + 1).map(|t| t.kind) else {
        return false;
    };
    if !DATE_SEPS.contains(&sep) || yl != 4 || !(1900..=2099).contains(&y) {
        return false;
    }
    let Some((m, ml)) = num_at(src, toks, i + 2) else {
        return false;
    };
    if ml > 2 || !(1..=12).contains(&m) || !toks.get(i + 3).is_some_and(|t| t.is_punct(sep)) {
        return false;
    }
    let Some((d, dl)) = num_at(src, toks, i + 4) else {
        return false;
    };
    dl <= 2 && (1..=max_days_in_month(m)).contains(&d)
}

/// `YYYY-MM-DD` (also `/` `.`) [+ time], or year-less `MM-DD HH:MM` (also `/`).
fn match_sep_date(src: &str, toks: &[Token], i: usize) -> Option<usize> {
    let (a, al) = num_at(src, toks, i)?;
    let TokenKind::Punct(sep) = toks.get(i + 1)?.kind else {
        return None;
    };
    if !DATE_SEPS.contains(&sep) {
        return None;
    }
    let (b, bl) = num_at(src, toks, i + 2)?;
    let month_ok = bl <= 2 && (1..=12).contains(&b);
    let sep_at = |k: usize| toks.get(k).is_some_and(|t| t.is_punct(sep));
    if al == 4 && (1900..=2099).contains(&a) && month_ok && sep_at(i + 3) {
        let (c, cl) = num_at(src, toks, i + 4)?;
        if cl > 2 || !(1..=max_days_in_month(b)).contains(&c) {
            return None;
        }
        // A 4th group (`2026-12-10-5`) is some other code, unless it starts a second `YYYY-MM-DD`
        // in a hyphenated date range (`2026-12-10-2026-12-12`).
        if sep_at(i + 5) && toks.get(i + 6).is_some_and(is_num) && !is_ymd_at(src, toks, i + 6) {
            return None;
        }
        return Some(extend_with_time(src, toks, i + 5));
    }
    // Year-less `MM-DD HH:MM`: requires the time, and no third date group (`12-3-4567`).
    if SHORT_DATE_SEPS.contains(&sep)
        && al <= 2
        && (1..=12).contains(&a)
        && bl <= 2
        && (1..=max_days_in_month(a)).contains(&b)
    {
        let sp = toks.get(i + 3)?;
        if sp.is_single_ascii_space(src) {
            return match_hhmm(src, toks, i + 4);
        }
    }
    None
}

/// `true` if a time-of-day word directly precedes digit run `i`.
fn has_time_prefix(src: &str, toks: &[Token], i: usize) -> bool {
    adj_prev(src, toks, i)
        .and_then(|p| toks.get(p))
        .is_some_and(|t| t.is_cjk() && TIME_PREFIXES.iter().any(|p| t.text(src).ends_with(p)))
}

/// Rank of a CJK unit run (by its first char) in the chain `年 < 月 < 日/号 < 时/点 < 分 < 秒`.
fn unit_rank(run: &str) -> Option<(u8, char)> {
    let c = run.chars().next()?;
    let rank = match c {
        '年' => 1,
        '月' => 2,
        '日' | '号' => 3,
        '时' | '点' => 4,
        '分' => 5,
        '秒' => 6,
        _ => return None,
    };
    Some((rank, c))
}

/// CJK unit chain at `i` (see module docs), optionally continued by `HH:MM` after a date.
fn match_cjk_chain(src: &str, toks: &[Token], i: usize) -> Option<usize> {
    let mut pos = i;
    let mut last_rank = 0u8;
    let mut end: Option<usize> = None;
    let mut date_end: Option<usize> = None;
    let mut month_val: Option<u32> = None;
    let mut hour_val: Option<u32> = None;
    let mut prefixed = has_time_prefix(src, toks, i);
    while let Some((v, len)) = num_at(src, toks, pos) {
        let Some(u) = toks.get(pos + 1).filter(|t| t.is_cjk()) else { break };
        let run = u.text(src);
        let Some((rank, c)) = unit_rank(run) else { break };
        if rank <= last_rank {
            break;
        }
        let max_day = month_val.map_or(31, max_days_in_month);
        let ok = match c {
            '年' => len == 4 || len == 2,
            '月' => len <= 2 && (1..=12).contains(&v),
            '日' => len <= 2 && (1..=max_day).contains(&v) && !run.starts_with("日元"),
            '号' => len <= 2 && (1..=max_day).contains(&v) && last_rank == 2,
            '时' => len <= 2 && v <= 24,
            '点' => len <= 2 && v <= 24 && (last_rank > 0 || prefixed) && !run.starts_with("点击"),
            '分' => {
                len <= 2
                    && v <= 59
                    && (hour_val != Some(24) || v == 0)
                    && last_rank == 4
                    && !run.starts_with("分钟")
            }
            '秒' => {
                len <= 2
                    && v <= 59
                    && (hour_val != Some(24) || v == 0)
                    && last_rank == 5
                    && !run.starts_with("秒钟")
            }
            _ => false,
        };
        if !ok {
            // An out-of-range immediate sub-unit (`2026年13月`, `2月30日`, `4月31日`, `24时59分`,
            // `12时60分`) invalidates the malformed date or time sub-chain rather than accepting
            // its truncated prefix.
            if len <= 2 {
                let bad_date = (last_rank == 1 && c == '月')
                    || (last_rank == 2 && matches!(c, '日' | '号') && !run.starts_with("日元"));
                if bad_date {
                    return None;
                }
                let bad_time = (last_rank == 4 && c == '分' && !run.starts_with("分钟"))
                    || (last_rank == 5 && c == '秒' && !run.starts_with("秒钟"));
                if bad_time {
                    return date_end;
                }
            }
            break;
        }
        if c == '月' {
            month_val = Some(v);
        } else if matches!(c, '时' | '点') {
            hour_val = Some(v);
        }
        last_rank = rank;
        end = Some(pos + 1);
        if last_rank <= 3 {
            date_end = end;
        }
        // Continue only through an exact unit char, or a unit followed by a time-of-day word
        // (`日下午`), possibly then one ASCII space.
        let rest = run.get(c.len_utf8()..).unwrap_or("");
        if !rest.is_empty() && !TIME_PREFIXES.contains(&rest) {
            break;
        }
        prefixed = !rest.is_empty();
        let next = adj_next(src, toks, pos + 2);
        if last_rank <= 3 {
            if let Some(e) = match_hhmm(src, toks, next) {
                return Some(e);
            }
        }
        pos = next;
    }
    end
}

/// Duration `N[.N] unit` at `i` (integer part at most 4 digits), classified via the shared
/// [`classify_right_unit`] table so compound exclusions (`天猫`, `天津`, `周边`, `周年` …) apply
/// uniformly across all recognizers.
fn match_duration(src: &str, toks: &[Token], i: usize) -> Option<(usize, i32)> {
    let (_, len) = num_at(src, toks, i)?;
    if len > 4 {
        return None;
    }
    let mut end = i + 1;
    if toks.get(end).is_some_and(|t| t.is_punct_in(&['.', '．'])) && toks.get(end + 1).is_some_and(is_num) {
        end += 2;
    }
    let unit_idx = adj_next(src, toks, end);
    // A 4-digit `YYYY年` (or any `N年M月...` chain) is a calendar year, never a multi-millennium duration.
    if toks.get(unit_idx).is_some_and(|t| t.is_cjk() && t.text(src).starts_with('年'))
        && (len == 4
            || (toks.get(unit_idx + 1).is_some_and(is_num)
                && toks.get(unit_idx + 2).is_some_and(|t| t.is_cjk() && t.text(src).starts_with('月'))))
    {
        return None;
    }
    let unit = classify_right_unit(src, toks, end)?;
    if !unit.is_duration() {
        return None;
    }
    let score = if unit == RightUnit::DayWeek
        && (code_cue_near(src, toks, i) || contains_keyword(left_window(src, toks, i, 3, true), PHONE_CUES))
    {
        SCORE_SUPPRESS_WEAK
    } else {
        SCORE_SUPPRESS_STRONG
    };
    Some((end, score))
}

#[cfg(test)]
#[allow(clippy::indexing_slicing, clippy::string_slice)]
mod tests {
    use super::super::amount::testutil::{all_substrings_safe, emitted, spans};
    use super::super::arbiter::CandidateKind;
    use super::*;

    fn dts(src: &str) -> Vec<String> {
        spans(&DateTimeRecognizer, src)
    }

    #[test]
    fn cjk_chains() {
        assert_eq!(dts("于08月15日09时30分还款"), vec!["08月15日09时30"]);
        assert_eq!(dts("2026年08月15日"), vec!["2026年08月15"]);
        assert_eq!(dts("26年1月"), vec!["26年1"]);
        assert_eq!(dts("截至15日"), vec!["15"]);
        assert_eq!(dts("08月15号到"), vec!["08月15"]);
        assert_eq!(dts("下午3点30分"), vec!["3点30"]);
        assert_eq!(dts("08月15日下午3点"), vec!["08月15日下午3"]);
        assert_eq!(dts("08时05分30秒"), vec!["08时05分30"]);
        assert_eq!(dts("24时00分"), vec!["24时00"]);
        assert_eq!(dts("2月29日，4月30日"), vec!["2月29", "4月30"]);
        assert_eq!(dts("１１月２０日"), vec!["１１月２０"]);
        assert_eq!(dts("尾号4321,08月15日09时30分"), vec!["08月15日09时30"]);
    }

    #[test]
    fn chain_continues_into_clock_time() {
        assert_eq!(dts("您账户8342于11月20日14:25在商城"), vec!["11月20日14:25"]);
        assert_eq!(dts("11月20日 14:25:05"), vec!["11月20日 14:25:05"]);
    }

    #[test]
    fn separator_dates_clock_times_and_ranges() {
        assert_eq!(dts("2026-11-25 14:25"), vec!["2026-11-25 14:25"]);
        assert_eq!(dts("2026/1/5"), vec!["2026/1/5"]);
        assert_eq!(dts("2026.11.20T08:30"), vec!["2026.11.20T08:30"]);
        assert_eq!(dts("08-15 08:30"), vec!["08-15 08:30"]);
        assert_eq!(dts("时间：14:25，"), vec!["14:25"]);
        assert_eq!(dts("09：05"), vec!["09：05"]);
        assert_eq!(dts("上午9:05:30"), vec!["9:05:30"]);
        assert_eq!(dts("24:00"), vec!["24:00"]);
        assert_eq!(dts("10:00-12:00"), vec!["10:00", "12:00"]);
        assert_eq!(dts("2026-12-10/2026-12-12"), vec!["2026-12-10", "2026-12-12"]);
        assert_eq!(dts("2026-12-10-2026-12-12"), vec!["2026-12-10", "2026-12-12"]);
    }

    #[test]
    fn durations_and_shared_exceptions() {
        assert_eq!(dts("验证码123456，5分钟内有效"), vec!["5"]);
        assert_eq!(dts("验证码10分钟内有效"), vec!["10"]);
        assert_eq!(dts("24小时内到账，3个工作日"), vec!["24", "3"]);
        assert_eq!(dts("1.5小时"), vec!["1.5"]);
        assert_eq!(dts("valid for 10 mins"), vec!["10"]);
        assert_eq!(dts("Card ending 4321,1800 days,keep verification code safe"), vec!["1800"]);
        assert_eq!(dts("1 year, 3 years, 1 yr, 2 yrs"), vec!["1", "3", "1", "2"]);
        assert_eq!(dts("3年"), vec!["3"]);
        // Shared compound exceptions never match as durations.
        assert!(dts("【天猫】验证码6521天猫专用").is_empty());
        assert!(dts("10086天猫旗舰店，12345天津政务，10086周边营业厅，6521周年庆").is_empty());
    }

    #[test]
    fn range_validation_rejects_random_digits_and_invalid_calendar_dates() {
        assert!(dts("").is_empty());
        assert!(dts("日月").is_empty());
        assert!(dts("13月").is_empty());
        assert!(dts("32日").is_empty());
        assert!(dts("2月30日").is_empty());
        assert!(dts("4月31日").is_empty());
        assert!(dts("6月31号").is_empty());
        assert!(dts("2026-02-30").is_empty());
        assert!(dts("2026-04-31").is_empty());
        assert_eq!(dts("04-31 08:30"), vec!["08:30"]);
        assert_eq!(dts("02-30 08:30"), vec!["08:30"]);
        assert!(dts("2026年13月01日").is_empty());
        assert!(dts("25:00").is_empty());
        assert!(dts("24:01").is_empty());
        assert!(dts("24:59").is_empty());
        assert!(dts("24:00:01").is_empty());
        assert!(dts("24时59分").is_empty());
        assert!(dts("12:60").is_empty());
        assert!(dts("12时60分").is_empty());
        assert!(dts("12:5").is_empty());
        assert!(dts("12:34:56:78").is_empty());
        assert!(dts("2026-13-01").is_empty());
        assert!(dts("1800-01-01").is_empty());
        assert!(dts("2026-12-10-5").is_empty());
        assert!(dts("取件码12-3-4567").is_empty());
        assert!(dts("12-10").is_empty());
        assert!(dts("3点").is_empty());
        assert!(dts("8号楼").is_empty());
        assert!(dts("10分").is_empty());
        assert!(dts("123456年").is_empty());
        assert!(dts("100日元").is_empty());
        assert!(dts("请致电95555").is_empty());
        assert!(dts("验证码123456").is_empty());
        assert_eq!(dts("5点击"), Vec::<String>::new());
    }

    #[test]
    fn otp_with_validity_keeps_code() {
        assert_eq!(
            emitted("【示例银行】验证码123456，5分钟内有效。"),
            vec![(CandidateKind::Otp, "123456".to_owned())]
        );
        assert!(emitted("2026年08月15日09时30分").is_empty());
        assert!(emitted("2026-11-25 14:25").is_empty());
        assert!(emitted("1015 14:25").contains(&(CandidateKind::Otp, "1015".to_owned())));
    }

    #[test]
    fn no_panic_on_every_substring() {
        all_substrings_safe("11月20日 14:25，10:00-12:00，2026-11-25T08:30，下午3点，5分钟内，1.5小时");
    }
}
