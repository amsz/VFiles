/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.SeekableMuxerOutput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class BufferedSeekableMuxerOutputTest {

    @Test
    fun matchesOfficialSeekableMuxerOutputByteForByteAcrossSeeksAndTruncates() {
        val refFile = File.createTempFile("vfiles_mux_ref_", ".bin")
        val bufFile = File.createTempFile("vfiles_mux_buf_", ".bin")
        try {
            val refOut = SeekableMuxerOutput.of(FileOutputStream(refFile))
            // Use a small 64-byte buffer capacity so every test step exercises buffer fill,
            // flush, direct large-chunk bypass, backward overwrite, and truncate boundaries.
            val bufOut = BufferedSeekableMuxerOutput(FileOutputStream(bufFile), bufferCapacity = 64)

            val rng = Random(20261229)
            try {
                for (step in 0 until 80) {
                    when (step % 5) {
                        0, 1 -> {
                            // Sequential small writes crossing the 64-byte buffer boundary
                            val size = rng.nextInt(1, 55)
                            val data = ByteArray(size) { rng.nextInt().toByte() }
                            assertEquals(size, refOut.write(ByteBuffer.wrap(data)))
                            assertEquals(size, bufOut.write(ByteBuffer.wrap(data)))
                        }
                        2 -> {
                            // Large write >= bufferCapacity (direct bypass path)
                            val size = rng.nextInt(64, 180)
                            val data = ByteArray(size) { rng.nextInt().toByte() }
                            assertEquals(size, refOut.write(ByteBuffer.wrap(data)))
                            assertEquals(size, bufOut.write(ByteBuffer.wrap(data)))
                        }
                        3 -> {
                            // Random seek (inside file or past EOF) + small overwrite
                            val currentSize = refOut.size
                            val targetPos = if (currentSize > 0L) {
                                rng.nextLong(0L, currentSize + 24L)
                            } else {
                                0L
                            }
                            refOut.setPosition(targetPos)
                            bufOut.setPosition(targetPos)
                            val data = ByteArray(rng.nextInt(1, 32)) { rng.nextInt().toByte() }
                            refOut.write(ByteBuffer.wrap(data))
                            bufOut.write(ByteBuffer.wrap(data))
                        }
                        4 -> {
                            // Truncate inside buffered tail or larger than current size
                            val currentSize = refOut.size
                            if (currentSize > 16L) {
                                val newSize = if (step % 10 == 4) {
                                    currentSize - rng.nextLong(1L, minOf(currentSize, 48L))
                                } else {
                                    currentSize + 32L
                                }
                                refOut.truncate(newSize)
                                bufOut.truncate(newSize)
                            }
                        }
                    }
                    assertEquals("Position mismatch at step $step", refOut.position, bufOut.position)
                    assertEquals("Size mismatch at step $step", refOut.size, bufOut.size)
                }
            } finally {
                refOut.close()
                bufOut.close()
            }

            assertFalse(bufOut.isOpen)
            // Idempotent close must not throw
            bufOut.close()
            assertArrayEquals(refFile.readBytes(), bufFile.readBytes())
        } finally {
            refFile.delete()
            bufFile.delete()
        }
    }

    @Test
    fun producesValidMp4IdenticalToOfficialOutputWithMp4Muxer() {
        val refMp4 = File.createTempFile("vfiles_mp4_ref_", ".mp4")
        val bufMp4 = File.createTempFile("vfiles_mp4_buf_", ".mp4")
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

            fun writeSampleMp4(output: SeekableMuxerOutput) {
                val muxer = Mp4Muxer.Builder(output)
                    .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                    .setSampleCopyingEnabled(false)
                    .setAttemptStreamableOutputEnabled(true)
                    .build()
                val vTrack = muxer.addTrack(videoFormat)
                for (i in 0 until 20) {
                    val flags = if (i % 5 == 0) C.BUFFER_FLAG_KEY_FRAME else 0
                    muxer.writeSampleData(vTrack, ByteBuffer.wrap(idr), BufferInfo(i * 33_333L, idr.size, flags))
                }
                muxer.close()
            }

            writeSampleMp4(SeekableMuxerOutput.of(FileOutputStream(refMp4)))
            writeSampleMp4(BufferedSeekableMuxerOutput(FileOutputStream(bufMp4), bufferCapacity = 256))

            assertTrue(Mp4LosslessRemuxer.checkFastTrimSupport(bufMp4).supported)
            assertArrayEquals(refMp4.readBytes(), bufMp4.readBytes())
        } finally {
            refMp4.delete()
            bufMp4.delete()
        }
    }

    @Test(expected = ClosedChannelException::class)
    fun throwsClosedChannelExceptionAfterClose() {
        val file = File.createTempFile("vfiles_mux_closed_", ".bin")
        try {
            val out = BufferedSeekableMuxerOutput(FileOutputStream(file), bufferCapacity = 64)
            out.close()
            out.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
        } finally {
            file.delete()
        }
    }
}
