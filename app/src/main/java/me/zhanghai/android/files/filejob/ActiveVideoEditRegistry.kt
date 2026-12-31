/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java8.nio.file.Path
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ActiveVideoEditKind {
    TRIM,
    ROTATE_FLIP,
    CROP,
    MERGE
}

data class ActiveVideoEditState(
    val jobId: Int,
    val kind: ActiveVideoEditKind,
    val progress: Int,
    val indeterminate: Boolean
)

/**
 * In-memory registry tracking source [Path]s currently being processed by [VideoEditFileJob].
 *
 * Used by the file list UI to display live processing badges/progress and enforce an in-app soft
 * lock against destructive or conflicting actions (delete, cut, rename, duplicate video edits).
 */
object ActiveVideoEditRegistry {

    private val lock = Any()
    private val jobPaths = linkedMapOf<Int, List<Path>>()
    private val jobStates = linkedMapOf<Int, ActiveVideoEditState>()

    private val _activeEdits = MutableStateFlow<Map<Path, ActiveVideoEditState>>(emptyMap())
    val activeEdits: StateFlow<Map<Path, ActiveVideoEditState>> = _activeEdits.asStateFlow()

    private val _completedDirectories = MutableSharedFlow<Path>(extraBufferCapacity = 8)
    val completedDirectories: SharedFlow<Path> = _completedDirectories.asSharedFlow()

    fun notifyDirectoryCompleted(directory: Path) {
        _completedDirectories.tryEmit(directory)
    }

    fun register(jobId: Int, paths: Collection<Path>, kind: ActiveVideoEditKind) {
        if (paths.isEmpty()) return
        synchronized(lock) {
            jobPaths[jobId] = paths.toList()
            jobStates[jobId] = ActiveVideoEditState(
                jobId = jobId,
                kind = kind,
                progress = 0,
                indeterminate = true
            )
            publishLocked()
        }
    }

    fun updateProgress(jobId: Int, progress: Int, indeterminate: Boolean) {
        synchronized(lock) {
            val current = jobStates[jobId] ?: return
            val clamped = progress.coerceIn(0, 100)
            if (current.progress == clamped && current.indeterminate == indeterminate) {
                return
            }
            jobStates[jobId] = current.copy(progress = clamped, indeterminate = indeterminate)
            publishLocked()
        }
    }

    fun unregister(jobId: Int) {
        synchronized(lock) {
            val removedPaths = jobPaths.remove(jobId)
            val removedState = jobStates.remove(jobId)
            if (removedPaths != null || removedState != null) {
                publishLocked()
            }
        }
    }

    fun isEditing(path: Path): Boolean = _activeEdits.value.containsKey(path)

    fun hasAnyEditing(paths: Collection<Path>): Boolean =
        paths.any { _activeEdits.value.containsKey(it) }

    fun get(path: Path): ActiveVideoEditState? = _activeEdits.value[path]

    internal fun clearForTesting() {
        synchronized(lock) {
            jobPaths.clear()
            jobStates.clear()
            _activeEdits.value = emptyMap()
        }
    }

    private fun publishLocked() {
        if (jobPaths.isEmpty()) {
            _activeEdits.value = emptyMap()
            return
        }
        val snapshot = HashMap<Path, ActiveVideoEditState>()
        for ((jobId, paths) in jobPaths) {
            val state = jobStates[jobId] ?: continue
            for (path in paths) {
                snapshot[path] = state
            }
        }
        _activeEdits.value = snapshot
    }
}
