/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher

import android.app.Application
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import org.p26.bb10launcher.hub.HubRepository
import org.p26.bb10launcher.mode.BB10ModeLifecycleManager
import org.p26.bb10launcher.model.AppRepository
import org.p26.bb10launcher.model.LauncherPrefs
import org.p26.bb10launcher.model.RecentTasksRepository
import org.p26.bb10launcher.model.SearchRepository
import org.p26.bb10launcher.model.WorkspaceStorage
import org.p26.bb10launcher.nativecore.FrecencyStore
import org.p26.bb10launcher.util.IconLoader
import org.p26.bb10launcher.util.IconPackManager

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

    lateinit var frecencyStore: FrecencyStore
        private set

    lateinit var searchRepository: SearchRepository
        private set

    lateinit var modeLifecycleManager: BB10ModeLifecycleManager
        private set

    private var lastLocalesTag: String = ""
    private var isSyncingIconPack: Boolean = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val iconPackSecureObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            syncIconPackFromSettings(forceReload = false)
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == LauncherPrefs.KEY_ICON_PACK) {
            syncIconPackFromSettings(forceReload = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        lastLocalesTag = resources.configuration.locales.toLanguageTags()
        prefs = LauncherPrefs(this)

        val initialPack = resolveValidIconPackPackage(prefs.iconPackPackage)
        iconLoader = IconLoader(this).apply {
            setIconPack(initialPack)
        }

        workspaceStorage = WorkspaceStorage(this)
        appRepository = AppRepository(this, prefs, workspaceStorage, iconLoader).apply {
            onActiveIconPackUpdated = {
                if (prefs.isBB10UiEnabled()) {
                    if (::recentTasksRepository.isInitialized) {
                        recentTasksRepository.refreshNow()
                    }
                    if (::hubRepository.isInitialized) {
                        hubRepository.refreshNow()
                    }
                }
            }
        }
        recentTasksRepository = RecentTasksRepository(this, prefs, iconLoader)
        hubRepository = HubRepository(
            context = this,
            prefs = prefs,
            iconLoader = iconLoader,
            onUnreadPackagesChanged = { unreadKeys ->
                appRepository.updateUnreadPackages(unreadKeys)
            },
        )
        frecencyStore = FrecencyStore(this)
        searchRepository = SearchRepository(this, appRepository, frecencyStore)
        modeLifecycleManager = BB10ModeLifecycleManager(this)

        prefs.registerListener(prefsListener)
        try {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(LauncherPrefs.SECURE_KEY_ICON_PACK),
                false,
                iconPackSecureObserver,
            )
        } catch (_: Exception) {
            // Ignore if observer registration fails during early Direct Boot
        }

        modeLifecycleManager.start()
    }

    /**
     * Applies a user-selected Icon Pack (`null` or `""` = System Default), persists to both
     * `Settings.Secure("bb10_icon_pack")` and `SharedPreferences`, and refreshes all surfaces.
     */
    fun applyIconPackSelection(packageName: String?) {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() }
        prefs.iconPackPackage = normalized
        syncIconPackFromSettings(forceReload = false)
    }

    /**
     * Synchronizes [iconLoader] against `Settings.Secure("bb10_icon_pack")` / [LauncherPrefs] and
     * triggers live icon refreshes across App Grid, Folders, Active Frames, BottomBar, and Hub.
     */
    fun syncIconPackFromSettings(forceReload: Boolean = false) {
        if (!::prefs.isInitialized || !::iconLoader.isInitialized) return
        if (isSyncingIconPack) return
        isSyncingIconPack = true
        try {
            val desired = resolveValidIconPackPackage(prefs.iconPackPackage)
            prefs.mirrorIconPackToLocalPrefs(desired.orEmpty())
            val changed = iconLoader.setIconPack(desired, forceReload = forceReload)
            if (changed || forceReload) {
                notifyAllIconSurfaces()
            }
        } finally {
            isSyncingIconPack = false
        }
    }

    /**
     * Checks whether the calendar day-of-month changed and refreshes `<calendar>` icons if needed.
     */
    fun checkCalendarIconRollover() {
        if (!::iconLoader.isInitialized) return
        if (iconLoader.checkCalendarDayRollover()) {
            notifyAllIconSurfaces()
        }
    }

    private fun resolveValidIconPackPackage(rawPkg: String?): String? {
        val pkg = rawPkg?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (IconPackManager.isPackageInstalledAndEnabled(this, pkg)) {
            return pkg
        }
        val unlocked = try {
            getSystemService(UserManager::class.java)?.isUserUnlocked != false
        } catch (_: Exception) {
            true
        }
        if (unlocked) {
            // Reset uninstalled/disabled icon pack cleanly back to System Default
            prefs.iconPackPackage = null
        }
        return null
    }

    private fun notifyAllIconSurfaces() {
        if (::appRepository.isInitialized) {
            appRepository.notifyIconsInvalidated()
        }
        if (::prefs.isInitialized && prefs.isBB10UiEnabled()) {
            if (::recentTasksRepository.isInitialized) {
                recentTasksRepository.refreshNow()
            }
            if (::hubRepository.isInitialized) {
                hubRepository.refreshNow()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        iconLoader.refreshMetricsIfNeeded()
        val newLocalesTag = newConfig.locales.toLanguageTags()
        if (newLocalesTag != lastLocalesTag) {
            lastLocalesTag = newLocalesTag
            if (::searchRepository.isInitialized) {
                searchRepository.refreshSettingsEntries()
            }
        }
    }
}
