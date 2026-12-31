/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoOutputSizeEstimatorTest {

    private val sample1080p = VideoMetadata(
        durationMs = 60_000L,
        rawWidth = 1920,
        rawHeight = 1080,
        rotationDegrees = 0,
        bitrateBps = 12_000_000,
        frameRate = 30f,
        hasAudio = true,
        fileSizeBytes = 90_000_000L
    )

    @Test
    fun estimateTrimQuickModeScalesByDurationRatio() {
        val half = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 10_000L,
            endMs = 40_000L,
            quickMode = true,
            quality = VideoQuality.MEDIUM
        )
        assertNotNull(half)
        assertEquals(90_000_000L, half!!.sourceBytes)
        assertEquals(45_000_000L, half.estimatedBytes)
    }

    @Test
    fun estimateTrimSlowModeOrdersByQualityAndRespectsAudio() {
        val high = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 0L,
            endMs = 60_000L,
            quickMode = false,
            quality = VideoQuality.HIGH
        )!!
        val clear = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 0L,
            endMs = 60_000L,
            quickMode = false,
            quality = VideoQuality.CLEAR
        )!!
        val medium = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 0L,
            endMs = 60_000L,
            quickMode = false,
            quality = VideoQuality.MEDIUM
        )!!
        val low = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 0L,
            endMs = 60_000L,
            quickMode = false,
            quality = VideoQuality.LOW
        )!!
        val noAudioMedium = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p.copy(hasAudio = false),
            startMs = 0L,
            endMs = 60_000L,
            quickMode = false,
            quality = VideoQuality.MEDIUM
        )!!

        assertTrue(high.estimatedBytes > clear.estimatedBytes)
        assertTrue(clear.estimatedBytes > medium.estimatedBytes)
        assertTrue(medium.estimatedBytes > low.estimatedBytes)
        assertTrue(medium.estimatedBytes > noAudioMedium.estimatedBytes)
    }

    @Test
    fun estimateRotateFlipPreservesSizeForPureRotationAndReencodesForFlip() {
        val pureRotate = VideoOutputSizeEstimator.estimateRotateFlip(
            metadata = sample1080p,
            spec = VideoRotateFlipSpec(rotationDegrees = 90),
            quality = VideoQuality.LOW
        )!!
        assertEquals(sample1080p.fileSizeBytes, pureRotate.sourceBytes)
        assertEquals(sample1080p.fileSizeBytes, pureRotate.estimatedBytes)

        val flippedLow = VideoOutputSizeEstimator.estimateRotateFlip(
            metadata = sample1080p,
            spec = VideoRotateFlipSpec(flipHorizontal = true),
            quality = VideoQuality.LOW
        )!!
        assertTrue(flippedLow.estimatedBytes < sample1080p.fileSizeBytes)
    }

    @Test
    fun estimateCropShrinksWithSmallerCropArea() {
        val full = VideoOutputSizeEstimator.estimateCrop(
            metadata = sample1080p,
            cropRect = VideoCropRect(0f, 0f, 1f, 1f),
            quality = VideoQuality.MEDIUM
        )!!
        val quarter = VideoOutputSizeEstimator.estimateCrop(
            metadata = sample1080p,
            cropRect = VideoCropRect(0.25f, 0.25f, 0.75f, 0.75f),
            quality = VideoQuality.MEDIUM
        )!!
        assertTrue(quarter.estimatedBytes < full.estimatedBytes)
    }

    @Test
    fun estimateMergeSumsBytesForQuickAndComputesBitrateForSlow() {
        val clip2 = sample1080p.copy(durationMs = 30_000L, fileSizeBytes = 45_000_000L)
        val quick = VideoOutputSizeEstimator.estimateMerge(
            metas = listOf(sample1080p, clip2),
            quickMode = true,
            quality = VideoQuality.MEDIUM
        )!!
        assertEquals(135_000_000L, quick.sourceBytes)
        assertEquals(135_000_000L, quick.estimatedBytes)

        val slowLow = VideoOutputSizeEstimator.estimateMerge(
            metas = listOf(sample1080p, clip2),
            quickMode = false,
            quality = VideoQuality.LOW
        )!!
        assertEquals(135_000_000L, slowLow.sourceBytes)
        assertTrue(slowLow.estimatedBytes < quick.estimatedBytes)
    }

    @Test
    fun returnsNullOnInvalidInputs() {
        assertNull(
            VideoOutputSizeEstimator.estimateTrim(null, 0L, 1000L, true, VideoQuality.MEDIUM)
        )
        assertNull(
            VideoOutputSizeEstimator.estimateTrim(sample1080p, 5000L, 5000L, false, VideoQuality.MEDIUM)
        )
        assertNull(
            VideoOutputSizeEstimator.estimateMerge(listOf(sample1080p), true, VideoQuality.MEDIUM)
        )
    }

    @Test
    fun estimateTrimSegmentsSumsKeptDurationAcrossMultipleSegments() {
        // Two 15s segments out of 60s = 50% of 90MB = 45MB in quick mode.
        val multiQuick = VideoOutputSizeEstimator.estimateTrimSegments(
            metadata = sample1080p,
            segments = listOf(VideoTrimSegment(0L, 15_000L), VideoTrimSegment(45_000L, 60_000L)),
            quickMode = true,
            quality = VideoQuality.MEDIUM
        )!!
        assertEquals(90_000_000L, multiQuick.sourceBytes)
        assertEquals(45_000_000L, multiQuick.estimatedBytes)

        val single30sSlow = VideoOutputSizeEstimator.estimateTrim(
            metadata = sample1080p,
            startMs = 0L,
            endMs = 30_000L,
            quickMode = false,
            quality = VideoQuality.CLEAR
        )!!
        val multi30sSlow = VideoOutputSizeEstimator.estimateTrimSegments(
            metadata = sample1080p,
            segments = listOf(VideoTrimSegment(0L, 10_000L), VideoTrimSegment(30_000L, 50_000L)),
            quickMode = false,
            quality = VideoQuality.CLEAR
        )!!
        assertEquals(single30sSlow.estimatedBytes, multi30sSlow.estimatedBytes)
    }
}
