/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.batchrename

import me.zhanghai.android.files.util.FileName
import me.zhanghai.android.files.util.PathName
import java.util.Locale
import java.util.UUID
import java.util.regex.PatternSyntaxException

object BatchRenameEngine {
    const val NUMBER_PLACEHOLDER = "{n}"
    private const val TEMP_PREFIX = ".vfiles_rename_tmp_"

    // Matches [N], [N2], [N2-], [N2-4], [N-3] (case-insensitive N).
    private val NAME_RANGE_REGEX = Regex("""\[[Nn](?:(\d+)?(-)?(\d+)?)?]""")

    /**
     * Splits a file name into (baseName, extensionWithoutDot).
     * Directories and dotfiles without an extra dot (e.g. ".gitignore") have an empty extension.
     */
    fun splitFileName(name: String, isDirectory: Boolean): Pair<String, String> {
        if (isDirectory || name.isEmpty()) {
            return name to ""
        }
        val dotIndex = name.lastIndexOf(FileName.EXTENSION_SEPARATOR)
        if (dotIndex <= 0 || dotIndex == name.lastIndex) {
            return name to ""
        }
        val fileName = FileName(name)
        val ext = fileName.extensions
        if (ext.isEmpty()) {
            return name to ""
        }
        val base = name.dropLast(ext.length + 1)
        if (base.isEmpty()) {
            return name to ""
        }
        return base to ext
    }

    fun joinFileName(baseName: String, extension: String): String =
        if (extension.isEmpty()) baseName else "$baseName${FileName.EXTENSION_SEPARATOR}$extension"

    fun isValidTargetFileName(name: String): Boolean =
        name.isNotEmpty() &&
            name != "." &&
            name != ".." &&
            !name.contains('\u0000') &&
            !name.contains(PathName.SEPARATOR)

    /**
     * Expands `[N]`, `[N2-]`, `[N2-4]`, `[N-3]`, `[N2]` tokens against [source] (1-based, inclusive).
     */
    fun expandNameRangeTemplate(source: String, template: String): String {
        if (!NAME_RANGE_REGEX.containsMatchIn(template)) {
            return template
        }
        return NAME_RANGE_REGEX.replace(template) { match ->
            val startStr = match.groupValues[1]
            val dash = match.groupValues[2]
            val endStr = match.groupValues[3]
            when {
                // [N]
                startStr.isEmpty() && dash.isEmpty() && endStr.isEmpty() -> source
                // [N2-] -> from 1-based start to end
                startStr.isNotEmpty() && dash.isNotEmpty() && endStr.isEmpty() -> {
                    val startIdx = (startStr.toIntOrNull() ?: 1) - 1
                    if (startIdx < 0) {
                        source
                    } else if (startIdx >= source.length) {
                        ""
                    } else {
                        source.substring(startIdx)
                    }
                }
                // [N2-4] -> from 1-based start to end inclusive
                startStr.isNotEmpty() && dash.isNotEmpty() && endStr.isNotEmpty() -> {
                    val startIdx = (startStr.toIntOrNull() ?: 1) - 1
                    val endExclusive = endStr.toIntOrNull() ?: 0
                    if (startIdx < 0 || startIdx >= source.length || endExclusive <= startIdx) {
                        ""
                    } else {
                        source.substring(startIdx, endExclusive.coerceAtMost(source.length))
                    }
                }
                // [N-3] -> last 3 characters
                startStr.isEmpty() && dash.isNotEmpty() && endStr.isNotEmpty() -> {
                    val count = endStr.toIntOrNull() ?: 0
                    if (count <= 0) {
                        ""
                    } else if (count >= source.length) {
                        source
                    } else {
                        source.substring(source.length - count)
                    }
                }
                // [N2] -> single 1-based character
                startStr.isNotEmpty() && dash.isEmpty() && endStr.isEmpty() -> {
                    val idx = (startStr.toIntOrNull() ?: 1) - 1
                    if (idx in source.indices) source[idx].toString() else ""
                }
                else -> match.value
            }
        }
    }

    fun preview(
        entries: List<BatchRenameEntry>,
        options: BatchRenameOptions,
        existingNamesByParent: Map<String, Set<String>>
    ): BatchRenamePreviewResult {
        if (entries.isEmpty()) {
            return BatchRenamePreviewResult(emptyList())
        }

        val compiledRegex: Regex? = if (
            options.mode == BatchRenameMode.FIND_REPLACE &&
            options.useRegex &&
            options.findText.isNotEmpty()
        ) {
            try {
                val regexOptions = if (options.caseSensitive) {
                    emptySet()
                } else {
                    setOf(RegexOption.IGNORE_CASE)
                }
                Regex(options.findText, regexOptions)
            } catch (e: PatternSyntaxException) {
                return BatchRenamePreviewResult(
                    items = entries.map { BatchRenamePreviewItem(it, it.originalName, null) },
                    regexError = e.description ?: e.message ?: "Invalid regex"
                )
            }
        } else {
            null
        }

        val digitWidth = resolveDigitWidth(entries.size, options.startNumber, options.padding)

        val candidateNames = entries.mapIndexed { index, entry ->
            computeNewName(entry, index, options, compiledRegex, digitWidth)
        }

        val selectedOriginalNamesByParent = HashMap<String, MutableSet<String>>()
        val targetCountByParent = HashMap<String, MutableMap<String, Int>>()
        for (i in entries.indices) {
            val entry = entries[i]
            val targetName = candidateNames[i]
            selectedOriginalNamesByParent
                .getOrPut(entry.parentKey) { HashSet() }
                .add(entry.originalName)
            val parentCounts = targetCountByParent.getOrPut(entry.parentKey) { HashMap() }
            parentCounts[targetName] = (parentCounts[targetName] ?: 0) + 1
        }

        val items = entries.mapIndexed { index, entry ->
            val newName = candidateNames[index]
            val parentExisting = existingNamesByParent[entry.parentKey].orEmpty()
            val parentSelectedOriginals = selectedOriginalNamesByParent[entry.parentKey].orEmpty()
            val targetCount = targetCountByParent[entry.parentKey]?.get(newName) ?: 0
            val error = when {
                newName.isEmpty() -> BatchRenameError.EMPTY_NAME
                !isValidTargetFileName(newName) -> BatchRenameError.INVALID_NAME
                targetCount > 1 -> BatchRenameError.DUPLICATE_IN_BATCH
                newName != entry.originalName &&
                    newName in parentExisting &&
                    newName !in parentSelectedOriginals -> BatchRenameError.ALREADY_EXISTS
                else -> null
            }
            BatchRenamePreviewItem(entry = entry, newName = newName, error = error)
        }

        return BatchRenamePreviewResult(items = items)
    }

    /**
     * Plans a conflict-free sequence of rename steps for a single directory.
     * Chains (1->2, 2->3) execute in reverse without temporary files; cycles (a->b, b->a) and
     * case-only renames (foo->FOO) automatically use a safe temporary name so they work on both
     * case-sensitive and case-insensitive file systems.
     */
    fun planDirectorySteps(
        renames: List<Pair<String, String>>,
        existingNames: Set<String> = emptySet(),
        tempToken: String = UUID.randomUUID().toString().replace("-", "").take(8)
    ): List<BatchRenameStep> {
        val pending = renames
            .filter { (source, target) -> source != target }
            .mapIndexed { index, (source, target) -> PendingRename(index, source, target) }
            .toMutableList()
        if (pending.isEmpty()) {
            return emptyList()
        }

        val occupiedLower = HashSet<String>(existingNames.size + pending.size * 2)
        for (name in existingNames) {
            occupiedLower.add(name.lowercase(Locale.ROOT))
        }
        val allTargetsLower = HashSet<String>(pending.size)
        for (item in pending) {
            occupiedLower.add(item.currentName.lowercase(Locale.ROOT))
            allTargetsLower.add(item.targetName.lowercase(Locale.ROOT))
        }

        val steps = ArrayList<BatchRenameStep>(pending.size + 4)
        var tempCounter = 0

        while (pending.isNotEmpty()) {
            val readyIndex = pending.indexOfFirst { candidate ->
                val currentLower = candidate.currentName.lowercase(Locale.ROOT)
                val targetLower = candidate.targetName.lowercase(Locale.ROOT)
                val isCaseOnlySelfRename = currentLower == targetLower
                val blockedByOther = pending.any { other ->
                    other.id != candidate.id &&
                        other.currentName.lowercase(Locale.ROOT) == targetLower
                }
                !isCaseOnlySelfRename && !blockedByOther
            }

            if (readyIndex >= 0) {
                val item = pending.removeAt(readyIndex)
                steps.add(BatchRenameStep(item.currentName, item.targetName))
                occupiedLower.remove(item.currentName.lowercase(Locale.ROOT))
                occupiedLower.add(item.targetName.lowercase(Locale.ROOT))
            } else {
                val item = pending.first()
                var tempName: String
                do {
                    tempName = "$TEMP_PREFIX${tempToken}_${tempCounter++}"
                } while (
                    tempName.lowercase(Locale.ROOT) in occupiedLower ||
                    tempName.lowercase(Locale.ROOT) in allTargetsLower
                )
                steps.add(BatchRenameStep(item.currentName, tempName))
                occupiedLower.remove(item.currentName.lowercase(Locale.ROOT))
                occupiedLower.add(tempName.lowercase(Locale.ROOT))
                item.currentName = tempName
            }
        }

        return steps
    }

    private fun resolveDigitWidth(
        count: Int,
        startNumber: Int,
        padding: NumberPadding
    ): Int {
        padding.minDigits?.let { return it }
        val maxNumber = startNumber.toLong() + (count - 1).coerceAtLeast(0).toLong()
        val minDigits = maxNumber.toString().length.coerceAtLeast(1)
        val startDigits = startNumber.coerceAtLeast(0).toString().length
        return maxOf(minDigits, startDigits)
    }

    private fun computeNewName(
        entry: BatchRenameEntry,
        index: Int,
        options: BatchRenameOptions,
        compiledRegex: Regex?,
        digitWidth: Int
    ): String {
        val (baseName, extension) = splitFileName(entry.originalName, entry.isDirectory)
        return when (options.mode) {
            BatchRenameMode.FIND_REPLACE -> {
                if (options.findText.isEmpty()) {
                    if (options.replaceText.isNotEmpty() &&
                        NAME_RANGE_REGEX.containsMatchIn(options.replaceText)
                    ) {
                        if (options.findReplaceIncludeExtension || entry.isDirectory) {
                            expandNameRangeTemplate(entry.originalName, options.replaceText)
                        } else {
                            val newBase = expandNameRangeTemplate(baseName, options.replaceText)
                            joinFileName(newBase, extension)
                        }
                    } else {
                        entry.originalName
                    }
                } else if (options.findReplaceIncludeExtension || entry.isDirectory) {
                    applyFindReplace(entry.originalName, options, compiledRegex)
                } else {
                    val newBase = applyFindReplace(baseName, options, compiledRegex)
                    joinFileName(newBase, extension)
                }
            }
            BatchRenameMode.PREFIX_SUFFIX -> {
                if (options.prefix.isEmpty() && options.suffix.isEmpty()) {
                    entry.originalName
                } else {
                    val newBase = "${options.prefix}$baseName${options.suffix}"
                    joinFileName(newBase, extension)
                }
            }
            BatchRenameMode.NUMBERING -> {
                val numberValue = options.startNumber.toLong() + index.toLong()
                val formattedNumber = formatNumber(numberValue, digitWidth)
                val newBase = when {
                    options.template.contains(NUMBER_PLACEHOLDER) ->
                        options.template.replace(NUMBER_PLACEHOLDER, formattedNumber)
                    options.template.isEmpty() -> formattedNumber
                    else -> "${options.template}_$formattedNumber"
                }
                joinFileName(newBase, extension)
            }
        }
    }

    private fun applyFindReplace(
        input: String,
        options: BatchRenameOptions,
        compiledRegex: Regex?
    ): String {
        if (options.useRegex && compiledRegex != null) {
            return try {
                compiledRegex.replace(input, options.replaceText)
            } catch (_: IllegalArgumentException) {
                compiledRegex.replace(input) { options.replaceText }
            }
        }
        return input.replace(
            oldValue = options.findText,
            newValue = options.replaceText,
            ignoreCase = !options.caseSensitive
        )
    }

    private fun formatNumber(number: Long, width: Int): String =
        if (number < 0) {
            "-" + (-number).toString().padStart(width, '0')
        } else {
            number.toString().padStart(width, '0')
        }

    private class PendingRename(
        val id: Int,
        var currentName: String,
        val targetName: String
    )
}
