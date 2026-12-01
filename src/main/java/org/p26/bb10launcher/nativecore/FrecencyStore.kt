/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.nativecore

import android.content.Context
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.pow

/**
 * Thread-safe persistent Frecency store (`bb10_search_frecency_v1.json`) backed by [AtomicFile]
 * on a dedicated single-thread IO dispatcher.
 *
 * Updates [BB10NativeCore] synchronously on click (`0ms` search visibility lag) and debounces
 * JSON disk writes by [PERSIST_DEBOUNCE_MS] (`500ms`).
 */
class FrecencyStore(context: Context) {

    private val appContext: Context = context.applicationContext
    private val serialIo = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serialIo)

    private val stateLock = Any()
    private val entries = LinkedHashMap<String, FrecencyRecord>()
    private val pendingClicksBeforeLoad = ArrayList<Pair<String, Long>>()
    private var initialLoadCompleted = false
    private var persistJob: Job? = null
    private var lastClickKey: String = ""
    private var lastClickUptimeMs: Long = -1000L

    private val atomicFile: AtomicFile
        get() = AtomicFile(File(appContext.filesDir, FILE_NAME))

    /**
     * Asynchronously reads persisted frecency entries from `bb10_search_frecency_v1.json` on the
     * single-thread IO coroutine and synchronizes them into [BB10NativeCore].
     *
     * Any clicks recorded via [recordClick] while disk load is in flight are preserved and merged
     * cleanly onto the loaded baseline.
     */
    fun loadIntoNative() {
        scope.launch {
            loadFromDiskAndSyncLocked()
        }
    }

    /**
     * Records a search click / item launch immediately in [BB10NativeCore] and schedules a
     * debounced (`500ms`) atomic JSON write to disk.
     */
    fun recordClick(targetKey: String) {
        val cleaned = targetKey.trim()
        if (cleaned.isEmpty()) return

        val uptimeNow = SystemClock.uptimeMillis()
        synchronized(stateLock) {
            if (cleaned == lastClickKey && uptimeNow - lastClickUptimeMs in 0..25L) {
                return
            }
            lastClickKey = cleaned
            lastClickUptimeMs = uptimeNow
        }

        val nowMs = System.currentTimeMillis()
        val (newScore, lastMs) = BB10NativeCore.recordFrecency(cleaned, nowMs)

        synchronized(stateLock) {
            if (!initialLoadCompleted) {
                pendingClicksBeforeLoad.add(cleaned to nowMs)
            }
            entries[cleaned] = FrecencyRecord(cleaned, newScore, lastMs)
            scheduleDebouncedPersistLocked()
        }
    }

    /**
     * Forces an immediate flush on the single-thread IO coroutine if any updates are pending.
     */
    fun flushAsync() {
        scope.launch {
            val snapshot = synchronized(stateLock) {
                persistJob?.cancel()
                persistJob = null
                pruneAndSnapshotLocked(System.currentTimeMillis())
            }
            writeSnapshotToAtomicFile(snapshot)
        }
    }

    private fun scheduleDebouncedPersistLocked() {
        persistJob?.cancel()
        persistJob = scope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            val snapshot = synchronized(stateLock) {
                persistJob = null
                pruneAndSnapshotLocked(System.currentTimeMillis())
            }
            writeSnapshotToAtomicFile(snapshot)
        }
    }

    private fun loadFromDiskAndSyncLocked() {
        val diskRecords = readFromAtomicFile()
        var needsImmediatePersist = false

        val mergedList = synchronized(stateLock) {
            if (initialLoadCompleted) {
                return
            }
            val merged = LinkedHashMap<String, FrecencyRecord>(diskRecords.size + pendingClicksBeforeLoad.size)
            for (rec in diskRecords) {
                if (rec.targetKey.isNotEmpty() && rec.score.isFinite() && rec.score > MIN_SCORE_THRESHOLD) {
                    merged[rec.targetKey] = rec
                }
            }
            if (pendingClicksBeforeLoad.isNotEmpty()) {
                for ((clickKey, clickMs) in pendingClicksBeforeLoad) {
                    val prev = merged[clickKey]
                    val decayed = if (prev != null) {
                        decayedScore(prev.score, prev.lastMs, clickMs)
                    } else {
                        0f
                    }
                    merged[clickKey] = FrecencyRecord(clickKey, decayed + 1f, clickMs)
                }
                pendingClicksBeforeLoad.clear()
                needsImmediatePersist = true
            }
            entries.clear()
            entries.putAll(merged)
            initialLoadCompleted = true
            pruneAndSnapshotLocked(System.currentTimeMillis())
        }

        BB10NativeCore.loadFrecency(mergedList)
        if (needsImmediatePersist) {
            writeSnapshotToAtomicFile(mergedList)
        }
    }

    private fun pruneAndSnapshotLocked(nowMs: Long): List<FrecencyRecord> {
        if (entries.isEmpty()) return emptyList()
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val rec = iter.next().value
            if (!rec.score.isFinite() || decayedScore(rec.score, rec.lastMs, nowMs) < MIN_SCORE_THRESHOLD) {
                iter.remove()
            }
        }
        if (entries.size <= MAX_STORED_ENTRIES) {
            return entries.values.toList()
        }
        val trimmed = entries.values
            .sortedByDescending { decayedScore(it.score, it.lastMs, nowMs) }
            .take(MAX_STORED_ENTRIES)
        entries.clear()
        for (rec in trimmed) {
            entries[rec.targetKey] = rec
        }
        return trimmed
    }

    private fun readFromAtomicFile(): List<FrecencyRecord> {
        val af = atomicFile
        if (!af.baseFile.exists()) return emptyList()
        return try {
            val bytes = af.readFully()
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            val arr = root.optJSONArray("entries") ?: return emptyList()
            val out = ArrayList<FrecencyRecord>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key", "").trim()
                val score = obj.optDouble("score", 0.0).toFloat()
                val lastMs = obj.optLong("lastMs", 0L)
                if (key.isNotEmpty() && score.isFinite() && score > MIN_SCORE_THRESHOLD && lastMs > 0L) {
                    out.add(FrecencyRecord(key, score, lastMs))
                }
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "Failed reading $FILE_NAME, starting with empty frecency state", e)
            emptyList()
        }
    }

    private fun writeSnapshotToAtomicFile(snapshot: List<FrecencyRecord>) {
        val af = atomicFile
        var stream: FileOutputStream? = null
        try {
            val arr = JSONArray()
            for (rec in snapshot) {
                if (!rec.score.isFinite() || rec.score <= 0f) continue
                val obj = JSONObject()
                obj.put("key", rec.targetKey)
                obj.put("score", rec.score.toDouble())
                obj.put("lastMs", rec.lastMs)
                arr.put(obj)
            }
            val root = JSONObject()
            root.put("version", SCHEMA_VERSION)
            root.put("entries", arr)

            stream = af.startWrite()
            stream.write(root.toString().toByteArray(Charsets.UTF_8))
            af.finishWrite(stream)
        } catch (e: Exception) {
            if (stream != null) {
                af.failWrite(stream)
            }
            Log.e(TAG, "Failed persisting $FILE_NAME", e)
        }
    }

    private fun decayedScore(score: Float, lastMs: Long, nowMs: Long): Float {
        if (!score.isFinite() || score <= 0f) return 0f
        val elapsedMs = max(0L, nowMs - lastMs).toFloat()
        return score * 2f.pow(-elapsedMs / HALF_LIFE_MS)
    }

    companion object {
        private const val TAG = "FrecencyStore"
        private const val FILE_NAME = "bb10_search_frecency_v1.json"
        private const val SCHEMA_VERSION = 1
        private const val PERSIST_DEBOUNCE_MS = 500L
        private const val HALF_LIFE_MS = 72f * 3600f * 1000f
        private const val MIN_SCORE_THRESHOLD = 0.005f
        private const val MAX_STORED_ENTRIES = 1024
    }
}
