/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import android.os.Environment
import java8.nio.file.Paths
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.test.AppProviderRule
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.net.URI

@RunWith(RobolectricTestRunner::class)
class TrashManagerTest {
    @get:Rule
    val appProviderRule = AppProviderRule()

    private lateinit var externalRoot: File
    private lateinit var testDir: File

    @Before
    fun setUp() {
        externalRoot = Environment.getExternalStorageDirectory()
        externalRoot.mkdirs()
        testDir = File(externalRoot, "TrashManagerTestDir").apply {
            deleteRecursively()
            mkdirs()
        }
        File(externalRoot, ".VFilesTrash").deleteRecursively()
        application.getExternalFilesDirs(null).filterNotNull().forEach {
            File(it, ".VFilesTrash").deleteRecursively()
        }
        File(application.filesDir, ".VFilesTrash").deleteRecursively()
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
        File(externalRoot, ".VFilesTrash").deleteRecursively()
        application.getExternalFilesDirs(null).filterNotNull().forEach {
            File(it, ".VFilesTrash").deleteRecursively()
        }
        File(application.filesDir, ".VFilesTrash").deleteRecursively()
    }

    @Test
    fun moveMediaFileToTrashUsesSameVolumeHidesFromMediaStoreAndRestores() = runBlocking {
        val photo = File(testDir, "IMG_001.jpg").apply { writeText("fake-jpeg-bytes") }

        val moved = TrashManager.moveToTrash(listOf(Paths.get(photo.toURI())))

        assertEquals(1, moved.size)
        val item = moved.single()
        val expectedTrashRoot = File(externalRoot, ".VFilesTrash")
        val trashedFile = File(item.trashedPath)

        assertFalse(photo.exists())
        assertTrue(trashedFile.exists())
        assertEquals(expectedTrashRoot.canonicalPath, File(item.trashRootPath).canonicalPath)
        assertTrue(
            "Trashed file should be dot-prefixed: ${trashedFile.name}",
            trashedFile.name.startsWith(".")
        )
        assertTrue(
            "Trashed file should strip media extension: ${trashedFile.name}",
            trashedFile.name.endsWith(".vtrash")
        )
        assertFalse(trashedFile.name.endsWith(".jpg"))
        assertTrue(File(expectedTrashRoot, ".nomedia").exists())
        assertTrue(File(File(expectedTrashRoot, "items"), ".nomedia").exists())

        val restored = TrashManager.restoreAndGetPaths(listOf(item))
        assertEquals(1, restored.size)
        assertTrue(photo.exists())
        assertEquals("fake-jpeg-bytes", photo.readText())
        assertFalse(trashedFile.exists())
    }

    @Test
    fun moveDirectoryToTrashAndRestorePreservesChildren() = runBlocking {
        val albumDir = File(testDir, "Vacation").apply { mkdirs() }
        val nestedPhoto = File(albumDir, "beach.mp4").apply { writeText("video-data") }

        val moved = TrashManager.moveToTrash(listOf(Paths.get(albumDir.toURI())))

        assertEquals(1, moved.size)
        val item = moved.single()
        assertTrue(item.isDirectory)
        assertFalse(albumDir.exists())
        assertTrue(File(item.trashedPath).isDirectory)
        assertTrue(File(item.trashedPath).name.startsWith("."))
        assertTrue(File(item.trashedPath).name.endsWith(".vtrash"))

        TrashManager.restore(listOf(item))
        assertTrue(albumDir.isDirectory)
        assertTrue(nestedPhoto.exists())
        assertEquals("video-data", nestedPhoto.readText())
    }

    @Test
    fun missingTrashedItemCleanupDoesNotDeleteOtherItems() = runBlocking {
        val validFile = File(testDir, "keep.txt").apply { writeText("keep-me") }
        val moved = TrashManager.moveToTrash(listOf(Paths.get(validFile.toURI()))).single()

        // Create a stale metadata entry whose trashedPath no longer exists in items/
        val trashRoot = File(moved.trashRootPath)
        val staleId = "stale-entry-id"
        val staleMeta = File(File(trashRoot, "meta"), "$staleId.json")
        val staleTrashedPath = File(File(trashRoot, "items"), ".$staleId.vtrash").absolutePath
        staleMeta.writeText(
            JSONObject().apply {
                put("id", staleId)
                put("trashRootPath", trashRoot.absolutePath)
                put("originalPath", File(testDir, "gone.txt").absolutePath)
                put("trashedPath", staleTrashedPath)
                put("name", "gone.txt")
                put("isDirectory", false)
                put("size", 10L)
                put("deletedAt", System.currentTimeMillis())
            }.toString()
        )

        val listed = TrashManager.listItems()

        assertEquals(1, listed.size)
        assertEquals(moved.id, listed.single().id)
        assertFalse(staleMeta.exists())
        assertTrue("Valid trashed file must remain intact", File(moved.trashedPath).exists())
    }

    @Test
    fun restoreAndGetPathsHandlesNonAsciiAndSpecialCharacters() = runBlocking {
        val photo = File(testDir, "微信照片 #1.jpg").apply { writeText("img-bytes") }
        val photoPath = if (File.separatorChar == '/') {
            Paths.get(photo.absolutePath)
        } else {
            Paths.get(URI.create(photo.toURI().toASCIIString()))
        }

        val moved = TrashManager.moveToTrash(listOf(photoPath))
        assertEquals(1, moved.size)
        assertFalse(photo.exists())

        val restored = TrashManager.restoreAndGetPaths(moved)
        assertEquals(1, restored.size)
        assertEquals(photoPath, restored.single())
        assertTrue(photo.exists())
        assertEquals("img-bytes", photo.readText())
    }
}
