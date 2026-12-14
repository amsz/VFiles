/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.widget.Toast
import java8.nio.file.Path
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.mainExecutor
import me.zhanghai.android.files.provider.common.deleteIfExists
import me.zhanghai.android.files.provider.common.exists
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.videoedit.VideoEditGeometry
import me.zhanghai.android.files.videoedit.VideoEditRequest
import me.zhanghai.android.files.videoedit.VideoTransformEngine
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException

class VideoEditFileJob(
    private val request: VideoEditRequest
) : FileJob() {

    @Throws(IOException::class)
    override fun run() {
        val sourcePaths = when (request) {
            is VideoEditRequest.Merge -> request.sources
            else -> listOf(request.primarySource)
        }
        val primarySource = request.primarySource
        val parent = primarySource.parent
            ?: throw IOException("Missing parent directory for $primarySource")
        val primaryName = primarySource.fileName?.toString().orEmpty()
        val outputName = VideoEditGeometry.resolveOutputFileName(
            sourceFileName = primaryName.ifEmpty { "video.mp4" },
            suffix = request.outputSuffix,
            exists = { candidate -> parent.resolve(candidate).exists() }
        )
        val targetPath = parent.resolve(outputName)

        val workDir = File(service.cacheDir, "video_edit_${System.nanoTime()}")
        if (!workDir.mkdirs() && !workDir.isDirectory) {
            throw IOException("Failed to create temp directory: $workDir")
        }

        val tempInputFiles = mutableListOf<File>()
        try {
            postProgress(outputName, 0, indeterminate = true)

            val localInputs = sourcePaths.mapIndexed { index, path ->
                throwIfInterrupted()
                if (path.isLinuxPath) {
                    path.toFile()
                } else {
                    val ext = path.fileName?.toString()
                        ?.substringAfterLast('.', "mp4")
                        ?.takeIf { it.isNotBlank() && it.length <= 8 } ?: "mp4"
                    val cached = File(workDir, "input_$index.$ext")
                    path.newInputStream().use { input ->
                        cached.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    tempInputFiles.add(cached)
                    cached
                }
            }

            val tempOutput = File(workDir, "output.mp4")
            var lastNotifiedProgress = -1
            var lastNotifyTime = 0L

            val engine = VideoTransformEngine(service)
            engine.execute(
                inputFiles = localInputs,
                outputFile = tempOutput,
                request = request,
                onProgress = { progress ->
                    val now = System.currentTimeMillis()
                    if (progress != lastNotifiedProgress &&
                        (progress >= 100 || now - lastNotifyTime >= 200L)
                    ) {
                        lastNotifiedProgress = progress
                        lastNotifyTime = now
                        postProgress(outputName, progress, indeterminate = false)
                    }
                }
            )

            throwIfInterrupted()
            postProgress(outputName, 100, indeterminate = false)
            writeResultToTarget(tempOutput, parent, targetPath, outputName)
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            showToastOnMain(getString(R.string.video_edit_summary_failed))
        } finally {
            tempInputFiles.forEach { runCatching { it.delete() } }
            runCatching { workDir.deleteRecursively() }
        }
    }

    @Throws(IOException::class)
    private fun writeResultToTarget(
        localOutput: File,
        parent: Path,
        targetPath: Path,
        outputName: String
    ) {
        val tempTarget = parent.resolve(".${outputName}.vfiles_tmp_${System.nanoTime()}")
        try {
            tempTarget.newOutputStream(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { out ->
                localOutput.inputStream().use { input ->
                    input.copyTo(out)
                }
            }
            try {
                tempTarget.moveTo(targetPath, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                targetPath.newOutputStream(
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                ).use { out ->
                    localOutput.inputStream().use { input ->
                        input.copyTo(out)
                    }
                }
            }
        } finally {
            runCatching { tempTarget.deleteIfExists() }
        }
    }

    private fun postProgress(fileName: String, progress: Int, indeterminate: Boolean) {
        val titleRes = when (request) {
            is VideoEditRequest.Trim -> R.string.file_job_video_trim_notification_title
            is VideoEditRequest.RotateFlip -> R.string.file_job_video_rotate_notification_title
            is VideoEditRequest.Crop -> R.string.file_job_video_crop_notification_title
            is VideoEditRequest.Merge -> R.string.file_job_video_merge_notification_title
        }
        postNotification(
            title = getString(titleRes),
            text = fileName,
            subText = if (indeterminate) null else "$progress%",
            info = null,
            max = 100,
            progress = progress.coerceIn(0, 100),
            indeterminate = indeterminate,
            showCancel = true
        )
    }

    private fun showToastOnMain(message: String) {
        mainExecutor.execute {
            service.showToast(message, Toast.LENGTH_LONG)
        }
    }

    private fun throwIfInterrupted() {
        if (Thread.interrupted()) {
            throw InterruptedIOException()
        }
    }
}
