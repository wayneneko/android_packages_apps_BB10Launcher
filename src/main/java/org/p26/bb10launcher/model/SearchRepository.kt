/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.hub.HubCategory
import org.p26.bb10launcher.nativecore.BB10NativeCore
import org.p26.bb10launcher.nativecore.FrecencyStore
import org.p26.bb10launcher.nativecore.HighlightRange
import org.p26.bb10launcher.nativecore.SearchAppDoc
import org.p26.bb10launcher.nativecore.SearchContactDoc
import org.p26.bb10launcher.nativecore.SearchSettingDoc
import org.p26.bb10launcher.nativecore.UniversalSearchKind

/**
 * Flattened, typed row model rendered by [org.p26.bb10launcher.ui.search.UniversalSearchOverlayView].
 */
sealed class UniversalSearchRow {
    abstract val stableId: String
    abstract val isActionable: Boolean

    data class SectionHeader(
        val kind: UniversalSearchKind,
        val title: String,
        val count: Int,
    ) : UniversalSearchRow() {
        override val stableId: String = "hdr:${kind.name}"
        override val isActionable: Boolean = false
    }

    data class AppRow(
        val entry: AppEntry,
        val label: String,
        val packageName: String,
        val score: Float,
        val titleSpans: List<HighlightRange>,
        val subtitleSpans: List<HighlightRange>,
        val frecencyKey: String,
    ) : UniversalSearchRow() {
        override val stableId: String = "app:${entry.key}"
        override val isActionable: Boolean = true
    }

    data class ContactRow(
        val lookupKey: String,
        val contactId: Long,
        val displayName: String,
        val phoneNumber: String,
        val score: Float,
        val titleSpans: List<HighlightRange>,
        val subtitleSpans: List<HighlightRange>,
        val frecencyKey: String,
    ) : UniversalSearchRow() {
        override val stableId: String = "contact:$lookupKey:$contactId"
        override val isActionable: Boolean = true
    }

    data class HubRow(
        val hubId: String,
        val category: HubCategory,
        val isRead: Boolean,
        val timestampMs: Long,
        val title: String,
        val snippet: String,
        val appName: String,
        val score: Float,
        val titleSpans: List<HighlightRange>,
        val subtitleSpans: List<HighlightRange>,
        val frecencyKey: String,
    ) : UniversalSearchRow() {
        override val stableId: String = "hub:$hubId"
        override val isActionable: Boolean = true
    }

    data class SettingRow(
        val settingId: String,
        val title: String,
        val summary: String,
        val score: Float,
        val titleSpans: List<HighlightRange>,
        val subtitleSpans: List<HighlightRange>,
        val frecencyKey: String,
    ) : UniversalSearchRow() {
        override val stableId: String = "setting:$settingId"
        override val isActionable: Boolean = true
    }
}

/**
 * Coordinates background indexing of Apps, System Contacts, BB10 Settings entries, and Frecency
 * state into [BB10NativeCore], while exposing a synchronous `< 0.6ms` zero-IO [queryUniversal] API
 * for Phase 5 Desktop Universal Search.
 */
class SearchRepository @JvmOverloads constructor(
    context: Context,
    private val appRepository: AppRepository,
    val frecencyStore: FrecencyStore = FrecencyStore(context),
) {
    private val appContext: Context = context.applicationContext
    private val serialIo = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serialIo)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appByKey: Map<String, AppEntry> = emptyMap()

    private val observerLock = Any()
    private var started = false
    private var contactsObserverRegistered = false
    private var hadSyncedContacts = false
    private var contactsSyncJob: Job? = null

    private val contactsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            scheduleContactsSync(debounceMs = CONTACTS_DEBOUNCE_MS)
        }
    }

    /**
     * Starts background synchronization of Frecency, Settings, Installed Apps, and System Contacts.
     * Safe to call multiple times (idempotent).
     */
    fun start() {
        synchronized(observerLock) {
            if (started) return
            started = true
        }

        // Prime fast lookup map immediately if AppRepository already loaded an initial snapshot.
        val currentApps = appRepository.allApps.value
        if (currentApps.isNotEmpty()) {
            appByKey = buildAppMap(currentApps)
        }

        frecencyStore.loadIntoNative()

        scope.launch {
            syncSettingsInternal()
        }

        scope.launch {
            appRepository.allApps.collect { apps ->
                syncAppsInternal(apps)
            }
        }

        refreshContactsIfPermitted()
    }

    /**
     * Unregisters the contacts [ContentObserver] when tearing down in tests or custom hosts.
     */
    fun stop() {
        synchronized(observerLock) {
            contactsSyncJob?.cancel()
            contactsSyncJob = null
            unregisterContactsObserverLocked()
        }
    }

    /**
     * Re-checks `READ_CONTACTS` permission, registers the debounced [ContentObserver] on
     * [ContactsContract.Contacts.CONTENT_URI] once permitted, and triggers a clean background sync
     * into [BB10NativeCore].
     */
    fun refreshContactsIfPermitted() {
        if (!hasContactsPermission()) {
            synchronized(observerLock) {
                contactsSyncJob?.cancel()
                contactsSyncJob = null
                unregisterContactsObserverLocked()
            }
            if (hadSyncedContacts) {
                scope.launch {
                    hadSyncedContacts = false
                    BB10NativeCore.syncContacts(emptyList())
                }
            }
            return
        }

        synchronized(observerLock) {
            ensureContactsObserverRegisteredLocked()
        }
        scheduleContactsSync(debounceMs = 0L)
    }

    /**
     * Re-indexes localized BB10 Settings entries (e.g., on system locale / configuration changes).
     */
    fun refreshSettingsEntries() {
        scope.launch {
            syncSettingsInternal()
        }
    }

    /**
     * Records an app launch in [FrecencyStore] and [BB10NativeCore] so frequently used apps
     * immediately rank first on single-letter physical keyboard queries.
     */
    fun recordAppLaunch(appKey: String) {
        val cleaned = appKey.trim()
        if (cleaned.isEmpty()) return
        val targetKey = if (cleaned.startsWith("app:")) {
            cleaned
        } else {
            BB10NativeCore.appFrecencyKey(cleaned)
        }
        frecencyStore.recordClick(targetKey)
    }

    fun recordAppLaunch(entry: AppEntry) {
        recordAppLaunch(entry.key)
    }

    /**
     * Records usage of any canonical search target key (`app:...`, `contact:...`, `hub:...`,
     * or `setting:...`) in [FrecencyStore] and [BB10NativeCore].
     */
    fun recordTargetUsed(targetKey: String) {
        val cleaned = targetKey.trim()
        if (cleaned.isEmpty()) return
        frecencyStore.recordClick(cleaned)
    }

    fun flushFrecencyAsync() {
        frecencyStore.flushAsync()
    }

    fun resolveApp(appKey: String): AppEntry? {
        return appByKey[appKey] ?: appRepository.allApps.value.firstOrNull { it.key == appKey }
    }

    fun hasContactsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CONTACTS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Executes a synchronous (`< 0.6ms`, zero SQLite / ContentProvider I/O) cross-source Universal
     * Search query against [BB10NativeCore], returning categorized section headers interleaved
     * with typed result rows.
     */
    @JvmOverloads
    fun queryUniversal(
        query: String,
        maxPerGroup: Int = DEFAULT_MAX_PER_GROUP,
    ): List<UniversalSearchRow> {
        if (query.isBlank() || maxPerGroup <= 0) return emptyList()

        val rawHits = BB10NativeCore.searchUniversal(
            query = query,
            nowMs = System.currentTimeMillis(),
            limitPerGroup = maxPerGroup,
        )
        if (rawHits.isEmpty()) return emptyList()

        val snapshotApps = appByKey
        val hubCategories = HubCategory.entries

        val appRows = ArrayList<UniversalSearchRow.AppRow>(maxPerGroup)
        val contactRows = ArrayList<UniversalSearchRow.ContactRow>(maxPerGroup)
        val hubRows = ArrayList<UniversalSearchRow.HubRow>(maxPerGroup)
        val settingRows = ArrayList<UniversalSearchRow.SettingRow>(maxPerGroup)

        for (hit in rawHits) {
            when (hit.kind) {
                UniversalSearchKind.APP -> {
                    val entry = snapshotApps[hit.id]
                        ?: appRepository.allApps.value.firstOrNull { it.key == hit.id }
                        ?: continue
                    appRows.add(
                        UniversalSearchRow.AppRow(
                            entry = entry,
                            label = hit.title.ifBlank { entry.label },
                            packageName = hit.subtitle.ifBlank { entry.packageName },
                            score = hit.score,
                            titleSpans = hit.titleSpans,
                            subtitleSpans = hit.subtitleSpans,
                            frecencyKey = hit.frecencyKey,
                        ),
                    )
                }

                UniversalSearchKind.CONTACT -> {
                    val phone = hit.subtitle.ifBlank { hit.extra }
                    contactRows.add(
                        UniversalSearchRow.ContactRow(
                            lookupKey = hit.id,
                            contactId = hit.contactId,
                            displayName = hit.title.ifBlank { phone },
                            phoneNumber = phone,
                            score = hit.score,
                            titleSpans = hit.titleSpans,
                            subtitleSpans = hit.subtitleSpans,
                            frecencyKey = hit.frecencyKey,
                        ),
                    )
                }

                UniversalSearchKind.HUB -> {
                    val category = hubCategories.getOrElse(hit.categoryOrdinal) {
                        HubCategory.SYSTEM
                    }
                    hubRows.add(
                        UniversalSearchRow.HubRow(
                            hubId = hit.id,
                            category = category,
                            isRead = hit.isRead,
                            timestampMs = hit.timestampMs,
                            title = hit.title,
                            snippet = hit.subtitle,
                            appName = hit.extra,
                            score = hit.score,
                            titleSpans = hit.titleSpans,
                            subtitleSpans = hit.subtitleSpans,
                            frecencyKey = hit.frecencyKey,
                        ),
                    )
                }

                UniversalSearchKind.SETTING -> {
                    settingRows.add(
                        UniversalSearchRow.SettingRow(
                            settingId = hit.id,
                            title = hit.title,
                            summary = hit.subtitle,
                            score = hit.score,
                            titleSpans = hit.titleSpans,
                            subtitleSpans = hit.subtitleSpans,
                            frecencyKey = hit.frecencyKey,
                        ),
                    )
                }
            }
        }

        val totalRows =
            (if (appRows.isNotEmpty()) appRows.size + 1 else 0) +
                (if (contactRows.isNotEmpty()) contactRows.size + 1 else 0) +
                (if (hubRows.isNotEmpty()) hubRows.size + 1 else 0) +
                (if (settingRows.isNotEmpty()) settingRows.size + 1 else 0)
        if (totalRows == 0) return emptyList()

        val out = ArrayList<UniversalSearchRow>(totalRows)
        if (appRows.isNotEmpty()) {
            out.add(
                UniversalSearchRow.SectionHeader(
                    kind = UniversalSearchKind.APP,
                    title = appContext.getString(R.string.universal_search_section_apps),
                    count = appRows.size,
                ),
            )
            out.addAll(appRows)
        }
        if (contactRows.isNotEmpty()) {
            out.add(
                UniversalSearchRow.SectionHeader(
                    kind = UniversalSearchKind.CONTACT,
                    title = appContext.getString(R.string.universal_search_section_contacts),
                    count = contactRows.size,
                ),
            )
            out.addAll(contactRows)
        }
        if (hubRows.isNotEmpty()) {
            out.add(
                UniversalSearchRow.SectionHeader(
                    kind = UniversalSearchKind.HUB,
                    title = appContext.getString(R.string.universal_search_section_hub),
                    count = hubRows.size,
                ),
            )
            out.addAll(hubRows)
        }
        if (settingRows.isNotEmpty()) {
            out.add(
                UniversalSearchRow.SectionHeader(
                    kind = UniversalSearchKind.SETTING,
                    title = appContext.getString(R.string.universal_search_section_settings),
                    count = settingRows.size,
                ),
            )
            out.addAll(settingRows)
        }
        return out
    }

    private fun syncAppsInternal(apps: List<AppEntry>) {
        appByKey = buildAppMap(apps)
        val docs = ArrayList<SearchAppDoc>(apps.size)
        for (entry in apps) {
            docs.add(
                SearchAppDoc(
                    key = entry.key,
                    label = entry.label,
                    packageName = entry.packageName,
                    userId = entry.userHandle.identifier,
                ),
            )
        }
        BB10NativeCore.syncApps(docs)
    }

    private fun buildAppMap(apps: List<AppEntry>): Map<String, AppEntry> {
        if (apps.isEmpty()) return emptyMap()
        val map = HashMap<String, AppEntry>(apps.size * 4 / 3 + 1)
        for (entry in apps) {
            map[entry.key] = entry
        }
        return map
    }

    private fun syncSettingsInternal() {
        val hubSection = appContext.getString(R.string.settings_section_hub)
        val hubSettingsWord = appContext.getString(R.string.hub_drawer_settings)
        val hubTitle = if (hubSection.endsWith(hubSettingsWord, ignoreCase = true)) {
            hubSection
        } else {
            "$hubSection · $hubSettingsWord"
        }
        val hubSummary = buildString {
            append(appContext.getString(R.string.settings_hub_notif_access))
            append(" · ")
            append(appContext.getString(R.string.settings_hub_include_sms))
            append(" · ")
            append(appContext.getString(R.string.settings_hub_retention))
        }

        val docs = listOf(
            SearchSettingDoc(
                id = SETTING_BB10_UI_MODE,
                title = appContext.getString(R.string.settings_bb10_ui_mode),
                summary = appContext.getString(R.string.settings_bb10_ui_mode_summary),
                keywords = "bb10 ui mode flow peek hub 模式 界面 状态栏 快捷设置 偷看 手势 lineageos 桌面 设置",
            ),
            SearchSettingDoc(
                id = SETTING_ICON_PACK,
                title = appContext.getString(R.string.settings_icon_pack),
                summary = appContext.getString(R.string.settings_icon_pack_default),
                keywords = "icon pack theme 图标包 换图标 主题 外观 adw nova lawnchair 桌面 设置",
            ),
            SearchSettingDoc(
                id = SETTING_GRID_SIZE,
                title = appContext.getString(R.string.settings_grid_size),
                summary = appContext.getString(R.string.settings_grid_5x4),
                keywords = "grid size layout 网格 排列 行列 图标 大小 5x4 4x4 5x5 4x5 passport 桌面 设置",
            ),
            SearchSettingDoc(
                id = SETTING_WALLPAPER,
                title = appContext.getString(R.string.menu_change_wallpaper),
                summary = appContext.getString(R.string.settings_change_wallpaper_summary),
                keywords = "壁纸 wallpaper 更换 背景 锁屏 桌面 主屏幕 设置",
            ),
            SearchSettingDoc(
                id = SETTING_HUB_SETTINGS,
                title = hubTitle,
                summary = hubSummary,
                keywords = "blackberry hub 通知 设置 短信 通话 历史 保留 屏蔽 notification access sms",
            ),
            SearchSettingDoc(
                id = SETTING_HIDDEN_APPS,
                title = appContext.getString(R.string.settings_hidden_apps),
                summary = appContext.getString(R.string.app_action_hide),
                keywords = "hidden apps 隐藏 应用 恢复 图标 桌面 设置",
            ),
            SearchSettingDoc(
                id = SETTING_DEFAULT_HOME,
                title = appContext.getString(R.string.settings_switch_default_home),
                summary = appContext.getString(R.string.settings_switch_default_home_summary),
                keywords = "default home 默认 桌面 主屏幕 主页 应用 launcher3 切换 设置",
            ),
        )
        BB10NativeCore.syncSettings(docs)
    }

    private fun scheduleContactsSync(debounceMs: Long) {
        synchronized(observerLock) {
            contactsSyncJob?.cancel()
            contactsSyncJob = scope.launch {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                if (!hasContactsPermission()) {
                    if (hadSyncedContacts) {
                        hadSyncedContacts = false
                        BB10NativeCore.syncContacts(emptyList())
                    }
                    return@launch
                }
                val docs = querySystemContacts()
                hadSyncedContacts = docs.isNotEmpty()
                BB10NativeCore.syncContacts(docs)
            }
        }
    }

    private fun ensureContactsObserverRegisteredLocked() {
        if (contactsObserverRegistered) return
        try {
            appContext.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                contactsObserver,
            )
            contactsObserverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering contacts ContentObserver", e)
        }
    }

    private fun unregisterContactsObserverLocked() {
        if (!contactsObserverRegistered) return
        contactsObserverRegistered = false
        try {
            appContext.contentResolver.unregisterContentObserver(contactsObserver)
        } catch (_: Exception) {
            // Ignore
        }
    }

    private class MutableContactAccumulator(
        val lookupKey: String,
        val contactId: Long,
        var displayName: String,
    ) {
        val phones = ArrayList<String>(2)
        val seenPhoneKeys = HashSet<String>(4)
    }

    private fun querySystemContacts(): List<SearchContactDoc> {
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val sortOrder =
            "${ContactsContract.CommonDataKinds.Phone.STARRED} DESC, " +
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE LOCALIZED ASC, " +
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, " +
                "${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"

        val grouped = LinkedHashMap<String, MutableContactAccumulator>(256)

        try {
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                sortOrder,
            )?.use { cursor ->
                val idxLookup = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val idxContactId = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val idxName = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
                val idxNumber = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (idxLookup < 0 || idxContactId < 0 || idxNumber < 0) {
                    return emptyList()
                }

                while (cursor.moveToNext()) {
                    val lookupKey = cursor.getString(idxLookup)?.trim().orEmpty()
                    if (lookupKey.isEmpty()) continue

                    val number = cursor.getString(idxNumber)?.trim().orEmpty()
                    if (number.isEmpty()) continue

                    val contactId = cursor.getLong(idxContactId)
                    val displayName = if (idxName >= 0) {
                        cursor.getString(idxName)?.trim().orEmpty()
                    } else {
                        ""
                    }

                    var acc = grouped[lookupKey]
                    if (acc == null) {
                        if (grouped.size >= MAX_INDEXED_CONTACTS) {
                            continue
                        }
                        acc = MutableContactAccumulator(
                            lookupKey = lookupKey,
                            contactId = contactId,
                            displayName = displayName,
                        )
                        grouped[lookupKey] = acc
                    } else if (acc.displayName.isEmpty() && displayName.isNotEmpty()) {
                        acc.displayName = displayName
                    }

                    if (acc.phones.size < MAX_PHONES_PER_CONTACT) {
                        val dedupKey = phoneDedupKey(number)
                        if (acc.seenPhoneKeys.add(dedupKey)) {
                            acc.phones.add(number)
                        }
                    }
                }
            }
        } catch (se: SecurityException) {
            Log.w(TAG, "READ_CONTACTS revoked while querying contacts", se)
            return emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying ContactsContract.CommonDataKinds.Phone", e)
            return emptyList()
        }

        if (grouped.isEmpty()) return emptyList()

        val result = ArrayList<SearchContactDoc>(grouped.size)
        for (acc in grouped.values) {
            if (acc.phones.isEmpty() && acc.displayName.isEmpty()) continue
            result.add(
                SearchContactDoc(
                    lookupKey = acc.lookupKey,
                    contactId = acc.contactId,
                    displayName = acc.displayName.ifEmpty { acc.phones.firstOrNull().orEmpty() },
                    phones = acc.phones,
                ),
            )
        }
        return result
    }

    private fun phoneDedupKey(rawNumber: String): String {
        val sb = StringBuilder(rawNumber.length)
        for (ch in rawNumber) {
            if (ch in '0'..'9') {
                sb.append(ch)
            }
        }
        if (sb.isEmpty()) return rawNumber
        return if (sb.length > 10) sb.substring(sb.length - 10) else sb.toString()
    }

    companion object {
        private const val TAG = "SearchRepository"
        private const val CONTACTS_DEBOUNCE_MS = 450L
        private const val MAX_PHONES_PER_CONTACT = 8

        const val MAX_INDEXED_CONTACTS = 3_000
        const val DEFAULT_MAX_PER_GROUP = 6

        const val SETTING_BB10_UI_MODE = "bb10_ui_mode"
        const val SETTING_ICON_PACK = "icon_pack"
        const val SETTING_GRID_SIZE = "grid_size"
        const val SETTING_WALLPAPER = "wallpaper"
        const val SETTING_HUB_SETTINGS = "hub_settings"
        const val SETTING_HIDDEN_APPS = "hidden_apps"
        const val SETTING_DEFAULT_HOME = "default_home"
    }
}
