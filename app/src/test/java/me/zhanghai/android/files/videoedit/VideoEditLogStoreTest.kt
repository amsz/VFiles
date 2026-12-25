/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import java8.nio.file.Paths
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
class VideoEditLogStoreTest {

    @get:Rule
    val appProviderRule = AppProviderRule()

    @Test
    fun writeLogCreatesUniqueFilesAndPrunesBeyondLimit() {
        val tempDir = createTempDirectory("vfiles_log_store_test_").toFile()
        try {
            val baseTime = LocalDateTime.of(2026, 12, 24, 18, 30, 0)
            val created = ArrayList<File>()
            for (i in 0 until 5) {
                val file = VideoEditLogStore.writeLogToDirectory(
                    logDir = tempDir,
                    operation = "merge",
                    outcome = "failed",
                    content = "log #$i",
                    now = baseTime.plusSeconds(i.toLong()),
                    maxFiles = 3
                )
                file.setLastModified(1_000_000L + i * 1_000L)
                created.add(file)
            }

            assertEquals(3, VideoEditLogStore.countLogFiles(tempDir))
            assertFalse(created[0].exists())
            assertFalse(created[1].exists())
            assertTrue(created[2].exists())
            assertTrue(created[3].exists())
            assertTrue(created[4].exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun writeLogHandlesSameSecondFilenameCollision() {
        val tempDir = createTempDirectory("vfiles_log_collision_").toFile()
        try {
            val sameTime = LocalDateTime.of(2026, 12, 24, 18, 30, 0)
            val first = VideoEditLogStore.writeLogToDirectory(
                logDir = tempDir,
                operation = "trimmed",
                outcome = "failed",
                content = "first",
                now = sameTime
            )
            val second = VideoEditLogStore.writeLogToDirectory(
                logDir = tempDir,
                operation = "trimmed",
                outcome = "failed",
                content = "second",
                now = sameTime
            )
            assertEquals("20261224_183000_trimmed_failed.log", first.name)
            assertEquals("20261224_183000_trimmed_failed_1.log", second.name)
            assertEquals(2, VideoEditLogStore.countLogFiles(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun diagnosticSessionTracksFallbackAndBuildsStructuredLog() {
        val sourcePath = Paths.get("/tmp/sample.mp4")
        val targetParent = Paths.get("/tmp")
        val request = VideoEditRequest.Trim(
            source = sourcePath,
            startMs = 1_000L,
            endMs = 15_000L,
            quickMode = true,
            quality = VideoQuality.MEDIUM
        )
        val session = VideoEditDiagnosticSession(
            request = request,
            sourcePaths = listOf(sourcePath),
            outputName = "sample.mp4",
            targetParent = targetParent
        )
        assertFalse(session.hasFallback)
        session.recordEvent("executeTrim started")
        session.recordFallback("trim_lossless", IOException("Non-rigid tkhd transform matrix"))
        assertTrue(session.hasFallback)

        val content = VideoEditLogStore.buildLogContent(
            session = session,
            outcome = "failed",
            elapsedMs = 4321L,
            sourceSummaries = listOf("[0] path=/tmp/sample.mp4 | size=1048576B | duration=20000ms"),
            error = IOException("Encoder failed"),
            now = LocalDateTime.of(2026, 12, 24, 18, 45, 0)
        )
        assertTrue(content.contains("Outcome: failed"))
        assertTrue(content.contains("ElapsedMs: 4321"))
        assertTrue(content.contains("Trim(startMs=1000, endMs=15000, quickMode=true, quality=MEDIUM)"))
        assertTrue(content.contains("FALLBACK (trim_lossless)"))
        assertTrue(content.contains("Encoder failed"))
    }
}
