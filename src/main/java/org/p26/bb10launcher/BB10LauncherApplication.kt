/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher

import android.app.Application
import android.content.res.Configuration
import org.p26.bb10launcher.hub.HubRepository
import org.p26.bb10launcher.model.AppRepository
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.model.RecentTasksRepository
import org.p26.bb10launcher.model.WorkspaceStorage
import org.p26.bb10launcher.util.IconLoader

class BB10LauncherApplication : Application() {

    lateinit var prefs: LauncherPrefs
        private set

    lateinit var iconLoader: IconLoader
        private set

    lateinit var workspaceStorage: WorkspaceStorage
        private set

    lateinit var appRepository: AppRepository
        private set

    lateinit var recentTasksRepository: RecentTasksRepository
        private set

    lateinit var hubRepository: HubRepository
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = LauncherPrefs(this)
        prefs.syncFlowPeekSettingToSecure()
        iconLoader = IconLoader(this)
        workspaceStorage = WorkspaceStorage(this)
        appRepository = AppRepository(this, prefs, workspaceStorage, iconLoader)
        recentTasksRepository = RecentTasksRepository(this, prefs, iconLoader)
        hubRepository = HubRepository(
            context = this,
            prefs = prefs,
            iconLoader = iconLoader,
            onUnreadPackagesChanged = { unreadKeys ->
                appRepository.updateUnreadPackages(unreadKeys)
            },
        )

        appRepository.start()
        recentTasksRepository.start()
        hubRepository.start()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        iconLoader.refreshMetricsIfNeeded()
    }
}
