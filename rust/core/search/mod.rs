// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Unified Pinyin, fuzzy typo-tolerant, and 72h Frecency search module.

pub mod frecency;
pub mod index;

pub use frecency::{decayed_score, FrecencyEntry, FrecencyTable, HALF_LIFE_MS, HALF_LIFE_MS_I64, W_FRECENCY};
pub use index::{
    global_engine, AppDoc, ContactDoc, HubDoc, HubSearchHit, SearchEngine, SearchHitKind,
    SettingDoc, UniversalSearchHit,
};
