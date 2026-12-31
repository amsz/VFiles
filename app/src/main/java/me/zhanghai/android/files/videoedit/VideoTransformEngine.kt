/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.effect.Crop
import androidx.media3.effect.DebugTraceUtil
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExoPlayerAssetLoader
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java8.nio.file.Path
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * High-efficiency MP4 video transform engine powered by AndroidX Media3 Transformer
 * (GPU Shader effects + hardware MediaCodec) with lossless MediaMuxer fast path for pure rotation.
 */
@OptIn(UnstableApi::class)
class VideoTransformEngine(private val context: Context) {

    @Throws(IOException::class)
    fun execute(
        inputPaths: List<Path>,
        outputFile: File,
        request: VideoEditRequest,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession? = null
    ) {
        if (outputFile.exists()) {
            outputFile.delete()
        }
        when (request) {
            is VideoEditRequest.Trim -> executeTrim(
                inputPath = inputPaths.single(),
                outputFile = outputFile,
                segments = request.effectiveSegments,
                quickMode = request.quickMode,
                quality = request.quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            is VideoEditRequest.RotateFlip -> executeRotateFlip(
                inputPath = inputPaths.single(),
                outputFile = outputFile,
                spec = request.spec,
                quality = request.quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            is VideoEditRequest.Crop -> executeCrop(
                inputPath = inputPaths.single(),
                outputFile = outputFile,
                cropRect = request.cropRect,
                quality = request.quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            is VideoEditRequest.Merge -> executeMerge(
                inputPaths = inputPaths,
                outputFile = outputFile,
                quickMode = request.quickMode,
                quality = request.quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        }
    }

    private fun resolveInputUri(path: Path): Uri =
        if (path.isLinuxPath) Uri.fromFile(path.toFile()) else path.fileProviderUri

    private fun buildRemoteUriMap(paths: List<Path>): Map<Uri, Path> =
        paths.filterNot { it.isLinuxPath }.associateBy { it.fileProviderUri }

    private fun createManagedRemoteFactory(paths: List<Path>): PathSeekableDataSource.ManagedDataSourceFactory? {
        val uriToPath = buildRemoteUriMap(paths)
        if (uriToPath.isEmpty()) return null
        return PathSeekableDataSource.managedFactoryFor(
            uriToPath = uriToPath,
            fallbackFactory = DefaultDataSource.Factory(context)
        )
    }

    @Throws(IOException::class)
    private fun executeTrim(
        inputPath: Path,
        outputFile: File,
        segments: List<VideoTrimSegment>,
        quickMode: Boolean,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val meta = VideoMediaInspector.inspect(context, inputPath)
        val normalizedSegments = VideoTrimSegments.normalize(segments, meta.durationMs)
        if (normalizedSegments.size >= 2) {
            executeMultiSegmentTrim(
                inputPath = inputPath,
                outputFile = outputFile,
                segments = normalizedSegments,
                meta = meta,
                quickMode = quickMode,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            return
        }
        val single = normalizedSegments.firstOrNull() ?: segments.first()
        val trimRange = resolveSafeTrimRangeMs(
            startMs = single.startMs,
            endMs = single.endMs,
            durationMs = meta.durationMs
        )
        diagnostics?.recordEvent(
            "executeTrim(quickMode=$quickMode, range=${trimRange.startMs}..${trimRange.endMs}ms, " +
                "clipToEnd=${trimRange.clipToEndOfSource}, quality=$quality)"
        )

        val isFfmpegPreferred = VideoFormatDetector.isFfmpegPreferredContainer(
            inputPath.fileName?.toString().orEmpty()
        )
        if (isFfmpegPreferred) {
            diagnostics?.recordEvent("executeTrim routing directly to FFmpeg for legacy container")
            FfmpegFallbackEngine.executeTrim(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                startMs = trimRange.startMs,
                endMs = trimRange.endMs,
                clipToEnd = trimRange.clipToEndOfSource,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            return
        }

        val mediaItemBuilder = MediaItem.Builder()
            .setUri(resolveInputUri(inputPath))
        if (trimRange.startMs > 0L || !trimRange.clipToEndOfSource) {
            val clippingBuilder = MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(trimRange.startMs)
            if (!trimRange.clipToEndOfSource) {
                clippingBuilder.setEndPositionMs(trimRange.endMs)
            }
            mediaItemBuilder.setClippingConfiguration(clippingBuilder.build())
        }
        val mediaItem = mediaItemBuilder.build()

        if (quickMode) {
            // Fast true-lossless MP4 keyframe remux: preserves 100% original quality, B-frames,
            // and 10-bit HDR / Dolby Vision colors without re-encoding.
            val remuxed = try {
                Mp4LosslessRemuxer.trimLossless(
                    inputPath = inputPath,
                    outputFile = outputFile,
                    startMs = trimRange.startMs,
                    endMs = if (trimRange.clipToEndOfSource) Long.MAX_VALUE else trimRange.endMs,
                    onProgress = onProgress,
                    onWarning = { diagnostics?.recordWarning(it) }
                )
                true
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Lossless trim failed, falling back to Transformer", e)
                diagnostics?.recordFallback("trim_lossless", e)
                outputFile.delete()
                false
            }
            if (remuxed) {
                return
            }

            // Fallback for non-MP4 containers (e.g. MKV/WebM/AVI): try Media3 hardware re-encode
            // first, and automatically fall back to FFmpeg for legacy codecs (DivX/WMV3/AC-3/WMA).
            try {
                runSingleItemTransformerWithSplitFallback(
                    inputPath = inputPath,
                    mediaItem = mediaItem,
                    audioProcessors = emptyList(),
                    videoEffects = emptyList(),
                    hasAudio = meta.hasAudio,
                    outputFile = outputFile,
                    targetBitrate = null,
                    streamableOutput = true,
                    onProgress = onProgress,
                    diagnostics = diagnostics
                )
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Media3 quick-trim fallback failed; falling back to FFmpeg", e)
                diagnostics?.recordFallback("trim_quick_ffmpeg", e)
                outputFile.delete()
                FfmpegFallbackEngine.executeTrim(
                    context = context,
                    inputPath = inputPath,
                    outputFile = outputFile,
                    startMs = trimRange.startMs,
                    endMs = trimRange.endMs,
                    clipToEnd = trimRange.clipToEndOfSource,
                    meta = meta,
                    quality = quality,
                    onProgress = onProgress,
                    diagnostics = diagnostics
                )
            }
            return
        }

        // Slow Trim: full hardware re-encode with explicit quality target bitrate.
        val hasValidSize = meta.displayWidth > 0 && meta.displayHeight > 0
        val evenW = VideoEditGeometry.toEvenDimension(if (hasValidSize) meta.displayWidth else 1280)
        val evenH = VideoEditGeometry.toEvenDimension(if (hasValidSize) meta.displayHeight else 720)
        val targetBitrate = quality.resolveTargetVideoBitrateBps(
            width = evenW,
            height = evenH,
            frameRate = meta.frameRate,
            sourceBitrateBps = meta.bitrateBps
        )
        // Use createForShortSide with even rounding on the unset side instead of locking both width
        // and height: this ensures Transformer runs the hardware video encoder (respecting the
        // chosen HIGH/MEDIUM/LOW quality bitrate) while preserving the decoded frame's exact
        // display aspect ratio even for non-1:1 SAR, mismatched rotation metadata, or missing
        // retriever dimensions.
        val shortSide = if (hasValidSize) minOf(evenW, evenH) else 720
        diagnostics?.recordEvent(
            "slowTrim re-encode(shortSide=$shortSide, targetBitrate=${targetBitrate}bps, hasAudio=${meta.hasAudio})"
        )
        val presentation = Presentation.createForShortSide(shortSide)
            .copyWithUnsetSideRoundedTo(2)
        try {
            runSingleItemTransformerWithSplitFallback(
                inputPath = inputPath,
                mediaItem = mediaItem,
                audioProcessors = emptyList(),
                videoEffects = listOf<Effect>(presentation),
                hasAudio = meta.hasAudio,
                outputFile = outputFile,
                targetBitrate = targetBitrate,
                streamableOutput = true,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Media3 slow-trim failed; falling back to FFmpeg", e)
            diagnostics?.recordFallback("trim_slow_ffmpeg", e)
            outputFile.delete()
            FfmpegFallbackEngine.executeTrim(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                startMs = trimRange.startMs,
                endMs = trimRange.endMs,
                clipToEnd = trimRange.clipToEndOfSource,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        }
    }

    @Throws(IOException::class)
    private fun executeMultiSegmentTrim(
        inputPath: Path,
        outputFile: File,
        segments: List<VideoTrimSegment>,
        meta: VideoMetadata,
        quickMode: Boolean,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val ranges = segments.map { seg ->
            resolveSafeTrimRangeMs(
                startMs = seg.startMs,
                endMs = seg.endMs,
                durationMs = meta.durationMs
            )
        }
        diagnostics?.recordEvent(
            "executeMultiSegmentTrim(count=${ranges.size}, " +
                "ranges=[${ranges.joinToString { "${it.startMs}..${it.endMs}" }}], " +
                "quickMode=$quickMode, quality=$quality)"
        )

        val isFfmpegPreferred = VideoFormatDetector.isFfmpegPreferredContainer(
            inputPath.fileName?.toString().orEmpty()
        )
        val partBaseDir = outputFile.parentFile?.takeIf { it.isDirectory && it.canWrite() }
            ?: context.cacheDir
        val partsDir = File(partBaseDir, ".vfiles_multitrim_${System.nanoTime()}")
        if (!partsDir.mkdirs() && !partsDir.isDirectory) {
            throw IOException("Failed to create temp directory for multi-segment trim: $partsDir")
        }

        val segDurations = ranges.map { (it.endMs - it.startMs).coerceAtLeast(100L) }
        val totalDurMs = segDurations.sum().coerceAtLeast(1L)

        try {
            if (quickMode && !isFfmpegPreferred) {
                val segFiles = ArrayList<File>(ranges.size)
                val losslessOk = try {
                    var completedDurMs = 0L
                    for (index in ranges.indices) {
                        val range = ranges[index]
                        val segDurMs = segDurations[index]
                        val segFile = File(partsDir, "lossless_seg_$index.mp4")
                        val baseStartMs = completedDurMs
                        Mp4LosslessRemuxer.trimLossless(
                            inputPath = inputPath,
                            outputFile = segFile,
                            startMs = range.startMs,
                            endMs = if (range.clipToEndOfSource) Long.MAX_VALUE else range.endMs,
                            onProgress = { segPct ->
                                val weighted = baseStartMs + (segDurMs * segPct.coerceIn(0, 100)) / 100L
                                val overall = ((weighted * 90L) / totalDurMs).toInt().coerceIn(0, 90)
                                onProgress(overall)
                            },
                            onWarning = { diagnostics?.recordWarning(it) }
                        )
                        segFiles.add(segFile)
                        completedDurMs += segDurMs
                    }
                    Mp4LosslessRemuxer.mergeLossless(
                        inputFiles = segFiles,
                        outputFile = outputFile,
                        onProgress = { concatPct ->
                            onProgress(90 + (concatPct.coerceIn(0, 100) * 10) / 100)
                        },
                        onWarning = { diagnostics?.recordWarning(it) }
                    )
                    true
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Lossless multi-segment trim failed, falling back to re-encode", e)
                    diagnostics?.recordFallback("multi_trim_lossless", e)
                    segFiles.forEach { runCatching { it.delete() } }
                    outputFile.delete()
                    false
                }
                if (losslessOk) {
                    onProgress(100)
                    return
                }
            }

            // Re-encode path: transcode each segment independently with identical target bitrate &
            // geometry, then losslessly concatenate into a single MP4 (with sequence fallback).
            val hasValidSize = meta.displayWidth > 0 && meta.displayHeight > 0
            val evenW = VideoEditGeometry.toEvenDimension(if (hasValidSize) meta.displayWidth else 1280)
            val evenH = VideoEditGeometry.toEvenDimension(if (hasValidSize) meta.displayHeight else 720)
            val targetBitrate = quality.resolveTargetVideoBitrateBps(
                width = evenW,
                height = evenH,
                frameRate = meta.frameRate,
                sourceBitrateBps = meta.bitrateBps
            )
            val shortSide = if (hasValidSize) minOf(evenW, evenH) else 720
            val presentation = Presentation.createForShortSide(shortSide)
                .copyWithUnsetSideRoundedTo(2)
            val segFiles = ArrayList<File>(ranges.size)
            var completedDurMs = 0L

            for (index in ranges.indices) {
                val range = ranges[index]
                val segDurMs = segDurations[index]
                val segFile = File(partsDir, "seg_$index.mp4")
                val baseStartMs = completedDurMs
                val segProgress: (Int) -> Unit = { segPct ->
                    val weighted = baseStartMs + (segDurMs * segPct.coerceIn(0, 100)) / 100L
                    val overall = ((weighted * 92L) / totalDurMs).toInt().coerceIn(0, 92)
                    onProgress(overall)
                }

                if (isFfmpegPreferred) {
                    FfmpegFallbackEngine.executeTrim(
                        context = context,
                        inputPath = inputPath,
                        outputFile = segFile,
                        startMs = range.startMs,
                        endMs = range.endMs,
                        clipToEnd = range.clipToEndOfSource,
                        meta = meta,
                        quality = quality,
                        onProgress = segProgress,
                        diagnostics = diagnostics
                    )
                } else {
                    val mediaItemBuilder = MediaItem.Builder()
                        .setUri(resolveInputUri(inputPath))
                    if (range.startMs > 0L || !range.clipToEndOfSource) {
                        val clippingBuilder = MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(range.startMs)
                        if (!range.clipToEndOfSource) {
                            clippingBuilder.setEndPositionMs(range.endMs)
                        }
                        mediaItemBuilder.setClippingConfiguration(clippingBuilder.build())
                    }
                    try {
                        runSingleItemTransformerWithSplitFallback(
                            inputPath = inputPath,
                            mediaItem = mediaItemBuilder.build(),
                            audioProcessors = emptyList(),
                            videoEffects = listOf<Effect>(presentation),
                            hasAudio = meta.hasAudio,
                            outputFile = segFile,
                            targetBitrate = targetBitrate,
                            streamableOutput = false,
                            onProgress = segProgress,
                            diagnostics = diagnostics
                        )
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Media3 multi-trim seg[$index] failed; falling back to FFmpeg", e)
                        diagnostics?.recordFallback("multi_trim_seg_${index}_ffmpeg", e)
                        segFile.delete()
                        FfmpegFallbackEngine.executeTrim(
                            context = context,
                            inputPath = inputPath,
                            outputFile = segFile,
                            startMs = range.startMs,
                            endMs = range.endMs,
                            clipToEnd = range.clipToEndOfSource,
                            meta = meta,
                            quality = quality,
                            onProgress = segProgress,
                            diagnostics = diagnostics
                        )
                    }
                }
                segFiles.add(segFile)
                completedDurMs += segDurMs
            }

            diagnostics?.recordEvent("executeMultiSegmentTrim lossless concat ${segFiles.size} segments")
            val concatOk = try {
                Mp4LosslessRemuxer.mergeLossless(
                    inputFiles = segFiles,
                    outputFile = outputFile,
                    onProgress = { concatPct ->
                        onProgress(92 + (concatPct.coerceIn(0, 100) * 8) / 100)
                    },
                    onWarning = { diagnostics?.recordWarning(it) }
                )
                true
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Lossless concat of multi-trim segments failed; falling back to sequence", e)
                diagnostics?.recordFallback("multi_trim_concat", e)
                outputFile.delete()
                false
            }
            if (concatOk) {
                onProgress(100)
                return
            }

            val uniformItems = segFiles.map { file ->
                EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(file))).build()
            }
            val uniformComposition = Composition.Builder(
                buildSequence(uniformItems, meta.hasAudio)
            )
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
                .build()
            runTransformer(
                outputFile = outputFile,
                configureBuilder = {
                    setVideoMimeType(MimeTypes.VIDEO_H264)
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                    setEncoderFactory(buildEncoderFactory(targetBitrate))
                },
                start = { transformer ->
                    transformer.start(uniformComposition, outputFile.absolutePath)
                },
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        } finally {
            runCatching { partsDir.deleteRecursively() }
        }
    }

    @Throws(IOException::class)
    private fun executeRotateFlip(
        inputPath: Path,
        outputFile: File,
        spec: VideoRotateFlipSpec,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val meta = VideoMediaInspector.inspect(context, inputPath)
        diagnostics?.recordEvent(
            "executeRotateFlip(pureRotation=${spec.isPureRotation}, rot=${spec.normalizedRotationDegrees}, " +
                "flipH=${spec.flipHorizontal}, flipV=${spec.flipVertical}, quality=$quality)"
        )

        if (VideoFormatDetector.isFfmpegPreferredContainer(inputPath.fileName?.toString().orEmpty())) {
            diagnostics?.recordEvent("executeRotateFlip routing directly to FFmpeg for legacy container")
            FfmpegFallbackEngine.executeRotateFlip(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                spec = spec,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            return
        }

        // Fast lossless path when only rotating by multiples of 90° without flipping.
        if (spec.isPureRotation) {
            val remuxed = try {
                Mp4LosslessRemuxer.rotateLossless(
                    inputPath = inputPath,
                    outputFile = outputFile,
                    deltaRotationClockwise = spec.normalizedRotationDegrees,
                    onProgress = onProgress,
                    onWarning = { diagnostics?.recordWarning(it) }
                )
                true
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                diagnostics?.recordFallback("rotate_lossless_mp4", e)
                outputFile.delete()
                // Fallback to platform MediaMuxer for non-Media3-remuxable inputs
                val newOrientation = (meta.rotationDegrees + spec.normalizedRotationDegrees) % 360
                try {
                    remuxWithOrientation(
                        inputPath = inputPath,
                        outputFile = outputFile,
                        orientationHint = newOrientation,
                        durationUs = meta.durationMs * 1000L,
                        onProgress = onProgress
                    )
                    true
                } catch (ie: InterruptedIOException) {
                    throw ie
                } catch (e2: Exception) {
                    diagnostics?.recordFallback("rotate_lossless_media_muxer", e2)
                    outputFile.delete()
                    false
                }
            }
            if (remuxed) {
                onProgress(100)
                return
            }
        }

        // GPU Shader path for flip (and fallback for non-MP4-muxable containers).
        val rotated90 = spec.normalizedRotationDegrees == 90 || spec.normalizedRotationDegrees == 270
        val outW = VideoEditGeometry.toEvenDimension(
            (if (rotated90) meta.displayHeight else meta.displayWidth).takeIf { it > 0 } ?: 1280
        )
        val outH = VideoEditGeometry.toEvenDimension(
            (if (rotated90) meta.displayWidth else meta.displayHeight).takeIf { it > 0 } ?: 720
        )
        val targetBitrate = quality.resolveTargetVideoBitrateBps(
            width = outW,
            height = outH,
            frameRate = meta.frameRate,
            sourceBitrateBps = meta.bitrateBps
        )
        diagnostics?.recordEvent(
            "rotateFlip re-encode(out=${outW}x${outH}, targetBitrate=${targetBitrate}bps, hasAudio=${meta.hasAudio})"
        )

        val transformEffect = ScaleAndRotateTransformation.Builder()
            .setScale(spec.scaleX, spec.scaleY)
            .setRotationDegrees(spec.media3RotationDegrees)
            .build()
        val effects = listOf<Effect>(
            transformEffect,
            Presentation.createForWidthAndHeight(outW, outH, Presentation.LAYOUT_SCALE_TO_FIT)
        )
        val mediaItem = MediaItem.fromUri(resolveInputUri(inputPath))
        try {
            runSingleItemTransformerWithSplitFallback(
                inputPath = inputPath,
                mediaItem = mediaItem,
                audioProcessors = emptyList(),
                videoEffects = effects,
                hasAudio = meta.hasAudio,
                outputFile = outputFile,
                targetBitrate = targetBitrate,
                streamableOutput = true,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Media3 rotate/flip failed; falling back to FFmpeg", e)
            diagnostics?.recordFallback("rotate_flip_ffmpeg", e)
            outputFile.delete()
            FfmpegFallbackEngine.executeRotateFlip(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                spec = spec,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        }
    }

    @Throws(IOException::class)
    private fun executeCrop(
        inputPath: Path,
        outputFile: File,
        cropRect: VideoCropRect,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val meta = VideoMediaInspector.inspect(context, inputPath)
        if (VideoFormatDetector.isFfmpegPreferredContainer(inputPath.fileName?.toString().orEmpty())) {
            diagnostics?.recordEvent("executeCrop routing directly to FFmpeg for legacy container")
            FfmpegFallbackEngine.executeCrop(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                cropRect = cropRect,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            return
        }
        val baseW = meta.displayWidth.takeIf { it > 0 } ?: 1280
        val baseH = meta.displayHeight.takeIf { it > 0 } ?: 720
        val (outW, outH) = VideoEditGeometry.computeCroppedEvenSize(baseW, baseH, cropRect)
        val targetBitrate = quality.resolveTargetVideoBitrateBps(
            width = outW,
            height = outH,
            frameRate = meta.frameRate,
            sourceBitrateBps = meta.bitrateBps
        )
        diagnostics?.recordEvent(
            "executeCrop(out=${outW}x${outH}, targetBitrate=${targetBitrate}bps, hasAudio=${meta.hasAudio})"
        )

        val ndc = cropRect.toMedia3Ndc()
        val effects = listOf<Effect>(
            Crop(ndc.left, ndc.right, ndc.bottom, ndc.top),
            Presentation.createForWidthAndHeight(outW, outH, Presentation.LAYOUT_SCALE_TO_FIT)
        )
        val mediaItem = MediaItem.fromUri(resolveInputUri(inputPath))
        try {
            runSingleItemTransformerWithSplitFallback(
                inputPath = inputPath,
                mediaItem = mediaItem,
                audioProcessors = emptyList(),
                videoEffects = effects,
                hasAudio = meta.hasAudio,
                outputFile = outputFile,
                targetBitrate = targetBitrate,
                streamableOutput = true,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Media3 crop failed; falling back to FFmpeg", e)
            diagnostics?.recordFallback("crop_ffmpeg", e)
            outputFile.delete()
            FfmpegFallbackEngine.executeCrop(
                context = context,
                inputPath = inputPath,
                outputFile = outputFile,
                cropRect = cropRect,
                meta = meta,
                quality = quality,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        }
    }

    @Throws(IOException::class)
    private fun executeMerge(
        inputPaths: List<Path>,
        outputFile: File,
        quickMode: Boolean,
        quality: VideoQuality,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        require(inputPaths.size >= 2) { "Merge requires at least 2 videos" }
        diagnostics?.recordEvent("executeMerge(clips=${inputPaths.size}, quickMode=$quickMode, quality=$quality)")

        if (quickMode) {
            val remuxed = try {
                Mp4LosslessRemuxer.mergeLossless(
                    inputPaths = inputPaths,
                    outputFile = outputFile,
                    onProgress = onProgress,
                    onWarning = { diagnostics?.recordWarning(it) }
                )
                true
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Lossless merge failed, falling back to Transformer", e)
                diagnostics?.recordFallback("merge_lossless", e)
                outputFile.delete()
                false
            }
            if (remuxed) {
                return
            }
        }

        val metas = inputPaths.map { VideoMediaInspector.inspect(context, it) }
        val first = metas.first()
        val targetW = VideoEditGeometry.toEvenDimension(first.displayWidth.takeIf { it > 0 } ?: 1280)
        val targetH = VideoEditGeometry.toEvenDimension(first.displayHeight.takeIf { it > 0 } ?: 720)
        val maxFps = metas.maxOfOrNull { it.frameRate }?.takeIf { it > 0f } ?: 30f
        val avgBitrate = metas.mapNotNull { it.bitrateBps.takeIf { b -> b > 0 } }
            .takeIf { it.isNotEmpty() }
            ?.average()?.toInt() ?: 0
        val targetBitrate = quality.resolveTargetVideoBitrateBps(
            width = targetW,
            height = targetH,
            frameRate = maxFps,
            sourceBitrateBps = avgBitrate
        )
        val hasAnyAudio = metas.any { it.hasAudio }
        diagnostics?.recordEvent(
            "slowMerge re-encode(target=${targetW}x${targetH}, maxFps=$maxFps, " +
                "targetBitrate=${targetBitrate}bps, hasAnyAudio=$hasAnyAudio)"
        )

        val sharedPresentation = Presentation.createForWidthAndHeight(
            targetW,
            targetH,
            Presentation.LAYOUT_SCALE_TO_FIT
        )
        val anyFfmpegPreferred = inputPaths.any {
            VideoFormatDetector.isFfmpegPreferredContainer(it.fileName?.toString().orEmpty())
        }
        val allHaveAudio = metas.all { it.hasAudio }
        val noneHaveAudio = metas.none { it.hasAudio }
        val canTranscodePerClipAndConcat = allHaveAudio || noneHaveAudio || anyFfmpegPreferred

        if (canTranscodePerClipAndConcat) {
            if (transcodeAndConcatMergeParts(
                    inputPaths = inputPaths,
                    metas = metas,
                    outputFile = outputFile,
                    targetW = targetW,
                    targetH = targetH,
                    targetBitrate = targetBitrate,
                    quality = quality,
                    hasAnyAudio = hasAnyAudio,
                    allHaveAudio = allHaveAudio,
                    anyFfmpegPreferred = anyFfmpegPreferred,
                    sharedPresentation = sharedPresentation,
                    onProgress = onProgress,
                    diagnostics = diagnostics
                )
            ) {
                return
            }
        }

        val editedItems = inputPaths.map { path ->
            EditedMediaItem.Builder(MediaItem.fromUri(resolveInputUri(path)))
                .setEffects(Effects(emptyList(), listOf<Effect>(sharedPresentation)))
                .build()
        }
        val sequence = buildSequence(editedItems, hasAnyAudio)
        val composition = Composition.Builder(sequence)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
            .build()

        try {
            runTransformer(
                outputFile = outputFile,
                remotePaths = inputPaths,
                configureBuilder = {
                    setVideoMimeType(MimeTypes.VIDEO_H264)
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                    setEncoderFactory(buildEncoderFactory(targetBitrate))
                },
                start = { transformer ->
                    transformer.start(composition, outputFile.absolutePath)
                },
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Media3 sequence merge failed; falling back to per-clip FFmpeg merge", e)
            diagnostics?.recordFallback("merge_sequence_ffmpeg", e)
            outputFile.delete()
            transcodeAndConcatMergeParts(
                inputPaths = inputPaths,
                metas = metas,
                outputFile = outputFile,
                targetW = targetW,
                targetH = targetH,
                targetBitrate = targetBitrate,
                quality = quality,
                hasAnyAudio = hasAnyAudio,
                allHaveAudio = false,
                anyFfmpegPreferred = true,
                sharedPresentation = sharedPresentation,
                onProgress = onProgress,
                diagnostics = diagnostics
            )
        }
    }

    @Throws(IOException::class)
    private fun transcodeAndConcatMergeParts(
        inputPaths: List<Path>,
        metas: List<VideoMetadata>,
        outputFile: File,
        targetW: Int,
        targetH: Int,
        targetBitrate: Int,
        quality: VideoQuality,
        hasAnyAudio: Boolean,
        allHaveAudio: Boolean,
        anyFfmpegPreferred: Boolean,
        sharedPresentation: Presentation,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ): Boolean {
        val transmuxAudio = allHaveAudio && !anyFfmpegPreferred &&
            Mp4LosslessRemuxer.canTransmuxAudioAcrossClips(context, inputPaths)
        diagnostics?.recordEvent(
            "slowMerge per-clip strategy(transmuxAudio=$transmuxAudio, allHaveAudio=$allHaveAudio, " +
                "anyFfmpegPreferred=$anyFfmpegPreferred)"
        )
        val partBaseDir = outputFile.parentFile?.takeIf { it.isDirectory && it.canWrite() }
            ?: context.cacheDir
        val partsDir = File(partBaseDir, ".vfiles_merge_parts_${System.nanoTime()}")
        if (!partsDir.mkdirs() && !partsDir.isDirectory) {
            return false
        }
        try {
            val clipDurations = metas.map { it.durationMs.coerceAtLeast(1_000L) }
            val totalDurationMs = clipDurations.sum().coerceAtLeast(1L)
            val partFiles = ArrayList<File>(inputPaths.size)
            var completedDurationMs = 0L

            for (index in inputPaths.indices) {
                val path = inputPaths[index]
                val clipMeta = metas[index]
                val clipDurationMs = clipDurations[index]
                val partFile = File(partsDir, "part_$index.mp4")
                val clipFfmpegOnly = anyFfmpegPreferred &&
                    (VideoFormatDetector.isFfmpegPreferredContainer(path.fileName?.toString().orEmpty()) ||
                        (hasAnyAudio && !clipMeta.hasAudio))
                diagnostics?.recordEvent(
                    "slowMerge part[$index/${inputPaths.size}] start: " +
                        "${clipMeta.displayWidth}x${clipMeta.displayHeight} -> ${targetW}x${targetH} " +
                        "(transmuxAudio=$transmuxAudio, ffmpegDirect=$clipFfmpegOnly)"
                )
                val baseStartMs = completedDurationMs
                val partProgress: (Int) -> Unit = { partPct ->
                    val weighted = baseStartMs + (clipDurationMs * partPct.coerceIn(0, 100)) / 100L
                    val overall = ((weighted * 92L) / totalDurationMs).toInt().coerceIn(0, 92)
                    onProgress(overall)
                }
                if (clipFfmpegOnly) {
                    FfmpegFallbackEngine.transcodeMergePart(
                        context = context,
                        inputPath = path,
                        outputFile = partFile,
                        meta = clipMeta,
                        targetWidth = targetW,
                        targetHeight = targetH,
                        targetVideoBitrateBps = targetBitrate,
                        quality = quality,
                        requireAudio = hasAnyAudio,
                        onProgress = partProgress,
                        diagnostics = diagnostics
                    )
                } else {
                    val audioProcessors: List<AudioProcessor> = if (clipMeta.hasAudio && !transmuxAudio) {
                        listOf(SonicAudioProcessor().apply { setOutputSampleRateHz(48_000) })
                    } else {
                        emptyList()
                    }
                    try {
                        // Intermediate part files are deleted right after concat, so disable
                        // streamable moov relocation to avoid multi-GB mdat shifts on close().
                        runSingleItemTransformerWithSplitFallback(
                            inputPath = path,
                            mediaItem = MediaItem.fromUri(resolveInputUri(path)),
                            audioProcessors = audioProcessors,
                            videoEffects = listOf<Effect>(sharedPresentation),
                            hasAudio = clipMeta.hasAudio,
                            outputFile = partFile,
                            targetBitrate = targetBitrate,
                            streamableOutput = false,
                            onProgress = partProgress,
                            diagnostics = diagnostics
                        )
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Media3 merge part[$index] failed; falling back to FFmpeg", e)
                        diagnostics?.recordFallback("merge_part_${index}_ffmpeg", e)
                        partFile.delete()
                        FfmpegFallbackEngine.transcodeMergePart(
                            context = context,
                            inputPath = path,
                            outputFile = partFile,
                            meta = clipMeta,
                            targetWidth = targetW,
                            targetHeight = targetH,
                            targetVideoBitrateBps = targetBitrate,
                            quality = quality,
                            requireAudio = hasAnyAudio,
                            onProgress = partProgress,
                            diagnostics = diagnostics
                        )
                    }
                }
                partFiles.add(partFile)
                completedDurationMs += clipDurationMs
            }

            diagnostics?.recordEvent("slowMerge lossless concat ${partFiles.size} transcoded parts")
            val concatOk = try {
                Mp4LosslessRemuxer.mergeLossless(
                    inputFiles = partFiles,
                    outputFile = outputFile,
                    onProgress = { concatPct ->
                        onProgress(92 + (concatPct.coerceIn(0, 100) * 8) / 100)
                    },
                    onWarning = { diagnostics?.recordWarning(it) }
                )
                true
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Lossless concat of transcoded parts failed, falling back to sequence", e)
                diagnostics?.recordFallback("slow_merge_part_concat", e)
                outputFile.delete()
                false
            }
            if (concatOk) {
                onProgress(100)
                return true
            }

            // Fallback: all parts are already uniform H.264/AAC at targetW x targetH,
            // so sequence merge avoids cross-resolution hardware decoder stalls.
            val uniformItems = partFiles.map { file ->
                EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(file))).build()
            }
            val uniformComposition = Composition.Builder(
                buildSequence(uniformItems, hasAnyAudio)
            )
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
                .build()
            runTransformer(
                outputFile = outputFile,
                configureBuilder = {
                    setVideoMimeType(MimeTypes.VIDEO_H264)
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                    setEncoderFactory(buildEncoderFactory(targetBitrate))
                },
                start = { transformer ->
                    transformer.start(uniformComposition, outputFile.absolutePath)
                },
                onProgress = onProgress,
                diagnostics = diagnostics
            )
            return true
        } finally {
            runCatching { partsDir.deleteRecursively() }
        }
    }

    /**
     * Runs a single-item Media3 [Transformer] export, and if Media3 aborts with
     * [ExportException.ERROR_CODE_MUXING_TIMEOUT] on a dual-track A/V source (typically caused by
     * audio PTS gaps triggering MuxerWrapper's 500ms interleaving deadlock), automatically falls
     * back to independent video-only + audio-only single-track transcodes followed by lossless
     * A/V muxing.
     */
    @Throws(IOException::class)
    private fun runSingleItemTransformerWithSplitFallback(
        inputPath: Path,
        mediaItem: MediaItem,
        audioProcessors: List<AudioProcessor>,
        videoEffects: List<Effect>,
        hasAudio: Boolean,
        outputFile: File,
        targetBitrate: Int?,
        streamableOutput: Boolean = true,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession?
    ) {
        val editedBuilder = EditedMediaItem.Builder(mediaItem)
        if (audioProcessors.isNotEmpty() || videoEffects.isNotEmpty()) {
            editedBuilder.setEffects(Effects(audioProcessors, videoEffects))
        }
        val editedItem = editedBuilder.build()
        val composition = Composition.Builder(buildSequence(listOf(editedItem), hasAudio))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
            .build()

        var pendingSplitError: Exception? = null
        try {
            runTransformer(
                outputFile = outputFile,
                remotePaths = listOf(inputPath),
                configureBuilder = {
                    setVideoMimeType(MimeTypes.VIDEO_H264)
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                    if (targetBitrate != null) {
                        setEncoderFactory(buildEncoderFactory(targetBitrate))
                    }
                },
                start = { transformer ->
                    transformer.start(composition, outputFile.absolutePath)
                },
                onProgress = onProgress,
                diagnostics = diagnostics,
                streamableOutput = streamableOutput,
                enableDebugTrace = false
            )
            return
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            if (isVideoDecodingError(e)) {
                Log.w(TAG, "MediaCodec tone-mapping/decoding failed; retrying with OpenGL HDR->SDR tone-mapping", e)
                diagnostics?.recordFallback("hdr_opengl_tone_map", e)
                outputFile.delete()
                val glComposition = Composition.Builder(buildSequence(listOf(editedItem), hasAudio))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                try {
                    runTransformer(
                        outputFile = outputFile,
                        remotePaths = listOf(inputPath),
                        configureBuilder = {
                            setVideoMimeType(MimeTypes.VIDEO_H264)
                            setAudioMimeType(MimeTypes.AUDIO_AAC)
                            if (targetBitrate != null) {
                                setEncoderFactory(buildEncoderFactory(targetBitrate))
                            }
                        },
                        start = { transformer ->
                            transformer.start(glComposition, outputFile.absolutePath)
                        },
                        onProgress = onProgress,
                        diagnostics = diagnostics,
                        streamableOutput = streamableOutput,
                        enableDebugTrace = false
                    )
                    return
                } catch (ie: InterruptedIOException) {
                    throw ie
                } catch (glErr: Exception) {
                    if (hasAudio && isMuxingTimeoutError(glErr)) {
                        pendingSplitError = glErr
                    } else {
                        throw glErr
                    }
                }
            } else if (hasAudio && isMuxingTimeoutError(e)) {
                pendingSplitError = e
            } else {
                throw e
            }
        }

        val splitTrigger = pendingSplitError
        Log.w(TAG, "Muxing timeout on A/V transform; retrying with split single-track A/V transcode", splitTrigger)
        diagnostics?.recordFallback("muxing_timeout_split_av", splitTrigger)
        outputFile.delete()

        val splitBaseDir = outputFile.parentFile?.takeIf { it.isDirectory && it.canWrite() }
            ?: context.cacheDir
        val splitDir = File(splitBaseDir, ".vfiles_split_av_${System.nanoTime()}")
        if (!splitDir.mkdirs() && !splitDir.isDirectory) {
            throw IOException("Failed to create temp directory for split A/V transform: $splitDir")
        }
        try {
            val videoOnlyFile = File(splitDir, "video_only.mp4")
            val audioOnlyFile = File(splitDir, "audio_only.mp4")

            // 1. Video-only pass (0..80%): single track cannot deadlock MuxerWrapper interleaving.
            val videoItem = EditedMediaItem.Builder(mediaItem)
                .setRemoveAudio(true)
                .apply {
                    if (videoEffects.isNotEmpty()) {
                        setEffects(Effects(emptyList(), videoEffects))
                    }
                }
                .build()
            val videoComposition = Composition.Builder(
                EditedMediaItemSequence.withVideoFrom(listOf(videoItem))
            )
                .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
                .build()
            diagnostics?.recordEvent("splitAV step 1/3: video-only transcode")
            runTransformer(
                outputFile = videoOnlyFile,
                remotePaths = listOf(inputPath),
                configureBuilder = {
                    setVideoMimeType(MimeTypes.VIDEO_H264)
                    if (targetBitrate != null) {
                        setEncoderFactory(buildEncoderFactory(targetBitrate))
                    }
                },
                start = { transformer ->
                    transformer.start(videoComposition, videoOnlyFile.absolutePath)
                },
                onProgress = { pct -> onProgress((pct.coerceIn(0, 100) * 80) / 100) },
                diagnostics = diagnostics,
                streamableOutput = false,
                enableDebugTrace = true
            )

            // 2. Audio-only pass (80..95%): single track cannot deadlock MuxerWrapper interleaving.
            val audioItem = EditedMediaItem.Builder(mediaItem)
                .setRemoveVideo(true)
                .apply {
                    if (audioProcessors.isNotEmpty()) {
                        setEffects(Effects(audioProcessors, emptyList()))
                    }
                }
                .build()
            val audioComposition = Composition.Builder(
                EditedMediaItemSequence.withAudioFrom(listOf(audioItem))
            ).build()
            diagnostics?.recordEvent("splitAV step 2/3: audio-only transcode")
            runTransformer(
                outputFile = audioOnlyFile,
                remotePaths = listOf(inputPath),
                configureBuilder = {
                    setAudioMimeType(MimeTypes.AUDIO_AAC)
                },
                start = { transformer ->
                    transformer.start(audioComposition, audioOnlyFile.absolutePath)
                },
                onProgress = { pct -> onProgress(80 + (pct.coerceIn(0, 100) * 15) / 100) },
                diagnostics = diagnostics,
                streamableOutput = false,
                enableDebugTrace = true
            )

            // 3. Lossless A/V mux (95..100%).
            diagnostics?.recordEvent("splitAV step 3/3: lossless A/V mux")
            Mp4LosslessRemuxer.muxVideoAndAudio(
                videoFile = videoOnlyFile,
                audioFile = audioOnlyFile,
                outputFile = outputFile,
                onProgress = { pct -> onProgress(95 + (pct.coerceIn(0, 100) * 5) / 100) }
            )
            onProgress(100)
        } finally {
            runCatching { splitDir.deleteRecursively() }
        }
    }

    private fun isMuxingTimeoutError(error: Throwable): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<ExportException>()
            .any { it.errorCode == ExportException.ERROR_CODE_MUXING_TIMEOUT }

    private fun isVideoDecodingError(error: Throwable): Boolean =
        generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<ExportException>()
            .any {
                it.errorCode == ExportException.ERROR_CODE_DECODING_FAILED ||
                    it.errorCode == ExportException.ERROR_CODE_DECODER_INIT_FAILED
            }

    private fun buildSequence(
        items: List<EditedMediaItem>,
        hasAudio: Boolean
    ): EditedMediaItemSequence =
        if (hasAudio) {
            EditedMediaItemSequence.withAudioAndVideoFrom(items)
        } else {
            EditedMediaItemSequence.withVideoFrom(items)
        }

    private fun buildEncoderFactory(targetVideoBitrateBps: Int): DefaultEncoderFactory {
        // Request non-realtime max-throughput encoding (priority=1, operatingRate=Short.MAX_VALUE)
        // so hardware VPU encoders run uncapped instead of throttling to 30fps; enableFallback
        // ensures devices rejecting performance parameters fall back safely.
        val videoSettings = VideoEncoderSettings.Builder()
            .setBitrate(targetVideoBitrateBps)
            .setEncoderPerformanceParameters(
                /* operatingRate = */ Short.MAX_VALUE.toInt(),
                /* priority = */ 1
            )
            .build()
        return DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(videoSettings)
            .setEnableFallback(true)
            .build()
    }

    @Throws(IOException::class)
    private fun runTransformer(
        outputFile: File,
        remotePaths: List<Path> = emptyList(),
        configureBuilder: Transformer.Builder.() -> Unit,
        start: (Transformer) -> Unit,
        onProgress: (Int) -> Unit,
        diagnostics: VideoEditDiagnosticSession? = null,
        streamableOutput: Boolean = true,
        enableDebugTrace: Boolean = false
    ) {
        val thread = HandlerThread("VFilesVideoTransform")
        thread.start()
        val handler = Handler(thread.looper)
        val latch = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)
        val finished = AtomicBoolean(false)
        val transformerRef = AtomicReference<Transformer?>(null)
        val managedRemoteFactory = createManagedRemoteFactory(remotePaths)
        val prevTracing = DebugTraceUtil.enableTracing
        DebugTraceUtil.enableTracing = enableDebugTrace

        try {
            handler.post {
                try {
                    val muxerFactory = TolerantMp4MuxerFactory(
                        streamableOutput = streamableOutput,
                        onWarning = { msg -> diagnostics?.recordWarning("MUXER: $msg") }
                    )
                    val mediaSourceFactory = if (managedRemoteFactory != null) {
                        DefaultMediaSourceFactory(managedRemoteFactory)
                    } else {
                        DefaultMediaSourceFactory(context)
                    }
                    val decoderFactory = DolbyVisionSafeDecoderFactory(context) { msg ->
                        diagnostics?.recordWarning("DECODER: $msg")
                    }
                    val builder = Transformer.Builder(context)
                        .setLooper(thread.looper)
                        .setMuxerFactory(muxerFactory)
                        .setMaxDelayBetweenMuxerSamplesMs(MAX_DELAY_BETWEEN_MUXER_SAMPLES_MS)
                        .setAssetLoaderFactory(
                            ExoPlayerAssetLoader.Factory(
                                context,
                                decoderFactory,
                                Clock.DEFAULT,
                                mediaSourceFactory
                            )
                        )
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(
                                composition: Composition,
                                exportResult: ExportResult
                            ) {
                                if (finished.compareAndSet(false, true)) {
                                    onProgress(100)
                                    latch.countDown()
                                }
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                if (finished.compareAndSet(false, true)) {
                                    errorRef.set(exportException)
                                    latch.countDown()
                                }
                            }
                        })
                    builder.configureBuilder()
                    val transformer = builder.build()
                    transformerRef.set(transformer)
                    start(transformer)

                    val progressHolder = ProgressHolder()
                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (finished.get()) return
                            val state = transformer.getProgress(progressHolder)
                            if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                onProgress(progressHolder.progress.coerceIn(0, 99))
                            }
                            handler.postDelayed(this, 150L)
                        }
                    }
                    handler.postDelayed(pollRunnable, 150L)
                } catch (t: Throwable) {
                    if (finished.compareAndSet(false, true)) {
                        errorRef.set(t)
                        latch.countDown()
                    }
                }
            }

            while (!finished.get()) {
                if (Thread.interrupted()) {
                    finished.set(true)
                    val cancelLatch = CountDownLatch(1)
                    handler.post {
                        runCatching { transformerRef.get()?.cancel() }
                        cancelLatch.countDown()
                    }
                    cancelLatch.await(3, TimeUnit.SECONDS)
                    outputFile.delete()
                    throw InterruptedIOException("Video transform cancelled")
                }
                try {
                    latch.await(150, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    finished.set(true)
                    val cancelLatch = CountDownLatch(1)
                    handler.post {
                        runCatching { transformerRef.get()?.cancel() }
                        cancelLatch.countDown()
                    }
                    cancelLatch.await(3, TimeUnit.SECONDS)
                    outputFile.delete()
                    throw InterruptedIOException("Video transform interrupted")
                }
            }

            errorRef.get()?.let { err ->
                outputFile.delete()
                val detail = formatTransformError(err)
                Log.e(TAG, "Video transform failed: $detail", err)
                if (err is IOException) throw err
                throw IOException(detail, err)
            }
        } finally {
            DebugTraceUtil.enableTracing = prevTracing
            thread.quitSafely()
            runCatching { thread.join(2_000L) }
            runCatching { managedRemoteFactory?.close() }
        }
    }

    @Throws(IOException::class)
    private fun remuxWithOrientation(
        inputPath: Path,
        outputFile: File,
        orientationHint: Int,
        durationUs: Long,
        onProgress: (Int) -> Unit
    ) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            if (inputPath.isLinuxPath) {
                extractor.setDataSource(inputPath.toFile().absolutePath)
            } else {
                extractor.setDataSource(context, inputPath.fileProviderUri, null)
            }
            val trackCount = extractor.trackCount
            if (trackCount <= 0) throw IOException("No tracks found")

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(orientationHint)

            val trackIndexMap = HashMap<Int, Int>(trackCount)
            var maxBufferSize = 256 * 1024
            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    trackIndexMap[i] = muxer.addTrack(format)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxBufferSize = maxOf(maxBufferSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            if (trackIndexMap.isEmpty()) throw IOException("No audio/video tracks to remux")

            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(maxBufferSize)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastProgress = -1
            while (true) {
                if (Thread.interrupted()) {
                    throw InterruptedIOException("Video rotation cancelled")
                }
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val sourceTrack = extractor.sampleTrackIndex
                val destTrack = trackIndexMap[sourceTrack]
                if (destTrack != null) {
                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = extractor.sampleTime
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(destTrack, buffer, bufferInfo)
                    if (durationUs > 0L) {
                        val pct = ((bufferInfo.presentationTimeUs * 99L) / durationUs)
                            .toInt().coerceIn(0, 99)
                        if (pct != lastProgress) {
                            lastProgress = pct
                            onProgress(pct)
                        }
                    }
                }
                extractor.advance()
            }
        } finally {
            runCatching { extractor.release() }
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }
    }

    internal data class TrimRangeMs(
        val startMs: Long,
        val endMs: Long,
        val clipToEndOfSource: Boolean
    )

    companion object {
        private const val TAG = "VideoTransformEngine"
        private const val MIN_TRIM_DURATION_MS = 100L
        private const val END_OF_SOURCE_TOLERANCE_MS = 50L
        private const val MAX_DELAY_BETWEEN_MUXER_SAMPLES_MS = 60_000L

        internal fun resolveSafeTrimRangeMs(
            startMs: Long,
            endMs: Long,
            durationMs: Long
        ): TrimRangeMs {
            if (durationMs > 0L) {
                val maxStart = (durationMs - MIN_TRIM_DURATION_MS).coerceAtLeast(0L)
                val safeStart = startMs.coerceIn(0L, maxStart)
                val minEnd = (safeStart + MIN_TRIM_DURATION_MS).coerceAtMost(durationMs)
                val safeEnd = endMs.coerceIn(minEnd, durationMs)
                val clipToEndOfSource = safeEnd >= durationMs - END_OF_SOURCE_TOLERANCE_MS
                return TrimRangeMs(
                    startMs = safeStart,
                    endMs = safeEnd,
                    clipToEndOfSource = clipToEndOfSource
                )
            }
            val safeStart = startMs.coerceAtLeast(0L)
            val safeEnd = endMs.coerceAtLeast(safeStart + MIN_TRIM_DURATION_MS)
            return TrimRangeMs(
                startMs = safeStart,
                endMs = safeEnd,
                clipToEndOfSource = false
            )
        }

        private fun formatTransformError(err: Throwable): String {
            if (err is ExportException) {
                val codeName = err.errorCodeName
                val rootCause = generateSequence<Throwable>(err.cause) { it.cause }.lastOrNull()
                val causeDetail = rootCause?.message?.takeIf { it.isNotBlank() }
                    ?: err.message?.takeIf { it.isNotBlank() }
                return if (causeDetail != null && !causeDetail.contains(codeName)) {
                    "$codeName: $causeDetail"
                } else {
                    causeDetail ?: codeName
                }
            }
            return err.message?.takeIf { it.isNotBlank() } ?: "Video transform failed"
        }
    }
}
