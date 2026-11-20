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
import android.graphics.Bitmap
import android.os.Process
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.p26.bb10launcher.R
import org.p26.bb10launcher.util.IconLoader

/**
 * Privileged system task & live window snapshot repository backing BB10 Active Frames.
 *
 * Uses [ActivityTaskManager], [TaskStackListener], and [TaskSnapshotManager] directly via
 * platform APIs (`START_TASKS_FROM_RECENTS`, `REMOVE_TASKS`, `MANAGE_ACTIVITY_TASKS`,
 * `READ_FRAME_BUFFER`).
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val atm = ActivityTaskManager.getInstance()
    private val defaultFallbackColor = ContextCompat.getColor(context, R.color.bb10_card_preview_fallback)

    private val _tasks = MutableStateFlow<List<ActiveFrameTask>>(emptyList())
    val tasks: StateFlow<List<ActiveFrameTask>> = _tasks.asStateFlow()

    private val snapshotCache = object : LruCache<Int, CachedSnapshot>(28) {}
    private val labelCache = object : LruCache<String, String>(96) {}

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
            synchronized(snapshotCache) {
                snapshotCache.remove(taskId)
            }
            scheduleRefresh(15L)
        }
    }

    private val snapshotListener = object : TaskSnapshotListener() {
        override fun onTaskSnapshotChanged(taskId: Int, snapshot: TaskSnapshot?) {
            if (snapshot != null) {
                cacheWrappedSnapshot(taskId, snapshot)
            } else {
                synchronized(snapshotCache) {
                    snapshotCache.remove(taskId)
                }
            }
            scheduleRefresh(25L)
        }

        override fun onTaskSnapshotReleased(taskId: Int) {
            synchronized(snapshotCache) {
                snapshotCache.remove(taskId)
            }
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
        scope.launch(Dispatchers.Main) {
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
                    val launcherApps = context.getSystemService(android.content.pm.LauncherApps::class.java)
                    launcherApps.startMainActivity(
                        task.componentName,
                        UserHandle.of(task.userId),
                        null,
                        opts,
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Fallback launch failed for ${task.componentName}", e)
                }
            }
        }
    }

    fun closeTask(taskId: Int) {
        // Optimistic immediate UI update for crisp BB10 card dismissal
        _tasks.value = _tasks.value.filterNot { it.taskId == taskId }
        synchronized(snapshotCache) {
            snapshotCache.remove(taskId)
        }
        scope.launch {
            try {
                ActivityTaskManager.getService().removeTask(taskId)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove task $taskId", e)
            }
            loadRecentTasksInternal()
        }
    }

    fun closeAllUnlockedTasks() {
        val toClose = _tasks.value.filterNot { it.isLocked }
        if (toClose.isEmpty()) return
        _tasks.value = _tasks.value.filter { it.isLocked }
        scope.launch {
            for (t in toClose) {
                synchronized(snapshotCache) {
                    snapshotCache.remove(t.taskId)
                }
                try {
                    ActivityTaskManager.getService().removeTask(t.taskId)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to remove task ${t.taskId}", e)
                }
            }
            loadRecentTasksInternal()
        }
    }

    fun toggleLock(packageName: String): Boolean {
        val nowLocked = prefs.toggleLockedTaskPackage(packageName)
        _tasks.value = _tasks.value.map { task ->
            if (task.packageName == packageName) task.copy(isLocked = nowLocked) else task
        }
        return nowLocked
    }

    private fun loadRecentTasksInternal() {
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

        val lockedPackages = prefs.lockedTaskPackages
        val myPackage = context.packageName
        val result = ArrayList<ActiveFrameTask>(rawList.size)

        for (info in rawList) {
            if (info.taskId < 0) continue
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
                    isLocked = pkg in lockedPackages,
                ),
            )
        }

        Log.i(TAG, "Loaded ${result.size} Active Frame tasks (raw=${rawList.size})")
        _tasks.value = result
    }

    private fun fetchOrReuseSnapshot(taskId: Int): CachedSnapshot? {
        val snapshot: TaskSnapshot? = try {
            TaskSnapshotManager.getInstance().getTaskSnapshot(
                taskId,
                TaskSnapshotManager.RESOLUTION_ANY,
            )
        } catch (_: Exception) {
            null
        }

        if (snapshot == null) {
            synchronized(snapshotCache) {
                return snapshotCache.get(taskId)
            }
        }

        synchronized(snapshotCache) {
            val existing = snapshotCache.get(taskId)
            if (existing != null && existing.snapshotId == snapshot.id && !existing.bitmap.isRecycled) {
                return existing
            }
        }
        return cacheWrappedSnapshot(taskId, snapshot)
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
        synchronized(snapshotCache) {
            snapshotCache.put(taskId, entry)
        }
        return entry
    }

    private fun resolveTaskTitle(
        info: ActivityManager.RecentTaskInfo,
        component: ComponentName,
    ): String {
        val descLabel = info.taskDescription?.label?.trim()
        if (!descLabel.isNullOrEmpty()) return descLabel

        val cacheKey = "${component.packageName}#${info.userId}"
        synchronized(labelCache) {
            labelCache.get(cacheKey)?.let { return it }
        }

        val pm = context.packageManager
        val label = try {
            val appInfo = pm.getApplicationInfoAsUser(component.packageName, 0, info.userId)
            pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { component.packageName }
        } catch (_: Exception) {
            component.packageName
        }

        synchronized(labelCache) {
            labelCache.put(cacheKey, label)
        }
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
