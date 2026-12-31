/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class VideoEditSpecTest {

    @Test
    fun videoQualityBitrateOrderingAndBounds() {
        val high = VideoQuality.HIGH.resolveTargetVideoBitrateBps(1920, 1080, 30f, 12_000_000)
        val clear = VideoQuality.CLEAR.resolveTargetVideoBitrateBps(1920, 1080, 30f, 12_000_000)
        val medium = VideoQuality.MEDIUM.resolveTargetVideoBitrateBps(1920, 1080, 30f, 12_000_000)
        val low = VideoQuality.LOW.resolveTargetVideoBitrateBps(1920, 1080, 30f, 12_000_000)

        assertEquals(
            listOf(VideoQuality.HIGH, VideoQuality.CLEAR, VideoQuality.MEDIUM, VideoQuality.LOW),
            VideoQuality.DISPLAY_ORDER
        )
        assertEquals(VideoQuality.entries.toSet(), VideoQuality.DISPLAY_ORDER.toSet())
        assertTrue("Expected HIGH ($high) > CLEAR ($clear)", high > clear)
        assertTrue("Expected CLEAR ($clear) > MEDIUM ($medium)", clear > medium)
        assertTrue("Expected MEDIUM ($medium) > LOW ($low)", medium > low)
        assertTrue("LOW should stay above floor", low >= 280_000)
        assertTrue("HIGH should compress below source bitrate", high < 12_000_000)
    }

    @Test
    fun videoQualityCapsLowBitrateSource() {
        val high = VideoQuality.HIGH.resolveTargetVideoBitrateBps(1920, 1080, 30f, 1_500_000)
        val clear = VideoQuality.CLEAR.resolveTargetVideoBitrateBps(1920, 1080, 30f, 1_500_000)
        val medium = VideoQuality.MEDIUM.resolveTargetVideoBitrateBps(1920, 1080, 30f, 1_500_000)
        assertTrue("HIGH should compress 1.5 Mbps source ($high)", high <= 1_350_000)
        assertTrue("CLEAR should compress below HIGH ($clear < $high)", clear < high)
        assertTrue("MEDIUM should compress 1.5 Mbps source ($medium)", medium <= 800_000)
    }

    @Test
    fun cropRectConvertsToMedia3NdcCorrectly() {
        // Full frame -> [-1, 1] x [-1, 1]
        val full = VideoCropRect(0f, 0f, 1f, 1f).toMedia3Ndc()
        assertEquals(-1f, full.left, 1e-4f)
        assertEquals(1f, full.right, 1e-4f)
        assertEquals(-1f, full.bottom, 1e-4f)
        assertEquals(1f, full.top, 1e-4f)

        // Top-left quadrant: x=[0, 0.5], y_visual=[0, 0.5] -> NDC left=-1, right=0, bottom=0, top=1
        val topLeft = VideoCropRect(0f, 0f, 0.5f, 0.5f).toMedia3Ndc()
        assertEquals(-1f, topLeft.left, 1e-4f)
        assertEquals(0f, topLeft.right, 1e-4f)
        assertEquals(0f, topLeft.bottom, 1e-4f)
        assertEquals(1f, topLeft.top, 1e-4f)

        // Bottom-right quadrant: x=[0.5, 1], y_visual=[0.5, 1] -> NDC left=0, right=1, bottom=-1, top=0
        val bottomRight = VideoCropRect(0.5f, 0.5f, 1f, 1f).toMedia3Ndc()
        assertEquals(0f, bottomRight.left, 1e-4f)
        assertEquals(1f, bottomRight.right, 1e-4f)
        assertEquals(-1f, bottomRight.bottom, 1e-4f)
        assertEquals(0f, bottomRight.top, 1e-4f)
    }

    @Test
    fun rotateFlipSpecTransformSemantics() {
        val identity = VideoRotateFlipSpec()
        assertTrue(identity.isIdentity)
        assertFalse(identity.isPureRotation)

        val cw90 = identity.rotatedClockwise()
        assertEquals(90, cw90.normalizedRotationDegrees)
        assertEquals(270f, cw90.media3RotationDegrees, 1e-4f)
        assertTrue(cw90.isPureRotation)

        // Screen-horizontal flip after 90° CW rotation toggles source-vertical flip.
        val cw90FlipH = cw90.flippedScreenHorizontal()
        assertFalse(cw90FlipH.isPureRotation)
        assertFalse(cw90FlipH.flipHorizontal)
        assertTrue(cw90FlipH.flipVertical)

        // Screen-horizontal flip at 0° toggles source-horizontal flip.
        val flipH = identity.flippedScreenHorizontal()
        assertTrue(flipH.flipHorizontal)
        assertFalse(flipH.flipVertical)
    }

    @Test
    fun geometryAlignsToEvenDimensionsAndResolvesCollisions() {
        assertEquals(1080, VideoEditGeometry.toEvenDimension(1081))
        assertEquals(16, VideoEditGeometry.toEvenDimension(7))

        val (w, h) = VideoEditGeometry.computeCroppedEvenSize(
            displayWidth = 1920,
            displayHeight = 1080,
            crop = VideoCropRect(0.1f, 0.1f, 0.65f, 0.73f)
        )
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
        assertTrue(w >= 16 && h >= 16)

        assertEquals("20261215_084508", VideoEditGeometry.formatFileTimestamp(LocalDateTime.of(2026, 12, 15, 8, 45, 8)))

        assertEquals(
            "clip.mp4",
            VideoEditGeometry.resolveExportedOriginalFileName("clip.mp4") { false }
        )
        assertEquals(
            "clip (1).mp4",
            VideoEditGeometry.resolveExportedOriginalFileName("clip.mkv") { it == "clip.mp4" }
        )
        assertEquals(
            "clip.mp4",
            VideoEditGeometry.resolveExportedOriginalFileName("clip") { false }
        )

        val backupExisting = setOf("clip_trimmed_20261215_084508.mov")
        assertEquals(
            "clip_trimmed_20261215_084508 (1).mov",
            VideoEditGeometry.resolveBackupFileName(
                "clip.mov",
                "trimmed",
                "20261215_084508"
            ) { it in backupExisting }
        )
        assertEquals(
            "clip_cropped_20261215_084508",
            VideoEditGeometry.resolveBackupFileName(
                "clip",
                "cropped",
                "20261215_084508"
            ) { false }
        )

        val mergeExisting = setOf(
            "clip_merged_20261215_084508.mp4",
            "clip_merged_20261215_084508 (1).mp4"
        )
        assertEquals(
            "clip_merged_20261215_084508 (2).mp4",
            VideoEditGeometry.resolveTimestampedOutputFileName(
                "clip.mkv",
                "merged",
                "20261215_084508"
            ) { it in mergeExisting }
        )
    }

    @Test
    fun videoFormatDetectorMatchesCommonExtensions() {
        assertTrue(VideoFormatDetector.isEditableVideoFileName("sample.mp4"))
        assertTrue(VideoFormatDetector.isEditableVideoFileName("MOVIE.MKV"))
        assertTrue(VideoFormatDetector.isEditableVideoFileName("clip.webm"))
        assertFalse(VideoFormatDetector.isEditableVideoFileName("photo.jpg"))
        assertFalse(VideoFormatDetector.isEditableVideoFileName("README"))
    }

    @Test
    fun resolveSafeTrimRangeHandlesEndOfSourceAndBoundaryClamping() {
        val mid = VideoTransformEngine.resolveSafeTrimRangeMs(
            startMs = 2_000L,
            endMs = 8_000L,
            durationMs = 10_000L
        )
        assertEquals(2_000L, mid.startMs)
        assertEquals(8_000L, mid.endMs)
        assertFalse(mid.clipToEndOfSource)

        val toEnd = VideoTransformEngine.resolveSafeTrimRangeMs(
            startMs = 2_000L,
            endMs = 10_000L,
            durationMs = 10_000L
        )
        assertEquals(2_000L, toEnd.startMs)
        assertEquals(10_000L, toEnd.endMs)
        assertTrue(toEnd.clipToEndOfSource)

        val nearEnd = VideoTransformEngine.resolveSafeTrimRangeMs(
            startMs = 9_980L,
            endMs = 10_200L,
            durationMs = 10_000L
        )
        assertEquals(9_900L, nearEnd.startMs)
        assertEquals(10_000L, nearEnd.endMs)
        assertTrue(nearEnd.clipToEndOfSource)

        val unknownDuration = VideoTransformEngine.resolveSafeTrimRangeMs(
            startMs = -50L,
            endMs = 20L,
            durationMs = 0L
        )
        assertEquals(0L, unknownDuration.startMs)
        assertEquals(100L, unknownDuration.endMs)
        assertFalse(unknownDuration.clipToEndOfSource)
    }

    @Test
    fun resolveSafePreviewSeekMsClampsTailWithoutAffectingMidVideo() {
        assertEquals(5_000L, resolveSafePreviewSeekMs(5_000L, 10_000L, 10_000L))
        assertEquals(9_900L, resolveSafePreviewSeekMs(10_000L, 10_000L, 10_000L))
        // When metadata duration slightly exceeds player duration, clamp against the shorter one.
        assertEquals(9_900L, resolveSafePreviewSeekMs(10_080L, 10_080L, 10_000L))
        assertEquals(75L, resolveSafePreviewSeekMs(150L, 150L, 150L))
        assertEquals(0L, resolveSafePreviewSeekMs(-50L, 10_000L, 10_000L))
    }

    @Test
    fun videoTrimSegmentsNormalizeSortsAndRemovesOverlaps() {
        val normalized = VideoTrimSegments.normalize(
            segments = listOf(
                VideoTrimSegment(5_000L, 8_000L),
                VideoTrimSegment(1_000L, 6_000L),
                VideoTrimSegment(9_950L, 10_000L) // < 100ms dropped
            ),
            durationMs = 10_000L
        )
        assertEquals(
            listOf(VideoTrimSegment(1_000L, 6_000L), VideoTrimSegment(6_000L, 8_000L)),
            normalized
        )
    }

    @Test
    fun videoTrimSegmentsUpdateClampsAgainstNeighbors() {
        val segs = listOf(
            VideoTrimSegment(0L, 3_000L),
            VideoTrimSegment(5_000L, 7_000L),
            VideoTrimSegment(8_500L, 10_000L)
        )
        val updated = VideoTrimSegments.updateSegment(
            segments = segs,
            index = 1,
            newStartMs = 2_000L, // tries to cross seg 0's end (3000)
            newEndMs = 9_500L, // tries to cross seg 2's start (8500)
            movedEnd = true,
            durationMs = 10_000L
        )
        assertEquals(VideoTrimSegment(3_000L, 8_500L), updated[1])
    }

    @Test
    fun videoTrimSegmentsAddRemoveAndPlaybackSkipWorkCleanly() {
        // Adding on a full-length single segment splits into 0..40% and 60..100%.
        val split = VideoTrimSegments.addSegment(
            segments = listOf(VideoTrimSegment(0L, 10_000L)),
            activeIndex = 0,
            durationMs = 10_000L
        )
        assertEquals(
            listOf(VideoTrimSegment(0L, 4_000L), VideoTrimSegment(6_000L, 10_000L)) to 1,
            split
        )

        // Adding after segment 0 picks the gap [4000..6000].
        val addedMiddle = VideoTrimSegments.addSegment(split!!.first, activeIndex = 0, durationMs = 10_000L)
        assertEquals(
            listOf(
                VideoTrimSegment(0L, 4_000L),
                VideoTrimSegment(4_000L, 6_000L),
                VideoTrimSegment(6_000L, 10_000L)
            ) to 1,
            addedMiddle
        )
        // Now full -> no more room to add.
        assertFalse(VideoTrimSegments.canAddSegment(addedMiddle!!.first, 1, 10_000L))

        // Removing keeps at least 1 segment.
        val afterRemove = VideoTrimSegments.removeSegment(split.first, 1)
        assertEquals(listOf(VideoTrimSegment(0L, 4_000L)) to 0, afterRemove)
        assertEquals(afterRemove, VideoTrimSegments.removeSegment(afterRemove.first, 0))

        // Playback skip-cut resolution.
        val kept = listOf(VideoTrimSegment(1_000L, 3_000L), VideoTrimSegment(6_000L, 9_000L))
        assertEquals(1_000L, VideoTrimSegments.resolvePlaybackTargetMs(200L, kept))
        assertEquals(null, VideoTrimSegments.resolvePlaybackTargetMs(2_000L, kept))
        assertEquals(6_000L, VideoTrimSegments.resolvePlaybackTargetMs(3_050L, kept))
        assertEquals(null, VideoTrimSegments.resolvePlaybackTargetMs(7_500L, kept))
        assertEquals(1_000L, VideoTrimSegments.resolvePlaybackTargetMs(9_100L, kept))
    }

    @Test
    fun resolveTimelineHitTargetDistinguishesActiveHandlesAndSegmentBodies() {
        val segs = listOf(
            VideoTrimSegment(1_000L, 3_000L),
            VideoTrimSegment(6_000L, 9_000L)
        )
        // trackLeft = 10f, trackWidth = 1000f -> 1ms = 0.1px
        // seg 0: [110..310], seg 1 (active): [610..910]
        assertEquals(
            TimelineHitTarget.StartHandle,
            resolveTimelineHitTarget(605f, 10f, 1000f, 10_000L, segs, activeIndex = 1, handleHitSlopPx = 22f)
        )
        assertEquals(
            TimelineHitTarget.EndHandle,
            resolveTimelineHitTarget(920f, 10f, 1000f, 10_000L, segs, activeIndex = 1, handleHitSlopPx = 22f)
        )
        assertEquals(
            TimelineHitTarget.SegmentBody(1),
            resolveTimelineHitTarget(760f, 10f, 1000f, 10_000L, segs, activeIndex = 1, handleHitSlopPx = 22f)
        )
        assertEquals(
            TimelineHitTarget.SegmentBody(0),
            resolveTimelineHitTarget(200f, 10f, 1000f, 10_000L, segs, activeIndex = 1, handleHitSlopPx = 22f)
        )
        assertEquals(
            TimelineHitTarget.None,
            resolveTimelineHitTarget(450f, 10f, 1000f, 10_000L, segs, activeIndex = 1, handleHitSlopPx = 22f)
        )
    }
}
