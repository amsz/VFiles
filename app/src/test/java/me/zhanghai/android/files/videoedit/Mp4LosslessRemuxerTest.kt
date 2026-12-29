/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class Mp4LosslessRemuxerTest {

    @Test
    fun muxVideoAndAudioCombinesSeparateTracksLosslessly() {
        val videoOnly = File.createTempFile("vfiles_vid_", ".mp4")
        val audioOnly = File.createTempFile("vfiles_aud_", ".mp4")
        val combined = File.createTempFile("vfiles_mux_", ".mp4")
        try {
            // Standard valid H.264 Baseline SPS (1280x720) + PPS
            val sps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x1F,
                0xD9.toByte(), 0x00, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00,
                0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03,
                0xC0.toByte(), 0xF1.toByte(), 0x83.toByte(), 0x19, 0x60
            )
            val pps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte()
            )
            val videoFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1280)
                .setHeight(720)
                .setInitializationData(listOf(sps, pps))
                .build()
            FileOutputStream(videoOnly).use { fos ->
                val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(fos))
                    .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                    .build()
                val trackId = muxer.addTrack(videoFormat)
                val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
                muxer.writeSampleData(trackId, ByteBuffer.wrap(idr), BufferInfo(0L, idr.size, C.BUFFER_FLAG_KEY_FRAME))
                muxer.writeSampleData(trackId, ByteBuffer.wrap(idr), BufferInfo(33_333L, idr.size, 0))
                muxer.close()
            }

            // Minimal AAC LC 48kHz stereo AudioSpecificConfig: 0x11, 0x90
            val aacAsc = byteArrayOf(0x11, 0x90.toByte())
            val audioFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_AAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .setInitializationData(listOf(aacAsc))
                .build()
            FileOutputStream(audioOnly).use { fos ->
                val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(fos)).build()
                val trackId = muxer.addTrack(audioFormat)
                val aacFrame = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C)
                muxer.writeSampleData(trackId, ByteBuffer.wrap(aacFrame), BufferInfo(0L, aacFrame.size, C.BUFFER_FLAG_KEY_FRAME))
                muxer.writeSampleData(trackId, ByteBuffer.wrap(aacFrame), BufferInfo(21_333L, aacFrame.size, C.BUFFER_FLAG_KEY_FRAME))
                muxer.close()
            }

            var lastProgress = -1
            Mp4LosslessRemuxer.muxVideoAndAudio(videoOnly, audioOnly, combined) { lastProgress = it }

            assertEquals(100, lastProgress)
            assertTrue("Combined MP4 should be non-empty", combined.length() > 256L)
            assertTrue(
                "Combined MP4 should not include dead 512KB+ free-space padding, got ${combined.length()}",
                combined.length() < 512 * 1024L
            )
            val check = Mp4LosslessRemuxer.checkFastTrimSupport(combined)
            assertTrue("Combined MP4 should be valid for fast trim, got ${check.reason}", check.supported)
        } finally {
            videoOnly.delete()
            audioOnly.delete()
            combined.delete()
        }
    }

    @Test
    fun trimLosslessTerminatesEarlyWithShortAudioTrackAndNoDeadFreeSpace() {
        val input = File.createTempFile("vfiles_short_aud_", ".mp4")
        val output = File.createTempFile("vfiles_short_aud_out_", ".mp4")
        try {
            val sps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x1F,
                0xD9.toByte(), 0x00, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00,
                0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03,
                0xC0.toByte(), 0xF1.toByte(), 0x83.toByte(), 0x19, 0x60
            )
            val pps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte()
            )
            val videoFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1280)
                .setHeight(720)
                .setInitializationData(listOf(sps, pps))
                .build()
            val aacAsc = byteArrayOf(0x11, 0x90.toByte())
            val audioFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_AAC)
                .setSampleRate(48_000)
                .setChannelCount(2)
                .setInitializationData(listOf(aacAsc))
                .build()
            val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
            val aacFrame = byteArrayOf(0x21, 0x10, 0x04, 0x60, 0x8C.toByte(), 0x1C)

            // Build a 10s video (keyframes every 1s) whose audio track stops at 0.2s.
            FileOutputStream(input).use { fos ->
                val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(fos))
                    .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                    .build()
                val vTrack = muxer.addTrack(videoFormat)
                val aTrack = muxer.addTrack(audioFormat)
                for (i in 0 until 10) {
                    muxer.writeSampleData(
                        aTrack,
                        ByteBuffer.wrap(aacFrame),
                        BufferInfo(i * 21_333L, aacFrame.size, C.BUFFER_FLAG_KEY_FRAME)
                    )
                }
                for (sec in 0 until 10) {
                    muxer.writeSampleData(
                        vTrack,
                        ByteBuffer.wrap(idr),
                        BufferInfo(sec * 1_000_000L, idr.size, C.BUFFER_FLAG_KEY_FRAME)
                    )
                    muxer.writeSampleData(
                        vTrack,
                        ByteBuffer.wrap(idr),
                        BufferInfo(sec * 1_000_000L + 500_000L, idr.size, 0)
                    )
                }
                muxer.close()
            }

            var lastProgress = -1
            Mp4LosslessRemuxer.trimLossless(
                inputFile = input,
                outputFile = output,
                startMs = 0L,
                endMs = 1_500L,
                onProgress = { lastProgress = it }
            )

            assertEquals(100, lastProgress)
            assertTrue("Trimmed MP4 should be non-empty", output.length() > 256L)
            assertTrue(
                "Trimmed MP4 must not be padded with dead 512KB+ free space, got ${output.length()}",
                output.length() < 512 * 1024L
            )
            assertTrue(Mp4LosslessRemuxer.checkFastTrimSupport(output).supported)
        } finally {
            input.delete()
            output.delete()
        }
    }

    @Test
    fun checkFastMergeSupportWithPreInspectedHeadersWorksWithoutDiskIo() {
        val clip1 = File.createTempFile("vfiles_hdr1_", ".mp4")
        val clip2 = File.createTempFile("vfiles_hdr2_", ".mp4")
        try {
            val sps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xC0.toByte(), 0x1F,
                0xD9.toByte(), 0x00, 0x50, 0x05, 0xBB.toByte(), 0x01, 0x10, 0x00,
                0x00, 0x03, 0x00, 0x10, 0x00, 0x00, 0x03, 0x03,
                0xC0.toByte(), 0xF1.toByte(), 0x83.toByte(), 0x19, 0x60
            )
            val pps = byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte()
            )
            val videoFormat = Format.Builder()
                .setSampleMimeType(MimeTypes.VIDEO_H264)
                .setWidth(1280)
                .setHeight(720)
                .setInitializationData(listOf(sps, pps))
                .build()
            val idr = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21)
            for (file in listOf(clip1, clip2)) {
                FileOutputStream(file).use { fos ->
                    val muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(fos))
                        .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                        .build()
                    val vTrack = muxer.addTrack(videoFormat)
                    muxer.writeSampleData(
                        vTrack,
                        ByteBuffer.wrap(idr),
                        BufferInfo(0L, idr.size, C.BUFFER_FLAG_KEY_FRAME)
                    )
                    muxer.close()
                }
            }

            val h1 = Mp4LosslessRemuxer.inspectClipForFastMerge(clip1)
            val h2 = Mp4LosslessRemuxer.inspectClipForFastMerge(clip2)

            // Delete backing files to prove reorder compatibility evaluation does zero disk I/O.
            clip1.delete()
            clip2.delete()

            val forward = Mp4LosslessRemuxer.checkFastMergeSupport(listOf(h1, h2))
            val reversed = Mp4LosslessRemuxer.checkFastMergeSupport(listOf(h2, h1))
            assertTrue("Expected compatible headers forward, got ${forward.reason}", forward.supported)
            assertTrue("Expected compatible headers reversed, got ${reversed.reason}", reversed.supported)
        } finally {
            clip1.delete()
            clip2.delete()
        }
    }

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
