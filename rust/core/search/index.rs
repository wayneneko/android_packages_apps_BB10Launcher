// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Multi-source in-memory search index (Apps, Contacts, BlackBerry Hub, Settings)
//! supporting Universal Search and In-Hub Search with two-pass fuzzy typo tolerance.

use std::cmp::Ordering;
use std::sync::OnceLock;

use parking_lot::RwLock;
use rustc_hash::FxHashMap;
use smallvec::SmallVec;

use crate::pinyin::{self, MatchKind, TextMatch};
use crate::search::frecency::FrecencyTable;

const SOURCE_WEIGHT_APP: f32 = 60.0;
const SOURCE_WEIGHT_CONTACT: f32 = 45.0;
const SOURCE_WEIGHT_SETTING: f32 = 30.0;
const SOURCE_WEIGHT_HUB: f32 = 20.0;

const UNIVERSAL_FUZZY_MIN_HITS: usize = 5;
const HUB_FUZZY_MIN_HITS: usize = 3;
const FUZZY_MIN_QUERY_CHARS: usize = 3;

static GLOBAL_ENGINE: OnceLock<RwLock<SearchEngine>> = OnceLock::new();

/// Returns a reference to the process-wide thread-safe `SearchEngine`.
pub fn global_engine() -> &'static RwLock<SearchEngine> {
    GLOBAL_ENGINE.get_or_init(|| RwLock::new(SearchEngine::new()))
}

/// Installed launchable application document.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppDoc {
    /// Stable component key (`component#serial`).
    pub key: String,
    /// Localized user-visible application label.
    pub label: String,
    /// Android application package name.
    pub package_name: String,
    /// Android `UserHandle` identifier / serial.
    pub user_id: i32,
}

/// System contact document.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContactDoc {
    /// Stable Android ContactsContract `LOOKUP_KEY`.
    pub lookup_key: String,
    /// ContactsContract `_ID`.
    pub contact_id: i64,
    /// Contact display name.
    pub display_name: String,
    /// Associated raw/formatted phone numbers for this contact.
    pub phones: Vec<String>,
}

/// Lightweight BlackBerry Hub message/notification document synced from `HubRepository`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HubDoc {
    /// Stable Hub item identifier.
    pub id: String,
    /// `HubCategory` enum ordinal.
    pub category_ordinal: u8,
    /// Whether the item has been marked read.
    pub is_read: bool,
    /// Whether the item is flagged as high priority.
    pub is_priority: bool,
    /// Event timestamp in epoch milliseconds.
    pub timestamp_ms: i64,
    /// Sender / conversation / notification title.
    pub title: String,
    /// Single-line preview or body text.
    pub body: String,
    /// Originating app label (e.g. `"微信"`, `"信息"`).
    pub app_name: String,
    /// Sender phone number, email, or handle if known.
    pub contact_address: String,
    /// Extracted OTP or pickup code if present.
    pub smart_code: String,
}

/// BB10 Launcher setting / shortcut entry document.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SettingDoc {
    /// Stable setting route identifier.
    pub id: String,
    /// User-visible setting title.
    pub title: String,
    /// Secondary setting description.
    pub summary: String,
    /// Space-separated search aliases / keywords.
    pub keywords: String,
}

/// Discriminator for Universal Search hit categories (`kind: u8` on the wire).
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SearchHitKind {
    /// Launchable application hit.
    App = 1,
    /// System contact hit.
    Contact = 2,
    /// BlackBerry Hub message/notification hit.
    Hub = 3,
    /// BB10 Launcher setting/shortcut hit.
    Setting = 4,
}

/// Typed Universal Search result item with UTF-16 highlight spans.
#[derive(Debug, Clone, PartialEq)]
pub struct UniversalSearchHit {
    /// Wire discriminator (`SearchHitKind as u8`).
    pub kind: u8,
    /// Source-specific item identifier (`key`, `lookup_key`, `hub.id`, or `setting.id`).
    pub id: String,
    /// Primary display title.
    pub title: String,
    /// Secondary display subtitle (package name, matched phone, body preview, or summary).
    pub subtitle: String,
    /// Auxiliary metadata (package name, phone, app name, or keywords).
    pub extra: String,
    /// Target user ID for `App` hits (`0` otherwise).
    pub user_id: i32,
    /// Target `contact_id` for `Contact` hits (`0` otherwise).
    pub contact_id: i64,
    /// Event timestamp in milliseconds for `Hub` hits (`0` otherwise).
    pub timestamp_ms: i64,
    /// `HubCategory` ordinal for `Hub` hits (`0` otherwise).
    pub category_ordinal: u8,
    /// Read state for `Hub` hits (`true` otherwise).
    pub is_read: bool,
    /// Combined match, source, recency, and frecency ranking score.
    pub score: f32,
    /// UTF-16 `[start, end)` highlight spans within `title`.
    pub title_spans: Vec<(u16, u16)>,
    /// UTF-16 `[start, end)` highlight spans within `subtitle`.
    pub subtitle_spans: Vec<(u16, u16)>,
}

/// In-Hub Search result item with UTF-16 highlight spans on `title` and `body`.
#[derive(Debug, Clone, PartialEq)]
pub struct HubSearchHit {
    /// Matched `HubDoc` identifier.
    pub id: String,
    /// Relevance score within its match tier.
    pub score: f32,
    /// UTF-16 `[start, end)` highlight spans within `HubDoc::title`.
    pub title_spans: Vec<(u16, u16)>,
    /// UTF-16 `[start, end)` highlight spans within `HubDoc::body`.
    pub body_spans: Vec<(u16, u16)>,
}

#[derive(Debug, Clone)]
struct RankedHubHit {
    tier_bucket: u8,
    timestamp_ms: i64,
    is_unread: bool,
    hit: HubSearchHit,
}

/// Multi-source in-memory search engine.
#[derive(Debug, Default)]
pub struct SearchEngine {
    apps: Vec<AppDoc>,
    app_index: FxHashMap<String, usize>,
    contacts: Vec<ContactDoc>,
    hub_docs: Vec<HubDoc>,
    hub_index: FxHashMap<String, usize>,
    settings: Vec<SettingDoc>,
    frecency: FrecencyTable,
}

impl SearchEngine {
    /// Creates an empty `SearchEngine`.
    pub fn new() -> Self {
        Self::default()
    }

    /// Clears all indexed documents and frecency state.
    pub fn clear(&mut self) {
        self.apps.clear();
        self.app_index.clear();
        self.contacts.clear();
        self.hub_docs.clear();
        self.hub_index.clear();
        self.settings.clear();
        self.frecency.clear();
    }

    /// Replaces the entire installed-app index.
    pub fn set_apps(&mut self, apps: Vec<AppDoc>) {
        self.apps = apps;
        self.rebuild_app_index();
    }

    /// Inserts or updates a single `AppDoc` by `key`.
    pub fn upsert_app(&mut self, doc: AppDoc) {
        if let Some(&idx) = self.app_index.get(&doc.key) {
            self.apps[idx] = doc;
        } else {
            let idx = self.apps.len();
            self.app_index.insert(doc.key.clone(), idx);
            self.apps.push(doc);
        }
    }

    /// Removes a single `AppDoc` by `key`.
    pub fn remove_app(&mut self, key: &str) {
        if let Some(idx) = self.app_index.remove(key) {
            self.apps.swap_remove(idx);
            if let Some(moved) = self.apps.get(idx) {
                self.app_index.insert(moved.key.clone(), idx);
            }
        }
    }

    /// Replaces the entire system-contacts index.
    pub fn set_contacts(&mut self, contacts: Vec<ContactDoc>) {
        self.contacts = contacts;
    }

    /// Replaces the entire Hub timeline index.
    pub fn set_hub_docs(&mut self, docs: Vec<HubDoc>) {
        self.hub_docs = docs;
        self.rebuild_hub_index();
    }

    /// Incrementally upserts and/or deletes Hub documents in place.
    pub fn update_hub_docs(&mut self, upserts: Vec<HubDoc>, removed_ids: &[String]) {
        if !removed_ids.is_empty() {
            for id in removed_ids {
                if let Some(idx) = self.hub_index.remove(id) {
                    self.hub_docs.swap_remove(idx);
                    if let Some(moved) = self.hub_docs.get(idx) {
                        self.hub_index.insert(moved.id.clone(), idx);
                    }
                }
            }
        }
        for doc in upserts {
            if let Some(&idx) = self.hub_index.get(&doc.id) {
                self.hub_docs[idx] = doc;
            } else {
                let idx = self.hub_docs.len();
                self.hub_index.insert(doc.id.clone(), idx);
                self.hub_docs.push(doc);
            }
        }
    }

    /// Replaces the Launcher settings index.
    pub fn set_settings(&mut self, settings: Vec<SettingDoc>) {
        self.settings = settings;
    }

    /// Bulk-loads persisted `(target_key, score, last_ms)` frecency entries.
    pub fn load_frecency<I>(&mut self, entries: I)
    where
        I: IntoIterator<Item = (String, f32, i64)>,
    {
        self.frecency.load_entries(entries);
    }

    /// Records a click/launch of `target_key` at `now_ms`, returning `(new_score, last_ms)`.
    pub fn record_frecency(&mut self, target_key: &str, now_ms: i64) -> (f32, i64) {
        self.frecency.record_use(target_key, now_ms)
    }

    /// Returns the current additive frecency boost for `target_key` at `now_ms`.
    pub fn frecency_boost(&self, target_key: &str, now_ms: i64) -> f32 {
        self.frecency.frecency_boost(target_key, now_ms)
    }

    /// Exports all stored frecency records.
    pub fn export_frecency(&self) -> Vec<(String, f32, i64)> {
        self.frecency.export_entries()
    }

    /// Returns the number of currently indexed BlackBerry Hub documents.
    pub fn hub_doc_count(&self) -> usize {
        self.hub_docs.len()
    }

    fn rebuild_app_index(&mut self) {
        self.app_index.clear();
        self.app_index.reserve(self.apps.len());
        for (idx, doc) in self.apps.iter().enumerate() {
            self.app_index.insert(doc.key.clone(), idx);
        }
    }

    fn rebuild_hub_index(&mut self) {
        self.hub_index.clear();
        self.hub_index.reserve(self.hub_docs.len());
        for (idx, doc) in self.hub_docs.iter().enumerate() {
            self.hub_index.insert(doc.id.clone(), idx);
        }
    }

    /// Executes cross-source Universal Search across Apps, Contacts, Hub, and Settings.
    ///
    /// Pass 1 runs exact/prefix/initials/substring matching (`allow_fuzzy = false`).
    /// If total hits across all categories `< 5` and normalized query length `>= 3` chars,
    /// Pass 2 runs bounded Damerau-Levenshtein typo recovery (`allow_fuzzy = true`) on unmatched items.
    pub fn search_universal(
        &self,
        query: &str,
        now_ms: i64,
        limit_per_group: usize,
    ) -> Vec<UniversalSearchHit> {
        if limit_per_group == 0 {
            return Vec::new();
        }
        let norm_query = pinyin::normalize_query(query);
        if norm_query.is_empty() {
            return Vec::new();
        }

        let mut app_hits = Vec::new();
        let mut contact_hits = Vec::new();
        let mut hub_hits = Vec::new();
        let mut setting_hits = Vec::new();

        let mut matched_apps: SmallVec<[usize; 8]> = SmallVec::new();
        let mut matched_contacts: SmallVec<[usize; 8]> = SmallVec::new();
        let mut matched_hubs: SmallVec<[usize; 8]> = SmallVec::new();
        let mut matched_settings: SmallVec<[usize; 8]> = SmallVec::new();

        // Pass 1: Non-fuzzy matching
        for (idx, app) in self.apps.iter().enumerate() {
            if let Some(hit) = self.eval_app(app, &norm_query, now_ms, false) {
                if matched_apps.len() < UNIVERSAL_FUZZY_MIN_HITS {
                    matched_apps.push(idx);
                }
                app_hits.push(hit);
            }
        }
        for (idx, contact) in self.contacts.iter().enumerate() {
            if let Some(hit) = self.eval_contact(contact, &norm_query, now_ms, false) {
                if matched_contacts.len() < UNIVERSAL_FUZZY_MIN_HITS {
                    matched_contacts.push(idx);
                }
                contact_hits.push(hit);
            }
        }
        for (idx, hub) in self.hub_docs.iter().enumerate() {
            if let Some(hit) = self.eval_hub_universal(hub, &norm_query, now_ms, false) {
                if matched_hubs.len() < UNIVERSAL_FUZZY_MIN_HITS {
                    matched_hubs.push(idx);
                }
                hub_hits.push(hit);
            }
        }
        for (idx, setting) in self.settings.iter().enumerate() {
            if let Some(hit) = self.eval_setting(setting, &norm_query, now_ms, false) {
                if matched_settings.len() < UNIVERSAL_FUZZY_MIN_HITS {
                    matched_settings.push(idx);
                }
                setting_hits.push(hit);
            }
        }

        let total_pass1 = app_hits.len() + contact_hits.len() + hub_hits.len() + setting_hits.len();
        if total_pass1 < UNIVERSAL_FUZZY_MIN_HITS
            && norm_query.chars().count() >= FUZZY_MIN_QUERY_CHARS
        {
            // Pass 2: Fuzzy matching strictly for items unmatched in Pass 1
            for (idx, app) in self.apps.iter().enumerate() {
                if matched_apps.contains(&idx) {
                    continue;
                }
                if let Some(hit) = self.eval_app(app, &norm_query, now_ms, true) {
                    app_hits.push(hit);
                }
            }
            for (idx, contact) in self.contacts.iter().enumerate() {
                if matched_contacts.contains(&idx) {
                    continue;
                }
                if let Some(hit) = self.eval_contact(contact, &norm_query, now_ms, true) {
                    contact_hits.push(hit);
                }
            }
            for (idx, hub) in self.hub_docs.iter().enumerate() {
                if matched_hubs.contains(&idx) {
                    continue;
                }
                if let Some(hit) = self.eval_hub_universal(hub, &norm_query, now_ms, true) {
                    hub_hits.push(hit);
                }
            }
            for (idx, setting) in self.settings.iter().enumerate() {
                if matched_settings.contains(&idx) {
                    continue;
                }
                if let Some(hit) = self.eval_setting(setting, &norm_query, now_ms, true) {
                    setting_hits.push(hit);
                }
            }
        }

        sort_universal_group(&mut app_hits);
        app_hits.truncate(limit_per_group);

        sort_universal_group(&mut contact_hits);
        contact_hits.truncate(limit_per_group);

        sort_universal_group(&mut hub_hits);
        hub_hits.truncate(limit_per_group);

        sort_universal_group(&mut setting_hits);
        setting_hits.truncate(limit_per_group);

        let mut combined = Vec::with_capacity(
            app_hits.len() + contact_hits.len() + hub_hits.len() + setting_hits.len(),
        );
        combined.extend(app_hits);
        combined.extend(contact_hits);
        combined.extend(hub_hits);
        combined.extend(setting_hits);
        combined
    }

    /// Executes scoped BlackBerry Hub search across `title`, `body`, `contact_address`,
    /// `app_name`, and `smart_code`.
    ///
    /// Sorts by `(match_tier_bucket DESC, timestamp_ms DESC, !is_read DESC, score DESC)`.
    pub fn search_hub(&self, query: &str, limit: usize) -> Vec<HubSearchHit> {
        if limit == 0 {
            return Vec::new();
        }
        let norm_query = pinyin::normalize_query(query);
        if norm_query.is_empty() {
            return Vec::new();
        }

        let mut ranked: Vec<RankedHubHit> = Vec::new();
        let mut matched_indices: SmallVec<[usize; 4]> = SmallVec::new();

        for (idx, doc) in self.hub_docs.iter().enumerate() {
            if let Some(hit) = Self::eval_hub_scoped(doc, &norm_query, false) {
                if matched_indices.len() < HUB_FUZZY_MIN_HITS {
                    matched_indices.push(idx);
                }
                ranked.push(hit);
            }
        }

        if ranked.len() < HUB_FUZZY_MIN_HITS && norm_query.chars().count() >= FUZZY_MIN_QUERY_CHARS
        {
            for (idx, doc) in self.hub_docs.iter().enumerate() {
                if matched_indices.contains(&idx) {
                    continue;
                }
                if let Some(hit) = Self::eval_hub_scoped_fuzzy_only(doc, &norm_query) {
                    ranked.push(hit);
                }
            }
        }

        ranked.sort_by(|a, b| {
            b.tier_bucket
                .cmp(&a.tier_bucket)
                .then_with(|| b.timestamp_ms.cmp(&a.timestamp_ms))
                .then_with(|| b.is_unread.cmp(&a.is_unread))
                .then_with(|| cmp_f32_desc(a.hit.score, b.hit.score))
                .then_with(|| a.hit.id.cmp(&b.hit.id))
        });
        ranked.truncate(limit);
        ranked.into_iter().map(|r| r.hit).collect()
    }

    fn eval_app(
        &self,
        app: &AppDoc,
        norm_query: &str,
        now_ms: i64,
        allow_fuzzy: bool,
    ) -> Option<UniversalSearchHit> {
        let label_match = if app.label.is_empty() {
            None
        } else {
            pinyin::match_text(&app.label, norm_query, allow_fuzzy)
        };
        let pkg_match = if app.package_name.is_empty() {
            None
        } else {
            pinyin::match_text(&app.package_name, norm_query, false)
        };

        let label_score = label_match.as_ref().map(canonical_match_score).unwrap_or(0.0);
        let pkg_score = pkg_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.78)
            .unwrap_or(0.0);
        let best_match = label_score.max(pkg_score);
        if best_match <= 0.0 {
            return None;
        }

        let frecency_key = format!("app:{}", app.key);
        let score = best_match + SOURCE_WEIGHT_APP + self.frecency.frecency_boost(&frecency_key, now_ms);

        Some(UniversalSearchHit {
            kind: SearchHitKind::App as u8,
            id: app.key.clone(),
            title: app.label.clone(),
            subtitle: app.package_name.clone(),
            extra: app.package_name.clone(),
            user_id: app.user_id,
            contact_id: 0,
            timestamp_ms: 0,
            category_ordinal: 0,
            is_read: true,
            score,
            title_spans: label_match.map(|m| m.utf16_spans).unwrap_or_default(),
            subtitle_spans: pkg_match.map(|m| m.utf16_spans).unwrap_or_default(),
        })
    }

    fn eval_contact(
        &self,
        contact: &ContactDoc,
        norm_query: &str,
        now_ms: i64,
        allow_fuzzy: bool,
    ) -> Option<UniversalSearchHit> {
        let name_match = if contact.display_name.is_empty() {
            None
        } else {
            pinyin::match_text(&contact.display_name, norm_query, allow_fuzzy)
        };

        let mut best_phone_idx: Option<usize> = None;
        let mut best_phone_match: Option<TextMatch> = None;
        let mut best_phone_raw_score: f32 = 0.0;

        for (idx, phone) in contact.phones.iter().enumerate() {
            if phone.is_empty() {
                continue;
            }
            let candidate = pinyin::match_phone(phone, norm_query)
                .or_else(|| pinyin::match_text(phone, norm_query, false));
            if let Some(m) = candidate {
                let s = canonical_match_score(&m);
                if s > best_phone_raw_score {
                    best_phone_raw_score = s;
                    best_phone_idx = Some(idx);
                    best_phone_match = Some(m);
                }
            }
        }

        let name_score = name_match.as_ref().map(canonical_match_score).unwrap_or(0.0);
        let phone_score = best_phone_raw_score * 0.92;
        let best_match = name_score.max(phone_score);
        if best_match <= 0.0 {
            return None;
        }

        let chosen_phone = best_phone_idx
            .and_then(|i| contact.phones.get(i))
            .or_else(|| contact.phones.first())
            .cloned()
            .unwrap_or_default();

        let frecency_key = format!("contact:{}", contact.lookup_key);
        let score =
            best_match + SOURCE_WEIGHT_CONTACT + self.frecency.frecency_boost(&frecency_key, now_ms);

        Some(UniversalSearchHit {
            kind: SearchHitKind::Contact as u8,
            id: contact.lookup_key.clone(),
            title: contact.display_name.clone(),
            subtitle: chosen_phone.clone(),
            extra: chosen_phone,
            user_id: 0,
            contact_id: contact.contact_id,
            timestamp_ms: 0,
            category_ordinal: 0,
            is_read: true,
            score,
            title_spans: name_match.map(|m| m.utf16_spans).unwrap_or_default(),
            subtitle_spans: best_phone_match.map(|m| m.utf16_spans).unwrap_or_default(),
        })
    }

    fn eval_hub_universal(
        &self,
        hub: &HubDoc,
        norm_query: &str,
        now_ms: i64,
        allow_fuzzy: bool,
    ) -> Option<UniversalSearchHit> {
        let title_match = if hub.title.is_empty() {
            None
        } else {
            pinyin::match_text(&hub.title, norm_query, allow_fuzzy)
        };
        let app_match = if hub.app_name.is_empty() {
            None
        } else {
            pinyin::match_text(&hub.app_name, norm_query, allow_fuzzy)
        };
        let body_match = if hub.body.is_empty() || allow_fuzzy {
            None
        } else {
            pinyin::match_text(&hub.body, norm_query, false)
        };
        let addr_match = if hub.contact_address.is_empty() || allow_fuzzy {
            None
        } else {
            pinyin::match_phone(&hub.contact_address, norm_query)
                .or_else(|| pinyin::match_text(&hub.contact_address, norm_query, false))
        };
        let code_match = if hub.smart_code.is_empty() || allow_fuzzy {
            None
        } else {
            pinyin::match_text(&hub.smart_code, norm_query, false)
        };

        let s_title = title_match.as_ref().map(canonical_match_score).unwrap_or(0.0);
        let s_code = code_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.98)
            .unwrap_or(0.0);
        let s_addr = addr_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.90)
            .unwrap_or(0.0);
        let s_app = app_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.85)
            .unwrap_or(0.0);
        let s_body = body_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.80)
            .unwrap_or(0.0);

        let best_match = s_title.max(s_code).max(s_addr).max(s_app).max(s_body);
        if best_match <= 0.0 {
            return None;
        }

        let unread_bonus = if !hub.is_read { 18.0 } else { 0.0 };
        let priority_bonus = if hub.is_priority { 10.0 } else { 0.0 };
        let age_ms = now_ms.saturating_sub(hub.timestamp_ms).max(0) as f32;
        let recency_bonus = 25.0 * 2.0_f32.powf(-age_ms / 86_400_000.0);

        let frecency_key = format!("hub:{}", hub.id);
        let frecency_boost = self.frecency.frecency_boost(&frecency_key, now_ms);

        let (display_title, title_spans) = if !hub.title.is_empty() {
            (
                hub.title.clone(),
                title_match.map(|m| m.utf16_spans).unwrap_or_default(),
            )
        } else {
            (
                hub.app_name.clone(),
                app_match.map(|m| m.utf16_spans).unwrap_or_default(),
            )
        };

        let score = best_match
            + SOURCE_WEIGHT_HUB
            + frecency_boost
            + unread_bonus
            + priority_bonus
            + recency_bonus;

        Some(UniversalSearchHit {
            kind: SearchHitKind::Hub as u8,
            id: hub.id.clone(),
            title: display_title,
            subtitle: hub.body.clone(),
            extra: hub.app_name.clone(),
            user_id: 0,
            contact_id: 0,
            timestamp_ms: hub.timestamp_ms,
            category_ordinal: hub.category_ordinal,
            is_read: hub.is_read,
            score,
            title_spans,
            subtitle_spans: body_match.map(|m| m.utf16_spans).unwrap_or_default(),
        })
    }

    fn eval_setting(
        &self,
        setting: &SettingDoc,
        norm_query: &str,
        now_ms: i64,
        allow_fuzzy: bool,
    ) -> Option<UniversalSearchHit> {
        let title_match = if setting.title.is_empty() {
            None
        } else {
            pinyin::match_text(&setting.title, norm_query, allow_fuzzy)
        };
        let summary_match = if setting.summary.is_empty() || allow_fuzzy {
            None
        } else {
            pinyin::match_text(&setting.summary, norm_query, false)
        };
        let kw_match = if setting.keywords.is_empty() {
            None
        } else {
            pinyin::match_text(&setting.keywords, norm_query, allow_fuzzy)
        };

        let s_title = title_match.as_ref().map(canonical_match_score).unwrap_or(0.0);
        let s_kw = kw_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.88)
            .unwrap_or(0.0);
        let s_summary = summary_match
            .as_ref()
            .map(|m| canonical_match_score(m) * 0.82)
            .unwrap_or(0.0);

        let best_match = s_title.max(s_kw).max(s_summary);
        if best_match <= 0.0 {
            return None;
        }

        let frecency_key = format!("setting:{}", setting.id);
        let score =
            best_match + SOURCE_WEIGHT_SETTING + self.frecency.frecency_boost(&frecency_key, now_ms);

        Some(UniversalSearchHit {
            kind: SearchHitKind::Setting as u8,
            id: setting.id.clone(),
            title: setting.title.clone(),
            subtitle: setting.summary.clone(),
            extra: setting.keywords.clone(),
            user_id: 0,
            contact_id: 0,
            timestamp_ms: 0,
            category_ordinal: 0,
            is_read: true,
            score,
            title_spans: title_match.map(|m| m.utf16_spans).unwrap_or_default(),
            subtitle_spans: summary_match.map(|m| m.utf16_spans).unwrap_or_default(),
        })
    }

    fn eval_hub_scoped(doc: &HubDoc, norm_query: &str, allow_fuzzy: bool) -> Option<RankedHubHit> {
        let title_match = if doc.title.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.title, norm_query, allow_fuzzy)
        };
        let body_match = if doc.body.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.body, norm_query, false)
        };
        let addr_match = if doc.contact_address.is_empty() {
            None
        } else {
            pinyin::match_phone(&doc.contact_address, norm_query)
                .or_else(|| pinyin::match_text(&doc.contact_address, norm_query, false))
        };
        let app_match = if doc.app_name.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.app_name, norm_query, allow_fuzzy)
        };
        let code_match = if doc.smart_code.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.smart_code, norm_query, false)
        };

        let mut best_bucket: u8 = 0;
        let mut best_score: f32 = 0.0;

        for m in [
            title_match.as_ref(),
            code_match.as_ref(),
            addr_match.as_ref(),
            app_match.as_ref(),
        ]
        .into_iter()
        .flatten()
        {
            let b = hub_header_tier_bucket(m.kind);
            let s = canonical_match_score(m);
            if b > best_bucket || (b == best_bucket && s > best_score) {
                best_bucket = b;
                best_score = s;
            }
        }

        if let Some(m) = body_match.as_ref() {
            let b = hub_body_tier_bucket(m.kind);
            let s = canonical_match_score(m) * 0.90;
            if b > best_bucket || (b == best_bucket && s > best_score) {
                best_bucket = b;
                best_score = s;
            }
        }

        if best_bucket == 0 {
            return None;
        }

        let bonus = (if !doc.is_read { 10.0 } else { 0.0 })
            + (if doc.is_priority { 5.0 } else { 0.0 });

        Some(RankedHubHit {
            tier_bucket: best_bucket,
            timestamp_ms: doc.timestamp_ms,
            is_unread: !doc.is_read,
            hit: HubSearchHit {
                id: doc.id.clone(),
                score: best_score + bonus,
                title_spans: title_match.map(|m| m.utf16_spans).unwrap_or_default(),
                body_spans: body_match.map(|m| m.utf16_spans).unwrap_or_default(),
            },
        })
    }

    fn eval_hub_scoped_fuzzy_only(doc: &HubDoc, norm_query: &str) -> Option<RankedHubHit> {
        let title_match = if doc.title.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.title, norm_query, true)
        };
        let app_match = if doc.app_name.is_empty() {
            None
        } else {
            pinyin::match_text(&doc.app_name, norm_query, true)
        };

        let mut best_score = 0.0_f32;
        for m in [title_match.as_ref(), app_match.as_ref()].into_iter().flatten() {
            best_score = best_score.max(canonical_match_score(m));
        }
        if best_score <= 0.0 {
            return None;
        }

        let bonus = (if !doc.is_read { 10.0 } else { 0.0 })
            + (if doc.is_priority { 5.0 } else { 0.0 });

        Some(RankedHubHit {
            tier_bucket: 1,
            timestamp_ms: doc.timestamp_ms,
            is_unread: !doc.is_read,
            hit: HubSearchHit {
                id: doc.id.clone(),
                score: best_score + bonus,
                title_spans: title_match.map(|m| m.utf16_spans).unwrap_or_default(),
                body_spans: Vec::new(),
            },
        })
    }
}

#[inline]
fn canonical_match_score(m: &TextMatch) -> f32 {
    if m.base_score.is_finite() && m.base_score > 0.0 {
        m.base_score
    } else {
        0.0
    }
}

#[inline]
fn hub_header_tier_bucket(kind: MatchKind) -> u8 {
    match kind {
        MatchKind::ExactFull => 5,
        MatchKind::PrefixRaw
        | MatchKind::PrefixPinyinFull
        | MatchKind::PrefixInitials
        | MatchKind::SyllableJump => 4,
        MatchKind::SubstringRaw | MatchKind::SubstringPinyin | MatchKind::SubstringDigits => 3,
        MatchKind::FuzzyTypo => 1,
    }
}

#[inline]
fn hub_body_tier_bucket(kind: MatchKind) -> u8 {
    match kind {
        MatchKind::ExactFull
        | MatchKind::PrefixRaw
        | MatchKind::PrefixPinyinFull
        | MatchKind::PrefixInitials
        | MatchKind::SyllableJump => 3,
        MatchKind::SubstringRaw | MatchKind::SubstringPinyin | MatchKind::SubstringDigits => 2,
        MatchKind::FuzzyTypo => 1,
    }
}

#[inline]
fn cmp_f32_desc(a: f32, b: f32) -> Ordering {
    b.partial_cmp(&a).unwrap_or(Ordering::Equal)
}

fn sort_universal_group(hits: &mut [UniversalSearchHit]) {
    hits.sort_by(|a, b| {
        cmp_f32_desc(a.score, b.score)
            .then_with(|| b.timestamp_ms.cmp(&a.timestamp_ms))
            .then_with(|| a.title.cmp(&b.title))
            .then_with(|| a.id.cmp(&b.id))
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::search::frecency::{decayed_score, HALF_LIFE_MS_I64};

    #[test]
    fn frecency_72h_monotonicity_and_wechat_over_weibo_on_w() {
        let mut engine = SearchEngine::new();
        let t0: i64 = 1_700_000_000_000;

        // Verify 72h half-life monotonicity
        let d0 = decayed_score(10.0, t0, t0);
        let d36 = decayed_score(10.0, t0, t0 + HALF_LIFE_MS_I64 / 2);
        let d72 = decayed_score(10.0, t0, t0 + HALF_LIFE_MS_I64);
        let d144 = decayed_score(10.0, t0, t0 + 2 * HALF_LIFE_MS_I64);
        assert!(d0 > d36 && d36 > d72 && d72 > d144);
        assert!((d72 - 5.0).abs() < 1e-4);

        engine.set_apps(vec![
            AppDoc {
                key: "com.sina.weibo/.SplashActivity#0".to_owned(),
                label: "微博".to_owned(),
                package_name: "com.sina.weibo".to_owned(),
                user_id: 0,
            },
            AppDoc {
                key: "com.tencent.mm/.ui.LauncherUI#0".to_owned(),
                label: "微信".to_owned(),
                package_name: "com.tencent.mm".to_owned(),
                user_id: 0,
            },
        ]);

        // Record frequent launches of WeChat ("app:" + app.key)
        for i in 0..5 {
            engine.record_frecency("app:com.tencent.mm/.ui.LauncherUI#0", t0 + i * 60_000);
        }

        let hits = engine.search_universal("w", t0 + 300_000, 5);
        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].kind, SearchHitKind::App as u8);
        assert_eq!(hits[0].title, "微信");
        assert_eq!(hits[1].title, "微博");
        assert!(hits[0].score > hits[1].score);
        assert_eq!(hits[0].title_spans, vec![(0, 1)]);
    }

    #[test]
    fn exact_match_outranks_frequent_weak_substring_match() {
        let mut engine = SearchEngine::new();
        let t0: i64 = 1_700_000_000_000;

        engine.set_apps(vec![
            AppDoc {
                key: "com.example.fastmail/.Main#0".to_owned(),
                label: "Fastmail Helper".to_owned(),
                package_name: "com.example.helper".to_owned(),
                user_id: 0,
            },
            AppDoc {
                key: "com.android.mail/.Main#0".to_owned(),
                label: "Mail".to_owned(),
                package_name: "com.android.mail".to_owned(),
                user_id: 0,
            },
        ]);

        // Give weak substring candidate ("Fastmail Helper" -> SubstringRaw) several clicks
        for i in 0..5 {
            engine.record_frecency("app:com.example.fastmail/.Main#0", t0 + i * 1000);
        }

        let hits = engine.search_universal("mail", t0 + 10_000, 5);
        assert_eq!(hits.len(), 2);
        assert_eq!(hits[0].title, "Mail");
    }

    #[test]
    fn hub_search_returns_title_and_body_spans_and_orders_newest_within_tier() {
        let mut engine = SearchEngine::new();
        engine.set_hub_docs(vec![
            HubDoc {
                id: "hub-older".to_owned(),
                category_ordinal: 2,
                is_read: false,
                is_priority: true,
                timestamp_ms: 1_000,
                title: "顺丰速运".to_owned(),
                body: "您的快件已到达菜鸟驿站，取件码 3-2-1048".to_owned(),
                app_name: "信息".to_owned(),
                contact_address: "+86 138-0013-8000".to_owned(),
                smart_code: "3-2-1048".to_owned(),
            },
            HubDoc {
                id: "hub-newer".to_owned(),
                category_ordinal: 2,
                is_read: true,
                is_priority: false,
                timestamp_ms: 2_000,
                title: "顺丰速运通知".to_owned(),
                body: "顺丰派件员正在派送您的包裹".to_owned(),
                app_name: "微信".to_owned(),
                contact_address: "".to_owned(),
                smart_code: "".to_owned(),
            },
            HubDoc {
                id: "hub-body-only".to_owned(),
                category_ordinal: 1,
                is_read: false,
                is_priority: false,
                timestamp_ms: 9_000,
                title: "张三".to_owned(),
                body: "帮我查一下顺丰单号".to_owned(),
                app_name: "微信".to_owned(),
                contact_address: "13912345678".to_owned(),
                smart_code: "".to_owned(),
            },
        ]);

        let hits = engine.search_hub("顺丰", 10);
        assert_eq!(hits.len(), 3);
        // Header prefix matches ("顺丰速运通知" @ 2000, "顺丰速运" @ 1000) rank in higher tier bucket
        // than body-only substring match ("张三" @ 9000), and newer timestamp wins within same tier!
        assert_eq!(hits[0].id, "hub-newer");
        assert_eq!(hits[0].title_spans, vec![(0, 2)]);
        assert_eq!(hits[0].body_spans, vec![(0, 2)]);

        assert_eq!(hits[1].id, "hub-older");
        assert_eq!(hits[1].title_spans, vec![(0, 2)]);
        assert!(hits[1].body_spans.is_empty());

        assert_eq!(hits[2].id, "hub-body-only");
        assert!(hits[2].title_spans.is_empty());
        assert_eq!(hits[2].body_spans, vec![(5, 7)]);

        // Also verify phone digit & smart_code matching in Hub search
        let phone_hits = engine.search_hub("00138000", 10);
        assert_eq!(phone_hits.len(), 1);
        assert_eq!(phone_hits[0].id, "hub-older");

        let code_hits = engine.search_hub("3-2-1048", 10);
        assert_eq!(code_hits.len(), 1);
        assert_eq!(code_hits[0].id, "hub-older");
    }

    #[test]
    fn universal_search_two_pass_fuzzy_and_cross_source_groups() {
        let mut engine = SearchEngine::new();
        let now_ms: i64 = 1_700_000_000_000;

        engine.set_apps(vec![AppDoc {
            key: "org.telegram.messenger/.LaunchActivity#0".to_owned(),
            label: "Telegram".to_owned(),
            package_name: "org.telegram.messenger".to_owned(),
            user_id: 0,
        }]);
        engine.set_contacts(vec![ContactDoc {
            lookup_key: "lookup-zhangsan".to_owned(),
            contact_id: 101,
            display_name: "张三".to_owned(),
            phones: vec!["+86 138-0013-8000".to_owned()],
        }]);
        engine.set_settings(vec![SettingDoc {
            id: "speed_keys".to_owned(),
            title: "Speed Keys 快捷键".to_owned(),
            summary: "绑定物理全键盘长按快捷启动".to_owned(),
            keywords: "keyboard shortcut speedkey".to_owned(),
        }]);

        // Pass 2 fuzzy typo recovery when Pass 1 hits < 5 and len >= 3 ("telegrma" -> "Telegram")
        let fuzzy_hits = engine.search_universal("telegrma", now_ms, 5);
        assert_eq!(fuzzy_hits.len(), 1);
        assert_eq!(fuzzy_hits[0].kind, SearchHitKind::App as u8);
        assert_eq!(fuzzy_hits[0].title, "Telegram");

        // Contact initials ("zs") and formatted phone digits ("00138000")
        let zs_hits = engine.search_universal("zs", now_ms, 5);
        assert_eq!(zs_hits.len(), 1);
        assert_eq!(zs_hits[0].kind, SearchHitKind::Contact as u8);
        assert_eq!(zs_hits[0].contact_id, 101);
        assert_eq!(zs_hits[0].title_spans, vec![(0, 2)]);

        let phone_hits = engine.search_universal("00138000", now_ms, 5);
        assert_eq!(phone_hits.len(), 1);
        assert_eq!(phone_hits[0].kind, SearchHitKind::Contact as u8);
        // "+86 138-0013-8000" -> "0013-8000" spans UTF-16 [8, 17)
        assert_eq!(phone_hits[0].subtitle_spans, vec![(8, 17)]);

        // Setting Pinyin initials ("kjj" -> "快捷键")
        let setting_hits = engine.search_universal("kjj", now_ms, 5);
        assert_eq!(setting_hits.len(), 1);
        assert_eq!(setting_hits[0].kind, SearchHitKind::Setting as u8);
        assert_eq!(setting_hits[0].id, "speed_keys");
    }
}
