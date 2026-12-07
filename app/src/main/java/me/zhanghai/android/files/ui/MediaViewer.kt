/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.theme.DarkSystemBarsEffect
import me.zhanghai.android.files.theme.LocalAppColors
import kotlin.math.abs

// The pieces shared by the full screen viewers of photos and videos.

/** An app bar over the media, opaque in the color of the app bar of the other screens. */
@Composable
fun MediaViewerTopAppBar(
    title: String,
    subtitle: String?,
    actions: @Composable RowScope.() -> Unit,
    containerAlpha: Float = 1f
) {
    val appColors = LocalAppColors.current
    AppTopAppBar(
        title = title,
        subtitle = subtitle,
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = appColors.appBarContainer.copy(alpha = containerAlpha),
            navigationIconContentColor = appColors.onAppBar,
            titleContentColor = appColors.onAppBar,
            actionIconContentColor = appColors.onAppBar,
            subtitleContentColor = appColors.onAppBar
        )
    )
}

/**
 * Shows or hides the system bars, which can still be shown with a swipe while hidden, and makes
 * their icons light over the dark media. Once the viewer isn't shown anymore, like when another
 * screen is opened over it, the system bars are shown again.
 */
@Composable
fun MediaViewerSystemUiEffect(isShown: Boolean) {
    DarkSystemBarsEffect()
    val activity = LocalActivity.current ?: return
    val view = LocalView.current
    LifecycleStartEffect(isShown) {
        val insetsController = WindowCompat.getInsetsController(activity.window, view)
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (isShown) {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
        onStopOrDispose {
            if (!isShown) {
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }
}

@Composable
fun MediaViewerError(message: String = stringResource(R.string.media_viewer_error)) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(
            painter = painterResource(R.drawable.error_icon_white_240dp),
            contentDescription = null,
            modifier = Modifier.size(240.dp),
            tint = Color.White.copy(alpha = 0.7f)
        )
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            color = Color.White,
            textAlign = TextAlign.Center
        )
    }
}

private const val MIN_SCALE = 0.75f

/**
 * The page on the right fades and shrinks behind the current one, like a stack. The pages on the
 * right need to be drawn behind the current one.
 */
fun Modifier.depthPageTransition(pagerState: PagerState, page: Int): Modifier =
    graphicsLayer {
        val position = (page - pagerState.currentPage) - pagerState.currentPageOffsetFraction
        when {
            position <= 0f -> {
                alpha = if (position < -1f) 0f else 1f
            }
            position <= 1f -> {
                alpha = 1 - position
                translationX = size.width * -position
                val scale = MIN_SCALE + (1 - MIN_SCALE) * (1 - abs(position))
                scaleX = scale
                scaleY = scale
            }
            else -> alpha = 0f
        }
    }

/** The name of the file at [uri] to show, null when it can't be read. */
suspend fun Context.queryDisplayName(uri: Uri): String? =
    withContext(Dispatchers.IO) {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }
            .onFailure { it.printStackTrace() }
            .getOrNull()
    }

private const val TAP_EDGE_FRACTION = 0.3f
private const val UNZOOMED_FRACTION_THRESHOLD = 0.01f
private const val TAP_PAGE_ANIMATION_MILLIS = 150

/** Accumulates rapid page-turn taps so multiple taps during an animation advance by all taps. */
class PagerTapNavigator(
    private val pagerState: PagerState,
    private val coroutineScope: CoroutineScope,
    private val onBoundaryReached: ((isStart: Boolean) -> Unit)? = null
) {
    private var targetPage = pagerState.currentPage
    private var scrollJob: Job? = null

    fun navigateBy(delta: Int) {
        val maxPage = (pagerState.pageCount - 1).coerceAtLeast(0)
        val basePage = if (scrollJob?.isActive == true) targetPage else pagerState.currentPage
        val nextPage = (basePage + delta).coerceIn(0, maxPage)
        if (nextPage == basePage && scrollJob?.isActive != true) {
            if (delta != 0) {
                onBoundaryReached?.invoke(delta < 0)
            }
            return
        }
        targetPage = nextPage
        scrollJob?.cancel()
        scrollJob = coroutineScope.launch {
            pagerState.animateScrollToPage(
                page = nextPage,
                animationSpec = tween(durationMillis = TAP_PAGE_ANIMATION_MILLIS)
            )
        }
    }
}

@Composable
fun rememberPagerTapNavigator(
    pagerState: PagerState,
    onBoundaryReached: ((isStart: Boolean) -> Unit)? = null
): PagerTapNavigator {
    val coroutineScope = rememberCoroutineScope()
    return remember(pagerState, coroutineScope, onBoundaryReached) {
        PagerTapNavigator(pagerState, coroutineScope, onBoundaryReached)
    }
}

/**
 * Intercepts single taps on the left/right 30% edges without waiting for double-tap timeout when
 * the image isn't zoomed in, while leaving swipes, pinches, and center taps untouched.
 */
fun Modifier.imageTapEdgePaging(
    isUnzoomed: () -> Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit
): Modifier =
    pointerInput(isUnzoomed, onPrevious, onNext) {
        val touchSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!isUnzoomed() || size.width <= 0) {
                return@awaitEachGesture
            }
            val fraction = down.position.x / size.width
            val isLeft = fraction < TAP_EDGE_FRACTION
            val isRight = fraction > 1f - TAP_EDGE_FRACTION
            if (!isLeft && !isRight) {
                return@awaitEachGesture
            }
            var isTap = true
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.changes.size > 1) {
                    isTap = false
                    break
                }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (isTap && change.changedToUpIgnoreConsumed()) {
                        change.consume()
                        if (isLeft) onPrevious() else onNext()
                    }
                    break
                }
                if ((change.position - down.position).getDistance() > touchSlop) {
                    isTap = false
                    break
                }
            }
        }
    }

/**
 * Fallback tap handler when the image is zoomed in or tapped in the center area.
 */
fun handleImageTap(
    offset: Offset,
    containerWidth: Int,
    zoomFraction: Float?,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onToggleUi: () -> Unit
) {
    val isUnzoomed = zoomFraction == null || zoomFraction <= UNZOOMED_FRACTION_THRESHOLD
    if (!isUnzoomed || containerWidth <= 0) {
        onToggleUi()
        return
    }
    val fraction = offset.x / containerWidth
    when {
        fraction < TAP_EDGE_FRACTION -> onPrevious()
        fraction > 1f - TAP_EDGE_FRACTION -> onNext()
        else -> onToggleUi()
    }
}
