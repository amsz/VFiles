/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class Mp4LosslessRemuxerTest {

    @Test
    fun checkFastTrimSupportRejectsNonMp4MkvContainer() {
        val avi = File.createTempFile("vfiles_fake_", ".avi")
        try {
            avi.writeBytes("RIFF\u0020\u0000\u0000\u0000AVI LIST\u0000\u0000\u0000\u0000hdrl".toByteArray())
            val result = Mp4LosslessRemuxer.checkFastTrimSupport(avi)
            assertFalse(result.supported)
            assertEquals(FastTrimIncompatibleReason.UNSUPPORTED_CONTAINER, result.reason)
        } finally {
            avi.delete()
        }
    }

    @Test
    fun trimLosslessRejectsEmptyFile() {
        val empty = File.createTempFile("vfiles_empty_", ".mp4")
        val out = File.createTempFile("vfiles_out_", ".mp4")
        try {
            var failed = false
            try {
                Mp4LosslessRemuxer.trimLossless(empty, out, 0L, 1000L) {}
            } catch (_: Exception) {
                failed = true
            }
            assertTrue("Expected empty file to fail cleanly", failed)
        } finally {
            empty.delete()
            out.delete()
        }
    }

    @Test
    fun trimLosslessOnOptionalRealSample() {
        val samplePath = System.getenv("VFILES_TEST_SAMPLE_MP4")
            ?: System.getProperty("vfiles.test.sampleMp4")
        assumeTrue(!samplePath.isNullOrBlank())
        val input = File(samplePath!!)
        assumeTrue(input.isFile)
        val outPath = System.getenv("VFILES_TEST_OUTPUT_MP4")
            ?: System.getProperty("vfiles.test.outputMp4")
        val output = if (!outPath.isNullOrBlank()) File(outPath) else File.createTempFile("vfiles_remux_", ".mp4")
        val progressSteps = mutableListOf<Int>()
        val startNs = System.nanoTime()
        Mp4LosslessRemuxer.trimLossless(
            inputFile = input,
            outputFile = output,
            startMs = 27_000L,
            endMs = 70_000L,
            onProgress = { progressSteps.add(it) }
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        println("Mp4LosslessRemuxer elapsed=${elapsedMs}ms outputSize=${output.length()} progressLast=${progressSteps.lastOrNull()}")
        assertTrue("Output file should be non-empty", output.length() > 1024 * 1024)
        assertTrue("Final progress should reach 100", progressSteps.lastOrNull() == 100)
    }

    @Test
    fun mergeLosslessOnOptionalRealSamples() {
        val clip1Path = System.getenv("VFILES_TEST_MERGE_CLIP1")
        val clip2Path = System.getenv("VFILES_TEST_MERGE_CLIP2")
        assumeTrue(!clip1Path.isNullOrBlank() && !clip2Path.isNullOrBlank())
        val clip1 = File(clip1Path!!)
        val clip2 = File(clip2Path!!)
        assumeTrue(clip1.isFile && clip2.isFile)
        val outPath = System.getenv("VFILES_TEST_MERGE_OUT")
        val output = if (!outPath.isNullOrBlank()) File(outPath) else File.createTempFile("vfiles_merge_", ".mp4")

        val check = Mp4LosslessRemuxer.checkFastMergeSupport(listOf(clip1, clip2))
        assertTrue("Expected compatible clips for fast merge, got ${check.reason}", check.supported)

        val progressSteps = mutableListOf<Int>()
        val startNs = System.nanoTime()
        Mp4LosslessRemuxer.mergeLossless(
            inputFiles = listOf(clip1, clip2),
            outputFile = output,
            onProgress = { progressSteps.add(it) }
        )
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        println("Mp4LosslessRemuxer.mergeLossless elapsed=${elapsedMs}ms outputSize=${output.length()} progressLast=${progressSteps.lastOrNull()}")
        assertTrue("Merged output should be larger than clip1", output.length() > clip1.length())
        assertTrue("Final progress should reach 100", progressSteps.lastOrNull() == 100)
    }
}
