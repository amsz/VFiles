/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.content.Context
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.deleteIfExists
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File
import java.net.URI

/**
 * Tracks in-flight target-directory `.vfiles_tmp_*` files and cleans up orphaned video-edit
 * temporary artifacts after an unexpected process kill.
 */
object FileJobTempCleanup {
    private const val PREFS_NAME = "vfiles_temp_cleanup"
    private const val KEY_ORPHAN_TEMP_URIS = "orphan_temp_uris"

    private val lock = Any()

    private val prefs by lazy {
        application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun registerTempFile(path: Path) {
        val uriString = runCatching { path.toUri().toString() }.getOrNull() ?: return
        synchronized(lock) {
            val updated = HashSet(prefs.getStringSet(KEY_ORPHAN_TEMP_URIS, emptySet()).orEmpty())
            if (updated.add(uriString)) {
                prefs.edit().putStringSet(KEY_ORPHAN_TEMP_URIS, updated).commit()
            }
        }
    }

    fun unregisterTempFile(path: Path) {
        val uriString = runCatching { path.toUri().toString() }.getOrNull() ?: return
        synchronized(lock) {
            val current = prefs.getStringSet(KEY_ORPHAN_TEMP_URIS, null) ?: return
            if (uriString !in current) return
            val updated = HashSet(current)
            updated.remove(uriString)
            prefs.edit().putStringSet(KEY_ORPHAN_TEMP_URIS, updated).commit()
        }
    }

    fun cleanupOrphaned(cacheDir: File) {
        if (FileJobService.hasRunningOrPendingJobs()) return

        cacheDir.listFiles { file ->
            file.isDirectory && file.name.startsWith("video_edit_")
        }?.forEach { dir ->
            runCatching { dir.deleteRecursively() }
        }

        val pendingUris = synchronized(lock) {
            val current = prefs.getStringSet(KEY_ORPHAN_TEMP_URIS, emptySet()).orEmpty()
            if (current.isEmpty()) return
            prefs.edit().remove(KEY_ORPHAN_TEMP_URIS).commit()
            current.toList()
        }
        for (uriString in pendingUris) {
            runCatching {
                val path = Paths.get(URI.create(uriString))
                if (path.isLinuxPath) {
                    path.toFile().delete()
                } else {
                    path.deleteIfExists()
                }
            }
        }
    }
}
