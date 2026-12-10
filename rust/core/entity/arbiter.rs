// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Scored entity candidates, the [`Recognizer`] trait, and the central overlap arbiter.
//!
//! Every recognizer scans the shared token stream (see [`super::tokenizer`]) and pushes scored
//! [`Candidate`]s. The arbiter then resolves overlaps globally:
//!
//! 1. sort by `score` DESC, then span length DESC, then fixed kind priority DESC, then start ASC;
//! 2. greedily accept candidates whose token range does not overlap an accepted one;
//! 3. kinds sharing a uniqueness group (OTP / pickup code) accept only their best candidate; later
//!    candidates of that group are dropped entirely, so they never block anything;
//! 4. suppressor kinds ([`CandidateKind::Amount`], [`CandidateKind::DateTime`],
//!    [`CandidateKind::AccountRef`]) occupy their span but are never emitted (`emit == false`).
//!
//! ## Score bands (i32)
//!
//! | band | value | meaning |
//! |------|-------|---------|
//! | [`SCORE_LINK`] | 1 000 000 | URL / email always win |
//! | [`SCORE_SUPPRESS_STRONG`] | 900 000 | suppressor confident enough to beat ANY code / phone |
//! | [`SCORE_CODE_PREFERRED`] + raw·1000 | 600 000 ..= 899 000 | OTP / pickup code in its preferred routing class |
//! | [`SCORE_CODE_FALLBACK`] + raw·1000 | 300 000 ..= 599 000 | OTP / pickup code in the fallback routing class |
//! | [`SCORE_PHONE_CUED`] | 250 000 (+ context) | phone with a call cue (`致电`, `热线`, `tel` …) |
//! | [`SCORE_SUPPRESS_WEAK`] | 200 000 | suppressor that beats only un-cued phones |
//! | [`SCORE_PHONE`] | 100 000 (+ context) | plain callable phone |
//!
//! Rules are category based (cue-word classes, unit classes, shapes); never special-case specific
//! numbers or strings.

use super::tokenizer::{range_bytes, range_utf16, Token, TokenKind};
use super::EntityKind;

/// URL / email candidates (always win).
pub const SCORE_LINK: i32 = 1_000_000;
/// Suppressor that beats every code and phone candidate.
pub const SCORE_SUPPRESS_STRONG: i32 = 900_000;
/// Base of OTP / pickup codes in their preferred routing class (add `raw * 1000`, raw < 300).
pub const SCORE_CODE_PREFERRED: i32 = 600_000;
/// Base of OTP / pickup codes in the fallback routing class (add `raw * 1000`, raw < 300).
pub const SCORE_CODE_FALLBACK: i32 = 300_000;
/// Phone preceded by an explicit call cue (`致电`, `拨打`, `热线`, `客服`, `电话`, `tel`, `call` …).
pub const SCORE_PHONE_CUED: i32 = 250_000;
/// Suppressor that beats un-cued phones but loses to codes and cued phones.
pub const SCORE_SUPPRESS_WEAK: i32 = 200_000;
/// Plain callable phone.
pub const SCORE_PHONE: i32 = 100_000;

/// Converts a raw code score (`0..300`) into an arbiter score in the given band.
#[inline]
pub fn code_score(band: i32, raw: i32) -> i32 {
    band + raw.clamp(0, 299) * 1000
}

/// Internal candidate kind: emitted link kinds plus non-emitted suppressor kinds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum CandidateKind {
    /// Web link (emitted as [`EntityKind::Url`]).
    Url,
    /// Email address (emitted as [`EntityKind::Email`]).
    Email,
    /// Callable phone number (emitted as [`EntityKind::Phone`]).
    Phone,
    /// One-time verification code (emitted as [`EntityKind::OtpCode`]).
    Otp,
    /// Parcel pickup code (emitted as [`EntityKind::PickupCode`]).
    Pickup,
    /// Money amount / quantity with unit (suppressor, never emitted).
    Amount,
    /// Date, time or duration (suppressor, never emitted).
    DateTime,
    /// Account / card / order reference such as `尾号4729` (suppressor, never emitted).
    AccountRef,
}

impl CandidateKind {
    /// Public link kind for emitted kinds; `None` for suppressors.
    #[inline]
    pub fn link_kind(self) -> Option<EntityKind> {
        match self {
            CandidateKind::Url => Some(EntityKind::Url),
            CandidateKind::Email => Some(EntityKind::Email),
            CandidateKind::Phone => Some(EntityKind::Phone),
            CandidateKind::Otp => Some(EntityKind::OtpCode),
            CandidateKind::Pickup => Some(EntityKind::PickupCode),
            CandidateKind::Amount | CandidateKind::DateTime | CandidateKind::AccountRef => None,
        }
    }

    /// `true` for internal suppressor kinds.
    #[inline]
    pub fn is_suppressor(self) -> bool {
        self.link_kind().is_none()
    }

    /// `true` for OTP / pickup codes.
    #[inline]
    pub fn is_code(self) -> bool {
        matches!(self, CandidateKind::Otp | CandidateKind::Pickup)
    }

    /// Fixed tie-break priority (higher wins) used only when score and span length are equal.
    /// Every variant has a distinct priority so ties between `Url` and `Email` or `Pickup` and
    /// `Otp` resolve deterministically by kind discriminant.
    #[inline]
    pub fn priority(self) -> u8 {
        match self {
            CandidateKind::Url => 8,
            CandidateKind::Email => 7,
            CandidateKind::Pickup => 6,
            CandidateKind::Otp => 5,
            CandidateKind::AccountRef => 4,
            CandidateKind::DateTime => 3,
            CandidateKind::Amount => 2,
            CandidateKind::Phone => 1,
        }
    }

    /// Uniqueness group: at most one winner per group (codes share group `1`).
    #[inline]
    fn unique_group(self) -> Option<u8> {
        if self.is_code() {
            Some(1)
        } else {
            None
        }
    }
}

/// A scored candidate span over the token range `[tok_start, tok_end)`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Candidate {
    /// Candidate kind.
    pub kind: CandidateKind,
    /// Index of the first token of the span.
    pub tok_start: usize,
    /// Exclusive index after the last token of the span.
    pub tok_end: usize,
    /// Normalized action value (URL with scheme, dialable digits, email, code). Empty for suppressors.
    pub value: String,
    /// Arbiter score (see the module-level score bands).
    pub score: i32,
    /// Whether a winning candidate is emitted as a link (`false` for suppressors).
    pub emit: bool,
}

impl Candidate {
    /// Emitted candidate (`emit = !kind.is_suppressor()`).
    pub fn new(kind: CandidateKind, tok_start: usize, tok_end: usize, value: String, score: i32) -> Self {
        Candidate {
            kind,
            tok_start,
            tok_end,
            value,
            score,
            emit: !kind.is_suppressor(),
        }
    }

    /// Non-emitted suppressor candidate.
    pub fn suppressor(kind: CandidateKind, tok_start: usize, tok_end: usize, score: i32) -> Self {
        Candidate {
            kind,
            tok_start,
            tok_end,
            value: String::new(),
            score,
            emit: false,
        }
    }

    /// Byte range of the span in the scanned text.
    #[inline]
    pub fn byte_range(&self, toks: &[Token]) -> Option<(usize, usize)> {
        range_bytes(toks, self.tok_start, self.tok_end)
    }

    /// UTF-16 range of the span in the scanned text.
    #[inline]
    pub fn utf16_range(&self, toks: &[Token]) -> Option<(u32, u32)> {
        range_utf16(toks, self.tok_start, self.tok_end)
    }

    #[inline]
    fn byte_len(&self, toks: &[Token]) -> usize {
        self.byte_range(toks).map_or(0, |(s, e)| e.saturating_sub(s))
    }

    /// `true` if the two token ranges intersect.
    #[inline]
    pub fn overlaps(&self, other: &Candidate) -> bool {
        self.tok_start < other.tok_end && other.tok_start < self.tok_end
    }
}

/// A recognizer scans the shared token stream and pushes scored candidates.
pub trait Recognizer {
    /// Pushes every candidate found in `src` (tokenized as `toks`) into `out`.
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>);
}

/// Runs `recognizers` over `toks` and returns the arbitrated winners (including non-emitted
/// suppressors) sorted by `tok_start`.
pub fn run_pipeline(src: &str, toks: &[Token], recognizers: &[&dyn Recognizer]) -> Vec<Candidate> {
    if toks.is_empty() {
        return Vec::new();
    }
    let mut cands: Vec<Candidate> = Vec::new();
    for r in recognizers {
        r.scan(src, toks, &mut cands);
    }
    resolve(cands, toks)
}

/// Resolves overlaps among `cands` (see module docs) and returns winners sorted by `tok_start`.
pub fn resolve(mut cands: Vec<Candidate>, toks: &[Token]) -> Vec<Candidate> {
    cands.retain(|c| c.tok_start < c.tok_end && c.tok_end <= toks.len());
    cands.sort_by(|a, b| {
        b.score
            .cmp(&a.score)
            .then_with(|| b.byte_len(toks).cmp(&a.byte_len(toks)))
            .then_with(|| b.kind.priority().cmp(&a.kind.priority()))
            .then_with(|| a.tok_start.cmp(&b.tok_start))
            .then_with(|| a.tok_end.cmp(&b.tok_end))
            .then_with(|| a.value.cmp(&b.value))
    });

    let mut occupied = vec![false; toks.len()];
    let mut taken_groups: smallvec::SmallVec<[u8; 2]> = smallvec::SmallVec::new();
    let mut winners: Vec<Candidate> = Vec::new();
    for c in cands {
        if let Some(g) = c.kind.unique_group() {
            if taken_groups.contains(&g) {
                continue;
            }
        }
        let free = occupied
            .get(c.tok_start..c.tok_end)
            .is_some_and(|s| s.iter().all(|o| !o));
        if !free {
            continue;
        }
        if let Some(s) = occupied.get_mut(c.tok_start..c.tok_end) {
            s.fill(true);
        }
        if let Some(g) = c.kind.unique_group() {
            taken_groups.push(g);
        }
        winners.push(c);
    }
    winners.sort_by_key(|c| (c.tok_start, c.tok_end));
    winners
}

// ============================================================================
// Generic context scorer
// ============================================================================

/// Call cues that make an adjacent number a phone.
pub const PHONE_CUES: &[&str] = &[
    "致电", "拨打", "热线", "客服", "电话", "详询", "咨询", "联系", "座机", "来电", "回电", "手机",
    "固话", "总机", "分机", "专线", "tel", "call", "phone", "hotline",
];

/// Verification-code cues that make an adjacent token an OTP.
pub const CODE_CUES: &[&str] = &[
    "验证码", "动态码", "动态密码", "校验码", "确认码", "安全码", "认证码", "随机码", "登录码",
    "交易码", "授权码", "code", "otp", "passcode",
];

/// Currency / amount markers that may precede a number.
pub const CURRENCY_PREFIXES: &[&str] = &[
    "¥", "￥", "$", "€", "£", "rmb", "usd", "hkd", "cny", "eur", "gbp", "jpy", "人民币", "美元", "港币",
];

/// CJK currency / money suffixes (multi-char before single-char).
pub const CJK_CURRENCY_UNITS: &[&str] = &[
    "万元", "亿元", "人民币", "美元", "港币", "港元", "欧元", "日元", "英镑", "元", "块", "圆", "角", "万", "亿",
];

/// ASCII currency codes / words that may follow a number (case-insensitive, word bounded).
pub const ASCII_CURRENCY_UNITS: &[&str] = &[
    "rmb", "cny", "usd", "hkd", "eur", "gbp", "jpy", "yuan", "dollar", "dollars",
];

/// Percent / per-mille / discount markers.
pub const PERCENT_UNITS: &[char] = &['%', '％', '‰'];

/// Unambiguous CJK duration / time units (`<= 4` digits in `DateTimeRecognizer`, and rejected as
/// phone / code at any digit length).
pub const CJK_DURATION_UNITS: &[&str] = &[
    "分钟", "小时", "个小时", "秒钟", "秒", "个星期", "星期", "个月", "个工作日", "工作日", "日内",
    "天内", "天后", "天前", "周内", "刻钟", "年",
];

/// Single-char `'天'` / `'周'` units (both a short duration in `DateTimeRecognizer` and a day/week
/// counter like `签到12345天` in `AmountRecognizer`).
pub const CJK_DAY_WEEK_UNITS: &[&str] = &["天", "周"];

/// English duration words (case-insensitive, word bounded).
pub const ASCII_DURATION_UNITS: &[&str] = &[
    "min", "mins", "minute", "minutes", "hour", "hours", "hr", "hrs", "sec", "secs", "second",
    "seconds", "day", "days", "week", "weeks", "month", "months", "year", "years", "yr", "yrs",
];

/// Unambiguous multi-char CJK measure / counter suffixes.
pub const CJK_MEASURE_UNITS: &[&str] = &[
    "积分", "公里", "千米", "千克", "公斤", "毫升", "平方米", "单元",
];

/// ASCII physical / digital measure words (case-insensitive, word bounded).
pub const ASCII_MEASURE_UNITS: &[&str] = &[
    "gb", "mb", "kb", "tb", "km", "cm", "mm", "kg", "mg", "ml", "mah",
];

/// Calendar month / day suffixes (`12月`, `10日`; `日元` and `日内` are classified first).
pub const CJK_CALENDAR_UNITS: &[&str] = &["月", "日"];

/// Bare single-char CJK counters, classifiers, measures and address suffixes. Ambiguous when an
/// explicit phone cue or explicit OTP/pickup label precedes the number (`SCORE_SUPPRESS_WEAK`).
pub const CJK_WEAK_COUNTERS: &[&str] = &[
    "次", "笔", "期", "件", "人", "位", "名", "个", "张", "份", "条", "台", "辆", "户", "家",
    "盒", "瓶", "箱", "袋", "套", "页", "倍", "步", "克", "斤", "吨", "升", "米", "号", "栋",
    "室", "层", "楼",
];

/// Unit / currency / measure / counter words that, directly following a number, mean it is a
/// quantity. Shared superset across all recognizers; prefer [`classify_right_unit`] for token-based
/// strong-vs-weak classification with compound exclusions.
pub const UNIT_SUFFIXES: &[&str] = &[
    // currency & magnitude
    "万元", "亿元", "人民币", "美元", "港币", "港元", "欧元", "日元", "英镑", "元", "块", "圆",
    "角", "万", "亿", "rmb", "cny", "usd", "hkd", "eur", "gbp", "jpy", "yuan", "dollar", "dollars",
    // percent / ratio
    "%", "‰", "％", "折", "倍",
    // counters / classifiers
    "次", "笔", "期", "件", "人", "位", "名", "个", "张", "份", "条", "台", "辆", "户", "家",
    "盒", "瓶", "箱", "袋", "套", "页",
    // measures
    "积分", "米", "公里", "千米", "步", "克", "千克", "公斤", "斤", "吨", "升", "毫升", "平方米",
    "gb", "mb", "kb", "tb", "km", "cm", "mm", "kg", "mg", "ml", "mah",
    // time / duration
    "分钟", "秒钟", "秒", "小时", "个小时", "天内", "天后", "天前", "天", "周内", "周", "个星期",
    "星期", "个月", "个工作日", "工作日", "日内", "刻钟", "年", "月", "日", "min", "mins",
    "minute", "minutes", "hour", "hours", "hr", "hrs", "sec", "secs", "second", "seconds", "day",
    "days", "week", "weeks", "month", "months", "year", "years", "yr", "yrs",
    // address parts
    "号", "栋", "室", "层", "单元", "楼",
];

/// Unified compound exclusions: CJK runs that start with a unit character from [`UNIT_SUFFIXES`]
/// (or `Currency` / `Duration` / `WeakCounter`) but are NOT units (`95555人民银行`, `12345天津`,
/// `10086周边`, `验证码6521天猫专用`, `验证码482913万一泄露`, `验证码2026元旦快乐`, `482913角色`,
/// `482913周年庆`, `123456次日失效`, `10086位于`, `95555名下`).
pub const UNIT_SUFFIX_EXCEPTIONS: &[&str] = &[
    // 人*
    "人民", "人员", "人工", "个人", "人士", "人均", "人才", "人生", "人类", "人间",
    // 天*
    "天津", "天猫", "天府", "天使", "天然", "天气", "天堂", "天下", "天安", "天河", "天天",
    // 位*
    "位于", "位置",
    // 名*
    "名下", "名称", "名单", "名额", "名义", "名片", "名誉",
    // 万*
    "万一", "万象", "万达", "万科", "万事", "万能",
    // 元* / 日元旦
    "元旦", "日元旦", "元素", "元宝", "元宵", "元气", "元年",
    // 角*
    "角色", "角落", "角度",
    // 周*
    "周年", "周边", "周末", "周期", "周转", "周围", "周到", "周一", "周二", "周三", "周四", "周五", "周六", "周日",
    // 次*
    "次日", "次数", "次要", "次之",
    // 期*
    "期间", "期待", "期限", "期末", "期初", "期望", "期货",
    // 个*
    "个别", "个性", "个体",
    // 套*
    "套件", "套路", "套餐", "套现",
    // 页*
    "页面", "页码", "页眉", "页脚",
    // 条*
    "条款", "条件", "条例", "条约", "条码", "条形",
    // 号*
    "号码", "号召", "号称",
    // 家*
    "家庭", "家属", "家园", "家具", "家电", "家长", "家乡",
    // 台*
    "台湾", "台风", "台阶", "台词", "台北", "台州",
    // 米*
    "米饭", "米粉", "米线",
    // 年* / 月* / 日*
    "年龄", "年度", "年费", "年会", "年初", "年底", "年末", "年轻", "年限", "年级",
    "月底", "月初", "月末", "月饼", "月薪", "月租",
    "日常", "日程", "日记", "日历", "日期", "日用品",
    // 秒* / 升* / 户* / 室* / 层* / 笔* / 份* / 倍*
    "秒杀", "升级", "升学", "升值", "户口", "户籍", "户主", "室内", "室外", "层面", "层次",
    "笔记", "笔试", "份额", "倍增", "倍感",
];

/// Semantic category of a unit / measure / counter directly following a number.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RightUnit {
    /// Unambiguous currency / money unit (`元`, `万元`, `块`, `圆`, `角`, `万`, `亿`, `人民币`, `USD`, `RMB`, `yuan` …).
    Currency,
    /// Percent / per-mille / discount (`%`, `％`, `‰`, `折`).
    Percent,
    /// Unambiguous multi-char or ASCII measure (`积分`, `公里`, `千米`, `千克`, `公斤`, `单元`, `GB`, `MB`, `km`, `kg`, `mAh`).
    Measure,
    /// Unambiguous time / duration unit (`分钟`, `小时`, `秒`, `个月`, `工作日`, `日内`, `天内`, `年`, `mins`, `hours`, `days`, `years`, `yrs` …).
    Duration,
    /// Single-char `'天'` / `'周'` (both a duration in `DateTimeRecognizer` and a counter like `签到12345天` in `AmountRecognizer`).
    DayWeek,
    /// Calendar month / day unit (`月`, `日`, after excluding `日元` / `日内` / `元旦`).
    Calendar,
    /// Ambiguous single-char CJK counter / classifier / measure (`次`, `笔`, `期`, `件`, `人`, `位`, `名`, `个`, `套`, `页`, `步`, `克` …).
    /// Suppresses un-cued phones (`SCORE_SUPPRESS_WEAK`), but yields to explicitly cued phones and explicitly labeled codes.
    WeakCounter,
}

impl RightUnit {
    /// `true` for unambiguous units (`Currency`, `Percent`, `Measure`, `Duration`, `Calendar`) that
    /// always override phone / code candidates (`SCORE_SUPPRESS_STRONG`). `false` for bare
    /// single-char [`RightUnit::WeakCounter`] and [`RightUnit::DayWeek`].
    #[inline]
    pub fn is_strong(self) -> bool {
        matches!(
            self,
            RightUnit::Currency
                | RightUnit::Percent
                | RightUnit::Measure
                | RightUnit::Duration
                | RightUnit::Calendar
        )
    }

    /// `true` for units recognized as durations in `DateTimeRecognizer::match_duration`.
    #[inline]
    pub fn is_duration(self) -> bool {
        matches!(self, RightUnit::Duration | RightUnit::DayWeek)
    }
}

/// Classifies the unit token directly following token range end `end` (allowing one optional single
/// ASCII space between the number and the unit), applying [`UNIT_SUFFIX_EXCEPTIONS`] consistently.
pub fn classify_right_unit(src: &str, toks: &[Token], end: usize) -> Option<RightUnit> {
    let unit_idx = if toks.get(end).is_some_and(|t| t.is_single_ascii_space(src)) {
        end + 1
    } else {
        end
    };
    let t = toks.get(unit_idx)?;
    match t.kind {
        TokenKind::Punct(c) if PERCENT_UNITS.contains(&c) => Some(RightUnit::Percent),
        TokenKind::Cjk => classify_cjk_unit_prefix(t.text(src)),
        TokenKind::Alpha => {
            if toks.get(unit_idx + 1).is_some_and(|nt| nt.is_punct('_')) {
                return None;
            }
            classify_ascii_unit_word(t.text(src))
        }
        _ => None,
    }
}

fn classify_cjk_unit_prefix(s: &str) -> Option<RightUnit> {
    let except_len = UNIT_SUFFIX_EXCEPTIONS
        .iter()
        .filter(|&&x| s.starts_with(x))
        .map(|x| x.len())
        .max()
        .unwrap_or(0);

    let tables: &[(&[&str], RightUnit)] = &[
        (CJK_CURRENCY_UNITS, RightUnit::Currency),
        (&["折"], RightUnit::Percent),
        (CJK_DURATION_UNITS, RightUnit::Duration),
        (CJK_DAY_WEEK_UNITS, RightUnit::DayWeek),
        (CJK_MEASURE_UNITS, RightUnit::Measure),
        (CJK_CALENDAR_UNITS, RightUnit::Calendar),
        (CJK_WEAK_COUNTERS, RightUnit::WeakCounter),
    ];
    let mut best: Option<(usize, RightUnit)> = None;
    for &(list, kind) in tables {
        for &u in list {
            if s.starts_with(u) && best.is_none_or(|(len, _)| u.len() > len) {
                best = Some((u.len(), kind));
            }
        }
    }
    // Longest-match wins: `"人民币"` (9B) beats `"人民"` (6B), while `"人民"` (6B) beats `"人"` (3B)
    // and `"日元旦"` (9B) beats `"日元"` (6B).
    best.filter(|&(len, _)| len > except_len).map(|(_, kind)| kind)
}

/// Classifies a standalone ASCII word as a unit (`Currency`, `Duration`, or `Measure`),
/// case-insensitively.
pub fn classify_ascii_unit_word(word: &str) -> Option<RightUnit> {
    if ASCII_CURRENCY_UNITS.iter().any(|u| word.eq_ignore_ascii_case(u)) {
        Some(RightUnit::Currency)
    } else if ASCII_DURATION_UNITS.iter().any(|u| word.eq_ignore_ascii_case(u)) {
        Some(RightUnit::Duration)
    } else if ASCII_MEASURE_UNITS.iter().any(|u| word.eq_ignore_ascii_case(u)) {
        Some(RightUnit::Measure)
    } else {
        None
    }
}

/// `true` if `after` (text right after a number, leading whitespace ignored) starts with a unit word
/// of [`UNIT_SUFFIXES`] whose match length strictly exceeds any matching [`UNIT_SUFFIX_EXCEPTIONS`]
/// prefix (so `"人民币"` is a unit while `"人民银行"` and `"日元旦"` are exempted).
pub fn starts_with_unit(after: &str) -> bool {
    max_prefix_keyword_len(after, UNIT_SUFFIXES) > max_prefix_keyword_len(after, UNIT_SUFFIX_EXCEPTIONS)
}

/// Which side of a span a [`ContextRule`] inspects.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Side {
    /// Anywhere in the left window.
    Left,
    /// Anywhere in the right window.
    Right,
    /// Window text must END with the keyword (only whitespace between keyword and span).
    LeftAdjacent,
    /// Window text must START with the keyword (only whitespace between span and keyword).
    RightAdjacent,
}

/// A category keyword rule: if any keyword occurs on `side` within `window` non-space tokens,
/// `delta` is added to the context score (each rule counts at most once).
#[derive(Debug, Clone, Copy)]
pub struct ContextRule {
    /// Side to inspect.
    pub side: Side,
    /// Window size in non-space tokens.
    pub window: usize,
    /// Stop the window at clause delimiters (`，。；！？【】` / newline …).
    pub clause_bounded: bool,
    /// Keyword class. ASCII keywords match case-insensitively on ASCII word boundaries.
    pub keywords: &'static [&'static str],
    /// Exception compounds: for `LeftAdjacent` / `RightAdjacent`, the rule does not fire when the
    /// adjacent text ends / starts with one of these (e.g. `人工` for the unit `人`).
    pub except: &'static [&'static str],
    /// Score delta when matched.
    pub delta: i32,
}

/// `true` for a standalone clause-delimiting token (`,` `，` `。` `;` `；` `!` `！` `?` `？` `【` `】`,
/// newline). Prefer [`is_clause_break_at`] when inspecting a token stream so sentence-ending ASCII
/// `'.'` (followed by whitespace or EOF) is also treated as a clause break.
pub fn is_clause_break_tok(src: &str, t: &Token) -> bool {
    match t.kind {
        TokenKind::Punct(c) => matches!(
            c,
            ',' | '，' | '。' | ';' | '；' | '!' | '！' | '?' | '？' | '【' | '】'
        ),
        TokenKind::Space => t.text(src).contains(['\n', '\r']),
        _ => false,
    }
}

/// `true` if token `idx` in `toks` is a clause break, including sentence-ending ASCII `'.'` when
/// followed by whitespace or EOF (so `"Please call us. 10000套"` does not leak `"call"` across
/// sentences while `"1200.50"` and `"example.com"` stay intact).
pub fn is_clause_break_at(src: &str, toks: &[Token], idx: usize) -> bool {
    let Some(t) = toks.get(idx) else {
        return false;
    };
    if is_clause_break_tok(src, t) {
        return true;
    }
    t.is_punct('.') && toks.get(idx + 1).is_none_or(Token::is_space)
}

/// Text of the `n` non-space tokens before `tok_start` (optionally stopping at a clause break).
pub fn left_window<'a>(src: &'a str, toks: &[Token], tok_start: usize, n: usize, clause_bounded: bool) -> &'a str {
    let Some(end_byte) = toks.get(tok_start).map(|t| t.byte_start).or_else(|| toks.last().map(|t| t.byte_end)) else {
        return "";
    };
    let mut start_byte = end_byte;
    let mut seen = 0usize;
    let mut i = tok_start.min(toks.len());
    while i > 0 && seen < n {
        i -= 1;
        let Some(t) = toks.get(i) else { break };
        if clause_bounded && is_clause_break_at(src, toks, i) {
            break;
        }
        start_byte = t.byte_start;
        if !t.is_space() {
            seen += 1;
        }
    }
    src.get(start_byte..end_byte).unwrap_or("")
}

/// Text of the `n` non-space tokens from `tok_end` on (optionally stopping at a clause break).
pub fn right_window<'a>(src: &'a str, toks: &[Token], tok_end: usize, n: usize, clause_bounded: bool) -> &'a str {
    let Some(start_byte) = toks.get(tok_end).map(|t| t.byte_start) else {
        return "";
    };
    let mut end_byte = start_byte;
    let mut seen = 0usize;
    let mut i = tok_end;
    while seen < n {
        let Some(t) = toks.get(i) else { break };
        if clause_bounded && is_clause_break_at(src, toks, i) {
            break;
        }
        end_byte = t.byte_end;
        if !t.is_space() {
            seen += 1;
        }
        i += 1;
    }
    src.get(start_byte..end_byte).unwrap_or("")
}

#[inline]
fn is_ascii_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || b == b'_'
}

/// Finds `kw` in `hay` (ASCII keywords: case-insensitive with ASCII word boundaries). Returns the
/// byte offsets of every match start.
fn keyword_positions(hay: &str, kw: &str) -> smallvec::SmallVec<[(usize, usize); 2]> {
    let mut out = smallvec::SmallVec::new();
    if kw.is_empty() || hay.len() < kw.len() {
        return out;
    }
    if kw.is_ascii() {
        let hb = hay.as_bytes();
        let kb = kw.as_bytes();
        let word_kw = kb.iter().all(|b| b.is_ascii_alphanumeric());
        for start in 0..=hb.len() - kb.len() {
            let end = start + kb.len();
            if !hb.get(start..end).is_some_and(|w| w.eq_ignore_ascii_case(kb)) {
                continue;
            }
            if word_kw {
                let left_ok = start == 0 || !hb.get(start - 1).copied().is_some_and(is_ascii_word_byte);
                let right_ok = !hb.get(end).copied().is_some_and(is_ascii_word_byte);
                if !(left_ok && right_ok) {
                    continue;
                }
            }
            out.push((start, end));
        }
    } else {
        for (pos, m) in hay.match_indices(kw) {
            out.push((pos, pos + m.len()));
        }
    }
    out
}

/// `true` if any keyword of `keywords` occurs in `hay` (ASCII: case-insensitive, word bounded).
pub fn contains_keyword(hay: &str, keywords: &[&str]) -> bool {
    keywords.iter().any(|kw| !keyword_positions(hay, kw).is_empty())
}

/// `true` if `hay` (ignoring trailing whitespace) ends with a keyword of `keywords`.
pub fn ends_with_keyword(hay: &str, keywords: &[&str]) -> bool {
    max_suffix_keyword_len(hay, keywords) > 0
}

/// `true` if `hay` (ignoring leading whitespace) starts with a keyword of `keywords`.
pub fn starts_with_keyword(hay: &str, keywords: &[&str]) -> bool {
    max_prefix_keyword_len(hay, keywords) > 0
}

fn max_suffix_keyword_len(hay: &str, keywords: &[&str]) -> usize {
    let h = hay.trim_end();
    keywords
        .iter()
        .filter(|kw| keyword_positions(h, kw).iter().any(|&(_, e)| e == h.len()))
        .map(|kw| kw.len())
        .max()
        .unwrap_or(0)
}

fn max_prefix_keyword_len(hay: &str, keywords: &[&str]) -> usize {
    let h = hay.trim_start();
    keywords
        .iter()
        .filter(|kw| keyword_positions(h, kw).first().is_some_and(|&(s, _)| s == 0))
        .map(|kw| kw.len())
        .max()
        .unwrap_or(0)
}

/// Sums the deltas of every rule matching around the span `[tok_start, tok_end)`.
pub fn context_score(src: &str, toks: &[Token], tok_start: usize, tok_end: usize, rules: &[ContextRule]) -> i32 {
    let mut score = 0i32;
    for r in rules {
        let hit = match r.side {
            Side::Left => contains_keyword(left_window(src, toks, tok_start, r.window, r.clause_bounded), r.keywords),
            Side::Right => contains_keyword(right_window(src, toks, tok_end, r.window, r.clause_bounded), r.keywords),
            Side::LeftAdjacent => {
                let w = left_window(src, toks, tok_start, r.window, r.clause_bounded);
                max_suffix_keyword_len(w, r.keywords) > max_suffix_keyword_len(w, r.except)
            }
            Side::RightAdjacent => {
                let w = right_window(src, toks, tok_end, r.window, r.clause_bounded);
                max_prefix_keyword_len(w, r.keywords) > max_prefix_keyword_len(w, r.except)
            }
        };
        if hit {
            score = score.saturating_add(r.delta);
        }
    }
    score
}

/// The three internal suppressor recognizers (amount, date/time, account reference), registered in
/// every pipeline.
pub fn suppressor_recognizers() -> [&'static dyn Recognizer; 3] {
    [
        &super::amount::AmountRecognizer,
        &super::datetime::DateTimeRecognizer,
        &super::account_ref::AccountRefRecognizer,
    ]
}

#[cfg(test)]
mod tests {
    use super::super::tokenizer::tokenize;
    use super::*;

    struct Fixed(Vec<Candidate>);
    impl Recognizer for Fixed {
        fn scan(&self, _src: &str, _toks: &[Token], out: &mut Vec<Candidate>) {
            out.extend(self.0.iter().cloned());
        }
    }

    #[test]
    fn arbiter_resolves_by_score_then_length_and_drops_suppressors_from_emit() {
        let src = "a 12345 b";
        let toks = tokenize(src);
        let phone = Candidate::new(CandidateKind::Phone, 2, 3, "12345".into(), SCORE_PHONE);
        let amount = Candidate::suppressor(CandidateKind::Amount, 2, 3, SCORE_SUPPRESS_WEAK);
        let winners = run_pipeline(src, &toks, &[&Fixed(vec![phone.clone(), amount.clone()])]);
        assert_eq!(winners, vec![amount]);
        assert!(winners.iter().all(|w| !w.emit));

        let cued = Candidate::new(CandidateKind::Phone, 2, 3, "12345".into(), SCORE_PHONE_CUED);
        let amount = Candidate::suppressor(CandidateKind::Amount, 2, 3, SCORE_SUPPRESS_WEAK);
        let winners = run_pipeline(src, &toks, &[&Fixed(vec![amount, cued.clone()])]);
        assert_eq!(winners, vec![cued]);
    }

    #[test]
    fn arbiter_unique_code_group_never_blocks_phones() {
        let src = "1 2 3";
        let toks = tokenize(src);
        let best = Candidate::new(CandidateKind::Otp, 0, 1, "1".into(), code_score(SCORE_CODE_PREFERRED, 50));
        let weak = Candidate::new(CandidateKind::Otp, 2, 3, "2".into(), code_score(SCORE_CODE_PREFERRED, 10));
        let phone = Candidate::new(CandidateKind::Phone, 2, 3, "2".into(), SCORE_PHONE);
        let w = resolve(vec![weak, phone.clone(), best.clone()], &toks);
        assert_eq!(w, vec![best, phone]);
    }

    #[test]
    fn arbiter_tie_breaks_longer_span_then_priority() {
        let src = "1-2";
        let toks = tokenize(src);
        let short = Candidate::new(CandidateKind::Phone, 0, 1, "1".into(), 5);
        let long = Candidate::suppressor(CandidateKind::DateTime, 0, 3, 5);
        assert_eq!(resolve(vec![short, long.clone()], &toks), vec![long]);
        let p = Candidate::new(CandidateKind::Phone, 0, 1, "1".into(), 5);
        let a = Candidate::suppressor(CandidateKind::AccountRef, 0, 1, 5);
        assert_eq!(resolve(vec![p, a.clone()], &toks), vec![a]);
        // Equal-band kinds tie-break deterministically by kind discriminant (Url > Email, Pickup > Otp).
        let email = Candidate::new(CandidateKind::Email, 0, 1, "e".into(), SCORE_LINK);
        let url = Candidate::new(CandidateKind::Url, 0, 1, "u".into(), SCORE_LINK);
        assert_eq!(resolve(vec![email, url.clone()], &toks), vec![url]);
        let otp = Candidate::new(CandidateKind::Otp, 0, 1, "1".into(), SCORE_CODE_PREFERRED);
        let pickup = Candidate::new(CandidateKind::Pickup, 0, 1, "1".into(), SCORE_CODE_PREFERRED);
        assert_eq!(resolve(vec![otp, pickup.clone()], &toks), vec![pickup]);
        // Invalid ranges are dropped, never panic.
        assert!(resolve(vec![Candidate::suppressor(CandidateKind::Amount, 2, 9, 1)], &toks).is_empty());
    }

    #[test]
    fn context_rules_match_categories() {
        let src = "如有疑问请致电 95555。支出10000元";
        let toks = tokenize(src);
        let i = toks.iter().position(|t| t.text(src) == "95555").unwrap();
        let j = toks.iter().position(|t| t.text(src) == "10000").unwrap();
        let rules = [
            ContextRule { side: Side::Left, window: 3, clause_bounded: true, keywords: PHONE_CUES, except: &[], delta: 10 },
            ContextRule {
                side: Side::RightAdjacent,
                window: 1,
                clause_bounded: true,
                keywords: UNIT_SUFFIXES,
                except: UNIT_SUFFIX_EXCEPTIONS,
                delta: -100,
            },
        ];
        assert_eq!(context_score(src, &toks, i, i + 1, &rules), 10);
        assert_eq!(context_score(src, &toks, j, j + 1, &rules), -100);
        assert_eq!(left_window(src, &toks, j, 3, true), "支出");
        assert!(contains_keyword("Please CALL us", PHONE_CUES));
        assert!(!contains_keyword("recall", PHONE_CUES));
        assert!(ends_with_keyword("验证码： ", &["验证码："]));
        assert!(starts_with_keyword(" 元整", UNIT_SUFFIXES));
        assert!(starts_with_unit("人预约") && starts_with_unit("克") && starts_with_unit(" 步"));
        assert!(!starts_with_unit("人工服务") && !starts_with_unit("次日失效") && !starts_with_unit("咨询"));
        let src2 = "拨打10086人工服务";
        let toks2 = tokenize(src2);
        let k = toks2.iter().position(|t| t.text(src2) == "10086").unwrap();
        assert_eq!(context_score(src2, &toks2, k, k + 1, &rules), 10);
        assert_eq!(left_window("", &[], 0, 3, true), "");
        assert_eq!(right_window(src, &toks, toks.len(), 3, true), "");

        // Sentence-ending `. ` breaks clauses; unified unit classification exempts compounds.
        let en = "Please call us. 10000套";
        let en_toks = tokenize(en);
        let idx_10k = en_toks.iter().position(|t| t.text(en) == "10000").unwrap();
        assert_eq!(left_window(en, &en_toks, idx_10k, 4, true).trim(), "");
        assert_eq!(classify_right_unit(en, &en_toks, idx_10k + 1), Some(RightUnit::WeakCounter));

        for non_unit in [
            "95555人民银行",
            "12345天津政务",
            "10086周边营业厅",
            "6521天猫专用",
            "482913万一泄露",
            "2026元旦快乐",
            "482913角色绑定",
            "482913周年庆",
            "10086位于一楼",
            "95555名下账户",
            "1月1日元旦",
        ] {
            let ts = tokenize(non_unit);
            let last_num = ts.iter().rposition(Token::is_digits).unwrap();
            assert_eq!(classify_right_unit(non_unit, &ts, last_num + 1), None, "{non_unit}");
        }

        // Longer multi-char unit `"人民币"` wins over shorter exception prefix `"人民"`.
        let rmb = "红包10086人民币已到账";
        let rmb_toks = tokenize(rmb);
        let idx_rmb = rmb_toks.iter().position(|t| t.text(rmb) == "10086").unwrap();
        assert_eq!(classify_right_unit(rmb, &rmb_toks, idx_rmb + 1), Some(RightUnit::Currency));
        assert!(starts_with_unit("人民币"));
        assert_eq!(context_score(rmb, &rmb_toks, idx_rmb, idx_rmb + 1, &rules), -100);
    }
}
