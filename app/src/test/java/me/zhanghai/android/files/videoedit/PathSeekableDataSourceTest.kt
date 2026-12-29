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
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Paths
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.min

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class PathSeekableDataSourceTest {

    @get:Rule
    val appProviderRule = AppProviderRule()

    private class InMemorySeekableByteChannel(
        private val bytes: ByteArray
    ) : SeekableByteChannel {
        private var pos = 0L
        private var open = true
        var readCalls = 0
        var closeCalls = 0

        override fun isOpen(): Boolean = open

        override fun close() {
            if (open) {
                open = false
                closeCalls++
            }
        }

        override fun read(dst: ByteBuffer): Int {
            readCalls++
            if (pos >= bytes.size) return -1
            val count = min(dst.remaining(), (bytes.size - pos).toInt())
            dst.put(bytes, pos.toInt(), count)
            pos += count
            return count
        }

        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()

        override fun position(): Long = pos

        override fun position(newPosition: Long): SeekableByteChannel {
            pos = newPosition
            return this
        }

        override fun size(): Long = bytes.size.toLong()

        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
    }

    @Test
    fun coalescesSmallReadsAndReusesChannelAcrossSeeks() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        var openCount = 0
        lateinit var channel: InMemorySeekableByteChannel
        val ds = PathSeekableDataSource(
            path = Paths.get("/virtual/test.mp4"),
            bufferSize = 256,
            keepChannelOpenOnClose = true,
            channelOpener = {
                openCount++
                InMemorySeekableByteChannel(payload).also { channel = it }
            }
        )
        val uri = Uri.parse("vfiles-stream://test")
        try {
            val len = ds.open(DataSpec(uri))
            assertEquals(1024L, len)
            assertEquals(1, openCount)

            // Several small reads within the first 256-byte buffer should only trigger 1 channel read.
            val chunk1 = ByteArray(16)
            assertEquals(16, ds.read(chunk1, 0, 16))
            assertArrayEquals(payload.copyOfRange(0, 16), chunk1)

            val chunk2 = ByteArray(64)
            assertEquals(64, ds.read(chunk2, 0, 64))
            assertArrayEquals(payload.copyOfRange(16, 80), chunk2)
            assertEquals(1, channel.readCalls)

            // Close and reopen at another offset within the same buffer -> zero extra channel opens or reads.
            ds.close()
            assertTrue(channel.isOpen)
            assertEquals(1024L - 100L, ds.open(DataSpec(uri, 100L, C.LENGTH_UNSET.toLong())))
            val chunk3 = ByteArray(32)
            assertEquals(32, ds.read(chunk3, 0, 32))
            assertArrayEquals(payload.copyOfRange(100, 132), chunk3)
            assertEquals(1, openCount)
            assertEquals(1, channel.readCalls)

            // Seek far ahead (outside buffer) -> still 1 channel open, triggers 1 more refill read.
            ds.close()
            assertEquals(100L, ds.open(DataSpec(uri, 900L, 100L)))
            val tail = ByteArray(100)
            var offset = 0
            while (offset < tail.size) {
                val n = ds.read(tail, offset, tail.size - offset)
                assertTrue(n > 0)
                offset += n
            }
            assertArrayEquals(payload.copyOfRange(900, 1000), tail)
            assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(8), 0, 8))
            assertEquals(1, openCount)
            assertEquals(2, channel.readCalls)
        } finally {
            ds.release()
        }
        assertFalse(channel.isOpen)
        assertEquals(1, channel.closeCalls)
    }

    @Test
    fun closesChannelOnCloseWhenKeepOpenIsFalse() {
        val payload = ByteArray(64) { it.toByte() }
        lateinit var channel: InMemorySeekableByteChannel
        val ds = PathSeekableDataSource(
            path = Paths.get("/virtual/test2.mp4"),
            bufferSize = 32,
            keepChannelOpenOnClose = false,
            channelOpener = {
                InMemorySeekableByteChannel(payload).also { channel = it }
            }
        )
        ds.open(DataSpec(Uri.parse("vfiles-stream://test2")))
        val buf = ByteArray(10)
        assertEquals(10, ds.read(buf, 0, 10))
        ds.close()
        assertFalse(channel.isOpen)
        assertEquals(1, channel.closeCalls)
    }

    @Test(expected = IOException::class)
    fun rejectsOutOfBoundsSeekPosition() {
        val ds = PathSeekableDataSource(
            path = Paths.get("/virtual/test3.mp4"),
            bufferSize = 32,
            channelOpener = { InMemorySeekableByteChannel(ByteArray(16)) }
        )
        try {
            ds.open(DataSpec(Uri.parse("vfiles-stream://test3"), 32L, C.LENGTH_UNSET.toLong()))
        } finally {
            ds.release()
        }
    }

    @Test
    fun managedFactoryReusesChannelPerDataSourceAndReleasesAllOnClose() {
        val payload = ByteArray(512) { (it * 3 + 1).toByte() }
        val path = Paths.get("/virtual/remote_clip.mp4")
        val uri = Uri.parse("vfiles-stream://remote_clip")
        val openedChannels = mutableListOf<InMemorySeekableByteChannel>()
        val unusedFallback = DataSource.Factory {
            throw AssertionError("Fallback factory should not be called for mapped URI")
        }

        val factory = PathSeekableDataSource.managedFactoryFor(
            uriToPath = mapOf(uri to path),
            fallbackFactory = unusedFallback,
            bufferSize = 128,
            channelOpener = {
                InMemorySeekableByteChannel(payload).also { openedChannels.add(it) }
            }
        )

        val ds1 = factory.createDataSource()
        val ds2 = factory.createDataSource()
        try {
            // Multiple seeks on ds1 should reuse a single underlying SeekableByteChannel.
            ds1.open(DataSpec(uri, 0L, 32L))
            val a = ByteArray(32)
            assertEquals(32, ds1.read(a, 0, 32))
            assertArrayEquals(payload.copyOfRange(0, 32), a)
            ds1.close()

            ds1.open(DataSpec(uri, 256L, 32L))
            val b = ByteArray(32)
            assertEquals(32, ds1.read(b, 0, 32))
            assertArrayEquals(payload.copyOfRange(256, 288), b)
            ds1.close()

            assertEquals("Single reader seeks should open only 1 channel", 1, openedChannels.size)
            assertTrue("Channel should stay open until factory.close()", openedChannels[0].isOpen)

            // A second independent DataSource gets its own channel so concurrent readers never race.
            ds2.open(DataSpec(uri, 100L, 16L))
            val c = ByteArray(16)
            assertEquals(16, ds2.read(c, 0, 16))
            assertArrayEquals(payload.copyOfRange(100, 116), c)
            ds2.close()

            assertEquals("Independent reader should have its own channel", 2, openedChannels.size)
            assertTrue(openedChannels[1].isOpen)
        } finally {
            factory.close()
        }

        assertTrue(
            "All underlying channels must be closed on factory.close()",
            openedChannels.all { !it.isOpen && it.closeCalls == 1 }
        )
    }
}
