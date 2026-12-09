/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.TaskInfo
import android.app.TaskStackListener
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.UserHandle
import android.util.Log
import android.util.LruCache
import android.view.View
import android.window.TaskSnapshot
import android.window.TaskSnapshotListener
import android.window.TaskSnapshotManager
import androidx.core.content.ContextCompat
import com.android.wm.shell.shared.GroupedTaskInfo
import com.android.wm.shell.shared.split.SplitBounds
import com.android.wm.shell.shared.split.SplitScreenConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.quickstep.BB10SystemUiBridge
import org.p26.bb10launcher.util.IconLoader
import org.p26.bb10launcher.util.SystemActions
import java.util.Collections
import kotlin.math.roundToInt

/**
 * Privileged system task & live window snapshot repository backing BB10 Active Frames.
 *
 * All IPC refreshes and removals execute on a single-threaded IO dispatcher to prevent
 * stale refresh emissions from resurrecting optimistically dismissed tasks.
 */
class RecentTasksRepository(
    private val context: Context,
    private val prefs: LauncherPrefs,
    private val iconLoader: IconLoader,
) {
    private data class CachedSnapshot(
        val snapshotId: Long,
        val bitmap: Bitmap,
        val topInsetPx: Int,
        val letterboxLeftPx: Int,
        val letterboxTopPx: Int,
        val letterboxRightPx: Int,
        val letterboxBottomPx: Int,
    )

    private val serialIo = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serialIo)
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val atm = ActivityTaskManager.getInstance()
    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val defaultFallbackColor = ContextCompat.getColor(context, R.color.bb10_card_preview_fallback)

    private val _tasks = MutableStateFlow<List<ActiveFrameTask>>(emptyList())
    val tasks: StateFlow<List<ActiveFrameTask>> = _tasks.asStateFlow()

    private val snapshotCache = object : LruCache<Int, CachedSnapshot>(24) {}
    private val labelCache = object : LruCache<String, String>(96) {}
    private val pendingRemovalTaskIds: MutableSet<Int> = Collections.synchronizedSet(HashSet())

    private val placeholderLock = Any()
    private var lastRealTasks: List<ActiveFrameTask> = emptyList()
    private var launchingPlaceholder: ActiveFrameTask? = null

    private val lifecycleLock = Any()
    private var refreshJob: Job? = null

    @Volatile
    private var modeEnabled = false
    private var listenersRegistered = false

    private data class RawRecentTaskEntry(
        val taskInfo: TaskInfo,
        val splitBounds: SplitBounds?,
    )

    private val shellTaskChangeCallback: () -> Unit = {
        if (modeEnabled) {
            scheduleRefresh(25L)
        }
    }

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskStackChanged() {
            if (!modeEnabled) return
            scheduleRefresh(45L)
        }

        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
            if (!modeEnabled) return
            scheduleRefresh(30L)
        }

        override fun onTaskRemoved(taskId: Int) {
            pendingRemovalTaskIds.remove(taskId)
            snapshotCache.remove(taskId)
            if (!modeEnabled) return
            scheduleRefresh(15L)
        }
    }

    private val snapshotListener = object : TaskSnapshotListener() {
        override fun onTaskSnapshotChanged(taskId: Int, snapshot: TaskSnapshot?) {
            if (snapshot != null) {
                try {
                    if (modeEnabled) {
                        cacheWrappedSnapshot(taskId, snapshot)
                    }
                } finally {
                    try {
                        snapshot.closeBuffer()
                    } catch (_: Exception) {
                    }
                }
            } else {
                snapshotCache.remove(taskId)
            }
            if (modeEnabled) {
                scheduleRefresh(10L)
            }
        }

        override fun onTaskSnapshotReleased(taskId: Int) {
            snapshotCache.remove(taskId)
        }
    }

    fun start() {
        setModeEnabled(true)
    }

    fun setModeEnabled(enabled: Boolean) {
        if (enabled) {
            var shouldRegister = false
            synchronized(lifecycleLock) {
                modeEnabled = true
                if (!listenersRegistered) {
                    listenersRegistered = true
                    shouldRegister = true
                }
            }
            if (shouldRegister) {
                try {
                    atm.registerTaskStackListener(taskStackListener)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to register TaskStackListener", e)
                }
                try {
                    TaskSnapshotManager.getInstance().registerTaskSnapshotListener(snapshotListener)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to register TaskSnapshotListener", e)
                }
                BB10SystemUiBridge.addShellTaskChangeCallback(shellTaskChangeCallback)
            }
            refreshNow()
        } else {
            var shouldUnregister = false
            synchronized(lifecycleLock) {
                modeEnabled = false
                refreshJob?.cancel()
                refreshJob = null
                if (listenersRegistered) {
                    listenersRegistered = false
                    shouldUnregister = true
                }
            }
            if (shouldUnregister) {
                BB10SystemUiBridge.removeShellTaskChangeCallback(shellTaskChangeCallback)
                try {
                    atm.unregisterTaskStackListener(taskStackListener)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to unregister TaskStackListener", e)
                }
                try {
                    TaskSnapshotManager.getInstance().unregisterTaskSnapshotListener(snapshotListener)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to unregister TaskSnapshotListener", e)
                }
            }
            pendingRemovalTaskIds.clear()
            snapshotCache.evictAll()
            labelCache.evictAll()
            synchronized(placeholderLock) {
                launchingPlaceholder = null
                lastRealTasks = emptyList()
                _tasks.value = emptyList()
            }
        }
    }

    fun refreshNow() {
        if (!modeEnabled) return
        synchronized(lifecycleLock) {
            if (!modeEnabled) return
            refreshJob?.cancel()
            refreshJob = scope.launch {
                loadRecentTasksInternal()
            }
        }
    }

    private fun scheduleRefresh(delayMs: Long) {
        if (!modeEnabled) return
        synchronized(lifecycleLock) {
            if (!modeEnabled) return
            refreshJob?.cancel()
            refreshJob = scope.launch {
                if (delayMs > 0L) delay(delayMs)
                loadRecentTasksInternal()
            }
        }
    }

    fun resumeTask(
        context: Context,
        task: ActiveFrameTask,
        sourceView: View? = null,
        useCustomExpandTransition: Boolean = false,
    ) {
        mainScope.launch {
            val opts = if (useCustomExpandTransition) {
                SystemActions.makeCustomTaskTransitionBundle(context)
            } else if (sourceView != null && sourceView.width > 0 && sourceView.height > 0) {
                ActivityOptions.makeClipRevealAnimation(
                    sourceView,
                    0,
                    0,
                    sourceView.width,
                    sourceView.height,
                ).toBundle()
            } else {
                null
            }

            val startedOk = try {
                val res = ActivityTaskManager.getService().startActivityFromRecents(task.taskId, opts)
                ActivityManager.isStartResultSuccessful(res)
            } catch (e: Exception) {
                Log.w(TAG, "startActivityFromRecents failed for task ${task.taskId}, falling back", e)
                false
            }

            if (!startedOk) {
                try {
                    val user = UserHandle.of(task.userId)
                    val launchCn = launcherApps.getActivityList(task.packageName, user)
                        .firstOrNull()?.componentName
                    if (launchCn != null) {
                        launcherApps.startMainActivity(launchCn, user, null, opts)
                    } else {
                        context.packageManager.getLaunchIntentForPackage(task.packageName)?.let {
                            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(it, opts)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Fallback launch failed for ${task.packageName}", e)
                }
            }
        }
    }

    /**
     * Resumes an existing split-screen pair preserving exact Left/Top & Right/Bottom stage order
     * from [SplitBounds.leftTopTaskId] and [SplitBounds.rightBottomTaskId] (never `taskInfo1/2`,
     * which are ordered by recency and would flip sides if the Right/Bottom pane was last focused),
     * forwarding [SplitBounds.snapPosition] verbatim (including `SNAP_TO_NONE = 10` free-hover).
     */
    fun resumeSplitPair(
        context: Context,
        task: ActiveFrameTask,
    ) {
        val sb = task.splitBounds
        if (sb != null &&
            sb.leftTopTaskId != ActivityTaskManager.INVALID_TASK_ID &&
            sb.rightBottomTaskId != ActivityTaskManager.INVALID_TASK_ID
        ) {
            mainScope.launch {
                val started = BB10SystemUiBridge.startSplitTasks(
                    taskId1 = sb.leftTopTaskId,
                    options1 = Bundle(),
                    taskId2 = sb.rightBottomTaskId,
                    options2 = Bundle(),
                    splitPosition = SplitScreenConstants.SPLIT_POSITION_TOP_OR_LEFT,
                    snapPosition = sb.snapPosition,
                )
                if (!started) {
                    resumeTask(context, task)
                }
            }
            return
        }
        resumeTask(context, task)
    }

    /**
     * Atomically unpairs [task] from its split pair and launches it in full screen via WM Shell's
     * single-task `ISplitScreen.startTasks(taskId, opts, INVALID_TASK_ID, null, ...)` path
     * (`StageCoordinator.startSingleTask`), avoiding the `exitSplitScreen` + `startActivityFromRecents`
     * race condition.
     */
    fun unpairAndOpenFullscreen(
        context: Context,
        task: ActiveFrameTask,
    ) {
        val partnerId = task.pairedTaskId
        synchronized(placeholderLock) {
            lastRealTasks = lastRealTasks.map { existing ->
                if (existing.taskId == task.taskId ||
                    (partnerId != ActivityTaskManager.INVALID_TASK_ID && existing.taskId == partnerId) ||
                    existing.pairedTaskId == task.taskId
                ) {
                    existing.clearSplitPairing()
                } else {
                    existing
                }
            }
            publishLocked()
        }

        mainScope.launch {
            val started = BB10SystemUiBridge.startSingleTaskFullscreen(
                taskId = task.taskId,
                options = Bundle(),
            )
            if (!started) {
                resumeTask(context, task)
            } else {
                scheduleRefresh(80L)
            }
        }
    }

    private fun ActiveFrameTask.clearSplitPairing(): ActiveFrameTask =
        if (!isSplitPaired && pairedTaskId == ActivityTaskManager.INVALID_TASK_ID && splitBounds == null) {
            this
        } else {
            copy(
                pairedTaskId = ActivityTaskManager.INVALID_TASK_ID,
                pairedPackageName = null,
                pairedTitle = null,
                splitBounds = null,
                isLeftTopInSplit = false,
            )
        }

    /**
     * Inserts a synthetic BB10 launching Active Frame (solid black preview + app name) at Slot 0
     * if [entry]'s main launcher task is not already open in Active Frames. If [entry]'s main
     * launcher task is already open (ignoring isolated multi-task sub-tasks like Mini Programs),
     * clears any stale placeholder and returns that existing main [ActiveFrameTask].
     */
    fun beginLaunchingPlaceholder(entry: AppEntry, icon: Bitmap): ActiveFrameTask {
        val targetUserId = entry.userHandle.identifier
        return synchronized(placeholderLock) {
            val existing = lastRealTasks.firstOrNull {
                it.matchesMainLauncherEntry(entry)
            }
            if (existing != null) {
                launchingPlaceholder = null
                publishLocked()
                existing
            } else {
                val lockKey = LauncherPrefs.makeTaskLockKey(entry.packageName, targetUserId)
                val lockedKeys = prefs.lockedTaskKeys
                val placeholder = ActiveFrameTask(
                    taskId = LAUNCH_PLACEHOLDER_TASK_ID,
                    userId = targetUserId,
                    packageName = entry.packageName,
                    componentName = entry.componentName,
                    title = entry.label,
                    icon = icon,
                    snapshot = null,
                    snapshotId = 0L,
                    topContentInsetPx = 0,
                    fallbackColor = Color.BLACK,
                    isLocked = lockKey in lockedKeys || entry.packageName in lockedKeys,
                    isLaunchingPlaceholder = true,
                    baseComponent = entry.componentName,
                    isLauncherMainTask = true,
                    isDocumentSubTask = false,
                )
                launchingPlaceholder = placeholder
                publishLocked()
                placeholder
            }
        }
    }

    fun clearLaunchingPlaceholder() {
        synchronized(placeholderLock) {
            if (launchingPlaceholder != null) {
                launchingPlaceholder = null
                publishLocked()
            }
        }
    }

    private fun publishLocked() {
        val real = lastRealTasks.filterNot { it.taskId in pendingRemovalTaskIds }
        val ph = launchingPlaceholder
        if (ph == null) {
            _tasks.value = real
            return
        }

        val matchingReal = real.firstOrNull {
            it.matchesMainLauncherComponent(
                targetPackage = ph.packageName,
                targetComponent = ph.componentName,
                targetUserId = ph.userId,
            )
        }
        _tasks.value = when {
            matchingReal == null -> listOf(ph) + real
            matchingReal.snapshot != null && !matchingReal.snapshot.isRecycled -> {
                launchingPlaceholder = null
                real
            }
            else -> real.map { task ->
                if (task.taskId == matchingReal.taskId) {
                    task.copy(
                        fallbackColor = Color.BLACK,
                        isLaunchingPlaceholder = true,
                    )
                } else {
                    task
                }
            }
        }
    }

    fun closeTask(taskId: Int) {
        if (taskId == LAUNCH_PLACEHOLDER_TASK_ID) return
        pendingRemovalTaskIds.add(taskId)
        refreshJob?.cancel()
        var wasSplitPaired = false
        synchronized(placeholderLock) {
            val closingTask = lastRealTasks.firstOrNull { it.taskId == taskId }
            val partnerId = closingTask?.pairedTaskId ?: ActivityTaskManager.INVALID_TASK_ID
            wasSplitPaired = partnerId != ActivityTaskManager.INVALID_TASK_ID ||
                lastRealTasks.any { it.pairedTaskId == taskId }
            lastRealTasks = lastRealTasks
                .filterNot { it.taskId == taskId }
                .map { existing ->
                    if ((partnerId != ActivityTaskManager.INVALID_TASK_ID && existing.taskId == partnerId) ||
                        existing.pairedTaskId == taskId
                    ) {
                        existing.clearSplitPairing()
                    } else {
                        existing
                    }
                }
            publishLocked()
        }
        snapshotCache.remove(taskId)

        scope.launch {
            if (wasSplitPaired) {
                BB10SystemUiBridge.exitSplitScreen(ActivityTaskManager.INVALID_TASK_ID)
            }
            try {
                ActivityTaskManager.getService().removeTask(taskId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove task $taskId", e)
            } finally {
                pendingRemovalTaskIds.remove(taskId)
            }
            loadRecentTasksInternal()
        }
    }

    fun closeAllUnlockedTasks() {
        var anySplitClosed = false
        val toClose = synchronized(placeholderLock) {
            val targets = lastRealTasks.filterNot { it.isLocked }
            if (targets.isEmpty()) return
            val closingIds = targets.mapTo(HashSet(targets.size)) { it.taskId }
            anySplitClosed = targets.any { it.pairedTaskId != ActivityTaskManager.INVALID_TASK_ID } ||
                lastRealTasks.any { it.isLocked && it.pairedTaskId in closingIds }
            targets.forEach {
                pendingRemovalTaskIds.add(it.taskId)
                snapshotCache.remove(it.taskId)
            }
            lastRealTasks = lastRealTasks
                .filter { it.isLocked }
                .map { surviving ->
                    if (surviving.pairedTaskId in closingIds) {
                        surviving.clearSplitPairing()
                    } else {
                        surviving
                    }
                }
            publishLocked()
            targets
        }
        refreshJob?.cancel()

        scope.launch {
            if (anySplitClosed) {
                BB10SystemUiBridge.exitSplitScreen(ActivityTaskManager.INVALID_TASK_ID)
            }
            for (t in toClose) {
                try {
                    ActivityTaskManager.getService().removeTask(t.taskId)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove task ${t.taskId}", e)
                } finally {
                    pendingRemovalTaskIds.remove(t.taskId)
                }
            }
            loadRecentTasksInternal()
        }
    }

    fun toggleLock(packageName: String, userId: Int): Boolean {
        val lockKey = LauncherPrefs.makeTaskLockKey(packageName, userId)
        val nowLocked = prefs.toggleLockedTask(lockKey)
        synchronized(placeholderLock) {
            lastRealTasks = lastRealTasks.map { task ->
                if (task.packageName == packageName && task.userId == userId) {
                    task.copy(isLocked = nowLocked)
                } else {
                    task
                }
            }
            publishLocked()
        }
        return nowLocked
    }

    private suspend fun loadRecentTasksInternal() {
        if (!modeEnabled) return
        val userId = UserHandle.myUserId()
        val rawEntries = fetchRawRecentTaskEntries(userId) ?: return

        val lockedKeys = prefs.lockedTaskKeys
        val myPackage = context.packageName
        val multiLauncherByPkgUser = HashMap<String, Boolean>()
        val prelimTasks = ArrayList<ActiveFrameTask>(rawEntries.size)
        val splitBoundsByTaskId = HashMap<Int, SplitBounds>()
        val seenTaskIds = HashSet<Int>(rawEntries.size)

        for (entry in rawEntries) {
            val info = entry.taskInfo
            if (info.taskId < 0 || info.taskId in pendingRemovalTaskIds) continue
            if (!seenTaskIds.add(info.taskId)) continue
            if (info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_RECENTS ||
                info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_ASSISTANT
            ) {
                continue
            }

            val baseIntent: Intent? = info.baseIntent
            val component: ComponentName = info.realActivity
                ?: info.topActivity
                ?: info.baseActivity
                ?: baseIntent?.component
                ?: continue

            val pkg = component.packageName
            if (pkg == myPackage || pkg in EXCLUDED_PACKAGES) continue

            val baseComponent: ComponentName? = baseIntent?.component
                ?: info.origActivity
                ?: info.baseActivity
            val isLauncherMainTask = baseIntent?.action == Intent.ACTION_MAIN &&
                baseIntent.categories?.contains(Intent.CATEGORY_LAUNCHER) == true
            val isDocumentSubTask = ((baseIntent?.flags ?: 0) and
                (Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)) != 0
            val hasMultipleLauncherActivities = multiLauncherByPkgUser.getOrPut("$pkg#${info.userId}") {
                try {
                    launcherApps.getActivityList(pkg, UserHandle.of(info.userId)).size > 1
                } catch (_: Exception) {
                    false
                }
            }

            val title = resolveTaskTitle(info, component)
            val icon = iconLoader.getPackageIcon(pkg, info.userId)
            val cachedSnap = fetchOrReuseSnapshot(info.taskId)

            val descColor = info.taskDescription?.backgroundColor?.takeIf { it != 0 }
                ?: info.taskDescription?.primaryColor?.takeIf { it != 0 }
                ?: defaultFallbackColor

            val lockKey = LauncherPrefs.makeTaskLockKey(pkg, info.userId)
            if (entry.splitBounds != null) {
                splitBoundsByTaskId[info.taskId] = entry.splitBounds
            }
            prelimTasks.add(
                ActiveFrameTask(
                    taskId = info.taskId,
                    userId = info.userId,
                    packageName = pkg,
                    componentName = component,
                    title = title,
                    icon = icon,
                    snapshot = cachedSnap?.bitmap,
                    snapshotId = cachedSnap?.snapshotId ?: 0L,
                    topContentInsetPx = cachedSnap?.topInsetPx ?: 0,
                    letterboxLeftPx = cachedSnap?.letterboxLeftPx ?: 0,
                    letterboxTopPx = cachedSnap?.letterboxTopPx ?: 0,
                    letterboxRightPx = cachedSnap?.letterboxRightPx ?: 0,
                    letterboxBottomPx = cachedSnap?.letterboxBottomPx ?: 0,
                    fallbackColor = descColor or 0xFF000000.toInt(),
                    isLocked = lockKey in lockedKeys || pkg in lockedKeys,
                    baseComponent = baseComponent,
                    origComponent = info.origActivity,
                    isLauncherMainTask = isLauncherMainTask,
                    isDocumentSubTask = isDocumentSubTask,
                    hasMultipleLauncherActivities = hasMultipleLauncherActivities,
                ),
            )
        }

        val tasksById = HashMap<Int, ActiveFrameTask>(prelimTasks.size)
        for (task in prelimTasks) {
            tasksById[task.taskId] = task
        }
        val result = ArrayList<ActiveFrameTask>(prelimTasks.size)
        for (task in prelimTasks) {
            val sb = splitBoundsByTaskId[task.taskId]
            if (sb != null) {
                val isLeftTop = sb.leftTopTaskId == task.taskId || sb.leftTopTaskIds.contains(task.taskId)
                val isRightBottom = sb.rightBottomTaskId == task.taskId || sb.rightBottomTaskIds.contains(task.taskId)
                val partnerId = when {
                    isLeftTop -> sb.rightBottomTaskId
                    isRightBottom -> sb.leftTopTaskId
                    else -> ActivityTaskManager.INVALID_TASK_ID
                }
                val partner = if (partnerId != ActivityTaskManager.INVALID_TASK_ID && partnerId != task.taskId) {
                    tasksById[partnerId]
                } else {
                    null
                }
                if (partner != null) {
                    result.add(
                        task.copy(
                            pairedTaskId = partner.taskId,
                            pairedPackageName = partner.packageName,
                            pairedTitle = partner.title,
                            splitBounds = sb,
                            isLeftTopInSplit = isLeftTop,
                        ),
                    )
                    continue
                }
            }
            result.add(task)
        }

        if (!currentCoroutineContext().isActive) return
        val filtered = result.filterNot { it.taskId in pendingRemovalTaskIds }
        Log.i(TAG, "Loaded ${filtered.size} Active Frame tasks (raw=${rawEntries.size})")
        synchronized(placeholderLock) {
            lastRealTasks = filtered
            publishLocked()
        }
    }

    /**
     * Queries WM Shell [com.android.wm.shell.recents.IRecentTasks.getRecentTasks] when Quickstep is
     * connected so `TYPE_SPLIT` [SplitBounds] pairings are preserved, safely unwrapping
     * `TYPE_MIXED` via [GroupedTaskInfo.getBaseGroupedTask] and skipping `TYPE_DESK`. Falls back
     * cleanly to [ActivityTaskManager.getRecentTasks] during early boot before `onInitialize` binds.
     */
    private fun fetchRawRecentTaskEntries(userId: Int): List<RawRecentTaskEntry>? {
        val recentTasksProxy = BB10SystemUiBridge.getRecentTasksProxy()
        if (recentTasksProxy != null) {
            try {
                val groupedArray = recentTasksProxy.getRecentTasks(
                    MAX_RECENT_TASKS,
                    ActivityManager.RECENT_IGNORE_UNAVAILABLE,
                    userId,
                )
                if (groupedArray != null) {
                    val out = ArrayList<RawRecentTaskEntry>(groupedArray.size * 2)
                    for (group in groupedArray) {
                        if (group == null) continue
                        val base = group.baseGroupedTask
                        if (base.isBaseType(GroupedTaskInfo.TYPE_DESK)) {
                            continue
                        }
                        if (base.isBaseType(GroupedTaskInfo.TYPE_SPLIT)) {
                            val sb = base.splitBounds
                            val t1 = base.taskInfo1
                            val t2 = base.taskInfo2
                            if (t1 != null) out.add(RawRecentTaskEntry(t1, sb))
                            if (t2 != null) out.add(RawRecentTaskEntry(t2, sb))
                            for (extra in group.taskInfoList) {
                                if (extra.taskId != t1?.taskId &&
                                    extra.taskId != t2?.taskId &&
                                    extra.configuration.windowConfiguration.windowingMode !=
                                        WindowConfiguration.WINDOWING_MODE_FREEFORM
                                ) {
                                    out.add(RawRecentTaskEntry(extra, null))
                                }
                            }
                        } else {
                            for (ti in group.taskInfoList) {
                                if (ti.configuration.windowConfiguration.windowingMode !=
                                    WindowConfiguration.WINDOWING_MODE_FREEFORM
                                ) {
                                    out.add(RawRecentTaskEntry(ti, null))
                                }
                            }
                        }
                    }
                    return out
                }
            } catch (e: Exception) {
                Log.w(TAG, "IRecentTasks.getRecentTasks failed; falling back to ATM", e)
            }
        }

        return try {
            val rawList = atm.getRecentTasks(
                MAX_RECENT_TASKS,
                ActivityManager.RECENT_IGNORE_UNAVAILABLE,
                userId,
            )
            rawList.map { RawRecentTaskEntry(it, null) }
        } catch (e: Exception) {
            Log.e(TAG, "ATM.getRecentTasks failed", e)
            null
        }
    }

    private fun fetchOrReuseSnapshot(taskId: Int): CachedSnapshot? {
        // 1. Check in-memory wrapped HardwareBuffer bitmap cache first (live updates arrive via
        //    TaskSnapshotListener.onTaskSnapshotChanged, avoiding 24x IPC storms per refresh).
        val existing = snapshotCache.get(taskId)
        if (existing != null && !existing.bitmap.isRecycled) {
            return existing
        }

        // 2. Cache miss: fetch low-res snapshot (ideal VRAM footprint for 1/2 to 1/8 grid cards)
        //    and always release the TaskSnapshot buffer handle after wrapToBitmap().
        var snapshot: TaskSnapshot? = null
        return try {
            snapshot = TaskSnapshotManager.getInstance().getTaskSnapshot(
                taskId,
                TaskSnapshotManager.RESOLUTION_LOW,
            ) ?: TaskSnapshotManager.getInstance().getTaskSnapshot(
                taskId,
                TaskSnapshotManager.RESOLUTION_ANY,
            )
            if (snapshot != null) {
                cacheWrappedSnapshot(taskId, snapshot)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            try {
                snapshot?.closeBuffer()
            } catch (_: Exception) {
            }
        }
    }

    private fun cacheWrappedSnapshot(taskId: Int, snapshot: TaskSnapshot): CachedSnapshot? {
        val bmp = try {
            snapshot.wrapToBitmap()
        } catch (e: Exception) {
            Log.w(TAG, "wrapToBitmap failed for task $taskId", e)
            null
        } ?: return null

        val taskW = snapshot.taskSize.x
        val taskH = snapshot.taskSize.y
        val scaleX = if (taskW > 0) bmp.width.toFloat() / taskW.toFloat() else 1f
        val scaleY = if (taskH > 0) bmp.height.toFloat() / taskH.toFloat() else 1f
        val topInset = (snapshot.contentInsets.top * scaleY).toInt().coerceAtLeast(0)
        val lb = snapshot.letterboxInsets
        val lbLeft = ((lb?.left ?: 0) * scaleX).roundToInt().coerceAtLeast(0)
        val lbTop = ((lb?.top ?: 0) * scaleY).roundToInt().coerceAtLeast(0)
        val lbRight = ((lb?.right ?: 0) * scaleX).roundToInt().coerceAtLeast(0)
        val lbBottom = ((lb?.bottom ?: 0) * scaleY).roundToInt().coerceAtLeast(0)

        val entry = CachedSnapshot(
            snapshotId = snapshot.id,
            bitmap = bmp,
            topInsetPx = topInset,
            letterboxLeftPx = lbLeft,
            letterboxTopPx = lbTop,
            letterboxRightPx = lbRight,
            letterboxBottomPx = lbBottom,
        )
        snapshotCache.put(taskId, entry)
        return entry
    }

    private fun resolveTaskTitle(
        info: TaskInfo,
        component: ComponentName,
    ): String {
        val descLabel = info.taskDescription?.label?.trim()
        if (!descLabel.isNullOrEmpty()) return descLabel

        val cacheKey = "${component.packageName}#${info.userId}"
        labelCache.get(cacheKey)?.let { return it }

        val pm = context.packageManager
        val label = try {
            val appInfo = launcherApps.getApplicationInfo(
                component.packageName,
                0,
                UserHandle.of(info.userId),
            )
            pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { component.packageName }
        } catch (_: Exception) {
            component.packageName
        }

        labelCache.put(cacheKey, label)
        return label
    }

    companion object {
        private const val TAG = "RecentTasksRepository"
        private const val MAX_RECENT_TASKS = 24
        const val LAUNCH_PLACEHOLDER_TASK_ID = -1001

        private val EXCLUDED_PACKAGES = setOf(
            "com.android.launcher3",
            "com.android.systemui",
            "com.android.permissioncontroller",
        )
    }
}
