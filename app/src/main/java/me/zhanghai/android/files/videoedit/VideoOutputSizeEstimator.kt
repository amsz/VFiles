/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import kotlin.math.roundToLong

data class VideoSizeEstimate(
    val sourceBytes: Long,
    val estimatedBytes: Long
)

/**
 * Estimates exported MP4 file size in real time using the exact target bitrate & geometry
 * formulas applied by [VideoTransformEngine] and [VideoQuality].
 */
object VideoOutputSizeEstimator {

    internal const val DEFAULT_TRANSCODE_AUDIO_BITRATE_BPS = 128_000
    internal const val CONTAINER_OVERHEAD_FACTOR = 1.02

    fun estimateTrim(
        metadata: VideoMetadata?,
        startMs: Long,
        endMs: Long,
        quickMode: Boolean,
        quality: VideoQuality
    ): VideoSizeEstimate? = estimateTrimSegments(
        metadata = metadata,
        segments = listOf(VideoTrimSegment(startMs, endMs)),
        quickMode = quickMode,
        quality = quality
    )

    fun estimateTrimSegments(
        metadata: VideoMetadata?,
        segments: List<VideoTrimSegment>,
        quickMode: Boolean,
        quality: VideoQuality
    ): VideoSizeEstimate? {
        if (metadata == null) return null
        val trimmedMs = segments.sumOf { it.durationMs }
        if (trimmedMs <= 0L) return null
        val sourceBytes = metadata.fileSizeBytes.coerceAtLeast(0L)

        val estimated = if (quickMode) {
            when {
                sourceBytes > 0L && metadata.durationMs > 0L -> {
                    val ratio = (trimmedMs.toDouble() / metadata.durationMs.toDouble()).coerceIn(0.0, 1.0)
                    (sourceBytes.toDouble() * ratio).roundToLong().coerceAtLeast(1L)
                }
                metadata.bitrateBps > 0 -> {
                    bytesFromBitrateAndDuration(metadata.bitrateBps.toLong(), trimmedMs, overhead = 1.0)
                }
                else -> return null
            }
        } else {
            val hasValidSize = metadata.displayWidth > 0 && metadata.displayHeight > 0
            val evenW = VideoEditGeometry.toEvenDimension(if (hasValidSize) metadata.displayWidth else 1280)
            val evenH = VideoEditGeometry.toEvenDimension(if (hasValidSize) metadata.displayHeight else 720)
            val videoBps = quality.resolveTargetVideoBitrateBps(
                width = evenW,
                height = evenH,
                frameRate = metadata.frameRate,
                sourceBitrateBps = metadata.bitrateBps
            )
            val audioBps = if (metadata.hasAudio) DEFAULT_TRANSCODE_AUDIO_BITRATE_BPS else 0
            bytesFromBitrateAndDuration(videoBps.toLong() + audioBps.toLong(), trimmedMs)
        }

        return VideoSizeEstimate(sourceBytes = sourceBytes, estimatedBytes = estimated)
    }

    fun estimateRotateFlip(
        metadata: VideoMetadata?,
        spec: VideoRotateFlipSpec,
        quality: VideoQuality
    ): VideoSizeEstimate? {
        if (metadata == null) return null
        val sourceBytes = metadata.fileSizeBytes.coerceAtLeast(0L)
        if (spec.isPureRotation || spec.isIdentity) {
            val estimated = when {
                sourceBytes > 0L -> sourceBytes
                metadata.durationMs > 0L && metadata.bitrateBps > 0 ->
                    bytesFromBitrateAndDuration(metadata.bitrateBps.toLong(), metadata.durationMs, overhead = 1.0)
                else -> return null
            }
            return VideoSizeEstimate(sourceBytes = sourceBytes, estimatedBytes = estimated)
        }

        if (metadata.durationMs <= 0L) return null
        val rotated90 = spec.normalizedRotationDegrees == 90 || spec.normalizedRotationDegrees == 270
        val outW = VideoEditGeometry.toEvenDimension(
            (if (rotated90) metadata.displayHeight else metadata.displayWidth).takeIf { it > 0 } ?: 1280
        )
        val outH = VideoEditGeometry.toEvenDimension(
            (if (rotated90) metadata.displayWidth else metadata.displayHeight).takeIf { it > 0 } ?: 720
        )
        val videoBps = quality.resolveTargetVideoBitrateBps(
            width = outW,
            height = outH,
            frameRate = metadata.frameRate,
            sourceBitrateBps = metadata.bitrateBps
        )
        val audioBps = if (metadata.hasAudio) DEFAULT_TRANSCODE_AUDIO_BITRATE_BPS else 0
        val estimated = bytesFromBitrateAndDuration(videoBps.toLong() + audioBps.toLong(), metadata.durationMs)
        return VideoSizeEstimate(sourceBytes = sourceBytes, estimatedBytes = estimated)
    }

    fun estimateCrop(
        metadata: VideoMetadata?,
        cropRect: VideoCropRect,
        quality: VideoQuality
    ): VideoSizeEstimate? {
        if (metadata == null || metadata.durationMs <= 0L) return null
        val baseW = metadata.displayWidth.takeIf { it > 0 } ?: 1280
        val baseH = metadata.displayHeight.takeIf { it > 0 } ?: 720
        val (outW, outH) = VideoEditGeometry.computeCroppedEvenSize(baseW, baseH, cropRect)
        val videoBps = quality.resolveTargetVideoBitrateBps(
            width = outW,
            height = outH,
            frameRate = metadata.frameRate,
            sourceBitrateBps = metadata.bitrateBps
        )
        val audioBps = if (metadata.hasAudio) DEFAULT_TRANSCODE_AUDIO_BITRATE_BPS else 0
        val estimated = bytesFromBitrateAndDuration(videoBps.toLong() + audioBps.toLong(), metadata.durationMs)
        return VideoSizeEstimate(
            sourceBytes = metadata.fileSizeBytes.coerceAtLeast(0L),
            estimatedBytes = estimated
        )
    }

    fun estimateMerge(
        metas: List<VideoMetadata>,
        quickMode: Boolean,
        quality: VideoQuality
    ): VideoSizeEstimate? {
        if (metas.size < 2) return null
        val allHaveSourceSize = metas.all { it.fileSizeBytes > 0L }
        val sourceBytes = if (allHaveSourceSize) metas.sumOf { it.fileSizeBytes } else 0L
        val totalDurationMs = metas.sumOf { it.durationMs.coerceAtLeast(0L) }

        val estimated = if (quickMode) {
            if (allHaveSourceSize) {
                sourceBytes
            } else {
                var sum = 0L
                for (meta in metas) {
                    val clipBytes = when {
                        meta.fileSizeBytes > 0L -> meta.fileSizeBytes
                        meta.durationMs > 0L && meta.bitrateBps > 0 ->
                            bytesFromBitrateAndDuration(meta.bitrateBps.toLong(), meta.durationMs, overhead = 1.0)
                        else -> return null
                    }
                    sum += clipBytes
                }
                sum.coerceAtLeast(1L)
            }
        } else {
            if (totalDurationMs <= 0L) return null
            val first = metas.first()
            val targetW = VideoEditGeometry.toEvenDimension(first.displayWidth.takeIf { it > 0 } ?: 1280)
            val targetH = VideoEditGeometry.toEvenDimension(first.displayHeight.takeIf { it > 0 } ?: 720)
            val maxFps = metas.maxOfOrNull { it.frameRate }?.takeIf { it > 0f } ?: 30f
            val avgBitrate = metas.mapNotNull { it.bitrateBps.takeIf { b -> b > 0 } }
                .takeIf { it.isNotEmpty() }
                ?.average()?.toInt() ?: 0
            val videoBps = quality.resolveTargetVideoBitrateBps(
                width = targetW,
                height = targetH,
                frameRate = maxFps,
                sourceBitrateBps = avgBitrate
            )
            val hasAnyAudio = metas.any { it.hasAudio }
            val audioBps = if (hasAnyAudio) DEFAULT_TRANSCODE_AUDIO_BITRATE_BPS else 0
            bytesFromBitrateAndDuration(videoBps.toLong() + audioBps.toLong(), totalDurationMs)
        }

        return VideoSizeEstimate(sourceBytes = sourceBytes, estimatedBytes = estimated)
    }

    private fun bytesFromBitrateAndDuration(
        totalBitrateBps: Long,
        durationMs: Long,
        overhead: Double = CONTAINER_OVERHEAD_FACTOR
    ): Long {
        val bytesPerSecond = totalBitrateBps.coerceAtLeast(1L) / 8.0
        val seconds = durationMs.coerceAtLeast(1L) / 1000.0
        return (bytesPerSecond * seconds * overhead).roundToLong().coerceAtLeast(1L)
    }
}
