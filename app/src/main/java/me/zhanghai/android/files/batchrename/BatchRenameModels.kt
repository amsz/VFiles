/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.batchrename

import java8.nio.file.Path

enum class BatchRenameMode {
    FIND_REPLACE,
    PREFIX_SUFFIX,
    NUMBERING
}

enum class NumberPadding(val minDigits: Int?) {
    AUTO(null),
    ONE(1),
    TWO(2),
    THREE(3),
    FOUR(4)
}

data class BatchRenameOptions(
    val mode: BatchRenameMode = BatchRenameMode.FIND_REPLACE,
    val findText: String = "",
    val replaceText: String = "",
    val caseSensitive: Boolean = false,
    val useRegex: Boolean = false,
    val findReplaceIncludeExtension: Boolean = false,
    val prefix: String = "",
    val suffix: String = "",
    val template: String = "",
    val startNumber: Int = 1,
    val padding: NumberPadding = NumberPadding.AUTO
)

data class BatchRenameEntry(
    val id: String,
    val parentKey: String,
    val originalName: String,
    val isDirectory: Boolean
)

enum class BatchRenameError {
    EMPTY_NAME,
    INVALID_NAME,
    DUPLICATE_IN_BATCH,
    ALREADY_EXISTS
}

data class BatchRenamePreviewItem(
    val entry: BatchRenameEntry,
    val newName: String,
    val error: BatchRenameError? = null
) {
    val isChanged: Boolean
        get() = newName != entry.originalName
}

data class BatchRenamePreviewResult(
    val items: List<BatchRenamePreviewItem>,
    val regexError: String? = null
) {
    val changedCount: Int = items.count { it.isChanged }
    val errorCount: Int = items.count { it.error != null }
    val canApply: Boolean
        get() = regexError == null && errorCount == 0 && changedCount > 0
}

data class BatchRenameRequest(
    val path: Path,
    val newName: String
)

data class BatchRenameStep(
    val sourceName: String,
    val targetName: String
)
