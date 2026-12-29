/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import androidx.media3.common.C
import androidx.media3.muxer.AnnexBToAvccConverter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
class TolerantAnnexBToAvccConverterTest {

    @Test
    fun convertsStandardAnnexBWithMultipleNalUnits() {
        val input = ByteBuffer.wrap(
            byteArrayOf(
                0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
                0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C
            )
        )
        val out = TolerantAnnexBToAvccConverter.process(input)
        assertEquals(0, input.remaining())
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x04, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x03, 0x68, 0xCE.toByte(), 0x3C
        )
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun passesThroughAlreadyValidAvccBuffer() {
        val avccBytes = byteArrayOf(
            0x00, 0x00, 0x00, 0x03, 0x65, 0x88.toByte(), 0x84.toByte(),
            0x00, 0x00, 0x00, 0x02, 0x41, 0x9A.toByte()
        )
        val input = ByteBuffer.wrap(avccBytes.copyOf())
        assertTrue(TolerantAnnexBToAvccConverter.isValidAvccBuffer(input))
        assertFalse(TolerantAnnexBToAvccConverter.isUnrecoverableNonKeySample(input, 0))

        val out = TolerantAnnexBToAvccConverter.process(input)
        assertEquals(0, input.remaining())
        assertArrayEquals(avccBytes, out.toByteArray())
    }

    @Test
    fun recoversFromLeadingNonZeroGarbageBeforeAnnexBStartCode() {
        val input = ByteBuffer.wrap(
            byteArrayOf(
                0xFF.toByte(), 0xAA.toByte(), 0x12,
                0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
            )
        )
        assertFalse(TolerantAnnexBToAvccConverter.startsWithAnnexBStartCode(input))
        assertFalse(TolerantAnnexBToAvccConverter.isValidAvccBuffer(input))
        assertFalse(TolerantAnnexBToAvccConverter.isUnrecoverableNonKeySample(input, 0))

        val out = TolerantAnnexBToAvccConverter.process(input)
        assertEquals(0, input.remaining())
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x04, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
        )
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun identifiesUnrecoverableNonKeySampleAndNeverThrowsOnFallback() {
        val malformed = ByteBuffer.wrap(
            byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
        )
        assertTrue(TolerantAnnexBToAvccConverter.isUnrecoverableNonKeySample(malformed, 0))
        assertFalse(
            TolerantAnnexBToAvccConverter.isUnrecoverableNonKeySample(
                malformed,
                C.BUFFER_FLAG_KEY_FRAME
            )
        )

        val out = TolerantAnnexBToAvccConverter.process(malformed)
        assertEquals(0, malformed.remaining())
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x06, 0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte()
        )
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun handlesEmbeddedTripleZeroFollowedByNonStartCodeByte() {
        // Reproduces Media3 AnnexBUtils crash on MTK encoders: a NAL payload containing
        // `00 00 00 02` (not a start code) causes AnnexBToAvccConverter.DEFAULT to throw
        // IllegalStateException("Invalid Nal units").
        val sample = byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x65, 0x88.toByte(), 0x00, 0x00, 0x00, 0x02, 0x99.toByte(),
            0x00, 0x00, 0x00, 0x01,
            0x41, 0x9A.toByte(), 0x01
        )

        var defaultThrew = false
        try {
            AnnexBToAvccConverter.DEFAULT.process(ByteBuffer.wrap(sample.copyOf()))
        } catch (_: IllegalStateException) {
            defaultThrew = true
        }
        assertTrue("Expected Media3 DEFAULT converter to throw on embedded 00 00 00 02", defaultThrew)

        val input = ByteBuffer.wrap(sample.copyOf())
        val out = TolerantAnnexBToAvccConverter.process(input)
        assertEquals(0, input.remaining())
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x07,
            0x65, 0x88.toByte(), 0x00, 0x00, 0x00, 0x02, 0x99.toByte(),
            0x00, 0x00, 0x00, 0x03,
            0x41, 0x9A.toByte(), 0x01
        )
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun skipScannerMatchesDirectAndHeapBuffersWithEdgeZeroPatterns() {
        val sample = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x00, 0x01, 0x00, 0x00, 0x02,
            0x00, 0x00, 0x01, 0x68, 0x00, 0x00, 0x00, 0x03, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x65, 0xAA.toByte(), 0x00, 0x01
        )
        val expected = byteArrayOf(
            0x00, 0x00, 0x00, 0x06, 0x67, 0x00, 0x01, 0x00, 0x00, 0x02,
            0x00, 0x00, 0x00, 0x05, 0x68, 0x00, 0x00, 0x00, 0x03,
            0x00, 0x00, 0x00, 0x04, 0x65, 0xAA.toByte(), 0x00, 0x01
        )

        val heapBuf = ByteBuffer.wrap(sample.copyOf())
        assertArrayEquals(expected, TolerantAnnexBToAvccConverter.process(heapBuf).toByteArray())

        val directBuf = ByteBuffer.allocateDirect(sample.size).apply {
            put(sample)
            flip()
        }
        assertArrayEquals(expected, TolerantAnnexBToAvccConverter.process(directBuf).toByteArray())
    }

    @Test
    fun handlesEmptyBufferSafely() {
        val empty = ByteBuffer.allocate(0)
        val out = TolerantAnnexBToAvccConverter.process(empty)
        assertEquals(0, out.remaining())
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val dup = duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        return bytes
    }
}
