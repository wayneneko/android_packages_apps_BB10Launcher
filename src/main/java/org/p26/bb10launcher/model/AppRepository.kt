/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.p26.bb10launcher.LauncherActivity
import org.p26.bb10launcher.util.IconLoader
import org.p26.bb10launcher.util.IconPackManager
import java.text.Collator
import java.util.UUID

/**
 * Single source of truth for all installed launchable apps, flat App Grid pages, folders,
 * hidden apps, and unread badge state (fed by BlackBerry Hub in Phase 3).
 */
class AppRepository(
    private val context: Context,
    private val prefs: LauncherPrefs,
    private val storage: WorkspaceStorage,
    private val iconLoader: IconLoader,
) {
    // Single-threaded IO dispatcher guarantees strictly ordered workspace persistence
    private val ioDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val iconWarmupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val userManager = context.getSystemService(UserManager::class.java)

    private val _allApps = MutableStateFlow<List<AppEntry>>(emptyList())
    val allApps: StateFlow<List<AppEntry>> = _allApps.asStateFlow()

    private val _pages = MutableStateFlow<List<GridPage>>(emptyList())
    val pages: StateFlow<List<GridPage>> = _pages.asStateFlow()

    private val _unreadPackages = MutableStateFlow<Set<String>>(emptySet())
    val unreadPackages: StateFlow<Set<String>> = _unreadPackages.asStateFlow()

    private val _iconGeneration = MutableStateFlow(0)
    val iconGeneration: StateFlow<Int> = _iconGeneration.asStateFlow()

    var onActiveIconPackUpdated: (() -> Unit)? = null

    private var started = false
    private var hasLoadedOnce = false
    private val lock = Any()

    private val launcherCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            iconLoader.evictPackage(packageName)
            val activePack = iconLoader.activeIconPackPackage ?: prefs.iconPackPackage
            if (activePack != null &&
                packageName == activePack &&
                !IconPackManager.isPackageInstalledAndEnabled(context, activePack)
            ) {
                prefs.iconPackPackage = null
                if (iconLoader.activeIconPackPackage != null) {
                    iconLoader.setIconPack(null, forceReload = true)
                    notifyIconsInvalidated()
                    onActiveIconPackUpdated?.invoke()
                }
            }
            reloadApps()
        }

        override fun onPackageAdded(packageName: String, user: UserHandle) {
            val activePack = prefs.iconPackPackage
            if (activePack != null && packageName == activePack) {
                iconLoader.setIconPack(activePack, forceReload = true)
                notifyIconsInvalidated()
                onActiveIconPackUpdated?.invoke()
            }
            reloadApps()
        }

        override fun onPackageChanged(packageName: String, user: UserHandle) {
            iconLoader.evictPackage(packageName)
            val activePack = iconLoader.activeIconPackPackage ?: prefs.iconPackPackage
            if (activePack != null && packageName == activePack) {
                if (IconPackManager.isPackageInstalledAndEnabled(context, activePack)) {
                    iconLoader.setIconPack(activePack, forceReload = true)
                    notifyIconsInvalidated()
                    onActiveIconPackUpdated?.invoke()
                } else {
                    prefs.iconPackPackage = null
                    if (iconLoader.activeIconPackPackage != null) {
                        iconLoader.setIconPack(null, forceReload = true)
                        notifyIconsInvalidated()
                        onActiveIconPackUpdated?.invoke()
                    }
                }
            }
            reloadApps()
        }

        override fun onPackagesAvailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) {
            packageNames.forEach { iconLoader.evictPackage(it) }
            val activePack = prefs.iconPackPackage
            if (activePack != null && packageNames.contains(activePack)) {
                iconLoader.setIconPack(activePack, forceReload = true)
                notifyIconsInvalidated()
                onActiveIconPackUpdated?.invoke()
            }
            reloadApps()
        }

        override fun onPackagesUnavailable(
            packageNames: Array<out String>,
            user: UserHandle,
            replacing: Boolean,
        ) {
            packageNames.forEach { iconLoader.evictPackage(it) }
            val activePack = iconLoader.activeIconPackPackage ?: prefs.iconPackPackage
            if (!replacing &&
                activePack != null &&
                packageNames.contains(activePack) &&
                !IconPackManager.isPackageInstalledAndEnabled(context, activePack)
            ) {
                prefs.iconPackPackage = null
                if (iconLoader.activeIconPackPackage != null) {
                    iconLoader.setIconPack(null, forceReload = true)
                    notifyIconsInvalidated()
                    onActiveIconPackUpdated?.invoke()
                }
            }
            reloadApps()
        }
    }

    fun start() {
        if (started) return
        started = true
        launcherApps.registerCallback(launcherCallback, mainHandler)
        reloadApps()
    }

    fun reloadApps() {
        scope.launch {
            val installed = queryInstalledApps()
            val installedByKey = installed.associateBy { it.key }
            val hidden = prefs.hiddenAppKeys
            val capacity = prefs.gridSpec.capacity

            val rebuilt: List<GridPage>
            synchronized(lock) {
                rebuilt = reconcileWorkspaceLocked(installed, installedByKey, hidden, capacity)
                hasLoadedOnce = true
                _allApps.value = installed
                _pages.value = rebuilt
            }
            storage.save(rebuilt)

            // Pre-warm app & folder icon caches in CPU memory off the UI thread so first swipe is 60fps
            iconWarmupScope.launch {
                for (entry in installed) {
                    iconLoader.getAppIcon(entry)
                }
                for (page in rebuilt) {
                    for (item in page.items) {
                        if (item is LauncherItem.FolderItem) {
                            iconLoader.createFolderPreview(item)
                        }
                    }
                }
            }
        }
    }

    fun refreshForGridSpecChange() {
        scope.launch {
            val capacity = prefs.gridSpec.capacity
            val normalized: List<GridPage>
            synchronized(lock) {
                val currentItems = _pages.value.map { it.items.toMutableList() }.toMutableList()
                normalized = normalizePages(currentItems, capacity)
                _pages.value = normalized
            }
            storage.save(normalized)
        }
    }

    fun updateUnreadPackages(packages: Set<String>) {
        _unreadPackages.value = packages
    }

    /**
     * Emits an icon-invalidation generation tick and pre-warms all app icons off the UI thread
     * whenever the active Icon Pack or dynamic `<calendar>` day changes.
     */
    fun notifyIconsInvalidated() {
        _iconGeneration.value = _iconGeneration.value + 1
        val snapshot = _allApps.value
        val pageSnapshot = _pages.value
        if (snapshot.isNotEmpty()) {
            iconWarmupScope.launch {
                for (entry in snapshot) {
                    iconLoader.getAppIcon(entry)
                }
                for (page in pageSnapshot) {
                    for (item in page.items) {
                        if (item is LauncherItem.FolderItem) {
                            iconLoader.createFolderPreview(item)
                        }
                    }
                }
            }
        }
    }

    fun getFolderById(folderId: String): LauncherItem.FolderItem? {
        for (page in _pages.value) {
            for (item in page.items) {
                if (item is LauncherItem.FolderItem && item.folderId == folderId) {
                    return item
                }
            }
        }
        return null
    }

    fun findFolderPageIndex(folderId: String): Int {
        _pages.value.forEachIndexed { idx, page ->
            if (page.items.any { it is LauncherItem.FolderItem && it.folderId == folderId }) {
                return idx
            }
        }
        return 0
    }

    fun ensureTrailingDropPage(): Int {
        synchronized(lock) {
            val current = _pages.value
            if (current.isNotEmpty() && current.last().items.isEmpty()) {
                return current.lastIndex
            }
            val updated = current + GridPage(current.size, emptyList())
            _pages.value = updated
            return updated.lastIndex
        }
    }

    fun trimEmptyPages() {
        val snapshotToSave: List<GridPage>?
        synchronized(lock) {
            val nonEmpty = _pages.value
                .filter { it.items.isNotEmpty() }
                .mapIndexed { idx, page -> page.copy(pageIndex = idx) }
            val finalPages = if (nonEmpty.isEmpty()) listOf(GridPage(0, emptyList())) else nonEmpty
            if (finalPages != _pages.value) {
                _pages.value = finalPages
                snapshotToSave = finalPages
            } else {
                snapshotToSave = null
            }
        }
        if (snapshotToSave != null) {
            scope.launch { storage.save(snapshotToSave) }
        }
    }

    fun moveItem(fromPage: Int, fromIndex: Int, toPage: Int, toIndex: Int): Boolean {
        synchronized(lock) {
            val capacity = prefs.gridSpec.capacity
            val mutablePages = _pages.value.map { it.items.toMutableList() }.toMutableList()
            if (fromPage !in mutablePages.indices) return false
            val srcList = mutablePages[fromPage]
            if (fromIndex !in srcList.indices) return false

            while (toPage >= mutablePages.size) {
                mutablePages.add(mutableListOf())
            }

            val item = srcList.removeAt(fromIndex)
            val dstList = mutablePages[toPage]
            val clampedTarget = toIndex.coerceIn(0, dstList.size)
            dstList.add(clampedTarget, item)

            var pageIdx = toPage
            while (pageIdx < mutablePages.size && mutablePages[pageIdx].size > capacity) {
                val overflow = mutablePages[pageIdx].removeAt(mutablePages[pageIdx].lastIndex)
                if (pageIdx + 1 >= mutablePages.size) {
                    mutablePages.add(mutableListOf())
                }
                mutablePages[pageIdx + 1].add(0, overflow)
                pageIdx++
            }

            commitPagesLocked(mutablePages, trimEmpty = true)
            return true
        }
    }

    fun createFolder(
        fromPage: Int,
        fromIndex: Int,
        targetPage: Int,
        targetIndex: Int,
        defaultTitle: String,
    ): LauncherItem.FolderItem? {
        synchronized(lock) {
            val mutablePages = _pages.value.map { it.items.toMutableList() }.toMutableList()
            if (fromPage !in mutablePages.indices || targetPage !in mutablePages.indices) return null
            if (fromPage == targetPage && fromIndex == targetIndex) return null

            val dragged = mutablePages[fromPage].getOrNull(fromIndex) as? LauncherItem.AppItem
                ?: return null
            val target = mutablePages[targetPage].getOrNull(targetIndex) as? LauncherItem.AppItem
                ?: return null

            val newFolder = LauncherItem.FolderItem(
                folderId = UUID.randomUUID().toString(),
                title = defaultTitle,
                apps = listOf(target, dragged),
            )

            mutablePages[targetPage][targetIndex] = newFolder
            mutablePages[fromPage].removeAt(fromIndex)

            commitPagesLocked(mutablePages, trimEmpty = true)
            return newFolder
        }
    }

    fun addAppToFolder(
        fromPage: Int,
        fromIndex: Int,
        targetPage: Int,
        targetFolderIndex: Int,
    ): Boolean {
        synchronized(lock) {
            val mutablePages = _pages.value.map { it.items.toMutableList() }.toMutableList()
            if (fromPage !in mutablePages.indices || targetPage !in mutablePages.indices) return false
            val dragged = mutablePages[fromPage].getOrNull(fromIndex) as? LauncherItem.AppItem
                ?: return false
            val folder = mutablePages[targetPage].getOrNull(targetFolderIndex) as? LauncherItem.FolderItem
                ?: return false

            if (folder.apps.any { it.appKey == dragged.appKey }) return false

            mutablePages[targetPage][targetFolderIndex] = folder.copy(apps = folder.apps + dragged)
            mutablePages[fromPage].removeAt(fromIndex)

            commitPagesLocked(mutablePages, trimEmpty = true)
            return true
        }
    }

    fun renameFolder(folderId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        synchronized(lock) {
            val mutablePages = _pages.value.map { it.items.toMutableList() }.toMutableList()
            var changed = false
            for (page in mutablePages) {
                for (i in page.indices) {
                    val item = page[i]
                    if (item is LauncherItem.FolderItem && item.folderId == folderId) {
                        page[i] = item.copy(title = trimmed)
                        changed = true
                    }
                }
            }
            if (changed) commitPagesLocked(mutablePages, trimEmpty = false)
        }
    }

    fun moveAppOutOfFolder(folderId: String, appKey: String, preferredPage: Int): Boolean {
        synchronized(lock) {
            val capacity = prefs.gridSpec.capacity
            val mutablePages = _pages.value.map { it.items.toMutableList() }.toMutableList()
            var extracted: LauncherItem.AppItem? = null

            outer@ for (pIdx in mutablePages.indices) {
                val page = mutablePages[pIdx]
                for (i in page.indices) {
                    val item = page[i]
                    if (item is LauncherItem.FolderItem && item.folderId == folderId) {
                        val remaining = item.apps.filterNot {
                            if (it.appKey == appKey) {
                                extracted = it
                                true
                            } else {
                                false
                            }
                        }
                        if (extracted == null) return false
                        if (remaining.isEmpty()) {
                            page.removeAt(i)
                        } else {
                            page[i] = item.copy(apps = remaining)
                        }
                        break@outer
                    }
                }
            }

            val appItem = extracted ?: return false
            val targetIdx = preferredPage.coerceIn(0, mutablePages.lastIndex.coerceAtLeast(0))
            if (mutablePages.isEmpty()) mutablePages.add(mutableListOf())

            if (mutablePages[targetIdx].size < capacity) {
                mutablePages[targetIdx].add(appItem)
            } else {
                appendToLastAvailablePage(mutablePages, appItem, capacity)
            }

            commitPagesLocked(mutablePages, trimEmpty = true)
            return true
        }
    }

    fun hideApp(appKey: String) {
        prefs.addHiddenApp(appKey)
        reloadApps()
    }

    fun unhideApp(appKey: String) {
        prefs.removeHiddenApp(appKey)
        reloadApps()
    }

    fun resetLayout() {
        synchronized(lock) {
            hasLoadedOnce = false
            storage.clear()
        }
        reloadApps()
    }

    private fun commitPagesLocked(mutablePages: MutableList<MutableList<LauncherItem>>, trimEmpty: Boolean) {
        val cleaned: List<List<LauncherItem>> = if (trimEmpty) {
            val nonEmpty = mutablePages.filter { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) listOf(emptyList()) else nonEmpty
        } else {
            if (mutablePages.isEmpty()) listOf(emptyList()) else mutablePages
        }
        val gridPages = cleaned.mapIndexed { idx, items -> GridPage(idx, items.toList()) }
        _pages.value = gridPages
        scope.launch {
            storage.save(gridPages)
        }
    }

    private fun queryInstalledApps(): List<AppEntry> {
        val myPackage = context.packageName
        val profiles = try {
            launcherApps.profiles.takeIf { it.isNotEmpty() } ?: userManager.userProfiles
        } catch (_: Exception) {
            listOf(Process.myUserHandle())
        }

        val entries = mutableListOf<AppEntry>()
        for (user in profiles) {
            val serial = userManager.getSerialNumberForUser(user)
            val activities = try {
                launcherApps.getActivityList(null, user)
            } catch (_: Exception) {
                emptyList()
            }
            for (info in activities) {
                if (info.componentName.packageName == myPackage &&
                    (info.componentName.className == LauncherActivity::class.java.name ||
                        user != Process.myUserHandle())
                ) {
                    continue
                }
                val appFlags = info.applicationInfo.flags
                val isSystem = (appFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                entries.add(
                    AppEntry(
                        componentName = info.componentName,
                        userHandle = user,
                        userSerial = serial,
                        label = info.label?.toString()?.trim().orEmpty().ifEmpty { info.componentName.packageName },
                        isSystemApp = isSystem,
                    ),
                )
            }
        }

        val collator = Collator.getInstance()
        entries.sortWith { a, b -> collator.compare(a.label, b.label) }
        return entries
    }

    private fun reconcileWorkspaceLocked(
        installed: List<AppEntry>,
        installedByKey: Map<String, AppEntry>,
        hiddenKeys: Set<String>,
        capacity: Int,
    ): List<GridPage> {
        val visibleByKey = installedByKey.filterKeys { it !in hiddenKeys }

        // Prefer live in-memory pages once initialized so concurrent UI edits are never
        // overwritten by an older disk snapshot; only read from disk on cold start / reset.
        val sourceSlots: List<List<WorkspaceStorage.StoredSlot>>? = if (hasLoadedOnce) {
            _pages.value.map { page ->
                page.items.map { item ->
                    when (item) {
                        is LauncherItem.AppItem -> WorkspaceStorage.StoredSlot.App(item.appKey)
                        is LauncherItem.FolderItem -> WorkspaceStorage.StoredSlot.Folder(
                            folderId = item.folderId,
                            title = item.title,
                            appKeys = item.apps.map { it.appKey },
                        )
                    }
                }
            }
        } else {
            storage.load()?.pages
        }

        if (sourceSlots == null) {
            val visibleApps = installed.filter { it.key !in hiddenKeys }
            val pages = mutableListOf<MutableList<LauncherItem>>()
            for (entry in visibleApps) {
                appendToLastAvailablePage(pages, LauncherItem.AppItem(entry.key, entry), capacity)
            }
            if (pages.isEmpty()) pages.add(mutableListOf())
            return pages.mapIndexed { idx, items -> GridPage(idx, items) }
        }

        val placedKeys = mutableSetOf<String>()
        val pages = mutableListOf<MutableList<LauncherItem>>()

        for (storedPage in sourceSlots) {
            val pageItems = mutableListOf<LauncherItem>()
            for (slot in storedPage) {
                when (slot) {
                    is WorkspaceStorage.StoredSlot.App -> {
                        val entry = visibleByKey[slot.appKey]
                        if (entry != null && placedKeys.add(entry.key)) {
                            pageItems.add(LauncherItem.AppItem(entry.key, entry))
                        }
                    }
                    is WorkspaceStorage.StoredSlot.Folder -> {
                        val folderApps = mutableListOf<LauncherItem.AppItem>()
                        for (appKey in slot.appKeys) {
                            val entry = visibleByKey[appKey]
                            if (entry != null && placedKeys.add(entry.key)) {
                                folderApps.add(LauncherItem.AppItem(entry.key, entry))
                            }
                        }
                        if (folderApps.isNotEmpty()) {
                            pageItems.add(
                                LauncherItem.FolderItem(
                                    folderId = slot.folderId,
                                    title = slot.title,
                                    apps = folderApps,
                                ),
                            )
                        }
                    }
                }
            }
            if (pageItems.isNotEmpty()) {
                pages.add(pageItems)
            }
        }

        val normalizedMutable = normalizePagesMutable(pages, capacity)

        for (entry in installed) {
            if (entry.key !in hiddenKeys && placedKeys.add(entry.key)) {
                appendToLastAvailablePage(
                    normalizedMutable,
                    LauncherItem.AppItem(entry.key, entry),
                    capacity,
                )
            }
        }

        if (normalizedMutable.isEmpty()) normalizedMutable.add(mutableListOf())
        return normalizedMutable.mapIndexed { idx, items -> GridPage(idx, items.toList()) }
    }

    private fun normalizePages(
        pages: MutableList<MutableList<LauncherItem>>,
        capacity: Int,
    ): List<GridPage> {
        val norm = normalizePagesMutable(pages, capacity)
        if (norm.isEmpty()) norm.add(mutableListOf())
        return norm.mapIndexed { idx, items -> GridPage(idx, items.toList()) }
    }

    private fun normalizePagesMutable(
        pages: MutableList<MutableList<LauncherItem>>,
        capacity: Int,
    ): MutableList<MutableList<LauncherItem>> {
        val result = mutableListOf<MutableList<LauncherItem>>()
        for (page in pages) {
            if (page.isEmpty()) continue
            var idx = 0
            while (idx < page.size) {
                val end = (idx + capacity).coerceAtMost(page.size)
                result.add(page.subList(idx, end).toMutableList())
                idx = end
            }
        }
        return result
    }

    private fun appendToLastAvailablePage(
        pages: MutableList<MutableList<LauncherItem>>,
        item: LauncherItem,
        capacity: Int,
    ) {
        if (pages.isEmpty() || pages.last().size >= capacity) {
            pages.add(mutableListOf(item))
        } else {
            pages.last().add(item)
        }
    }
}
