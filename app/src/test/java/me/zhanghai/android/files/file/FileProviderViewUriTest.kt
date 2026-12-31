/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.file

import java8.nio.file.Paths
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FileProviderViewUriTest {

    @get:Rule
    val appProviderRule = AppProviderRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun versionedViewUriResolvesToOriginalPathAndChangesOnFileReplacement() {
        val posixPath = Paths.get("/storage/emulated/0/Movies/sample.mp4")
        val posixVersioned = posixPath.fileProviderUriForView(
            fallbackLastModifiedMillis = 1_700_000_000_000L,
            fallbackSizeBytes = 4096L
        )
        assertEquals(posixPath, posixVersioned.fileProviderPath)
        assertEquals(
            "1700000000000_4096",
            posixVersioned.getQueryParameter(FileProvider.VIEW_VERSION_QUERY_PARAM)
        )

        val file = tempFolder.newFile("sample.mp4")
        file.writeBytes(ByteArray(128) { 1 })
        file.setLastModified(1_700_000_000_000L)
        val path = Paths.get(file.absolutePath)

        val uriBefore = path.fileProviderUriForView()
        assertEquals(path.fileProviderUri.fileProviderPath, uriBefore.fileProviderPath)
        assertEquals("1700000000000_128", uriBefore.getQueryParameter(FileProvider.VIEW_VERSION_QUERY_PARAM))

        // Simulate in-place replacement with a new trimmed file of different size and timestamp.
        file.writeBytes(ByteArray(64) { 2 })
        file.setLastModified(1_700_000_005_000L)

        val uriAfter = path.fileProviderUriForView()
        assertEquals(path.fileProviderUri.fileProviderPath, uriAfter.fileProviderPath)
        assertNotEquals(uriBefore, uriAfter)
        assertEquals("1700000005000_64", uriAfter.getQueryParameter(FileProvider.VIEW_VERSION_QUERY_PARAM))
    }

    @Test
    fun versionedViewUriFallsBackToProvidedMetadataOrOmitsQueryWhenUnavailable() {
        val missingPath = Paths.get("/storage/emulated/0/Movies/missing_vfiles_test.mp4")

        val withFallback = missingPath.fileProviderUriForView(
            fallbackLastModifiedMillis = 123_456L,
            fallbackSizeBytes = 789L
        )
        assertEquals(missingPath, withFallback.fileProviderPath)
        assertEquals("123456_789", withFallback.getQueryParameter(FileProvider.VIEW_VERSION_QUERY_PARAM))

        val withoutFallback = missingPath.fileProviderUriForView()
        assertEquals(missingPath, withoutFallback.fileProviderPath)
        assertNull(withoutFallback.getQueryParameter(FileProvider.VIEW_VERSION_QUERY_PARAM))
    }
}
