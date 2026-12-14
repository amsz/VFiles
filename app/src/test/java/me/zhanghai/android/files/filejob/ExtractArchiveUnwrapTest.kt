/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java8.nio.file.Paths
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ExtractArchiveUnwrapTest {
    @get:Rule
    val appProviderRule = AppProviderRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun unwrapsArchiveWithSingleTopLevelDirectory() {
        val archiveRoot = Paths.get(tempFolder.newFile("single-dir.zip").toURI())
            .createArchiveRootPath()
        val projectDir = archiveRoot.resolve("project")

        val unwrapped = unwrapSingleDirectoryArchiveRoot(
            archiveRoot,
            listChildren = { listOf(projectDir) },
            isDirectory = { it == projectDir }
        )

        assertEquals(projectDir, unwrapped)
    }

    @Test
    fun keepsArchiveRootWhenOnlySingleFile() {
        val archiveRoot = Paths.get(tempFolder.newFile("single-file.zip").toURI())
            .createArchiveRootPath()
        val readme = archiveRoot.resolve("readme.txt")

        val unwrapped = unwrapSingleDirectoryArchiveRoot(
            archiveRoot,
            listChildren = { listOf(readme) },
            isDirectory = { false }
        )

        assertEquals(archiveRoot, unwrapped)
    }

    @Test
    fun keepsArchiveRootWhenMultipleTopLevelEntries() {
        val archiveRoot = Paths.get(tempFolder.newFile("multi-entry.zip").toURI())
            .createArchiveRootPath()
        val projectDir = archiveRoot.resolve("project")
        val macOsxDir = archiveRoot.resolve("__MACOSX")

        val unwrapped = unwrapSingleDirectoryArchiveRoot(
            archiveRoot,
            listChildren = { listOf(projectDir, macOsxDir) },
            isDirectory = { true }
        )

        assertEquals(archiveRoot, unwrapped)
    }

    @Test
    fun keepsArchiveRootWhenEmpty() {
        val archiveRoot = Paths.get(tempFolder.newFile("empty.zip").toURI())
            .createArchiveRootPath()

        val unwrapped = unwrapSingleDirectoryArchiveRoot(
            archiveRoot,
            listChildren = { emptyList() },
            isDirectory = { true }
        )

        assertEquals(archiveRoot, unwrapped)
    }

    @Test
    fun leavesNonRootArchivePathAndNormalPathUnchanged() {
        val normalPath = Paths.get(tempFolder.newFile("nested.zip").toURI())
        val archiveRoot = normalPath.createArchiveRootPath()
        val nestedDir = archiveRoot.resolve("outer")

        assertEquals(
            normalPath,
            unwrapSingleDirectoryArchiveRoot(
                normalPath,
                listChildren = { error("Should not list non-archive path") },
                isDirectory = { true }
            )
        )
        assertEquals(
            nestedDir,
            unwrapSingleDirectoryArchiveRoot(
                nestedDir,
                listChildren = { error("Should not list non-root archive path") },
                isDirectory = { true }
            )
        )
    }
}
