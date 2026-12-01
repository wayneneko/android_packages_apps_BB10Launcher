// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! `.rodata` polyphonic Hanzi Pinyin table, multi-mode prefix/initials/syllable-jump matcher,
//! bounded Damerau-Levenshtein typo recovery, and UTF-16 highlight span computation.

mod matcher;
mod table;

/// Classification of how a query matched a target text or phone number.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MatchKind {
    /// Case/diacritic-insensitive full-string match.
    ExactFull,
    /// Raw prefix match at string start or token boundary.
    PrefixRaw,
    /// Full Pinyin syllable sequence prefix match.
    PrefixPinyinFull,
    /// Pinyin / multi-word initial letters prefix match.
    PrefixInitials,
    /// Mixed full-syllable + initial or retroflex (`zh`/`ch`/`sh`) jump match.
    SyllableJump,
    /// Mid-string literal substring match.
    SubstringRaw,
    /// Mid-string Pinyin match starting at a non-boundary Hanzi.
    SubstringPinyin,
    /// Contiguous digit substring match across formatted phone numbers.
    SubstringDigits,
    /// Bounded Damerau-Levenshtein distance <= 1 typo recovery match.
    FuzzyTypo,
}

/// Result of matching a normalized query against a target string, with UTF-16 highlight spans.
#[derive(Debug, Clone, PartialEq)]
pub struct TextMatch {
    /// Match tier classification.
    pub kind: MatchKind,
    /// Canonical base relevance score before source weights and frecency boosts.
    pub base_score: f32,
    /// Merged non-overlapping UTF-16 [start, end) code-unit spans in the original `text`.
    pub utf16_spans: Vec<(u16, u16)>,
}

impl Eq for TextMatch {}

pub use matcher::{match_phone, match_text, normalize_query};
