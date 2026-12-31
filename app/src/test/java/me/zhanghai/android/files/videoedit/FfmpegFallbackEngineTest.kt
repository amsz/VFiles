/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegFallbackEngineTest {

    @Test
    fun formatDetectorRecognizesExpandedLegacyFormats() {
        val expanded = listOf(
            "movie.avi", "clip.WMV", "stream.asf", "old.rmvb", "old.rm",
            "web.flv", "web.f4v", "dvd.vob", "clip.mpg", "clip.mpeg",
            "rec.ts", "rec.m2ts", "rec.mts", "free.ogv"
        )
        for (name in expanded) {
            assertTrue("Expected $name to be editable", VideoFormatDetector.isEditableVideoFileName(name))
        }
        assertFalse(VideoFormatDetector.isEditableVideoFileName("photo.jpg"))
        assertFalse(VideoFormatDetector.isEditableVideoFileName("doc.pdf"))

        assertTrue(VideoFormatDetector.isFfmpegPreferredContainer("clip.wmv"))
        assertTrue(VideoFormatDetector.isFfmpegPreferredContainer("clip.ASF"))
        assertTrue(VideoFormatDetector.isFfmpegPreferredContainer("clip.rmvb"))
        assertTrue(VideoFormatDetector.isFfmpegPreferredContainer("clip.vob"))
        assertTrue(VideoFormatDetector.isFfmpegPreferredContainer("clip.ogv"))

        assertFalse(VideoFormatDetector.isFfmpegPreferredContainer("clip.mp4"))
        assertFalse(VideoFormatDetector.isFfmpegPreferredContainer("clip.mkv"))
        assertFalse(VideoFormatDetector.isFfmpegPreferredContainer("clip.avi"))
    }

    @Test
    fun buildTrimArgsProducesValidMp4H264AacCommand() {
        val args = FfmpegFallbackEngine.buildTrimArgs(
            inputSpec = "/storage/emulated/0/test clip.wmv",
            outputPath = "/tmp/.test.mp4.vfiles_tmp_1",
            startMs = 2_500L,
            durationMs = 10_000L,
            targetVideoBitrateBps = 2_000_000,
            audioBitrateBps = 128_000,
            hasAudio = true
        ).toList()

        val ssIdx = args.indexOf("-ss")
        val inputIdx = args.indexOf("-i")
        assertTrue("-ss should precede -i for fast seek", ssIdx in 0 until inputIdx)
        assertEquals("2.500", args[ssIdx + 1])
        assertEquals("/storage/emulated/0/test clip.wmv", args[inputIdx + 1])
        assertEquals("10.000", args[args.indexOf("-t") + 1])
        assertEquals("libx264", args[args.indexOf("-c:v") + 1])
        assertEquals("yuv420p", args[args.indexOf("-pix_fmt") + 1])
        assertEquals("aac", args[args.indexOf("-c:a") + 1])
        assertEquals("mp4", args[args.indexOf("-f") + 1])
        assertEquals("+faststart", args[args.indexOf("-movflags") + 1])
        assertEquals("/tmp/.test.mp4.vfiles_tmp_1", args.last())
    }

    @Test
    fun buildRotateFlipArgsAppliesFlipBeforeClockwiseRotation() {
        val args = FfmpegFallbackEngine.buildRotateFlipArgs(
            inputSpec = "/tmp/in.avi",
            outputPath = "/tmp/out.mp4",
            spec = VideoRotateFlipSpec(rotationDegrees = 90, flipHorizontal = true),
            targetVideoBitrateBps = 1_500_000,
            audioBitrateBps = 128_000,
            hasAudio = false
        ).toList()

        val vf = args[args.indexOf("-vf") + 1]
        assertTrue("Expected hflip before transpose=1, got $vf", vf.startsWith("hflip,transpose=1,"))
        assertTrue("No audio should pass -an", args.contains("-an"))
        assertEquals("mp4", args[args.indexOf("-f") + 1])
    }

    @Test
    fun buildCropArgsIncludesEvenCropFilter() {
        val args = FfmpegFallbackEngine.buildCropArgs(
            inputSpec = "/tmp/in.wmv",
            outputPath = "/tmp/out.mp4",
            cropRect = VideoCropRect(left = 0.1f, top = 0.2f, right = 0.9f, bottom = 0.8f),
            targetVideoBitrateBps = 2_500_000,
            audioBitrateBps = 192_000,
            hasAudio = true
        ).toList()

        val vf = args[args.indexOf("-vf") + 1]
        assertTrue("Expected crop filter in $vf", vf.contains("crop=w='max(16,trunc(iw*0.800000/2)*2)'"))
        assertTrue("Expected SAR normalization in $vf", vf.contains("setsar=1"))
        assertEquals("mp4", args[args.indexOf("-f") + 1])
    }

    @Test
    fun buildMergePartArgsSynthesizesSilentAudioWhenNeeded() {
        val args = FfmpegFallbackEngine.buildMergePartArgs(
            inputSpec = "/tmp/silent.wmv",
            outputPath = "/tmp/part_0.mp4",
            targetWidth = 1281,
            targetHeight = 721,
            targetVideoBitrateBps = 2_000_000,
            audioBitrateBps = 128_000,
            clipHasAudio = false,
            requireAudio = true
        ).toList()

        assertTrue(args.contains("lavfi"))
        assertTrue(args.any { it.startsWith("anullsrc=") })
        assertTrue(args.contains("-shortest"))
        assertFalse("Intermediate merge parts should omit +faststart", args.contains("-movflags"))
        val vf = args[args.indexOf("-vf") + 1]
        assertTrue("Target dimensions should be rounded even (1280x720), got $vf", vf.contains("scale=1280:720"))
        assertTrue(vf.contains("pad=1280:720"))
    }

    @Test
    fun parsesFractionalFpsSarAndRotationCorrectly() {
        assertEquals(29.97f, FfmpegFallbackEngine.parseFractionFps("30000/1001"), 0.01f)
        assertEquals(60f, FfmpegFallbackEngine.parseFractionFps("60/1"), 0.001f)
        assertEquals(0f, FfmpegFallbackEngine.parseFractionFps("0/0"), 0.001f)

        assertEquals(4f / 3f, FfmpegFallbackEngine.parseSampleAspectRatio("4:3"), 0.001f)
        assertEquals(1f, FfmpegFallbackEngine.parseSampleAspectRatio("1:1"), 0.001f)
        assertEquals(1f, FfmpegFallbackEngine.parseSampleAspectRatio("0:1"), 0.001f)

        assertEquals(90, FfmpegFallbackEngine.parseRotationDegrees("90", null))
        assertEquals(270, FfmpegFallbackEngine.parseRotationDegrees("-90", null))
        assertEquals(90, FfmpegFallbackEngine.parseRotationDegrees(null, """{"side_data_list":[{"rotation":-90}]}"""))
        assertEquals(0, FfmpegFallbackEngine.parseRotationDegrees(null, null))
    }
}
