/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.batchrename

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class BatchRenameEngineTest {

    private fun entry(
        name: String,
        isDirectory: Boolean = false,
        parent: String = "/dir"
    ): BatchRenameEntry =
        BatchRenameEntry(
            id = "$parent/$name",
            parentKey = parent,
            originalName = name,
            isDirectory = isDirectory
        )

    @Test
    fun splitFileName_handlesEdgeCases() {
        assertEquals("photo" to "jpg", BatchRenameEngine.splitFileName("photo.jpg", false))
        assertEquals("v1.0" to "", BatchRenameEngine.splitFileName("v1.0", true))
        assertEquals(".gitignore" to "", BatchRenameEngine.splitFileName(".gitignore", false))
        assertEquals(".env" to "local", BatchRenameEngine.splitFileName(".env.local", false))
        assertEquals("archive" to "tar.gz", BatchRenameEngine.splitFileName("archive.tar.gz", false))
        assertEquals("trailing." to "", BatchRenameEngine.splitFileName("trailing.", false))
    }

    @Test
    fun findReplace_respectsCaseRegexAndExtension() {
        val entries = listOf(entry("IMG_001.jpg"), entry("img_002.jpg"), entry("IMG_dir", true))

        val plain = BatchRenameEngine.preview(
            entries = entries,
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "img",
                replaceText = "trip",
                caseSensitive = false,
                findReplaceIncludeExtension = false
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(plain.canApply)
        assertEquals(
            listOf("trip_001.jpg", "trip_002.jpg", "trip_dir"),
            plain.items.map { it.newName }
        )

        val regex = BatchRenameEngine.preview(
            entries = listOf(entry("IMG_001.jpg"), entry("IMG_002.jpg")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "IMG_(\\d+)",
                replaceText = "photo-$1",
                useRegex = true
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(regex.canApply)
        assertEquals(listOf("photo-001.jpg", "photo-002.jpg"), regex.items.map { it.newName })

        val invalidRegex = BatchRenameEngine.preview(
            entries = entries,
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "[unclosed",
                useRegex = true
            ),
            existingNamesByParent = emptyMap()
        )
        assertNotNull(invalidRegex.regexError)
        assertFalse(invalidRegex.canApply)
    }

    @Test
    fun prefixSuffix_preservesExtensions() {
        val entries = listOf(entry("a.png"), entry("folder.v1", isDirectory = true))
        val result = BatchRenameEngine.preview(
            entries = entries,
            options = BatchRenameOptions(
                mode = BatchRenameMode.PREFIX_SUFFIX,
                prefix = "2026_",
                suffix = "_final"
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(result.canApply)
        assertEquals(listOf("2026_a_final.png", "2026_folder.v1_final"), result.items.map { it.newName })
    }

    @Test
    fun numbering_supportsAutoPaddingPlaceholderAndStartNumber() {
        val entries = (1..10).map { entry("f$it.jpg") }
        val auto = BatchRenameEngine.preview(
            entries = entries,
            options = BatchRenameOptions(
                mode = BatchRenameMode.NUMBERING,
                template = "vacation",
                startNumber = 1,
                padding = NumberPadding.AUTO
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(auto.canApply)
        assertEquals("vacation_01.jpg", auto.items.first().newName)
        assertEquals("vacation_10.jpg", auto.items.last().newName)

        val placeholder = BatchRenameEngine.preview(
            entries = listOf(entry("a.txt"), entry("b.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.NUMBERING,
                template = "ep-{n}-hd",
                startNumber = 5,
                padding = NumberPadding.THREE
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(placeholder.canApply)
        assertEquals(listOf("ep-005-hd.txt", "ep-006-hd.txt"), placeholder.items.map { it.newName })
    }

    @Test
    fun findReplace_supportsNameRangeSlicesWhenFindIsEmpty() {
        val entries = listOf(entry("《三体》疯狂年代.txt"), entry("《三体》黑暗森林.txt"))

        val fromSecond = BatchRenameEngine.preview(
            entries = entries,
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "",
                replaceText = "[N2-]"
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(fromSecond.canApply)
        assertEquals(
            listOf("三体》疯狂年代.txt", "三体》黑暗森林.txt"),
            fromSecond.items.map { it.newName }
        )

        val rangeTwoToFour = BatchRenameEngine.preview(
            entries = listOf(entry("《三体》疯狂年代.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "",
                replaceText = "[N2-4]"
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(rangeTwoToFour.canApply)
        assertEquals(listOf("三体》.txt"), rangeTwoToFour.items.map { it.newName })

        val lastCharsAndPrefix = BatchRenameEngine.preview(
            entries = listOf(entry("《三体》疯狂年代.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "",
                replaceText = "科幻_[N-4]"
            ),
            existingNamesByParent = emptyMap()
        )
        assertTrue(lastCharsAndPrefix.canApply)
        assertEquals(listOf("科幻_疯狂年代.txt"), lastCharsAndPrefix.items.map { it.newName })

        // Out-of-range slice produces empty base name safely without throwing.
        assertEquals("", BatchRenameEngine.expandNameRangeTemplate("abc", "[N10-]"))
        assertEquals("bc", BatchRenameEngine.expandNameRangeTemplate("abc", "[N2-99]"))
        assertEquals("b", BatchRenameEngine.expandNameRangeTemplate("abc", "[N2]"))
    }

    @Test
    fun preview_detectsStrictConflictsAndAllowsInBatchSwap() {
        val duplicate = BatchRenameEngine.preview(
            entries = listOf(entry("a.txt"), entry("b.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.FIND_REPLACE,
                findText = "b",
                replaceText = "a"
            ),
            existingNamesByParent = mapOf("/dir" to setOf("a.txt", "b.txt"))
        )
        assertFalse(duplicate.canApply)
        assertEquals(2, duplicate.errorCount)
        assertEquals(BatchRenameError.DUPLICATE_IN_BATCH, duplicate.items[0].error)
        assertEquals(BatchRenameError.DUPLICATE_IN_BATCH, duplicate.items[1].error)

        val existingConflict = BatchRenameEngine.preview(
            entries = listOf(entry("a.txt"), entry("b.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.PREFIX_SUFFIX,
                prefix = "taken_"
            ),
            existingNamesByParent = mapOf("/dir" to setOf("a.txt", "b.txt", "taken_a.txt"))
        )
        assertFalse(existingConflict.canApply)
        assertEquals(BatchRenameError.ALREADY_EXISTS, existingConflict.items[0].error)
        assertNull(existingConflict.items[1].error)

        val invalidName = BatchRenameEngine.preview(
            entries = listOf(entry("a.txt"), entry("b.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.PREFIX_SUFFIX,
                prefix = "bad/"
            ),
            existingNamesByParent = emptyMap()
        )
        assertFalse(invalidName.canApply)
        assertEquals(BatchRenameError.INVALID_NAME, invalidName.items[0].error)

        // Swapping names inside the batch (1.txt -> 2.txt, 2.txt -> 3.txt) must be allowed.
        val chain = BatchRenameEngine.preview(
            entries = listOf(entry("1.txt"), entry("2.txt")),
            options = BatchRenameOptions(
                mode = BatchRenameMode.NUMBERING,
                template = "",
                startNumber = 2,
                padding = NumberPadding.ONE
            ),
            existingNamesByParent = mapOf("/dir" to setOf("1.txt", "2.txt"))
        )
        assertTrue(chain.canApply)
        assertEquals(listOf("2.txt", "3.txt"), chain.items.map { it.newName })
    }

    @Test
    fun planDirectorySteps_handlesChainsSwapsAndCaseOnlySafely() {
        fun simulateCaseInsensitive(
            initial: Map<String, String>,
            steps: List<BatchRenameStep>
        ): Map<String, String> {
            val fs = LinkedHashMap(initial) // name -> payload
            for (step in steps) {
                assertTrue("Missing source ${step.sourceName}", step.sourceName in fs)
                val conflict = fs.keys.any {
                    it.equals(step.targetName, ignoreCase = true)
                }
                assertFalse(
                    "Collision on case-insensitive FS: ${step.sourceName} -> ${step.targetName}",
                    conflict
                )
                val payload = fs.remove(step.sourceName)!!
                fs[step.targetName] = payload
            }
            return fs
        }

        // 1. Chain: 1 -> 2, 2 -> 3, 3 -> 4 (should need 0 temp files)
        val chainSteps = BatchRenameEngine.planDirectorySteps(
            listOf("1.jpg" to "2.jpg", "2.jpg" to "3.jpg", "3.jpg" to "4.jpg"),
            tempToken = "t"
        )
        assertEquals(3, chainSteps.size)
        val chainResult = simulateCaseInsensitive(
            mapOf("1.jpg" to "p1", "2.jpg" to "p2", "3.jpg" to "p3"),
            chainSteps
        )
        assertEquals(mapOf("2.jpg" to "p1", "3.jpg" to "p2", "4.jpg" to "p3"), chainResult)

        // 2. Swap: a -> b, b -> a (uses 1 temp hop)
        val swapSteps = BatchRenameEngine.planDirectorySteps(
            listOf("a.jpg" to "b.jpg", "b.jpg" to "a.jpg"),
            tempToken = "t"
        )
        assertEquals(3, swapSteps.size)
        val swapResult = simulateCaseInsensitive(
            mapOf("a.jpg" to "pa", "b.jpg" to "pb"),
            swapSteps
        )
        assertEquals(mapOf("b.jpg" to "pa", "a.jpg" to "pb"), swapResult)

        // 3. Case-only rename: Photo.JPG -> photo.jpg (uses temp hop so FAT/SMB won't fail)
        val caseSteps = BatchRenameEngine.planDirectorySteps(
            listOf("Photo.JPG" to "photo.jpg"),
            tempToken = "t"
        )
        assertEquals(2, caseSteps.size)
        val caseResult = simulateCaseInsensitive(
            mapOf("Photo.JPG" to "p1"),
            caseSteps
        )
        assertEquals(mapOf("photo.jpg" to "p1"), caseResult)
        assertEquals("photo.jpg", caseResult.keys.single().lowercase(Locale.ROOT))
    }
}
