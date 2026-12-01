/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.nativecore

import android.util.Log
import java.util.Locale
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

enum class SmartCodeKind(val wireValue: Int) {
    OTP(1),
    PICKUP_CODE(2);

    companion object {
        fun fromWire(value: Int): SmartCodeKind? = when (value) {
            1 -> OTP
            2 -> PICKUP_CODE
            else -> null
        }
    }
}

data class SmartCodeResult(
    val kind: SmartCodeKind,
    val code: String,
)

enum class DetectedEntityKind(val wireValue: Int) {
    URL(1),
    EMAIL(2),
    PHONE(3),
    OTP_CODE(4),
    PICKUP_CODE(5);

    companion object {
        fun fromWire(value: Int): DetectedEntityKind? = when (value) {
            1 -> URL
            2 -> EMAIL
            3 -> PHONE
            4 -> OTP_CODE
            5 -> PICKUP_CODE
            else -> null
        }
    }
}

data class DetectedEntity(
    val kind: DetectedEntityKind,
    val startUtf16: Int,
    val endUtf16: Int,
    val actionValue: String,
)

data class HighlightRange(
    val startUtf16: Int,
    val endUtf16: Int,
)

data class SearchAppDoc(
    val key: String,
    val label: String,
    val packageName: String,
    val userId: Int,
)

data class SearchContactDoc(
    val lookupKey: String,
    val contactId: Long,
    val displayName: String,
    val phones: List<String>,
)

data class SearchHubDoc(
    val id: String,
    val categoryOrdinal: Int,
    val isRead: Boolean,
    val isPriority: Boolean,
    val timestampMs: Long,
    val title: String,
    val body: String,
    val appName: String,
    val contactAddress: String = "",
    val smartCode: String = "",
)

data class SearchSettingDoc(
    val id: String,
    val title: String,
    val summary: String,
    val keywords: String = "",
)

enum class UniversalSearchKind(val wireValue: Int) {
    APP(1),
    CONTACT(2),
    HUB(3),
    SETTING(4);

    companion object {
        fun fromWire(value: Int): UniversalSearchKind? = when (value) {
            1 -> APP
            2 -> CONTACT
            3 -> HUB
            4 -> SETTING
            else -> null
        }
    }
}

data class UniversalSearchResult(
    val kind: UniversalSearchKind,
    val id: String,
    val title: String,
    val subtitle: String,
    val extra: String,
    val userId: Int = 0,
    val contactId: Long = 0L,
    val timestampMs: Long = 0L,
    val categoryOrdinal: Int = 0,
    val isRead: Boolean = true,
    val score: Float = 0f,
    val titleSpans: List<HighlightRange> = emptyList(),
    val subtitleSpans: List<HighlightRange> = emptyList(),
) {
    val frecencyKey: String
        get() = when (kind) {
            UniversalSearchKind.APP -> "app:$id"
            UniversalSearchKind.CONTACT -> "contact:$id"
            UniversalSearchKind.HUB -> "hub:$id"
            UniversalSearchKind.SETTING -> "setting:$id"
        }

    companion object {
        const val KIND_APP: Int = 1
        const val KIND_CONTACT: Int = 2
        const val KIND_HUB: Int = 3
        const val KIND_SETTING: Int = 4
    }
}

data class HubSearchHit(
    val id: String,
    val score: Float,
    val titleSpans: List<HighlightRange>,
    val bodySpans: List<HighlightRange>,
)

data class FrecencyRecord(
    val targetKey: String,
    val score: Float,
    val lastMs: Long,
)

/**
 * Singleton Kotlin bridge to `libbb10_core_jni.so` using compact Little-Endian binary frames,
 * with a complete pure-Kotlin fallback when native code is unavailable.
 */
object BB10NativeCore {

    private const val TAG = "BB10NativeCore"

    private const val WIRE_MAGIC: Int = 0x3031_4242 // "BB10" in Little-Endian
    private const val WIRE_VERSION: Int = 1
    private const val WIRE_STATUS_OK: Int = 0

    private const val OP_PING: Int = 0
    private const val OP_EXTRACT_SMART_CODE: Int = 1
    private const val OP_SCAN_DETAIL_ENTITIES: Int = 2
    private const val OP_EXTRACT_PHONE_CANDIDATES: Int = 3
    private const val OP_NORMALIZE_PHONE: Int = 4
    private const val OP_COLLAPSE_SNIPPET: Int = 5

    private const val OP_SYNC_APPS: Int = 10
    private const val OP_SYNC_CONTACTS: Int = 11
    private const val OP_SYNC_HUB_FULL: Int = 12
    private const val OP_UPDATE_HUB_DOCS: Int = 13
    private const val OP_SYNC_SETTINGS: Int = 14

    private const val OP_LOAD_FRECENCY: Int = 20
    private const val OP_RECORD_FRECENCY: Int = 21
    private const val OP_EXPORT_FRECENCY: Int = 22

    private const val OP_SEARCH_UNIVERSAL: Int = 30
    private const val OP_SEARCH_HUB: Int = 31

    private const val HALF_LIFE_MS: Float = 72f * 3600f * 1000f
    private const val W_FRECENCY: Float = 140f

    val isAvailable: Boolean = runCatching {
        System.loadLibrary("bb10_core_jni")
        nativeInit()
        true
    }.onFailure { err ->
        Log.w(TAG, "libbb10_core_jni unavailable, activating pure-Kotlin fallback", err)
    }.getOrDefault(false)

    @JvmStatic
    private external fun nativeInit()

    @JvmStatic
    private external fun nativeCallWire(opCode: Int, payload: ByteArray): ByteArray?

    fun appFrecencyKey(appKey: String): String = "app:$appKey"
    fun contactFrecencyKey(lookupKey: String): String = "contact:$lookupKey"
    fun hubFrecencyKey(hubId: String): String = "hub:$hubId"
    fun settingFrecencyKey(settingId: String): String = "setting:$settingId"

    // -------------------------------------------------------------------------
    // Entity & text primitives
    // -------------------------------------------------------------------------

    fun extractSmartCode(title: String, body: String): SmartCodeResult? {
        if (title.isBlank() && body.isBlank()) return null
        if (isAvailable) {
            val req = KtWireWriter(64 + title.length * 2 + body.length * 2).apply {
                writeHeader()
                writeStr(title)
                writeStr(body)
            }.toByteArray()
            val reader = callWireOk(OP_EXTRACT_SMART_CODE, req)
            if (reader != null) {
                val hasCode = reader.readBool() ?: return null
                if (!hasCode) return null
                val kind = SmartCodeKind.fromWire(reader.readU8() ?: return null) ?: return null
                val code = reader.readStr() ?: return null
                return if (code.isNotEmpty()) SmartCodeResult(kind, code) else null
            }
        }
        return KotlinFallback.extractSmartCode(title, body)
    }

    fun scanDetailEntities(text: String): List<DetectedEntity> {
        if (text.isBlank()) return emptyList()
        if (isAvailable) {
            val req = KtWireWriter(32 + text.length * 2).apply {
                writeHeader()
                writeStr(text)
            }.toByteArray()
            val reader = callWireOk(OP_SCAN_DETAIL_ENTITIES, req)
            if (reader != null) {
                val count = reader.readU32Clamped(maxItems = 2048) ?: return emptyList()
                if (reader.remaining < count * 13) return emptyList()
                val list = ArrayList<DetectedEntity>(count)
                for (i in 0 until count) {
                    val kindVal = reader.readU8() ?: return emptyList()
                    val start = reader.readI32() ?: return emptyList()
                    val end = reader.readI32() ?: return emptyList()
                    val actionVal = reader.readStr() ?: return emptyList()
                    val kind = DetectedEntityKind.fromWire(kindVal) ?: continue
                    if (start >= 0 && end > start && end <= text.length) {
                        list.add(DetectedEntity(kind, start, end, actionVal))
                    }
                }
                return list
            }
        }
        return KotlinFallback.scanDetailEntities(text)
    }

    fun normalizePhoneDigits(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        if (isAvailable) {
            val req = KtWireWriter(16 + raw.length * 2).apply {
                writeHeader()
                writeStr(raw)
            }.toByteArray()
            val reader = callWireOk(OP_NORMALIZE_PHONE, req)
            if (reader != null) {
                return reader.readStr() ?: ""
            }
        }
        return KotlinFallback.normalizePhoneDigits(raw)
    }

    fun extractPhoneCandidates(vararg fields: String?): List<String> {
        return extractPhoneCandidates(fields.asList())
    }

    fun extractPhoneCandidates(fields: Collection<String?>): List<String> {
        val nonBlank = fields.mapNotNull { it?.takeIf(String::isNotBlank) }
        if (nonBlank.isEmpty()) return emptyList()
        if (isAvailable) {
            val count = min(nonBlank.size, 0xFFFF)
            val req = KtWireWriter(32 + count * 32).apply {
                writeHeader()
                writeU16(count)
                for (i in 0 until count) {
                    writeStr(nonBlank[i])
                }
            }.toByteArray()
            val reader = callWireOk(OP_EXTRACT_PHONE_CANDIDATES, req)
            if (reader != null) {
                val outCount = reader.readU16() ?: return emptyList()
                if (reader.remaining < outCount * 4) return emptyList()
                val out = ArrayList<String>(outCount)
                for (i in 0 until outCount) {
                    out.add(reader.readStr() ?: return emptyList())
                }
                return out
            }
        }
        return KotlinFallback.extractPhoneCandidates(nonBlank)
    }

    fun collapseWhitespaceSnippet(text: String?, maxChars: Int = 64): String {
        if (text.isNullOrBlank() || maxChars <= 0) return ""
        if (isAvailable) {
            val req = KtWireWriter(24 + text.length * 2).apply {
                writeHeader()
                writeStr(text)
                writeI32(maxChars)
            }.toByteArray()
            val reader = callWireOk(OP_COLLAPSE_SNIPPET, req)
            if (reader != null) {
                return reader.readStr() ?: ""
            }
        }
        return KotlinFallback.collapseWhitespaceSnippet(text, maxChars)
    }

    // -------------------------------------------------------------------------
    // Search index synchronization
    // -------------------------------------------------------------------------

    fun syncApps(apps: List<SearchAppDoc>) {
        if (isAvailable) {
            val req = KtWireWriter(16 + apps.size * 64).apply {
                writeHeader()
                writeI32(apps.size)
                for (app in apps) {
                    writeStr(app.key)
                    writeStr(app.label)
                    writeStr(app.packageName)
                    writeI32(app.userId)
                }
            }.toByteArray()
            if (callWireOk(OP_SYNC_APPS, req) != null) return
        }
        KotlinFallback.syncApps(apps)
    }

    fun syncContacts(contacts: List<SearchContactDoc>) {
        if (isAvailable) {
            val req = KtWireWriter(16 + contacts.size * 72).apply {
                writeHeader()
                writeI32(contacts.size)
                for (c in contacts) {
                    writeStr(c.lookupKey)
                    writeI64(c.contactId)
                    writeStr(c.displayName)
                    val phoneCount = min(c.phones.size, 0xFFFF)
                    writeU16(phoneCount)
                    for (i in 0 until phoneCount) {
                        writeStr(c.phones[i])
                    }
                }
            }.toByteArray()
            if (callWireOk(OP_SYNC_CONTACTS, req) != null) return
        }
        KotlinFallback.syncContacts(contacts)
    }

    fun syncHubDocs(docs: List<SearchHubDoc>) {
        if (isAvailable) {
            val req = KtWireWriter(16 + docs.size * 128).apply {
                writeHeader()
                writeI32(docs.size)
                for (doc in docs) {
                    writeHubDoc(doc)
                }
            }.toByteArray()
            if (callWireOk(OP_SYNC_HUB_FULL, req) != null) return
        }
        KotlinFallback.syncHubDocs(docs)
    }

    fun upsertHubDocs(upserts: List<SearchHubDoc>, removedIds: List<String> = emptyList()) {
        if (upserts.isEmpty() && removedIds.isEmpty()) return
        if (isAvailable) {
            val req = KtWireWriter(24 + upserts.size * 128 + removedIds.size * 24).apply {
                writeHeader()
                writeI32(upserts.size)
                for (doc in upserts) {
                    writeHubDoc(doc)
                }
                writeI32(removedIds.size)
                for (id in removedIds) {
                    writeStr(id)
                }
            }.toByteArray()
            if (callWireOk(OP_UPDATE_HUB_DOCS, req) != null) return
        }
        KotlinFallback.updateHubDocs(upserts, removedIds)
    }

    fun syncSettings(settings: List<SearchSettingDoc>) {
        if (isAvailable) {
            val req = KtWireWriter(16 + settings.size * 80).apply {
                writeHeader()
                writeI32(settings.size)
                for (s in settings) {
                    writeStr(s.id)
                    writeStr(s.title)
                    writeStr(s.summary)
                    writeStr(s.keywords)
                }
            }.toByteArray()
            if (callWireOk(OP_SYNC_SETTINGS, req) != null) return
        }
        KotlinFallback.syncSettings(settings)
    }

    // -------------------------------------------------------------------------
    // Frecency lifecycle
    // -------------------------------------------------------------------------

    fun loadFrecency(entries: List<FrecencyRecord>) {
        if (isAvailable) {
            val req = KtWireWriter(16 + entries.size * 40).apply {
                writeHeader()
                writeI32(entries.size)
                for (entry in entries) {
                    writeStr(entry.targetKey)
                    writeF32(entry.score)
                    writeI64(entry.lastMs)
                }
            }.toByteArray()
            if (callWireOk(OP_LOAD_FRECENCY, req) != null) return
        }
        KotlinFallback.loadFrecency(entries)
    }

    fun recordFrecency(
        targetKey: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Pair<Float, Long> {
        if (targetKey.isBlank()) return 0f to nowMs
        if (isAvailable) {
            val req = KtWireWriter(24 + targetKey.length * 2).apply {
                writeHeader()
                writeStr(targetKey)
                writeI64(nowMs)
            }.toByteArray()
            val reader = callWireOk(OP_RECORD_FRECENCY, req)
            if (reader != null) {
                val newScore = reader.readF32()
                val lastMs = reader.readI64()
                if (newScore != null && lastMs != null) {
                    return newScore to lastMs
                }
            }
        }
        return KotlinFallback.recordFrecency(targetKey, nowMs)
    }

    fun exportFrecency(): List<FrecencyRecord> {
        if (isAvailable) {
            val req = KtWireWriter(8).apply { writeHeader() }.toByteArray()
            val reader = callWireOk(OP_EXPORT_FRECENCY, req)
            if (reader != null) {
                val count = reader.readU32Clamped(maxItems = 16_384) ?: return emptyList()
                if (reader.remaining < count * 16) return emptyList()
                val list = ArrayList<FrecencyRecord>(count)
                for (i in 0 until count) {
                    val key = reader.readStr() ?: return emptyList()
                    val score = reader.readF32() ?: return emptyList()
                    val lastMs = reader.readI64() ?: return emptyList()
                    list.add(FrecencyRecord(key, score, lastMs))
                }
                return list
            }
        }
        return KotlinFallback.exportFrecency()
    }

    // -------------------------------------------------------------------------
    // Queries
    // -------------------------------------------------------------------------

    fun searchUniversal(
        query: String,
        nowMs: Long = System.currentTimeMillis(),
        limitPerGroup: Int = 6,
    ): List<UniversalSearchResult> {
        if (query.isBlank() || limitPerGroup <= 0) return emptyList()
        val clampedLimit = limitPerGroup.coerceIn(1, 0xFFFF)
        if (isAvailable) {
            val req = KtWireWriter(32 + query.length * 2).apply {
                writeHeader()
                writeStr(query)
                writeI64(nowMs)
                writeU16(clampedLimit)
            }.toByteArray()
            val reader = callWireOk(OP_SEARCH_UNIVERSAL, req)
            if (reader != null) {
                val count = reader.readU32Clamped(maxItems = 4096) ?: return emptyList()
                if (reader.remaining < count * 47) return emptyList()
                val results = ArrayList<UniversalSearchResult>(count)
                for (i in 0 until count) {
                    val kindRaw = reader.readU8() ?: return emptyList()
                    val id = reader.readStr() ?: return emptyList()
                    val title = reader.readStr() ?: return emptyList()
                    val subtitle = reader.readStr() ?: return emptyList()
                    val extra = reader.readStr() ?: return emptyList()
                    val userId = reader.readI32() ?: return emptyList()
                    val contactId = reader.readI64() ?: return emptyList()
                    val timestampMs = reader.readI64() ?: return emptyList()
                    val categoryOrdinal = reader.readU8() ?: return emptyList()
                    val isRead = reader.readBool() ?: return emptyList()
                    val score = reader.readF32() ?: return emptyList()
                    val titleSpans = reader.readSpans() ?: return emptyList()
                    val subtitleSpans = reader.readSpans() ?: return emptyList()
                    val kind = UniversalSearchKind.fromWire(kindRaw) ?: continue
                    results.add(
                        UniversalSearchResult(
                            kind = kind,
                            id = id,
                            title = title,
                            subtitle = subtitle,
                            extra = extra,
                            userId = userId,
                            contactId = contactId,
                            timestampMs = timestampMs,
                            categoryOrdinal = categoryOrdinal,
                            isRead = isRead,
                            score = score,
                            titleSpans = titleSpans,
                            subtitleSpans = subtitleSpans,
                        ),
                    )
                }
                return results
            }
        }
        return KotlinFallback.searchUniversal(query, nowMs, clampedLimit)
    }

    fun searchHub(query: String, limit: Int = 200): List<HubSearchHit> {
        if (query.isBlank() || limit <= 0) return emptyList()
        val clampedLimit = limit.coerceIn(1, 0xFFFF)
        if (isAvailable) {
            val req = KtWireWriter(24 + query.length * 2).apply {
                writeHeader()
                writeStr(query)
                writeU16(clampedLimit)
            }.toByteArray()
            val reader = callWireOk(OP_SEARCH_HUB, req)
            if (reader != null) {
                val count = reader.readU32Clamped(maxItems = 8192) ?: return emptyList()
                if (reader.remaining < count * 12) return emptyList()
                val hits = ArrayList<HubSearchHit>(count)
                for (i in 0 until count) {
                    val id = reader.readStr() ?: return emptyList()
                    val score = reader.readF32() ?: return emptyList()
                    val titleSpans = reader.readSpans() ?: return emptyList()
                    val bodySpans = reader.readSpans() ?: return emptyList()
                    hits.add(HubSearchHit(id, score, titleSpans, bodySpans))
                }
                return hits
            }
        }
        return KotlinFallback.searchHub(query, clampedLimit)
    }

    private fun callWireOk(opCode: Int, request: ByteArray): KtWireReader? {
        val raw = try {
            nativeCallWire(opCode, request)
        } catch (t: Throwable) {
            Log.e(TAG, "JNI call threw unexpectedly on op=$opCode", t)
            null
        } ?: return null

        val reader = KtWireReader(raw)
        val magic = reader.readI32() ?: return null
        val version = reader.readU8() ?: return null
        val status = reader.readU8() ?: return null
        if (magic != WIRE_MAGIC || version != WIRE_VERSION || status != WIRE_STATUS_OK) {
            return null
        }
        return reader
    }

    private fun KtWireWriter.writeHubDoc(doc: SearchHubDoc) {
        writeStr(doc.id)
        writeU8(doc.categoryOrdinal.coerceIn(0, 255))
        writeBool(doc.isRead)
        writeBool(doc.isPriority)
        writeI64(doc.timestampMs)
        writeStr(doc.title)
        writeStr(doc.body)
        writeStr(doc.appName)
        writeStr(doc.contactAddress)
        writeStr(doc.smartCode)
    }

    // -------------------------------------------------------------------------
    // Little-Endian binary wire codec
    // -------------------------------------------------------------------------

    private class KtWireWriter(initialCapacity: Int = 64) {
        private var buf = ByteArray(max(16, initialCapacity))
        private var pos = 0

        private fun ensure(extra: Int) {
            val needed = pos + extra
            if (needed <= buf.size) return
            var newCap = buf.size * 2
            while (newCap < needed) {
                newCap *= 2
            }
            buf = buf.copyOf(newCap)
        }

        fun writeHeader() {
            writeI32(WIRE_MAGIC)
            writeU8(WIRE_VERSION)
        }

        fun writeU8(v: Int) {
            ensure(1)
            buf[pos++] = (v and 0xFF).toByte()
        }

        fun writeU16(v: Int) {
            ensure(2)
            buf[pos++] = (v and 0xFF).toByte()
            buf[pos++] = ((v ushr 8) and 0xFF).toByte()
        }

        fun writeI32(v: Int) {
            ensure(4)
            buf[pos++] = (v and 0xFF).toByte()
            buf[pos++] = ((v ushr 8) and 0xFF).toByte()
            buf[pos++] = ((v ushr 16) and 0xFF).toByte()
            buf[pos++] = ((v ushr 24) and 0xFF).toByte()
        }

        fun writeI64(v: Long) {
            ensure(8)
            buf[pos++] = (v and 0xFFL).toByte()
            buf[pos++] = ((v ushr 8) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 16) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 24) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 32) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 40) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 48) and 0xFFL).toByte()
            buf[pos++] = ((v ushr 56) and 0xFFL).toByte()
        }

        fun writeF32(v: Float) {
            writeI32(v.toRawBits())
        }

        fun writeBool(v: Boolean) {
            writeU8(if (v) 1 else 0)
        }

        fun writeStr(s: String) {
            if (s.isEmpty()) {
                writeI32(0)
                return
            }
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeI32(bytes.size)
            ensure(bytes.size)
            System.arraycopy(bytes, 0, buf, pos, bytes.size)
            pos += bytes.size
        }

        fun toByteArray(): ByteArray = buf.copyOf(pos)
    }

    private class KtWireReader(private val buf: ByteArray) {
        private var pos = 0

        val remaining: Int
            get() = buf.size - pos

        fun readU8(): Int? {
            if (remaining < 1) return null
            return buf[pos++].toInt() and 0xFF
        }

        fun readU16(): Int? {
            if (remaining < 2) return null
            val b0 = buf[pos++].toInt() and 0xFF
            val b1 = buf[pos++].toInt() and 0xFF
            return b0 or (b1 shl 8)
        }

        fun readI32(): Int? {
            if (remaining < 4) return null
            val b0 = buf[pos++].toInt() and 0xFF
            val b1 = buf[pos++].toInt() and 0xFF
            val b2 = buf[pos++].toInt() and 0xFF
            val b3 = buf[pos++].toInt() and 0xFF
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readU32Clamped(maxItems: Int): Int? {
            val raw = readI32() ?: return null
            if (raw < 0 || raw > maxItems) return null
            return raw
        }

        fun readI64(): Long? {
            if (remaining < 8) return null
            val b0 = buf[pos++].toLong() and 0xFFL
            val b1 = buf[pos++].toLong() and 0xFFL
            val b2 = buf[pos++].toLong() and 0xFFL
            val b3 = buf[pos++].toLong() and 0xFFL
            val b4 = buf[pos++].toLong() and 0xFFL
            val b5 = buf[pos++].toLong() and 0xFFL
            val b6 = buf[pos++].toLong() and 0xFFL
            val b7 = buf[pos++].toLong() and 0xFFL
            return b0 or
                (b1 shl 8) or
                (b2 shl 16) or
                (b3 shl 24) or
                (b4 shl 32) or
                (b5 shl 40) or
                (b6 shl 48) or
                (b7 shl 56)
        }

        fun readF32(): Float? {
            val bits = readI32() ?: return null
            return Float.fromBits(bits)
        }

        fun readBool(): Boolean? = when (readU8()) {
            0 -> false
            1 -> true
            else -> null
        }

        fun readStr(): String? {
            val byteLen = readI32() ?: return null
            if (byteLen < 0 || remaining < byteLen) return null
            if (byteLen == 0) return ""
            val str = String(buf, pos, byteLen, Charsets.UTF_8)
            pos += byteLen
            return str
        }

        fun readSpans(): List<HighlightRange>? {
            val count = readU16() ?: return null
            if (count == 0) return emptyList()
            if (remaining < count * 4) return null
            val spans = ArrayList<HighlightRange>(count)
            for (i in 0 until count) {
                val start = readU16() ?: return null
                val end = readU16() ?: return null
                spans.add(HighlightRange(start, end))
            }
            return spans
        }
    }

    // -------------------------------------------------------------------------
    // Pure-Kotlin fallback when `!isAvailable`
    // -------------------------------------------------------------------------

    private object KotlinFallback {
        private val rwLock = ReentrantReadWriteLock()
        private var apps: List<SearchAppDoc> = emptyList()
        private var contacts: List<SearchContactDoc> = emptyList()
        private val hubDocs = LinkedHashMap<String, SearchHubDoc>()
        private var settings: List<SearchSettingDoc> = emptyList()
        private val frecency = HashMap<String, FrecencyRecord>()

        private val pickupKeywordRegex = Regex(
            "(取件码|提货码|取货码|驿站|丰巢|快递柜|取件|凭码)",
            RegexOption.IGNORE_CASE,
        )
        private val pickupTokenRegex = Regex(
            "(?<![0-9A-Za-z])([A-Za-z0-9]{1,4}(?:-[A-Za-z0-9]{1,6}){1,3}|[A-Za-z][0-9]{4,7}|[0-9]{6,8})(?![0-9A-Za-z])",
        )
        private val otpKeywordRegex = Regex(
            "(验证码|校验码|动态码|确认码|安全码|认证码|随机码|verification|passcode|security\\s*code|auth\\s*code|\\botp\\b)",
            RegexOption.IGNORE_CASE,
        )
        private val otpTokenRegex = Regex("(?<![0-9A-Za-z.])([A-Za-z]-?[0-9]{4,8}|[0-9]{4,8})(?![0-9A-Za-z.])")
        private val antiOtpContextRegex = Regex("(尾号|末四位|卡号|消费|金额|余额)")

        private val urlRegex = Regex("https?://[A-Za-z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]+", RegexOption.IGNORE_CASE)
        private val emailRegex = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,12}")
        private val phoneRegex = Regex(
            "(?<![0-9A-Za-z\\-])(?:\\+?86[\\s\\-]?)?(?:1[3-9][0-9][\\s\\-]?[0-9]{4}[\\s\\-]?[0-9]{4}|400[\\s\\-]?[0-9]{3}[\\s\\-]?[0-9]{4}|0[1-9][0-9]{1,2}-[0-9]{7,8}|10086|10010|10000|955[0-9]{2,3})(?![0-9A-Za-z\\-])",
        )
        private val phoneCandidateRegex = Regex("\\+?[0-9][0-9\\s\\-().]{5,}[0-9]")

        fun extractSmartCode(title: String, body: String): SmartCodeResult? {
            val combined = "$title $body"
            val scanTarget = body.ifBlank { combined }
            if (pickupKeywordRegex.containsMatchIn(combined)) {
                val match = pickupTokenRegex.findAll(scanTarget).firstOrNull { m ->
                    val v = m.groupValues[1]
                    v.any(Char::isDigit) && !(v.length == 4 && v.toIntOrNull() in 2018..2035)
                }
                if (match != null) {
                    return SmartCodeResult(SmartCodeKind.PICKUP_CODE, match.groupValues[1])
                }
            }
            if (otpKeywordRegex.containsMatchIn(combined)) {
                val candidates = otpTokenRegex.findAll(scanTarget).mapNotNull { m ->
                    val token = m.groupValues[1]
                    if (token.length == 4 && token.toIntOrNull() in 2018..2035) return@mapNotNull null
                    val prefixStart = max(0, m.range.first - 6)
                    val prefix = scanTarget.substring(prefixStart, m.range.first)
                    val suffixEnd = min(scanTarget.length, m.range.last + 3)
                    val suffix = scanTarget.substring(m.range.last + 1, suffixEnd)
                    if (antiOtpContextRegex.containsMatchIn(prefix) || suffix.startsWith("元")) {
                        return@mapNotNull null
                    }
                    token
                }.toList()
                val chosen = candidates.firstOrNull { it.length == 6 } ?: candidates.firstOrNull()
                if (chosen != null) {
                    return SmartCodeResult(SmartCodeKind.OTP, chosen)
                }
            }
            return null
        }

        fun scanDetailEntities(text: String): List<DetectedEntity> {
            val raw = ArrayList<DetectedEntity>()
            for (m in urlRegex.findAll(text)) {
                var endExclusive = m.range.last + 1
                while (endExclusive > m.range.first && text[endExclusive - 1] in ".,;:!?)") {
                    if (text[endExclusive - 1] == ')') {
                        val sub = text.substring(m.range.first, endExclusive - 1)
                        if (sub.count { it == '(' } > sub.count { it == ')' }) break
                    }
                    endExclusive--
                }
                if (endExclusive > m.range.first + 8) {
                    val url = text.substring(m.range.first, endExclusive)
                    raw.add(DetectedEntity(DetectedEntityKind.URL, m.range.first, endExclusive, url))
                }
            }
            for (m in emailRegex.findAll(text)) {
                val endExclusive = m.range.last + 1
                if (raw.none { m.range.first < it.endUtf16 && endExclusive > it.startUtf16 }) {
                    raw.add(
                        DetectedEntity(
                            DetectedEntityKind.EMAIL,
                            m.range.first,
                            endExclusive,
                            m.value,
                        ),
                    )
                }
            }
            for (m in phoneRegex.findAll(text)) {
                val endExclusive = m.range.last + 1
                if (raw.none { m.range.first < it.endUtf16 && endExclusive > it.startUtf16 }) {
                    val dial = buildString(m.value.length) {
                        for (c in m.value) {
                            if (c in '0'..'9' || c == '+') append(c)
                        }
                    }
                    raw.add(
                        DetectedEntity(
                            DetectedEntityKind.PHONE,
                            m.range.first,
                            endExclusive,
                            dial,
                        ),
                    )
                }
            }
            raw.sortBy { it.startUtf16 }
            return raw
        }

        fun normalizePhoneDigits(raw: String): String {
            val digits = buildString(raw.length) {
                for (ch in raw) {
                    if (ch in '0'..'9') append(ch)
                }
            }
            return if (digits.length >= 10) digits.substring(digits.length - 10) else digits
        }

        fun extractPhoneCandidates(fields: List<String>): List<String> {
            val out = LinkedHashSet<String>()
            for (field in fields) {
                val direct = normalizePhoneDigits(field)
                if (direct.length in 7..10 && field.all { it in '0'..'9' || it in "+- ()\t" }) {
                    out.add(direct)
                }
                for (m in phoneCandidateRegex.findAll(field)) {
                    val norm = normalizePhoneDigits(m.value)
                    if (norm.length >= 7) out.add(norm)
                }
            }
            return out.toList()
        }

        fun collapseWhitespaceSnippet(text: String, maxChars: Int): String {
            val sb = StringBuilder(min(text.length, maxChars))
            var prevSpace = true
            var count = 0
            for (ch in text) {
                if (ch.isWhitespace()) {
                    if (!prevSpace && count < maxChars) {
                        sb.append(' ')
                        prevSpace = true
                        count++
                    }
                } else {
                    if (count >= maxChars) break
                    sb.append(ch.lowercaseChar())
                    prevSpace = false
                    count++
                }
            }
            if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
                sb.setLength(sb.length - 1)
            }
            return sb.toString()
        }

        fun syncApps(list: List<SearchAppDoc>) = rwLock.write { apps = list.toList() }

        fun syncContacts(list: List<SearchContactDoc>) = rwLock.write { contacts = list.toList() }

        fun syncHubDocs(list: List<SearchHubDoc>) = rwLock.write {
            hubDocs.clear()
            for (doc in list) {
                hubDocs[doc.id] = doc
            }
        }

        fun updateHubDocs(upserts: List<SearchHubDoc>, removedIds: List<String>) = rwLock.write {
            for (id in removedIds) {
                hubDocs.remove(id)
            }
            for (doc in upserts) {
                hubDocs[doc.id] = doc
            }
        }

        fun syncSettings(list: List<SearchSettingDoc>) = rwLock.write { settings = list.toList() }

        fun loadFrecency(entries: List<FrecencyRecord>) = rwLock.write {
            frecency.clear()
            for (e in entries) {
                if (e.targetKey.isNotEmpty() && e.score.isFinite() && e.score > 0f) {
                    frecency[e.targetKey] = e
                }
            }
        }

        fun recordFrecency(targetKey: String, nowMs: Long): Pair<Float, Long> = rwLock.write {
            val prev = frecency[targetKey]
            val decayed = if (prev != null) decayedScore(prev.score, prev.lastMs, nowMs) else 0f
            val nextScore = decayed + 1f
            frecency[targetKey] = FrecencyRecord(targetKey, nextScore, nowMs)
            nextScore to nowMs
        }

        fun exportFrecency(): List<FrecencyRecord> = rwLock.read {
            frecency.values.toList()
        }

        fun searchUniversal(
            query: String,
            nowMs: Long,
            limitPerGroup: Int,
        ): List<UniversalSearchResult> = rwLock.read {
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isEmpty()) return@read emptyList()

            val appHits = apps.mapNotNull { app ->
                val labelMatch = matchSimple(app.label, q)
                val pkgMatch = matchSimple(app.packageName, q)
                val best = max(labelMatch?.first ?: 0f, (pkgMatch?.first ?: 0f) * 0.78f)
                if (best <= 0f) return@mapNotNull null
                val score = best + 60f + frecencyBoostLocked("app:${app.key}", nowMs)
                UniversalSearchResult(
                    kind = UniversalSearchKind.APP,
                    id = app.key,
                    title = app.label,
                    subtitle = app.packageName,
                    extra = app.packageName,
                    userId = app.userId,
                    score = score,
                    titleSpans = labelMatch?.second ?: emptyList(),
                    subtitleSpans = pkgMatch?.second ?: emptyList(),
                )
            }.sortedByDescending { it.score }.take(limitPerGroup)

            val contactHits = contacts.mapNotNull { c ->
                val nameMatch = matchSimple(c.displayName, q)
                var bestPhone: String? = null
                var bestPhoneMatch: Pair<Float, List<HighlightRange>>? = null
                for (p in c.phones) {
                    val pm = matchPhoneSimple(p, q) ?: matchSimple(p, q)
                    if (pm != null && (bestPhoneMatch == null || pm.first > bestPhoneMatch.first)) {
                        bestPhone = p
                        bestPhoneMatch = pm
                    }
                }
                val best = max(nameMatch?.first ?: 0f, (bestPhoneMatch?.first ?: 0f) * 0.92f)
                if (best <= 0f) return@mapNotNull null
                val chosenPhone = bestPhone ?: c.phones.firstOrNull().orEmpty()
                val score = best + 45f + frecencyBoostLocked("contact:${c.lookupKey}", nowMs)
                UniversalSearchResult(
                    kind = UniversalSearchKind.CONTACT,
                    id = c.lookupKey,
                    title = c.displayName,
                    subtitle = chosenPhone,
                    extra = chosenPhone,
                    contactId = c.contactId,
                    score = score,
                    titleSpans = nameMatch?.second ?: emptyList(),
                    subtitleSpans = bestPhoneMatch?.second ?: emptyList(),
                )
            }.sortedByDescending { it.score }.take(limitPerGroup)

            val hubHits = hubDocs.values.mapNotNull { h ->
                val tm = matchSimple(h.title, q)
                val bm = matchSimple(h.body, q)
                val am = matchSimple(h.appName, q)
                val cm = matchPhoneSimple(h.contactAddress, q) ?: matchSimple(h.contactAddress, q)
                val sm = matchSimple(h.smartCode, q)
                val best = maxOf(
                    tm?.first ?: 0f,
                    (sm?.first ?: 0f) * 0.98f,
                    (cm?.first ?: 0f) * 0.90f,
                    (am?.first ?: 0f) * 0.85f,
                    (bm?.first ?: 0f) * 0.80f,
                )
                if (best <= 0f) return@mapNotNull null
                val bonus = (if (!h.isRead) 18f else 0f) + (if (h.isPriority) 10f else 0f)
                val score = best + 20f + bonus + frecencyBoostLocked("hub:${h.id}", nowMs)
                val displayTitle = h.title.ifEmpty { h.appName }
                val tSpans = if (h.title.isNotEmpty()) tm?.second else am?.second
                UniversalSearchResult(
                    kind = UniversalSearchKind.HUB,
                    id = h.id,
                    title = displayTitle,
                    subtitle = h.body,
                    extra = h.appName,
                    timestampMs = h.timestampMs,
                    categoryOrdinal = h.categoryOrdinal,
                    isRead = h.isRead,
                    score = score,
                    titleSpans = tSpans ?: emptyList(),
                    subtitleSpans = bm?.second ?: emptyList(),
                )
            }.sortedByDescending { it.score }.take(limitPerGroup)

            val settingHits = settings.mapNotNull { s ->
                val tm = matchSimple(s.title, q)
                val sm = matchSimple(s.summary, q)
                val km = matchSimple(s.keywords, q)
                val best = maxOf(
                    tm?.first ?: 0f,
                    (km?.first ?: 0f) * 0.88f,
                    (sm?.first ?: 0f) * 0.82f,
                )
                if (best <= 0f) return@mapNotNull null
                val score = best + 30f + frecencyBoostLocked("setting:${s.id}", nowMs)
                UniversalSearchResult(
                    kind = UniversalSearchKind.SETTING,
                    id = s.id,
                    title = s.title,
                    subtitle = s.summary,
                    extra = s.keywords,
                    score = score,
                    titleSpans = tm?.second ?: emptyList(),
                    subtitleSpans = sm?.second ?: emptyList(),
                )
            }.sortedByDescending { it.score }.take(limitPerGroup)

            appHits + contactHits + hubHits + settingHits
        }

        fun searchHub(query: String, limit: Int): List<HubSearchHit> = rwLock.read {
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isEmpty()) return@read emptyList()

            data class Ranked(
                val bucket: Int,
                val timestampMs: Long,
                val unread: Boolean,
                val hit: HubSearchHit,
            )

            hubDocs.values.mapNotNull { h ->
                val tm = matchSimple(h.title, q)
                val bm = matchSimple(h.body, q)
                val am = matchSimple(h.appName, q)
                val cm = matchPhoneSimple(h.contactAddress, q) ?: matchSimple(h.contactAddress, q)
                val sm = matchSimple(h.smartCode, q)
                val headerBest = maxOf(
                    tm?.first ?: 0f,
                    sm?.first ?: 0f,
                    cm?.first ?: 0f,
                    am?.first ?: 0f,
                )
                val bodyBest = bm?.first ?: 0f
                val bucket = when {
                    headerBest >= 1000f -> 5
                    headerBest >= 800f -> 4
                    headerBest > 0f || bodyBest >= 800f -> 3
                    bodyBest > 0f -> 2
                    else -> return@mapNotNull null
                }
                val score = max(headerBest, bodyBest * 0.9f) + (if (!h.isRead) 10f else 0f)
                Ranked(
                    bucket = bucket,
                    timestampMs = h.timestampMs,
                    unread = !h.isRead,
                    hit = HubSearchHit(
                        id = h.id,
                        score = score,
                        titleSpans = tm?.second ?: emptyList(),
                        bodySpans = bm?.second ?: emptyList(),
                    ),
                )
            }.sortedWith(
                compareByDescending<Ranked> { it.bucket }
                    .thenByDescending { it.timestampMs }
                    .thenByDescending { it.unread }
                    .thenByDescending { it.hit.score },
            ).take(limit).map { it.hit }
        }

        private fun decayedScore(score: Float, lastMs: Long, nowMs: Long): Float {
            if (!score.isFinite() || score <= 0f) return 0f
            val elapsed = max(0L, nowMs - lastMs).toFloat()
            return score * 2f.pow(-elapsed / HALF_LIFE_MS)
        }

        private fun frecencyBoostLocked(targetKey: String, nowMs: Long): Float {
            val rec = frecency[targetKey] ?: return 0f
            val d = decayedScore(rec.score, rec.lastMs, nowMs)
            return if (d <= 0f) 0f else W_FRECENCY * ln(1f + d)
        }

        private fun matchSimple(text: String, normQuery: String): Pair<Float, List<HighlightRange>>? {
            if (text.isEmpty() || normQuery.isEmpty()) return null
            val idx = text.indexOf(normQuery, ignoreCase = true)
            if (idx < 0) return null
            val end = min(text.length, idx + normQuery.length)
            val score = when {
                idx == 0 && end == text.length -> 1000f
                idx == 0 -> 860f
                else -> 500f
            }
            return score to listOf(HighlightRange(idx, end))
        }

        private fun matchPhoneSimple(rawPhone: String, normQuery: String): Pair<Float, List<HighlightRange>>? {
            if (rawPhone.isEmpty() || normQuery.isEmpty()) return null
            if (!normQuery.all { it in '0'..'9' }) return null
            val digitPositions = ArrayList<Int>(rawPhone.length)
            val digits = StringBuilder(rawPhone.length)
            for (i in rawPhone.indices) {
                val c = rawPhone[i]
                if (c in '0'..'9') {
                    digits.append(c)
                    digitPositions.add(i)
                }
            }
            val pos = digits.indexOf(normQuery)
            if (pos < 0) return null
            val startUtf16 = digitPositions[pos]
            val endUtf16 = digitPositions[pos + normQuery.length - 1] + 1
            val score = if (pos == 0 && normQuery.length == digits.length) 1000f else 620f
            return score to listOf(HighlightRange(startUtf16, endUtf16))
        }
    }
}
