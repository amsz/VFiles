/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileItemSet
import me.zhanghai.android.files.settings.Settings
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CompressImagesDialog(
    files: FileItemSet,
    onConfirm: (FileItemSet, ImageCompressionOptions) -> Unit,
    onDismissRequest: () -> Unit
) {
    val savedOptions by Settings.IMAGE_COMPRESSION_OPTIONS.flow.collectAsState()
    var mode by remember(savedOptions) { mutableStateOf(savedOptions.mode) }
    var quality by remember(savedOptions) { mutableIntStateOf(savedOptions.quality) }
    val initialUnit = remember(savedOptions) {
        if (savedOptions.targetSizeBytes >= TargetSizeUnit.MB.multiplier &&
            savedOptions.targetSizeBytes % TargetSizeUnit.MB.multiplier == 0L
        ) {
            TargetSizeUnit.MB
        } else {
            TargetSizeUnit.KB
        }
    }
    var targetSizeUnit by remember(savedOptions) { mutableStateOf(initialUnit) }
    var targetSizeText by remember(savedOptions) {
        val value = savedOptions.targetSizeBytes / initialUnit.multiplier
        mutableStateOf(value.coerceAtLeast(1L).toString())
    }
    var targetSizeStrategy by remember(savedOptions) {
        mutableStateOf(savedOptions.targetSizeStrategy)
    }
    var outputFormat by remember(savedOptions) { mutableStateOf(savedOptions.outputFormat) }
    var outputMode by remember(savedOptions) { mutableStateOf(savedOptions.outputMode) }
    var preserveExif by remember(savedOptions) { mutableStateOf(savedOptions.preserveExif) }

    val hasDirectory = remember(files) { files.any { it.attributes.isDirectory } }

    val parsedTargetBytes: Long? = remember(targetSizeText, targetSizeUnit) {
        val numeric = targetSizeText.trim().toDoubleOrNull() ?: return@remember null
        if (numeric <= 0.0 || numeric.isNaN() || numeric.isInfinite()) return@remember null
        val bytes = (numeric * targetSizeUnit.multiplier).toLong()
        if (bytes < 4L * 1024L) null else bytes
    }
    val isTargetSizeError = mode == ImageCompressMode.TARGET_SIZE && parsedTargetBytes == null

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = stringResource(R.string.image_compress_dialog_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (hasDirectory) {
                    Text(
                        text = stringResource(R.string.image_compress_recursive_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                SectionLabel(stringResource(R.string.image_compress_section_mode))
                Column(modifier = Modifier.selectableGroup()) {
                    RadioOptionRow(
                        label = stringResource(R.string.image_compress_mode_smart),
                        selected = mode == ImageCompressMode.SMART,
                        onClick = { mode = ImageCompressMode.SMART }
                    )
                    RadioOptionRow(
                        label = stringResource(R.string.image_compress_mode_quality),
                        selected = mode == ImageCompressMode.QUALITY,
                        onClick = { mode = ImageCompressMode.QUALITY }
                    )
                    AnimatedVisibility(visible = mode == ImageCompressMode.QUALITY) {
                        Column(modifier = Modifier.padding(start = 32.dp, end = 4.dp, bottom = 4.dp)) {
                            Text(
                                text = stringResource(
                                    R.string.image_compress_quality_value_format,
                                    quality
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Slider(
                                value = quality.toFloat(),
                                onValueChange = { quality = it.roundToInt() },
                                valueRange = ImageCompressionOptions.MIN_QUALITY.toFloat()..
                                    ImageCompressionOptions.MAX_QUALITY.toFloat()
                            )
                        }
                    }
                    RadioOptionRow(
                        label = stringResource(R.string.image_compress_mode_target_size),
                        selected = mode == ImageCompressMode.TARGET_SIZE,
                        onClick = { mode = ImageCompressMode.TARGET_SIZE }
                    )
                    AnimatedVisibility(visible = mode == ImageCompressMode.TARGET_SIZE) {
                        Column(
                            modifier = Modifier.padding(start = 32.dp, top = 4.dp, bottom = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedTextField(
                                    value = targetSizeText,
                                    onValueChange = { targetSizeText = it },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    isError = isTargetSizeError,
                                    label = {
                                        Text(stringResource(R.string.image_compress_target_size_label))
                                    },
                                    supportingText = if (isTargetSizeError) {
                                        {
                                            Text(stringResource(R.string.image_compress_target_size_error))
                                        }
                                    } else {
                                        null
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Decimal
                                    )
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    for (unit in TargetSizeUnit.entries) {
                                        FilterChip(
                                            selected = targetSizeUnit == unit,
                                            onClick = { targetSizeUnit = unit },
                                            label = { Text(unit.name) }
                                        )
                                    }
                                }
                            }
                            Column(modifier = Modifier.selectableGroup()) {
                                RadioOptionRow(
                                    label = stringResource(
                                        R.string.image_compress_target_strategy_quality
                                    ),
                                    selected = targetSizeStrategy == TargetSizeStrategy.QUALITY,
                                    onClick = { targetSizeStrategy = TargetSizeStrategy.QUALITY }
                                )
                                RadioOptionRow(
                                    label = stringResource(
                                        R.string.image_compress_target_strategy_resize
                                    ),
                                    selected = targetSizeStrategy == TargetSizeStrategy.RESIZE,
                                    onClick = { targetSizeStrategy = TargetSizeStrategy.RESIZE }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider()
                SectionLabel(stringResource(R.string.image_compress_section_format))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val formatItems = listOf(
                        ImageCompressFormat.ORIGINAL to R.string.image_compress_format_original,
                        ImageCompressFormat.WEBP_LOSSY to R.string.image_compress_format_webp_lossy,
                        ImageCompressFormat.WEBP_LOSSLESS to R.string.image_compress_format_webp_lossless,
                        ImageCompressFormat.JPEG to R.string.image_compress_format_jpeg
                    )
                    for ((fmt, labelRes) in formatItems) {
                        FilterChip(
                            selected = outputFormat == fmt,
                            onClick = { outputFormat = fmt },
                            label = { Text(stringResource(labelRes)) }
                        )
                    }
                }

                HorizontalDivider()
                SectionLabel(stringResource(R.string.image_compress_section_output))
                Column(modifier = Modifier.selectableGroup()) {
                    RadioOptionRow(
                        label = stringResource(R.string.image_compress_output_overwrite),
                        description = stringResource(R.string.image_compress_output_overwrite_desc),
                        selected = outputMode == ImageCompressOutputMode.OVERWRITE,
                        onClick = { outputMode = ImageCompressOutputMode.OVERWRITE }
                    )
                    RadioOptionRow(
                        label = stringResource(R.string.image_compress_output_new_file),
                        selected = outputMode == ImageCompressOutputMode.NEW_FILE,
                        onClick = { outputMode = ImageCompressOutputMode.NEW_FILE }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clickable { preserveExif = !preserveExif },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = preserveExif, onCheckedChange = null)
                    Text(
                        text = stringResource(R.string.image_compress_preserve_exif),
                        modifier = Modifier.padding(start = 8.dp),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isTargetSizeError,
                onClick = {
                    val options = ImageCompressionOptions(
                        mode = mode,
                        quality = quality,
                        targetSizeBytes = parsedTargetBytes
                            ?: savedOptions.targetSizeBytes,
                        targetSizeStrategy = targetSizeStrategy,
                        outputFormat = outputFormat,
                        outputMode = outputMode,
                        preserveExif = preserveExif
                    )
                    Settings.IMAGE_COMPRESSION_OPTIONS.putValue(options)
                    onDismissRequest()
                    onConfirm(files, options)
                }
            ) {
                Text(text = stringResource(R.string.image_compress_start_action))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun RadioOptionRow(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    description: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton
            )
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium
            )
            if (description != null) {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
