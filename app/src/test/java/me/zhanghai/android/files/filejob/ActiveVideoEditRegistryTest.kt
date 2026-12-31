/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.test.AppProviderRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ActiveVideoEditRegistryTest {

    @get:Rule
    val appProviderRule = AppProviderRule()

    @After
    fun tearDown() {
        ActiveVideoEditRegistry.clearForTesting()
    }

    @Test
    fun tracksLifecycleProgressAndMultipleSources() {
        val clip1 = Paths.get("/tmp/clip1.mp4")
        val clip2 = Paths.get("/tmp/clip2.mp4")
        val other = Paths.get("/tmp/other.mp4")

        ActiveVideoEditRegistry.register(101, listOf(clip1, clip2), ActiveVideoEditKind.MERGE)
        assertTrue(ActiveVideoEditRegistry.isEditing(clip1))
        assertTrue(ActiveVideoEditRegistry.isEditing(clip2))
        assertFalse(ActiveVideoEditRegistry.isEditing(other))
        assertTrue(ActiveVideoEditRegistry.hasAnyEditing(listOf(other, clip2)))
        assertEquals(true, ActiveVideoEditRegistry.get(clip1)?.indeterminate)

        ActiveVideoEditRegistry.updateProgress(101, 42, indeterminate = false)
        val state = ActiveVideoEditRegistry.get(clip2)
        assertEquals(101, state?.jobId)
        assertEquals(ActiveVideoEditKind.MERGE, state?.kind)
        assertEquals(42, state?.progress)
        assertEquals(false, state?.indeterminate)

        val completed = mutableListOf<Path>()
        val parentDir = Paths.get("/tmp")
        val collected = runBlocking {
            val job = launch(Dispatchers.Unconfined) {
                ActiveVideoEditRegistry.completedDirectories.collect { completed.add(it) }
            }
            ActiveVideoEditRegistry.notifyDirectoryCompleted(parentDir)
            job.cancel()
            completed.toList()
        }
        assertEquals(listOf(parentDir), collected)

        ActiveVideoEditRegistry.unregister(101)
        assertFalse(ActiveVideoEditRegistry.isEditing(clip1))
        assertFalse(ActiveVideoEditRegistry.isEditing(clip2))
        assertNull(ActiveVideoEditRegistry.get(clip1))
        assertTrue(ActiveVideoEditRegistry.activeEdits.value.isEmpty())
    }
}
