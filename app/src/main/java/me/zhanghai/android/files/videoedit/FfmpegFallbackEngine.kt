/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * FFmpeg / FFprobe universal fallback engine for containers and codecs not natively supported by
 * Android Media3 / platform MediaCodec (e.g. WMV/ASF, legacy AVI with DivX/WMV3/AC-3/WMA, RMVB,
 * VOB/MPEG-2, FLV, OGV).
 *
 * Always produces universally playable `.mp4` output (`H.264 yuv420p` + `AAC` + `+faststart`).
 * Pure command-building and metadata-parsing helpers are exposed as `internal` for JVM unit tests.
 */
object FfmpegFallbackEngine {

    private const val TAG = "FfmpegFallbackEngine"
    private const val STAGE_COPY_BUFFER_SIZE = 256 * 1024

    /**
     * Probes video metadata via `FFprobeKit` when platform `MediaMetadataRetriever`/`MediaExtractor`
     * fails or cannot parse a legacy container (e.g. WMV/ASF, RMVB, legacy AVI).
     */
    fun inspectMetadata(context: Context, path: Path): VideoMetadata? = runCatching {
        withReadableInput(context, path, allowStageFallback = false) { inputSpec, fallbackSize ->
            val session = FFprobeKit.getMediaInformation(inputSpec, 10_000)
            val info = session.mediaInformation ?: return@withReadableInput null
            val streams = info.streams.orEmpty()
            val videoStream = streams.firstOrNull { it.type.equals("video", ignoreCase = true) }
                ?: return@withReadableInput null
            val hasAudio = streams.any { it.type.equals("audio", ignoreCase = true) }

            val durationSec = info.duration?.toDoubleOrNull()
                ?: videoStream.getStringProperty("duration")?.toDoubleOrNull()
                ?: 0.0
            val durationMs = if (durationSec.isFinite() && durationSec > 0.0) {
                (durationSec * 1000.0).roundToLong()
            } else {
                0L
            }
            val rawWidth = videoStream.width?.toInt() ?: 0
            val rawHeight = videoStream.height?.toInt() ?: 0
            val bitrateBps = info.bitrate?.toDoubleOrNull()?.roundToInt()
                ?: videoStream.bitrate?.toDoubleOrNull()?.roundToInt()
                ?: 0
            val fps = parseFractionFps(videoStream.averageFrameRate)
                .takeIf { it > 0f }
                ?: parseFractionFps(videoStream.realFrameRate).takeIf { it > 0f }
                ?: 30f
            val sar = parseSampleAspectRatio(videoStream.sampleAspectRatio)
            val rotation = parseRotationDegrees(
                tagRotate = videoStream.tags?.optString("rotate"),
                allPropsJson = videoStream.allProperties?.toString()
            )
            val fileSize = if (path.isLinuxPath) {
                path.toFile().length().coerceAtLeast(0L)
            } else {
                info.size?.toLongOrNull()?.coerceAtLeast(0L) ?: fallbackSize
            }
            VideoMetadata(
                durationMs = durationMs,
                rawWidth = rawWidth,
                rawHeight = rawHeight,
                rotationDegrees = rotation,
                bitrateBps = bitrateBps,
                frameRate = fps,
                hasAudio = hasAudio,
                pixelWidthHeightRatio = sar,
                fileSizeBytes = fileSize
            )
        }
    }.getOrNull()

    /**
     * Extracts a single preview/thumbnail frame at [timeMs] via FFmpeg.
     */
    fun extractFrameAtMs(
        context: Context,
        path: Path,
        timeMs: Long,
        maxWidthPx: Int = 960,
        maxHeightPx: Int = 540
    ): Bitmap? = runCatching {
        withReadableInput(context, path, allowStageFallback = false) { inputSpec, _ ->
            val tmpFile = File.createTempFile("vfiles_ffframe_", ".jpg", context.cacheDir)
            try {
                val args = buildExtractFrameArgs(
                    inputSpec = inputSpec,
                    outputJpgPath = tmpFile.absolutePath,
                    timeMs = timeMs.coerceAtLeast(0L),
                    maxWidthPx = maxWidthPx,
                    maxHeightPx = maxHeightPx
                )
                val session = FFmpegKit.executeWithArguments(args)
                if (ReturnCode.isSuccess(session.returnCode) && tmpFile.length() > 0L) {
                    BitmapFactory.decodeFile(tmpFile.absolutePath)
                } else {
                    null
                }
            } finally {
                runCatching { tmpFile.delete() }
            }
        }
    }.getOrNull()

    /**
     * Progressively extracts [count] filmstrip thumbnails via FFmpeg when platform
     * `MediaMetadataRetriever` cannot decode the container/codec.
     */
    fun extractFilmstripThumbnails(
        context: Context,
        path: Path,
        durationMs: Long,
        count: Int = 8,
        targetHeightPx: Int = 96,
        shouldContinue: () -> Boolean = { true },
        onFrameDecoded: ((Int, Bitmap) -> Unit)? = null
    ): List<Bitmap> {
        if (count <= 0 || durationMs <= 0L) return emptyList()
        return runCatching {
            withReadableInput(context, path, allowStageFallback = false) { inputSpec, _ ->
                val result = ArrayList<Bitmap>(count)
                val stepMs = durationMs / count
                for (i in 0 until count) {
                    if (!shouldContinue()) break
                    val timeMs = (i * stepMs + stepMs / 2L).coerceIn(0L, durationMs)
                    val tmpFile = File.createTempFile("vfiles_ffthumb_", ".jpg", context.cacheDir)
                    try {
                        val args = buildExtractFrameArgs(
                            inputSpec = inputSpec,
                            outputJpgPath = tmpFile.absolutePath,
                            timeMs = timeMs,
                            maxWidthPx = targetHeightPx * 2,
                            maxHeightPx = targetHeightPx
                        )
                        val session = FFmpegKit.executeWithArguments(args)
                        if (ReturnCode.isSuccess(session.returnCode) && tmpFile.length() > 0L) {
                            val bmp = BitmapFactory.decodeFile(tmpFile.absolutePath)
                            if (bmp != null) {
                                result.add(bmp)
                                onFrameDecoded?.invoke(i, bmp)
                            }
                        }
                    } finally {
                        runCatching { tmpFile.delete() }
                    }
                }
                result
            }
        }.getOrDefault(emptyList())
    }

    @Throws(IOException::class)
    fun executeTrim(
        context: Context,
        inputPath: Path,
        outputFile: File,
        startMs: Long,
        endMs: Long,
        clipToEnd: Boolean,
        meta: VideoMetadata,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val targetBitrate = resolveTargetBitrate(meta.displayWidth, meta.displayHeight, meta, quality)
        val expectedDurMs = if (clipToEnd) {
            (meta.durationMs - startMs).coerceAtLeast(1_000L)
        } else {
            (endMs - startMs).coerceAtLeast(1_000L)
        }
        diagnostics?.recordEvent(
            "ffmpegTrim(range=${startMs}..${endMs}ms, clipToEnd=$clipToEnd, bitrate=$targetBitrate, hasAudio=${meta.hasAudio})"
        )
        withReadableInput(context, inputPath, allowStageFallback = true) { inputSpec, _ ->
            val args = buildTrimArgs(
                inputSpec = inputSpec,
                outputPath = outputFile.absolutePath,
                startMs = startMs,
                durationMs = if (clipToEnd) null else (endMs - startMs).coerceAtLeast(100L),
                targetVideoBitrateBps = targetBitrate,
                audioBitrateBps = quality.audioBitrateBps,
                hasAudio = meta.hasAudio
            )
            runFfmpegWithProgress(args, outputFile, expectedDurMs, onProgress, diagnostics)
        }
    }

    @Throws(IOException::class)
    fun executeRotateFlip(
        context: Context,
        inputPath: Path,
        outputFile: File,
        spec: VideoRotateFlipSpec,
        meta: VideoMetadata,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val rotated90 = spec.normalizedRotationDegrees == 90 || spec.normalizedRotationDegrees == 270
        val outW = if (rotated90) meta.displayHeight else meta.displayWidth
        val outH = if (rotated90) meta.displayWidth else meta.displayHeight
        val targetBitrate = resolveTargetBitrate(outW, outH, meta, quality)
        val expectedDurMs = meta.durationMs.coerceAtLeast(1_000L)
        diagnostics?.recordEvent(
            "ffmpegRotateFlip(rot=${spec.normalizedRotationDegrees}, flipH=${spec.flipHorizontal}, " +
                "flipV=${spec.flipVertical}, bitrate=$targetBitrate, hasAudio=${meta.hasAudio})"
        )
        withReadableInput(context, inputPath, allowStageFallback = true) { inputSpec, _ ->
            val args = buildRotateFlipArgs(
                inputSpec = inputSpec,
                outputPath = outputFile.absolutePath,
                spec = spec,
                targetVideoBitrateBps = targetBitrate,
                audioBitrateBps = quality.audioBitrateBps,
                hasAudio = meta.hasAudio
            )
            runFfmpegWithProgress(args, outputFile, expectedDurMs, onProgress, diagnostics)
        }
    }

    @Throws(IOException::class)
    fun executeCrop(
        context: Context,
        inputPath: Path,
        outputFile: File,
        cropRect: VideoCropRect,
        meta: VideoMetadata,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val baseW = meta.displayWidth.takeIf { it > 0 } ?: 1280
        val baseH = meta.displayHeight.takeIf { it > 0 } ?: 720
        val (outW, outH) = VideoEditGeometry.computeCroppedEvenSize(baseW, baseH, cropRect)
        val targetBitrate = resolveTargetBitrate(outW, outH, meta, quality)
        val expectedDurMs = meta.durationMs.coerceAtLeast(1_000L)
        diagnostics?.recordEvent(
            "ffmpegCrop(out=${outW}x${outH}, bitrate=$targetBitrate, hasAudio=${meta.hasAudio})"
        )
        withReadableInput(context, inputPath, allowStageFallback = true) { inputSpec, _ ->
            val args = buildCropArgs(
                inputSpec = inputSpec,
                outputPath = outputFile.absolutePath,
                cropRect = cropRect,
                targetVideoBitrateBps = targetBitrate,
                audioBitrateBps = quality.audioBitrateBps,
                hasAudio = meta.hasAudio
            )
            runFfmpegWithProgress(args, outputFile, expectedDurMs, onProgress, diagnostics)
        }
    }

    /**
     * Transcodes a single merge clip into a uniform H.264 / 48kHz stereo AAC `.mp4` part at
     * [targetWidth]x[targetHeight] (letterboxed to preserve aspect ratio). When [requireAudio] is
     * true and the clip has no audio stream, synthesizes a matching silent AAC track so downstream
     * lossless/sequence concatenation stays in sync.
     */
    @Throws(IOException::class)
    fun transcodeMergePart(
        context: Context,
        inputPath: Path,
        outputFile: File,
        meta: VideoMetadata,
        targetWidth: Int,
        targetHeight: Int,
        targetVideoBitrateBps: Int,
        quality: VideoQuality,
        requireAudio: Boolean,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val expectedDurMs = meta.durationMs.coerceAtLeast(1_000L)
        diagnostics?.recordEvent(
            "ffmpegMergePart(target=${targetWidth}x${targetHeight}, bitrate=$targetVideoBitrateBps, " +
                "clipHasAudio=${meta.hasAudio}, requireAudio=$requireAudio)"
        )
        withReadableInput(context, inputPath, allowStageFallback = true) { inputSpec, _ ->
            val args = buildMergePartArgs(
                inputSpec = inputSpec,
                outputPath = outputFile.absolutePath,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                targetVideoBitrateBps = targetVideoBitrateBps,
                audioBitrateBps = quality.audioBitrateBps,
                clipHasAudio = meta.hasAudio,
                requireAudio = requireAudio
            )
            runFfmpegWithProgress(args, outputFile, expectedDurMs, onProgress, diagnostics)
        }
    }

    // ---- Pure command builders (unit-tested on JVM) ----

    internal fun buildExtractFrameArgs(
        inputSpec: String,
        outputJpgPath: String,
        timeMs: Long,
        maxWidthPx: Int,
        maxHeightPx: Int
    ): Array<String> = arrayOf(
        "-hide_banner",
        "-loglevel", "error",
        "-ss", formatSeconds(timeMs),
        "-i", inputSpec,
        "-frames:v", "1",
        "-vf", "scale='min($maxWidthPx,iw)':'min($maxHeightPx,ih)':force_original_aspect_ratio=decrease",
        "-f", "image2",
        "-vcodec", "mjpeg",
        "-q:v", "5",
        "-y",
        outputJpgPath
    )

    internal fun buildTrimArgs(
        inputSpec: String,
        outputPath: String,
        startMs: Long,
        durationMs: Long?,
        targetVideoBitrateBps: Int,
        audioBitrateBps: Int,
        hasAudio: Boolean
    ): Array<String> {
        val args = ArrayList<String>(32)
        args.addAll(listOf("-hide_banner", "-loglevel", "warning"))
        if (startMs > 0L) {
            args.addAll(listOf("-ss", formatSeconds(startMs)))
        }
        args.addAll(listOf("-i", inputSpec))
        if (durationMs != null && durationMs > 0L) {
            args.addAll(listOf("-t", formatSeconds(durationMs)))
        }
        args.addAll(listOf("-map", "0:v:0"))
        if (hasAudio) {
            args.addAll(listOf("-map", "0:a:0?"))
        }
        args.addAll(listOf("-vf", SQUARE_EVEN_SCALE_FILTER))
        appendVideoEncodeArgs(args, targetVideoBitrateBps)
        appendAudioEncodeArgs(args, hasAudio, audioBitrateBps)
        appendMp4OutputArgs(args, outputPath)
        return args.toTypedArray()
    }

    internal fun buildRotateFlipArgs(
        inputSpec: String,
        outputPath: String,
        spec: VideoRotateFlipSpec,
        targetVideoBitrateBps: Int,
        audioBitrateBps: Int,
        hasAudio: Boolean
    ): Array<String> {
        val filters = mutableListOf<String>()
        if (spec.flipHorizontal) filters.add("hflip")
        if (spec.flipVertical) filters.add("vflip")
        when (spec.normalizedRotationDegrees) {
            90 -> filters.add("transpose=1")
            180 -> {
                filters.add("hflip")
                filters.add("vflip")
            }
            270 -> filters.add("transpose=2")
        }
        filters.add(SQUARE_EVEN_SCALE_FILTER)

        val args = ArrayList<String>(32)
        args.addAll(listOf("-hide_banner", "-loglevel", "warning", "-i", inputSpec))
        args.addAll(listOf("-map", "0:v:0"))
        if (hasAudio) {
            args.addAll(listOf("-map", "0:a:0?"))
        }
        args.addAll(listOf("-vf", filters.joinToString(",")))
        appendVideoEncodeArgs(args, targetVideoBitrateBps)
        appendAudioEncodeArgs(args, hasAudio, audioBitrateBps)
        appendMp4OutputArgs(args, outputPath)
        return args.toTypedArray()
    }

    internal fun buildCropArgs(
        inputSpec: String,
        outputPath: String,
        cropRect: VideoCropRect,
        targetVideoBitrateBps: Int,
        audioBitrateBps: Int,
        hasAudio: Boolean
    ): Array<String> {
        val norm = cropRect.normalized()
        val left = String.format(Locale.US, "%.6f", norm.left)
        val top = String.format(Locale.US, "%.6f", norm.top)
        val wf = String.format(Locale.US, "%.6f", norm.widthFraction)
        val hf = String.format(Locale.US, "%.6f", norm.heightFraction)
        val cropFilter =
            "$SQUARE_EVEN_SCALE_FILTER," +
                "crop=w='max(16,trunc(iw*$wf/2)*2)':h='max(16,trunc(ih*$hf/2)*2)'" +
                ":x='trunc(iw*$left)':y='trunc(ih*$top)'"

        val args = ArrayList<String>(32)
        args.addAll(listOf("-hide_banner", "-loglevel", "warning", "-i", inputSpec))
        args.addAll(listOf("-map", "0:v:0"))
        if (hasAudio) {
            args.addAll(listOf("-map", "0:a:0?"))
        }
        args.addAll(listOf("-vf", cropFilter))
        appendVideoEncodeArgs(args, targetVideoBitrateBps)
        appendAudioEncodeArgs(args, hasAudio, audioBitrateBps)
        appendMp4OutputArgs(args, outputPath)
        return args.toTypedArray()
    }

    internal fun buildMergePartArgs(
        inputSpec: String,
        outputPath: String,
        targetWidth: Int,
        targetHeight: Int,
        targetVideoBitrateBps: Int,
        audioBitrateBps: Int,
        clipHasAudio: Boolean,
        requireAudio: Boolean
    ): Array<String> {
        val evenW = VideoEditGeometry.toEvenDimension(targetWidth)
        val evenH = VideoEditGeometry.toEvenDimension(targetHeight)
        val scalePad =
            "$SQUARE_EVEN_SCALE_FILTER," +
                "scale=$evenW:$evenH:force_original_aspect_ratio=decrease," +
                "pad=$evenW:$evenH:(ow-iw)/2:(oh-ih)/2:black," +
                "setsar=1"

        val args = ArrayList<String>(40)
        args.addAll(listOf("-hide_banner", "-loglevel", "warning", "-i", inputSpec))
        val synthesizeSilence = requireAudio && !clipHasAudio
        if (synthesizeSilence) {
            args.addAll(listOf("-f", "lavfi", "-i", "anullsrc=channel_layout=stereo:sample_rate=48000"))
        }
        args.addAll(listOf("-map", "0:v:0"))
        if (synthesizeSilence) {
            args.addAll(listOf("-map", "1:a:0", "-shortest"))
        } else if (requireAudio && clipHasAudio) {
            args.addAll(listOf("-map", "0:a:0?"))
        }
        args.addAll(listOf("-vf", scalePad))
        appendVideoEncodeArgs(args, targetVideoBitrateBps)
        appendAudioEncodeArgs(args, requireAudio, audioBitrateBps)
        // Intermediate merge parts do not need +faststart moov relocation.
        args.addAll(listOf("-f", "mp4", "-y", outputPath))
        return args.toTypedArray()
    }

    internal fun parseFractionFps(raw: String?): Float {
        if (raw.isNullOrBlank()) return 0f
        val trimmed = raw.trim()
        val slash = trimmed.indexOf('/')
        val value = if (slash > 0 && slash < trimmed.length - 1) {
            val num = trimmed.substring(0, slash).toDoubleOrNull() ?: return 0f
            val den = trimmed.substring(slash + 1).toDoubleOrNull() ?: return 0f
            if (den <= 0.0) return 0f
            num / den
        } else {
            trimmed.toDoubleOrNull() ?: return 0f
        }
        return if (value.isFinite() && value in 1.0..240.0) value.toFloat() else 0f
    }

    internal fun parseSampleAspectRatio(raw: String?): Float {
        if (raw.isNullOrBlank()) return 1f
        val trimmed = raw.trim()
        val sep = trimmed.indexOf(':')
        if (sep <= 0 || sep >= trimmed.length - 1) return 1f
        val num = trimmed.substring(0, sep).toDoubleOrNull() ?: return 1f
        val den = trimmed.substring(sep + 1).toDoubleOrNull() ?: return 1f
        if (num <= 0.0 || den <= 0.0) return 1f
        val ratio = num / den
        return if (ratio.isFinite() && ratio > 0.0 && abs(ratio - 1.0) > Mp4VideoAspectInfo.SAR_EPSILON) {
            ratio.toFloat()
        } else {
            1f
        }
    }

    internal fun parseRotationDegrees(tagRotate: String?, allPropsJson: String?): Int {
        val fromTag = tagRotate?.trim()?.toDoubleOrNull()?.roundToInt()
        if (fromTag != null) {
            return ((fromTag % 360) + 360) % 360
        }
        if (!allPropsJson.isNullOrEmpty()) {
            val match = ROTATION_JSON_REGEX.find(allPropsJson)
            val raw = match?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.roundToInt()
            if (raw != null) {
                // FFprobe displaymatrix rotation sign is CCW; invert to clockwise degrees.
                val cw = -raw
                return ((cw % 360) + 360) % 360
            }
        }
        return 0
    }

    internal fun formatSeconds(ms: Long): String =
        String.format(Locale.US, "%.3f", ms.coerceAtLeast(0L) / 1000.0)

    // ---- Internal helpers ----

    private fun resolveTargetBitrate(
        width: Int,
        height: Int,
        meta: VideoMetadata,
        quality: VideoQuality
    ): Int {
        val evenW = VideoEditGeometry.toEvenDimension(width.takeIf { it > 0 } ?: 1280)
        val evenH = VideoEditGeometry.toEvenDimension(height.takeIf { it > 0 } ?: 720)
        return quality.resolveTargetVideoBitrateBps(
            width = evenW,
            height = evenH,
            frameRate = meta.frameRate,
            sourceBitrateBps = meta.bitrateBps
        )
    }

    private fun appendVideoEncodeArgs(args: MutableList<String>, targetVideoBitrateBps: Int) {
        val safeBitrate = targetVideoBitrateBps.coerceAtLeast(300_000)
        val maxRate = (safeBitrate * 1.5).roundToInt()
        val bufSize = safeBitrate * 2
        args.addAll(
            listOf(
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-pix_fmt", "yuv420p",
                "-b:v", safeBitrate.toString(),
                "-maxrate", maxRate.toString(),
                "-bufsize", bufSize.toString()
            )
        )
    }

    private fun appendAudioEncodeArgs(
        args: MutableList<String>,
        hasAudio: Boolean,
        audioBitrateBps: Int
    ) {
        if (hasAudio) {
            args.addAll(
                listOf(
                    "-c:a", "aac",
                    "-b:a", audioBitrateBps.coerceAtLeast(64_000).toString(),
                    "-ac", "2",
                    "-ar", "48000"
                )
            )
        } else {
            args.add("-an")
        }
    }

    private fun appendMp4OutputArgs(args: MutableList<String>, outputPath: String) {
        args.addAll(listOf("-movflags", "+faststart", "-f", "mp4", "-y", outputPath))
    }

    @Throws(IOException::class)
    private fun runFfmpegWithProgress(
        args: Array<String>,
        outputFile: File,
        expectedDurationMs: Long,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val latch = CountDownLatch(1)
        val completedReturnCode = AtomicReference<ReturnCode?>(null)
        val lastProgress = AtomicInteger(-1)
        val logTail = ArrayDeque<String>(40)

        val session = FFmpegKit.executeWithArgumentsAsync(
            args,
            { finishedSession ->
                completedReturnCode.set(finishedSession.returnCode)
                latch.countDown()
            },
            { log ->
                val msg = log.message?.trim().orEmpty()
                if (msg.isNotEmpty()) {
                    synchronized(logTail) {
                        if (logTail.size >= 35) logTail.removeFirst()
                        logTail.addLast(msg)
                    }
                }
            },
            { stats ->
                val timeMs = stats.time
                if (expectedDurationMs > 0L && timeMs.isFinite() && timeMs >= 0.0) {
                    val pct = ((timeMs / expectedDurationMs.toDouble()) * 99.0).toInt().coerceIn(0, 99)
                    if (pct > lastProgress.get()) {
                        lastProgress.set(pct)
                        onProgress(pct)
                    }
                }
            }
        )

        while (latch.count > 0L) {
            if (Thread.interrupted()) {
                runCatching { FFmpegKit.cancel(session.sessionId) }
                latch.await(3, TimeUnit.SECONDS)
                outputFile.delete()
                throw InterruptedIOException("FFmpeg transform cancelled")
            }
            try {
                latch.await(150, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                runCatching { FFmpegKit.cancel(session.sessionId) }
                latch.await(3, TimeUnit.SECONDS)
                outputFile.delete()
                throw InterruptedIOException("FFmpeg transform interrupted")
            }
        }

        val rc = completedReturnCode.get()
        if (ReturnCode.isCancel(rc)) {
            outputFile.delete()
            throw InterruptedIOException("FFmpeg transform cancelled")
        }
        if (!ReturnCode.isSuccess(rc) || !outputFile.isFile || outputFile.length() <= 0L) {
            outputFile.delete()
            val tailSummary = synchronized(logTail) { logTail.takeLast(12).joinToString(" | ") }
            diagnostics?.recordWarning("FFMPEG_ERR(rc=$rc): $tailSummary")
            Log.e(TAG, "FFmpeg failed (rc=$rc): $tailSummary")
            throw IOException("FFmpeg failed (rc=$rc): ${tailSummary.take(400)}")
        }
        onProgress(100)
    }

    private inline fun <T> withReadableInput(
        context: Context,
        path: Path,
        allowStageFallback: Boolean,
        block: (inputSpec: String, fallbackSizeBytes: Long) -> T
    ): T {
        if (path.isLinuxPath) {
            val file = path.toFile()
            return block(file.absolutePath, file.length().coerceAtLeast(0L))
        }
        val safSpec = runCatching {
            FFmpegKitConfig.getSafParameterForRead(context, path.fileProviderUri)
        }.getOrNull()
        if (!safSpec.isNullOrBlank() && !allowStageFallback) {
            return block(safSpec, 0L)
        }
        if (!safSpec.isNullOrBlank()) {
            try {
                return block(safSpec, 0L)
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "SAF FFmpeg read failed for $path; staging remote file locally", e)
            }
        }
        val ext = path.fileName?.toString()?.substringAfterLast('.', "")
            ?.takeIf { it.isNotEmpty() && it.length <= 8 }
            ?.let { ".$it" } ?: ".bin"
        val staged = File.createTempFile("vfiles_ffstage_", ext, context.cacheDir)
        try {
            path.newInputStream(StandardOpenOption.READ).use { input ->
                staged.outputStream().use { out ->
                    input.copyTo(out, STAGE_COPY_BUFFER_SIZE)
                }
            }
            return block(staged.absolutePath, staged.length().coerceAtLeast(0L))
        } finally {
            runCatching { staged.delete() }
        }
    }

    private const val SQUARE_EVEN_SCALE_FILTER = "scale=trunc(iw*sar/2)*2:trunc(ih/2)*2,setsar=1"
    private val ROTATION_JSON_REGEX = Regex("\"rotation\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)")
}
