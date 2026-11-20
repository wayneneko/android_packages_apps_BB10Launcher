/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.ActivityTaskManager
import android.app.TaskStackListener
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.os.UserHandle
import android.util.Log
import android.util.LruCache
import android.view.View
import android.window.TaskSnapshot
import android.window.TaskSnapshotListener
import android.window.TaskSnapshotManager
import androidx.core.content.ContextCompat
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
import org.p26.bb10launcher.util.IconLoader
import java.util.Collections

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

    private var refreshJob: Job? = null
    private var started = false

    private val taskStackListener = object : TaskStackListener() {
        override fun onTaskStackChanged() {
            scheduleRefresh(45L)
        }

        override fun onTaskMovedToFront(taskInfo: ActivityManager.RunningTaskInfo) {
            scheduleRefresh(30L)
        }

        override fun onTaskRemoved(taskId: Int) {
            pendingRemovalTaskIds.remove(taskId)
            snapshotCache.remove(taskId)
            scheduleRefresh(15L)
        }
    }

    private val snapshotListener = object : TaskSnapshotListener() {
        override fun onTaskSnapshotChanged(taskId: Int, snapshot: TaskSnapshot?) {
            if (snapshot != null) {
                try {
                    cacheWrappedSnapshot(taskId, snapshot)
                } finally {
                    try {
                        snapshot.closeBuffer()
                    } catch (_: Exception) {
                    }
                }
            } else {
                snapshotCache.remove(taskId)
            }
            scheduleRefresh(25L)
        }

        override fun onTaskSnapshotReleased(taskId: Int) {
            snapshotCache.remove(taskId)
        }
    }

    fun start() {
        if (started) return
        started = true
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
        refreshNow()
    }

    fun refreshNow() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            loadRecentTasksInternal()
        }
    }

    private fun scheduleRefresh(delayMs: Long) {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            if (delayMs > 0L) delay(delayMs)
            loadRecentTasksInternal()
        }
    }

    fun resumeTask(context: Context, task: ActiveFrameTask, sourceView: View? = null) {
        mainScope.launch {
            val opts = if (sourceView != null && sourceView.width > 0 && sourceView.height > 0) {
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
                            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            context.startActivity(it, opts)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Fallback launch failed for ${task.packageName}", e)
                }
            }
        }
    }

    fun closeTask(taskId: Int) {
        pendingRemovalTaskIds.add(taskId)
        refreshJob?.cancel()
        _tasks.value = _tasks.value.filterNot { it.taskId == taskId }
        snapshotCache.remove(taskId)

        scope.launch {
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
        val toClose = _tasks.value.filterNot { it.isLocked }
        if (toClose.isEmpty()) return

        toClose.forEach {
            pendingRemovalTaskIds.add(it.taskId)
            snapshotCache.remove(it.taskId)
        }
        refreshJob?.cancel()
        _tasks.value = _tasks.value.filter { it.isLocked }

        scope.launch {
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
        _tasks.value = _tasks.value.map { task ->
            if (task.packageName == packageName && task.userId == userId) {
                task.copy(isLocked = nowLocked)
            } else {
                task
            }
        }
        return nowLocked
    }

    private suspend fun loadRecentTasksInternal() {
        val userId = UserHandle.myUserId()
        val rawList = try {
            atm.getRecentTasks(
                MAX_RECENT_TASKS,
                ActivityManager.RECENT_IGNORE_UNAVAILABLE,
                userId,
            )
        } catch (e: Exception) {
            Log.e(TAG, "getRecentTasks failed", e)
            return
        }

        val lockedKeys = prefs.lockedTaskKeys
        val myPackage = context.packageName
        val result = ArrayList<ActiveFrameTask>(rawList.size)

        for (info in rawList) {
            if (info.taskId < 0 || info.taskId in pendingRemovalTaskIds) continue
            if (info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_HOME ||
                info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_RECENTS ||
                info.topActivityType == WindowConfiguration.ACTIVITY_TYPE_ASSISTANT
            ) {
                continue
            }

            val component: ComponentName = info.realActivity
                ?: info.topActivity
                ?: info.baseActivity
                ?: info.baseIntent?.component
                ?: continue

            val pkg = component.packageName
            if (pkg == myPackage || pkg in EXCLUDED_PACKAGES) continue

            val title = resolveTaskTitle(info, component)
            val icon = iconLoader.getPackageIcon(pkg, info.userId)
            val cachedSnap = fetchOrReuseSnapshot(info.taskId)

            val descColor = info.taskDescription?.backgroundColor?.takeIf { it != 0 }
                ?: info.taskDescription?.primaryColor?.takeIf { it != 0 }
                ?: defaultFallbackColor

            val lockKey = LauncherPrefs.makeTaskLockKey(pkg, info.userId)
            result.add(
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
                    fallbackColor = descColor or 0xFF000000.toInt(),
                    isLocked = lockKey in lockedKeys || pkg in lockedKeys,
                ),
            )
        }

        if (!currentCoroutineContext().isActive) return
        val filtered = result.filterNot { it.taskId in pendingRemovalTaskIds }
        Log.i(TAG, "Loaded ${filtered.size} Active Frame tasks (raw=${rawList.size})")
        _tasks.value = filtered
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

        val taskH = snapshot.taskSize.y
        val scaleY = if (taskH > 0) bmp.height.toFloat() / taskH.toFloat() else 1f
        val topInset = (snapshot.contentInsets.top * scaleY).toInt().coerceAtLeast(0)

        val entry = CachedSnapshot(
            snapshotId = snapshot.id,
            bitmap = bmp,
            topInsetPx = topInset,
        )
        snapshotCache.put(taskId, entry)
        return entry
    }

    private fun resolveTaskTitle(
        info: ActivityManager.RecentTaskInfo,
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

        private val EXCLUDED_PACKAGES = setOf(
            "com.android.launcher3",
            "com.android.systemui",
            "com.android.permissioncontroller",
        )
    }
}
