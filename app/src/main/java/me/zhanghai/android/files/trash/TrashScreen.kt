/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.file.formatShort
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.ConfirmationDialog
import me.zhanghai.android.files.util.showToast
import java.io.File
import java.io.IOException
import java.time.Instant

@Parcelize
data object TrashDestination : Destination {
    @Composable
    override fun Content() {
        TrashScreen()
    }
}

@Composable
private fun TrashScreen() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val version by TrashManager.versionFlow.collectAsStateWithLifecycle()
    val progress by TrashManager.progressFlow.collectAsStateWithLifecycle()
    val isCompactMode by Settings.COMPACT_MODE.flow.collectAsState()
    var items by remember { mutableStateOf<List<TrashItem>?>(null) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var confirmDeleteItems by remember { mutableStateOf<List<TrashItem>?>(null) }
    var confirmEmpty by remember { mutableStateOf(false) }

    LaunchedEffect(version) {
        items = TrashManager.listItems()
        val currentIds = items.orEmpty().mapTo(mutableSetOf()) { it.id }
        selectedIds = selectedIds.intersect(currentIds)
    }

    val currentItems = items
    val selectedItems = remember(currentItems, selectedIds) {
        currentItems.orEmpty().filter { it.id in selectedIds }
    }
    BackHandler(enabled = selectedIds.isNotEmpty()) { selectedIds = emptySet() }

    val restoreItems: (List<TrashItem>) -> Unit = { targetItems ->
        coroutineScope.launch {
            try {
                val count = TrashManager.restore(targetItems)
                selectedIds = emptySet()
                if (count > 0) {
                    val message = if (count == 1) {
                        context.getString(R.string.trash_restored_toast)
                    } else {
                        context.getString(R.string.trash_restored_count_toast, count)
                    }
                    context.showToast(message)
                }
            } catch (e: IOException) {
                e.printStackTrace()
                context.showToast(e.toString())
            }
        }
    }

    val currentProgress = progress
    val isBusy = currentProgress != null
    val subtitle = if (currentProgress != null) {
        val opLabel = when (currentProgress.operation) {
            TrashOperation.RESTORE -> stringResource(R.string.trash_progress_restore)
            TrashOperation.DELETE -> stringResource(R.string.trash_progress_delete)
            TrashOperation.EMPTY -> stringResource(R.string.trash_progress_empty)
        }
        val percent = if (currentProgress.total > 0) {
            (currentProgress.current * 100) / currentProgress.total
        } else {
            0
        }
        "$opLabel · ${currentProgress.current}/${currentProgress.total} ($percent%)"
    } else {
        null
    }

    AppScaffold(
        title = if (selectedItems.isNotEmpty()) {
            stringResource(R.string.file_list_select_title_format, selectedItems.size)
        } else {
            stringResource(R.string.trash_title)
        },
        subtitle = subtitle,
        actions = {
            if (!isBusy) {
                if (selectedItems.isNotEmpty()) {
                    ActionButton(
                        R.drawable.restore_icon_white_24dp,
                        stringResource(R.string.trash_restore)
                    ) {
                        restoreItems(selectedItems)
                    }
                    ActionButton(
                        R.drawable.delete_icon_control_normal_24dp,
                        stringResource(R.string.trash_delete_permanently)
                    ) {
                        confirmDeleteItems = selectedItems
                    }
                } else if (!currentItems.isNullOrEmpty()) {
                    ActionButton(
                        R.drawable.delete_icon_control_normal_24dp,
                        stringResource(R.string.trash_empty_action)
                    ) {
                        confirmEmpty = true
                    }
                }
            }
        }
    ) { contentPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            when {
                currentItems == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
                currentItems.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(contentPadding),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.trash_empty),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = contentPadding
                    ) {
                        items(currentItems, key = { it.id }) { item ->
                            TrashListItem(
                                item = item,
                                isSelected = item.id in selectedIds,
                                isSelectionMode = selectedIds.isNotEmpty(),
                                isCompactMode = isCompactMode,
                                onClick = {
                                    if (!isBusy) {
                                        selectedIds = if (item.id in selectedIds) {
                                            selectedIds - item.id
                                        } else {
                                            selectedIds + item.id
                                        }
                                    }
                                },
                                onLongClick = {
                                    if (!isBusy) {
                                        selectedIds = if (item.id in selectedIds) {
                                            selectedIds - item.id
                                        } else {
                                            selectedIds + item.id
                                        }
                                    }
                                },
                                onRestore = {
                                    if (!isBusy) restoreItems(listOf(item))
                                },
                                onDeletePermanently = {
                                    if (!isBusy) confirmDeleteItems = listOf(item)
                                }
                            )
                        }
                    }
                }
            }
            if (currentProgress != null) {
                val fraction = if (currentProgress.total > 0) {
                    currentProgress.current.toFloat() / currentProgress.total
                } else {
                    0f
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = contentPadding.calculateTopPadding())
                )
            }
        }
    }

    val pendingDelete = confirmDeleteItems
    if (pendingDelete != null) {
        val message = if (pendingDelete.size == 1) {
            stringResource(R.string.trash_confirm_delete_message, pendingDelete.single().name)
        } else {
            stringResource(R.string.trash_confirm_delete_multiple_message, pendingDelete.size)
        }
        ConfirmationDialog(
            text = message,
            onConfirm = {
                confirmDeleteItems = null
                coroutineScope.launch {
                    try {
                        TrashManager.deletePermanently(pendingDelete)
                        selectedIds = emptySet()
                    } catch (e: IOException) {
                        e.printStackTrace()
                        context.showToast(e.toString())
                    }
                }
            },
            onDismissRequest = { confirmDeleteItems = null }
        )
    }

    if (confirmEmpty) {
        ConfirmationDialog(
            text = stringResource(R.string.trash_confirm_empty_message),
            onConfirm = {
                confirmEmpty = false
                coroutineScope.launch {
                    try {
                        TrashManager.emptyTrash()
                        selectedIds = emptySet()
                    } catch (e: IOException) {
                        e.printStackTrace()
                        context.showToast(e.toString())
                    }
                }
            },
            onDismissRequest = { confirmEmpty = false }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TrashListItem(
    item: TrashItem,
    isSelected: Boolean,
    isSelectionMode: Boolean,
    isCompactMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onRestore: () -> Unit,
    onDeletePermanently: () -> Unit
) {
    val context = LocalContext.current
    val backgroundColor = if (isSelected) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    } else {
        Color.Transparent
    }
    val deletedTimeText = remember(item.deletedAt, context) {
        Instant.ofEpochMilli(item.deletedAt).formatShort(context)
    }
    val sizeText = remember(item.size, item.isDirectory, context) {
        if (item.isDirectory) null else item.size.asFileSize().formatHumanReadable(context)
    }
    val subtitleText = if (sizeText != null) {
        "${stringResource(R.string.trash_deleted_at_format, deletedTimeText)} · $sizeText"
    } else {
        stringResource(R.string.trash_deleted_at_format, deletedTimeText)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = if (isCompactMode) 6.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(
                if (item.isDirectory) {
                    R.drawable.directory_icon_white_24dp
                } else {
                    R.drawable.file_icon_white_24dp
                }
            ),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = if (item.isDirectory) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val displayOriginalPath = remember(item.originalPath) {
                formatTrashOriginalPath(item.originalPath)
            }
            Text(
                text = stringResource(R.string.trash_original_path_format, displayOriginalPath),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitleText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!isSelectionMode) {
            IconButton(onClick = onRestore) {
                Icon(
                    painter = painterResource(R.drawable.restore_icon_white_24dp),
                    contentDescription = stringResource(R.string.trash_restore)
                )
            }
            IconButton(onClick = onDeletePermanently) {
                Icon(
                    painter = painterResource(R.drawable.delete_icon_control_normal_24dp),
                    contentDescription = stringResource(R.string.trash_delete_permanently)
                )
            }
        }
    }
}

private fun formatTrashOriginalPath(originalPath: String): String {
    val primaryPrefix = Environment.getExternalStorageDirectory().absolutePath + File.separator
    return if (originalPath.startsWith(primaryPrefix)) {
        originalPath.removePrefix(primaryPrefix)
    } else {
        originalPath
    }
}
