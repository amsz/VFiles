/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
class Mp4AspectRatioPatcherTest {

    @Test
    fun rationalizeRatioProducesStandardSarFractions() {
        assertEquals(4L to 3L, Mp4AspectRatioPatcher.rationalizeRatio(4.0 / 3.0))
        assertEquals(3L to 4L, Mp4AspectRatioPatcher.rationalizeRatio(0.75))
        assertEquals(16L to 15L, Mp4AspectRatioPatcher.rationalizeRatio(16.0 / 15.0))
        assertEquals(32L to 27L, Mp4AspectRatioPatcher.rationalizeRatio(32.0 / 27.0))
        assertEquals(10L to 11L, Mp4AspectRatioPatcher.rationalizeRatio(10.0 / 11.0))
    }

    @Test
    fun videoMetadataAppliesSarBeforeRotation() {
        val landscapeAnamorphic = VideoMetadata(
            durationMs = 10_000L,
            rawWidth = 1440,
            rawHeight = 1080,
            rotationDegrees = 0,
            bitrateBps = 0,
            frameRate = 30f,
            hasAudio = true,
            pixelWidthHeightRatio = 4f / 3f
        )
        assertEquals(1920, landscapeAnamorphic.displayWidth)
        assertEquals(1080, landscapeAnamorphic.displayHeight)

        val portraitAnamorphic = landscapeAnamorphic.copy(rotationDegrees = 90)
        assertEquals(1080, portraitAnamorphic.displayWidth)
        assertEquals(1920, portraitAnamorphic.displayHeight)

        val squarePixels = landscapeAnamorphic.copy(pixelWidthHeightRatio = 1f)
        assertEquals(1440, squarePixels.displayWidth)
        assertEquals(1080, squarePixels.displayHeight)
    }

    @Test
    fun inspectAndPatchPreservesPaspAndTkhdWithoutMutatingMdat() {
        val mdatPayload = ByteArray(64) { (it * 7 + 3).toByte() }
        val mp4 = File.createTempFile("vfiles_aspect_", ".mp4")
        try {
            mp4.writeBytes(
                buildSyntheticMp4(
                    codedWidth = 1440,
                    codedHeight = 1080,
                    tkhdWidth = 1440,
                    tkhdHeight = 1080,
                    paspH = 65536,
                    paspV = 65536,
                    mdatPayload = mdatPayload
                )
            )
            val originalSize = mp4.length()

            val before = Mp4AspectRatioPatcher.inspect(mp4)
            assertNotNull(before)
            assertEquals(65536L, before!!.paspHSpacing)
            assertEquals(65536L, before.paspVSpacing)
            assertEquals(1440 shl 16, before.tkhdWidthFixed)
            assertEquals(1080 shl 16, before.tkhdHeightFixed)
            assertEquals(1440, before.stsdWidth)
            assertEquals(1080, before.stsdHeight)
            assertFalse(before.hasNonRigidMatrix)

            val target = Mp4AspectRatioPatcher.resolvePatchTarget(
                sourceInfo = Mp4VideoAspectInfo(
                    paspHSpacing = 4L,
                    paspVSpacing = 3L,
                    tkhdWidthFixed = 1920 shl 16,
                    tkhdHeightFixed = 1080 shl 16,
                    stsdWidth = 1440,
                    stsdHeight = 1080
                ),
                codedWidth = 1440,
                codedHeight = 1080,
                formatPixelWidthHeightRatio = 4f / 3f
            )
            assertNotNull(target)
            assertTrue(Mp4AspectRatioPatcher.patchOutputFile(mp4, target!!))
            assertEquals("In-place patch must not alter file size", originalSize, mp4.length())

            val after = Mp4AspectRatioPatcher.inspect(mp4)
            assertNotNull(after)
            assertEquals(4L, after!!.paspHSpacing)
            assertEquals(3L, after.paspVSpacing)
            assertEquals(1920 shl 16, after.tkhdWidthFixed)
            assertEquals(1080 shl 16, after.tkhdHeightFixed)

            val bytes = mp4.readBytes()
            val tail = bytes.copyOfRange(bytes.size - mdatPayload.size, bytes.size)
            assertArrayEquals("mdat bytes must remain untouched", mdatPayload, tail)
        } finally {
            mp4.delete()
        }
    }

    @Test
    fun resolvePatchTargetDerivesSarFromTkhdWhenPaspAbsent() {
        val mp4 = File.createTempFile("vfiles_tkhd_sar_", ".mp4")
        try {
            mp4.writeBytes(
                buildSyntheticMp4(
                    codedWidth = 1440,
                    codedHeight = 1080,
                    tkhdWidth = 1920,
                    tkhdHeight = 1080,
                    paspH = null,
                    paspV = null,
                    mdatPayload = ByteArray(16)
                )
            )
            val info = Mp4AspectRatioPatcher.inspect(mp4)
            assertNotNull(info)
            assertEquals(4f / 3f, info!!.effectivePixelWidthHeightRatio(1f), 0.001f)

            val target = Mp4AspectRatioPatcher.resolvePatchTarget(
                sourceInfo = info,
                codedWidth = 1440,
                codedHeight = 1080,
                formatPixelWidthHeightRatio = 1f
            )
            assertNotNull(target)
            assertEquals(4L, target!!.paspHSpacing)
            assertEquals(3L, target.paspVSpacing)
            assertEquals(1920 shl 16, target.tkhdWidthFixed)
            assertEquals(1080 shl 16, target.tkhdHeightFixed)
        } finally {
            mp4.delete()
        }
    }

    @Test
    fun resolvePatchTargetReturnsNullForSquarePixels() {
        val target = Mp4AspectRatioPatcher.resolvePatchTarget(
            sourceInfo = Mp4VideoAspectInfo(
                paspHSpacing = 1L,
                paspVSpacing = 1L,
                tkhdWidthFixed = 1920 shl 16,
                tkhdHeightFixed = 1080 shl 16,
                stsdWidth = 1920,
                stsdHeight = 1080
            ),
            codedWidth = 1920,
            codedHeight = 1080,
            formatPixelWidthHeightRatio = 1f
        )
        assertNull(target)
    }

    @Test
    fun inspectDetectsNonRigidTransformMatrix() {
        val mp4 = File.createTempFile("vfiles_flip_matrix_", ".mp4")
        try {
            // Horizontal flip matrix: a = -1, b = 0, c = 0, d = +1
            mp4.writeBytes(
                buildSyntheticMp4(
                    codedWidth = 1280,
                    codedHeight = 720,
                    tkhdWidth = 1280,
                    tkhdHeight = 720,
                    paspH = 1,
                    paspV = 1,
                    mdatPayload = ByteArray(16),
                    matrixA = -0x00010000,
                    matrixB = 0,
                    matrixC = 0,
                    matrixD = 0x00010000
                )
            )
            val info = Mp4AspectRatioPatcher.inspect(mp4)
            assertNotNull(info)
            assertTrue(info!!.hasNonRigidMatrix)
        } finally {
            mp4.delete()
        }
    }

    private fun buildSyntheticMp4(
        codedWidth: Int,
        codedHeight: Int,
        tkhdWidth: Int,
        tkhdHeight: Int,
        paspH: Int?,
        paspV: Int?,
        mdatPayload: ByteArray,
        matrixA: Int = 0x00010000,
        matrixB: Int = 0,
        matrixC: Int = 0,
        matrixD: Int = 0x00010000
    ): ByteArray {
        val paspBox = if (paspH != null && paspV != null) {
            box("pasp") {
                writeInt(paspH)
                writeInt(paspV)
            }
        } else {
            ByteArray(0)
        }
        val avc1Box = box("avc1") {
            write(ByteArray(24)) // reserved + data_ref + pre_defined
            writeShort(codedWidth)
            writeShort(codedHeight)
            write(ByteArray(50)) // resolution, frame_count, compressorname, depth, pre_defined
            write(paspBox)
        }
        val stsdBox = box("stsd") {
            writeInt(0) // version + flags
            writeInt(1) // entry_count
            write(avc1Box)
        }
        val stblBox = box("stbl") { write(stsdBox) }
        val minfBox = box("minf") { write(stblBox) }
        val hdlrBox = box("hdlr") {
            writeInt(0) // version + flags
            writeInt(0) // pre_defined
            writeBytes("vide")
            write(ByteArray(12))
        }
        val mdiaBox = box("mdia") {
            write(hdlrBox)
            write(minfBox)
        }
        val tkhdBox = box("tkhd") {
            writeInt(7) // version 0, flags 7
            writeInt(0) // creation_time
            writeInt(0) // modification_time
            writeInt(1) // track_id
            writeInt(0) // reserved
            writeInt(1000) // duration
            write(ByteArray(8)) // reserved
            writeShort(0) // layer
            writeShort(0) // alternate_group
            writeShort(0) // volume
            writeShort(0) // reserved
            writeInt(matrixA)
            writeInt(matrixB)
            writeInt(0) // u
            writeInt(matrixC)
            writeInt(matrixD)
            writeInt(0) // v
            writeInt(0) // tx
            writeInt(0) // ty
            writeInt(0x40000000) // w
            writeInt(tkhdWidth shl 16)
            writeInt(tkhdHeight shl 16)
        }
        val trakBox = box("trak") {
            write(tkhdBox)
            write(mdiaBox)
        }
        val moovBox = box("moov") { write(trakBox) }
        val ftypBox = box("ftyp") {
            writeBytes("isom")
            writeInt(512)
            writeBytes("isom")
        }
        val mdatBox = box("mdat") { write(mdatPayload) }
        return ByteArrayOutputStream().apply {
            write(ftypBox)
            write(moovBox)
            write(mdatBox)
        }.toByteArray()
    }

    private fun box(type: String, writePayload: DataOutputStream.() -> Unit): ByteArray {
        val payloadOut = ByteArrayOutputStream()
        DataOutputStream(payloadOut).use { it.writePayload() }
        val payload = payloadOut.toByteArray()
        val boxOut = ByteArrayOutputStream(payload.size + 8)
        DataOutputStream(boxOut).use {
            it.writeInt(payload.size + 8)
            it.writeBytes(type)
            it.write(payload)
        }
        return boxOut.toByteArray()
    }

    @OptIn(UnstableApi::class)
    @Test
    fun inspectDataSourceBuffersAdjacentBoxReadsToMinimizeOpenCalls() {
        val mp4Bytes = buildSyntheticMp4(
            codedWidth = 1440,
            codedHeight = 1080,
            tkhdWidth = 1920,
            tkhdHeight = 1080,
            paspH = 4,
            paspV = 3,
            mdatPayload = ByteArray(64)
        )
        var openCalls = 0
        val countingDataSource = object : BaseDataSource(/* isNetwork = */ false) {
            private var pos = 0
            private var remaining = 0
            private var openedUri: Uri? = null

            override fun open(dataSpec: DataSpec): Long {
                openCalls++
                openedUri = dataSpec.uri
                pos = dataSpec.position.toInt().coerceIn(0, mp4Bytes.size)
                val avail = mp4Bytes.size - pos
                remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    avail
                } else {
                    minOf(dataSpec.length.toInt(), avail)
                }
                return remaining.toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return C.RESULT_END_OF_INPUT
                val toCopy = minOf(length, remaining)
                System.arraycopy(mp4Bytes, pos, buffer, offset, toCopy)
                pos += toCopy
                remaining -= toCopy
                return toCopy
            }

            override fun getUri(): Uri? = openedUri

            override fun close() {
                remaining = 0
            }
        }

        val info = Mp4AspectRatioPatcher.inspect(
            dataSource = countingDataSource,
            uri = Uri.parse("vfiles-stream://synthetic"),
            fileLength = mp4Bytes.size.toLong()
        )
        assertNotNull(info)
        assertEquals(4L, info!!.paspHSpacing)
        assertEquals(3L, info.paspVSpacing)
        assertEquals(1920 shl 16, info.tkhdWidthFixed)
        assertEquals(1080 shl 16, info.tkhdHeightFixed)
        assertTrue(
            "Expected buffered reader to inspect synthetic MP4 in <= 2 opens, got $openCalls",
            openCalls <= 2
        )
    }
}
