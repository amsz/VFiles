/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java8.nio.file.Path
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.NotificationIds
import me.zhanghai.android.files.app.mainExecutor
import me.zhanghai.android.files.app.notificationManager
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.filelist.FileListActivity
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

    override val isMediaProcessing: Boolean get() = true

    override val needsWifiLock: Boolean
        get() = when (request) {
            is VideoEditRequest.Merge -> request.sources.any { !it.isLinuxPath }
            else -> !request.primarySource.isLinuxPath
        }

    @Throws(IOException::class)
    override fun run() {
        val sourcePaths = when (request) {
            is VideoEditRequest.Merge -> request.sources
            else -> listOf(request.primarySource)
        }
        val primarySource = request.primarySource
        val parent = primarySource.parent
            ?: throw IOException("Missing parent directory for $primarySource")
        val primaryName = primarySource.fileName?.toString().orEmpty().ifEmpty { "video.mp4" }
        val isMerge = request is VideoEditRequest.Merge
        val timestamp = VideoEditGeometry.formatFileTimestamp()
        val displayOutputName = if (isMerge) {
            VideoEditGeometry.resolveTimestampedOutputFileName(
                sourceFileName = primaryName,
                suffix = request.outputSuffix,
                timestamp = timestamp,
                exists = { candidate -> parent.resolve(candidate).exists() }
            )
        } else {
            VideoEditGeometry.resolveExportedOriginalFileName(
                sourceFileName = primaryName,
                exists = { candidate ->
                    !candidate.equals(primaryName, ignoreCase = true) &&
                        parent.resolve(candidate).exists()
                }
            )
        }

        val workDir = File(service.cacheDir, "video_edit_${System.nanoTime()}")
        if (!workDir.mkdirs() && !workDir.isDirectory) {
            throw IOException("Failed to create temp directory: $workDir")
        }

        val tempInputFiles = mutableListOf<File>()
        try {
            postProgress(displayOutputName, 0, indeterminate = true)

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
                        postProgress(displayOutputName, progress, indeterminate = false)
                    }
                }
            )

            throwIfInterrupted()
            postProgress(displayOutputName, 100, indeterminate = false)
            val (finalOutputName, finalSizeBytes) = if (isMerge) {
                val mergeOutputName = VideoEditGeometry.resolveTimestampedOutputFileName(
                    sourceFileName = primaryName,
                    suffix = request.outputSuffix,
                    timestamp = timestamp,
                    exists = { candidate -> parent.resolve(candidate).exists() }
                )
                writeResultToTarget(tempOutput, parent, mergeOutputName, backupSource = null)
            } else {
                writeResultToTarget(
                    localOutput = tempOutput,
                    parent = parent,
                    tempNameHint = displayOutputName,
                    backupSource = BackupSourceSpec(
                        sourcePath = primarySource,
                        sourceFileName = primaryName,
                        suffix = request.outputSuffix,
                        timestamp = timestamp
                    )
                )
            }
            val sizeText = finalSizeBytes.asFileSize().formatHumanReadable(service)
            val summary = getString(R.string.video_edit_summary_success, finalOutputName, sizeText)
            postResultNotification(
                title = getString(R.string.video_edit_result_success_title),
                text = summary,
                parent = parent,
                isError = false
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            val reason = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            postResultNotification(
                title = getString(R.string.video_edit_summary_failed),
                text = getString(R.string.video_edit_result_failed_format, displayOutputName, reason),
                parent = parent,
                isError = true
            )
            showToastOnMain(getString(R.string.video_edit_summary_failed))
        } finally {
            tempInputFiles.forEach { runCatching { it.delete() } }
            runCatching { workDir.deleteRecursively() }
        }
    }

    private data class BackupSourceSpec(
        val sourcePath: Path,
        val sourceFileName: String,
        val suffix: String,
        val timestamp: String
    )

    @Throws(IOException::class)
    private fun writeResultToTarget(
        localOutput: File,
        parent: Path,
        tempNameHint: String,
        backupSource: BackupSourceSpec?
    ): Pair<String, Long> {
        val tempTarget = parent.resolve(".${tempNameHint}.vfiles_tmp_${System.nanoTime()}")
        FileJobTempCleanup.registerTempFile(tempTarget)
        try {
            tempTarget.newOutputStream(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { out ->
                localOutput.inputStream().use { input ->
                    input.copyTo(out)
                }
            }

            var movedBackupPath: Path? = null
            try {
                val targetName = if (backupSource != null) {
                    val backupName = VideoEditGeometry.resolveBackupFileName(
                        sourceFileName = backupSource.sourceFileName,
                        suffix = backupSource.suffix,
                        timestamp = backupSource.timestamp,
                        exists = { candidate -> parent.resolve(candidate).exists() }
                    )
                    val backupPath = parent.resolve(backupName)
                    backupSource.sourcePath.moveTo(backupPath)
                    movedBackupPath = backupPath
                    VideoEditGeometry.resolveExportedOriginalFileName(
                        sourceFileName = backupSource.sourceFileName,
                        exists = { candidate -> parent.resolve(candidate).exists() }
                    )
                } else {
                    tempNameHint
                }
                val targetPath = parent.resolve(targetName)
                moveOrWriteTarget(localOutput, tempTarget, targetPath)
                return targetName to localOutput.length()
            } catch (e: IOException) {
                if (movedBackupPath != null && backupSource != null) {
                    runCatching { movedBackupPath.moveTo(backupSource.sourcePath) }
                }
                throw e
            }
        } finally {
            runCatching { tempTarget.deleteIfExists() }
            FileJobTempCleanup.unregisterTempFile(tempTarget)
        }
    }

    @Throws(IOException::class)
    private fun moveOrWriteTarget(
        localOutput: File,
        tempTarget: Path,
        targetPath: Path
    ) {
        try {
            tempTarget.moveTo(targetPath, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            try {
                targetPath.newOutputStream(
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                ).use { out ->
                    localOutput.inputStream().use { input ->
                        input.copyTo(out)
                    }
                }
            } catch (e: IOException) {
                runCatching { targetPath.deleteIfExists() }
                throw e
            }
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

    @SuppressLint("MissingPermission")
    private fun postResultNotification(
        title: String,
        text: String,
        parent: Path,
        isError: Boolean
    ) {
        val notificationId = NotificationIds.nextVideoEditResultId()
        val builder = videoEditResultNotificationTemplate.createBuilder(service)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        if (!isError) {
            val intent = FileListActivity.createViewIntent(parent)
            val pendingIntent = PendingIntent.getActivity(
                service,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setContentIntent(pendingIntent)
        }
        notificationManager.notify(notificationId, builder.build())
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
