/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import me.zhanghai.android.files.R

private const val TRASH_UNDO_SECONDS = 5

data class TrashUndoState(
    val items: List<TrashItem>,
    val restoreIndex: Int = 0,
    val token: Long = System.nanoTime()
)

@Composable
fun TrashUndoBar(
    state: TrashUndoState?,
    onDismiss: () -> Unit,
    onUndo: (TrashUndoState) -> Unit,
    modifier: Modifier = Modifier
) {
    var secondsLeft by remember(state?.token) { mutableIntStateOf(TRASH_UNDO_SECONDS) }

    LaunchedEffect(state?.token) {
        if (state == null) {
            return@LaunchedEffect
        }
        secondsLeft = TRASH_UNDO_SECONDS
        while (secondsLeft > 0) {
            delay(1000L)
            secondsLeft--
        }
        onDismiss()
    }

    AnimatedVisibility(
        visible = state != null,
        modifier = modifier,
        enter = fadeIn() + slideInVertically { it },
        exit = fadeOut() + slideOutVertically { it }
    ) {
        if (state != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = SnackbarDefaults.shape,
                color = SnackbarDefaults.color,
                contentColor = SnackbarDefaults.contentColor,
                shadowElevation = 6.dp
            ) {
                Row(
                    modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val text = if (state.items.size == 1) {
                        stringResource(R.string.trash_undo_single_format, secondsLeft)
                    } else {
                        stringResource(
                            R.string.trash_undo_multiple_format, state.items.size, secondsLeft
                        )
                    }
                    Text(
                        text = text,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    TextButton(
                        onClick = { onUndo(state) },
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = SnackbarDefaults.actionColor
                        )
                    ) {
                        Text(text = stringResource(R.string.trash_undo_action))
                    }
                }
            }
        }
    }
}
