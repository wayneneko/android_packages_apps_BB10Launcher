/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.model

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Atomic JSON storage for the flat App Grid layout (pages, ordering, and folders).
 */
class WorkspaceStorage(private val context: Context) {

    sealed class StoredSlot {
        data class App(val appKey: String) : StoredSlot()
        data class Folder(
            val folderId: String,
            val title: String,
            val appKeys: List<String>,
        ) : StoredSlot()
    }

    data class StoredWorkspace(
        val pages: List<List<StoredSlot>>,
    )

    private val storageFile: File
        get() = File(context.filesDir, FILE_NAME)

    fun load(): StoredWorkspace? {
        val file = storageFile
        if (!file.exists()) return null
        return try {
            val root = JSONObject(file.readText())
            val pagesJson = root.optJSONArray("pages") ?: return null
            val pages = mutableListOf<List<StoredSlot>>()
            for (i in 0 until pagesJson.length()) {
                val pageArr = pagesJson.optJSONArray(i) ?: continue
                val slots = mutableListOf<StoredSlot>()
                for (j in 0 until pageArr.length()) {
                    val obj = pageArr.optJSONObject(j) ?: continue
                    when (obj.optString("type")) {
                        "app" -> {
                            val key = obj.optString("key")
                            if (key.isNotEmpty()) slots.add(StoredSlot.App(key))
                        }
                        "folder" -> {
                            val id = obj.optString("id")
                            val title = obj.optString("title")
                            val keysArr = obj.optJSONArray("apps")
                            val keys = mutableListOf<String>()
                            if (keysArr != null) {
                                for (k in 0 until keysArr.length()) {
                                    val key = keysArr.optString(k)
                                    if (key.isNotEmpty()) keys.add(key)
                                }
                            }
                            if (id.isNotEmpty() && keys.isNotEmpty()) {
                                slots.add(StoredSlot.Folder(id, title, keys))
                            }
                        }
                    }
                }
                pages.add(slots)
            }
            StoredWorkspace(pages)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse workspace JSON, will rebuild layout", e)
            null
        }
    }

    fun save(pages: List<GridPage>) {
        try {
            val pagesJson = JSONArray()
            for (page in pages) {
                val pageArr = JSONArray()
                for (item in page.items) {
                    val obj = JSONObject()
                    when (item) {
                        is LauncherItem.AppItem -> {
                            obj.put("type", "app")
                            obj.put("key", item.appKey)
                        }
                        is LauncherItem.FolderItem -> {
                            obj.put("type", "folder")
                            obj.put("id", item.folderId)
                            obj.put("title", item.title)
                            val keysArr = JSONArray()
                            item.apps.forEach { keysArr.put(it.appKey) }
                            obj.put("apps", keysArr)
                        }
                    }
                    pageArr.put(obj)
                }
                pagesJson.put(pageArr)
            }
            val root = JSONObject()
            root.put("version", 1)
            root.put("pages", pagesJson)

            val tmpFile = File(context.filesDir, "$FILE_NAME.tmp")
            tmpFile.writeText(root.toString())
            if (!tmpFile.renameTo(storageFile)) {
                storageFile.writeText(root.toString())
                tmpFile.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to persist workspace layout", e)
        }
    }

    fun clear() {
        storageFile.delete()
    }

    companion object {
        private const val TAG = "WorkspaceStorage"
        private const val FILE_NAME = "bb10_workspace_v1.json"
    }
}
