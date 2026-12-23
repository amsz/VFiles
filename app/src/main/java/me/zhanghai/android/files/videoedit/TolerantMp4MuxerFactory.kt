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
import java.nio.ByteBuffer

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

        // Fast path: standard Annex-B sample (optional leading 0x00 padding followed by 00 00 01).
        if (startsWithAnnexBStartCode(inputBuffer)) {
            return AnnexBToAvccConverter.DEFAULT.process(inputBuffer, byteBufferAllocator)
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

        // Fallback 2: non-zero leading garbage before a valid Annex-B start code.
        val firstStartCode = findFirstAnnexBStartCode(inputBuffer)
        if (firstStartCode >= 0) {
            val skipped = firstStartCode - inputBuffer.position()
            Log.w(TAG, "Skipped $skipped leading non-Annex-B byte(s) before NAL start code")
            val sliced = inputBuffer.duplicate()
            sliced.position(firstStartCode)
            val out = AnnexBToAvccConverter.DEFAULT.process(sliced, byteBufferAllocator)
            inputBuffer.position(inputBuffer.limit())
            return out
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
internal class TolerantMp4MuxerFactory : Muxer.Factory {

    @Throws(MuxerException::class)
    override fun create(path: String): Muxer {
        val fos = try {
            FileOutputStream(path)
        } catch (e: FileNotFoundException) {
            throw MuxerException("Error creating file output stream", e)
        }
        val mp4Muxer = Mp4Muxer.Builder(SeekableMuxerOutput.of(fos))
            .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
            .setAttemptStreamableOutputEnabled(true)
            .build()
        return TolerantMp4Muxer(mp4Muxer, fos)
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
        private val fos: FileOutputStream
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
                    Log.w(
                        TAG,
                        "Dropping malformed non-key video sample #$droppedMalformedCount " +
                            "(size=${byteBuffer.remaining()}, ptsUs=${bufferInfo.presentationTimeUs})"
                    )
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
