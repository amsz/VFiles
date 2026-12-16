/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Intent
import android.graphics.Bitmap
import android.os.Environment
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.test.AppProviderRule
import me.zhanghai.android.files.test.TestFileContentProvider
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.URI

@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerActivityTest {
    private val temporaryFolder = TemporaryFolder()

    private val composeTestRule = createEmptyComposeRule()

    @get:Rule
    val ruleChain: RuleChain =
        RuleChain.outerRule(AppProviderRule()).around(temporaryFolder).around(composeTestRule)

    private fun launch(names: List<String>, position: Int = 0) {
        TestFileContentProvider.install()
        val paths: List<Path> = names.map {
            val file = temporaryFolder.newFile(it)
            val uri = TestFileContentProvider.addFile(file, "image/png")
            Paths.get(java.net.URI.create(uri.toString()))
        }
        val intent = Intent(
            ApplicationProvider.getApplicationContext(), ImageViewerActivity::class.java
        )
        ImageViewerActivity.putExtras(intent, paths, position)
        ActivityScenario.launch<ImageViewerActivity>(intent)
    }

    @Test
    fun showsTitleAndPosition() {
        launch(listOf("a.png", "b.png", "c.png"), 1)
        composeTestRule.onNodeWithText("b.png").assertIsDisplayed()
        composeTestRule.onNodeWithText("2/3").assertIsDisplayed()
        captureScreenRoboImage("build/screenshots/image_viewer.png")
    }

    @Test
    fun dpadMovesBetweenImages() {
        launch(listOf("a.png", "b.png", "c.png"))
        composeTestRule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
        composeTestRule.onNodeWithText("2/3").assertIsDisplayed()
        composeTestRule.onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
        composeTestRule.onNodeWithText("1/3").assertIsDisplayed()
    }

    @Test
    fun deleteAsksForConfirmation() {
        launch(listOf("a.png"))
        composeTestRule.onNodeWithContentDescription("More options").performClick()
        composeTestRule.onAllNodesWithText("Delete").onFirst().performClick()
        composeTestRule.onNodeWithText("Delete “a.png”?").assertIsDisplayed()
        captureScreenRoboImage("build/screenshots/image_viewer_delete.png")
    }

    private fun writeValidPng(file: File, color: Int) {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test
    fun deleteAndUndoKeepsViewerOpen() {
        Settings.ENABLE_TRASH.putValue(true)
        val externalRoot = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val testDir = File(externalRoot, "ImageViewerUndoTest").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val files = listOf("a.png", "b.png", "c.png").mapIndexed { index, name ->
                File(testDir, name).apply {
                    writeValidPng(this, -0x1000000 or (index * 0x333333))
                }
            }
            val paths = files.map { Paths.get(it.toURI()) }
            val intent = Intent(
                ApplicationProvider.getApplicationContext(), ImageViewerActivity::class.java
            )
            ImageViewerActivity.putExtras(intent, paths, 2)
            val scenario = ActivityScenario.launch<ImageViewerActivity>(intent)
            composeTestRule.onNodeWithText("c.png").assertIsDisplayed()

            // Delete last image ("c.png"), moves to "b.png", then Undo keeps viewer on "b.png" (2/3)
            composeTestRule.onNodeWithText("Delete").performClick()
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithText("b.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("2/2").assertIsDisplayed()
            composeTestRule.onNodeWithText("Undo").performClick()
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("2/3").fetchSemanticsNodes().isNotEmpty()
            }
            assertNotEquals(Lifecycle.State.DESTROYED, scenario.state)
            composeTestRule.onNodeWithText("b.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("2/3").assertIsDisplayed()
            composeTestRule.onRoot().performKeyInput { pressKey(Key.DirectionRight) }
            composeTestRule.onNodeWithText("c.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("3/3").assertIsDisplayed()
        } finally {
            testDir.deleteRecursively()
            File(externalRoot, ".VFilesTrash").deleteRecursively()
        }
    }

    @Test
    fun deleteAndUndoNonAsciiFilenameKeepsViewerOpen() {
        Settings.ENABLE_TRASH.putValue(true)
        val externalRoot = Environment.getExternalStorageDirectory().apply { mkdirs() }
        val testDir = File(externalRoot, "ImageViewerUndoChineseTest").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val files = listOf("照片1.png", "照片2.png", "照片3.png").mapIndexed { index, name ->
                File(testDir, name).apply {
                    writeValidPng(this, -0x1000000 or (index * 0x333333))
                }
            }
            val paths = files.map { Paths.get(URI.create(it.toURI().toASCIIString())) }
            val intent = Intent(
                ApplicationProvider.getApplicationContext(), ImageViewerActivity::class.java
            )
            ImageViewerActivity.putExtras(intent, paths, 1)
            val scenario = ActivityScenario.launch<ImageViewerActivity>(intent)
            composeTestRule.onNodeWithText("照片2.png").assertIsDisplayed()

            composeTestRule.onNodeWithText("Delete").performClick()
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("Undo").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithText("照片3.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("2/2").assertIsDisplayed()
            composeTestRule.onNodeWithText("Undo").performClick()
            composeTestRule.waitUntil(5000) {
                composeTestRule.onAllNodesWithText("3/3").fetchSemanticsNodes().isNotEmpty()
            }
            assertNotEquals(Lifecycle.State.DESTROYED, scenario.state)
            composeTestRule.onNodeWithText("照片3.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("3/3").assertIsDisplayed()
            composeTestRule.onRoot().performKeyInput { pressKey(Key.DirectionLeft) }
            composeTestRule.onNodeWithText("照片2.png").assertIsDisplayed()
            composeTestRule.onNodeWithText("2/3").assertIsDisplayed()
        } finally {
            testDir.deleteRecursively()
            File(externalRoot, ".VFilesTrash").deleteRecursively()
        }
    }
}
