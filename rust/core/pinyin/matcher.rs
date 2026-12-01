use super::table::{HAN_BASE, HAN_END, HAN_POLY, HAN_PRIMARY, SYLLABLES};
use super::{MatchKind, TextMatch};

const STACK_TOKEN_CAP: usize = 128;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum CharClass {
    Whitespace,
    Hanzi,
    AlphaUpper,
    AlphaLower,
    Digit,
    Other,
}

#[derive(Clone, Copy, Debug)]
struct CharToken {
    orig: char,
    folded: char,
    utf16_start: u16,
    utf16_end: u16,
    han_idx: u16,
    is_umlaut: bool,
    is_token_boundary: bool,
    is_word_start: bool,
    class: CharClass,
}

impl CharToken {
    #[inline]
    fn is_alnum_or_hanzi(self) -> bool {
        matches!(
            self.class,
            CharClass::Hanzi | CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit
        )
    }

    #[inline]
    fn is_mid_skip_sep(self) -> bool {
        self.class == CharClass::Whitespace
            || matches!(self.orig, '-' | '_' | '·' | '.' | '/')
    }
}

#[inline]
fn is_combining_mark(ch: char) -> bool {
    matches!(
        ch as u32,
        0x0300..=0x036F
            | 0x1AB0..=0x1AFF
            | 0x1DC0..=0x1DFF
            | 0x20D0..=0x20FF
            | 0xFE20..=0xFE2F
    )
}

/// Folds a single non-combining character:
/// - ASCII lowercases
/// - Collapses any Unicode whitespace to `' '`
/// - Maps `ü`/`ǖ`/`ǘ`/`ǚ`/`ǜ` (and uppercase equivalents) to `('v', true)`
/// - Strips Latin diacritics and Pinyin tone marks (`āáǎà` -> `'a'`, etc.)
#[inline]
fn fold_char(ch: char) -> (char, bool) {
    if ch.is_ascii() {
        if ch.is_ascii_whitespace() {
            return (' ', false);
        }
        return (ch.to_ascii_lowercase(), false);
    }
    if ch.is_whitespace() {
        return (' ', false);
    }
    let cp = ch as u32;
    if (HAN_BASE..=HAN_END).contains(&cp) {
        return (ch, false);
    }
    // Fullwidth ASCII variants (U+FF01..=U+FF5E)
    if (0xFF01..=0xFF5E).contains(&cp) {
        let ascii = ((cp - 0xFEE0) as u8 as char).to_ascii_lowercase();
        return (ascii, false);
    }

    let lc = ch.to_lowercase().next().unwrap_or(ch);
    let mapped = match lc {
        'ü' | 'ǖ' | 'ǘ' | 'ǚ' | 'ǜ' => return ('v', true),
        'à' | 'á' | 'â' | 'ã' | 'ä' | 'å' | 'ā' | 'ă' | 'ą' | 'ǎ' | 'ǟ' | 'ǡ' | 'ǻ' | 'ȁ'
        | 'ȃ' | 'ȧ' | 'ḁ' | 'ạ' | 'ả' | 'ấ' | 'ầ' | 'ẩ' | 'ẫ' | 'ậ' | 'ắ' | 'ằ' | 'ẳ'
        | 'ẵ' | 'ặ' => 'a',
        'ç' | 'ć' | 'ĉ' | 'ċ' | 'č' | 'ḉ' => 'c',
        'ď' | 'đ' | 'ḍ' | 'ḏ' | 'ḑ' | 'ḓ' => 'd',
        'è' | 'é' | 'ê' | 'ë' | 'ē' | 'ĕ' | 'ė' | 'ę' | 'ě' | 'ȅ' | 'ȇ' | 'ȩ' | 'ḕ' | 'ḗ'
        | 'ḙ' | 'ḛ' | 'ḝ' | 'ẹ' | 'ẻ' | 'ẽ' | 'ế' | 'ề' | 'ể' | 'ễ' | 'ệ' => 'e',
        'ĝ' | 'ğ' | 'ġ' | 'ģ' | 'ǥ' | 'ǧ' | 'ǵ' | 'ḡ' => 'g',
        'ĥ' | 'ħ' | 'ȟ' | 'ḥ' | 'ḧ' | 'ḩ' | 'ḫ' => 'h',
        'ì' | 'í' | 'î' | 'ï' | 'ĩ' | 'ī' | 'ĭ' | 'į' | 'ı' | 'ǐ' | 'ȉ' | 'ȋ' | 'ḭ' | 'ḯ'
        | 'ỉ' | 'ị' => 'i',
        'ĵ' | 'ǰ' => 'j',
        'ķ' | 'ǩ' | 'ḱ' | 'ḳ' | 'ḵ' => 'k',
        'ĺ' | 'ļ' | 'ľ' | 'ŀ' | 'ł' | 'ḷ' | 'ḹ' | 'ḻ' | 'ḽ' => 'l',
        'ḿ' | 'ṁ' | 'ṃ' => 'm',
        'ñ' | 'ń' | 'ņ' | 'ň' | 'ǹ' | 'ṅ' | 'ṇ' | 'ṉ' | 'ṋ' => 'n',
        'ò' | 'ó' | 'ô' | 'õ' | 'ö' | 'ø' | 'ō' | 'ŏ' | 'ő' | 'ơ' | 'ǒ' | 'ǫ' | 'ǭ' | 'ǿ'
        | 'ȍ' | 'ȏ' | 'ȫ' | 'ȭ' | 'ȯ' | 'ȱ' | 'ṍ' | 'ṏ' | 'ṑ' | 'ṓ' | 'ọ' | 'ỏ' | 'ố'
        | 'ồ' | 'ổ' | 'ỗ' | 'ộ' | 'ớ' | 'ờ' | 'ở' | 'ỡ' | 'ợ' => 'o',
        'ṕ' | 'ṗ' => 'p',
        'ŕ' | 'ŗ' | 'ř' | 'ȑ' | 'ȓ' | 'ṛ' | 'ṝ' | 'ṟ' => 'r',
        'ś' | 'ŝ' | 'ş' | 'š' | 'ș' | 'ṡ' | 'ṣ' | 'ṥ' | 'ṧ' | 'ṩ' => 's',
        'ţ' | 'ť' | 'ŧ' | 'ț' | 'ṭ' | 'ṯ' | 'ṱ' => 't',
        'ù' | 'ú' | 'û' | 'ũ' | 'ū' | 'ŭ' | 'ů' | 'ű' | 'ų' | 'ư' | 'ǔ' | 'ȕ' | 'ȗ' | 'ṳ'
        | 'ṵ' | 'ṷ' | 'ṹ' | 'ṻ' | 'ụ' | 'ủ' | 'ứ' | 'ừ' | 'ử' | 'ữ' | 'ự' => 'u',
        'ṽ' | 'ṿ' => 'v',
        'ŵ' | 'ẁ' | 'ẃ' | 'ẅ' | 'ẇ' | 'ẉ' => 'w',
        'ý' | 'ÿ' | 'ŷ' | 'ȳ' | 'ẏ' | 'ỳ' | 'ỵ' | 'ỷ' | 'ỹ' => 'y',
        'ź' | 'ż' | 'ž' | 'ȥ' | 'ẑ' | 'ẓ' | 'ẕ' => 'z',
        other => other,
    };
    (mapped, false)
}

/// Trims, ASCII-lowercases, strips Latin diacritics/tone marks, collapses spaces.
pub fn normalize_query(q: &str) -> String {
    let mut out = String::with_capacity(q.len());
    let mut pending_space = false;

    for ch in q.chars() {
        if is_combining_mark(ch) {
            if ch == '\u{0308}' && out.ends_with('u') && !pending_space {
                out.pop();
                out.push('v');
            }
            continue;
        }
        let (folded, _) = fold_char(ch);
        if folded == ' ' {
            if !out.is_empty() {
                pending_space = true;
            }
        } else {
            if pending_space {
                out.push(' ');
                pending_space = false;
            }
            out.push(folded);
        }
    }
    out
}

#[allow(clippy::large_enum_variant)]
enum TokenBuf {
    Stack([CharToken; STACK_TOKEN_CAP], usize),
    Heap(Vec<CharToken>),
}

impl TokenBuf {
    #[inline]
    fn new() -> Self {
        let dummy = CharToken {
            orig: '\0',
            folded: '\0',
            utf16_start: 0,
            utf16_end: 0,
            han_idx: u16::MAX,
            is_umlaut: false,
            is_token_boundary: false,
            is_word_start: false,
            class: CharClass::Other,
        };
        Self::Stack([dummy; STACK_TOKEN_CAP], 0)
    }

    #[inline]
    fn push(&mut self, tok: CharToken) {
        match self {
            Self::Stack(arr, len) => {
                if *len < STACK_TOKEN_CAP {
                    arr[*len] = tok;
                    *len += 1;
                } else {
                    let mut v = Vec::with_capacity(STACK_TOKEN_CAP * 2);
                    v.extend_from_slice(&arr[..*len]);
                    v.push(tok);
                    *self = Self::Heap(v);
                }
            }
            Self::Heap(v) => v.push(tok),
        }
    }

    #[inline]
    fn last_mut(&mut self) -> Option<&mut CharToken> {
        match self {
            Self::Stack(arr, len) => {
                if *len == 0 {
                    None
                } else {
                    Some(&mut arr[*len - 1])
                }
            }
            Self::Heap(v) => v.last_mut(),
        }
    }

    #[inline]
    fn as_slice(&self) -> &[CharToken] {
        match self {
            Self::Stack(arr, len) => &arr[..*len],
            Self::Heap(v) => v.as_slice(),
        }
    }
}

fn classify_char(orig: char, folded: char) -> (CharClass, u16) {
    if folded == ' ' {
        return (CharClass::Whitespace, u16::MAX);
    }
    let cp = orig as u32;
    if (HAN_BASE..=HAN_END).contains(&cp) {
        return (CharClass::Hanzi, (cp - HAN_BASE) as u16);
    }
    if folded.is_ascii_alphabetic() {
        if orig.is_uppercase() {
            return (CharClass::AlphaUpper, u16::MAX);
        }
        return (CharClass::AlphaLower, u16::MAX);
    }
    if folded.is_ascii_digit() {
        return (CharClass::Digit, u16::MAX);
    }
    (CharClass::Other, u16::MAX)
}

fn segment_text(text: &str) -> TokenBuf {
    let mut buf = TokenBuf::new();
    let mut utf16_pos: usize = 0;
    let mut prev_class: Option<CharClass> = None;

    for ch in text.chars() {
        let len16 = ch.len_utf16();
        if utf16_pos + len16 > u16::MAX as usize {
            break;
        }
        let start16 = utf16_pos as u16;
        let end16 = (utf16_pos + len16) as u16;
        utf16_pos += len16;

        if is_combining_mark(ch) {
            if let Some(last) = buf.last_mut() {
                if last.class != CharClass::Whitespace {
                    last.utf16_end = end16;
                    if ch == '\u{0308}' && last.folded == 'u' {
                        last.folded = 'v';
                        last.is_umlaut = true;
                    }
                }
            }
            continue;
        }

        let (folded, is_umlaut) = fold_char(ch);
        let (class, han_idx) = classify_char(ch, folded);

        let is_word_start = match (prev_class, class) {
            (_, CharClass::Whitespace | CharClass::Other) => false,
            (None | Some(CharClass::Whitespace | CharClass::Other), _) => true,
            (Some(CharClass::AlphaLower), CharClass::AlphaUpper) => true,
            (Some(CharClass::Hanzi), CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit) => true,
            (Some(CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit), CharClass::Hanzi) => true,
            _ => false,
        };

        let is_token_boundary = match (prev_class, class) {
            (None | Some(CharClass::Whitespace | CharClass::Other), _) => {
                class != CharClass::Whitespace
            }
            (Some(CharClass::AlphaLower), CharClass::AlphaUpper) => true,
            (Some(CharClass::Hanzi), CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit) => true,
            (Some(CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit), CharClass::Hanzi) => true,
            _ => false,
        };

        buf.push(CharToken {
            orig: ch,
            folded,
            utf16_start: start16,
            utf16_end: end16,
            han_idx,
            is_umlaut,
            is_token_boundary,
            is_word_start,
            class,
        });

        prev_class = Some(class);
    }

    buf
}

#[inline]
fn merge_utf16_spans(mut spans: Vec<(u16, u16)>) -> Vec<(u16, u16)> {
    spans.retain(|&(s, e)| s < e);
    if spans.len() <= 1 {
        return spans;
    }
    spans.sort_unstable_by(|a, b| a.0.cmp(&b.0).then(a.1.cmp(&b.1)));
    let mut out: Vec<(u16, u16)> = Vec::with_capacity(spans.len());
    for (s, e) in spans {
        if let Some(last) = out.last_mut() {
            if s <= last.1 {
                if e > last.1 {
                    last.1 = e;
                }
                continue;
            }
        }
        out.push((s, e));
    }
    out
}

#[inline]
fn raw_char_eq(tok: CharToken, q_ch: char) -> bool {
    if tok.folded == q_ch {
        return true;
    }
    // Support typing 'u' against literal 'ü'/'Ü' (which folded to 'v' with is_umlaut = true)
    tok.is_umlaut && q_ch == 'u'
}

struct CharSliceBuf {
    stack: [char; 64],
    len: usize,
    heap: Vec<char>,
}

impl CharSliceBuf {
    #[inline]
    fn from_str(s: &str) -> Self {
        let mut stack = ['\0'; 64];
        let mut len = 0usize;
        let mut iter = s.chars();
        while len < 64 {
            if let Some(c) = iter.next() {
                stack[len] = c;
                len += 1;
            } else {
                return Self {
                    stack,
                    len,
                    heap: Vec::new(),
                };
            }
        }
        let mut heap = Vec::with_capacity(128);
        heap.extend_from_slice(&stack[..64]);
        heap.extend(iter);
        Self { stack, len: 0, heap }
    }

    #[inline]
    fn as_slice(&self) -> &[char] {
        if self.heap.is_empty() {
            &self.stack[..self.len]
        } else {
            self.heap.as_slice()
        }
    }
}

/// Step (a): Case/diacritic-insensitive raw match (`ExactFull` = 1000.0,
/// `PrefixRaw` = 900.0, word-boundary `PrefixRaw` = 860.0, `SubstringRaw` = 620.0).
fn try_raw_match(tokens: &[CharToken], q_chars: &[char]) -> Option<TextMatch> {
    if tokens.is_empty() || q_chars.is_empty() {
        return None;
    }

    let first_non_ws = tokens.iter().position(|t| t.class != CharClass::Whitespace)?;
    let last_non_ws = tokens.iter().rposition(|t| t.class != CharClass::Whitespace)?;

    let mut best: Option<TextMatch> = None;

    for start in first_non_ws..=last_non_ws {
        if tokens[start].class == CharClass::Whitespace {
            continue;
        }
        let mut ti = start;
        let mut qi = 0;
        let mut ok = true;

        while qi < q_chars.len() {
            if ti > last_non_ws {
                ok = false;
                break;
            }
            let qc = q_chars[qi];
            if qc == ' ' {
                if tokens[ti].class != CharClass::Whitespace {
                    ok = false;
                    break;
                }
                while ti <= last_non_ws && tokens[ti].class == CharClass::Whitespace {
                    ti += 1;
                }
                qi += 1;
            } else {
                if !raw_char_eq(tokens[ti], qc) {
                    ok = false;
                    break;
                }
                ti += 1;
                qi += 1;
            }
        }

        if !ok || ti == start {
            continue;
        }

        let end_tok = ti - 1;
        let span = (tokens[start].utf16_start, tokens[end_tok].utf16_end);
        let (kind, score) = if start == first_non_ws && end_tok == last_non_ws {
            (MatchKind::ExactFull, 1000.0)
        } else if start == first_non_ws {
            (MatchKind::PrefixRaw, 900.0)
        } else if tokens[start].is_token_boundary {
            (MatchKind::PrefixRaw, 860.0)
        } else {
            (MatchKind::SubstringRaw, 620.0)
        };

        let replace = match &best {
            None => true,
            Some(prev) => score > prev.base_score,
        };
        if replace {
            best = Some(TextMatch {
                kind,
                base_score: score,
                utf16_spans: vec![span],
            });
            if kind == MatchKind::ExactFull {
                break;
            }
        }
    }

    best
}

/// Calls `f` with up to 4 unique non-empty toneless Pinyin syllables for `han_idx`.
#[inline]
fn for_each_han_reading(han_idx: u16, mut f: impl FnMut(&'static str)) {
    let idx = han_idx as usize;
    if idx >= HAN_PRIMARY.len() {
        return;
    }
    let prim_id = HAN_PRIMARY[idx];
    if prim_id != 0 {
        let s = SYLLABLES[prim_id as usize];
        if !s.is_empty() {
            f(s);
        }
    }
    if let Ok(poly_pos) = HAN_POLY.binary_search_by_key(&han_idx, |&(k, _)| k) {
        for &alt_id in HAN_POLY[poly_pos].1 {
            if alt_id != 0 && alt_id != prim_id {
                let s = SYLLABLES[alt_id as usize];
                if !s.is_empty() {
                    f(s);
                }
            }
        }
    }
}

#[inline]
fn pinyin_byte_eq(syl_b: u8, q_b: u8, prev_syl_b: Option<u8>) -> bool {
    if syl_b == q_b {
        return true;
    }
    // `ü` stored as `'v'` in table (`lv`, `lve`, `nv`, `nve`) matches both `'v'` and `'u'`
    if syl_b == b'v' && q_b == b'u' {
        return true;
    }
    // Allow `'v'`/`'ü'` after `j`/`q`/`x`/`y` to match `'u'` (`ju`, `qu`, `xu`, `yu`, `jue`, etc.)
    if syl_b == b'u' && q_b == b'v' && matches!(prev_syl_b, Some(b'j' | b'q' | b'x' | b'y')) {
        return true;
    }
    false
}

#[inline]
fn syllable_lcp(syl: &[u8], q_rem: &[u8]) -> usize {
    let max_len = syl.len().min(q_rem.len());
    let mut i = 0;
    while i < max_len {
        let prev = if i > 0 { Some(syl[i - 1]) } else { None };
        if !pinyin_byte_eq(syl[i], q_rem[i], prev) {
            break;
        }
        i += 1;
    }
    i
}

#[derive(Clone, Copy)]
struct PinyinState {
    seen_multi_full_or_prefix: bool,
    seen_strict_initial: bool,
    seen_retroflex_jump: bool,
    used_hanzi: bool,
    used_word_jump: bool,
}

impl PinyinState {
    #[inline]
    fn empty() -> Self {
        Self {
            seen_multi_full_or_prefix: false,
            seen_strict_initial: false,
            seen_retroflex_jump: false,
            used_hanzi: false,
            used_word_jump: false,
        }
    }

    #[inline]
    fn mask(self) -> u8 {
        (self.seen_multi_full_or_prefix as u8)
            | ((self.seen_strict_initial as u8) << 1)
            | ((self.seen_retroflex_jump as u8) << 2)
            | ((self.used_hanzi as u8) << 3)
            | ((self.used_word_jump as u8) << 4)
    }

    #[inline]
    fn classify(self, at_boundary: bool) -> (MatchKind, f32) {
        if !at_boundary {
            return (MatchKind::SubstringPinyin, 560.0);
        }
        if self.seen_retroflex_jump
            || (self.seen_multi_full_or_prefix && self.seen_strict_initial)
        {
            (MatchKind::SyllableJump, 700.0)
        } else if self.seen_strict_initial {
            (MatchKind::PrefixInitials, 780.0)
        } else {
            (MatchKind::PrefixPinyinFull, 820.0)
        }
    }
}

const STACK_MEMO_CAP: usize = 512;
const STACK_SPAN_CAP: usize = 32;

struct MemoBitset {
    stack: [u32; STACK_MEMO_CAP],
    heap: Vec<u32>,
    active_len: usize,
}

impl MemoBitset {
    #[inline]
    fn new(required_len: usize) -> Self {
        let capped = required_len.min(8192);
        if capped <= STACK_MEMO_CAP {
            Self {
                stack: [0u32; STACK_MEMO_CAP],
                heap: Vec::new(),
                active_len: capped,
            }
        } else {
            Self {
                stack: [0u32; STACK_MEMO_CAP],
                heap: vec![0u32; capped],
                active_len: capped,
            }
        }
    }

    #[inline]
    fn clear_range(&mut self, len: usize) {
        let n = len.min(self.active_len);
        if self.heap.is_empty() {
            self.stack[..n].fill(0);
        } else {
            self.heap[..n].fill(0);
        }
    }

    #[inline]
    fn test(&self, idx: usize, bit: u32) -> bool {
        if idx >= self.active_len {
            return false;
        }
        let slot = if self.heap.is_empty() {
            self.stack[idx]
        } else {
            self.heap[idx]
        };
        (slot & bit) != 0
    }

    #[inline]
    fn set(&mut self, idx: usize, bit: u32) {
        if idx >= self.active_len {
            return;
        }
        if self.heap.is_empty() {
            self.stack[idx] |= bit;
        } else {
            self.heap[idx] |= bit;
        }
    }
}

struct SpanStack {
    stack: [(u16, u16); STACK_SPAN_CAP],
    len: usize,
    heap: Vec<(u16, u16)>,
}

impl SpanStack {
    #[inline]
    fn new() -> Self {
        Self {
            stack: [(0, 0); STACK_SPAN_CAP],
            len: 0,
            heap: Vec::new(),
        }
    }

    #[inline]
    fn clear(&mut self) {
        self.len = 0;
        self.heap.clear();
    }

    #[inline]
    fn is_empty(&self) -> bool {
        self.len == 0 && self.heap.is_empty()
    }

    #[inline]
    fn push(&mut self, span: (u16, u16)) {
        if self.heap.is_empty() {
            if self.len < STACK_SPAN_CAP {
                self.stack[self.len] = span;
                self.len += 1;
            } else {
                self.heap.reserve(STACK_SPAN_CAP * 2);
                self.heap.extend_from_slice(&self.stack[..self.len]);
                self.heap.push(span);
                self.len = 0;
            }
        } else {
            self.heap.push(span);
        }
    }

    #[inline]
    fn pop(&mut self) {
        if self.heap.is_empty() {
            self.len = self.len.saturating_sub(1);
        } else {
            self.heap.pop();
        }
    }

    #[inline]
    fn to_merged_vec(&self) -> Vec<(u16, u16)> {
        let slice = if self.heap.is_empty() {
            &self.stack[..self.len]
        } else {
            self.heap.as_slice()
        };
        let mut out: Vec<(u16, u16)> = Vec::with_capacity(slice.len());
        for &(s, e) in slice {
            if s >= e {
                continue;
            }
            if let Some(last) = out.last_mut() {
                if s <= last.1 {
                    if e > last.1 {
                        last.1 = e;
                    }
                    continue;
                }
            }
            out.push((s, e));
        }
        if out.len() > 1 {
            merge_utf16_spans(out)
        } else {
            out
        }
    }
}

#[inline]
fn token_can_start_pinyin(tok: CharToken, q0: u8, q_first_ch: char) -> bool {
    if tok.class == CharClass::Hanzi {
        if !q0.is_ascii() {
            return tok.orig == q_first_ch;
        }
        if !q0.is_ascii_alphabetic() {
            return false;
        }
        let mut ok = false;
        for_each_han_reading(tok.han_idx, |s| {
            if let Some(&b0) = s.as_bytes().first() {
                if pinyin_byte_eq(b0, q0, None) {
                    ok = true;
                }
            }
        });
        ok
    } else if tok.is_alnum_or_hanzi() {
        raw_char_eq(tok, q_first_ch)
    } else {
        false
    }
}

struct PinyinSearchCtx<'a, 'm> {
    tokens: &'a [CharToken],
    q: &'a str,
    q_bytes: &'a [u8],
    at_boundary: bool,
    failed: &'m mut MemoBitset,
    q_stride: usize,
    cur_spans: &'m mut SpanStack,
    best: Option<TextMatch>,
}

impl<'a, 'm> PinyinSearchCtx<'a, 'm> {
    fn record_hit(&mut self, st: PinyinState) {
        if !st.used_hanzi && !st.used_word_jump {
            return;
        }
        let (kind, score) = st.classify(self.at_boundary);
        let replace = match &self.best {
            None => true,
            Some(prev) => score > prev.base_score,
        };
        if replace {
            let spans = self.cur_spans.to_merged_vec();
            if !spans.is_empty() {
                self.best = Some(TextMatch {
                    kind,
                    base_score: score,
                    utf16_spans: spans,
                });
            }
        }
    }

    fn dfs(&mut self, t_idx: usize, q_pos: usize, st: PinyinState) {
        let max_possible = if self.at_boundary { 820.0 } else { 560.0 };
        if let Some(ref b) = self.best {
            if b.base_score >= max_possible {
                return;
            }
        }

        if q_pos == self.q_bytes.len() {
            self.record_hit(st);
            return;
        }

        if t_idx >= self.tokens.len() {
            return;
        }

        let memo_idx = t_idx * self.q_stride + q_pos;
        let bit = 1u32 << st.mask();
        if self.failed.test(memo_idx, bit) {
            return;
        }
        let best_before = self.best.as_ref().map(|b| b.base_score).unwrap_or(-1.0);

        let qb = self.q_bytes[q_pos];

        // 1. Optional space or syllable-separator apostrophe in query
        if qb == b' ' || qb == b'\'' {
            let mut next_t = t_idx;
            while next_t < self.tokens.len() && self.tokens[next_t].is_mid_skip_sep() {
                next_t += 1;
            }
            self.dfs(next_t, q_pos + 1, st);
            let best_after = self.best.as_ref().map(|b| b.base_score).unwrap_or(-1.0);
            if best_after <= best_before {
                self.failed.set(memo_idx, bit);
            }
            return;
        }

        // 2. Mid-match lightweight separator skipping in `text` (spaces, '-', '_', '.')
        if !self.cur_spans.is_empty() && self.tokens[t_idx].is_mid_skip_sep() {
            let mut next_t = t_idx;
            let mut skipped = 0usize;
            while next_t < self.tokens.len() && self.tokens[next_t].is_mid_skip_sep() && skipped < 4
            {
                next_t += 1;
                skipped += 1;
            }
            if next_t < self.tokens.len() && self.tokens[next_t].is_alnum_or_hanzi() {
                self.dfs(next_t, q_pos, st);
            }
            let best_after = self.best.as_ref().map(|b| b.base_score).unwrap_or(-1.0);
            if best_after <= best_before {
                self.failed.set(memo_idx, bit);
            }
            return;
        }

        let tok = self.tokens[t_idx];
        let span = (tok.utf16_start, tok.utf16_end);

        if tok.class == CharClass::Hanzi {
            // 2a. Literal Hanzi char in mixed query (e.g. "单ls")
            if !qb.is_ascii() && self.q[q_pos..].starts_with(tok.orig) {
                self.cur_spans.push(span);
                let mut next_st = st;
                next_st.used_hanzi = true;
                next_st.seen_multi_full_or_prefix = true;
                self.dfs(t_idx + 1, q_pos + tok.orig.len_utf8(), next_st);
                self.cur_spans.pop();
            }

            // 2b. Pinyin readings (`primary` + `poly`)
            if qb.is_ascii_alphabetic() {
                let mut readings: [&'static str; 4] = [""; 4];
                let mut r_count = 0usize;
                for_each_han_reading(tok.han_idx, |s| {
                    if r_count < 4 {
                        readings[r_count] = s;
                        r_count += 1;
                    }
                });

                let q_rem = &self.q_bytes[q_pos..];
                self.cur_spans.push(span);

                for &syl in &readings[..r_count] {
                    let syl_b = syl.as_bytes();
                    let lcp = syllable_lcp(syl_b, q_rem);
                    if lcp == 0 {
                        continue;
                    }

                    // (i) Full syllable match
                    if lcp == syl_b.len() {
                        let mut next_st = st;
                        next_st.used_hanzi = true;
                        if syl_b.len() >= 2 {
                            next_st.seen_multi_full_or_prefix = true;
                        }
                        self.dfs(t_idx + 1, q_pos + syl_b.len(), next_st);
                    }

                    // (ii) Syllable prefix at end of query (len >= 2)
                    if q_pos + lcp == self.q_bytes.len() && lcp >= 2 && lcp < syl_b.len() {
                        let mut next_st = st;
                        next_st.used_hanzi = true;
                        next_st.seen_multi_full_or_prefix = true;
                        self.record_hit(next_st);
                    }

                    // (iii) 2-letter retroflex initial jump (`zh`/`ch`/`sh`)
                    if lcp >= 2
                        && syl_b.len() > 2
                        && matches!(&syl_b[..2], b"zh" | b"ch" | b"sh")
                        && q_pos + 2 < self.q_bytes.len()
                    {
                        let mut next_st = st;
                        next_st.used_hanzi = true;
                        next_st.seen_retroflex_jump = true;
                        self.dfs(t_idx + 1, q_pos + 2, next_st);
                    }

                    // (iv) First-letter initial match (when syl len >= 2; len == 1 already covered above)
                    if syl_b.len() >= 2 {
                        let mut next_st = st;
                        next_st.used_hanzi = true;
                        next_st.seen_strict_initial = true;
                        self.dfs(t_idx + 1, q_pos + 1, next_st);
                    }
                }

                self.cur_spans.pop();
            }
        } else if tok.is_alnum_or_hanzi() {
            if let Some(q_ch) = self.q[q_pos..].chars().next() {
                if raw_char_eq(tok, q_ch) {
                    let next_q = q_pos + q_ch.len_utf8();
                    self.cur_spans.push(span);

                    // Contiguous character advance
                    self.dfs(t_idx + 1, next_q, st);

                    // Word-start initial jump to next word/Hanzi start (e.g. "wxapp" / "skkjj" / "bbh")
                    if tok.is_word_start && next_q < self.q_bytes.len() {
                        let mut jump_t = t_idx + 1;
                        while jump_t < self.tokens.len() && !self.tokens[jump_t].is_word_start {
                            if self.tokens[jump_t].class == CharClass::Other
                                && !self.tokens[jump_t].is_mid_skip_sep()
                            {
                                jump_t = self.tokens.len();
                                break;
                            }
                            jump_t += 1;
                        }
                        if jump_t > t_idx + 1 && jump_t < self.tokens.len() {
                            let mut next_st = st;
                            next_st.seen_strict_initial = true;
                            next_st.used_word_jump = true;
                            self.dfs(jump_t, next_q, next_st);
                        }
                    }

                    self.cur_spans.pop();
                }
            }
        }

        let best_after = self.best.as_ref().map(|b| b.base_score).unwrap_or(-1.0);
        if best_after <= best_before {
            self.failed.set(memo_idx, bit);
        }
    }
}

fn try_pinyin_match(tokens: &[CharToken], norm_query: &str) -> Option<TextMatch> {
    if tokens.is_empty() || norm_query.is_empty() {
        return None;
    }
    if !norm_query.bytes().any(|b| b.is_ascii_alphabetic()) {
        return None;
    }

    // Fast skip if `tokens` has neither Hanzi nor >= 2 word starts
    let mut has_hanzi = false;
    let mut word_starts = 0usize;
    for t in tokens {
        if t.class == CharClass::Hanzi {
            has_hanzi = true;
            break;
        }
        if t.is_word_start {
            word_starts += 1;
            if word_starts >= 2 {
                break;
            }
        }
    }
    if !has_hanzi && word_starts < 2 {
        return None;
    }

    let q_bytes = norm_query.as_bytes();
    let q0 = q_bytes[0];
    let q_first_ch = norm_query.chars().next().unwrap_or('\0');
    let q_stride = q_bytes.len() + 1;
    let memo_len = tokens.len().saturating_mul(q_stride);

    let mut best: Option<TextMatch> = None;
    let mut failed_buf = MemoBitset::new(memo_len);
    let mut span_buf = SpanStack::new();

    // Pass 1: Token boundaries (`PrefixPinyinFull` = 820, `PrefixInitials` = 780, `SyllableJump` = 700)
    for start in 0..tokens.len() {
        let tok = tokens[start];
        if !tok.is_token_boundary || !token_can_start_pinyin(tok, q0, q_first_ch) {
            continue;
        }
        if best.as_ref().map(|b| b.base_score).unwrap_or(0.0) >= 820.0 {
            break;
        }
        failed_buf.clear_range(memo_len);
        span_buf.clear();
        let mut ctx = PinyinSearchCtx {
            tokens,
            q: norm_query,
            q_bytes,
            at_boundary: true,
            failed: &mut failed_buf,
            q_stride,
            cur_spans: &mut span_buf,
            best: best.take(),
        };
        ctx.dfs(start, 0, PinyinState::empty());
        best = ctx.best;
    }

    if best.is_some() {
        return best;
    }
    if !has_hanzi {
        return None;
    }

    // Pass 2: Non-boundary positions (`SubstringPinyin` = 560)
    for start in 0..tokens.len() {
        let tok = tokens[start];
        if tok.is_token_boundary || !token_can_start_pinyin(tok, q0, q_first_ch) {
            continue;
        }
        failed_buf.clear_range(memo_len);
        span_buf.clear();
        let mut ctx = PinyinSearchCtx {
            tokens,
            q: norm_query,
            q_bytes,
            at_boundary: false,
            failed: &mut failed_buf,
            q_stride,
            cur_spans: &mut span_buf,
            best: None,
        };
        ctx.dfs(start, 0, PinyinState::empty());
        if ctx.best.is_some() {
            return ctx.best;
        }
    }

    None
}

#[inline]
fn fuzzy_byte_eq(cand_b: u8, q_b: u8, allow_vu: bool) -> bool {
    cand_b == q_b || (allow_vu && cand_b == b'v' && q_b == b'u')
}

#[inline]
fn slice_eq_fuzzy(cand: &[u8], q: &[u8], allow_vu: bool) -> bool {
    cand.len() == q.len()
        && cand
            .iter()
            .zip(q.iter())
            .all(|(&cb, &qb)| fuzzy_byte_eq(cb, qb, allow_vu))
}

/// Exact O(N) check for Damerau-Levenshtein (optimal string alignment) distance <= 1:
/// supports 0 edits, 1 deletion, 1 insertion, 1 substitution, or 1 adjacent transposition.
fn damerau_levenshtein_le_1(cand: &[u8], q: &[u8], allow_vu: bool) -> bool {
    let m = cand.len();
    let n = q.len();
    if m.abs_diff(n) > 1 {
        return false;
    }

    if m == n {
        let mut diff = None;
        for i in 0..m {
            if !fuzzy_byte_eq(cand[i], q[i], allow_vu) {
                diff = Some(i);
                break;
            }
        }
        let Some(i) = diff else {
            return true;
        };
        // 1 substitution at `i`
        if slice_eq_fuzzy(&cand[i + 1..], &q[i + 1..], allow_vu) {
            return true;
        }
        // 1 adjacent transposition at `(i, i + 1)`
        if i + 1 < m
            && fuzzy_byte_eq(cand[i], q[i + 1], allow_vu)
            && fuzzy_byte_eq(cand[i + 1], q[i], allow_vu)
            && slice_eq_fuzzy(&cand[i + 2..], &q[i + 2..], allow_vu)
        {
            return true;
        }
        return false;
    }

    if m + 1 == n {
        // `q` has 1 extra byte relative to `cand`
        let mut i = 0;
        while i < m && fuzzy_byte_eq(cand[i], q[i], allow_vu) {
            i += 1;
        }
        return slice_eq_fuzzy(&cand[i..], &q[i + 1..], allow_vu);
    }

    // `m == n + 1`: `cand` has 1 extra byte relative to `q`
    let mut i = 0;
    while i < n && fuzzy_byte_eq(cand[i], q[i], allow_vu) {
        i += 1;
    }
    slice_eq_fuzzy(&cand[i + 1..], &q[i..], allow_vu)
}

fn check_poly_pinyin_fuzzy(
    tokens: &[CharToken],
    idx: usize,
    end_excl: usize,
    q_bytes: &[u8],
    buf: &mut Vec<u8>,
    combos_tried: &mut usize,
) -> bool {
    if *combos_tried >= 16 {
        return false;
    }
    if buf.len() > q_bytes.len() + 1 {
        return false;
    }
    if idx == end_excl {
        *combos_tried += 1;
        return damerau_levenshtein_le_1(buf, q_bytes, true);
    }

    let tok = tokens[idx];
    if tok.class == CharClass::Hanzi {
        let mut readings: [&'static str; 4] = [""; 4];
        let mut r_count = 0usize;
        for_each_han_reading(tok.han_idx, |s| {
            if r_count < 4 {
                readings[r_count] = s;
                r_count += 1;
            }
        });
        for &syl in &readings[..r_count] {
            let prev_len = buf.len();
            buf.extend_from_slice(syl.as_bytes());
            if check_poly_pinyin_fuzzy(tokens, idx + 1, end_excl, q_bytes, buf, combos_tried) {
                buf.truncate(prev_len);
                return true;
            }
            buf.truncate(prev_len);
        }
        false
    } else if tok.folded.is_ascii_alphanumeric() {
        buf.push(tok.folded as u8);
        let ok = check_poly_pinyin_fuzzy(tokens, idx + 1, end_excl, q_bytes, buf, combos_tried);
        buf.pop();
        ok
    } else {
        false
    }
}

/// Step (c): Bounded Damerau-Levenshtein distance <= 1 (`FuzzyTypo` = 420.0)
/// against ASCII words and full Pinyin concatenation of `text`.
fn try_fuzzy_match(tokens: &[CharToken], norm_query: &str) -> Option<TextMatch> {
    // Only apply fuzzy keyboard typo matching to ASCII queries of length >= 3 with >= 1 letter
    if !norm_query.is_ascii() || norm_query.len() < 3 {
        return None;
    }
    let q_bytes = norm_query.as_bytes();
    if !q_bytes.iter().any(|b| b.is_ascii_alphabetic()) {
        return None;
    }

    let q_len = q_bytes.len();
    let min_cand_len = q_len - 1;
    let max_cand_len = q_len + 1;

    // 1. Check ASCII words (and word prefixes when user is mid-word with a typo)
    let mut word_buf: Vec<u8> = Vec::with_capacity(32);
    let mut i = 0;
    while i < tokens.len() {
        if matches!(
            tokens[i].class,
            CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit
        ) && tokens[i].folded.is_ascii()
        {
            let start = i;
            word_buf.clear();
            let mut has_alpha = false;
            while i < tokens.len()
                && matches!(
                    tokens[i].class,
                    CharClass::AlphaUpper | CharClass::AlphaLower | CharClass::Digit
                )
                && tokens[i].folded.is_ascii()
            {
                if tokens[i].folded.is_ascii_alphabetic() {
                    has_alpha = true;
                }
                word_buf.push(tokens[i].folded as u8);
                i += 1;
            }

            if has_alpha {
                // Full word fuzzy check (e.g. "telegrma" -> "telegram")
                if (min_cand_len..=max_cand_len).contains(&word_buf.len())
                    && damerau_levenshtein_le_1(&word_buf, q_bytes, false)
                {
                    return Some(TextMatch {
                        kind: MatchKind::FuzzyTypo,
                        base_score: 420.0,
                        utf16_spans: vec![(tokens[start].utf16_start, tokens[i - 1].utf16_end)],
                    });
                }
                // Prefix of longer word fuzzy check when q_len >= 4
                if q_len >= 4 && word_buf.len() > q_len && damerau_levenshtein_le_1(&word_buf[..q_len], q_bytes, false) {
                    return Some(TextMatch {
                        kind: MatchKind::FuzzyTypo,
                        base_score: 420.0,
                        utf16_spans: vec![(
                            tokens[start].utf16_start,
                            tokens[start + q_len - 1].utf16_end,
                        )],
                    });
                }
            }
        } else {
            i += 1;
        }
    }

    // 2. Check full Pinyin concatenation of `text` (whole phrase and token-aligned Hanzi/mixed windows)
    let mut py_buf: Vec<u8> = Vec::with_capacity(max_cand_len + 6);
    for boundary_pass in [true, false] {
        for start in 0..tokens.len() {
            if tokens[start].is_token_boundary != boundary_pass {
                continue;
            }
            if !matches!(
                tokens[start].class,
                CharClass::Hanzi | CharClass::AlphaUpper | CharClass::AlphaLower
            ) {
                continue;
            }

            let mut min_len_acc = 0usize;
            let mut has_hanzi = false;

            for end in start..tokens.len() {
                let tok = tokens[end];
                if tok.class == CharClass::Hanzi {
                    has_hanzi = true;
                    let prim_id = HAN_PRIMARY[tok.han_idx as usize];
                    let prim_len = SYLLABLES[prim_id as usize].len();
                    if prim_len == 0 {
                        break;
                    }
                    // Shortest reading for a Hanzi is >= 1 byte (typically prim_len.min(2))
                    min_len_acc += 1;
                } else if tok.folded.is_ascii_alphanumeric() {
                    min_len_acc += 1;
                } else {
                    break;
                }

                if min_len_acc > max_cand_len {
                    break;
                }

                if has_hanzi && (end - start + 1) <= max_cand_len {
                    py_buf.clear();
                    let mut combos = 0usize;
                    if check_poly_pinyin_fuzzy(tokens, start, end + 1, q_bytes, &mut py_buf, &mut combos)
                    {
                        return Some(TextMatch {
                            kind: MatchKind::FuzzyTypo,
                            base_score: 420.0,
                            utf16_spans: vec![(tokens[start].utf16_start, tokens[end].utf16_end)],
                        });
                    }
                }
            }
        }
    }

    None
}

/// Matches `norm_query` (output of `normalize_query`) against `text`.
/// Supports: exact/prefix/substring case-insensitive raw match, polyphonic Hanzi full Pinyin prefix,
/// Pinyin initials ("wx" -> "微信", "zs" -> "张三", "cq" -> "重庆"), syllable-jump ("weix" -> "微信"),
/// `v` == `u`/`ü` equivalence (e.g. "lv" or "lu" -> "绿"/"律"), and when `allow_fuzzy == true` and
/// `norm_query.len() >= 3`, bounded Damerau-Levenshtein distance <= 1 (missing/extra/transposed char).
/// Always returns valid, sorted, merged UTF-16 `(start, end)` highlight spans within `text.encode_utf16().count()`.
pub fn match_text(text: &str, norm_query: &str, allow_fuzzy: bool) -> Option<TextMatch> {
    if text.is_empty() || norm_query.is_empty() {
        return None;
    }

    let owned_norm;
    let q = if norm_query
        .bytes()
        .all(|b| !b.is_ascii_uppercase() && b != b'\t' && b != b'\n' && b != b'\r')
        && !norm_query.starts_with(' ')
        && !norm_query.ends_with(' ')
        && !norm_query.contains("  ")
        && norm_query.is_ascii()
    {
        norm_query
    } else {
        owned_norm = normalize_query(norm_query);
        if owned_norm.is_empty() {
            return None;
        }
        owned_norm.as_str()
    };

    // Zero-allocation ASCII pre-rejection when `!allow_fuzzy` and `text` is pure ASCII:
    // every possible non-fuzzy match (raw, word-initials, or phone digits) must match the
    // first non-separator ASCII alphanumeric byte of `q`.
    if !allow_fuzzy && text.is_ascii() && q.is_ascii() {
        if let Some(first_alnum) = q.bytes().find(|b| b.is_ascii_alphanumeric()) {
            if !text.bytes().any(|tb| tb.eq_ignore_ascii_case(&first_alnum)) {
                return None;
            }
        }
    }

    let token_buf = segment_text(text);
    let tokens = token_buf.as_slice();
    if tokens.is_empty() {
        return None;
    }

    let q_char_buf = CharSliceBuf::from_str(q);
    let q_chars = q_char_buf.as_slice();
    let raw_hit = try_raw_match(tokens, q_chars);
    if let Some(ref hit) = raw_hit {
        if hit.base_score >= 860.0 {
            return raw_hit;
        }
    }

    let py_hit = try_pinyin_match(tokens, q);
    let best = match (raw_hit, py_hit) {
        (Some(r), Some(p)) => {
            if p.base_score > r.base_score {
                Some(p)
            } else {
                Some(r)
            }
        }
        (Some(r), None) => Some(r),
        (None, Some(p)) => Some(p),
        (None, None) => None,
    };

    if best.is_some() {
        return best;
    }

    // Formatted phone number fallback inside general text when query has >= 3 digits
    if q.bytes().filter(|b| b.is_ascii_digit()).count() >= 3 {
        if let Some(phone_hit) = match_phone(text, q) {
            return Some(phone_hit);
        }
    }

    if allow_fuzzy && q_chars.len() >= 3 {
        return try_fuzzy_match(tokens, q);
    }

    None
}

#[inline]
fn is_phone_sep(ch: char) -> bool {
    matches!(
        ch,
        '-' | ' ' | '(' | ')' | '+' | '.' | '\u{00A0}' | '\u{2010}' | '\u{2011}'
            | '\u{202A}'..='\u{202E}'
            | '\u{2066}'..='\u{2069}'
    )
}

/// Matches digit query (or general query) against a phone string (ignoring `-`, ` `, `(`, `)`, `+`),
/// mapping matched digits back to exact UTF-16 `(start, end)` spans in `raw_phone`!
pub fn match_phone(raw_phone: &str, norm_query: &str) -> Option<TextMatch> {
    let q = norm_query.trim();
    if raw_phone.is_empty() || q.is_empty() {
        return None;
    }

    let mut q_digits: Vec<u8> = Vec::with_capacity(q.len());
    let mut is_digit_query = true;
    for (idx, ch) in q.chars().enumerate() {
        if ch.is_ascii_digit() {
            q_digits.push(ch as u8);
        } else if (idx == 0 && ch == '+') || is_phone_sep(ch) {
            continue;
        } else if ('\u{FF10}'..='\u{FF19}').contains(&ch) {
            q_digits.push((ch as u32 - 0xFF10 + b'0' as u32) as u8);
        } else {
            is_digit_query = false;
            break;
        }
    }

    if !is_digit_query {
        return match_text(raw_phone, norm_query, false);
    }
    if q_digits.is_empty() {
        return None;
    }

    let mut p_digits: Vec<(u8, u16, u16)> = Vec::with_capacity(raw_phone.len());
    let mut utf16_pos: usize = 0;

    for ch in raw_phone.chars() {
        let len16 = ch.len_utf16();
        if utf16_pos + len16 > u16::MAX as usize {
            break;
        }
        let s16 = utf16_pos as u16;
        let e16 = (utf16_pos + len16) as u16;
        utf16_pos += len16;

        if ch.is_ascii_digit() {
            p_digits.push((ch as u8, s16, e16));
        } else if ('\u{FF10}'..='\u{FF19}').contains(&ch) {
            let d = (ch as u32 - 0xFF10 + b'0' as u32) as u8;
            p_digits.push((d, s16, e16));
        }
    }

    if p_digits.len() < q_digits.len() {
        return None;
    }

    let plen = p_digits.len();
    let qlen = q_digits.len();

    // Detect optional country-code prefix length (e.g. +86 / 0086 before 11-digit mainland mobile)
    let cc_skip = if plen >= 13 && p_digits[0].0 == b'8' && p_digits[1].0 == b'6' {
        2usize
    } else if plen >= 15
        && p_digits[0].0 == b'0'
        && p_digits[1].0 == b'0'
        && p_digits[2].0 == b'8'
        && p_digits[3].0 == b'6'
    {
        4usize
    } else if plen == 11 && p_digits[0].0 == b'1' {
        0usize
    } else {
        usize::MAX
    };

    let mut best: Option<(f32, u16, u16)> = None;

    for start in 0..=(plen - qlen) {
        let matched = p_digits[start..start + qlen]
            .iter()
            .zip(q_digits.iter())
            .all(|(&(pd, _, _), &qd)| pd == qd);
        if !matched {
            continue;
        }

        let end = start + qlen;
        let is_prefix = start == 0 || start == cc_skip;
        let is_suffix = end == plen;

        let score = if is_prefix && is_suffix {
            680.0
        } else if is_suffix {
            660.0
        } else if start == 0 {
            650.0
        } else if start == cc_skip {
            645.0
        } else {
            610.0
        };

        let s16 = p_digits[start].1;
        let e16 = p_digits[end - 1].2;

        if best.is_none_or(|(bs, _, _)| score > bs) {
            best = Some((score, s16, e16));
        }
    }

    let (base_score, s16, e16) = best?;
    Some(TextMatch {
        kind: MatchKind::SubstringDigits,
        base_score,
        utf16_spans: vec![(s16, e16)],
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assert_spans_valid(text: &str, m: &TextMatch) {
        let utf16_len = text.encode_utf16().count();
        assert!(!m.utf16_spans.is_empty(), "spans must not be empty for {text:?}");
        let mut prev_end = 0u16;
        for (idx, &(s, e)) in m.utf16_spans.iter().enumerate() {
            assert!(s < e, "invalid empty/inverted span ({s}, {e}) in {text:?}");
            assert!(
                (e as usize) <= utf16_len,
                "span ({s}, {e}) exceeds UTF-16 len {utf16_len} for {text:?}"
            );
            if idx > 0 {
                assert!(
                    s > prev_end,
                    "unmerged or overlapping spans {:?} in {text:?}",
                    m.utf16_spans
                );
            }
            prev_end = e;
        }
    }

    fn slice_utf16(text: &str, span: (u16, u16)) -> String {
        let units: Vec<u16> = text.encode_utf16().collect();
        String::from_utf16(&units[span.0 as usize..span.1 as usize]).unwrap()
    }

    #[test]
    fn test_normalize_query() {
        assert_eq!(normalize_query("  Chóngqìng  "), "chongqing");
        assert_eq!(normalize_query("Lǜsè\t\nApp"), "lvse app");
        assert_eq!(normalize_query("  Café   Résumé  "), "cafe resume");
        assert_eq!(normalize_query("   "), "");
        // Decomposed NFD u + diaeresis + grave tone
        assert_eq!(normalize_query("lu\u{0308}\u{0300}se\u{0300}"), "lvse");
    }

    #[test]
    fn test_raw_exact_prefix_and_substring() {
        let m_exact = match_text("Telegram", &normalize_query("TELEGRAM"), false).unwrap();
        assert_eq!(m_exact.kind, MatchKind::ExactFull);
        assert_eq!(m_exact.base_score, 1000.0);
        assert_eq!(m_exact.utf16_spans, vec![(0, 8)]);
        assert_spans_valid("Telegram", &m_exact);

        let m_pref = match_text("Telegram Messenger", "tele", false).unwrap();
        assert_eq!(m_pref.kind, MatchKind::PrefixRaw);
        assert_eq!(m_pref.base_score, 900.0);
        assert_eq!(m_pref.utf16_spans, vec![(0, 4)]);

        let m_wb = match_text("Telegram Messenger", "mess", false).unwrap();
        assert_eq!(m_wb.kind, MatchKind::PrefixRaw);
        assert_eq!(m_wb.base_score, 860.0);
        assert_eq!(m_wb.utf16_spans, vec![(9, 13)]);

        let m_sub = match_text("Telegram", "gram", false).unwrap();
        assert_eq!(m_sub.kind, MatchKind::SubstringRaw);
        assert_eq!(m_sub.base_score, 620.0);
        assert_eq!(m_sub.utf16_spans, vec![(4, 8)]);
    }

    #[test]
    fn test_polyphonic_cities_surnames_and_words() {
        // 重庆: chongqing / zhongqing / cq / zq
        for (q, expected_kind) in [
            ("chongqing", MatchKind::PrefixPinyinFull),
            ("zhongqing", MatchKind::PrefixPinyinFull),
            ("cq", MatchKind::PrefixInitials),
            ("zq", MatchKind::PrefixInitials),
            ("chongq", MatchKind::SyllableJump),
        ] {
            let m = match_text("重庆", q, false)
                .unwrap_or_else(|| panic!("failed matching {q} against 重庆"));
            assert_eq!(m.kind, expected_kind, "query={q}");
            assert_eq!(m.utf16_spans, vec![(0, 2)]);
            assert_spans_valid("重庆", &m);
        }

        // 单老师: shanlaoshi / danlaoshi / chanlaoshi / sls / dls
        for (q, expected_kind) in [
            ("shanlaoshi", MatchKind::PrefixPinyinFull),
            ("danlaoshi", MatchKind::PrefixPinyinFull),
            ("chanlaoshi", MatchKind::PrefixPinyinFull),
            ("sls", MatchKind::PrefixInitials),
            ("dls", MatchKind::PrefixInitials),
        ] {
            let m = match_text("单老师", q, false)
                .unwrap_or_else(|| panic!("failed matching {q} against 单老师"));
            assert_eq!(m.kind, expected_kind, "query={q}");
            assert_eq!(m.utf16_spans, vec![(0, 3)]);
        }

        // 曾国藩: zengguofan / cengguofan / zgf / cgf
        for (q, expected_kind) in [
            ("zengguofan", MatchKind::PrefixPinyinFull),
            ("cengguofan", MatchKind::PrefixPinyinFull),
            ("zgf", MatchKind::PrefixInitials),
            ("cgf", MatchKind::PrefixInitials),
        ] {
            let m = match_text("曾国藩", q, false)
                .unwrap_or_else(|| panic!("failed matching {q} against 曾国藩"));
            assert_eq!(m.kind, expected_kind, "query={q}");
            assert_eq!(m.utf16_spans, vec![(0, 3)]);
        }

        // 银行 & 招商银行: yinhang / yinxing / yh / yx / zsyh
        for (q, expected_kind) in [
            ("yinhang", MatchKind::PrefixPinyinFull),
            ("yinxing", MatchKind::PrefixPinyinFull),
            ("yh", MatchKind::PrefixInitials),
            ("yx", MatchKind::PrefixInitials),
        ] {
            let m = match_text("银行", q, false).unwrap();
            assert_eq!(m.kind, expected_kind, "query={q}");
            assert_eq!(m.utf16_spans, vec![(0, 2)]);
        }
        let m_zsyh = match_text("招商银行", "zsyh", false).unwrap();
        assert_eq!(m_zsyh.kind, MatchKind::PrefixInitials);
        assert_eq!(m_zsyh.utf16_spans, vec![(0, 4)]);

        // 长沙: changsha / zhangsha / cs / zs
        for (q, expected_kind) in [
            ("changsha", MatchKind::PrefixPinyinFull),
            ("zhangsha", MatchKind::PrefixPinyinFull),
            ("cs", MatchKind::PrefixInitials),
            ("zs", MatchKind::PrefixInitials),
        ] {
            let m = match_text("长沙", q, false).unwrap();
            assert_eq!(m.kind, expected_kind, "query={q}");
            assert_eq!(m.utf16_spans, vec![(0, 2)]);
        }

        // Additional curated surnames: 区(ou/qu), 查(zha/cha), 解(xie/jie), 仇(qiu/chou), 朴(piao/pu), 覃(qin/tan)
        assert!(match_text("区先生", "ouxiansheng", false).is_some());
        assert!(match_text("查良镛", "zhaliangyong", false).is_some());
        assert!(match_text("解晓东", "xiexiaodong", false).is_some());
        assert!(match_text("仇先生", "qiuxiansheng", false).is_some());
        assert!(match_text("朴树", "piaoshu", false).is_some());
        assert!(match_text("朴树", "pushu", false).is_some());
        assert!(match_text("覃先生", "qinxiansheng", false).is_some());
        assert!(match_text("覃先生", "tanxiansheng", false).is_some());
        assert!(match_text("万俟", "moqi", false).is_some());
        assert!(match_text("厦门", "xiamen", false).is_some());
        assert!(match_text("厦门", "shamen", false).is_some());
    }

    #[test]
    fn test_umlaut_v_and_u_equivalence() {
        for q in ["lv", "lu", "lvse", "luse", "ls"] {
            let m = match_text("绿色", q, false)
                .unwrap_or_else(|| panic!("failed matching {q} against 绿色"));
            let expected_len = if q.len() <= 2 && q != "ls" { 1 } else { 2 };
            assert_eq!(m.utf16_spans, vec![(0, expected_len)], "query={q}");
            assert_spans_valid("绿色", &m);
        }
        let m_tone = match_text("绿色", &normalize_query("Lǜsè"), false).unwrap();
        assert_eq!(m_tone.kind, MatchKind::PrefixPinyinFull);
        assert_eq!(m_tone.utf16_spans, vec![(0, 2)]);

        // 律师 & 女儿 & 战略
        assert!(match_text("律师", "lvshi", false).is_some());
        assert!(match_text("律师", "lushi", false).is_some());
        assert!(match_text("女儿", "nver", false).is_some());
        assert!(match_text("女儿", "nuer", false).is_some());
        assert!(match_text("战略", "zhanlve", false).is_some());
        assert!(match_text("战略", "zhanlue", false).is_some());
    }

    #[test]
    fn test_syllable_jump_mixed_app_and_substring_pinyin() {
        let m_jump = match_text("微信", "weix", false).unwrap();
        assert_eq!(m_jump.kind, MatchKind::SyllableJump);
        assert_eq!(m_jump.base_score, 700.0);
        assert_eq!(m_jump.utf16_spans, vec![(0, 2)]);

        // Mixed Chinese + ASCII "App"
        let m_mixed_full = match_text("微信App", "weixinapp", false).unwrap();
        assert_eq!(m_mixed_full.kind, MatchKind::PrefixPinyinFull);
        assert_eq!(m_mixed_full.utf16_spans, vec![(0, 5)]);

        let m_mixed_init = match_text("微信App", "wxapp", false).unwrap();
        assert_eq!(m_mixed_init.kind, MatchKind::PrefixInitials);
        assert_eq!(m_mixed_init.utf16_spans, vec![(0, 5)]);

        let m_mixed_ascii_wb = match_text("微信App", "app", false).unwrap();
        assert_eq!(m_mixed_ascii_wb.kind, MatchKind::PrefixRaw);
        assert_eq!(m_mixed_ascii_wb.base_score, 860.0);
        assert_eq!(m_mixed_ascii_wb.utf16_spans, vec![(2, 5)]);
        assert_eq!(slice_utf16("微信App", m_mixed_ascii_wb.utf16_spans[0]), "App");

        // Mid-string Pinyin match ("我的微信")
        let m_sub_py = match_text("我的微信", "weixin", false).unwrap();
        assert_eq!(m_sub_py.kind, MatchKind::SubstringPinyin);
        assert_eq!(m_sub_py.base_score, 560.0);
        assert_eq!(m_sub_py.utf16_spans, vec![(2, 4)]);
        assert_eq!(slice_utf16("我的微信", m_sub_py.utf16_spans[0]), "微信");
    }

    #[test]
    fn test_emoji_surrogate_pair_utf16_offsets() {
        // '🚀' is U+1F680 -> 2 UTF-16 code units! '微' is at 2..3, '信' is at 3..4.
        let text = "🚀微信";
        assert_eq!(text.encode_utf16().count(), 4);

        let m_py = match_text(text, "weixin", false).unwrap();
        assert_eq!(m_py.kind, MatchKind::PrefixPinyinFull);
        assert_eq!(m_py.utf16_spans, vec![(2, 4)]);
        assert_eq!(slice_utf16(text, m_py.utf16_spans[0]), "微信");
        assert_spans_valid(text, &m_py);

        let m_init = match_text(text, "wx", false).unwrap();
        assert_eq!(m_init.kind, MatchKind::PrefixInitials);
        assert_eq!(m_init.utf16_spans, vec![(2, 4)]);
        assert_eq!(slice_utf16(text, m_init.utf16_spans[0]), "微信");

        // Multi-emoji + ZWJ sequence preceding Chinese text: "🔥🎉重庆火锅"
        // '🔥' (2) + '🎉' (2) = 4 UTF-16 code units; "重庆" is at 4..6!
        let text2 = "🔥🎉重庆火锅";
        let m2 = match_text(text2, "cq", false).unwrap();
        assert_eq!(m2.utf16_spans, vec![(4, 6)]);
        assert_eq!(slice_utf16(text2, m2.utf16_spans[0]), "重庆");
        assert_spans_valid(text2, &m2);
    }

    #[test]
    fn test_fuzzy_damerau_levenshtein_typos() {
        // Disabled when allow_fuzzy == false
        assert!(match_text("微信", "weixni", false).is_none());
        assert!(match_text("Telegram", "telegrma", false).is_none());

        // Transposition on Pinyin: "weixni" -> "weixin" ("微信")
        let m_wx = match_text("微信", "weixni", true).unwrap();
        assert_eq!(m_wx.kind, MatchKind::FuzzyTypo);
        assert_eq!(m_wx.base_score, 420.0);
        assert_eq!(m_wx.utf16_spans, vec![(0, 2)]);

        // Fuzzy Pinyin prefix on longer app name: "weixni" -> "微信" inside "微信支付"
        let m_wx_pay = match_text("微信支付", "weixni", true).unwrap();
        assert_eq!(m_wx_pay.kind, MatchKind::FuzzyTypo);
        assert_eq!(m_wx_pay.utf16_spans, vec![(0, 2)]);
        assert_eq!(slice_utf16("微信支付", m_wx_pay.utf16_spans[0]), "微信");

        // Transposition on ASCII: "telegrma" -> "telegram"
        let m_tg = match_text("Telegram", "telegrma", true).unwrap();
        assert_eq!(m_tg.kind, MatchKind::FuzzyTypo);
        assert_eq!(m_tg.base_score, 420.0);
        assert_eq!(m_tg.utf16_spans, vec![(0, 8)]);

        // Missing char (deletion) & extra char (insertion)
        assert_eq!(
            match_text("Telegram", "telgram", true).unwrap().kind,
            MatchKind::FuzzyTypo
        );
        assert_eq!(
            match_text("Telegram", "telegrram", true).unwrap().kind,
            MatchKind::FuzzyTypo
        );

        // Distance >= 2 must NOT match
        assert!(match_text("Telegram", "telgrma", true).is_none());
        // Short query len < 3 must NOT fuzzy match
        assert!(match_text("微信", "wz", true).is_none());
    }

    #[test]
    fn test_match_phone_formatted_and_utf16_spans() {
        let phone = "+86 138-0013-8000";
        // Suffix match "8000" -> UTF-16 [13, 17)
        let m_suf = match_phone(phone, "8000").unwrap();
        assert_eq!(m_suf.kind, MatchKind::SubstringDigits);
        assert!((600.0..=680.0).contains(&m_suf.base_score));
        assert_eq!(m_suf.utf16_spans, vec![(13, 17)]);
        assert_eq!(slice_utf16(phone, m_suf.utf16_spans[0]), "8000");
        assert_spans_valid(phone, &m_suf);

        // Cross-dash substring "1380013" -> UTF-16 [4, 12) ("138-0013")
        let m_mid = match_phone(phone, "1380013").unwrap();
        assert_eq!(m_mid.kind, MatchKind::SubstringDigits);
        assert_eq!(m_mid.utf16_spans, vec![(4, 12)]);
        assert_eq!(slice_utf16(phone, m_mid.utf16_spans[0]), "138-0013");

        // Full local number "13800138000" after "+86 " -> UTF-16 [4, 17) ("138-0013-8000")
        let m_local = match_phone(phone, "13800138000").unwrap();
        assert_eq!(m_local.kind, MatchKind::SubstringDigits);
        assert_eq!(m_local.base_score, 680.0);
        assert_eq!(m_local.utf16_spans, vec![(4, 17)]);
        assert_eq!(slice_utf16(phone, m_local.utf16_spans[0]), "138-0013-8000");

        // Country-code prefix "+86138" -> UTF-16 [1, 7) ("86 138")
        let m_cc = match_phone(phone, "+86138").unwrap();
        assert_eq!(m_cc.kind, MatchKind::SubstringDigits);
        assert_eq!(m_cc.utf16_spans, vec![(1, 7)]);
        assert_eq!(slice_utf16(phone, m_cc.utf16_spans[0]), "86 138");

        // Emoji before phone in raw string: "📞 (023) 6388-1234"
        // '📞' is 2 UTF-16 units; '0' is at index 4
        let emoji_phone = "📞 (023) 6388-1234";
        let m_ep = match_phone(emoji_phone, "0236388").unwrap();
        assert_eq!(slice_utf16(emoji_phone, m_ep.utf16_spans[0]), "023) 6388");
        assert_spans_valid(emoji_phone, &m_ep);
    }

    #[test]
    fn test_all_curated_polyphonic_characters() {
        let cases: &[(&str, &[&str])] = &[
            ("重", &["chong", "zhong"]),
            ("长", &["chang", "zhang"]),
            ("行", &["hang", "xing"]),
            ("单", &["shan", "dan", "chan"]),
            ("曾", &["zeng", "ceng"]),
            ("区", &["qu", "ou"]),
            ("查", &["zha", "cha"]),
            ("解", &["xie", "jie"]),
            ("仇", &["qiu", "chou"]),
            ("调", &["diao", "tiao"]),
            ("乐", &["le", "yue"]),
            ("盛", &["sheng", "cheng"]),
            ("传", &["chuan", "zhuan"]),
            ("还", &["hai", "huan"]),
            ("弹", &["tan", "dan"]),
            ("度", &["du", "duo"]),
            ("都", &["dou", "du"]),
            ("朝", &["chao", "zhao"]),
            ("省", &["sheng", "xing"]),
            ("种", &["zhong", "chong"]),
            ("藏", &["cang", "zang"]),
            ("沈", &["shen", "chen"]),
            ("秘", &["mi", "bi"]),
            ("角", &["jiao", "jue"]),
            ("便", &["bian", "pian"]),
            ("系", &["xi", "ji"]),
            ("率", &["lv", "lu", "shuai"]),
            ("奇", &["qi", "ji"]),
            ("给", &["gei", "ji"]),
            ("阿", &["a", "e"]),
            ("厦", &["xia", "sha"]),
            ("尉", &["wei", "yu"]),
            ("万", &["wan", "mo"]),
            ("翟", &["zhai", "di"]),
            ("覃", &["qin", "tan"]),
            ("朴", &["piao", "pu"]),
            ("繁", &["fan", "po"]),
            ("柏", &["bai", "bo"]),
            ("薄", &["bo", "bao"]),
            ("褚", &["chu", "zhu"]),
            ("纪", &["ji"]),
        ];

        // Pair with '师' ("shi") since 's' never appears as the 2nd letter of any Mandarin syllable.
        for &(ch, pys) in cases {
            let phrase = format!("{ch}师");
            for &py in pys {
                let full_q = format!("{py}shi");
                let init_q = format!("{}s", &py[..1]);

                let m_full = match_text(&phrase, &full_q, false)
                    .unwrap_or_else(|| panic!("missing full reading {py} for {ch}"));
                assert_eq!(m_full.kind, MatchKind::PrefixPinyinFull, "{ch} -> {full_q}");
                assert_eq!(m_full.utf16_spans, vec![(0, 2)]);
                assert_spans_valid(&phrase, &m_full);

                let m_init = match_text(&phrase, &init_q, false)
                    .unwrap_or_else(|| panic!("missing initial reading {init_q} for {ch}"));
                assert_eq!(m_init.kind, MatchKind::PrefixInitials, "{ch} -> {init_q}");
                assert_eq!(m_init.utf16_spans, vec![(0, 2)]);
                assert_spans_valid(&phrase, &m_init);
            }
        }
    }
}
