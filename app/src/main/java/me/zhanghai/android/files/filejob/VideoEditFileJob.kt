/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.os.Environment
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java8.nio.file.Path
import java8.nio.file.Paths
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
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.provider.linux.media.MediaScanner
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.videoedit.VideoEditDiagnosticSession
import me.zhanghai.android.files.videoedit.VideoEditGeometry
import me.zhanghai.android.files.videoedit.VideoEditLogStore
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
        val editKind = when (request) {
            is VideoEditRequest.Trim -> ActiveVideoEditKind.TRIM
            is VideoEditRequest.RotateFlip -> ActiveVideoEditKind.ROTATE_FLIP
            is VideoEditRequest.Crop -> ActiveVideoEditKind.CROP
            is VideoEditRequest.Merge -> ActiveVideoEditKind.MERGE
        }
        val primarySource = request.primarySource
        val hasRemoteSource = sourcePaths.any { !it.isLinuxPath }
        val isMerge = request is VideoEditRequest.Merge
        val exportAsNewFile = isMerge || hasRemoteSource
        val targetParent = if (hasRemoteSource) {
            resolveLocalExportDirectory(request.outputDirectory)
        } else {
            primarySource.parent
                ?: throw IOException("Missing parent directory for $primarySource")
        }
        val primaryName = primarySource.fileName?.toString().orEmpty().ifEmpty { "video.mp4" }
        val timestamp = VideoEditGeometry.formatFileTimestamp()
        val displayOutputName = if (exportAsNewFile) {
            VideoEditGeometry.resolveTimestampedOutputFileName(
                sourceFileName = primaryName,
                suffix = request.outputSuffix,
                timestamp = timestamp,
                exists = { candidate -> targetParent.resolve(candidate).exists() }
            )
        } else {
            VideoEditGeometry.resolveExportedOriginalFileName(
                sourceFileName = primaryName,
                exists = { candidate ->
                    !candidate.equals(primaryName, ignoreCase = true) &&
                        targetParent.resolve(candidate).exists()
                }
            )
        }

        val directTempTarget = tryPrepareDirectTempTarget(targetParent, displayOutputName)
        val workDir = if (directTempTarget == null) {
            File(service.cacheDir, "video_edit_${System.nanoTime()}").also { dir ->
                if (!dir.mkdirs() && !dir.isDirectory) {
                    throw IOException("Failed to create temp directory: $dir")
                }
            }
        } else {
            null
        }
        if (directTempTarget != null) {
            FileJobTempCleanup.registerTempFile(directTempTarget)
        }

        val diagnostics = VideoEditDiagnosticSession(
            request = request,
            sourcePaths = sourcePaths,
            outputName = displayOutputName,
            targetParent = targetParent
        )
        val wakeLock = runCatching {
            val pm = service.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VFiles:VideoEditJob")?.apply {
                setReferenceCounted(false)
                acquire(2L * 60L * 60L * 1000L)
            }
        }.getOrNull()
        try {
            ActiveVideoEditRegistry.register(id, sourcePaths, editKind)
            postProgress(displayOutputName, 0, indeterminate = true)

            val tempOutput = directTempTarget?.toFile() ?: File(checkNotNull(workDir), "output.mp4")
            var lastNotifiedProgress = -1
            var lastNotifyTime = 0L

            val engine = VideoTransformEngine(service)
            engine.execute(
                inputPaths = sourcePaths,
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
                },
                diagnostics = diagnostics
            )

            throwIfInterrupted()
            postProgress(displayOutputName, 100, indeterminate = false)
            val backupSpec = if (exportAsNewFile) {
                null
            } else {
                BackupSourceSpec(
                    sourcePath = primarySource,
                    sourceFileName = primaryName,
                    suffix = request.outputSuffix,
                    timestamp = timestamp
                )
            }
            val finalHintName = if (exportAsNewFile) {
                VideoEditGeometry.resolveTimestampedOutputFileName(
                    sourceFileName = primaryName,
                    suffix = request.outputSuffix,
                    timestamp = timestamp,
                    exists = { candidate -> targetParent.resolve(candidate).exists() }
                )
            } else {
                displayOutputName
            }
            val (finalOutputName, finalSizeBytes) = if (directTempTarget != null) {
                finalizeDirectTempTarget(
                    tempTarget = directTempTarget,
                    tempOutputFile = tempOutput,
                    parent = targetParent,
                    tempNameHint = finalHintName,
                    backupSource = backupSpec
                )
            } else {
                writeResultToTarget(
                    localOutput = tempOutput,
                    parent = targetParent,
                    tempNameHint = finalHintName,
                    backupSource = backupSpec
                )
            }
            ActiveVideoEditRegistry.unregister(id)
            ActiveVideoEditRegistry.notifyDirectoryCompleted(targetParent)
            val sizeText = finalSizeBytes.asFileSize().formatHumanReadable(service)
            val summary = getString(R.string.video_edit_summary_success, finalOutputName, sizeText)
            if (diagnostics.hasFallback) {
                diagnostics.recordEvent("Completed after fallback: output=$finalOutputName (${finalSizeBytes}B)")
                VideoEditLogStore.writeLog(
                    context = service,
                    session = diagnostics,
                    outcome = "fallback_ok"
                )
            }
            postResultNotification(
                title = getString(R.string.video_edit_result_success_title),
                text = summary,
                targetDir = targetParent,
                isError = false
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            VideoEditLogStore.writeLog(
                context = service,
                session = diagnostics,
                outcome = "failed",
                error = e
            )
            val logDirPath = Paths.get(VideoEditLogStore.ensureLogDirectory(service).absolutePath)
            val reason = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            postResultNotification(
                title = getString(R.string.video_edit_summary_failed),
                text = getString(R.string.video_edit_result_failed_format, displayOutputName, reason),
                targetDir = logDirPath,
                isError = true
            )
            showToastOnMain(getString(R.string.video_edit_summary_failed))
        } finally {
            runCatching {
                if (wakeLock != null && wakeLock.isHeld) {
                    wakeLock.release()
                }
            }
            ActiveVideoEditRegistry.unregister(id)
            if (directTempTarget != null) {
                runCatching { directTempTarget.deleteIfExists() }
                FileJobTempCleanup.unregisterTempFile(directTempTarget)
            }
            workDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    private fun tryPrepareDirectTempTarget(parent: Path, nameHint: String): Path? {
        if (!parent.isLinuxPath) return null
        val candidate = parent.resolve(".${nameHint}.vfiles_tmp_${System.nanoTime()}")
        val candidateFile = candidate.toFile()
        val writable = try {
            candidateFile.createNewFile().also { created ->
                if (created) candidateFile.delete()
            }
        } catch (_: IOException) {
            false
        }
        return if (writable) candidate else null
    }

    @Throws(IOException::class)
    private fun finalizeDirectTempTarget(
        tempTarget: Path,
        tempOutputFile: File,
        parent: Path,
        tempNameHint: String,
        backupSource: BackupSourceSpec?
    ): Pair<String, Long> {
        val finalSize = tempOutputFile.length()
        if (parent.isLinuxPath && tempTarget.isLinuxPath &&
            (backupSource == null || backupSource.sourcePath.isLinuxPath)
        ) {
            val targetName = finalizeLocalLinuxRenameSwap(
                tempTarget = tempTarget,
                parent = parent,
                tempNameHint = tempNameHint,
                backupSource = backupSource
            )
            return targetName to finalSize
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
            tempTarget.moveTo(targetPath, StandardCopyOption.REPLACE_EXISTING)
            return targetName to finalSize
        } catch (e: IOException) {
            if (movedBackupPath != null && backupSource != null) {
                runCatching { movedBackupPath.moveTo(backupSource.sourcePath) }
            }
            throw e
        }
    }

    /**
     * Performs the backup + replacement renames on local storage before issuing a single ordered
     * [MediaScanner.scanAll] call, avoiding concurrent intermediate MediaStore scans for the
     * transiently removed target name and hidden temp file.
     */
    @Throws(IOException::class)
    private fun finalizeLocalLinuxRenameSwap(
        tempTarget: Path,
        parent: Path,
        tempNameHint: String,
        backupSource: BackupSourceSpec?
    ): String {
        val tempFile = tempTarget.toFile()
        var movedBackupPath: Path? = null
        var movedBackupFile: File? = null
        try {
            val targetName = if (backupSource != null) {
                val backupName = VideoEditGeometry.resolveBackupFileName(
                    sourceFileName = backupSource.sourceFileName,
                    suffix = backupSource.suffix,
                    timestamp = backupSource.timestamp,
                    exists = { candidate -> parent.resolve(candidate).exists() }
                )
                val backupPath = parent.resolve(backupName)
                val sourceFile = backupSource.sourcePath.toFile()
                val backupFile = backupPath.toFile()
                if (!sourceFile.renameTo(backupFile)) {
                    backupSource.sourcePath.moveTo(backupPath)
                }
                movedBackupPath = backupPath
                movedBackupFile = backupFile
                VideoEditGeometry.resolveExportedOriginalFileName(
                    sourceFileName = backupSource.sourceFileName,
                    exists = { candidate -> parent.resolve(candidate).exists() }
                )
            } else {
                tempNameHint
            }
            val targetPath = parent.resolve(targetName)
            val targetFile = targetPath.toFile()
            if (targetFile.exists() && targetFile != tempFile) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempTarget.moveTo(targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            ensureDistinctTargetTimestamp(targetFile, movedBackupFile)
            val toScan = buildList {
                movedBackupFile?.let { add(it) }
                add(targetFile)
            }
            runCatching { MediaScanner.scanAll(toScan) }
            return targetName
        } catch (e: IOException) {
            if (movedBackupPath != null && backupSource != null) {
                val sourceFile = backupSource.sourcePath.toFile()
                val backupFile = movedBackupFile
                if (backupFile == null || !backupFile.renameTo(sourceFile)) {
                    runCatching { movedBackupPath.moveTo(backupSource.sourcePath) }
                }
            }
            throw e
        }
    }

    private fun ensureDistinctTargetTimestamp(targetFile: File, backupFile: File?) {
        val backupMtime = backupFile?.lastModified() ?: return
        if (backupMtime <= 0L) return
        val targetMtime = targetFile.lastModified()
        if (targetMtime == backupMtime) {
            val nudged = maxOf(System.currentTimeMillis(), backupMtime + 1_000L)
            runCatching { targetFile.setLastModified(nudged) }
        }
    }

    @Throws(IOException::class)
    private fun resolveLocalExportDirectory(requested: Path?): Path {
        val candidate = requested?.takeIf { it.isLinuxPath }
            ?: Settings.REMOTE_VIDEO_EXPORT_DIRECTORY.value.takeIf { it.isLinuxPath }
            ?: @Suppress("DEPRECATION") Paths.get(
                Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES
                ).absolutePath,
                "VFiles"
            )
        val dir = candidate.toFile()
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create export directory: $dir")
        }
        return candidate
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
                    input.copyTo(out, COPY_BUFFER_SIZE)
                }
            }

            if (parent.isLinuxPath && tempTarget.isLinuxPath &&
                (backupSource == null || backupSource.sourcePath.isLinuxPath)
            ) {
                val targetName = finalizeLocalLinuxRenameSwap(
                    tempTarget = tempTarget,
                    parent = parent,
                    tempNameHint = tempNameHint,
                    backupSource = backupSource
                )
                return targetName to localOutput.length()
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
                        input.copyTo(out, COPY_BUFFER_SIZE)
                    }
                }
            } catch (e: IOException) {
                runCatching { targetPath.deleteIfExists() }
                throw e
            }
        }
    }

    private fun postProgress(fileName: String, progress: Int, indeterminate: Boolean) {
        ActiveVideoEditRegistry.updateProgress(id, progress, indeterminate)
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
        targetDir: Path,
        isError: Boolean
    ) {
        val notificationId = NotificationIds.nextVideoEditResultId()
        val intent = FileListActivity.createViewIntent(targetDir)
        val pendingIntent = PendingIntent.getActivity(
            service,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = videoEditResultNotificationTemplate.createBuilder(service)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pendingIntent)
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

    companion object {
        private const val COPY_BUFFER_SIZE = 256 * 1024
    }
}
