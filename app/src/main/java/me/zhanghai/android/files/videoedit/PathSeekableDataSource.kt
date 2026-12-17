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
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Media3 [DataSource] backed by a NIO [SeekableByteChannel] with a read-ahead buffer.
 *
 * Designed for streaming remote [Path]s (e.g. SMB/NAS) directly into [Mp4LosslessRemuxer] and
 * Media3 `Transformer` without downloading the whole file to local storage:
 * - Coalesces many small extractor reads into large sequential reads (default 512 KiB).
 * - Optionally keeps the underlying [SeekableByteChannel] open across [close]/[open] seeks
 *   (when [keepChannelOpenOnClose] is true) so MP4 seeks do not re-open remote SMB handles.
 */
@OptIn(UnstableApi::class)
class PathSeekableDataSource(
    private val path: Path,
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
    private val keepChannelOpenOnClose: Boolean = false,
    private val channelOpener: (Path) -> SeekableByteChannel = {
        it.newByteChannel(StandardOpenOption.READ)
    }
) : BaseDataSource(/* isNetwork = */ !path.isLinuxPath) {

    init {
        require(bufferSize > 0) { "bufferSize must be positive: $bufferSize" }
    }

    private var channel: SeekableByteChannel? = null
    private var fileSize: Long = C.LENGTH_UNSET.toLong()
    private var openedUri: Uri? = null
    private var opened = false

    private val buffer = ByteArray(bufferSize)
    private var bufferStartPos = -1L
    private var bufferLength = 0

    private var currentPos = 0L
    private var bytesRemaining = 0L

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        transferInitializing(dataSpec)

        val ch = ensureChannelOpen()
        if (fileSize < 0L) {
            fileSize = ch.size()
        }
        val startPos = dataSpec.position
        if (startPos < 0L || startPos > fileSize) {
            throw IOException("Seek position $startPos out of bounds for size $fileSize")
        }

        currentPos = startPos
        val available = fileSize - startPos
        bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            available
        } else {
            min(dataSpec.length, available)
        }

        opened = true
        transferStarted(dataSpec)
        return bytesRemaining
    }

    @Throws(IOException::class)
    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val toRead = min(length.toLong(), bytesRemaining).toInt()
        if (!isPositionBuffered(currentPos)) {
            val filled = refillBufferAt(currentPos)
            if (filled <= 0) {
                bytesRemaining = 0L
                return C.RESULT_END_OF_INPUT
            }
        }

        val bufOffset = (currentPos - bufferStartPos).toInt()
        val copyLen = min(toRead, bufferLength - bufOffset)
        System.arraycopy(buffer, bufOffset, target, offset, copyLen)
        currentPos += copyLen
        bytesRemaining -= copyLen
        bytesTransferred(copyLen)
        return copyLen
    }

    override fun getUri(): Uri? = openedUri

    @Throws(IOException::class)
    override fun close() {
        val wasOpened = opened
        opened = false
        openedUri = null
        try {
            if (!keepChannelOpenOnClose) {
                closeChannelInternal()
            }
        } finally {
            if (wasOpened) {
                transferEnded()
            }
        }
    }

    /**
     * Releases the underlying [SeekableByteChannel]. Required when [keepChannelOpenOnClose] is true.
     */
    fun release() {
        runCatching { close() }
        runCatching { closeChannelInternal() }
    }

    @Throws(IOException::class)
    private fun ensureChannelOpen(): SeekableByteChannel {
        channel?.let { return it }
        val openedChannel = channelOpener(path)
        channel = openedChannel
        return openedChannel
    }

    private fun isPositionBuffered(pos: Long): Boolean =
        bufferLength > 0 && pos >= bufferStartPos && pos < bufferStartPos + bufferLength

    @Throws(IOException::class)
    private fun refillBufferAt(pos: Long): Int {
        val ch = ensureChannelOpen()
        ch.position(pos)
        val maxToRead = if (fileSize > pos) {
            min(buffer.size.toLong(), fileSize - pos).toInt()
        } else {
            buffer.size
        }
        val byteBuffer = ByteBuffer.wrap(buffer, 0, maxToRead)
        var totalRead = 0
        while (byteBuffer.hasRemaining()) {
            val n = ch.read(byteBuffer)
            if (n < 0) break
            if (n == 0) break
            totalRead += n
        }
        bufferStartPos = pos
        bufferLength = totalRead
        return totalRead
    }

    private fun closeChannelInternal() {
        val ch = channel
        channel = null
        fileSize = C.LENGTH_UNSET.toLong()
        bufferStartPos = -1L
        bufferLength = 0
        if (ch != null) {
            runCatching { ch.close() }
        }
    }

    companion object {
        const val DEFAULT_BUFFER_SIZE: Int = 512 * 1024

        fun factoryFor(
            uriToPath: Map<Uri, Path>,
            fallbackFactory: DataSource.Factory,
            bufferSize: Int = DEFAULT_BUFFER_SIZE
        ): DataSource.Factory = DataSource.Factory {
            RoutingPathDataSource(uriToPath, fallbackFactory, bufferSize)
        }
    }
}

/**
 * Routes [DataSpec] URIs present in [uriToPath] to a buffered [PathSeekableDataSource] and
 * delegates any other URI to [fallbackFactory].
 */
@OptIn(UnstableApi::class)
private class RoutingPathDataSource(
    private val uriToPath: Map<Uri, Path>,
    private val fallbackFactory: DataSource.Factory,
    private val bufferSize: Int
) : DataSource {

    private var active: DataSource? = null
    private var activeUri: Uri? = null
    private val listeners = mutableListOf<androidx.media3.datasource.TransferListener>()

    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
        listeners.add(transferListener)
        active?.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        val path = uriToPath[dataSpec.uri]
        val ds = if (path != null) {
            PathSeekableDataSource(
                path = path,
                bufferSize = bufferSize,
                keepChannelOpenOnClose = false
            )
        } else {
            fallbackFactory.createDataSource()
        }
        listeners.forEach { ds.addTransferListener(it) }
        active = ds
        activeUri = dataSpec.uri
        return ds.open(dataSpec)
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val ds = active ?: throw IOException("DataSource not opened")
        return ds.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = active?.uri ?: activeUri

    @Throws(IOException::class)
    override fun close() {
        val ds = active
        active = null
        activeUri = null
        ds?.close()
    }
}
