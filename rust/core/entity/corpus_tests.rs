// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

#![deny(clippy::string_slice)]

//! Golden regression corpus + randomized no-panic tests for `bb10_core::entity`.
//!
//! Corpus files (all texts are SYNTHETIC — never paste real user messages or real personal numbers):
//! - `entity/corpus/detail_entities.tsv` → `scan_detail_entities(input)`
//! - `entity/corpus/smart_code.tsv`      → `extract_smart_code(title, body)`
//!
//! Each data line is tab-separated (see the README header of each TSV for the exact columns):
//! - `mode = parity`: `expected` is the snapshot of engine behavior (baseline at `e2b2f31`); must
//!   always pass.
//! - `mode = fixed`: the baseline engine was WRONG for this row; `expected` holds the CORRECTED
//!   output and `baseline` records the old (wrong) output for reference. These rows are only
//!   enforced when [`ENFORCE_FIXED`] is `true` (or env `BB10_CORPUS_ENFORCE_FIXED=1` is set).
//!
//! Text escapes inside fields: `\\n`, `\\t`, `\\r`, `\\\\`, `\\u{hex}`.
//! Span lists: `kind:utf16Start-utf16End:value` joined by ` | `, or `-` for none, where
//! `kind ∈ {url, email, phone, otp, pickup}`. Smart codes: `otp:CODE`, `pickup:CODE` or `-`.
//!
//! Regenerating snapshots (only after an INTENTIONAL, reviewed behavior change):
//! `BB10_CORPUS_REGEN_DIR=/tmp/corpus libbb10_core_host_test entity_corpus_tests` rewrites both
//! TSVs into that directory (parity `expected` := actual; fixed rows keep `expected` and refresh
//! `baseline`), then diff/copy them back into `rust/core/entity/corpus/`.
//!
//! New misclassifications are fixed by adding corpus rows (as `fixed` with the corrected
//! expectation) plus GENERIC recognizer/context rules — never by special-casing strings/numbers.

use std::collections::HashSet;
use std::fmt::Write as _;
use std::panic::{self, AssertUnwindSafe};

use crate::entity::{
    extract_smart_code, scan_detail_entities, DetectedEntity, EntityKind, SmartCode, SmartCodeKind,
};

/// Whether `mode = fixed` corpus rows (known-wrong baseline behavior, corrected expectation) are
/// must-pass. Was `false` while the pre-refactor baseline engine was in place; `true` since the
/// token/arbiter engine with the Amount/DateTime/AccountRef suppressors landed.
const ENFORCE_FIXED: bool = true;

const DETAIL_TSV: &str = include_str!("corpus/detail_entities.tsv");
const SMART_TSV: &str = include_str!("corpus/smart_code.tsv");

const DETAIL_COLS: usize = 5; // id, mode, input, expected, baseline
const SMART_COLS: usize = 6; // id, mode, title, body, expected, baseline

fn enforce_fixed() -> bool {
    ENFORCE_FIXED
        || std::env::var("BB10_CORPUS_ENFORCE_FIXED").is_ok_and(|v| v == "1" || v == "true")
}

// ============================================================================
// Escaping / formatting
// ============================================================================

fn unescape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut it = s.chars().peekable();
    while let Some(c) = it.next() {
        if c != '\\' {
            out.push(c);
            continue;
        }
        match it.next() {
            Some('n') => out.push('\n'),
            Some('t') => out.push('\t'),
            Some('r') => out.push('\r'),
            Some('\\') => out.push('\\'),
            Some('u') if it.peek() == Some(&'{') => {
                it.next();
                let hex: String = it.by_ref().take_while(|&h| h != '}').collect();
                let ch = u32::from_str_radix(&hex, 16)
                    .ok()
                    .and_then(char::from_u32)
                    .unwrap_or_else(|| panic!("bad \\u{{{hex}}} escape in corpus"));
                out.push(ch);
            }
            other => panic!("bad escape \\{other:?} in corpus field {s:?}"),
        }
    }
    out
}

fn escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\t' => out.push_str("\\t"),
            '\r' => out.push_str("\\r"),
            '\u{200b}' | '\u{200c}' | '\u{200d}' | '\u{2060}' | '\u{feff}' => {
                let _ = write!(out, "\\u{{{:x}}}", c as u32);
            }
            c if (c as u32) < 0x20 => {
                let _ = write!(out, "\\u{{{:x}}}", c as u32);
            }
            c => out.push(c),
        }
    }
    out
}

fn kind_name(kind: EntityKind) -> &'static str {
    match kind {
        EntityKind::Url => "url",
        EntityKind::Email => "email",
        EntityKind::Phone => "phone",
        EntityKind::OtpCode => "otp",
        EntityKind::PickupCode => "pickup",
    }
}

fn fmt_spans(spans: &[DetectedEntity]) -> String {
    if spans.is_empty() {
        return "-".to_owned();
    }
    spans
        .iter()
        .map(|e| {
            format!(
                "{}:{}-{}:{}",
                kind_name(e.kind),
                e.start_utf16,
                e.end_utf16,
                escape(&e.action_value)
            )
        })
        .collect::<Vec<_>>()
        .join(" | ")
}

fn fmt_smart(code: &Option<SmartCode>) -> String {
    match code {
        None => "-".to_owned(),
        Some(SmartCode { kind: SmartCodeKind::Otp, code }) => format!("otp:{}", escape(code)),
        Some(SmartCode { kind: SmartCodeKind::PickupCode, code }) => {
            format!("pickup:{}", escape(code))
        }
    }
}

/// Human-readable surface text of each span (for failure diffs).
fn fmt_surfaces(text: &str, spans: &[DetectedEntity]) -> String {
    let units: Vec<u16> = text.encode_utf16().collect();
    spans
        .iter()
        .map(|e| {
            units
                .get(e.start_utf16 as usize..e.end_utf16 as usize)
                .map(|u| format!("«{}»", escape(&String::from_utf16_lossy(u))))
                .unwrap_or_else(|| "«<out of range>»".to_owned())
        })
        .collect::<Vec<_>>()
        .join(" ")
}

/// Span invariants every engine must uphold: in UTF-16 range, non-empty, never splitting a
/// surrogate pair, sorted and non-overlapping, non-empty action value.
fn check_span_invariants(text: &str, spans: &[DetectedEntity]) -> Result<(), String> {
    let units: Vec<u16> = text.encode_utf16().collect();
    let len = units.len() as u32;
    let mut prev_end = 0u32;
    for e in spans {
        if !(e.start_utf16 < e.end_utf16 && e.end_utf16 <= len) {
            return Err(format!("span out of range / empty: {e:?} (utf16 len {len})"));
        }
        if e.start_utf16 < prev_end {
            return Err(format!("spans overlap or are unsorted at {e:?}"));
        }
        prev_end = e.end_utf16;
        let Some(slice) = units.get(e.start_utf16 as usize..e.end_utf16 as usize) else {
            return Err(format!("span not addressable: {e:?}"));
        };
        if String::from_utf16(slice).is_err() {
            return Err(format!("span splits a surrogate pair: {e:?}"));
        }
        if e.action_value.is_empty() {
            return Err(format!("empty action value: {e:?}"));
        }
    }
    Ok(())
}

fn check_smart_invariants(code: &Option<SmartCode>) -> Result<(), String> {
    match code {
        Some(sc) if sc.code.is_empty() => Err(format!("empty smart code: {sc:?}")),
        _ => Ok(()),
    }
}

// ============================================================================
// TSV loading & running
// ============================================================================

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Mode {
    Parity,
    Fixed,
}

struct Row<'a> {
    line_no: usize,
    id: &'a str,
    mode: Mode,
    /// All columns of the line (including `id` and `mode`).
    cols: Vec<&'a str>,
}

enum Line<'a> {
    Verbatim(&'a str),
    Data(Row<'a>),
}

fn parse_tsv(name: &str, src: &'static str, ncols: usize) -> Vec<Line<'static>> {
    let mut ids = HashSet::new();
    src.lines()
        .enumerate()
        .map(|(i, line)| {
            if line.trim().is_empty() || line.starts_with('#') {
                return Line::Verbatim(line);
            }
            let mut cols: Vec<&str> = line.split('\t').collect();
            assert!(
                cols.len() == ncols || cols.len() == ncols - 1,
                "{name}:{}: expected {ncols} tab-separated columns, got {}: {line:?}",
                i + 1,
                cols.len()
            );
            cols.resize(ncols, "");
            let id = cols[0];
            assert!(ids.insert(id), "{name}:{}: duplicate case id {id:?}", i + 1);
            let mode = match cols[1] {
                "parity" => Mode::Parity,
                "fixed" => Mode::Fixed,
                m => panic!("{name}:{}: unknown mode {m:?} (parity|fixed)", i + 1),
            };
            Line::Data(Row { line_no: i + 1, id, mode, cols })
        })
        .collect()
}

#[derive(Default)]
struct Report {
    parity_total: usize,
    parity_ok: usize,
    fixed_total: usize,
    fixed_ok: usize,
    invariants: String,
    failures: String,
    pending_fixed: Vec<String>,
    regen: String,
}

impl Report {
    fn record(&mut self, row: &Row, actual: &str, expected: &str, detail: impl FnOnce() -> String) {
        let ok = actual == expected;
        match row.mode {
            Mode::Parity => {
                self.parity_total += 1;
                self.parity_ok += ok as usize;
            }
            Mode::Fixed => {
                self.fixed_total += 1;
                self.fixed_ok += ok as usize;
            }
        }
        if ok {
            return;
        }
        if row.mode == Mode::Fixed && !enforce_fixed() {
            self.pending_fixed.push(row.id.to_owned());
            return;
        }
        let _ = writeln!(
            self.failures,
            "FAIL [{:?}] {} (line {})\n{}  expected: {}\n  actual:   {}\n",
            row.mode,
            row.id,
            row.line_no,
            detail(),
            expected,
            actual
        );
    }

    fn finish(self, name: &str) {
        let regen_dir = std::env::var("BB10_CORPUS_REGEN_DIR").ok();
        self.finish_with_regen_dir(name, regen_dir.as_deref());
    }

    fn finish_with_regen_dir(self, name: &str, regen_dir: Option<&str>) {
        assert!(
            self.invariants.is_empty(),
            "\n{name}: span/code invariant violations:\n\n{}",
            self.invariants
        );
        if let Some(dir) = regen_dir {
            let path = std::path::Path::new(dir).join(name);
            std::fs::create_dir_all(dir).expect("create regen dir");
            std::fs::write(&path, &self.regen).expect("write regenerated corpus");
            eprintln!("[corpus] regenerated {}", path.display());
        }
        eprintln!(
            "[corpus] {name}: parity {}/{} ok, fixed {}/{} ok (ENFORCE_FIXED={})",
            self.parity_ok,
            self.parity_total,
            self.fixed_ok,
            self.fixed_total,
            enforce_fixed()
        );
        if !self.pending_fixed.is_empty() {
            eprintln!(
                "[corpus] {name}: {} fixed rows still pending (not enforced): {}",
                self.pending_fixed.len(),
                self.pending_fixed.join(", ")
            );
        }
        if !self.failures.is_empty() && regen_dir.is_none() {
            panic!("\n{name}: corpus mismatches:\n\n{}", self.failures);
        }
    }
}

fn regen_line(cols: &[&str], expected_idx: usize, mode: Mode, actual: &str) -> String {
    let mut out: Vec<String> = cols.iter().map(|c| (*c).to_owned()).collect();
    match mode {
        Mode::Parity => {
            out[expected_idx] = actual.to_owned();
            out[expected_idx + 1] = String::new();
        }
        Mode::Fixed => out[expected_idx + 1] = actual.to_owned(),
    }
    out.join("\t")
}

#[test]
fn corpus_detail_entities_golden() {
    let name = "detail_entities.tsv";
    let mut report = Report::default();
    for line in parse_tsv(name, DETAIL_TSV, DETAIL_COLS) {
        let row = match line {
            Line::Verbatim(l) => {
                report.regen.push_str(l);
                report.regen.push('\n');
                continue;
            }
            Line::Data(row) => row,
        };
        let input = unescape(row.cols[2]);
        let spans = scan_detail_entities(&input);
        if let Err(e) = check_span_invariants(&input, &spans) {
            let _ = writeln!(
                report.invariants,
                "INVARIANT {} (line {}): {e}\n  input: {}\n",
                row.id, row.line_no, row.cols[2]
            );
        }
        let actual = fmt_spans(&spans);
        report.regen.push_str(&regen_line(&row.cols, 3, row.mode, &actual));
        report.regen.push('\n');
        let expected = row.cols[3];
        report.record(&row, &actual, expected, || {
            format!("  input:    {}\n  surfaces: {}\n", row.cols[2], fmt_surfaces(&input, &spans))
        });
    }
    report.finish(name);
}

#[test]
fn corpus_smart_code_golden() {
    let name = "smart_code.tsv";
    let mut report = Report::default();
    for line in parse_tsv(name, SMART_TSV, SMART_COLS) {
        let row = match line {
            Line::Verbatim(l) => {
                report.regen.push_str(l);
                report.regen.push('\n');
                continue;
            }
            Line::Data(row) => row,
        };
        let title = unescape(row.cols[2]);
        let body = unescape(row.cols[3]);
        let code = extract_smart_code(&title, &body);
        if let Err(e) = check_smart_invariants(&code) {
            let _ = writeln!(report.invariants, "INVARIANT {} (line {}): {e}\n", row.id, row.line_no);
        }
        let actual = fmt_smart(&code);
        report.regen.push_str(&regen_line(&row.cols, 4, row.mode, &actual));
        report.regen.push('\n');
        let expected = row.cols[4];
        report.record(&row, &actual, expected, || {
            format!("  title:    {}\n  body:     {}\n", row.cols[2], row.cols[3])
        });
    }
    report.finish(name);
}

// ============================================================================
// No-panic: every corpus input's char-boundary prefixes & suffixes
// ============================================================================

fn run_all_apis(s: &str) -> Result<(), String> {
    let spans = scan_detail_entities(s);
    check_span_invariants(s, &spans)?;
    check_smart_invariants(&extract_smart_code("", s))?;
    check_smart_invariants(&extract_smart_code(s, ""))?;
    check_smart_invariants(&extract_smart_code(s, s))?;
    Ok(())
}

fn guarded(s: &str, failures: &mut Vec<String>) {
    let res = panic::catch_unwind(AssertUnwindSafe(|| run_all_apis(s)));
    let msg = match res {
        Ok(Ok(())) => return,
        Ok(Err(e)) => e,
        Err(p) => format!(
            "PANIC: {}",
            p.downcast_ref::<String>()
                .cloned()
                .or_else(|| p.downcast_ref::<&str>().map(|s| (*s).to_owned()))
                .unwrap_or_default()
        ),
    };
    if failures.len() < 20 {
        failures.push(format!("{msg}\n  input: {}", escape(s)));
    }
}

fn corpus_texts() -> Vec<String> {
    let mut texts = Vec::new();
    for line in parse_tsv("detail_entities.tsv", DETAIL_TSV, DETAIL_COLS) {
        if let Line::Data(row) = line {
            texts.push(unescape(row.cols[2]));
        }
    }
    for line in parse_tsv("smart_code.tsv", SMART_TSV, SMART_COLS) {
        if let Line::Data(row) = line {
            texts.push(unescape(row.cols[2]));
            texts.push(unescape(row.cols[3]));
        }
    }
    texts
}

#[test]
fn corpus_every_prefix_and_suffix_never_panics() {
    let mut failures = Vec::new();
    for text in corpus_texts() {
        for (i, _) in text.char_indices().chain(std::iter::once((text.len(), ' '))) {
            if let (Some(pre), Some(suf)) = (text.get(..i), text.get(i..)) {
                guarded(pre, &mut failures);
                guarded(suf, &mut failures);
            }
        }
    }
    assert!(failures.is_empty(), "prefix/suffix failures:\n{}", failures.join("\n"));
}

// ============================================================================
// Deterministic randomized no-panic test (xorshift64*, fixed seed)
// ============================================================================

struct XorShift64(u64);

impl XorShift64 {
    fn next(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    fn below(&mut self, n: usize) -> usize {
        (self.next() % n as u64) as usize
    }
}

const FUZZ_SEED: u64 = 0xBB10_C0DE_5EED_2026;
const FUZZ_ITERATIONS: usize = 20_000;

/// Building blocks: ASCII digits/letters, CJK cue words, full-width punctuation & digits, emoji
/// (incl. ZWJ sequences / flags), combining marks, case-mapping-length-changing letters
/// (`İ`, `ẞ`, `Ⱥ`), zero-width chars and the structural punctuation recognizers care about.
const FRAGMENTS: &[&str] = &[
    "0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "00", "01", "10", "12", "18", "59", "86",
    "138", "0013", "8000", "10086", "10000", "95555", "400", "800", "0755", "010", "2026",
    "+86", "+", "-", ":", ".", ",", "/", "(", ")", "#", "*", "?", "=", "&", "_", "%", "@", "~",
    " ", "  ", "\n", "\t", "\r\n", "\u{3000}", "\u{200b}", "\u{feff}", "\u{301}",
    "，", "。", "：", "；", "！", "？", "、", "（", "）", "【", "】", "「", "」", "《", "》",
    "－", "．", "＋", "＠", "￥", "¥", "$", "０", "１", "５", "９", "１３８",
    "元", "块", "万", "年", "月", "日", "时", "分", "秒", "点", "号", "期", "笔", "次", "个",
    "尾号", "账户", "合同尾号", "卡号", "验证码", "动态码", "校验码", "取件码", "提货码", "驿站",
    "丰巢", "致电", "拨打", "热线", "客服", "电话", "支出", "收入", "消费", "还款", "人民币",
    "上午", "下午", "分钟内有效", "退订", "回T",
    "code", "Code", "OTP", "is", "your", "pickup", "verification", "tel", "call", "ending",
    "http://", "https://", "www.", "HTTPS://", ".com", ".cn", "example", "a", "Z", "x",
    "😀", "📦", "📞", "🔑", "👨\u{200d}👩\u{200d}👧", "🇨🇳", "☎\u{fe0f}", "é", "ß", "İ", "ẞ",
    "Ⱥ", "ﬁ", "Σ", "ا", "ע", "\u{10ffff}", "\u{e000}",
];

fn random_char(rng: &mut XorShift64) -> char {
    const RANGES: &[(u32, u32)] = &[
        (0x20, 0x7e),
        (0xa0, 0x24f),
        (0x300, 0x36f),
        (0x3000, 0x303f),
        (0x4e00, 0x9fff),
        (0xff00, 0xffef),
        (0x1f300, 0x1faff),
        (0x10000, 0x10ffff),
    ];
    let (lo, hi) = RANGES[rng.below(RANGES.len())];
    let cp = lo + (rng.next() % u64::from(hi - lo + 1)) as u32;
    char::from_u32(cp).unwrap_or('\u{fffd}')
}

fn random_text(rng: &mut XorShift64) -> String {
    let pieces = rng.below(48);
    let mut s = String::new();
    for _ in 0..pieces {
        if rng.below(8) == 0 {
            s.push(random_char(rng));
        } else {
            s.push_str(FRAGMENTS[rng.below(FRAGMENTS.len())]);
        }
    }
    s
}

#[test]
fn fuzz_randomized_inputs_never_panic_and_spans_are_valid() {
    let mut rng = XorShift64(FUZZ_SEED);
    let mut failures = Vec::new();
    for _ in 0..FUZZ_ITERATIONS {
        let s = random_text(&mut rng);
        guarded(&s, &mut failures);
        let title = random_text(&mut rng);
        let res = panic::catch_unwind(AssertUnwindSafe(|| {
            check_smart_invariants(&extract_smart_code(&title, &s))
        }));
        if !matches!(res, Ok(Ok(()))) && failures.len() < 20 {
            failures.push(format!(
                "extract_smart_code failed\n  title: {}\n  body:  {}",
                escape(&title),
                escape(&s)
            ));
        }
    }
    assert!(
        failures.is_empty(),
        "randomized failures (seed {FUZZ_SEED:#x}):\n{}",
        failures.join("\n")
    );
}

#[test]
fn escape_roundtrip() {
    for s in ["", "a\\b", "x\ny\tz\r", "\u{200b}\u{feff}\u{1}", "中文😀"] {
        assert_eq!(unescape(&escape(s)), s);
    }
}

#[test]
#[should_panic(expected = "invariant violations")]
fn report_panics_on_invariant_even_with_regen_dir() {
    let report = Report {
        invariants: "INVARIANT test-001 (line 1): span out of range\n".to_owned(),
        ..Report::default()
    };
    report.finish_with_regen_dir("synthetic.tsv", Some("/tmp/bb10_never_written_on_invariant_fail"));
}
