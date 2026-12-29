/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

internal data class Mp4VideoAspectInfo(
    val paspHSpacing: Long = 0L,
    val paspVSpacing: Long = 0L,
    val tkhdWidthFixed: Int = 0,
    val tkhdHeightFixed: Int = 0,
    val stsdWidth: Int = 0,
    val stsdHeight: Int = 0,
    val hasNonRigidMatrix: Boolean = false
) {
    val hasExplicitPasp: Boolean
        get() = paspHSpacing > 0L && paspVSpacing > 0L

    fun effectivePixelWidthHeightRatio(formatPixelWidthHeightRatio: Float = 1f): Float {
        if (hasExplicitPasp && paspHSpacing != paspVSpacing) {
            return (paspHSpacing.toDouble() / paspVSpacing.toDouble()).toFloat()
        }
        if (formatPixelWidthHeightRatio.isFinite() &&
            formatPixelWidthHeightRatio > 0f &&
            abs(formatPixelWidthHeightRatio - 1f) > SAR_EPSILON
        ) {
            return formatPixelWidthHeightRatio
        }
        val tkhdSar = computeTkhdSar()
        if (tkhdSar != null && abs(tkhdSar - 1.0) > SAR_EPSILON) {
            return tkhdSar.toFloat()
        }
        return 1f
    }

    internal fun computeTkhdSar(): Double? {
        val tkhdW = (tkhdWidthFixed.toLong() and 0xFFFFFFFFL) / 65536.0
        val tkhdH = (tkhdHeightFixed.toLong() and 0xFFFFFFFFL) / 65536.0
        if (tkhdW <= 0.0 || tkhdH <= 0.0 || stsdWidth <= 0 || stsdHeight <= 0) {
            return null
        }
        val codedAspect = stsdWidth.toDouble() / stsdHeight.toDouble()
        val displayAspect = tkhdW / tkhdH
        val sar = displayAspect / codedAspect
        return sar.takeIf { it.isFinite() && it > 0.0 }
    }

    companion object {
        internal const val SAR_EPSILON = 0.001f
    }
}

internal data class Mp4AspectPatchTarget(
    val paspHSpacing: Long,
    val paspVSpacing: Long,
    val tkhdWidthFixed: Int,
    val tkhdHeightFixed: Int
)

/**
 * Inspects MP4/MOV video track aspect metadata (`pasp` pixel aspect ratio, `tkhd` display
 * dimensions, and `tkhd` transformation matrix) and patches remuxed MP4 files in-place without
 * changing any box sizes or chunk offsets.
 */
@OptIn(UnstableApi::class)
internal object Mp4AspectRatioPatcher {

    private const val BOX_MOOV = 0x6D6F6F76 // "moov"
    private const val BOX_TRAK = 0x7472616B // "trak"
    private const val BOX_TKHD = 0x746B6864 // "tkhd"
    private const val BOX_MDIA = 0x6D646961 // "mdia"
    private const val BOX_HDLR = 0x68646C72 // "hdlr"
    private const val BOX_MINF = 0x6D696E66 // "minf"
    private const val BOX_STBL = 0x7374626C // "stbl"
    private const val BOX_STSD = 0x73747364 // "stsd"
    private const val BOX_PASP = 0x70617370 // "pasp"
    private const val HANDLER_VIDE = 0x76696465 // "vide"

    private const val FIXED_ONE = 0x00010000
    private const val FIXED_NEG_ONE = -0x00010000

    private interface RandomReader {
        val length: Long
        fun readAt(offset: Long, buffer: ByteArray, length: Int): Int
    }

    private class FileRandomReader(private val raf: RandomAccessFile) : RandomReader {
        override val length: Long = raf.length()

        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
            if (offset < 0L || offset >= this.length || length <= 0) return 0
            raf.seek(offset)
            var total = 0
            while (total < length) {
                val read = raf.read(buffer, total, length - total)
                if (read <= 0) break
                total += read
            }
            return total
        }
    }

    private class DataSourceRandomReader(
        private val dataSource: DataSource,
        private val uri: Uri,
        override val length: Long,
        private val bufferSize: Int = 8 * 1024
    ) : RandomReader {
        private val cache = ByteArray(bufferSize)
        private var cacheStart = -1L
        private var cacheLen = 0

        override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
            if (offset < 0L || (this.length > 0L && offset >= this.length) || length <= 0) return 0
            val toRead = if (this.length > 0L) {
                minOf(length.toLong(), this.length - offset).toInt()
            } else {
                length
            }
            if (toRead <= 0) return 0

            var total = 0
            while (total < toRead) {
                val curOffset = offset + total
                if (cacheLen <= 0 || curOffset < cacheStart || curOffset >= cacheStart + cacheLen) {
                    val filled = refillCacheAt(curOffset)
                    if (filled <= 0) break
                }
                val cacheOffset = (curOffset - cacheStart).toInt()
                val copyLen = minOf(toRead - total, cacheLen - cacheOffset)
                System.arraycopy(cache, cacheOffset, buffer, total, copyLen)
                total += copyLen
            }
            return total
        }

        private fun refillCacheAt(startOffset: Long): Int {
            val targetFetch = if (this.length > 0L) {
                minOf(bufferSize.toLong(), this.length - startOffset).toInt()
            } else {
                bufferSize
            }
            if (targetFetch <= 0) {
                cacheStart = -1L
                cacheLen = 0
                return 0
            }
            dataSource.close()
            val specLength = if (this.length > 0L) targetFetch.toLong() else C.LENGTH_UNSET.toLong()
            val opened = dataSource.open(DataSpec(uri, startOffset, specLength))
            if (opened == 0L) {
                cacheStart = -1L
                cacheLen = 0
                return 0
            }
            val maxBytes = if (opened > 0L) minOf(targetFetch.toLong(), opened).toInt() else targetFetch
            var filled = 0
            while (filled < maxBytes) {
                val read = dataSource.read(cache, filled, maxBytes - filled)
                if (read == C.RESULT_END_OF_INPUT || read <= 0) break
                filled += read
            }
            cacheStart = startOffset
            cacheLen = filled
            return filled
        }
    }

    private data class BoxHeader(
        val type: Int,
        val startOffset: Long,
        val headerSize: Int,
        val endOffset: Long
    ) {
        val payloadOffset: Long get() = startOffset + headerSize
        val payloadSize: Long get() = endOffset - payloadOffset
    }

    fun inspect(file: File): Mp4VideoAspectInfo? {
        if (!file.isFile || file.length() < 8L) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                inspectReader(FileRandomReader(raf))
            }
        }.getOrNull()
    }

    fun inspect(dataSource: DataSource, uri: Uri, fileLength: Long): Mp4VideoAspectInfo? {
        if (fileLength in 0L..7L) return null
        return runCatching {
            inspectReader(DataSourceRandomReader(dataSource, uri, fileLength))
        }.getOrNull()
    }

    fun resolvePatchTarget(
        sourceInfo: Mp4VideoAspectInfo?,
        codedWidth: Int,
        codedHeight: Int,
        formatPixelWidthHeightRatio: Float
    ): Mp4AspectPatchTarget? {
        if (codedWidth <= 0 || codedHeight <= 0) return null

        val hSpacing: Long
        val vSpacing: Long
        when {
            sourceInfo != null && sourceInfo.hasExplicitPasp &&
                sourceInfo.paspHSpacing != sourceInfo.paspVSpacing -> {
                hSpacing = sourceInfo.paspHSpacing
                vSpacing = sourceInfo.paspVSpacing
            }
            formatPixelWidthHeightRatio.isFinite() &&
                formatPixelWidthHeightRatio > 0f &&
                abs(formatPixelWidthHeightRatio - 1f) > Mp4VideoAspectInfo.SAR_EPSILON -> {
                val (num, den) = rationalizeRatio(formatPixelWidthHeightRatio.toDouble())
                hSpacing = num
                vSpacing = den
            }
            sourceInfo != null -> {
                val tkhdSar = sourceInfo.computeTkhdSar()
                if (tkhdSar != null && abs(tkhdSar - 1.0) > Mp4VideoAspectInfo.SAR_EPSILON) {
                    val (num, den) = rationalizeRatio(tkhdSar)
                    hSpacing = num
                    vSpacing = den
                } else {
                    hSpacing = 1L
                    vSpacing = 1L
                }
            }
            else -> {
                hSpacing = 1L
                vSpacing = 1L
            }
        }

        if (hSpacing == vSpacing) {
            return null
        }

        val targetSar = hSpacing.toDouble() / vSpacing.toDouble()
        val expectedDisplayW = codedWidth.toDouble() * targetSar
        val expectedDisplayH = codedHeight.toDouble()

        val tkhdWFixed: Int
        val tkhdHFixed: Int
        val srcTkhdW = sourceInfo?.tkhdWidthFixed ?: 0
        val srcTkhdH = sourceInfo?.tkhdHeightFixed ?: 0
        val srcWDouble = (srcTkhdW.toLong() and 0xFFFFFFFFL) / 65536.0
        val srcHDouble = (srcTkhdH.toLong() and 0xFFFFFFFFL) / 65536.0
        val expectedAspect = expectedDisplayW / expectedDisplayH
        if (srcWDouble > 0.0 && srcHDouble > 0.0 &&
            abs((srcWDouble / srcHDouble) - expectedAspect) / expectedAspect <= 0.005
        ) {
            tkhdWFixed = srcTkhdW
            tkhdHFixed = srcTkhdH
        } else {
            tkhdWFixed = toFixed1616(expectedDisplayW)
            tkhdHFixed = toFixed1616(expectedDisplayH)
        }

        return Mp4AspectPatchTarget(
            paspHSpacing = hSpacing,
            paspVSpacing = vSpacing,
            tkhdWidthFixed = tkhdWFixed,
            tkhdHeightFixed = tkhdHFixed
        )
    }

    /**
     * Patches the video track's `pasp` and `tkhd` display width/height in-place.
     * Both boxes are fixed-size fields already emitted by Media3 `Mp4Muxer`, so no box sizes or
     * chunk offsets change.
     */
    @Throws(IOException::class)
    fun patchOutputFile(outputFile: File, target: Mp4AspectPatchTarget): Boolean {
        RandomAccessFile(outputFile, "rw").use { raf ->
            val reader = FileRandomReader(raf)
            val moov = findChildBox(reader, 0L, reader.length, BOX_MOOV) ?: return false
            var trakOffset = moov.payloadOffset
            while (trakOffset < moov.endOffset) {
                val box = readBoxHeader(reader, trakOffset, moov.endOffset) ?: break
                if (box.type == BOX_TRAK && isVideoTrack(reader, box)) {
                    var patchedPasp = false
                    var patchedTkhd = false

                    val tkhd = findChildBox(reader, box.payloadOffset, box.endOffset, BOX_TKHD)
                    if (tkhd != null) {
                        val dimsOffset = findTkhdDimensionsOffset(reader, tkhd)
                        if (dimsOffset != null) {
                            raf.seek(dimsOffset)
                            raf.writeInt(target.tkhdWidthFixed)
                            raf.writeInt(target.tkhdHeightFixed)
                            patchedTkhd = true
                        }
                    }

                    val paspPayloadOffset = findVideoPaspPayloadOffset(reader, box)
                    if (paspPayloadOffset != null) {
                        raf.seek(paspPayloadOffset)
                        raf.writeInt(target.paspHSpacing.toInt())
                        raf.writeInt(target.paspVSpacing.toInt())
                        patchedPasp = true
                    }

                    return patchedPasp && patchedTkhd
                }
                trakOffset = box.endOffset
            }
        }
        return false
    }

    internal fun rationalizeRatio(ratio: Double, maxDenom: Long = 65536L): Pair<Long, Long> {
        if (!ratio.isFinite() || ratio <= 0.0) return 1L to 1L
        var p0 = 0L
        var q0 = 1L
        var p1 = 1L
        var q1 = 0L
        var x = ratio
        for (step in 0 until 32) {
            val a = floor(x).toLong()
            val p2 = a * p1 + p0
            val q2 = a * q1 + q0
            if (q2 > maxDenom || p2 < 0L || q2 <= 0L) {
                break
            }
            p0 = p1
            q0 = q1
            p1 = p2
            q1 = q2
            if (p1 > 0L) {
                val approx = p1.toDouble() / q1.toDouble()
                if (abs(approx - ratio) / ratio <= 1e-5) {
                    return p1 to q1
                }
            }
            val frac = x - a
            if (frac < 1e-12) break
            x = 1.0 / frac
        }
        if (p1 > 0L && q1 > 0L) {
            return p1 to q1
        }
        val num = (ratio * maxDenom).roundToLong().coerceAtLeast(1L)
        val g = gcd(num, maxDenom)
        return (num / g) to (maxDenom / g)
    }

    private fun gcd(a: Long, b: Long): Long {
        var x = abs(a)
        var y = abs(b)
        while (y != 0L) {
            val t = x % y
            x = y
            y = t
        }
        return if (x == 0L) 1L else x
    }

    private fun toFixed1616(value: Double): Int =
        (value * 65536.0).roundToLong().coerceIn(65536L, 0x7FFFFFFFL).toInt()

    private fun inspectReader(reader: RandomReader): Mp4VideoAspectInfo? {
        val end = if (reader.length > 0L) reader.length else Long.MAX_VALUE
        val moov = findChildBox(reader, 0L, end, BOX_MOOV) ?: return null
        var offset = moov.payloadOffset
        while (offset < moov.endOffset) {
            val box = readBoxHeader(reader, offset, moov.endOffset) ?: break
            if (box.type == BOX_TRAK && isVideoTrack(reader, box)) {
                return inspectVideoTrack(reader, box)
            }
            offset = box.endOffset
        }
        return null
    }

    private fun inspectVideoTrack(reader: RandomReader, trak: BoxHeader): Mp4VideoAspectInfo {
        var tkhdW = 0
        var tkhdH = 0
        var hasNonRigidMatrix = false

        val tkhd = findChildBox(reader, trak.payloadOffset, trak.endOffset, BOX_TKHD)
        if (tkhd != null && tkhd.payloadSize in 84L..256L) {
            val buf = ByteArray(tkhd.payloadSize.toInt())
            if (reader.readAt(tkhd.payloadOffset, buf, buf.size) == buf.size) {
                val version = buf[0].toInt() and 0xFF
                val matrixOffset = if (version == 1) 52 else 40
                val dimsOffset = matrixOffset + 36
                if (dimsOffset + 8 <= buf.size) {
                    val a = readIntBE(buf, matrixOffset)
                    val b = readIntBE(buf, matrixOffset + 4)
                    val c = readIntBE(buf, matrixOffset + 12)
                    val d = readIntBE(buf, matrixOffset + 16)
                    hasNonRigidMatrix = !isStandardRotationMatrix(a, b, c, d)
                    tkhdW = readIntBE(buf, dimsOffset)
                    tkhdH = readIntBE(buf, dimsOffset + 4)
                }
            }
        }

        var stsdW = 0
        var stsdH = 0
        var paspH = 0L
        var paspV = 0L

        val mdia = findChildBox(reader, trak.payloadOffset, trak.endOffset, BOX_MDIA)
        val minf = mdia?.let { findChildBox(reader, it.payloadOffset, it.endOffset, BOX_MINF) }
        val stbl = minf?.let { findChildBox(reader, it.payloadOffset, it.endOffset, BOX_STBL) }
        val stsd = stbl?.let { findChildBox(reader, it.payloadOffset, it.endOffset, BOX_STSD) }
        if (stsd != null && stsd.payloadSize >= 16L) {
            val entryOffset = stsd.payloadOffset + 8L // version/flags (4) + entry_count (4)
            val entry = readBoxHeader(reader, entryOffset, stsd.endOffset)
            if (entry != null && entry.payloadSize >= 78L) {
                val visualHeader = ByteArray(78)
                if (reader.readAt(entry.payloadOffset, visualHeader, 78) == 78) {
                    stsdW = readUInt16BE(visualHeader, 24)
                    stsdH = readUInt16BE(visualHeader, 26)
                }
                val pasp = findChildBox(reader, entry.payloadOffset + 78L, entry.endOffset, BOX_PASP)
                if (pasp != null && pasp.payloadSize >= 8L) {
                    val paspBuf = ByteArray(8)
                    if (reader.readAt(pasp.payloadOffset, paspBuf, 8) == 8) {
                        paspH = readUInt32BE(paspBuf, 0)
                        paspV = readUInt32BE(paspBuf, 4)
                    }
                }
            }
        }

        return Mp4VideoAspectInfo(
            paspHSpacing = paspH,
            paspVSpacing = paspV,
            tkhdWidthFixed = tkhdW,
            tkhdHeightFixed = tkhdH,
            stsdWidth = stsdW,
            stsdHeight = stsdH,
            hasNonRigidMatrix = hasNonRigidMatrix
        )
    }

    private fun isStandardRotationMatrix(a: Int, b: Int, c: Int, d: Int): Boolean {
        if (a == 0 && b == 0 && c == 0 && d == 0) return true
        return (a == FIXED_ONE && b == 0 && c == 0 && d == FIXED_ONE) ||
            (a == 0 && b == FIXED_ONE && c == FIXED_NEG_ONE && d == 0) ||
            (a == FIXED_NEG_ONE && b == 0 && c == 0 && d == FIXED_NEG_ONE) ||
            (a == 0 && b == FIXED_NEG_ONE && c == FIXED_ONE && d == 0)
    }

    private fun isVideoTrack(reader: RandomReader, trak: BoxHeader): Boolean {
        val mdia = findChildBox(reader, trak.payloadOffset, trak.endOffset, BOX_MDIA) ?: return false
        val hdlr = findChildBox(reader, mdia.payloadOffset, mdia.endOffset, BOX_HDLR) ?: return false
        if (hdlr.payloadSize < 12L) return false
        val buf = ByteArray(12)
        if (reader.readAt(hdlr.payloadOffset, buf, 12) < 12) return false
        return readIntBE(buf, 8) == HANDLER_VIDE
    }

    private fun findTkhdDimensionsOffset(reader: RandomReader, tkhd: BoxHeader): Long? {
        if (tkhd.payloadSize < 84L) return null
        val verBuf = ByteArray(1)
        if (reader.readAt(tkhd.payloadOffset, verBuf, 1) < 1) return null
        val version = verBuf[0].toInt() and 0xFF
        val relOffset = if (version == 1) 88L else 76L
        if (relOffset + 8L > tkhd.payloadSize) return null
        return tkhd.payloadOffset + relOffset
    }

    private fun findVideoPaspPayloadOffset(reader: RandomReader, trak: BoxHeader): Long? {
        val mdia = findChildBox(reader, trak.payloadOffset, trak.endOffset, BOX_MDIA) ?: return null
        val minf = findChildBox(reader, mdia.payloadOffset, mdia.endOffset, BOX_MINF) ?: return null
        val stbl = findChildBox(reader, minf.payloadOffset, minf.endOffset, BOX_STBL) ?: return null
        val stsd = findChildBox(reader, stbl.payloadOffset, stbl.endOffset, BOX_STSD) ?: return null
        if (stsd.payloadSize < 16L) return null
        val entry = readBoxHeader(reader, stsd.payloadOffset + 8L, stsd.endOffset) ?: return null
        if (entry.payloadSize < 78L) return null
        val pasp = findChildBox(reader, entry.payloadOffset + 78L, entry.endOffset, BOX_PASP) ?: return null
        if (pasp.payloadSize < 8L) return null
        return pasp.payloadOffset
    }

    private fun findChildBox(
        reader: RandomReader,
        startOffset: Long,
        endOffset: Long,
        targetType: Int
    ): BoxHeader? {
        var offset = startOffset
        while (offset + 8L <= endOffset) {
            val header = readBoxHeader(reader, offset, endOffset) ?: return null
            if (header.type == targetType) return header
            if (header.endOffset <= offset) return null
            offset = header.endOffset
        }
        return null
    }

    private fun readBoxHeader(reader: RandomReader, offset: Long, parentEnd: Long): BoxHeader? {
        if (offset < 0L || offset + 8L > parentEnd) return null
        val headerBuf = ByteArray(8)
        if (reader.readAt(offset, headerBuf, 8) < 8) return null
        val size32 = readUInt32BE(headerBuf, 0)
        val type = readIntBE(headerBuf, 4)
        val headerSize: Int
        val boxSize: Long
        when (size32) {
            0L -> {
                headerSize = 8
                boxSize = parentEnd - offset
            }
            1L -> {
                if (offset + 16L > parentEnd) return null
                val extBuf = ByteArray(8)
                if (reader.readAt(offset + 8L, extBuf, 8) < 8) return null
                headerSize = 16
                boxSize = readInt64BE(extBuf, 0)
            }
            else -> {
                headerSize = 8
                boxSize = size32
            }
        }
        if (boxSize < headerSize) return null
        val endOffset = offset + boxSize
        if (endOffset > parentEnd || endOffset <= offset) return null
        return BoxHeader(
            type = type,
            startOffset = offset,
            headerSize = headerSize,
            endOffset = endOffset
        )
    }

    private fun readUInt16BE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or
            (buf[offset + 1].toInt() and 0xFF)

    private fun readIntBE(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun readUInt32BE(buf: ByteArray, offset: Int): Long =
        readIntBE(buf, offset).toLong() and 0xFFFFFFFFL

    private fun readInt64BE(buf: ByteArray, offset: Int): Long {
        val hi = readUInt32BE(buf, offset)
        val lo = readUInt32BE(buf, offset + 4)
        return (hi shl 32) or lo
    }
}
