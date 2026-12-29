/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VideoMediaInspectorTest {

    @Test
    fun applyExtractorTrackFormatsPreserves60FpsWhenCaptureFpsAbsent() {
        // Base metadata as produced by readRetrieverMetadata() when CAPTURE_FRAMERATE is absent:
        // frameRate must start at 0f so track KEY_FRAME_RATE (60fps) is not masked by a 30f fallback.
        val base = VideoMetadata(
            durationMs = 10_000L,
            rawWidth = 1920,
            rawHeight = 1080,
            rotationDegrees = 0,
            bitrateBps = 20_000_000,
            frameRate = 0f,
            hasAudio = false
        )
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
        }
        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2)

        val enriched = VideoMediaInspector.applyExtractorTrackFormats(base, listOf(videoFormat, audioFormat))

        assertEquals(60f, enriched.frameRate, 0.001f)
        assertTrue(enriched.hasAudio)

        val bitrate30 = VideoQuality.MEDIUM.resolveTargetVideoBitrateBps(1920, 1080, 30f, 20_000_000)
        val bitrate60 = VideoQuality.MEDIUM.resolveTargetVideoBitrateBps(
            enriched.displayWidth,
            enriched.displayHeight,
            enriched.frameRate,
            enriched.bitrateBps
        )
        assertTrue("60fps bitrate ($bitrate60) should exceed 30fps bitrate ($bitrate30)", bitrate60 > bitrate30)
    }

    @Test
    fun applyExtractorTrackFormatsFallsBackTo30FpsWhenNoFrameRatePresent() {
        val base = VideoMetadata(
            durationMs = 5_000L,
            rawWidth = 1280,
            rawHeight = 720,
            rotationDegrees = 0,
            bitrateBps = 5_000_000,
            frameRate = 0f,
            hasAudio = false
        )
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)

        val enriched = VideoMediaInspector.applyExtractorTrackFormats(base, listOf(videoFormat))

        assertEquals(30f, enriched.frameRate, 0.001f)
    }

    @Test
    fun applyExtractorTrackFormatsKeepsExplicitCaptureFrameRate() {
        val base = VideoMetadata(
            durationMs = 5_000L,
            rawWidth = 1920,
            rawHeight = 1080,
            rotationDegrees = 0,
            bitrateBps = 20_000_000,
            frameRate = 120f,
            hasAudio = true
        )
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        }

        val enriched = VideoMediaInspector.applyExtractorTrackFormats(base, listOf(videoFormat))

        assertEquals(120f, enriched.frameRate, 0.001f)
    }
}
