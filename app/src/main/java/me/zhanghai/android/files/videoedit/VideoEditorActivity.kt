/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import java8.nio.file.Path
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList

class VideoEditorActivity : AppActivity() {

    @Composable
    override fun Content() {
        val isMergeMode = intent.getBooleanExtra(EXTRA_MERGE_MODE, false)
        if (isMergeMode) {
            val paths = intent.extraPathList
            if (paths.size < 2) {
                LaunchedEffect(Unit) { finish() }
                return
            }
            VideoMergeScreen(
                initialPaths = paths,
                onExport = { request ->
                    FileJobService.editVideo(request, this)
                    finish()
                },
                onClose = { finish() }
            )
        } else {
            val path = intent.extraPath ?: intent.extraPathList.firstOrNull()
            if (path == null) {
                LaunchedEffect(Unit) { finish() }
                return
            }
            VideoEditorScreen(
                sourcePath = path,
                onExport = { request ->
                    FileJobService.editVideo(request, this)
                    finish()
                },
                onClose = { finish() }
            )
        }
    }

    companion object {
        private const val EXTRA_MERGE_MODE = "me.zhanghai.android.files.videoedit.EXTRA_MERGE_MODE"

        fun createEditIntent(context: Context, path: Path): Intent =
            Intent(context, VideoEditorActivity::class.java).apply {
                extraPath = path
                putExtra(EXTRA_MERGE_MODE, false)
            }

        fun createMergeIntent(context: Context, paths: List<Path>): Intent =
            Intent(context, VideoEditorActivity::class.java).apply {
                extraPathList = paths
                putExtra(EXTRA_MERGE_MODE, true)
            }
    }
}
