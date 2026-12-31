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
 *
 * Existing enum ordinals (`HIGH=0`, `MEDIUM=1`, `LOW=2`) are kept stable so persisted
 * `EnumSetting` values never shift on upgrade; `CLEAR` is appended at ordinal 3 and presented
 * second via [DISPLAY_ORDER].
 */
@Parcelize
enum class VideoQuality : Parcelable {
    HIGH,
    MEDIUM,
    LOW,
    CLEAR;

    val audioBitrateBps: Int
        get() = when (this) {
            HIGH -> 160_000
            CLEAR -> 128_000
            MEDIUM -> 128_000
            LOW -> 96_000
        }

    /**
     * Computes a sensible H.264 target video bitrate (bps) for [width]x[height] at [frameRate],
     * bounded strictly below [sourceBitrateBps] across all 4 tiers so slow re-encoding reliably
     * reduces output file size.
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
            HIGH -> BitrateProfile(0.12, 1_200_000, 16_000_000, 0.88, 800_000)
            CLEAR -> BitrateProfile(0.085, 900_000, 12_000_000, 0.68, 600_000)
            MEDIUM -> BitrateProfile(0.055, 600_000, 8_000_000, 0.48, 450_000)
            LOW -> BitrateProfile(0.032, 350_000, 4_500_000, 0.30, 280_000)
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

    companion object {
        /** Canonical highest-to-lowest display order for UI selectors and Settings. */
        val DISPLAY_ORDER: List<VideoQuality> = listOf(HIGH, CLEAR, MEDIUM, LOW)
    }
}
