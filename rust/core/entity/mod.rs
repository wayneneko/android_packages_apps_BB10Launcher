// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0

//! Offline Smart Code (OTP & Parcel Pickup Code) extraction, CJK-aware UTF-16 detail entity
//! span scanning, and fast phone/snippet normalization for BlackBerry Hub (`bb10_core::entity`).
//!
//! Architecture: [`tokenizer`] splits text once into char-boundary-safe tokens; recognizers (URL,
//! email, phone, smart code, plus the internal amount / date-time / account-reference suppressors)
//! push scored [`arbiter::Candidate`]s; [`arbiter`] resolves overlaps and only winning link kinds
//! are emitted.
//!
//! Raw `&str[a..b]` slicing and unchecked indexing are forbidden in this module: on device the
//! library runs with `panic = abort`, so a single bad offset kills the launcher. Use `str::get`,
//! `slice::get` and the token helpers instead.
#![deny(clippy::string_slice, clippy::indexing_slicing)]

pub(crate) mod account_ref;
pub(crate) mod amount;
pub mod arbiter;
pub(crate) mod datetime;
pub mod detail_spans;
pub mod phone_norm;
pub mod smart_code;
pub mod tokenizer;

/// Discriminator for actionable codes extracted from notifications or SMS messages.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SmartCodeKind {
    /// One-time verification / authentication code.
    Otp = 1,
    /// Express parcel locker or station pickup code.
    PickupCode = 2,
}

/// Structured smart code extracted from a notification or SMS `(title, body)`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SmartCode {
    /// Semantic kind of the extracted code (`Otp` vs `PickupCode`).
    pub kind: SmartCodeKind,
    /// Exact copyable code token (e.g. `"9527"`, `"3-2-1048"`, `"A05-2319"`).
    pub code: String,
}

/// Category of clickable entity span detected inside a message detail body.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EntityKind {
    /// HTTP/HTTPS or `www.` web link.
    Url = 1,
    /// Email address (`mailto:`).
    Email = 2,
    /// Validated callable phone / service number (`tel:`).
    Phone = 3,
    /// One-time verification code span.
    OtpCode = 4,
    /// Express parcel pickup code span.
    PickupCode = 5,
}

/// Non-overlapping clickable entity span with UTF-16 code-unit offsets.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DetectedEntity {
    /// Entity classification.
    pub kind: EntityKind,
    /// Inclusive UTF-16 start offset in the scanned string.
    pub start_utf16: u32,
    /// Exclusive UTF-16 end offset in the scanned string.
    pub end_utf16: u32,
    /// Normalized action target (full URL with scheme, dialable digits, email, or code).
    pub action_value: String,
}

/// Extracts the primary OTP verification code or parcel pickup code from `(title, body)`.
pub fn extract_smart_code(title: &str, body: &str) -> Option<SmartCode> {
    smart_code::extract_smart_code(title, body)
}

/// Scans `text` for non-overlapping clickable entities with UTF-16 offsets.
pub fn scan_detail_entities(text: &str) -> Vec<DetectedEntity> {
    detail_spans::scan_detail_entities(text)
}

/// Extracts up to the trailing 10 ASCII digits from `raw`.
pub fn normalize_phone_digits(raw: &str) -> String {
    phone_norm::normalize_phone_digits(raw)
}

/// Extracts deduplicated 7..=10 trailing-digit phone candidates across `fields`.
pub fn extract_phone_candidates(fields: &[&str]) -> Vec<String> {
    phone_norm::extract_phone_candidates(fields)
}

/// Collapses contiguous whitespace to `' '`, lowercases, and truncates to `max_chars` chars.
pub fn collapse_whitespace_snippet(text: &str, max_chars: usize) -> String {
    phone_norm::collapse_whitespace_snippet(text, max_chars)
}

#[cfg(test)]
#[allow(clippy::indexing_slicing)] // Tests index fixed, known-length results; a panic is a test failure.
mod tests {
    use super::*;

    fn slice_utf16(text: &str, start_utf16: u32, end_utf16: u32) -> String {
        let units: Vec<u16> = text.encode_utf16().collect();
        let span = units
            .get(start_utf16 as usize..end_utf16 as usize)
            .expect("entity span within text");
        String::from_utf16(span).expect("valid UTF-16 entity slice")
    }

    // ========================================================================
    // 1. Parcel Pickup Code Extraction Tests (Cainiao, HiveBox, Tuxi, SF, JD...)
    // ========================================================================

    #[test]
    fn pickup_cainiao_hyphenated_three_part() {
        let sms = "【菜鸟驿站】您的极兔包裹(尾号8912)已到阳光花园3栋驿站(距您300米)，请于21:00前凭取件码3-2-1048取件，驿站电话13800138000";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "3-2-1048".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_cainiao_multi_digit_shelf_without_explicit_label() {
        let sms = "您的包裹已到站，请凭 12-4-8821 到店领取，24小时自助营业，详询0755-88886666";
        assert_eq!(
            extract_smart_code("菜鸟驿站", sms),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "12-4-8821".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_hivebox_alpha_shelf_two_part() {
        let sms = "【丰巢】您的顺丰快递已存入丰巢智能柜，取件码：A05-2319，超过24小时可能产生滞留费";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "A05-2319".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_mama_station_bracketed_code() {
        let sms = "【妈妈驿站】请凭取件码【B2-6018】前往小区北门妈妈驿站取包裹，距您500m";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "B2-6018".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_alpha_three_part_and_two_part_digits() {
        assert_eq!(
            extract_smart_code(
                "兔喜生活",
                "【兔喜快递超市】您的快件已到店，取货码 A-12-305，请于18:30前领取"
            ),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "A-12-305".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code(
                "",
                "【快宝驿站】包裹已入库，凭取件编号 88-2910 到快宝驿站领取"
            ),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "88-2910".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_pure_digits_and_alphanumeric_near_label() {
        assert_eq!(
            extract_smart_code(
                "",
                "【丰巢】请凭取件码882910至阳光花园3号丰巢快递柜取件"
            ),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "882910".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code(
                "",
                "【京东快递】您的京东包裹已放入自提柜，提货码 A82910，请及时提取"
            ),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "A82910".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code("Locker", "Your parcel is ready. Pickup code: 60492811."),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "60492811".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_rejects_in_transit_courier_sms_with_no_pickup_code() {
        let sms = "【顺丰速运】您的快件SF1234567890123尾号8912于2026-11-25正在派送，派件员张师傅13800138000，客服95338";
        assert_eq!(extract_smart_code("", sms), None);
    }

    // ========================================================================
    // 2. OTP Extraction & Bank Context Disambiguation Tests
    // ========================================================================

    #[test]
    fn otp_cmb_bank_tail_and_amount_disambiguation() {
        let sms = "【招商银行】您尾号6789卡消费1200元，动态码9527，切勿泄露";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "9527".to_owned(),
            })
        );
    }

    #[test]
    fn otp_bank_usd_rmb_tail_after_otp() {
        let sms = "【工商银行】验证码839201，用于您尾号0419信用卡支出RMB 3580.00元（2026年11月25日 16:45）。详询95588";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "839201".to_owned(),
            })
        );
    }

    #[test]
    fn otp_carrier_app_login_not_confused_with_pickup() {
        let sms = "【顺丰速运】您的登录验证码为 482910，5分钟内有效，切勿泄露给他人";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "482910".to_owned(),
            })
        );
    }

    #[test]
    fn otp_google_prefix_and_alphanumeric_adjacent_label() {
        assert_eq!(
            extract_smart_code(
                "Google",
                "G-482910 is your Google verification code. Do not share it."
            ),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "G-482910".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code("", "【某游戏】您的安全验证码：A8F92K，请在10分钟内完成绑定"),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "A8F92K".to_owned(),
            })
        );
    }

    #[test]
    fn otp_compound_noun_account_or_order_confirmation_code() {
        assert_eq!(
            extract_smart_code("", "【阿里云】账号登录验证码：619042，切勿向他人提供"),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "619042".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code("", "【美团】您的订单确认码 7391，到店出示即可核销"),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "7391".to_owned(),
            })
        );
    }

    #[test]
    fn otp_year_rejection_unless_immediately_after_keyword() {
        // Year 2026 in copyright/date rejected; real OTP 583920 selected
        assert_eq!(
            extract_smart_code(
                "",
                "© 2026 Example Inc. On 2026-11-25 at 12:30, your passcode is 583920."
            ),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "583920".to_owned(),
            })
        );
        // Year-range number 2026 explicitly labeled by `验证码：` within 4 chars IS allowed!
        assert_eq!(
            extract_smart_code("", "【测试服务】验证码：2026，5分钟内有效"),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "2026".to_owned(),
            })
        );
    }

    #[test]
    fn otp_english_word_boundary_and_anti_fraud_sender_guard() {
        // `barcode` / `zipcode` / `http` must NOT trigger `otp` or `code`
        assert_eq!(
            extract_smart_code("Scanner", "Scanned barcode 849201 at http://example.com/123456"),
            None
        );
        assert_eq!(
            extract_smart_code("Shipping", "Destination zip code 94043, error code 5002"),
            None
        );
        // Anti-fraud warning from bank short number `95555` with no code in body must NOT return `95555`
        assert_eq!(
            extract_smart_code("95555", "尊敬的客户，银行工作人员绝不会索要您的短信验证码，谨防诈骗！"),
            None
        );
    }

    // ========================================================================
    // 3. Detail Span Scanner Tests (CJK URLs, Emails, Phones, Emoji UTF-16)
    // ========================================================================

    #[test]
    fn detail_spans_url_stops_before_chinese_and_fullwidth_punct() {
        let text = "请打开https://example.com/a?b=1，请点击（备用：www.test.org/path(1)）。";
        let spans = scan_detail_entities(text);
        assert_eq!(spans.len(), 2);

        assert_eq!(spans[0].kind, EntityKind::Url);
        assert_eq!(spans[0].action_value, "https://example.com/a?b=1");
        assert_eq!(
            slice_utf16(text, spans[0].start_utf16, spans[0].end_utf16),
            "https://example.com/a?b=1"
        );

        assert_eq!(spans[1].kind, EntityKind::Url);
        assert_eq!(spans[1].action_value, "https://www.test.org/path(1)");
        assert_eq!(
            slice_utf16(text, spans[1].start_utf16, spans[1].end_utf16),
            "www.test.org/path(1)"
        );
    }

    #[test]
    fn detail_spans_url_strips_unbalanced_ascii_parens_and_periods() {
        let text = "Check (https://en.wikipedia.org/wiki/Rust_(programming_language)), or mail dev.team+p26@zinwa.org.";
        let spans = scan_detail_entities(text);
        assert_eq!(spans.len(), 2);

        assert_eq!(spans[0].kind, EntityKind::Url);
        assert_eq!(
            spans[0].action_value,
            "https://en.wikipedia.org/wiki/Rust_(programming_language)"
        );
        assert_eq!(
            slice_utf16(text, spans[0].start_utf16, spans[0].end_utf16),
            "https://en.wikipedia.org/wiki/Rust_(programming_language)"
        );

        assert_eq!(spans[1].kind, EntityKind::Email);
        assert_eq!(spans[1].action_value, "dev.team+p26@zinwa.org");
        assert_eq!(
            slice_utf16(text, spans[1].start_utf16, spans[1].end_utf16),
            "dev.team+p26@zinwa.org"
        );
    }

    #[test]
    fn detail_spans_rejects_order_numbers_dates_tail_and_keeps_valid_phones() {
        let text = "订单号202611250001928374于2026-11-25发货，尾号6789消费1200.50元，取件码3-2-1048，快递员+86 138-0013-8000，固话0755-88886666，客服400-800-8888或95533。";
        let spans = scan_detail_entities(text);

        let summary: Vec<(EntityKind, &str, String)> = spans
            .iter()
            .map(|e| {
                (
                    e.kind,
                    e.action_value.as_str(),
                    slice_utf16(text, e.start_utf16, e.end_utf16),
                )
            })
            .collect();

        assert_eq!(
            summary,
            vec![
                (EntityKind::PickupCode, "3-2-1048", "3-2-1048".to_owned()),
                (EntityKind::Phone, "+8613800138000", "+86 138-0013-8000".to_owned()),
                (EntityKind::Phone, "075588886666", "0755-88886666".to_owned()),
                (EntityKind::Phone, "4008008888", "400-800-8888".to_owned()),
                (EntityKind::Phone, "95533", "95533".to_owned()),
            ]
        );
    }

    #[test]
    fn detail_spans_emoji_surrogate_pair_utf16_offsets_and_overlap_priority() {
        // Each supplementary emoji (`📦`, `🔑`, `📞`) takes 4 UTF-8 bytes and 2 UTF-16 code units!
        let text = "📦顺丰通知🔑您的验证码是95533，详情https://sf-express.com/t?tel=13800138000📞致电10086或+852 9123 4567";
        let spans = scan_detail_entities(text);

        assert_eq!(spans.len(), 4);

        // `95533` is both a bank short code and the OTP here -> `OtpCode` wins over `Phone`!
        assert_eq!(spans[0].kind, EntityKind::OtpCode);
        assert_eq!(spans[0].action_value, "95533");
        assert_eq!(slice_utf16(text, spans[0].start_utf16, spans[0].end_utf16), "95533");

        // `13800138000` inside URL query -> `Url` wins over `Phone`, stops right before `📞`!
        assert_eq!(spans[1].kind, EntityKind::Url);
        assert_eq!(spans[1].action_value, "https://sf-express.com/t?tel=13800138000");
        assert_eq!(
            slice_utf16(text, spans[1].start_utf16, spans[1].end_utf16),
            "https://sf-express.com/t?tel=13800138000"
        );

        assert_eq!(spans[2].kind, EntityKind::Phone);
        assert_eq!(spans[2].action_value, "10086");
        assert_eq!(slice_utf16(text, spans[2].start_utf16, spans[2].end_utf16), "10086");

        assert_eq!(spans[3].kind, EntityKind::Phone);
        assert_eq!(spans[3].action_value, "+85291234567");
        assert_eq!(
            slice_utf16(text, spans[3].start_utf16, spans[3].end_utf16),
            "+852 9123 4567"
        );
    }

    // ========================================================================
    // 4. Phone Normalization, Candidate Extraction & Snippet Collapse Tests
    // ========================================================================

    #[test]
    fn phone_norm_and_candidates_match_hub_deduplicator() {
        assert_eq!(normalize_phone_digits("+86 138-0013-8000"), "3800138000");
        assert_eq!(normalize_phone_digits("95533"), "95533");
        assert_eq!(normalize_phone_digits("   "), "");

        let cands = extract_phone_candidates(&[
            "+86 138-0013-8000",
            "未接来电: (415) 555-2671 或 13800138000",
            "(123)456", // only 6 digits -> excluded
            "0755-88886666",
        ]);
        assert_eq!(
            cands,
            vec![
                "3800138000".to_owned(),
                "4155552671".to_owned(),
                "5588886666".to_owned(),
            ]
        );
    }

    #[test]
    fn snippet_collapses_whitespace_lowercases_and_truncates_by_chars() {
        assert_eq!(
            collapse_whitespace_snippet("  Hello\t\n  WORLD\u{3000}你好！  ", 64),
            "hello world 你好！"
        );
        assert_eq!(collapse_whitespace_snippet("   \n\t  ", 64), "");
        assert_eq!(collapse_whitespace_snippet("ABC   DEF", 4), "abc ");
        assert_eq!(collapse_whitespace_snippet("中文  测试字符串", 5), "中文 测试");
    }

    #[test]
    fn otp_same_digits_in_card_tail_and_otp_selects_otp_span() {
        // Even if card tail happens to equal the OTP (`9527`), `scan_detail_entities` must attach
        // the `OtpCode` span to the actual OTP token after `动态码`, never to `尾号9527`!
        let text = "【招商银行】您尾号9527卡消费¥1200，动态码9527，切勿泄露";
        let spans = scan_detail_entities(text);
        assert_eq!(spans.len(), 1);
        assert_eq!(spans[0].kind, EntityKind::OtpCode);
        assert_eq!(spans[0].action_value, "9527");
        let prefix_utf16 = "【招商银行】您尾号9527卡消费¥1200，动态码"
            .encode_utf16()
            .count() as u32;
        assert_eq!(spans[0].start_utf16, prefix_utf16);
        assert_eq!(spans[0].end_utf16, prefix_utf16 + 4);
    }

    #[test]
    fn detail_spans_multiple_adjacent_phones_and_landline_formats() {
        let text = "紧急联系 +86 13800138000 10010 或座机 (021) 66668888 / 12306";
        let spans = scan_detail_entities(text);
        let values: Vec<(&str, String)> = spans
            .iter()
            .map(|e| {
                (
                    e.action_value.as_str(),
                    slice_utf16(text, e.start_utf16, e.end_utf16),
                )
            })
            .collect();
        assert_eq!(
            values,
            vec![
                ("+8613800138000", "+86 13800138000".to_owned()),
                ("10010", "10010".to_owned()),
                ("02166668888", "(021) 66668888".to_owned()),
                ("12306", "12306".to_owned()),
            ]
        );
    }

    #[test]
    fn otp_currency_symbols_traffic_units_and_english_variants() {
        assert_eq!(
            extract_smart_code(
                "",
                "【中国移动】您本月已用流量1024MB（剩余25%），服务随机码 394810，5分钟内有效"
            ),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "394810".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code(
                "",
                "Spent $1200 USD on card ending in 6789. Your one-time security code is 740291."
            ),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "740291".to_owned(),
            })
        );
        assert_eq!(
            extract_smart_code("Auth", "Your login code 681920 may expire in 60s."),
            Some(SmartCode {
                kind: SmartCodeKind::Otp,
                code: "681920".to_owned(),
            })
        );
    }

    #[test]
    fn pickup_locker_verification_code_compound_keyword() {
        // `取件验证码` in parcel locker SMS must classify as `PickupCode`, not `Otp`!
        let sms = "【丰巢】您的快件已存入丰巢柜，请凭取件验证码 651892 尽快至快递柜取件";
        assert_eq!(
            extract_smart_code("", sms),
            Some(SmartCode {
                kind: SmartCodeKind::PickupCode,
                code: "651892".to_owned(),
            })
        );
    }

    // ========================================================================
    // UTF-8 char-boundary safety (Hub SMS-open SIGABRT regression, panic=abort on device)
    // ========================================================================

    const CRASH_SMS_CGB: &str = "【广发银行】您的E秒贷(合同尾号1843)于12月10日01时10分还款3638.35元,还款账户尾号0618,本期贷款还款成功。";
    const CRASH_SMS_CMB: &str = "【招商银行】您账户5055于12月09日18:17在支付宝-上海拉扎斯信息科技有限公司快捷支付扣款人民币25.00元";

    const UTF8_FUZZ_CASES: &[&str] = &[
        CRASH_SMS_CGB,
        CRASH_SMS_CMB,
        "01时", "09日", "0时", "4时", "8日", "40时", "80日", "400时", "800元整", "4008时20",
        "+8时", "+86时", "+86 时", "+8613800138000时", "时+86", "+8😀1380013800",
        "1时3800138000", "13时800138000", "138时00138000", "138-时0013-8000",
        "(0时)88886666", "(0755时88886666", "(时0755)88886666",
        "电话010时12345678", "致电0时", "致电07时", "致电075时", "热线0755时8888666",
        "95时555", "1008时6", "日10086日", "😀10086😀", "😀01😀02😀",
        "验证码时123456", "验证码123时456", "您的code123456", "测试code 时9527",
        "取件码3-时2-1048", "凭取件码A时82910", "www.时.com", "https://时", "a@时.com",
        "末尾半个模式0", "末尾半个模式01", "末尾半个模式010-", "末尾+", "末尾+8", "末尾(0",
    ];

    fn assert_spans_valid(text: &str) {
        let utf16_len = text.encode_utf16().count() as u32;
        for e in scan_detail_entities(text) {
            assert!(
                e.start_utf16 < e.end_utf16 && e.end_utf16 <= utf16_len,
                "invalid span {:?} in {:?}",
                e,
                text
            );
            let units: Vec<u16> = text.encode_utf16().collect();
            let span = units.get(e.start_utf16 as usize..e.end_utf16 as usize).unwrap_or(&[]);
            assert!(
                String::from_utf16(span).is_ok(),
                "span splits a surrogate pair {:?} in {:?}",
                e,
                text
            );
        }
    }

    #[test]
    fn crash_bank_sms_cjk_after_two_digits_never_panics() {
        for text in [CRASH_SMS_CGB, CRASH_SMS_CMB] {
            assert_spans_valid(text);
            let _ = extract_smart_code("", text);
            let _ = extract_smart_code(text, "");
            let _ = extract_smart_code(text, text);
        }
        // Card tails / amounts / dates in these bank SMS are never clickable phones or codes.
        assert!(scan_detail_entities(CRASH_SMS_CGB)
            .iter()
            .all(|e| e.kind != EntityKind::Phone));
        assert_eq!(extract_smart_code("", CRASH_SMS_CGB), None);
        assert_eq!(extract_smart_code("", CRASH_SMS_CMB), None);
    }

    #[test]
    fn utf8_fuzz_every_char_boundary_substring_never_panics() {
        for &case in UTF8_FUZZ_CASES {
            let mut bounds: Vec<usize> = case.char_indices().map(|(i, _)| i).collect();
            bounds.push(case.len());
            for (ai, &a) in bounds.iter().enumerate() {
                for &b in bounds.iter().skip(ai) {
                    let sub = case.get(a..b).expect("char-boundary substring");
                    assert_spans_valid(sub);
                    let _ = extract_smart_code("", sub);
                    let _ = extract_smart_code(sub, "");
                    let _ = extract_smart_code(sub, sub);
                }
            }
        }
    }

    #[test]
    fn ascii_phone_semantics_preserved_next_to_cjk() {
        let phones = |t: &str| -> Vec<String> {
            scan_detail_entities(t)
                .into_iter()
                .filter(|e| e.kind == EntityKind::Phone)
                .map(|e| e.action_value)
                .collect()
        };
        assert_eq!(phones("客服电话0755-88886666详询"), vec!["075588886666"]);
        assert_eq!(phones("请致电01012345678咨询"), vec!["01012345678"]);
        assert_eq!(phones("热线400-820-8888为您服务"), vec!["4008208888"]);
        assert_eq!(phones("热线8008208888为您服务"), vec!["8008208888"]);
        assert_eq!(phones("联系+8613800138000谢谢"), vec!["+8613800138000"]);
        assert_eq!(phones("联系138-0013-8000谢谢"), vec!["13800138000"]);
        assert_eq!(phones("座机(0755)88886666谢谢"), vec!["075588886666"]);
        assert_eq!(phones("回复TD退订请拨打10086咨询"), vec!["10086"]);
        assert!(phones("于12月10日01时10分还款").is_empty());
    }

    #[test]
    fn long_and_pathological_texts_scan_in_near_linear_time() {
        let unit = "【示例银行】您尾号1234的账户于12月10日01时10分支出10000.00元，验证码 482913，详询95555 \
                    https://example.com/a?b=1 a@b.cn 取件码3-2-1048 code 1234 📦\n";
        let mut cases: Vec<String> = Vec::new();
        let mut realistic = String::new();
        while realistic.len() < 10 * 1024 {
            realistic.push_str(unit);
        }
        cases.push(realistic);
        let realistic_spans = scan_detail_entities(&cases[0]).len();
        assert!(realistic_spans > 100, "expected many spans, got {}", realistic_spans);
        cases.push("a@".repeat(5000));
        cases.push(format!("http://a.com/{}", ")".repeat(10_000)));
        cases.push("http://-".repeat(6_000));
        cases.push("www.-".repeat(6_000));
        cases.push("http://a)".repeat(6_000));
        cases.push("http://[".repeat(6_000));
        cases.push("1".to_string() + &",111".repeat(25_000) + ".2.3");
        cases.push("1-".repeat(5000));
        cases.push("+1 ".repeat(3000));
        cases.push(format!("{}123456", "验证码".repeat(3000)));
        cases.push(format!("{}A82910", "取件码，".repeat(2500)));
        cases.push("9".repeat(10_000));
        cases.push("😀1".repeat(4000));

        let start = std::time::Instant::now();
        for text in &cases {
            assert_spans_valid(text);
            let _ = extract_smart_code(text, text);
        }
        let elapsed = start.elapsed();
        assert!(
            elapsed < std::time::Duration::from_secs(3),
            "entity scan too slow on long texts: {:?}",
            elapsed
        );
    }

    #[test]
    fn detail_spans_cjk_quotes_brackets_and_taobao_share_links() {
        let text = "复制整段打开 https://m.tb.cn/h.5xYz12?tk=9aBcDeFgHiJ「手机淘宝」或《https://a.cn/p?x=1》查看！";
        let spans = scan_detail_entities(text);
        assert_eq!(spans.len(), 2);
        assert_eq!(spans[0].action_value, "https://m.tb.cn/h.5xYz12?tk=9aBcDeFgHiJ");
        assert_eq!(spans[1].action_value, "https://a.cn/p?x=1");
    }

    #[test]
    fn audit_hardening_units_bianhao_emails_and_sentence_breaks() {
        let phones = |t: &str| -> Vec<String> {
            scan_detail_entities(t)
                .into_iter()
                .filter(|e| e.kind == EntityKind::Phone)
                .map(|e| e.action_value)
                .collect()
        };
        // Cued phones before compound exclusions & new PHONE_CUES (`固话`/`总机`/`分机`/`专线`),
        // while longer `"人民币"` beats `"人民"` as an unambiguous currency unit.
        assert_eq!(phones("请致电95555人民银行"), vec!["95555"]);
        assert!(phones("红包10086人民币").is_empty());
        assert!(phones("价值95555人民币").is_empty());
        assert_eq!(extract_smart_code("", "【示例】您的验证码：10000人民币红包已到账"), None);
        assert_eq!(phones("请拨打12345天津政务热线"), vec!["12345"]);
        assert_eq!(phones("请拨打10086周边营业厅"), vec!["10086"]);
        assert_eq!(phones("固话01012345678，总机02166668888"), vec!["01012345678", "02166668888"]);
        // Sentence-ending `. ` prevents cue leakage across English sentences
        assert!(phones("Please call us. 10000套").is_empty());
        assert_eq!(extract_smart_code("", "Use your code. 10086套"), None);

        // Labeled OTPs before compound exclusions
        for (body, expected) in [
            ("【天猫】验证码6521天猫专用", "6521"),
            ("验证码482913万一泄露", "482913"),
            ("验证码2026元旦快乐", "2026"),
            ("【某游戏】验证码482913角色绑定", "482913"),
            ("验证码482913周年庆", "482913"),
        ] {
            assert_eq!(
                extract_smart_code("", body),
                Some(SmartCode {
                    kind: SmartCodeKind::Otp,
                    code: expected.to_owned(),
                }),
                "{body}"
            );
        }

        // `编号` in parcel context: bare / `取件编号` allowed, compound `*编号` rejected
        assert_eq!(
            extract_smart_code("", "【菜鸟驿站】您的包裹已到站，售后编号 12-3456"),
            None
        );
        assert_eq!(
            extract_smart_code("", "【菜鸟驿站】取件码请看小程序，会员编号 654321"),
            None
        );

        // Numeric email local parts never leak as OTPs in `extract_smart_code`
        for email_sms in [
            "验证码请发至482913.user@example.com",
            "验证码请发至482913_admin@example.com",
            "验证码请发至482913+tag@example.com",
        ] {
            assert_eq!(extract_smart_code("", email_sms), None, "{email_sms}");
        }

        // `extract_phone_candidates` FxHashSet transition (>= 16 unique candidates) preserves order & dedups
        let mut many = String::new();
        for k in 0..40u32 {
            many.push_str(&format!("1380013{:04}, 1380013{:04}; ", k, k));
        }
        let cands = extract_phone_candidates(&[&many]);
        assert_eq!(cands.len(), 40);
        assert_eq!(cands[0], "3800130000");
        assert_eq!(cands[39], "3800130039");
    }
}
