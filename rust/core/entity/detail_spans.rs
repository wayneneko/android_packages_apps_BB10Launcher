// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! CJK-aware UTF-16 entity span scanner for `HubItemDetailView` (replacing Android `Linkify`).
//!
//! The text is tokenized once ([`super::tokenizer`]); the URL, email, phone and smart-code
//! recognizers plus the internal amount / date-time / account-reference suppressors push scored
//! candidates, and the central arbiter ([`super::arbiter`]) resolves overlaps. Only winning link
//! kinds are emitted, with exact UTF-16 offsets taken from the tokens (surrogate-pair safe).

use super::arbiter::{
    classify_right_unit, contains_keyword, context_score, run_pipeline, suppressor_recognizers,
    Candidate, CandidateKind, ContextRule, Recognizer, Side, PHONE_CUES, SCORE_LINK, SCORE_PHONE,
    SCORE_PHONE_CUED,
};
use super::smart_code::{has_immediate_negative_prefix, is_url_stop_char, SmartCodeRecognizer};
use super::tokenizer::{chars_before, range_text, token_starting_at, tokenize, Token, TokenKind};
use super::DetectedEntity;

/// Scans `text` for clickable `Url`, `Email`, `PickupCode`, `OtpCode`, and `Phone` spans,
/// resolving overlaps in the arbiter and returning entities sorted by `start_utf16`.
pub fn scan_detail_entities(text: &str) -> Vec<DetectedEntity> {
    if text.is_empty() {
        return Vec::new();
    }
    let toks = tokenize(text);
    let code = SmartCodeRecognizer::body_only();
    let [amount, datetime, account] = suppressor_recognizers();
    let recognizers: [&dyn Recognizer; 7] = [
        &UrlRecognizer,
        &EmailRecognizer,
        &code,
        &PhoneRecognizer,
        amount,
        datetime,
        account,
    ];
    run_pipeline(text, &toks, &recognizers)
        .into_iter()
        .filter(|c| c.emit)
        .filter_map(|c| {
            let kind = c.kind.link_kind()?;
            let (start_utf16, end_utf16) = c.utf16_range(&toks)?;
            Some(DetectedEntity {
                kind,
                start_utf16,
                end_utf16,
                action_value: c.value,
            })
        })
        .collect()
}

#[inline]
fn tok(toks: &[Token], i: usize) -> Option<&Token> {
    toks.get(i)
}

#[inline]
fn is_alnum_at(toks: &[Token], i: usize) -> bool {
    tok(toks, i).is_some_and(Token::is_ascii_alnum)
}

// ============================================================================
// a) URL recognizer
// ============================================================================

/// Recognizes `https://`, `http://` and `www.` links.
pub(crate) struct UrlRecognizer;

/// `true` if a URL must stop before token `t`.
pub(crate) fn is_url_stop_tok(t: &Token) -> bool {
    match t.kind {
        TokenKind::Space | TokenKind::Cjk | TokenKind::WideDigits => true,
        TokenKind::Punct(c) | TokenKind::Other(c) => is_url_stop_char(c),
        TokenKind::Digits | TokenKind::Alpha => false,
    }
}

/// Byte length of the URL scheme (`https://` = 8, `http://` = 7, `www.` = 4) if `t` (an `Alpha`
/// token) starts one, case-insensitively.
pub(crate) fn url_scheme_len(src: &str, t: &Token) -> Option<usize> {
    if !t.is_alpha() {
        return None;
    }
    let rest = src.get(t.byte_start..)?.as_bytes();
    let starts = |p: &[u8]| rest.get(..p.len()).is_some_and(|r| r.eq_ignore_ascii_case(p));
    if starts(b"https://") {
        Some(8)
    } else if starts(b"http://") {
        Some(7)
    } else if starts(b"www.") {
        Some(4)
    } else {
        None
    }
}

#[inline]
fn is_url_tail_punct_tok(t: &Token) -> bool {
    matches!(
        t.kind,
        TokenKind::Punct('.' | ',' | ';' | ':' | '!' | '?' | ')' | ']')
    )
}

impl Recognizer for UrlRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let n = toks.len();
        let mut i = 0usize;
        // Cached stop boundary and last non-strippable token in the current non-stop run so
        // repeated invalid `http://-` / `www.-` runs never re-scan to EOF (`O(n)` total).
        let mut stop_end = 0usize;
        let mut last_non_tail: Option<usize> = None;
        let mut ipv6_no_rbrack_until = 0usize;

        while i < n {
            let Some(t) = tok(toks, i) else { break };
            let Some(scheme_len) = url_scheme_len(src, t) else {
                i += 1;
                continue;
            };
            let is_www = scheme_len == 4;
            if i > 0 {
                if let Some(prev) = tok(toks, i - 1) {
                    let invalid_prev = prev.is_ascii_alnum()
                        || prev.is_punct_in(&['/', '.', '_'])
                        || (is_www && prev.is_punct_in(&['@', '-', ':']));
                    if invalid_prev {
                        i += 1;
                        continue;
                    }
                }
            }
            // The scheme always ends on a token boundary (`https` `:` `/` `/`, `www` `.`).
            let Some(after_scheme_tok) = token_starting_at(toks, t.byte_start + scheme_len) else {
                i += 1;
                continue;
            };
            if stop_end < after_scheme_tok {
                stop_end = after_scheme_tok;
                last_non_tail = None;
                while let Some(x) = tok(toks, stop_end) {
                    if is_url_stop_tok(x) {
                        break;
                    }
                    if !is_url_tail_punct_tok(x) {
                        last_non_tail = Some(stop_end);
                    }
                    stop_end += 1;
                }
            }

            let host_tok = if is_www { i } else { after_scheme_tok };
            if !can_have_valid_url_host(
                src,
                toks,
                host_tok,
                after_scheme_tok,
                stop_end,
                last_non_tail,
                &mut ipv6_no_rbrack_until,
            ) {
                i = after_scheme_tok;
                continue;
            }

            let end = trim_unbalanced_url_tail(toks, after_scheme_tok, i, stop_end);
            let url = range_text(src, toks, i, end);
            let after_scheme = if is_www {
                url
            } else {
                url.get(scheme_len..).unwrap_or("")
            };
            if end > after_scheme_tok && is_valid_url_after_scheme(after_scheme) {
                let value = if is_www {
                    let mut s = String::with_capacity(8 + url.len());
                    s.push_str("https://");
                    s.push_str(url);
                    s
                } else {
                    url.to_owned()
                };
                out.push(Candidate::new(CandidateKind::Url, i, end, value, SCORE_LINK));
                i = end;
            } else {
                i = after_scheme_tok;
            }
        }
    }
}

/// Fast `O(host_len)` pre-check before running `trim_unbalanced_url_tail`: scans only the host
/// tokens starting at `host_tok` and rejects immediately if no tail trim could yield a valid host.
fn can_have_valid_url_host(
    src: &str,
    toks: &[Token],
    host_tok: usize,
    after_scheme_tok: usize,
    stop_end: usize,
    last_non_tail: Option<usize>,
    ipv6_no_rbrack_until: &mut usize,
) -> bool {
    if after_scheme_tok >= stop_end {
        return false;
    }
    // IPv6 literal `[::1]:8080`
    if tok(toks, host_tok).is_some_and(|t| t.is_punct('[')) {
        if host_tok < *ipv6_no_rbrack_until {
            return false;
        }
        let mut k = host_tok + 1;
        while k < stop_end {
            let Some(tk) = tok(toks, k) else { break };
            if tk.is_punct(']') {
                return true;
            }
            if tk.is_punct_in(&['/', '?', '#']) {
                *ipv6_no_rbrack_until = k;
                return false;
            }
            k += 1;
        }
        *ipv6_no_rbrack_until = stop_end;
        return false;
    }

    // Regular DNS host: must have at least one non-strippable token after the scheme.
    let Some(non_tail) = last_non_tail.filter(|&nt| nt >= after_scheme_tok) else {
        return false;
    };
    let mut k = host_tok;
    while let Some(tk) = tok(toks, k) {
        if k >= stop_end || !(tk.is_ascii_alnum() || tk.is_punct_in(&['.', '-'])) {
            break;
        }
        k += 1;
    }
    let mut host_end = k;
    // Strip trailing `.` tokens that lie strictly after `non_tail` (tail trimming will strip them).
    while host_end > host_tok
        && host_end > non_tail + 1
        && tok(toks, host_end - 1).is_some_and(|t| t.is_punct('.'))
    {
        host_end -= 1;
    }
    if k <= non_tail && !tok(toks, k).is_some_and(|t| t.is_punct_in(&['/', '?', '#', ':'])) {
        return false;
    }
    is_valid_dns_host(range_text(src, toks, host_tok, host_end))
}

fn is_valid_dns_host(host: &str) -> bool {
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
            && label.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    })
}

/// Strips trailing sentence punctuation and unbalanced `)` / `]` from the URL token range
/// `[start, end)`, never going below `min_end` (the first token after the scheme). Bracket counts
/// are computed lazily in a single pass only when a trailing `)` or `]` is actually encountered.
fn trim_unbalanced_url_tail(toks: &[Token], min_end: usize, start: usize, mut end: usize) -> usize {
    let mut parens: Option<(usize, usize)> = None;
    let mut bracks: Option<(usize, usize)> = None;
    while end > min_end {
        let Some(last) = tok(toks, end - 1) else { break };
        match last.kind {
            TokenKind::Punct('.' | ',' | ';' | ':' | '!' | '?') => {
                end -= 1;
            }
            TokenKind::Punct(')') => {
                let (open, close) =
                    parens.get_or_insert_with(|| count_bracket_pair(toks, start, end, '(', ')'));
                if *close > *open {
                    *close -= 1;
                    end -= 1;
                } else {
                    break;
                }
            }
            TokenKind::Punct(']') => {
                let (open, close) =
                    bracks.get_or_insert_with(|| count_bracket_pair(toks, start, end, '[', ']'));
                if *close > *open {
                    *close -= 1;
                    end -= 1;
                } else {
                    break;
                }
            }
            _ => break,
        }
    }
    end
}

fn count_bracket_pair(
    toks: &[Token],
    start: usize,
    end: usize,
    open_ch: char,
    close_ch: char,
) -> (usize, usize) {
    let (mut open, mut close) = (0usize, 0usize);
    if let Some(slice) = toks.get(start..end) {
        for t in slice {
            if t.is_punct(open_ch) {
                open += 1;
            } else if t.is_punct(close_ch) {
                close += 1;
            }
        }
    }
    (open, close)
}

fn is_valid_url_after_scheme(after_scheme: &str) -> bool {
    if after_scheme.is_empty() {
        return false;
    }
    let host_port = after_scheme
        .split(&['/', '?', '#'][..])
        .next()
        .unwrap_or("");
    if host_port.starts_with('[') {
        // IPv6 literal `[::1]:8080`
        return host_port.contains(']');
    }
    let host = host_port.split(':').next().unwrap_or("");
    is_valid_dns_host(host)
}

// ============================================================================
// b) Email recognizer
// ============================================================================

/// Recognizes `local@domain.tld` email addresses.
pub(crate) struct EmailRecognizer;

#[inline]
fn is_email_local_tok(t: &Token) -> bool {
    t.is_ascii_alnum() || t.is_punct_in(&['.', '_', '%', '+', '-'])
}

#[inline]
fn is_email_domain_tok(t: &Token) -> bool {
    t.is_ascii_alnum() || t.is_punct_in(&['.', '-'])
}

impl Recognizer for EmailRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        for (at, at_tok) in toks.iter().enumerate() {
            if !at_tok.is_punct('@') || at_tok.byte_start == 0 || at_tok.byte_start + 3 >= src.len() {
                continue;
            }
            // Expand `local` left across `[A-Za-z0-9._%+-]`, then trim leading dots.
            let mut l = at;
            while l > 0 && tok(toks, l - 1).is_some_and(is_email_local_tok) {
                l -= 1;
            }
            while l < at && tok(toks, l).is_some_and(|t| t.is_punct('.')) {
                l += 1;
            }
            if l == at {
                continue;
            }
            let local = range_text(src, toks, l, at);
            if local.len() > 64 {
                continue;
            }
            // Clean left boundary (not preceded by `/` inside URL userinfo).
            if l > 0 && tok(toks, l - 1).is_some_and(|t| t.is_punct('/')) {
                continue;
            }
            if local.ends_with('.') || local.contains("..") || !local.bytes().any(|b| b.is_ascii_alphanumeric()) {
                continue;
            }

            // Expand `domain` right across `[A-Za-z0-9.-]`, then trim trailing `.`/`-`.
            let dom_start = at + 1;
            let mut r = dom_start;
            while tok(toks, r).is_some_and(is_email_domain_tok) {
                r += 1;
            }
            while r > dom_start && tok(toks, r - 1).is_some_and(|t| t.is_punct_in(&['.', '-'])) {
                r -= 1;
            }
            let domain = range_text(src, toks, dom_start, r);
            if domain.len() <= 2 || domain.len() > 253 || !is_valid_email_domain(domain) {
                continue;
            }
            let email = range_text(src, toks, l, r);
            if email.is_empty() {
                continue;
            }
            out.push(Candidate::new(CandidateKind::Email, l, r, email.to_owned(), SCORE_LINK));
        }
    }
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
// c) Strictly callable phone recognizer
// ============================================================================

/// Recognizes strictly callable phones: mainland mobiles (`138 0013 8000`), `+CC` international,
/// area-code landlines (`010-12345678`, `(0755) 88886666`), 400/800 toll-free and well-known
/// carrier / bank short service numbers.
pub(crate) struct PhoneRecognizer;

/// Phone call-cue rule: boosts a phone candidate to [`SCORE_PHONE_CUED`] when a [`PHONE_CUES`]
/// keyword appears within 4 non-space tokens on the left in the same clause.
const PHONE_CUE_CONTEXT: &[ContextRule] = &[ContextRule {
    side: Side::Left,
    window: 4,
    clause_bounded: true,
    keywords: PHONE_CUES,
    except: &[],
    delta: SCORE_PHONE_CUED - SCORE_PHONE,
}];

/// One phone match: exclusive end token and dialable value.
type PhoneMatch = (usize, String);

impl Recognizer for PhoneRecognizer {
    fn scan(&self, src: &str, toks: &[Token], out: &mut Vec<Candidate>) {
        let n = toks.len();
        let mut i = 0usize;
        while i < n {
            let Some(t) = tok(toks, i) else { break };
            let is_start = t.is_digits() || t.is_punct('+') || t.is_punct('(');
            if !is_start || is_phone_invalid_left_boundary(toks, i) {
                i += 1;
                continue;
            }
            if let Some((end, dialable)) = match_callable_phone_at(src, toks, i) {
                let before_18 = chars_before(src, t.byte_start, 18);
                if !has_phone_negative_context(before_18) {
                    let cue_delta = context_score(src, toks, i, end, PHONE_CUE_CONTEXT);
                    let is_cued = cue_delta > 0;
                    // Unambiguous units (`元`, `%`, `分钟`, `km` …) always reject phones; ambiguous
                    // single-char counters (`人`, `位`, `套` …) reject only un-cued numbers while
                    // yielding to explicitly cued phones (`SCORE_PHONE_CUED` > `SCORE_SUPPRESS_WEAK`).
                    let blocked_by_unit = match classify_right_unit(src, toks, end) {
                        Some(u) if u.is_strong() => true,
                        Some(_) => !is_cued,
                        None => false,
                    };
                    if !blocked_by_unit {
                        let score = SCORE_PHONE + cue_delta;
                        out.push(Candidate::new(CandidateKind::Phone, i, end, dialable, score));
                        i = end;
                        continue;
                    }
                }
            }
            i += 1;
        }
    }
}

/// Never start inside an alphanumeric / hyphenated / decimal / time token.
fn is_phone_invalid_left_boundary(toks: &[Token], i: usize) -> bool {
    if i == 0 {
        return false;
    }
    let Some(prev) = tok(toks, i - 1) else {
        return false;
    };
    if prev.is_ascii_alnum() || prev.is_punct('+') {
        return true;
    }
    prev.is_punct_in(&['-', '.', ':', '/']) && i >= 2 && is_alnum_at(toks, i - 2)
}

/// Valid right boundary after the token range ending (exclusively) at `end`.
fn is_phone_valid_right_boundary(toks: &[Token], end: usize) -> bool {
    let Some(next) = tok(toks, end) else {
        return true;
    };
    if next.is_ascii_alnum() {
        return false;
    }
    !(next.is_punct_in(&['-', '.', ':']) && is_alnum_at(toks, end + 1))
}

fn has_phone_negative_context(before_18: &str) -> bool {
    const BAD_PHONE_PREFIXES: &[&str] = &[
        "尾号", "末四位", "后四位", "卡号", "账号", "订单", "运单", "单号", "快递单", "流水",
        "金额", "消费", "支出", "收入", "还款", "退款", "扣款", "入账", "转账", "到账", "付款",
        "支付", "充值", "余额", "额度", "年费", "手续费", "利息", "转出", "转入", "人民币",
        "取件码", "提货码", "取货码", "出库码", "包裹码", "自提码", "开柜码", "开箱码",
        "验证码", "动态码", "动态密码", "校验码", "确认码", "¥", "$", "￥", "＄", "€", "£", "￡",
    ];

    // Immediate same-clause segment before the phone candidate (including sentence `. `).
    let mut cut = 0usize;
    for (idx, ch) in before_18.char_indices() {
        let sentence_dot = ch == '.'
            && before_18
                .get(idx + 1..)
                .and_then(|s| s.chars().next())
                .is_none_or(char::is_whitespace);
        if matches!(
            ch,
            ',' | '，' | '。' | ';' | '；' | '!' | '！' | '?' | '？' | '\n' | '\r' | '【' | '】'
        ) || ch.is_ascii_digit()
            || sentence_dot
        {
            cut = idx + ch.len_utf8();
        }
    }
    let local_before = before_18.get(cut..).unwrap_or("");
    let mut latest_bad_end: Option<usize> = None;
    for &bad in BAD_PHONE_PREFIXES {
        if let Some(pos) = local_before.rfind(bad) {
            let end = pos + bad.len();
            latest_bad_end = Some(latest_bad_end.map_or(end, |cur| cur.max(end)));
        }
    }
    if let Some(bad_end) = latest_bad_end {
        let after_bad = local_before.get(bad_end..).unwrap_or("");
        if !contains_keyword(after_bad, PHONE_CUES) {
            return true;
        }
    }
    // `编号` unless accompanied by a phone cue (`电话编号`, `客服编号`).
    if local_before.contains("编号") && !contains_keyword(local_before, PHONE_CUES) {
        return true;
    }

    has_immediate_negative_prefix(before_18, false)
        && !contains_keyword(local_before, PHONE_CUES)
}

fn match_callable_phone_at(src: &str, toks: &[Token], i: usize) -> Option<PhoneMatch> {
    let t = tok(toks, i)?;
    // 1. International / `+` prefixed phone (`+86 138 0013 8000`, `+852 9123 4567`, `+1 (415) 555-2671`)
    if t.is_punct('+') {
        return match_intl_plus_phone(src, toks, i);
    }
    // 2. Parenthesized area-code landline `(0755) 88886666` / `(010)12345678`
    if t.is_punct('(') {
        return match_paren_landline(src, toks, i);
    }
    let first = t.text(src).bytes().next()?;
    // 3. Mainland mobile `1[3-9]\d{9}`, `1[3-9]\d-\d{4}-\d{4}`, `1[3-9]\d \d{4} \d{4}`
    if first == b'1' {
        if let Some(m) = match_mainland_mobile(src, toks, i, 0) {
            return Some(m);
        }
    }
    // 4. 400 / 800 toll-free (`400-xxx-xxxx`, `800 xxx xxxx`, `400xxxxxxx`)
    if first == b'4' || first == b'8' {
        if let Some(m) = match_400_800_phone(src, toks, i) {
            return Some(m);
        }
    }
    // 5. Area-code landline (`010-12345678`, `0755 88886666`, or contiguous after a phone cue)
    if first == b'0' {
        if let Some(m) = match_zero_landline(src, toks, i) {
            return Some(m);
        }
    }
    // 6. Well-known carrier / bank / public short service numbers
    if first == b'1' || first == b'9' {
        if let Some(m) = match_short_service_phone(src, toks, i) {
            return Some(m);
        }
    }
    None
}

/// `true` if token `i` is a phone group separator: `-` or exactly one ASCII space.
#[inline]
fn group_sep_at(src: &str, toks: &[Token], i: usize) -> Option<char> {
    let t = tok(toks, i)?;
    if t.is_punct('-') {
        Some('-')
    } else if t.is_single_ascii_space(src) {
        Some(' ')
    } else {
        None
    }
}

/// Text of the `Digits` token `i`, or `None`.
#[inline]
fn digits_text<'a>(src: &'a str, toks: &[Token], i: usize) -> Option<&'a str> {
    tok(toks, i).filter(|t| t.is_digits()).map(|t| t.text(src))
}

/// Mainland mobile starting `skip` bytes into the `Digits` token `i` (`skip` > 0 only for a fused
/// `86` country code, e.g. `+8613800138000`).
fn match_mainland_mobile(src: &str, toks: &[Token], i: usize, skip: usize) -> Option<PhoneMatch> {
    let head = digits_text(src, toks, i)?.get(skip..)?;
    let hb = head.as_bytes();
    if hb.first() != Some(&b'1') || !hb.get(1).is_some_and(|b| (b'3'..=b'9').contains(b)) {
        return None;
    }
    // Contiguous 11 digits
    if head.len() == 11 && is_phone_valid_right_boundary(toks, i + 1) {
        return Some((i + 1, head.to_owned()));
    }
    // Grouped `138-0013-8000` / `138 0013 8000` (same separator twice)
    if head.len() == 3 {
        let sep = group_sep_at(src, toks, i + 1)?;
        let mid = digits_text(src, toks, i + 2)?;
        let tail = digits_text(src, toks, i + 4)?;
        if group_sep_at(src, toks, i + 3) == Some(sep)
            && mid.len() == 4
            && tail.len() == 4
            && is_phone_valid_right_boundary(toks, i + 5)
        {
            let mut dialable = String::with_capacity(11);
            dialable.push_str(head);
            dialable.push_str(mid);
            dialable.push_str(tail);
            return Some((i + 5, dialable));
        }
    }
    None
}

fn match_intl_plus_phone(src: &str, toks: &[Token], plus: usize) -> Option<PhoneMatch> {
    let first = digits_text(src, toks, plus + 1)?;
    if !first.bytes().next().is_some_and(|b| (b'1'..=b'9').contains(&b)) {
        return None;
    }

    // Structured `+86` mainland fast path so `+86 13800138000 10086` stops right after the mobile.
    if first.starts_with("86") {
        let fused = if first.len() > 2 {
            match_mainland_mobile(src, toks, plus + 1, 2)
        } else {
            let mob = if group_sep_at(src, toks, plus + 2).is_some() { plus + 3 } else { plus + 2 };
            match_mainland_mobile(src, toks, mob, 0)
        };
        if let Some((end, mob_digits)) = fused {
            let mut dialable = String::with_capacity(14);
            dialable.push_str("+86");
            dialable.push_str(&mob_digits);
            return Some((end, dialable));
        }
    }

    let mut j = plus + 1;
    let mut last_valid_end = plus + 1;
    let mut digit_count = 0usize;
    let mut open_parens = 0u8;
    let mut prev_was_sep = false;
    while let Some(t) = tok(toks, j) {
        if t.is_digits() {
            digit_count += t.len();
            if digit_count > 15 {
                return None;
            }
            j += 1;
            if open_parens == 0 {
                last_valid_end = j;
            }
            prev_was_sep = false;
        } else if t.is_punct('-') || t.is_space() {
            if t.is_space() && !t.is_single_ascii_space(src) {
                break;
            }
            if prev_was_sep {
                break;
            }
            if t.is_space() && open_parens == 0 && digit_count >= 11 {
                break;
            }
            j += 1;
            prev_was_sep = true;
        } else if t.is_punct('(') && open_parens == 0 {
            open_parens = 1;
            j += 1;
            prev_was_sep = false;
        } else if t.is_punct(')') && open_parens == 1 {
            open_parens = 0;
            j += 1;
            last_valid_end = j;
            prev_was_sep = false;
        } else {
            break;
        }
    }

    let end = last_valid_end;
    if end <= plus + 1 || !is_phone_valid_right_boundary(toks, end) {
        return None;
    }
    let mut digits = String::with_capacity(16);
    for k in plus + 1..end {
        if let Some(d) = digits_text(src, toks, k) {
            digits.push_str(d);
        }
    }
    if let Some(cn_rest) = digits.strip_prefix("86") {
        if !(9..=12).contains(&cn_rest.len()) {
            return None;
        }
    } else if !(8..=15).contains(&digits.len()) {
        return None;
    }
    let mut dialable = String::with_capacity(digits.len() + 1);
    dialable.push('+');
    dialable.push_str(&digits);
    Some((end, dialable))
}

fn match_paren_landline(src: &str, toks: &[Token], open: usize) -> Option<PhoneMatch> {
    let area = digits_text(src, toks, open + 1)?;
    if !area.starts_with('0') || !tok(toks, open + 2)?.is_punct(')') || !is_valid_cn_area_code(area) {
        return None;
    }
    let local_idx = if group_sep_at(src, toks, open + 3).is_some() { open + 4 } else { open + 3 };
    let local = digits_text(src, toks, local_idx)?;
    if !(7..=8).contains(&local.len()) || !is_phone_valid_right_boundary(toks, local_idx + 1) {
        return None;
    }
    let mut dialable = String::with_capacity(area.len() + local.len());
    dialable.push_str(area);
    dialable.push_str(local);
    Some((local_idx + 1, dialable))
}

fn match_400_800_phone(src: &str, toks: &[Token], i: usize) -> Option<PhoneMatch> {
    let head = digits_text(src, toks, i)?;
    if !(head.starts_with("400") || head.starts_with("800")) {
        return None;
    }
    // Grouped `400-xxx-xxxx` / `400 xxx xxxx`
    if head.len() == 3 {
        let sep = group_sep_at(src, toks, i + 1)?;
        let mid = digits_text(src, toks, i + 2)?;
        let tail = digits_text(src, toks, i + 4)?;
        if group_sep_at(src, toks, i + 3) == Some(sep)
            && mid.len() == 3
            && tail.len() == 4
            && is_phone_valid_right_boundary(toks, i + 5)
        {
            let mut dialable = String::with_capacity(10);
            dialable.push_str(head);
            dialable.push_str(mid);
            dialable.push_str(tail);
            return Some((i + 5, dialable));
        }
        return None;
    }
    // Contiguous `400xxxxxxx` / `800xxxxxxx`
    if head.len() == 10 && is_phone_valid_right_boundary(toks, i + 1) {
        return Some((i + 1, head.to_owned()));
    }
    None
}

fn match_zero_landline(src: &str, toks: &[Token], i: usize) -> Option<PhoneMatch> {
    let head = digits_text(src, toks, i)?;
    if !head.starts_with('0') {
        return None;
    }
    for area_len in [3usize, 4usize] {
        let Some(area) = head.get(..area_len) else {
            continue;
        };
        if !is_valid_cn_area_code(area) {
            continue;
        }
        if head.len() == area_len {
            // Separated `010-12345678` / `0755 88886666`
            if group_sep_at(src, toks, i + 1).is_some() {
                if let Some(local) = digits_text(src, toks, i + 2) {
                    if (7..=8).contains(&local.len()) && is_phone_valid_right_boundary(toks, i + 3) {
                        let mut dialable = String::with_capacity(area_len + local.len());
                        dialable.push_str(area);
                        dialable.push_str(local);
                        return Some((i + 3, dialable));
                    }
                }
            }
        } else if (7..=8).contains(&(head.len() - area_len)) && is_phone_valid_right_boundary(toks, i + 1) {
            // Contiguous landline only right after an explicit phone cue.
            let before_10 = tok(toks, i).map_or("", |t| chars_before(src, t.byte_start, 10));
            let has_phone_cue = [
                "电话", "致电", "拨打", "详询", "热线", "客服", "座机", "固话", "总机", "分机",
                "专线", "联系",
            ]
            .iter()
            .any(|cue| before_10.contains(cue));
            if has_phone_cue {
                return Some((i + 1, head.to_owned()));
            }
        }
    }
    None
}

fn is_valid_cn_area_code(area: &str) -> bool {
    if area.is_empty() || !area.bytes().all(|b| b.is_ascii_digit()) {
        return false;
    }
    let second = area.as_bytes().get(1).copied();
    match area.len() {
        3 => area == "010" || second == Some(b'2'),
        4 => second.is_some_and(|b| (b'3'..=b'9').contains(&b)),
        _ => false,
    }
}

fn match_short_service_phone(src: &str, toks: &[Token], i: usize) -> Option<PhoneMatch> {
    let cand = digits_text(src, toks, i)?;
    if !(5..=6).contains(&cand.len()) || !is_phone_valid_right_boundary(toks, i + 1) {
        return None;
    }
    // Reject when directly attached to a hyphen on either side.
    if (i > 0 && tok(toks, i - 1).is_some_and(|t| t.is_punct('-')))
        || tok(toks, i + 1).is_some_and(|t| t.is_punct('-'))
    {
        return None;
    }
    if is_known_service_number(cand) {
        Some((i + 1, cand.to_owned()))
    } else {
        None
    }
}

/// Well-known carrier / bank / public short service numbers (a category whitelist: carrier
/// hotlines, `95xxx` bank & insurer numbers, `123xx` government hotlines).
pub(crate) fn is_known_service_number(cand: &str) -> bool {
    match cand.len() {
        5 => {
            matches!(
                cand,
                "10086" | "10085" | "10010" | "10015" | "10016" | "10000" | "10001" | "10099" | "11183" | "11185"
            ) || cand.starts_with("95")
                || cand.starts_with("123")
        }
        6 => matches!(cand, "950616" | "951058" | "951059"),
        _ => false,
    }
}
