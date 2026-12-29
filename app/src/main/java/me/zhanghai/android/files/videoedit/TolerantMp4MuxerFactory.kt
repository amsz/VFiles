/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.muxer.AnnexBToAvccConverter
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.ByteBufferAllocator
import androidx.media3.muxer.Mp4Muxer
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.MuxerException
import androidx.media3.muxer.MuxerUtil
import androidx.media3.muxer.SeekableMuxerOutput
import com.google.common.collect.ImmutableList
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.FileChannel

/**
 * Fault-tolerant [AnnexBToAvccConverter] for hardware MediaCodec encoders (such as MTK) that
 * occasionally emit H.264/HEVC samples without a strict leading Annex-B start code (`00 00 01` or
 * `00 00 00 01`), which otherwise causes Media3's default `AnnexBUtils` to abort with
 * `IllegalStateException("Invalid Nal units")`.
 */
@OptIn(UnstableApi::class)
internal object TolerantAnnexBToAvccConverter : AnnexBToAvccConverter {

    private const val TAG = "TolerantAnnexBToAvcc"

    override fun process(inputBuffer: ByteBuffer): ByteBuffer =
        process(inputBuffer, ByteBufferAllocator.DEFAULT)

    override fun process(
        inputBuffer: ByteBuffer,
        byteBufferAllocator: ByteBufferAllocator
    ): ByteBuffer {
        if (!inputBuffer.hasRemaining()) {
            return inputBuffer
        }

        // Primary path: single-pass Annex-B start-code scanner. Unlike Media3's default
        // AnnexBUtils.findNalUnits, this only splits on genuine 00 00 01 / 00 00 00 01 start codes
        // and never throws "Invalid Nal units" when a hardware encoder emits embedded 00 00 00 XX
        // (XX != 0x00, 0x01) bytes inside a NAL payload or leading non-zero bytes.
        val ranges = findAnnexBNalRanges(inputBuffer)
        if (ranges != null) {
            val nalCount = ranges.size / 2
            var totalSize = 0
            for (i in 0 until nalCount) {
                val start = ranges[i * 2]
                val end = ranges[i * 2 + 1]
                totalSize += 4 + (end - start)
            }
            val out = byteBufferAllocator.allocate(totalSize)
            val src = inputBuffer.duplicate()
            for (i in 0 until nalCount) {
                val start = ranges[i * 2]
                val end = ranges[i * 2 + 1]
                val len = end - start
                out.putInt(len)
                src.limit(end)
                src.position(start)
                out.put(src)
            }
            out.rewind()
            inputBuffer.position(inputBuffer.limit())
            return out
        }

        // Fallback 1: sample is already valid 4-byte length-prefixed AVCC.
        if (isValidAvccBuffer(inputBuffer)) {
            val size = inputBuffer.remaining()
            val out = byteBufferAllocator.allocate(size)
            val dup = inputBuffer.duplicate()
            out.put(dup)
            out.rewind()
            inputBuffer.position(inputBuffer.limit())
            return out
        }

        // Fallback 2: all-zero padding buffer.
        if (isAllZero(inputBuffer)) {
            inputBuffer.position(inputBuffer.limit())
            return byteBufferAllocator.allocate(0)
        }

        // Fallback 3: wrap raw payload as a single length-prefixed NAL unit instead of crashing.
        val size = inputBuffer.remaining()
        Log.w(TAG, "No Annex-B start code found in $size-byte video sample; wrapping as single NAL")
        val out = byteBufferAllocator.allocate(4 + size)
        out.putInt(size)
        val dup = inputBuffer.duplicate()
        out.put(dup)
        out.rewind()
        inputBuffer.position(inputBuffer.limit())
        return out
    }

    /**
     * Scans [buffer] for genuine Annex-B start codes (`00 00 01` or `00 00 00 01`) and returns a
     * flat `[start0, end0, start1, end1, ...]` int array of non-empty NAL payload ranges, or `null`
     * if no Annex-B start code exists in [buffer].
     */
    private fun findAnnexBNalRanges(buffer: ByteBuffer): IntArray? {
        val pos = buffer.position()
        val limit = buffer.limit()
        if (buffer.hasArray()) {
            val arr = buffer.array()
            val baseOffset = buffer.arrayOffset()
            return findAnnexBNalRangesArray(arr, baseOffset + pos, baseOffset + limit, baseOffset)
        }
        val firstStartCode = findNextThreeByteStartCodeBuffer(buffer, pos, limit)
        if (firstStartCode < 0) {
            return null
        }

        var ranges = IntArray(8)
        var count = 0
        var nalStart = firstStartCode + 3
        var searchFrom = nalStart

        while (searchFrom < limit) {
            val nextStartCode = findNextThreeByteStartCodeBuffer(buffer, searchFrom, limit)
            var nalEnd = if (nextStartCode >= 0) nextStartCode else limit
            if (nextStartCode >= 0) {
                // Strip leading zero bytes belonging to a 4-byte start code (00 00 00 01) or
                // Annex-B trailing_zero_8bits padding immediately preceding the next start code.
                while (nalEnd > nalStart && buffer.get(nalEnd - 1).toInt() == 0) {
                    nalEnd--
                }
            }
            if (nalEnd > nalStart) {
                if (count + 2 > ranges.size) {
                    ranges = ranges.copyOf(ranges.size * 2)
                }
                ranges[count++] = nalStart
                ranges[count++] = nalEnd
            }
            if (nextStartCode < 0) {
                break
            }
            nalStart = nextStartCode + 3
            searchFrom = nalStart
        }

        return if (count > 0) ranges.copyOf(count) else null
    }

    private fun findAnnexBNalRangesArray(
        arr: ByteArray,
        fromIdx: Int,
        limitIdx: Int,
        baseOffset: Int
    ): IntArray? {
        val firstStartCode = findNextThreeByteStartCodeArray(arr, fromIdx, limitIdx)
        if (firstStartCode < 0) {
            return null
        }

        var ranges = IntArray(8)
        var count = 0
        var nalStart = firstStartCode + 3
        var searchFrom = nalStart

        while (searchFrom < limitIdx) {
            val nextStartCode = findNextThreeByteStartCodeArray(arr, searchFrom, limitIdx)
            var nalEnd = if (nextStartCode >= 0) nextStartCode else limitIdx
            if (nextStartCode >= 0) {
                while (nalEnd > nalStart && arr[nalEnd - 1].toInt() == 0) {
                    nalEnd--
                }
            }
            if (nalEnd > nalStart) {
                if (count + 2 > ranges.size) {
                    ranges = ranges.copyOf(ranges.size * 2)
                }
                ranges[count++] = nalStart - baseOffset
                ranges[count++] = nalEnd - baseOffset
            }
            if (nextStartCode < 0) {
                break
            }
            nalStart = nextStartCode + 3
            searchFrom = nalStart
        }

        return if (count > 0) ranges.copyOf(count) else null
    }

    /**
     * 3-byte skip scan for `00 00 01` on a backing [ByteArray]. Any non-{0,1} byte at `i+2`
     * allows safely skipping 3 bytes at once, avoiding ~65%+ of byte reads on compressed streams.
     */
    private fun findNextThreeByteStartCodeArray(arr: ByteArray, from: Int, limit: Int): Int {
        var i = from
        val last = limit - 3
        while (i <= last) {
            val b2 = arr[i + 2].toInt()
            if (b2 == 1) {
                if (arr[i].toInt() == 0 && arr[i + 1].toInt() == 0) {
                    return i
                }
                i += 3
            } else if (b2 == 0) {
                i += if (arr[i + 1].toInt() == 0) 1 else 2
            } else {
                i += 3
            }
        }
        return -1
    }

    private fun findNextThreeByteStartCodeBuffer(buffer: ByteBuffer, from: Int, limit: Int): Int {
        var i = from
        val last = limit - 3
        while (i <= last) {
            val b2 = buffer.get(i + 2).toInt()
            if (b2 == 1) {
                if (buffer.get(i).toInt() == 0 && buffer.get(i + 1).toInt() == 0) {
                    return i
                }
                i += 3
            } else if (b2 == 0) {
                i += if (buffer.get(i + 1).toInt() == 0) 1 else 2
            } else {
                i += 3
            }
        }
        return -1
    }

    private fun isAllZero(buffer: ByteBuffer): Boolean {
        for (i in buffer.position() until buffer.limit()) {
            if (buffer.get(i).toInt() != 0) return false
        }
        return true
    }

    internal fun startsWithAnnexBStartCode(buffer: ByteBuffer): Boolean {
        val pos = buffer.position()
        val limit = buffer.limit()
        var i = pos
        while (i < limit) {
            val b = buffer.get(i).toInt() and 0xFF
            if (b == 0) {
                i++
                continue
            }
            return b == 1 && (i - pos) >= 2
        }
        // All-zero buffer: AnnexBToAvccConverter.DEFAULT handles it without throwing.
        return true
    }

    internal fun isValidAvccBuffer(buffer: ByteBuffer): Boolean {
        val pos = buffer.position()
        val limit = buffer.limit()
        if (limit - pos < 5) return false
        var offset = pos
        var nalCount = 0
        while (offset < limit) {
            if (offset + 4 > limit) return false
            val nalLen = ((buffer.get(offset).toInt() and 0xFF) shl 24) or
                ((buffer.get(offset + 1).toInt() and 0xFF) shl 16) or
                ((buffer.get(offset + 2).toInt() and 0xFF) shl 8) or
                (buffer.get(offset + 3).toInt() and 0xFF)
            if (nalLen <= 0 || offset + 4L + nalLen.toLong() > limit.toLong()) {
                return false
            }
            offset += 4 + nalLen
            nalCount++
        }
        return nalCount > 0 && offset == limit
    }

    internal fun findFirstAnnexBStartCode(buffer: ByteBuffer): Int {
        val pos = buffer.position()
        val limit = buffer.limit()
        var i = pos
        while (i + 3 <= limit) {
            if (buffer.get(i).toInt() == 0 &&
                buffer.get(i + 1).toInt() == 0 &&
                buffer.get(i + 2).toInt() == 1
            ) {
                return if (i > pos && buffer.get(i - 1).toInt() == 0) i - 1 else i
            }
            i++
        }
        return -1
    }

    internal fun isUnrecoverableNonKeySample(buffer: ByteBuffer, flags: Int): Boolean {
        if (!buffer.hasRemaining()) return false
        if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) return false
        if (startsWithAnnexBStartCode(buffer)) return false
        if (isValidAvccBuffer(buffer)) return false
        return findFirstAnnexBStartCode(buffer) < 0
    }
}

/**
 * [Muxer.Factory] backed by Media3 [Mp4Muxer] with [TolerantAnnexBToAvccConverter], preserving
 * full `InAppMp4Muxer` capabilities (streamable `moov`, >4GB `co64`, B-frames, orientation &
 * container metadata) while preventing `Invalid Nal units` aborts on quirky hardware encoders.
 */
@OptIn(UnstableApi::class)
internal class TolerantMp4MuxerFactory(
    private val streamableOutput: Boolean = true,
    private val onWarning: ((String) -> Unit)? = null
) : Muxer.Factory {

    @Throws(MuxerException::class)
    override fun create(path: String): Muxer {
        val fos = try {
            FileOutputStream(path)
        } catch (e: FileNotFoundException) {
            throw MuxerException("Error creating file output stream", e)
        }
        val mp4Muxer = Mp4Muxer.Builder(BufferedSeekableMuxerOutput(fos))
            .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
            .setAttemptStreamableOutputEnabled(streamableOutput)
            .build()
        return TolerantMp4Muxer(mp4Muxer, fos, onWarning)
    }

    override fun getSupportedSampleMimeTypes(trackType: @C.TrackType Int): ImmutableList<String> =
        when (trackType) {
            C.TRACK_TYPE_VIDEO -> Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES
            C.TRACK_TYPE_AUDIO -> Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
            else -> ImmutableList.of()
        }

    override fun supportsWritingNegativeTimestampsInEditList(): Boolean = true

    private class TolerantMp4Muxer(
        private val mp4Muxer: Mp4Muxer,
        private val fos: FileOutputStream,
        private val onWarning: ((String) -> Unit)?
    ) : Muxer {

        private val annexBTrackIds = HashSet<Int>(2)
        private var droppedMalformedCount = 0

        @Throws(MuxerException::class)
        override fun addTrack(format: Format): Int {
            val trackId = mp4Muxer.addTrack(format)
            val mime = format.sampleMimeType
            if (MimeTypes.isVideo(mime)) {
                mp4Muxer.addMetadataEntry(Mp4OrientationData(format.rotationDegrees))
                if (mime == MimeTypes.VIDEO_H264 || mime == MimeTypes.VIDEO_H265) {
                    annexBTrackIds.add(trackId)
                }
            }
            return trackId
        }

        @Throws(MuxerException::class)
        override fun writeSampleData(
            trackId: Int,
            byteBuffer: ByteBuffer,
            bufferInfo: BufferInfo
        ) {
            if (trackId in annexBTrackIds &&
                TolerantAnnexBToAvccConverter.isUnrecoverableNonKeySample(byteBuffer, bufferInfo.flags)
            ) {
                droppedMalformedCount++
                if (droppedMalformedCount <= 5) {
                    val msg = "Dropping malformed non-key video sample #$droppedMalformedCount " +
                        "(size=${byteBuffer.remaining()}, ptsUs=${bufferInfo.presentationTimeUs})"
                    Log.w(TAG, msg)
                    onWarning?.invoke(msg)
                }
                return
            }
            mp4Muxer.writeSampleData(trackId, byteBuffer, bufferInfo)
        }

        override fun addMetadataEntry(metadataEntry: Metadata.Entry) {
            if (MuxerUtil.isMetadataSupported(metadataEntry)) {
                mp4Muxer.addMetadataEntry(metadataEntry)
            }
        }

        @Throws(MuxerException::class)
        override fun close() {
            try {
                mp4Muxer.close()
            } finally {
                runCatching { fos.close() }
            }
        }

        companion object {
            private const val TAG = "TolerantMp4Muxer"
        }
    }
}

/**
 * Buffered [SeekableMuxerOutput] backed by a single reusable Direct [ByteBuffer] (default 512 KiB).
 *
 * Media3's `SeekableMuxerOutput.of(fos)` delegates every single audio/video sample directly to an
 * unbuffered [FileChannel], generating hundreds of thousands of `lseek`/`write` syscalls and ART
 * temporary direct-buffer copies per hour of video. This wrapper coalesces contiguous sequential
 * writes (which make up >99.9% of `mdat` writes) while staying byte-for-byte identical to
 * `SeekableMuxerOutput.of(fos)` across random seeks, overwrites, and `truncate()`.
 */
@OptIn(UnstableApi::class)
internal class BufferedSeekableMuxerOutput(
    private val fos: FileOutputStream,
    private val bufferCapacity: Int = DEFAULT_BUFFER_CAPACITY
) : SeekableMuxerOutput {

    init {
        require(bufferCapacity > 0) { "bufferCapacity must be positive: $bufferCapacity" }
    }

    private val channel: FileChannel = fos.channel
    private val buffer: ByteBuffer = ByteBuffer.allocateDirect(bufferCapacity)
    private var logicalPosition: Long = channel.position()
    private var flushedFileSize: Long = channel.size()
    private var channelPosition: Long = logicalPosition
    private var bufStartPosition: Long = -1L
    private var bufLength: Int = 0
    private var closed: Boolean = false

    @Throws(IOException::class)
    override fun write(src: ByteBuffer): Int {
        ensureOpen()
        val totalToWrite = src.remaining()
        if (totalToWrite == 0) return 0

        if (bufLength > 0 && logicalPosition != bufStartPosition + bufLength) {
            flushBuffer()
        }
        if (totalToWrite >= bufferCapacity) {
            flushBuffer()
            writeDirectlyToChannel(src)
            return totalToWrite
        }
        if (bufLength > 0 && bufLength + totalToWrite > bufferCapacity) {
            flushBuffer()
        }
        if (bufLength == 0) {
            bufStartPosition = logicalPosition
        }
        buffer.limit(bufLength + totalToWrite)
        buffer.position(bufLength)
        buffer.put(src)
        bufLength += totalToWrite
        logicalPosition += totalToWrite
        if (bufLength == bufferCapacity) {
            flushBuffer()
        }
        return totalToWrite
    }

    @Throws(IOException::class)
    override fun getPosition(): Long {
        ensureOpen()
        return logicalPosition
    }

    @Throws(IOException::class)
    override fun setPosition(position: Long) {
        ensureOpen()
        require(position >= 0L) { "Negative position: $position" }
        logicalPosition = position
    }

    @Throws(IOException::class)
    override fun getSize(): Long {
        ensureOpen()
        return if (bufLength > 0) {
            maxOf(flushedFileSize, bufStartPosition + bufLength)
        } else {
            flushedFileSize
        }
    }

    @Throws(IOException::class)
    override fun truncate(size: Long) {
        ensureOpen()
        require(size >= 0L) { "Negative size: $size" }
        flushBuffer()
        channel.truncate(size)
        flushedFileSize = minOf(flushedFileSize, size)
        if (logicalPosition > size) {
            logicalPosition = size
        }
        channelPosition = channel.position()
    }

    override fun isOpen(): Boolean = !closed && channel.isOpen

    @Throws(IOException::class)
    override fun close() {
        if (closed) return
        var error: Throwable? = null
        try {
            flushBuffer()
        } catch (t: Throwable) {
            error = t
        } finally {
            closed = true
            try {
                fos.close()
            } catch (t: Throwable) {
                if (error != null) {
                    error.addSuppressed(t)
                } else {
                    error = t
                }
            }
        }
        if (error != null) {
            if (error is IOException) throw error
            throw IOException("Failed to close buffered muxer output", error)
        }
    }

    @Throws(IOException::class)
    private fun flushBuffer() {
        if (bufLength <= 0) return
        if (channelPosition != bufStartPosition) {
            channel.position(bufStartPosition)
            channelPosition = bufStartPosition
        }
        buffer.limit(bufLength)
        buffer.position(0)
        while (buffer.hasRemaining()) {
            val written = channel.write(buffer)
            if (written <= 0) {
                throw IOException("Failed to flush buffered muxer output")
            }
        }
        val endPos = bufStartPosition + bufLength
        channelPosition = endPos
        if (endPos > flushedFileSize) {
            flushedFileSize = endPos
        }
        bufStartPosition = -1L
        bufLength = 0
    }

    @Throws(IOException::class)
    private fun writeDirectlyToChannel(src: ByteBuffer) {
        val startPos = logicalPosition
        if (channelPosition != startPos) {
            channel.position(startPos)
            channelPosition = startPos
        }
        var totalWritten = 0L
        while (src.hasRemaining()) {
            val written = channel.write(src)
            if (written <= 0) {
                throw IOException("Failed to write direct chunk to FileChannel")
            }
            totalWritten += written
        }
        val endPos = startPos + totalWritten
        channelPosition = endPos
        logicalPosition = endPos
        if (endPos > flushedFileSize) {
            flushedFileSize = endPos
        }
    }

    @Throws(IOException::class)
    private fun ensureOpen() {
        if (closed) {
            throw ClosedChannelException()
        }
    }

    companion object {
        const val DEFAULT_BUFFER_CAPACITY: Int = 512 * 1024
    }
}
