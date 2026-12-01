// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! 72-hour exponential half-life Frecency (frequency + recency) scorer.

use rustc_hash::FxHashMap;

/// 72-hour half-life in milliseconds (`72 * 3600 * 1000 = 259_200_000`).
pub const HALF_LIFE_MS_I64: i64 = 72 * 3600 * 1000;

/// 72-hour half-life in milliseconds as `f32`.
pub const HALF_LIFE_MS: f32 = 259_200_000.0;

/// Log-frecency boost multiplier (`W_FRECENCY * ln(1 + decayed)`).
///
/// Chosen so a frequently used app easily outranks unused apps sharing the same initial
/// (e.g., `w` -> `微信` vs `微博`), while an exact full match still outranks a weak substring hit.
pub const W_FRECENCY: f32 = 140.0;

/// Minimum decayed score retained when pruning stale entries.
const MIN_RETAINED_SCORE: f32 = 1e-4;

/// Computes exponentially decayed frecency score with a 72-hour half-life:
/// `score * 2^(-max(0, now_ms - last_ms) / HALF_LIFE_MS)`.
#[inline]
pub fn decayed_score(score: f32, last_ms: i64, now_ms: i64) -> f32 {
    if !score.is_finite() || score <= 0.0 {
        return 0.0;
    }
    let elapsed_ms = now_ms.saturating_sub(last_ms).max(0) as f32;
    score * 2.0_f32.powf(-elapsed_ms / HALF_LIFE_MS)
}

/// Stored frecency state for a single target key (`"app:..."`, `"contact:..."`, etc.).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FrecencyEntry {
    /// Accumulated exponentially-decayed frecency score at `last_ms`.
    pub score: f32,
    /// Epoch timestamp in milliseconds of the last recorded activation.
    pub last_ms: i64,
}

/// In-memory Frecency lookup table backed by `FxHashMap`.
#[derive(Debug, Clone, Default)]
pub struct FrecencyTable {
    entries: FxHashMap<String, FrecencyEntry>,
}

impl FrecencyTable {
    /// Creates an empty `FrecencyTable`.
    #[inline]
    pub fn new() -> Self {
        Self {
            entries: FxHashMap::default(),
        }
    }

    /// Removes all stored frecency entries.
    #[inline]
    pub fn clear(&mut self) {
        self.entries.clear();
    }

    /// Returns the number of tracked frecency keys.
    #[inline]
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    /// Returns `true` if no frecency entries are stored.
    #[inline]
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    /// Replaces the entire table from persisted `(target_key, score, last_ms)` tuples.
    pub fn load_entries<I>(&mut self, iter: I)
    where
        I: IntoIterator<Item = (String, f32, i64)>,
    {
        self.entries.clear();
        for (key, score, last_ms) in iter {
            if !key.is_empty() && score.is_finite() && score > MIN_RETAINED_SCORE {
                self.entries.insert(key, FrecencyEntry { score, last_ms });
            }
        }
    }

    /// Returns the decayed raw frecency value for `target_key` at `now_ms`.
    #[inline]
    pub fn decayed_for(&self, target_key: &str, now_ms: i64) -> f32 {
        match self.entries.get(target_key) {
            Some(entry) => decayed_score(entry.score, entry.last_ms, now_ms),
            None => 0.0,
        }
    }

    /// Records an activation of `target_key` at `now_ms`:
    /// `new_score = decayed + 1.0`, `last_ms = now_ms`.
    pub fn record_use(&mut self, target_key: &str, now_ms: i64) -> (f32, i64) {
        if target_key.is_empty() {
            return (0.0, now_ms);
        }
        let decayed = self.decayed_for(target_key, now_ms);
        let new_score = decayed + 1.0;
        if let Some(existing) = self.entries.get_mut(target_key) {
            existing.score = new_score;
            existing.last_ms = now_ms;
        } else {
            self.entries.insert(
                target_key.to_owned(),
                FrecencyEntry {
                    score: new_score,
                    last_ms: now_ms,
                },
            );
        }
        (new_score, now_ms)
    }

    /// Computes additive ranking boost `W_FRECENCY * ln(1 + decayed)` for `target_key`.
    #[inline]
    pub fn frecency_boost(&self, target_key: &str, now_ms: i64) -> f32 {
        let decayed = self.decayed_for(target_key, now_ms);
        if decayed <= 0.0 {
            0.0
        } else {
            W_FRECENCY * (1.0_f32 + decayed).ln()
        }
    }

    /// Exports all stored `(target_key, score, last_ms)` records.
    pub fn export_entries(&self) -> Vec<(String, f32, i64)> {
        let mut out = Vec::with_capacity(self.entries.len());
        for (key, entry) in &self.entries {
            if entry.score.is_finite() && entry.score > MIN_RETAINED_SCORE {
                out.push((key.clone(), entry.score, entry.last_ms));
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn half_life_72h_decay_monotonicity() {
        let t0: i64 = 1_700_000_000_000;
        let s0 = 8.0_f32;

        // Clock skew (now < last) clamps elapsed to 0
        assert!((decayed_score(s0, t0, t0 - 60_000) - 8.0).abs() < 1e-5);
        assert!((decayed_score(s0, t0, t0) - 8.0).abs() < 1e-5);

        let s_24h = decayed_score(s0, t0, t0 + 24 * 3600 * 1000);
        let s_72h = decayed_score(s0, t0, t0 + HALF_LIFE_MS_I64);
        let s_144h = decayed_score(s0, t0, t0 + 2 * HALF_LIFE_MS_I64);
        let s_30d = decayed_score(s0, t0, t0 + 30 * 24 * 3600 * 1000);

        assert!(s0 > s_24h);
        assert!(s_24h > s_72h);
        assert!((s_72h - 4.0).abs() < 1e-4, "expected 4.0 at 72h, got {s_72h}");
        assert!((s_144h - 2.0).abs() < 1e-4, "expected 2.0 at 144h, got {s_144h}");
        assert!(s_144h > s_30d);
        assert!(s_30d > 0.0);
    }

    #[test]
    fn record_use_accumulates_and_boosts_monotonically() {
        let mut table = FrecencyTable::new();
        let t0: i64 = 1_700_000_000_000;
        let key = "app:com.tencent.mm/.ui.LauncherUI#0";

        assert_eq!(table.frecency_boost(key, t0), 0.0);

        let (score1, _) = table.record_use(key, t0);
        assert!((score1 - 1.0).abs() < 1e-5);
        let boost1 = table.frecency_boost(key, t0);
        assert!(boost1 > 90.0 && boost1 < 100.0);

        // After 72 hours, score decays from 1.0 to 0.5, then +1.0 = 1.5
        let t1 = t0 + HALF_LIFE_MS_I64;
        let boost_before_second_click = table.frecency_boost(key, t1);
        assert!(boost_before_second_click < boost1);

        let (score2, last2) = table.record_use(key, t1);
        assert_eq!(last2, t1);
        assert!((score2 - 1.5).abs() < 1e-4);
        let boost2 = table.frecency_boost(key, t1);
        assert!(boost2 > boost1);
    }
}
