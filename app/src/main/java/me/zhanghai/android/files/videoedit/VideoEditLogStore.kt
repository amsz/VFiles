/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.ExportException
import java8.nio.file.Path
import me.zhanghai.android.files.BuildConfig
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory diagnostic collector attached to a single video edit job.
 * Zero disk I/O occurs unless the job fails or falls back from lossless remux to re-encoding.
 */
class VideoEditDiagnosticSession(
    val request: VideoEditRequest,
    val sourcePaths: List<Path>,
    val outputName: String,
    val targetParent: Path
) {
    val startTimeMs: Long = System.currentTimeMillis()
    private val events = CopyOnWriteArrayList<String>()

    @Volatile
    var hasFallback: Boolean = false
        private set

    fun recordEvent(message: String) {
        val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        events.add("[+${elapsedMs}ms] $message")
    }

    fun recordWarning(message: String) {
        val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        events.add("[+${elapsedMs}ms] WARN: $message")
    }

    fun recordFallback(stage: String, error: Throwable) {
        hasFallback = true
        val elapsedMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(0L)
        val detail = "${error.javaClass.simpleName}: ${error.message.orEmpty()}"
        events.add("[+${elapsedMs}ms] FALLBACK ($stage): $detail")
        events.add(error.stackTraceToString().trimEnd())
    }

    fun snapshotEvents(): List<String> = events.toList()
}

/**
 * Persists diagnostic logs for failed or lossless-fallback video edit jobs under the app's
 * external files directory (`<externalFilesDir>/video_edit_logs`), automatically pruning older
 * files to keep disk usage bounded.
 */
object VideoEditLogStore {

    private const val TAG = "VideoEditLogStore"
    internal const val LOG_DIR_NAME = "video_edit_logs"
    internal const val MAX_LOG_FILES = 30

    private val FILE_TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)
    private val HEADER_TIME_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    fun resolveLogDirectory(context: Context): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(baseDir, LOG_DIR_NAME)
    }

    fun ensureLogDirectory(context: Context): File {
        val dir = resolveLogDirectory(context)
        if (!dir.isDirectory) {
            dir.mkdirs()
        }
        return dir
    }

    fun countLogFiles(logDir: File): Int {
        if (!logDir.isDirectory) return 0
        return logDir.listFiles { file -> file.isFile && file.name.endsWith(".log") }?.size ?: 0
    }

    @OptIn(UnstableApi::class)
    fun writeLog(
        context: Context,
        session: VideoEditDiagnosticSession,
        outcome: String,
        error: Throwable? = null
    ): File? = runCatching {
        val logDir = ensureLogDirectory(context)
        val sourceSummaries = session.sourcePaths.mapIndexed { index, path ->
            val meta = runCatching { VideoMediaInspector.inspect(context, path) }.getOrNull()
            formatSourceSummary(index, path, meta)
        }
        val content = buildLogContent(
            session = session,
            outcome = outcome,
            elapsedMs = (System.currentTimeMillis() - session.startTimeMs).coerceAtLeast(0L),
            sourceSummaries = sourceSummaries,
            error = error
        )
        writeLogToDirectory(
            logDir = logDir,
            operation = session.request.outputSuffix,
            outcome = outcome,
            content = content,
            maxFiles = MAX_LOG_FILES
        )
    }.onFailure { err ->
        Log.w(TAG, "Failed to write video edit diagnostic log", err)
    }.getOrNull()

    internal fun writeLogToDirectory(
        logDir: File,
        operation: String,
        outcome: String,
        content: String,
        now: LocalDateTime = LocalDateTime.now(),
        maxFiles: Int = MAX_LOG_FILES
    ): File {
        if (!logDir.isDirectory) {
            logDir.mkdirs()
        }
        val stamp = now.format(FILE_TIME_FORMATTER)
        val safeOp = operation.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]"), "_")
        val safeOutcome = outcome.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9_-]"), "_")
        val baseName = "${stamp}_${safeOp}_${safeOutcome}"
        var target = File(logDir, "$baseName.log")
        var suffix = 1
        while (target.exists()) {
            target = File(logDir, "${baseName}_$suffix.log")
            suffix++
        }
        target.writeText(content, Charsets.UTF_8)
        pruneOldLogs(logDir, maxFiles)
        return target
    }

    internal fun pruneOldLogs(logDir: File, maxFiles: Int = MAX_LOG_FILES) {
        if (maxFiles <= 0 || !logDir.isDirectory) return
        val logs = logDir.listFiles { file -> file.isFile && file.name.endsWith(".log") }
            ?: return
        if (logs.size <= maxFiles) return
        logs.sortWith(
            compareByDescending<File> { it.lastModified() }
                .thenByDescending { it.name }
        )
        for (i in maxFiles until logs.size) {
            logs[i].delete()
        }
    }

    @OptIn(UnstableApi::class)
    internal fun buildLogContent(
        session: VideoEditDiagnosticSession,
        outcome: String,
        elapsedMs: Long,
        sourceSummaries: List<String>,
        error: Throwable?,
        now: LocalDateTime = LocalDateTime.now()
    ): String = buildString {
        appendLine("=== VFiles Video Transform Diagnostic Log ===")
        appendLine("Timestamp: ${now.format(HEADER_TIME_FORMATTER)}")
        appendLine("Outcome: $outcome")
        appendLine("ElapsedMs: $elapsedMs")
        appendLine("AppVersion: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine(
            "Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} " +
                "(API ${Build.VERSION.SDK_INT}) / hw=${Build.HARDWARE}"
        )
        appendLine()
        appendLine("--- Request ---")
        appendLine("OutputName: ${session.outputName}")
        appendLine("TargetParent: ${session.targetParent}")
        appendLine("Details: ${formatRequest(session.request)}")
        appendLine()
        appendLine("--- Sources (${sourceSummaries.size}) ---")
        sourceSummaries.forEach { appendLine(it) }
        val events = session.snapshotEvents()
        if (events.isNotEmpty()) {
            appendLine()
            appendLine("--- Events (${events.size}) ---")
            events.forEach { appendLine(it) }
        }
        if (error != null) {
            appendLine()
            appendLine("--- Error ---")
            if (error is ExportException) {
                appendLine("ExportErrorCode: ${error.errorCodeName} (${error.errorCode})")
            }
            val causeExport = generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<ExportException>()
                .firstOrNull()
            if (causeExport != null && causeExport !== error) {
                appendLine("CauseExportErrorCode: ${causeExport.errorCodeName} (${causeExport.errorCode})")
            }
            appendLine(error.stackTraceToString().trimEnd())
        }
    }

    private fun formatRequest(request: VideoEditRequest): String = when (request) {
        is VideoEditRequest.Trim -> {
            val segs = request.effectiveSegments
            val segDetail = if (segs.size > 1) {
                ", segments=[${segs.joinToString { "${it.startMs}..${it.endMs}" }}]"
            } else {
                ""
            }
            "Trim(startMs=${request.startMs}, endMs=${request.endMs}$segDetail, " +
                "quickMode=${request.quickMode}, quality=${request.quality})"
        }
        is VideoEditRequest.RotateFlip ->
            "RotateFlip(rotation=${request.spec.normalizedRotationDegrees}, " +
                "flipH=${request.spec.flipHorizontal}, flipV=${request.spec.flipVertical}, " +
                "pureRotation=${request.spec.isPureRotation}, quality=${request.quality})"
        is VideoEditRequest.Crop ->
            "Crop(rect=[${request.cropRect.left}, ${request.cropRect.top}, " +
                "${request.cropRect.right}, ${request.cropRect.bottom}], quality=${request.quality})"
        is VideoEditRequest.Merge ->
            "Merge(clips=${request.sources.size}, quickMode=${request.quickMode}, " +
                "quality=${request.quality})"
    }

    private fun formatSourceSummary(index: Int, path: Path, meta: VideoMetadata?): String {
        val base = "[$index] path=$path"
        if (meta == null) return "$base (metadata unavailable)"
        return "$base | size=${meta.fileSizeBytes}B | duration=${meta.durationMs}ms | " +
            "coded=${meta.rawWidth}x${meta.rawHeight} | display=${meta.displayWidth}x${meta.displayHeight} | " +
            "rot=${meta.rotationDegrees} | sar=${meta.pixelWidthHeightRatio} | " +
            "bitrate=${meta.bitrateBps}bps | fps=${meta.frameRate} | hasAudio=${meta.hasAudio}"
    }
}
