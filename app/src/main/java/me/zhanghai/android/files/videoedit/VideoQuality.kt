/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Output video quality preset shared by Settings and all re-encoding video operations
 * (Slow Trim, Merge, Rotate & Flip with re-encode, Crop).
 */
@Parcelize
enum class VideoQuality : Parcelable {
    HIGH,
    MEDIUM,
    LOW;

    val audioBitrateBps: Int
        get() = when (this) {
            HIGH -> 192_000
            MEDIUM -> 128_000
            LOW -> 96_000
        }

    /**
     * Computes a sensible H.264 target video bitrate (bps) for [width]x[height] at [frameRate],
     * bounded so we avoid unnecessary bloat on low-bitrate sources while guaranteeing meaningful
     * compression for [MEDIUM] and [LOW].
     */
    fun resolveTargetVideoBitrateBps(
        width: Int,
        height: Int,
        frameRate: Float = 30f,
        sourceBitrateBps: Int = 0
    ): Int {
        val safeW = max(width, 160)
        val safeH = max(height, 120)
        val safeFps = frameRate.takeIf { it.isFinite() && it > 0f }?.coerceIn(15f, 60f) ?: 30f
        val pixelsPerSecond = safeW.toDouble() * safeH.toDouble() * safeFps.toDouble()

        val (bpp, minBps, maxBps, sourceScale, sourceFloor) = when (this) {
            HIGH -> BitrateProfile(0.15, 1_500_000, 20_000_000, 1.15, 1_000_000)
            MEDIUM -> BitrateProfile(0.08, 800_000, 10_000_000, 0.72, 500_000)
            LOW -> BitrateProfile(0.04, 400_000, 5_000_000, 0.42, 300_000)
        }

        val estimated = (pixelsPerSecond * bpp).roundToInt().coerceIn(minBps, maxBps)
        if (sourceBitrateBps <= 0) {
            return estimated
        }
        val sourceCap = max((sourceBitrateBps * sourceScale).roundToInt(), sourceFloor)
        return min(estimated, sourceCap).coerceAtLeast(sourceFloor)
    }

    private data class BitrateProfile(
        val bitsPerPixel: Double,
        val minBps: Int,
        val maxBps: Int,
        val sourceScale: Double,
        val sourceFloor: Int
    )
}
