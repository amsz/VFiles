/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java8.nio.file.Paths
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class FileJobTempCleanupTest {
    @get:Rule
    val appProviderRule = AppProviderRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cleanupOrphanedRemovesVideoEditCacheDirsAndRegisteredTempTargets() {
        val cacheDir = tempFolder.newFolder("cache")
        val orphanDir = File(cacheDir, "video_edit_12345").apply { mkdirs() }
        File(orphanDir, "output.mp4").writeText("partial")
        val keepDir = File(cacheDir, "image_cache").apply { mkdirs() }
        val keepFile = File(keepDir, "thumb.jpg").apply { writeText("ok") }

        val targetDir = tempFolder.newFolder("target")
        val orphanTemp = File(targetDir, ".clip.mp4.vfiles_tmp_1").apply { writeText("tmp") }
        val unregisteredTemp = File(targetDir, ".clip.mp4.vfiles_tmp_2").apply { writeText("keep") }
        val orphanPath = Paths.get(orphanTemp.toURI())
        val unregisteredPath = Paths.get(unregisteredTemp.toURI())

        FileJobTempCleanup.registerTempFile(orphanPath)
        FileJobTempCleanup.registerTempFile(unregisteredPath)
        FileJobTempCleanup.unregisterTempFile(unregisteredPath)

        FileJobTempCleanup.cleanupOrphaned(cacheDir)

        assertFalse(orphanDir.exists())
        assertTrue(keepFile.exists())
        assertFalse(orphanTemp.exists())
        assertTrue(unregisteredTemp.exists())
    }
}
