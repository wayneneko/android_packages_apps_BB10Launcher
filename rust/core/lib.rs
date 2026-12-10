// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! `bb10_core` — Pure Rust search, Pinyin, Frecency, smart-code extraction, and CJK entity engine
//! for BlackBerry 10 Launcher & Hub on Zinwa P26.

pub mod entity;
pub mod pinyin;
pub mod search;
pub mod wire;

#[cfg(test)]
#[path = "entity/corpus_tests.rs"]
mod entity_corpus_tests;

use parking_lot::RwLock;

use crate::search::{AppDoc, ContactDoc, HubDoc, SearchEngine, SettingDoc};
use crate::wire::{WireReader, WireWriter};

/// Binary wire operation codes shared between `BB10NativeCore.kt` and `libbb10_core`.
pub mod op {
    /// Health check / wire protocol version query.
    pub const PING: i32 = 0;

    /// Extracts primary OTP or parcel pickup code from `(title, body)`.
    pub const EXTRACT_SMART_CODE: i32 = 1;
    /// Scans message body for clickable URL, Email, Phone, OTP, and PickupCode UTF-16 spans.
    pub const SCAN_DETAIL_ENTITIES: i32 = 2;
    /// Extracts deduplicated 7..=10 trailing-digit phone candidates across fields.
    pub const EXTRACT_PHONE_CANDIDATES: i32 = 3;
    /// Normalizes a raw phone string to its trailing 10 ASCII digits.
    pub const NORMALIZE_PHONE: i32 = 4;
    /// Collapses whitespace, lowercases, and truncates text to `max_chars`.
    pub const COLLAPSE_SNIPPET: i32 = 5;

    /// Replaces the full installed-applications search index.
    pub const SYNC_APPS: i32 = 10;
    /// Replaces the full system-contacts search index.
    pub const SYNC_CONTACTS: i32 = 11;
    /// Replaces the full BlackBerry Hub timeline search index.
    pub const SYNC_HUB_FULL: i32 = 12;
    /// Incrementally upserts and/or deletes Hub documents by ID.
    pub const UPDATE_HUB_DOCS: i32 = 13;
    /// Replaces the Launcher settings/shortcuts search index.
    pub const SYNC_SETTINGS: i32 = 14;

    /// Bulk-loads persisted frecency entries into memory.
    pub const LOAD_FRECENCY: i32 = 20;
    /// Records an item activation at `now_ms` and returns updated `(score, last_ms)`.
    pub const RECORD_FRECENCY: i32 = 21;
    /// Exports all active frecency entries for persistence.
    pub const EXPORT_FRECENCY: i32 = 22;

    /// Executes cross-source Universal Search across Apps, Contacts, Hub, and Settings.
    pub const SEARCH_UNIVERSAL: i32 = 30;
    /// Executes scoped in-Hub search with title and body UTF-16 highlight spans.
    pub const SEARCH_HUB: i32 = 31;
}

/// Warms up global singletons on library load.
pub fn init_core() {
    let _ = search::global_engine();
}

/// Encodes a minimal `[MAGIC][VERSION][STATUS_ERR]` error response frame.
#[inline]
pub fn encode_error_frame() -> Vec<u8> {
    WireWriter::new_err_response().into_vec()
}

/// Dispatches a binary wire request against the process-wide `SearchEngine`.
///
/// Never panics on malformed or truncated payloads; returns a valid `[MAGIC][VERSION][STATUS_*]`
/// response frame in all cases.
pub fn handle_wire_call(op_code: i32, payload: &[u8]) -> Vec<u8> {
    handle_wire_call_with_engine(search::global_engine(), op_code, payload)
}

/// Dispatches a binary wire request against a specific `SearchEngine` instance.
pub fn handle_wire_call_with_engine(
    engine: &RwLock<SearchEngine>,
    op_code: i32,
    payload: &[u8],
) -> Vec<u8> {
    let mut reader = match WireReader::from_request_frame(payload) {
        Some(r) => r,
        None => {
            log::warn!("Rejected malformed wire request header for op={}", op_code);
            return encode_error_frame();
        }
    };

    let response = match op_code {
        op::PING => wire_ping(&mut reader),
        op::EXTRACT_SMART_CODE => wire_extract_smart_code(&mut reader),
        op::SCAN_DETAIL_ENTITIES => wire_scan_detail_entities(&mut reader),
        op::EXTRACT_PHONE_CANDIDATES => wire_extract_phone_candidates(&mut reader),
        op::NORMALIZE_PHONE => wire_normalize_phone(&mut reader),
        op::COLLAPSE_SNIPPET => wire_collapse_snippet(&mut reader),
        op::SYNC_APPS => wire_sync_apps(engine, &mut reader),
        op::SYNC_CONTACTS => wire_sync_contacts(engine, &mut reader),
        op::SYNC_HUB_FULL => wire_sync_hub_full(engine, &mut reader),
        op::UPDATE_HUB_DOCS => wire_update_hub_docs(engine, &mut reader),
        op::SYNC_SETTINGS => wire_sync_settings(engine, &mut reader),
        op::LOAD_FRECENCY => wire_load_frecency(engine, &mut reader),
        op::RECORD_FRECENCY => wire_record_frecency(engine, &mut reader),
        op::EXPORT_FRECENCY => wire_export_frecency(engine, &mut reader),
        op::SEARCH_UNIVERSAL => wire_search_universal(engine, &mut reader),
        op::SEARCH_HUB => wire_search_hub(engine, &mut reader),
        _ => {
            log::warn!("Unknown wire op_code={}", op_code);
            None
        }
    };

    match response {
        Some(bytes) => bytes,
        None => {
            log::warn!("Failed decoding wire payload for op={}", op_code);
            encode_error_frame()
        }
    }
}

fn wire_ping(_reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(u32::from(wire::VERSION));
    Some(w.into_vec())
}

fn wire_extract_smart_code(reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let title = reader.read_str()?;
    let body = reader.read_str()?;
    let result = entity::extract_smart_code(title, body);

    let mut w = WireWriter::new_ok_response(24);
    match result {
        Some(sc) => {
            w.write_bool(true);
            w.write_u8(sc.kind as u8);
            w.write_str(&sc.code);
        }
        None => {
            w.write_bool(false);
        }
    }
    Some(w.into_vec())
}

fn wire_scan_detail_entities(reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let text = reader.read_str()?;
    let entities = entity::scan_detail_entities(text);

    let mut w = WireWriter::new_ok_response(4 + entities.len().saturating_mul(24));
    w.write_u32(entities.len().min(u32::MAX as usize) as u32);
    for ent in entities.iter().take(u32::MAX as usize) {
        w.write_u8(ent.kind as u8);
        w.write_u32(ent.start_utf16);
        w.write_u32(ent.end_utf16);
        w.write_str(&ent.action_value);
    }
    Some(w.into_vec())
}

fn wire_extract_phone_candidates(reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let field_count = usize::from(reader.read_u16()?);
    reader.check_collection_cap(field_count, 4)?;
    let mut fields = Vec::with_capacity(field_count);
    for _ in 0..field_count {
        fields.push(reader.read_str()?);
    }

    let candidates = entity::extract_phone_candidates(&fields);
    let count = candidates.len().min(u16::MAX as usize);
    let mut w = WireWriter::new_ok_response(2 + count.saturating_mul(16));
    w.write_u16(count as u16);
    for cand in candidates.iter().take(count) {
        w.write_str(cand);
    }
    Some(w.into_vec())
}

fn wire_normalize_phone(reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let raw = reader.read_str()?;
    let norm = entity::normalize_phone_digits(raw);
    let mut w = WireWriter::new_ok_response(4 + norm.len());
    w.write_str(&norm);
    Some(w.into_vec())
}

fn wire_collapse_snippet(reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let text = reader.read_str()?;
    let max_chars = reader.read_u32()? as usize;
    let snippet = entity::collapse_whitespace_snippet(text, max_chars);
    let mut w = WireWriter::new_ok_response(4 + snippet.len());
    w.write_str(&snippet);
    Some(w.into_vec())
}

fn wire_sync_apps(engine: &RwLock<SearchEngine>, reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let count = usize::try_from(reader.read_u32()?).ok()?;
    // Each AppDoc has 3 length-prefixed strings (12B) + i32 (4B) = min 16 bytes
    reader.check_collection_cap(count, 16)?;
    let mut apps = Vec::with_capacity(count);
    for _ in 0..count {
        let key = reader.read_string()?;
        let label = reader.read_string()?;
        let package_name = reader.read_string()?;
        let user_id = reader.read_i32()?;
        apps.push(AppDoc {
            key,
            label,
            package_name,
            user_id,
        });
    }
    let synced = apps.len() as u32;
    engine.write().set_apps(apps);

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(synced);
    Some(w.into_vec())
}

fn wire_sync_contacts(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let count = usize::try_from(reader.read_u32()?).ok()?;
    // lookup_key (4B) + contact_id (8B) + display_name (4B) + phone_count (2B) = min 18 bytes
    reader.check_collection_cap(count, 18)?;
    let mut contacts = Vec::with_capacity(count);
    for _ in 0..count {
        let lookup_key = reader.read_string()?;
        let contact_id = reader.read_i64()?;
        let display_name = reader.read_string()?;
        let phone_count = usize::from(reader.read_u16()?);
        reader.check_collection_cap(phone_count, 4)?;
        let mut phones = Vec::with_capacity(phone_count);
        for _ in 0..phone_count {
            phones.push(reader.read_string()?);
        }
        contacts.push(ContactDoc {
            lookup_key,
            contact_id,
            display_name,
            phones,
        });
    }
    let synced = contacts.len() as u32;
    engine.write().set_contacts(contacts);

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(synced);
    Some(w.into_vec())
}

fn read_hub_doc(reader: &mut WireReader<'_>) -> Option<HubDoc> {
    let id = reader.read_string()?;
    let category_ordinal = reader.read_u8()?;
    let is_read = reader.read_bool()?;
    let is_priority = reader.read_bool()?;
    let timestamp_ms = reader.read_i64()?;
    let title = reader.read_string()?;
    let body = reader.read_string()?;
    let app_name = reader.read_string()?;
    let contact_address = reader.read_string()?;
    let smart_code = reader.read_string()?;
    Some(HubDoc {
        id,
        category_ordinal,
        is_read,
        is_priority,
        timestamp_ms,
        title,
        body,
        app_name,
        contact_address,
        smart_code,
    })
}

fn wire_sync_hub_full(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let count = usize::try_from(reader.read_u32()?).ok()?;
    // 6 strings (24B) + u8 + 2 bool + i64 (8B) = min 35 bytes per HubDoc
    reader.check_collection_cap(count, 35)?;
    let mut docs = Vec::with_capacity(count);
    for _ in 0..count {
        docs.push(read_hub_doc(reader)?);
    }
    let synced = docs.len() as u32;
    engine.write().set_hub_docs(docs);

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(synced);
    Some(w.into_vec())
}

fn wire_update_hub_docs(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let upsert_count = usize::try_from(reader.read_u32()?).ok()?;
    reader.check_collection_cap(upsert_count, 35)?;
    let mut upserts = Vec::with_capacity(upsert_count);
    for _ in 0..upsert_count {
        upserts.push(read_hub_doc(reader)?);
    }

    let remove_count = usize::try_from(reader.read_u32()?).ok()?;
    reader.check_collection_cap(remove_count, 4)?;
    let mut removed_ids = Vec::with_capacity(remove_count);
    for _ in 0..remove_count {
        removed_ids.push(reader.read_string()?);
    }

    let total = {
        let mut guard = engine.write();
        guard.update_hub_docs(upserts, &removed_ids);
        guard.hub_doc_count() as u32
    };

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(total);
    Some(w.into_vec())
}

fn wire_sync_settings(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let count = usize::try_from(reader.read_u32()?).ok()?;
    // 4 strings = min 16 bytes
    reader.check_collection_cap(count, 16)?;
    let mut settings = Vec::with_capacity(count);
    for _ in 0..count {
        let id = reader.read_string()?;
        let title = reader.read_string()?;
        let summary = reader.read_string()?;
        let keywords = reader.read_string()?;
        settings.push(SettingDoc {
            id,
            title,
            summary,
            keywords,
        });
    }
    let synced = settings.len() as u32;
    engine.write().set_settings(settings);

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(synced);
    Some(w.into_vec())
}

fn wire_load_frecency(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let count = usize::try_from(reader.read_u32()?).ok()?;
    // target_key (4B) + f32 (4B) + i64 (8B) = min 16 bytes
    reader.check_collection_cap(count, 16)?;
    let mut entries = Vec::with_capacity(count);
    for _ in 0..count {
        let key = reader.read_string()?;
        let score = reader.read_f32()?;
        let last_ms = reader.read_i64()?;
        entries.push((key, score, last_ms));
    }
    let loaded = entries.len() as u32;
    engine.write().load_frecency(entries);

    let mut w = WireWriter::new_ok_response(4);
    w.write_u32(loaded);
    Some(w.into_vec())
}

fn wire_record_frecency(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let target_key = reader.read_str()?;
    let now_ms = reader.read_i64()?;
    let (new_score, last_ms) = engine.write().record_frecency(target_key, now_ms);

    let mut w = WireWriter::new_ok_response(12);
    w.write_f32(new_score);
    w.write_i64(last_ms);
    Some(w.into_vec())
}

fn wire_export_frecency(
    engine: &RwLock<SearchEngine>,
    _reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let entries = engine.read().export_frecency();
    let count = entries.len().min(u32::MAX as usize);
    let mut w = WireWriter::new_ok_response(4 + count.saturating_mul(32));
    w.write_u32(count as u32);
    for (key, score, last_ms) in entries.into_iter().take(count) {
        w.write_str(&key);
        w.write_f32(score);
        w.write_i64(last_ms);
    }
    Some(w.into_vec())
}

fn wire_search_universal(
    engine: &RwLock<SearchEngine>,
    reader: &mut WireReader<'_>,
) -> Option<Vec<u8>> {
    let query = reader.read_str()?;
    let now_ms = reader.read_i64()?;
    let limit_per_group = usize::from(reader.read_u16()?);

    let hits = engine
        .read()
        .search_universal(query, now_ms, limit_per_group);

    let count = hits.len().min(u32::MAX as usize);
    let mut w = WireWriter::new_ok_response(4 + count.saturating_mul(80));
    w.write_u32(count as u32);
    for hit in hits.iter().take(count) {
        w.write_u8(hit.kind);
        w.write_str(&hit.id);
        w.write_str(&hit.title);
        w.write_str(&hit.subtitle);
        w.write_str(&hit.extra);
        w.write_i32(hit.user_id);
        w.write_i64(hit.contact_id);
        w.write_i64(hit.timestamp_ms);
        w.write_u8(hit.category_ordinal);
        w.write_bool(hit.is_read);
        w.write_f32(hit.score);
        w.write_spans(&hit.title_spans);
        w.write_spans(&hit.subtitle_spans);
    }
    Some(w.into_vec())
}

fn wire_search_hub(engine: &RwLock<SearchEngine>, reader: &mut WireReader<'_>) -> Option<Vec<u8>> {
    let query = reader.read_str()?;
    let limit = usize::from(reader.read_u16()?);

    let hits = engine.read().search_hub(query, limit);
    let count = hits.len().min(u32::MAX as usize);
    let mut w = WireWriter::new_ok_response(4 + count.saturating_mul(28));
    w.write_u32(count as u32);
    for hit in hits.iter().take(count) {
        w.write_str(&hit.id);
        w.write_f32(hit.score);
        w.write_spans(&hit.title_spans);
        w.write_spans(&hit.body_spans);
    }
    Some(w.into_vec())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::wire::{STATUS_ERR, STATUS_OK};

    #[test]
    fn wire_dispatch_search_and_frecency_roundtrip() {
        let engine = RwLock::new(SearchEngine::new());

        // 1. Sync apps via wire
        let mut req = WireWriter::new_request(64);
        req.write_u32(1);
        req.write_str("com.tencent.mm/.ui.LauncherUI#0");
        req.write_str("微信");
        req.write_str("com.tencent.mm");
        req.write_i32(0);
        let resp = handle_wire_call_with_engine(&engine, op::SYNC_APPS, req.as_slice());
        let (status, mut r) = WireReader::from_response_frame(&resp).unwrap();
        assert_eq!(status, STATUS_OK);
        assert_eq!(r.read_u32(), Some(1));

        // 2. Record frecency via wire
        let mut freq_req = WireWriter::new_request(48);
        freq_req.write_str("app:com.tencent.mm/.ui.LauncherUI#0");
        freq_req.write_i64(1_700_000_000_000);
        let freq_resp =
            handle_wire_call_with_engine(&engine, op::RECORD_FRECENCY, freq_req.as_slice());
        let (status, mut fr) = WireReader::from_response_frame(&freq_resp).unwrap();
        assert_eq!(status, STATUS_OK);
        assert!((fr.read_f32().unwrap() - 1.0).abs() < 1e-5);
        assert_eq!(fr.read_i64(), Some(1_700_000_000_000));

        // 3. Universal search via wire
        let mut sreq = WireWriter::new_request(32);
        sreq.write_str("wx");
        sreq.write_i64(1_700_000_001_000);
        sreq.write_u16(5);
        let sresp = handle_wire_call_with_engine(&engine, op::SEARCH_UNIVERSAL, sreq.as_slice());
        let (status, mut sr) = WireReader::from_response_frame(&sresp).unwrap();
        assert_eq!(status, STATUS_OK);
        assert_eq!(sr.read_u32(), Some(1));
        assert_eq!(sr.read_u8(), Some(search::SearchHitKind::App as u8));
        assert_eq!(sr.read_str(), Some("com.tencent.mm/.ui.LauncherUI#0"));
        assert_eq!(sr.read_str(), Some("微信"));

        // 4. Malformed frame returns STATUS_ERR cleanly
        let bad = handle_wire_call_with_engine(&engine, op::SEARCH_UNIVERSAL, &[0x00, 0x01]);
        let (bad_status, _) = WireReader::from_response_frame(&bad).unwrap();
        assert_eq!(bad_status, STATUS_ERR);
    }

    /// Regression for the Hub SMS-open SIGABRT: exercises the exact wire ops used by
    /// `BB10NativeCore.scanDetailEntities` / `extractSmartCode` with the crashing bank SMS bodies.
    #[test]
    fn wire_scan_detail_entities_and_smart_code_cjk_bank_sms_never_panic() {
        let engine = RwLock::new(SearchEngine::new());
        let bodies = [
            "【广发银行】您的E秒贷(合同尾号1843)于12月10日01时10分还款3638.35元,还款账户尾号0618,本期贷款还款成功。",
            "【招商银行】您账户5055于12月09日18:17在支付宝-上海拉扎斯信息科技有限公司快捷支付扣款人民币25.00元",
            "+86时 400时 800元 (0时) 致电075时 😀01😀",
        ];
        for body in bodies {
            let mut req = WireWriter::new_request(body.len() + 8);
            req.write_str(body);
            let resp = handle_wire_call_with_engine(&engine, op::SCAN_DETAIL_ENTITIES, req.as_slice());
            let (status, mut r) = WireReader::from_response_frame(&resp).unwrap();
            assert_eq!(status, STATUS_OK);
            assert!(r.read_u32().is_some());

            let mut sreq = WireWriter::new_request(body.len() + 8);
            sreq.write_str("");
            sreq.write_str(body);
            let sresp = handle_wire_call_with_engine(&engine, op::EXTRACT_SMART_CODE, sreq.as_slice());
            let (sstatus, _) = WireReader::from_response_frame(&sresp).unwrap();
            assert_eq!(sstatus, STATUS_OK);
        }
    }
}
