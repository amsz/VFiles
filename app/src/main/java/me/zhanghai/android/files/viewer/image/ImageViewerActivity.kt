/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Intent
import android.os.Parcelable
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import coil3.request.ImageRequest
import java8.nio.file.Path
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.trash.TrashManager
import me.zhanghai.android.files.trash.TrashUndoBar
import me.zhanghai.android.files.trash.TrashUndoState
import me.zhanghai.android.files.ui.ConfirmationDialog
import me.zhanghai.android.files.ui.MediaViewerError
import me.zhanghai.android.files.ui.MediaViewerSystemUiEffect
import me.zhanghai.android.files.ui.MediaViewerTopAppBar
import me.zhanghai.android.files.ui.MenuDivider
import me.zhanghai.android.files.ui.handleImageTap
import me.zhanghai.android.files.ui.imageTapEdgePaging
import me.zhanghai.android.files.ui.rememberPagerTapNavigator
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.depthPageTransition
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.createSendImageIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import java.io.IOException

class ImageViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val paths = intent.extraPathList
        if (paths.isEmpty()) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        ImageViewerScreen(paths, intent.getIntExtra(EXTRA_POSITION, 0))
    }

    companion object {
        private val EXTRA_POSITION = "${ImageViewerActivity::class.java.name}.extra.POSITION"

        fun putExtras(intent: Intent, paths: List<Path>, position: Int) {
            // All extra put here must be framework classes, or we may crash the resolver activity.
            intent.extraPathList = paths
            intent.putExtra(EXTRA_POSITION, position)
        }

        private val _viewedPathFlow = MutableSharedFlow<Path>(extraBufferCapacity = 1)
        val viewedPathFlow: SharedFlow<Path>
            get() = _viewedPathFlow

        internal fun notifyViewedPath(path: Path) {
            _viewedPathFlow.tryEmit(path)
        }
    }
}

@Parcelize
private class PathList(val paths: @WriteWith<ParcelableListParceler> List<Path>) : Parcelable

@Composable
private fun ImageViewerScreen(initialPaths: List<Path>, initialPosition: Int) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var pathList by rememberSaveable { mutableStateOf(PathList(initialPaths)) }
    val paths = pathList.paths
    val pagerState = rememberPagerState(initialPage = initialPosition) { paths.size }
    var pendingPageAfterDelete by remember { mutableStateOf<Int?>(null) }
    var trashUndoState by remember { mutableStateOf<TrashUndoState?>(null) }
    var isSystemUiShown by rememberSaveable { mutableStateOf(true) }
    var pathToDelete by remember { mutableStateOf<Path?>(null) }
    val coroutineScope = rememberCoroutineScope()
    var boundaryToast by remember { mutableStateOf<Toast?>(null) }
    val showBoundaryToast: (Boolean) -> Unit = { isStart ->
        boundaryToast?.cancel()
        val messageRes = if (isStart) {
            R.string.image_viewer_first_image_toast
        } else {
            R.string.image_viewer_last_image_toast
        }
        boundaryToast = Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).apply { show() }
    }
    val tapNavigator = rememberPagerTapNavigator(pagerState, onBoundaryReached = showBoundaryToast)
    val focusRequester = remember { FocusRequester() }
    MediaViewerSystemUiEffect(isSystemUiShown)
    LaunchedEffect(pathList, pendingPageAfterDelete) {
        val targetPage = pendingPageAfterDelete ?: return@LaunchedEffect
        pendingPageAfterDelete = null
        if (paths.isNotEmpty()) {
            pagerState.scrollToPage(targetPage.coerceIn(0, paths.lastIndex))
        }
    }
    val onImageDeleted: (Path) -> Unit = { deletedPath ->
        val deletedIndex = paths.indexOf(deletedPath)
        val remainingPaths = paths.filter { it != deletedPath }
        if (remainingPaths.isEmpty()) {
            activity?.finish()
        } else {
            val targetPage = if (deletedIndex in 0 until remainingPaths.size) {
                deletedIndex
            } else {
                remainingPaths.lastIndex
            }
            pendingPageAfterDelete = targetPage
            pathList = PathList(remainingPaths)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // A remote's left and right keys go to the previous and next images.
            .focusRequester(focusRequester)
            .onKeyEvent {
                if (it.type != KeyEventType.KeyDown) {
                    return@onKeyEvent false
                }
                val page = when (it.key) {
                    Key.DirectionLeft -> pagerState.currentPage - 1
                    Key.DirectionRight -> pagerState.currentPage + 1
                    else -> return@onKeyEvent false
                }
                if (page in paths.indices) {
                    coroutineScope.launch { pagerState.animateScrollToPage(page) }
                }
                true
            }
            .focusable()
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            key = { page -> paths.getOrNull(page)?.toUri()?.toString() ?: page }
        ) { page ->
            val pagePath = paths.getOrNull(page) ?: return@HorizontalPager
            ImageViewerPage(
                path = pagePath,
                // Pages on the right are drawn behind the current one.
                modifier = Modifier
                    .zIndex(-page.toFloat())
                    .depthPageTransition(pagerState, page),
                onPrevious = { tapNavigator.navigateBy(-1) },
                onNext = { tapNavigator.navigateBy(1) },
                onClick = { isSystemUiShown = !isSystemUiShown }
            )
        }
        val currentPath = paths[pagerState.currentPage.coerceIn(paths.indices)]
        LaunchedEffect(currentPath) {
            ImageViewerActivity.notifyViewedPath(currentPath)
        }
        val deleteCurrentImage: () -> Unit = {
            if (TrashManager.canTrash(currentPath)) {
                val deletedIndex = paths.indexOf(currentPath).coerceAtLeast(0)
                coroutineScope.launch {
                    try {
                        val movedItems = TrashManager.moveToTrash(listOf(currentPath))
                        val hasRemaining = paths.any { it != currentPath }
                        if (hasRemaining && movedItems.isNotEmpty()) {
                            trashUndoState = TrashUndoState(movedItems, restoreIndex = deletedIndex)
                        } else if (!hasRemaining) {
                            context.showToast(R.string.trash_moved_toast)
                        }
                        onImageDeleted(currentPath)
                    } catch (e: IOException) {
                        e.printStackTrace()
                        context.showToast(e.toString())
                    }
                }
            } else {
                pathToDelete = currentPath
            }
        }
        AnimatedVisibility(
            visible = isSystemUiShown,
            enter = fadeIn() + slideInVertically { -it },
            exit = fadeOut() + slideOutVertically { -it }
        ) {
            MediaViewerTopAppBar(
                title = currentPath.fileName.toString(),
                subtitle = if (paths.size > 1) {
                    stringResource(
                        R.string.image_viewer_subtitle_format, pagerState.currentPage + 1,
                        paths.size
                    )
                } else {
                    null
                },
                actions = {
                    OverflowMenu { dismiss ->
                        MenuItem(
                            R.drawable.share_icon_control_normal_24dp,
                            stringResource(R.string.share)
                        ) {
                            dismiss()
                            val intent = currentPath.fileProviderUri.createSendImageIntent()
                                .apply { extraPath = currentPath }
                                .withChooser()
                            context.startActivitySafe(intent)
                        }
                        MenuDivider()
                        MenuItem(
                            R.drawable.delete_icon_control_normal_24dp,
                            stringResource(R.string.delete)
                        ) {
                            dismiss()
                            deleteCurrentImage()
                        }
                    }
                },
                containerAlpha = VIEWER_BAR_ALPHA
            )
        }
        AnimatedVisibility(
            visible = isSystemUiShown,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn() + slideInVertically { it },
            exit = fadeOut() + slideOutVertically { it }
        ) {
            val appColors = LocalAppColors.current
            val isCompactMode by Settings.COMPACT_MODE.flow.collectAsState()
            val buttonModifier = if (isCompactMode) Modifier.heightIn(min = 32.dp) else Modifier
            val buttonPadding = if (isCompactMode) {
                PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            } else {
                ButtonDefaults.TextButtonContentPadding
            }
            val buttonColors = ButtonDefaults.textButtonColors(contentColor = appColors.onAppBar)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = appColors.appBarContainer.copy(alpha = VIEWER_BAR_ALPHA),
                contentColor = appColors.onAppBar
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(
                            horizontal = 16.dp,
                            vertical = if (isCompactMode) 0.dp else 4.dp
                        ),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { tapNavigator.navigateBy(-10) },
                        modifier = buttonModifier,
                        contentPadding = buttonPadding,
                        colors = buttonColors
                    ) {
                        Text(text = stringResource(R.string.image_viewer_previous_10))
                    }
                    TextButton(
                        onClick = deleteCurrentImage,
                        modifier = buttonModifier,
                        contentPadding = buttonPadding,
                        colors = buttonColors
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.delete_icon_control_normal_24dp),
                            contentDescription = null,
                            modifier = Modifier.size(if (isCompactMode) 18.dp else 20.dp)
                        )
                        Spacer(modifier = Modifier.width(if (isCompactMode) 6.dp else 8.dp))
                        Text(text = stringResource(R.string.delete))
                    }
                    TextButton(
                        onClick = { tapNavigator.navigateBy(10) },
                        modifier = buttonModifier,
                        contentPadding = buttonPadding,
                        colors = buttonColors
                    ) {
                        Text(text = stringResource(R.string.image_viewer_next_10))
                    }
                }
            }
        }
        TrashUndoBar(
            state = trashUndoState,
            onDismiss = { trashUndoState = null },
            onUndo = { state ->
                trashUndoState = null
                coroutineScope.launch {
                    try {
                        val restoredPaths = TrashManager.restoreAndGetPaths(state.items)
                        if (restoredPaths.isNotEmpty()) {
                            val currentPaths = pathList.paths
                            val pathsToInsert = restoredPaths.filter { it !in currentPaths }
                            if (pathsToInsert.isNotEmpty()) {
                                val currentViewingPath = if (currentPaths.isNotEmpty()) {
                                    currentPaths[pagerState.currentPage.coerceIn(currentPaths.indices)]
                                } else {
                                    null
                                }
                                val insertIndex = state.restoreIndex.coerceIn(0, currentPaths.size)
                                val updatedPaths = currentPaths.toMutableList().apply {
                                    addAll(insertIndex, pathsToInsert)
                                }
                                val targetPage = currentViewingPath
                                    ?.let { updatedPaths.indexOf(it).takeIf { index -> index >= 0 } }
                                    ?: insertIndex
                                pendingPageAfterDelete = targetPage
                                pathList = PathList(updatedPaths)
                            }
                        }
                    } catch (e: IOException) {
                        e.printStackTrace()
                        context.showToast(e.toString())
                    }
                }
            },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(
                    start = 16.dp,
                    end = 16.dp,
                    bottom = if (isSystemUiShown) 60.dp else 16.dp
                )
        )
    }
    LaunchedEffect(focusRequester) { focusRequester.requestFocus() }

    val path = pathToDelete
    if (path != null) {
        ConfirmationDialog(
            text = stringResource(R.string.image_viewer_delete_message_format, path.fileName),
            onConfirm = {
                try {
                    path.delete()
                } catch (e: IOException) {
                    e.printStackTrace()
                    context.showToast(e.toString())
                    return@ConfirmationDialog
                }
                onImageDeleted(path)
                pathToDelete = null
            },
            onDismissRequest = { pathToDelete = null }
        )
    }
}

@Composable
private fun ImageViewerPage(
    path: Path,
    modifier: Modifier,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var hasError by remember(path) { mutableStateOf(false) }
    var containerWidth by remember { mutableIntStateOf(0) }
    val zoomableImageState = rememberZoomableImageState()
    // Images are loaded through the file provider, which lets large ones be sub-sampled.
    val request = remember(context, path) {
        ImageRequest.Builder(context)
            .data(path.fileProviderUri)
            .listener(
                onError = { _, result ->
                    result.throwable.printStackTrace()
                    hasError = true
                }
            )
            .build()
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerWidth = it.width },
        contentAlignment = Alignment.Center
    ) {
        if (hasError) {
            MediaViewerError()
        } else {
            ZoomableAsyncImage(
                model = request,
                contentDescription = path.fileName.toString(),
                modifier = Modifier
                    .fillMaxSize()
                    .imageTapEdgePaging(
                        isUnzoomed = {
                            val fraction = zoomableImageState.zoomableState.zoomFraction
                            fraction == null || fraction <= 0.01f
                        },
                        onPrevious = onPrevious,
                        onNext = onNext
                    ),
                state = zoomableImageState,
                onClick = { offset ->
                    handleImageTap(
                        offset = offset,
                        containerWidth = containerWidth,
                        zoomFraction = zoomableImageState.zoomableState.zoomFraction,
                        onPrevious = onPrevious,
                        onNext = onNext,
                        onToggleUi = onClick
                    )
                }
            )
            if (!zoomableImageState.isImageDisplayed) {
                CircularProgressIndicator()
            }
        }
    }
}

private const val VIEWER_BAR_ALPHA = 0.45f
