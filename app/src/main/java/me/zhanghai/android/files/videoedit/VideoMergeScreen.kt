/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings

private data class MergeClipInfo(
    val metadata: VideoMetadata?,
    val thumbnail: ImageBitmap?,
    val header: FastMergeClipHeader? = null
)

@Composable
fun VideoMergeScreen(
    initialPaths: List<Path>,
    onExport: (VideoEditRequest.Merge) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val clips = remember { mutableStateListOf<Path>().apply { addAll(initialPaths) } }
    val clipInfos = remember { mutableStateMapOf<Path, MergeClipInfo>() }
    var quickMode by remember { mutableStateOf(true) }
    var userToggledMode by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf(Settings.VIDEO_QUALITY.value) }
    val hasRemoteSource = clips.any { !it.isLinuxPath }
    var remoteExportDir by remember { mutableStateOf(Settings.REMOTE_VIDEO_EXPORT_DIRECTORY.value) }

    LaunchedEffect(initialPaths) {
        val semaphore = Semaphore(permits = 2)
        coroutineScope {
            initialPaths.map { path ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val (meta, thumbBitmap) = runCatching {
                            VideoMediaInspector.inspectWithThumbnail(context, path)
                        }.getOrDefault(null to null)
                        val thumb = thumbBitmap?.asImageBitmap()
                        val header = Mp4LosslessRemuxer.inspectClipForFastMerge(context, path)
                        withContext(Dispatchers.Main.immediate) {
                            clipInfos[path] = MergeClipInfo(meta, thumb, header)
                        }
                    }
                }
            }.awaitAll()
        }
    }

    // Reordering or removing clips evaluates fast-merge compatibility synchronously in memory
    // using the already-parsed headers (zero disk I/O and no button flicker).
    val currentHeaders = clips.mapNotNull { clipInfos[it]?.header }
    val fastMergeCheck = if (clips.size >= 2 && currentHeaders.size == clips.size) {
        Mp4LosslessRemuxer.checkFastMergeSupport(currentHeaders)
    } else {
        null
    }
    LaunchedEffect(fastMergeCheck) {
        val result = fastMergeCheck ?: return@LaunchedEffect
        if (!result.supported) {
            quickMode = false
        } else if (!userToggledMode) {
            quickMode = true
        }
    }

    val totalDurationMs = clips.sumOf { clipInfos[it]?.metadata?.durationMs ?: 0L }
    val canUseQuickMerge = fastMergeCheck?.supported == true
    val effectiveQuickMode = quickMode && canUseQuickMerge
    val clipMetas = clips.mapNotNull { clipInfos[it]?.metadata }
    val estimatedSize = if (clipMetas.size == clips.size && clips.size >= 2 && fastMergeCheck != null) {
        VideoOutputSizeEstimator.estimateMerge(
            metas = clipMetas,
            quickMode = effectiveQuickMode,
            quality = quality
        )
    } else {
        null
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.video_merge_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = stringResource(
                                R.string.video_merge_subtitle_format,
                                clips.size,
                                VideoEditGeometry.formatDurationMs(totalDurationMs)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            painter = painterResource(R.drawable.arrow_back_icon_white_24dp),
                            contentDescription = stringResource(R.string.navigate_up)
                        )
                    }
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = effectiveQuickMode,
                            onClick = {
                                if (canUseQuickMerge) {
                                    userToggledMode = true
                                    quickMode = true
                                }
                            },
                            enabled = canUseQuickMerge,
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            label = { Text(stringResource(R.string.video_merge_mode_quick)) }
                        )
                        SegmentedButton(
                            selected = !effectiveQuickMode,
                            onClick = {
                                userToggledMode = true
                                quickMode = false
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            label = { Text(stringResource(R.string.video_merge_mode_slow)) }
                        )
                    }

                    val check = fastMergeCheck
                    val modeHint = when {
                        check == null -> stringResource(R.string.video_merge_checking_fast_support)
                        check.supported && effectiveQuickMode ->
                            stringResource(R.string.video_merge_mode_quick_summary)
                        !check.supported -> when (check.reason) {
                            FastMergeIncompatibleReason.NOT_MP4 ->
                                stringResource(R.string.video_merge_fast_unsupported_not_mp4)
                            FastMergeIncompatibleReason.VIDEO_PARAMS_MISMATCH ->
                                stringResource(R.string.video_merge_fast_unsupported_video_mismatch)
                            FastMergeIncompatibleReason.AUDIO_PARAMS_MISMATCH ->
                                stringResource(R.string.video_merge_fast_unsupported_audio_mismatch)
                            else ->
                                stringResource(R.string.video_merge_fast_unsupported_generic)
                        }
                        else -> null
                    }
                    if (modeHint != null) {
                        Text(
                            text = modeHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (!effectiveQuickMode) {
                        VideoQualitySelectorRow(
                            quality = quality,
                            onQualityChange = { quality = it }
                        )
                    }

                    VideoEstimatedSizeRow(estimate = estimatedSize)

                    if (hasRemoteSource) {
                        RemoteExportDirectoryBar(
                            exportDirectory = remoteExportDir,
                            onDirectoryChange = { picked ->
                                remoteExportDir = picked
                                Settings.REMOTE_VIDEO_EXPORT_DIRECTORY.putValue(picked)
                            }
                        )
                    }

                    Button(
                        onClick = {
                            if (clips.size >= 2) {
                                onExport(
                                    VideoEditRequest.Merge(
                                        sources = clips.toList(),
                                        quickMode = effectiveQuickMode,
                                        quality = quality,
                                        outputDirectory = if (hasRemoteSource) remoteExportDir else null
                                    )
                                )
                            }
                        },
                        enabled = clips.size >= 2 && fastMergeCheck != null,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.video_merge_action_export))
                    }
                }
            }
        }
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            contentPadding = PaddingValues(vertical = 8.dp)
        ) {
            itemsIndexed(clips, key = { _, path -> path.toString() }) { index, path ->
                val info = clipInfos[path]
                MergeClipRow(
                    index = index,
                    total = clips.size,
                    fileName = path.fileName?.toString().orEmpty(),
                    info = info,
                    onMoveUp = {
                        if (index > 0) {
                            val item = clips.removeAt(index)
                            clips.add(index - 1, item)
                        }
                    },
                    onMoveDown = {
                        if (index < clips.lastIndex) {
                            val item = clips.removeAt(index)
                            clips.add(index + 1, item)
                        }
                    },
                    onRemove = {
                        if (clips.size > 2) {
                            clips.removeAt(index)
                        }
                    }
                )
                if (index < clips.lastIndex) {
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable
private fun MergeClipRow(
    index: Int,
    total: Int,
    fileName: String,
    info: MergeClipInfo?,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${index + 1}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.width(24.dp)
            )
            Box(
                modifier = Modifier
                    .size(width = 88.dp, height = 56.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                val imageBitmap = info?.thumbnail
                if (imageBitmap != null) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        painter = painterResource(R.drawable.video_icon_white_24dp),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            val meta = info?.metadata
            val detail = if (meta != null && meta.durationMs > 0L) {
                val res = if (meta.displayWidth > 0 && meta.displayHeight > 0) {
                    "${meta.displayWidth}×${meta.displayHeight}\n"
                } else {
                    ""
                }
                res + VideoEditGeometry.formatDurationMs(meta.durationMs)
            } else {
                stringResource(R.string.video_edit_loading_metadata)
            }
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onMoveUp, enabled = index > 0) {
                Icon(
                    painter = painterResource(R.drawable.arrow_up_icon_control_normal_24dp),
                    contentDescription = stringResource(R.string.video_merge_move_up)
                )
            }
            IconButton(onClick = onMoveDown, enabled = index < total - 1) {
                Icon(
                    painter = painterResource(R.drawable.arrow_up_icon_control_normal_24dp),
                    contentDescription = stringResource(R.string.video_merge_move_down),
                    modifier = Modifier.rotate(180f)
                )
            }
            if (total > 2) {
                IconButton(onClick = onRemove) {
                    Icon(
                        painter = painterResource(R.drawable.delete_icon_control_normal_24dp),
                        contentDescription = stringResource(R.string.remove)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = fileName,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp)
        )
    }
}

@Composable
internal fun VideoEstimatedSizeRow(
    estimate: VideoSizeEstimate?,
    modifier: Modifier = Modifier
) {
    if (estimate == null || estimate.estimatedBytes <= 0L) return
    val context = LocalContext.current
    val estimatedText = Formatter.formatShortFileSize(context, estimate.estimatedBytes)
    val label = if (estimate.sourceBytes > 0L) {
        val sourceText = Formatter.formatShortFileSize(context, estimate.sourceBytes)
        stringResource(R.string.video_edit_estimated_size_with_source, sourceText, estimatedText)
    } else {
        stringResource(R.string.video_edit_estimated_size_only, estimatedText)
    }
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
internal fun VideoQualitySelectorRow(
    quality: VideoQuality,
    onQualityChange: (VideoQuality) -> Unit,
    modifier: Modifier = Modifier
) {
    val entries = stringArrayResource(R.array.settings_video_quality_entries)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_video_quality_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            val ordered = VideoQuality.DISPLAY_ORDER
            ordered.forEachIndexed { index, item ->
                SegmentedButton(
                    selected = quality == item,
                    onClick = { onQualityChange(item) },
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = ordered.size
                    ),
                    label = {
                        Text(
                            text = entries[item.ordinal],
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                )
            }
        }
    }
}
