/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.batchrename

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.FileItem

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BatchRenameDialog(
    files: List<FileItem>,
    existingNamesByParent: Map<String, Set<String>>,
    onConfirm: (List<BatchRenameRequest>) -> Unit,
    onDismissRequest: () -> Unit
) {
    var options by remember { mutableStateOf(BatchRenameOptions()) }
    var startNumberText by remember { mutableStateOf("1") }

    val entries = remember(files) {
        files.map { file ->
            BatchRenameEntry(
                id = file.path.toString(),
                parentKey = file.path.parent?.toString().orEmpty(),
                originalName = file.name,
                isDirectory = file.attributes.isDirectory
            )
        }
    }
    val fileById = remember(files) { files.associateBy { it.path.toString() } }

    val parsedStartNumber = startNumberText.trim().toIntOrNull()
    val isStartNumberInvalid = options.mode == BatchRenameMode.NUMBERING &&
        (parsedStartNumber == null || parsedStartNumber < 0)

    val effectiveOptions = remember(options, parsedStartNumber) {
        options.copy(startNumber = (parsedStartNumber ?: 1).coerceAtLeast(0))
    }

    val previewResult = remember(entries, effectiveOptions, existingNamesByParent) {
        BatchRenameEngine.preview(entries, effectiveOptions, existingNamesByParent)
    }

    val canConfirm = previewResult.canApply && !isStartNumberInvalid
    val isImeVisible = WindowInsets.isImeVisible
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = { Text(text = stringResource(R.string.batch_rename_title)) },
                    navigationIcon = {
                        IconButton(onClick = onDismissRequest) {
                            Icon(
                                painter = painterResource(R.drawable.close_icon_white_24dp),
                                contentDescription = stringResource(android.R.string.cancel)
                            )
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                val requests = previewResult.items
                                    .filter { it.isChanged }
                                    .mapNotNull { item ->
                                        val file = fileById[item.entry.id] ?: return@mapNotNull null
                                        BatchRenameRequest(file.path, item.newName)
                                    }
                                onDismissRequest()
                                onConfirm(requests)
                            },
                            enabled = canConfirm,
                            modifier = Modifier.padding(end = 12.dp)
                        ) {
                            Text(text = stringResource(R.string.rename))
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding()
            ) {
                ModeSelectorRow(
                    selectedMode = options.mode,
                    onSelectMode = { options = options.copy(mode = it) }
                )

                Surface(
                    modifier = if (isImeVisible) {
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                    } else {
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                    },
                    tonalElevation = 1.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (options.mode) {
                            BatchRenameMode.FIND_REPLACE -> FindReplaceControls(
                                options = options,
                                regexError = previewResult.regexError,
                                onOptionsChange = { options = it }
                            )
                            BatchRenameMode.PREFIX_SUFFIX -> PrefixSuffixControls(
                                options = options,
                                onOptionsChange = { options = it }
                            )
                            BatchRenameMode.NUMBERING -> NumberingControls(
                                options = options,
                                startNumberText = startNumberText,
                                isStartNumberInvalid = isStartNumberInvalid,
                                onStartNumberTextChange = { startNumberText = it },
                                onOptionsChange = { options = it }
                            )
                        }
                    }
                }

                HorizontalDivider()

                if (isImeVisible) {
                    val sampleItem = remember(previewResult.items) {
                        previewResult.items.firstOrNull { it.error != null }
                            ?: previewResult.items.firstOrNull()
                    }
                    ImeSamplePreviewBar(
                        sampleItem = sampleItem,
                        totalCount = previewResult.items.size,
                        changedCount = previewResult.changedCount,
                        errorCount = previewResult.errorCount,
                        onHideKeyboard = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                        }
                    )
                } else {
                    PreviewSummaryRow(
                        totalCount = previewResult.items.size,
                        changedCount = previewResult.changedCount,
                        errorCount = previewResult.errorCount
                    )

                    HorizontalDivider()

                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        items(
                            items = previewResult.items,
                            key = { it.entry.id }
                        ) { item ->
                            PreviewItemRow(item = item)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeSelectorRow(
    selectedMode: BatchRenameMode,
    onSelectMode: (BatchRenameMode) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = selectedMode == BatchRenameMode.FIND_REPLACE,
            onClick = { onSelectMode(BatchRenameMode.FIND_REPLACE) },
            label = { Text(stringResource(R.string.batch_rename_mode_find_replace)) }
        )
        FilterChip(
            selected = selectedMode == BatchRenameMode.PREFIX_SUFFIX,
            onClick = { onSelectMode(BatchRenameMode.PREFIX_SUFFIX) },
            label = { Text(stringResource(R.string.batch_rename_mode_prefix_suffix)) }
        )
        FilterChip(
            selected = selectedMode == BatchRenameMode.NUMBERING,
            onClick = { onSelectMode(BatchRenameMode.NUMBERING) },
            label = { Text(stringResource(R.string.batch_rename_mode_numbering)) }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FindReplaceControls(
    options: BatchRenameOptions,
    regexError: String?,
    onOptionsChange: (BatchRenameOptions) -> Unit
) {
    OutlinedTextField(
        value = options.findText,
        onValueChange = { onOptionsChange(options.copy(findText = it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.batch_rename_find_label)) },
        isError = regexError != null,
        supportingText = regexError?.let { err ->
            { Text(text = stringResource(R.string.batch_rename_regex_error_format, err)) }
        },
        singleLine = true
    )
    OutlinedTextField(
        value = options.replaceText,
        onValueChange = { onOptionsChange(options.copy(replaceText = it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.batch_rename_replace_label)) },
        supportingText = { Text(stringResource(R.string.batch_rename_replace_range_hint)) },
        singleLine = true
    )
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        FilterChip(
            selected = options.caseSensitive,
            onClick = { onOptionsChange(options.copy(caseSensitive = !options.caseSensitive)) },
            label = { Text(stringResource(R.string.batch_rename_case_sensitive)) }
        )
        FilterChip(
            selected = options.useRegex,
            onClick = { onOptionsChange(options.copy(useRegex = !options.useRegex)) },
            label = { Text(stringResource(R.string.batch_rename_use_regex)) }
        )
        FilterChip(
            selected = options.findReplaceIncludeExtension,
            onClick = {
                onOptionsChange(
                    options.copy(findReplaceIncludeExtension = !options.findReplaceIncludeExtension)
                )
            },
            label = { Text(stringResource(R.string.batch_rename_include_extension)) }
        )
    }
}

@Composable
private fun PrefixSuffixControls(
    options: BatchRenameOptions,
    onOptionsChange: (BatchRenameOptions) -> Unit
) {
    OutlinedTextField(
        value = options.prefix,
        onValueChange = { onOptionsChange(options.copy(prefix = it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.batch_rename_prefix_label)) },
        singleLine = true
    )
    OutlinedTextField(
        value = options.suffix,
        onValueChange = { onOptionsChange(options.copy(suffix = it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.batch_rename_suffix_label)) },
        singleLine = true
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NumberingControls(
    options: BatchRenameOptions,
    startNumberText: String,
    isStartNumberInvalid: Boolean,
    onStartNumberTextChange: (String) -> Unit,
    onOptionsChange: (BatchRenameOptions) -> Unit
) {
    OutlinedTextField(
        value = options.template,
        onValueChange = { onOptionsChange(options.copy(template = it)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.batch_rename_template_label)) },
        supportingText = { Text(stringResource(R.string.batch_rename_template_hint)) },
        singleLine = true
    )

    var paddingExpanded by remember { mutableStateOf(false) }
    val paddingOptions = listOf(
        NumberPadding.AUTO to stringResource(R.string.batch_rename_padding_auto),
        NumberPadding.ONE to "1",
        NumberPadding.TWO to "01",
        NumberPadding.THREE to "001",
        NumberPadding.FOUR to "0001"
    )
    val selectedPaddingLabel = paddingOptions.first { it.first == options.padding }.second

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top
    ) {
        OutlinedTextField(
            value = startNumberText,
            onValueChange = { input ->
                if (input.length <= 9 && input.all { it.isDigit() }) {
                    onStartNumberTextChange(input)
                }
            },
            modifier = Modifier.weight(1f),
            label = { Text(stringResource(R.string.batch_rename_start_number_label)) },
            isError = isStartNumberInvalid,
            supportingText = if (isStartNumberInvalid) {
                { Text(stringResource(R.string.batch_rename_start_number_error)) }
            } else {
                null
            },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true
        )

        ExposedDropdownMenuBox(
            expanded = paddingExpanded,
            onExpandedChange = { paddingExpanded = it },
            modifier = Modifier.weight(1f)
        ) {
            OutlinedTextField(
                value = selectedPaddingLabel,
                onValueChange = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                readOnly = true,
                label = { Text(stringResource(R.string.batch_rename_padding_label)) },
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = paddingExpanded)
                },
                singleLine = true
            )
            ExposedDropdownMenu(
                expanded = paddingExpanded,
                onDismissRequest = { paddingExpanded = false }
            ) {
                for ((padding, label) in paddingOptions) {
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onOptionsChange(options.copy(padding = padding))
                            paddingExpanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ImeSamplePreviewBar(
    sampleItem: BatchRenamePreviewItem?,
    totalCount: Int,
    changedCount: Int,
    errorCount: Int,
    onHideKeyboard: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onHideKeyboard),
        tonalElevation = 3.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.batch_rename_preview_header, changedCount, totalCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                if (errorCount > 0) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.batch_rename_error_count,
                            errorCount,
                            errorCount
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    text = stringResource(R.string.batch_rename_view_all_preview),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium
                )
            }
            sampleItem?.let { item ->
                val hasError = item.error != null
                Text(
                    text = item.entry.originalName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textDecoration = if (item.isChanged && !hasError) {
                        TextDecoration.LineThrough
                    } else {
                        TextDecoration.None
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (item.isChanged || hasError) "→ ${item.newName}" else item.newName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (item.isChanged || hasError) FontWeight.Medium else FontWeight.Normal,
                    color = when {
                        hasError -> MaterialTheme.colorScheme.error
                        item.isChanged -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                item.error?.let { error ->
                    Text(
                        text = batchRenameErrorText(error),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun PreviewSummaryRow(
    totalCount: Int,
    changedCount: Int,
    errorCount: Int
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.batch_rename_preview_header, changedCount, totalCount),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        if (errorCount > 0) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = pluralStringResource(
                    R.plurals.batch_rename_error_count,
                    errorCount,
                    errorCount
                ),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun PreviewItemRow(item: BatchRenamePreviewItem) {
    val hasError = item.error != null
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = item.entry.originalName,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textDecoration = if (item.isChanged && !hasError) {
                TextDecoration.LineThrough
            } else {
                TextDecoration.None
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = if (item.isChanged || hasError) "→ ${item.newName}" else item.newName,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (item.isChanged || hasError) FontWeight.Medium else FontWeight.Normal,
            color = when {
                hasError -> MaterialTheme.colorScheme.error
                item.isChanged -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        item.error?.let { error ->
            Text(
                text = batchRenameErrorText(error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun batchRenameErrorText(error: BatchRenameError): String =
    when (error) {
        BatchRenameError.EMPTY_NAME -> stringResource(R.string.file_name_error_empty)
        BatchRenameError.INVALID_NAME -> stringResource(R.string.file_name_error_invalid)
        BatchRenameError.DUPLICATE_IN_BATCH ->
            stringResource(R.string.batch_rename_error_duplicate_in_batch)
        BatchRenameError.ALREADY_EXISTS -> stringResource(R.string.file_name_error_already_exists)
    }
