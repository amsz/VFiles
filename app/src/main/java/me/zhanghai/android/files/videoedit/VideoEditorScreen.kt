/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.DrawableRes
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.showToast
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToLong

private enum class VideoEditTab(
    @param:StringRes val labelRes: Int,
    @param:DrawableRes val iconRes: Int
) {
    TRIM(R.string.video_edit_tab_trim, R.drawable.cut_icon_control_normal_24dp),
    ROTATE_FLIP(R.string.video_edit_tab_rotate_flip, R.drawable.rotate_right_icon_24dp),
    CROP(R.string.video_edit_tab_crop, R.drawable.crop_icon_24dp)
}

private enum class CropAspectPreset(val label: String, val ratio: Float?) {
    FREE("Free", null),
    SQUARE("1:1", 1f),
    LANDSCAPE_16_9("16:9", 16f / 9f),
    PORTRAIT_9_16("9:16", 9f / 16f),
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_3_4("3:4", 3f / 4f)
}

private data class CropAspectChip(
    val primary: CropAspectPreset,
    val secondary: CropAspectPreset? = null
) {
    fun isSelected(current: CropAspectPreset): Boolean =
        current == primary || (secondary != null && current == secondary)

    fun nextPresetOnClick(current: CropAspectPreset): CropAspectPreset = when {
        secondary == null -> primary
        current == primary -> secondary
        else -> primary
    }

    fun displayedPreset(current: CropAspectPreset): CropAspectPreset =
        if (secondary != null && current == secondary) secondary else primary
}

private val CROP_ASPECT_CHIPS = listOf(
    CropAspectChip(CropAspectPreset.FREE),
    CropAspectChip(CropAspectPreset.SQUARE),
    CropAspectChip(CropAspectPreset.LANDSCAPE_16_9, CropAspectPreset.PORTRAIT_9_16),
    CropAspectChip(CropAspectPreset.RATIO_4_3, CropAspectPreset.RATIO_3_4)
)

private enum class CropDragMode {
    NONE, MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, LEFT, RIGHT, TOP, BOTTOM
}

private const val FILMSTRIP_SLOT_COUNT = 8
private const val PREVIEW_END_SAFETY_MARGIN_MS = 100L

internal sealed interface TimelineHitTarget {
    data object StartHandle : TimelineHitTarget
    data object EndHandle : TimelineHitTarget
    data class SegmentBody(val index: Int) : TimelineHitTarget
    data object None : TimelineHitTarget
}

/**
 * Resolves touch hit-testing on the integrated multi-segment filmstrip timeline:
 * - Active segment's left/right handles take priority (outer slop is generous so handles never
 *   collide on narrow segments; inner slop splits cleanly at the segment midpoint).
 * - Otherwise hits whichever segment body contains `x` so users can tap to switch or long-press
 *   to delete.
 */
internal fun resolveTimelineHitTarget(
    x: Float,
    trackLeft: Float,
    trackWidth: Float,
    durationMs: Long,
    segments: List<VideoTrimSegment>,
    activeIndex: Int,
    handleHitSlopPx: Float
): TimelineHitTarget {
    if (segments.isEmpty() || durationMs <= 0L || trackWidth <= 0f) return TimelineHitTarget.None
    val safeActive = activeIndex.coerceIn(0, segments.lastIndex)
    val durF = durationMs.toFloat()
    val active = segments[safeActive]
    val activeStartX = trackLeft + trackWidth * (active.startMs.toFloat() / durF).coerceIn(0f, 1f)
    val activeEndX = trackLeft + trackWidth * (active.endMs.toFloat() / durF).coerceIn(0f, 1f)
    val activeMidX = (activeStartX + activeEndX) / 2f
    val innerSlop = min(handleHitSlopPx * 0.45f, (activeEndX - activeStartX) / 2f)

    val inStartHandle = x in (activeStartX - handleHitSlopPx)..(activeStartX + innerSlop) && x <= activeMidX
    val inEndHandle = x in (activeEndX - innerSlop)..(activeEndX + handleHitSlopPx) && x >= activeMidX
    if (inStartHandle && inEndHandle) {
        return if (abs(x - activeStartX) <= abs(x - activeEndX)) {
            TimelineHitTarget.StartHandle
        } else {
            TimelineHitTarget.EndHandle
        }
    }
    if (inStartHandle) return TimelineHitTarget.StartHandle
    if (inEndHandle) return TimelineHitTarget.EndHandle

    for (i in segments.indices) {
        val seg = segments[i]
        val segStartX = trackLeft + trackWidth * (seg.startMs.toFloat() / durF).coerceIn(0f, 1f)
        val segEndX = trackLeft + trackWidth * (seg.endMs.toFloat() / durF).coerceIn(0f, 1f)
        if (x in segStartX..segEndX) {
            return TimelineHitTarget.SegmentBody(i)
        }
    }
    return TimelineHitTarget.None
}

/**
 * Clamps preview seek targets slightly before the end of the stream so seeking to `durationMs`
 * while scrubbing always lands on a real tail video frame instead of hitting EOS. Export range
 * values (`trimEndMs`) are untouched.
 */
internal fun resolveSafePreviewSeekMs(
    targetMs: Long,
    metadataDurationMs: Long,
    playerDurationMs: Long
): Long {
    val effectiveDuration = when {
        playerDurationMs > 0L && metadataDurationMs > 0L -> minOf(playerDurationMs, metadataDurationMs)
        playerDurationMs > 0L -> playerDurationMs
        metadataDurationMs > 0L -> metadataDurationMs
        else -> return targetMs.coerceAtLeast(0L)
    }
    val maxPreviewMs = if (effectiveDuration > PREVIEW_END_SAFETY_MARGIN_MS * 2L) {
        effectiveDuration - PREVIEW_END_SAFETY_MARGIN_MS
    } else {
        (effectiveDuration / 2L).coerceAtLeast(0L)
    }
    return targetMs.coerceIn(0L, maxPreviewMs)
}

@OptIn(UnstableApi::class)
@Composable
fun VideoEditorScreen(
    sourcePath: Path,
    onExport: (VideoEditRequest) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val uri = remember(sourcePath) {
        if (sourcePath.isLinuxPath) Uri.fromFile(sourcePath.toFile()) else sourcePath.fileProviderUri
    }
    val fileName = remember(sourcePath) { sourcePath.fileName?.toString().orEmpty() }

    var selectedTab by remember { mutableStateOf(VideoEditTab.TRIM) }
    var metadata by remember { mutableStateOf<VideoMetadata?>(null) }
    var filmstrip by remember {
        mutableStateOf<List<ImageBitmap?>>(List(FILMSTRIP_SLOT_COUNT) { null })
    }

    // Trim state (supports 1 or more non-overlapping time-ordered segments)
    var trimSegments by remember(sourcePath) {
        mutableStateOf(listOf(VideoTrimSegment(0L, 0L)))
    }
    var activeSegmentIndex by remember(sourcePath) { mutableIntStateOf(0) }
    var quickTrim by remember { mutableStateOf(true) }
    var fastTrimCheck by remember { mutableStateOf<FastTrimCheckResult?>(null) }
    var isScrubbingTrim by remember { mutableStateOf(false) }
    var lastMovedTrimEnd by remember { mutableStateOf(false) }
    var lastScrubSeekRealtimeMs by remember { mutableLongStateOf(0L) }
    var isScrubbingPreview by remember { mutableStateOf(false) }
    var previewScrubPositionMs by remember { mutableLongStateOf(0L) }
    var lastPreviewSeekRealtimeMs by remember { mutableLongStateOf(0L) }

    // Rotate & Flip state
    var rotateFlip by remember { mutableStateOf(VideoRotateFlipSpec()) }

    // Crop state
    var cropRect by remember { mutableStateOf(VideoCropRect()) }
    var cropPreset by remember { mutableStateOf(CropAspectPreset.FREE) }

    // Shared output quality (initialized from Settings.VIDEO_QUALITY)
    var quality by remember { mutableStateOf(Settings.VIDEO_QUALITY.value) }
    val isRemoteSource = remember(sourcePath) { !sourcePath.isLinuxPath }
    var remoteExportDir by remember { mutableStateOf(Settings.REMOTE_VIDEO_EXPORT_DIRECTORY.value) }

    // Player & playback position (reuse open remote SeekableByteChannel across preview seeks;
    // prefer standard hardware base-layer decoding for compatible Dolby Vision profiles so
    // offscreen TextureView preview does not fail on proprietary Dolby decoders; fall back to
    // FFmpeg still-frame preview for legacy containers/codecs such as WMV/ASF/RMVB/DivX).
    var useDefaultCodecSelector by remember(sourcePath) { mutableStateOf(false) }
    var ffmpegPreviewMode by remember(sourcePath) {
        mutableStateOf(VideoFormatDetector.isFfmpegPreferredContainer(fileName))
    }
    var ffmpegPreviewFrame by remember(sourcePath) { mutableStateOf<ImageBitmap?>(null) }
    var ffmpegPreviewRequestMs by remember(sourcePath) { mutableLongStateOf(0L) }
    val managedRemoteFactory = remember(context, sourcePath, isRemoteSource, useDefaultCodecSelector, ffmpegPreviewMode) {
        if (isRemoteSource && !ffmpegPreviewMode) {
            PathSeekableDataSource.managedFactoryFor(
                uriToPath = mapOf(uri to sourcePath),
                fallbackFactory = DefaultDataSource.Factory(context)
            )
        } else {
            null
        }
    }
    val player = remember(context, uri, managedRemoteFactory, useDefaultCodecSelector, ffmpegPreviewMode) {
        val renderersFactory = DefaultRenderersFactory(context).apply {
            if (!useDefaultCodecSelector) {
                setMediaCodecSelector(DolbyVisionFallbackCodecSelector)
            }
            setEnableDecoderFallback(true)
        }
        ExoPlayer.Builder(context, renderersFactory).apply {
            if (managedRemoteFactory != null) {
                setMediaSourceFactory(DefaultMediaSourceFactory(managedRemoteFactory))
            }
        }.build().apply {
            if (!ffmpegPreviewMode) {
                setMediaItem(MediaItem.fromUri(uri))
                // Keep REPEAT_MODE_OFF so seeking near or to durationMs while paused never wraps
                // around to frame 0; active playback looping is handled explicitly below.
                repeatMode = Player.REPEAT_MODE_OFF
                prepare()
            }
            playWhenReady = false
        }
    }
    DisposableEffect(player, managedRemoteFactory) {
        onDispose {
            // Release ExoPlayer first (waits for playback thread shutdown) before closing channels.
            player.release()
            runCatching { managedRemoteFactory?.close() }
        }
    }
    LifecycleStartEffect(player) { onStopOrDispose { player.pause() } }

    var isPlaying by remember { mutableStateOf(false) }
    var currentPositionMs by remember { mutableLongStateOf(0L) }
    val latestSelectedTab by rememberUpdatedState(selectedTab)
    val latestTrimSegments by rememberUpdatedState(trimSegments)

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // Rare Dolby Vision Profile 5 inputs have no HEVC base layer; fall back to the
                // platform default selector once. If ExoPlayer still cannot decode (e.g. legacy
                // AVI/DivX/WMV3), switch to FFmpeg still-frame preview mode.
                if (!useDefaultCodecSelector) {
                    useDefaultCodecSelector = true
                } else {
                    ffmpegPreviewMode = true
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (!isScrubbingPreview) {
                    currentPositionMs = player.currentPosition.coerceAtLeast(0L)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (!isScrubbingPreview) {
                    currentPositionMs = newPosition.positionMs.coerceAtLeast(0L)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    if (trimSegments.size == 1 && trimSegments.first().endMs <= 0L) {
                        val d = player.duration
                        if (d > 0L) {
                            trimSegments = listOf(VideoTrimSegment(0L, d))
                            activeSegmentIndex = 0
                        }
                    }
                    if (!isScrubbingPreview) {
                        currentPositionMs = player.currentPosition.coerceAtLeast(0L)
                    }
                } else if (playbackState == Player.STATE_ENDED && player.playWhenReady) {
                    // Only loop back to start during active playback, never during paused scrubbing.
                    val loopTarget = if (latestSelectedTab == VideoEditTab.TRIM) {
                        latestTrimSegments.firstOrNull()?.startMs ?: 0L
                    } else {
                        0L
                    }
                    player.seekTo(loopTarget)
                    player.play()
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    LaunchedEffect(sourcePath, ffmpegPreviewMode, ffmpegPreviewRequestMs) {
        if (!ffmpegPreviewMode) return@LaunchedEffect
        if (ffmpegPreviewRequestMs > 0L) {
            delay(120L)
        }
        val frame = withContext(Dispatchers.IO) {
            FfmpegFallbackEngine.extractFrameAtMs(
                context = context,
                path = sourcePath,
                timeMs = ffmpegPreviewRequestMs
            )?.asImageBitmap()
        }
        if (frame != null) {
            ffmpegPreviewFrame = frame
        }
    }

    LaunchedEffect(sourcePath) {
        fastTrimCheck = null
        filmstrip = List(FILMSTRIP_SLOT_COUNT) { null }
        val preferFfmpeg = VideoFormatDetector.isFfmpegPreferredContainer(fileName)
        coroutineScope {
            val metaDeferred = async(Dispatchers.IO) {
                runCatching { VideoMediaInspector.inspect(context, sourcePath) }.getOrNull()
            }
            val trimSupportDeferred = async(Dispatchers.IO) {
                Mp4LosslessRemuxer.checkFastTrimSupport(context, sourcePath)
            }
            val uiScope = this
            val thumbsJob = launch(Dispatchers.IO) {
                var decodedCount = 0
                if (!preferFfmpeg) {
                    val decoded = VideoMediaInspector.extractFilmstripThumbnails(
                        context = context,
                        uri = uri,
                        count = FILMSTRIP_SLOT_COUNT,
                        shouldContinue = { isActive },
                        onFrameDecoded = { index, bitmap ->
                            decodedCount++
                            val imageBitmap = bitmap.asImageBitmap()
                            uiScope.launch(Dispatchers.Main.immediate) {
                                if (index in 0 until FILMSTRIP_SLOT_COUNT) {
                                    filmstrip = filmstrip.toMutableList().also { it[index] = imageBitmap }
                                }
                            }
                        }
                    )
                    decodedCount = maxOf(decodedCount, decoded.size)
                }
                if (decodedCount == 0 && isActive) {
                    val metaForThumbs = metaDeferred.await()
                    val durMs = metaForThumbs?.durationMs ?: 0L
                    if (durMs > 0L) {
                        FfmpegFallbackEngine.extractFilmstripThumbnails(
                            context = context,
                            path = sourcePath,
                            durationMs = durMs,
                            count = FILMSTRIP_SLOT_COUNT,
                            shouldContinue = { isActive },
                            onFrameDecoded = { index, bitmap ->
                                val imageBitmap = bitmap.asImageBitmap()
                                uiScope.launch(Dispatchers.Main.immediate) {
                                    if (index in 0 until FILMSTRIP_SLOT_COUNT) {
                                        filmstrip = filmstrip.toMutableList().also { it[index] = imageBitmap }
                                    }
                                    if (index == 0 && ffmpegPreviewMode && ffmpegPreviewFrame == null) {
                                        ffmpegPreviewFrame = imageBitmap
                                    }
                                }
                            }
                        )
                    }
                }
            }
            val meta = metaDeferred.await()
            metadata = meta
            if (meta != null && meta.durationMs > 0L &&
                trimSegments.size == 1 && trimSegments.first().endMs <= 0L
            ) {
                trimSegments = listOf(VideoTrimSegment(0L, meta.durationMs))
                activeSegmentIndex = 0
            }
            val trimSupport = trimSupportDeferred.await()
            fastTrimCheck = trimSupport
            if (!trimSupport.supported) {
                quickTrim = false
            }
            thumbsJob.join()
        }
    }

    // Keep playhead updated and skip cut-out gaps across kept trim segments only while actively
    // playing (zero idle polling while paused).
    LaunchedEffect(
        player,
        isPlaying,
        selectedTab,
        trimSegments,
        isScrubbingTrim,
        isScrubbingPreview
    ) {
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            val pos = player.currentPosition.coerceAtLeast(0L)
            if (!isScrubbingPreview) {
                currentPositionMs = pos
            }
            if (selectedTab == VideoEditTab.TRIM && !isScrubbingTrim && player.isPlaying) {
                val jumpTo = VideoTrimSegments.resolvePlaybackTargetMs(pos, trimSegments)
                if (jumpTo != null) {
                    player.seekTo(jumpTo)
                }
            }
            delay(80L)
        }
    }

    val durationMs = metadata?.durationMs ?: player.duration.coerceAtLeast(0L)
    val safeActiveSegmentIndex = activeSegmentIndex.coerceIn(0, (trimSegments.size - 1).coerceAtLeast(0))
    val activeSegment = trimSegments.getOrElse(safeActiveSegmentIndex) { VideoTrimSegment(0L, durationMs) }
    val canUseQuickTrim = fastTrimCheck?.supported != false
    val effectiveQuickTrim = quickTrim && canUseQuickTrim
    val estimatedSize = when (selectedTab) {
        VideoEditTab.TRIM -> VideoOutputSizeEstimator.estimateTrimSegments(
            metadata = metadata,
            segments = trimSegments,
            quickMode = effectiveQuickTrim,
            quality = quality
        )
        VideoEditTab.ROTATE_FLIP -> VideoOutputSizeEstimator.estimateRotateFlip(
            metadata = metadata,
            spec = rotateFlip,
            quality = quality
        )
        VideoEditTab.CROP -> VideoOutputSizeEstimator.estimateCrop(
            metadata = metadata,
            cropRect = cropRect,
            quality = quality
        )
    }
    val canExport = when (selectedTab) {
        VideoEditTab.TRIM -> durationMs > 0L && trimSegments.any { it.durationMs >= VideoTrimSegments.MIN_SEGMENT_DURATION_MS }
        VideoEditTab.ROTATE_FLIP -> !rotateFlip.isIdentity
        VideoEditTab.CROP -> !cropRect.isFullFrame
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = fileName.ifEmpty { stringResource(R.string.video_edit_title) },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            painter = painterResource(R.drawable.close_icon_white_24dp),
                            contentDescription = stringResource(android.R.string.cancel)
                        )
                    }
                },
                actions = {
                    Button(
                        onClick = {
                            val exportDir = if (isRemoteSource) remoteExportDir else null
                            val request: VideoEditRequest = when (selectedTab) {
                                VideoEditTab.TRIM -> {
                                    val normalized = VideoTrimSegments.normalize(trimSegments, durationMs)
                                        .ifEmpty { listOf(activeSegment) }
                                    VideoEditRequest.Trim(
                                        source = sourcePath,
                                        startMs = normalized.first().startMs,
                                        endMs = normalized.last().endMs,
                                        quickMode = effectiveQuickTrim,
                                        quality = quality,
                                        outputDirectory = exportDir,
                                        segments = normalized
                                    )
                                }
                                VideoEditTab.ROTATE_FLIP -> VideoEditRequest.RotateFlip(
                                    source = sourcePath,
                                    spec = rotateFlip,
                                    quality = quality,
                                    outputDirectory = exportDir
                                )
                                VideoEditTab.CROP -> VideoEditRequest.Crop(
                                    source = sourcePath,
                                    cropRect = cropRect.normalized(),
                                    quality = quality,
                                    outputDirectory = exportDir
                                )
                            }
                            onExport(request)
                        },
                        enabled = canExport,
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Text(stringResource(R.string.video_edit_action_export))
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                VideoEditTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = {
                            isScrubbingPreview = false
                            selectedTab = tab
                        },
                        icon = {
                            Icon(
                                painter = painterResource(tab.iconRes),
                                contentDescription = stringResource(tab.labelRes)
                            )
                        },
                        label = { Text(stringResource(tab.labelRes)) }
                    )
                }
            }
        }
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            // Video preview stage
            VideoPreviewStage(
                player = player,
                metadata = metadata,
                selectedTab = selectedTab,
                rotateFlip = rotateFlip,
                cropRect = cropRect,
                cropPreset = cropPreset,
                isPlaying = isPlaying,
                isScrubbing = isScrubbingTrim || isScrubbingPreview,
                ffmpegPreviewMode = ffmpegPreviewMode,
                ffmpegPreviewFrame = ffmpegPreviewFrame,
                onCropRectChange = { cropRect = it },
                onTogglePlay = {
                    if (ffmpegPreviewMode) return@VideoPreviewStage
                    if (player.isPlaying) {
                        player.pause()
                    } else {
                        if (selectedTab == VideoEditTab.TRIM) {
                            val pos = player.currentPosition.coerceAtLeast(0L)
                            val jumpTo = VideoTrimSegments.resolvePlaybackTargetMs(pos, trimSegments)
                            if (jumpTo != null || pos >= activeSegment.endMs - 100L) {
                                player.seekTo(jumpTo ?: activeSegment.startMs)
                            }
                        } else if (player.playbackState == Player.STATE_ENDED ||
                            (durationMs > 200L && player.currentPosition >= durationMs - 120L)
                        ) {
                            player.seekTo(0L)
                        }
                        player.play()
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            )

            // Active tool control panel
            Surface(
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (isRemoteSource) {
                        RemoteExportDirectoryBar(
                            exportDirectory = remoteExportDir,
                            onDirectoryChange = { picked ->
                                remoteExportDir = picked
                                Settings.REMOTE_VIDEO_EXPORT_DIRECTORY.putValue(picked)
                            }
                        )
                    }
                    if ((selectedTab == VideoEditTab.ROTATE_FLIP || selectedTab == VideoEditTab.CROP) &&
                        durationMs > 0L
                    ) {
                        PreviewSeekBar(
                            positionMs = if (isScrubbingPreview) previewScrubPositionMs else currentPositionMs,
                            durationMs = durationMs,
                            onSeekChange = { targetMs ->
                                isScrubbingPreview = true
                                previewScrubPositionMs = targetMs
                                if (player.playWhenReady) {
                                    player.pause()
                                }
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastPreviewSeekRealtimeMs >= 60L) {
                                    lastPreviewSeekRealtimeMs = now
                                    player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                                    val safeSeekMs = resolveSafePreviewSeekMs(targetMs, durationMs, player.duration)
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onSeekFinished = {
                                isScrubbingPreview = false
                                currentPositionMs = previewScrubPositionMs
                                val safeSeekMs = resolveSafePreviewSeekMs(
                                    previewScrubPositionMs,
                                    durationMs,
                                    player.duration
                                )
                                if (ffmpegPreviewMode) {
                                    ffmpegPreviewRequestMs = safeSeekMs
                                } else {
                                    player.pause()
                                    player.setSeekParameters(SeekParameters.EXACT)
                                    player.seekTo(safeSeekMs)
                                }
                            }
                        )
                    }
                    when (selectedTab) {
                        VideoEditTab.TRIM -> TrimControlPanel(
                            durationMs = durationMs,
                            currentPositionMsProvider = { currentPositionMs },
                            segments = trimSegments,
                            activeSegmentIndex = safeActiveSegmentIndex,
                            filmstrip = filmstrip,
                            quickMode = effectiveQuickTrim,
                            canUseQuickMode = canUseQuickTrim,
                            fastTrimCheck = fastTrimCheck,
                            quality = quality,
                            onSelectSegment = { idx ->
                                activeSegmentIndex = idx.coerceIn(0, trimSegments.lastIndex)
                                val target = trimSegments[activeSegmentIndex].startMs
                                val safeSeekMs = resolveSafePreviewSeekMs(target, durationMs, player.duration)
                                currentPositionMs = target
                                if (ffmpegPreviewMode) {
                                    ffmpegPreviewRequestMs = safeSeekMs
                                } else {
                                    player.pause()
                                    player.setSeekParameters(SeekParameters.EXACT)
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onAddSegment = {
                                val added = VideoTrimSegments.addSegment(trimSegments, safeActiveSegmentIndex, durationMs)
                                if (added != null) {
                                    val (updatedList, newIdx) = added
                                    trimSegments = updatedList
                                    activeSegmentIndex = newIdx
                                    val target = updatedList[newIdx].startMs
                                    val safeSeekMs = resolveSafePreviewSeekMs(target, durationMs, player.duration)
                                    currentPositionMs = target
                                    if (ffmpegPreviewMode) {
                                        ffmpegPreviewRequestMs = safeSeekMs
                                    } else {
                                        player.pause()
                                        player.setSeekParameters(SeekParameters.EXACT)
                                        player.seekTo(safeSeekMs)
                                    }
                                }
                            },
                            onRemoveSegment = { idx ->
                                val (updatedList, nextIdx) = VideoTrimSegments.removeSegment(trimSegments, idx)
                                trimSegments = updatedList
                                activeSegmentIndex = nextIdx
                                val target = updatedList[nextIdx].startMs
                                val safeSeekMs = resolveSafePreviewSeekMs(target, durationMs, player.duration)
                                currentPositionMs = target
                                if (ffmpegPreviewMode) {
                                    ffmpegPreviewRequestMs = safeSeekMs
                                } else {
                                    player.pause()
                                    player.setSeekParameters(SeekParameters.EXACT)
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onRangeChange = { newStart, newEnd, movedEnd ->
                                isScrubbingTrim = true
                                lastMovedTrimEnd = movedEnd
                                val minGapMs = min(500L, durationMs / 10L).coerceAtLeast(VideoTrimSegments.MIN_SEGMENT_DURATION_MS)
                                val updated = VideoTrimSegments.updateSegment(
                                    segments = trimSegments,
                                    index = safeActiveSegmentIndex,
                                    newStartMs = newStart,
                                    newEndMs = newEnd,
                                    movedEnd = movedEnd,
                                    durationMs = durationMs,
                                    minGapMs = minGapMs
                                )
                                trimSegments = updated
                                if (player.playWhenReady) {
                                    player.pause()
                                }
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (now - lastScrubSeekRealtimeMs >= 60L) {
                                    lastScrubSeekRealtimeMs = now
                                    player.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                                    val seg = updated[safeActiveSegmentIndex]
                                    val seekTarget = if (movedEnd) seg.endMs else seg.startMs
                                    val safeSeekMs = resolveSafePreviewSeekMs(seekTarget, durationMs, player.duration)
                                    currentPositionMs = seekTarget
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onRangeChangeFinished = {
                                isScrubbingTrim = false
                                val seg = trimSegments.getOrElse(safeActiveSegmentIndex) { activeSegment }
                                val seekTarget = if (lastMovedTrimEnd) seg.endMs else seg.startMs
                                val safeSeekMs = resolveSafePreviewSeekMs(seekTarget, durationMs, player.duration)
                                currentPositionMs = seekTarget
                                if (ffmpegPreviewMode) {
                                    ffmpegPreviewRequestMs = safeSeekMs
                                } else {
                                    player.pause()
                                    player.setSeekParameters(SeekParameters.EXACT)
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onNudgeRange = { newStart, newEnd, movedEnd ->
                                isScrubbingTrim = false
                                lastMovedTrimEnd = movedEnd
                                val minGapMs = min(500L, durationMs / 10L).coerceAtLeast(VideoTrimSegments.MIN_SEGMENT_DURATION_MS)
                                val updated = VideoTrimSegments.updateSegment(
                                    segments = trimSegments,
                                    index = safeActiveSegmentIndex,
                                    newStartMs = newStart,
                                    newEndMs = newEnd,
                                    movedEnd = movedEnd,
                                    durationMs = durationMs,
                                    minGapMs = minGapMs
                                )
                                trimSegments = updated
                                val seg = updated[safeActiveSegmentIndex]
                                val seekTarget = if (movedEnd) seg.endMs else seg.startMs
                                val safeSeekMs = resolveSafePreviewSeekMs(seekTarget, durationMs, player.duration)
                                currentPositionMs = seekTarget
                                if (ffmpegPreviewMode) {
                                    ffmpegPreviewRequestMs = safeSeekMs
                                } else {
                                    player.pause()
                                    player.setSeekParameters(SeekParameters.EXACT)
                                    player.seekTo(safeSeekMs)
                                }
                            },
                            onQuickModeChange = { quickTrim = it },
                            onQualityChange = { quality = it }
                        )

                        VideoEditTab.ROTATE_FLIP -> RotateFlipControlPanel(
                            spec = rotateFlip,
                            quality = quality,
                            onSpecChange = { rotateFlip = it },
                            onQualityChange = { quality = it }
                        )

                        VideoEditTab.CROP -> CropControlPanel(
                            metadata = metadata,
                            cropRect = cropRect,
                            selectedPreset = cropPreset,
                            quality = quality,
                            onPresetSelect = { preset ->
                                cropPreset = preset
                                val ratio = preset.ratio
                                val meta = metadata
                                if (ratio != null && meta != null && meta.displayWidth > 0 && meta.displayHeight > 0) {
                                    cropRect = fitCenteredAspectCrop(
                                        videoWidth = meta.displayWidth.toFloat(),
                                        videoHeight = meta.displayHeight.toFloat(),
                                        targetAspect = ratio
                                    )
                                }
                            },
                            onReset = {
                                cropPreset = CropAspectPreset.FREE
                                cropRect = VideoCropRect()
                            },
                            onQualityChange = { quality = it }
                        )
                    }
                    VideoEstimatedSizeRow(estimate = estimatedSize)
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun VideoPreviewStage(
    player: ExoPlayer,
    metadata: VideoMetadata?,
    selectedTab: VideoEditTab,
    rotateFlip: VideoRotateFlipSpec,
    cropRect: VideoCropRect,
    cropPreset: CropAspectPreset,
    isPlaying: Boolean,
    isScrubbing: Boolean,
    ffmpegPreviewMode: Boolean,
    ffmpegPreviewFrame: ImageBitmap?,
    onCropRectChange: (VideoCropRect) -> Unit,
    onTogglePlay: () -> Unit,
    modifier: Modifier = Modifier
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val videoAspect = remember(metadata) {
        if (metadata != null && metadata.displayWidth > 0 && metadata.displayHeight > 0) {
            metadata.displayWidth.toFloat() / metadata.displayHeight.toFloat()
        } else {
            16f / 9f
        }
    }
    val fittedRect = remember(boxSize, videoAspect) {
        computeFittedRect(boxSize, videoAspect)
    }

    // Extra scale-down when previewing 90°/270° rotation so the rotated frame fits inside Box.
    val rotationFitScale = remember(selectedTab, rotateFlip, boxSize, fittedRect) {
        if (selectedTab == VideoEditTab.ROTATE_FLIP &&
            (rotateFlip.normalizedRotationDegrees == 90 || rotateFlip.normalizedRotationDegrees == 270) &&
            fittedRect.width > 1f && fittedRect.height > 1f && boxSize.width > 0 && boxSize.height > 0
        ) {
            min(boxSize.width / fittedRect.height, boxSize.height / fittedRect.width).coerceAtMost(1f)
        } else {
            1f
        }
    }

    Box(
        modifier = modifier
            .background(Color.Black)
            .onSizeChanged { boxSize = it }
            .then(
                if (selectedTab != VideoEditTab.CROP) {
                    Modifier.clickable(onClick = onTogglePlay)
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        if (ffmpegPreviewMode) {
            if (ffmpegPreviewFrame != null) {
                Image(
                    bitmap = ffmpegPreviewFrame,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            if (selectedTab == VideoEditTab.ROTATE_FLIP) {
                                scaleX = rotateFlip.scaleX * rotationFitScale
                                scaleY = rotateFlip.scaleY * rotationFitScale
                                rotationZ = rotateFlip.normalizedRotationDegrees.toFloat()
                            }
                        }
                )
            } else {
                CircularProgressIndicator(
                    color = Color.White,
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 3.dp
                )
            }
            Surface(
                color = Color.Black.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
            ) {
                Text(
                    text = stringResource(R.string.video_edit_ffmpeg_preview_badge),
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        } else {
            ContentFrame(
                player = player,
                surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        if (selectedTab == VideoEditTab.ROTATE_FLIP) {
                            scaleX = rotateFlip.scaleX * rotationFitScale
                            scaleY = rotateFlip.scaleY * rotationFitScale
                            rotationZ = rotateFlip.normalizedRotationDegrees.toFloat()
                        }
                    }
            )
        }

        if (selectedTab == VideoEditTab.CROP && fittedRect.width > 1f && fittedRect.height > 1f) {
            CropOverlay(
                fittedRect = fittedRect,
                cropRect = cropRect,
                lockedAspectRatio = cropPreset.ratio,
                onCropRectChange = onCropRectChange,
                modifier = Modifier.fillMaxSize()
            )
        }

        // Play / Pause pill button (hidden while scrubbing so it never flickers)
        val buttonAlignment = if (selectedTab == VideoEditTab.CROP) {
            Alignment.BottomEnd
        } else {
            Alignment.Center
        }
        if (!ffmpegPreviewMode && !isScrubbing && (!isPlaying || selectedTab == VideoEditTab.CROP)) {
            IconButton(
                onClick = onTogglePlay,
                modifier = Modifier
                    .align(buttonAlignment)
                    .padding(12.dp)
                    .size(if (selectedTab == VideoEditTab.CROP) 44.dp else 56.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
            ) {
                Icon(
                    painter = painterResource(
                        if (isPlaying) R.drawable.pause_icon_white_24dp else R.drawable.play_icon_white_24dp
                    ),
                    contentDescription = stringResource(
                        if (isPlaying) R.string.pause else R.string.play
                    ),
                    tint = Color.White,
                    modifier = Modifier.size(if (selectedTab == VideoEditTab.CROP) 24.dp else 32.dp)
                )
            }
        }
    }
}

@Composable
private fun TrimControlPanel(
    durationMs: Long,
    currentPositionMsProvider: () -> Long,
    segments: List<VideoTrimSegment>,
    activeSegmentIndex: Int,
    filmstrip: List<ImageBitmap?>,
    quickMode: Boolean,
    canUseQuickMode: Boolean,
    fastTrimCheck: FastTrimCheckResult?,
    quality: VideoQuality,
    onSelectSegment: (Int) -> Unit,
    onAddSegment: () -> Unit,
    onRemoveSegment: (Int) -> Unit,
    onRangeChange: (Long, Long, Boolean) -> Unit,
    onRangeChangeFinished: () -> Unit,
    onNudgeRange: (Long, Long, Boolean) -> Unit,
    onQuickModeChange: (Boolean) -> Unit,
    onQualityChange: (VideoQuality) -> Unit
) {
    if (durationMs <= 0L) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 16.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.video_edit_loading_metadata))
        }
        return
    }

    val safeIndex = activeSegmentIndex.coerceIn(0, (segments.size - 1).coerceAtLeast(0))
    val activeSeg = segments.getOrElse(safeIndex) { VideoTrimSegment(0L, durationMs) }
    val startMs = activeSeg.startMs
    val endMs = activeSeg.endMs
    val bounds = VideoTrimSegments.boundsForIndex(segments, safeIndex, durationMs)
    val totalKeptMs = segments.sumOf { it.durationMs }
    var pendingDeleteIndex by remember { mutableStateOf<Int?>(null) }

    // Time labels
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = stringResource(
                R.string.video_trim_start_format,
                VideoEditGeometry.formatDurationMs(startMs)
            ),
            style = MaterialTheme.typography.labelMedium
        )
        Text(
            text = if (segments.size > 1) {
                stringResource(
                    R.string.video_trim_multi_duration_format,
                    segments.size,
                    VideoEditGeometry.formatDurationMs(totalKeptMs)
                )
            } else {
                stringResource(
                    R.string.video_trim_duration_format,
                    VideoEditGeometry.formatDurationMs(activeSeg.durationMs)
                )
            },
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Text(
            text = stringResource(
                R.string.video_trim_end_format,
                VideoEditGeometry.formatDurationMs(endMs)
            ),
            style = MaterialTheme.typography.labelMedium
        )
    }

    // Integrated multi-segment timeline: drag active handles, tap any segment to switch,
    // long-press any segment to delete (with confirmation when >= 2 segments).
    MultiSegmentFilmstripTimeline(
        durationMs = durationMs,
        currentPositionMsProvider = currentPositionMsProvider,
        segments = segments,
        activeIndex = safeIndex,
        filmstrip = filmstrip,
        onSelectSegment = onSelectSegment,
        onRequestDeleteSegment = { idx ->
            if (segments.size > 1 && idx in segments.indices) {
                pendingDeleteIndex = idx
            }
        },
        onRangeChange = onRangeChange,
        onRangeChangeFinished = onRangeChangeFinished
    )

    // Left [-1s|+1s] — Center [+ 分段] — Right [-1s|+1s]
    val minGapMs = min(500L, durationMs / 10L).coerceAtLeast(VideoTrimSegments.MIN_SEGMENT_DURATION_MS)
    val nudgeStepMs = 1000L
    val canAdd = VideoTrimSegments.canAddSegment(segments, safeIndex, durationMs)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrimNudgeButtonGroup(
            backEnabled = startMs > bounds.first,
            forwardEnabled = startMs < endMs - minGapMs,
            onBack = {
                val newStart = (startMs - nudgeStepMs).coerceAtLeast(bounds.first)
                onNudgeRange(newStart, endMs, false)
            },
            onForward = {
                val newStart = (startMs + nudgeStepMs).coerceAtMost(endMs - minGapMs)
                onNudgeRange(newStart, endMs, false)
            }
        )
        FilledTonalButton(
            onClick = onAddSegment,
            enabled = canAdd,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            modifier = Modifier.height(34.dp)
        ) {
            Icon(
                painter = painterResource(R.drawable.add_icon_white_24dp),
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.video_trim_add_segment),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TrimNudgeButtonGroup(
            backEnabled = endMs > startMs + minGapMs,
            forwardEnabled = endMs < bounds.last,
            onBack = {
                val newEnd = (endMs - nudgeStepMs).coerceAtLeast(startMs + minGapMs)
                onNudgeRange(startMs, newEnd, true)
            },
            onForward = {
                val newEnd = (endMs + nudgeStepMs).coerceAtMost(bounds.last)
                onNudgeRange(startMs, newEnd, true)
            }
        )
    }

    val deleteIdx = pendingDeleteIndex
    if (deleteIdx != null && deleteIdx in segments.indices && segments.size > 1) {
        val targetSeg = segments[deleteIdx]
        AlertDialog(
            onDismissRequest = { pendingDeleteIndex = null },
            title = {
                Text(stringResource(R.string.video_trim_delete_segment_title, deleteIdx + 1))
            },
            text = {
                Text(
                    "${VideoEditGeometry.formatDurationMs(targetSeg.startMs)} – " +
                        VideoEditGeometry.formatDurationMs(targetSeg.endMs)
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteIndex = null
                        onRemoveSegment(deleteIdx)
                    }
                ) {
                    Text(stringResource(R.string.remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteIndex = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    // Quick Trim vs Slow Trim switcher
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        SegmentedButton(
            selected = quickMode,
            onClick = { if (canUseQuickMode) onQuickModeChange(true) },
            enabled = canUseQuickMode,
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            label = { Text(stringResource(R.string.video_trim_mode_quick)) }
        )
        SegmentedButton(
            selected = !quickMode,
            onClick = { onQuickModeChange(false) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            label = { Text(stringResource(R.string.video_trim_mode_slow)) }
        )
    }

    if (quickMode) {
        Text(
            text = stringResource(R.string.video_trim_mode_quick_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        val unsupportedHint = if (fastTrimCheck != null && !fastTrimCheck.supported) {
            when (fastTrimCheck.reason) {
                FastTrimIncompatibleReason.UNSUPPORTED_CONTAINER ->
                    stringResource(R.string.video_trim_fast_unsupported_container)
                FastTrimIncompatibleReason.UNSUPPORTED_VIDEO_CODEC,
                FastTrimIncompatibleReason.UNSUPPORTED_AUDIO_CODEC ->
                    stringResource(R.string.video_trim_fast_unsupported_codec)
                else ->
                    stringResource(R.string.video_trim_fast_unsupported_generic)
            }
        } else {
            null
        }
        if (unsupportedHint != null) {
            Text(
                text = unsupportedHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        VideoQualitySelectorRow(
            quality = quality,
            onQualityChange = onQualityChange
        )
    }
}

@Composable
private fun MultiSegmentFilmstripTimeline(
    durationMs: Long,
    currentPositionMsProvider: () -> Long,
    segments: List<VideoTrimSegment>,
    activeIndex: Int,
    filmstrip: List<ImageBitmap?>,
    onSelectSegment: (Int) -> Unit,
    onRequestDeleteSegment: (Int) -> Unit,
    onRangeChange: (Long, Long, Boolean) -> Unit,
    onRangeChangeFinished: () -> Unit
) {
    val handleWidthDp = 12.dp
    val haptic = LocalHapticFeedback.current
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimaryColor = MaterialTheme.colorScheme.onPrimary

    val latestDurationMs by rememberUpdatedState(durationMs)
    val latestSegments by rememberUpdatedState(segments)
    val latestActiveIndex by rememberUpdatedState(activeIndex)
    val latestOnSelectSegment by rememberUpdatedState(onSelectSegment)
    val latestOnRequestDeleteSegment by rememberUpdatedState(onRequestDeleteSegment)
    val latestOnRangeChange by rememberUpdatedState(onRangeChange)
    val latestOnRangeChangeFinished by rememberUpdatedState(onRangeChangeFinished)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .pointerInput(Unit) {
                val handleWidthPx = handleWidthDp.toPx()
                val handleHitSlopPx = 22.dp.toPx()
                val touchSlop = viewConfiguration.touchSlop
                val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val totalW = size.width.toFloat()
                    val trackLeft = handleWidthPx
                    val trackWidth = (totalW - 2f * handleWidthPx).coerceAtLeast(1f)
                    val dur = latestDurationMs.coerceAtLeast(1L)
                    val segs = latestSegments
                    val actIdx = latestActiveIndex.coerceIn(0, (segs.size - 1).coerceAtLeast(0))

                    when (val hit = resolveTimelineHitTarget(
                        x = down.position.x,
                        trackLeft = trackLeft,
                        trackWidth = trackWidth,
                        durationMs = dur,
                        segments = segs,
                        activeIndex = actIdx,
                        handleHitSlopPx = handleHitSlopPx
                    )) {
                        TimelineHitTarget.StartHandle, TimelineHitTarget.EndHandle -> {
                            val draggingEnd = hit == TimelineHitTarget.EndHandle
                            down.consume()
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val curSeg = latestSegments.getOrElse(latestActiveIndex) { break }
                                val frac = ((change.position.x - trackLeft) / trackWidth).coerceIn(0f, 1f)
                                val targetMs = (frac * dur).roundToLong()
                                if (draggingEnd) {
                                    latestOnRangeChange(curSeg.startMs, targetMs, true)
                                } else {
                                    latestOnRangeChange(targetMs, curSeg.endMs, false)
                                }
                                change.consume()
                            }
                            latestOnRangeChangeFinished()
                        }

                        is TimelineHitTarget.SegmentBody -> {
                            val tappedIndex = hit.index
                            val downPos = down.position
                            var movedOutOfSlop = false
                            val releasedBeforeTimeout = withTimeoutOrNull(longPressTimeoutMs) {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id }
                                        ?: return@withTimeoutOrNull false
                                    if (!change.pressed) {
                                        return@withTimeoutOrNull true
                                    }
                                    if (hypot(
                                            change.position.x - downPos.x,
                                            change.position.y - downPos.y
                                        ) > touchSlop
                                    ) {
                                        movedOutOfSlop = true
                                        return@withTimeoutOrNull false
                                    }
                                }
                            }
                            if (releasedBeforeTimeout == true && !movedOutOfSlop) {
                                if (tappedIndex != latestActiveIndex) {
                                    latestOnSelectSegment(tappedIndex)
                                }
                            } else if (releasedBeforeTimeout == null && !movedOutOfSlop) {
                                if (latestSegments.size > 1) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    latestOnRequestDeleteSegment(tappedIndex)
                                }
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    change.consume()
                                    if (!change.pressed) break
                                }
                            }
                        }

                        TimelineHitTarget.None -> Unit
                    }
                }
            }
    ) {
        // Filmstrip thumbnails inset horizontally by handleWidthDp so handles at 0% / 100% stay
        // fully inside the touchable container and away from system edge-back gestures.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = handleWidthDp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color.Black)
        ) {
            if (filmstrip.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxSize()) {
                    filmstrip.forEach { imageBitmap ->
                        if (imageBitmap != null) {
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        } else {
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }
        }

        // Segment overlays, handles, and playhead drawn in a single Canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            val handleW = handleWidthDp.toPx()
            val trackLeft = handleW
            val trackRight = (size.width - handleW).coerceAtLeast(trackLeft)
            val trackW = (trackRight - trackLeft).coerceAtLeast(1f)
            val durF = durationMs.toFloat().coerceAtLeast(1f)
            val scrim = Color.Black.copy(alpha = 0.62f)
            val cornerR = CornerRadius(4.dp.toPx(), 4.dp.toPx())

            var cursorX = trackLeft
            segments.forEachIndexed { idx, seg ->
                val segStartX = trackLeft + trackW * (seg.startMs.toFloat() / durF).coerceIn(0f, 1f)
                val segEndX = trackLeft + trackW * (seg.endMs.toFloat() / durF).coerceIn(0f, 1f)
                if (segStartX > cursorX) {
                    drawRect(scrim, Offset(cursorX, 0f), Size(segStartX - cursorX, size.height))
                }
                if (idx != activeIndex) {
                    val segW = (segEndX - segStartX).coerceAtLeast(2f)
                    drawRect(
                        color = primaryColor.copy(alpha = 0.16f),
                        topLeft = Offset(segStartX, 0f),
                        size = Size(segW, size.height)
                    )
                    drawRect(
                        color = primaryColor.copy(alpha = 0.6f),
                        topLeft = Offset(segStartX, 0f),
                        size = Size(segW, size.height),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
                cursorX = maxOf(cursorX, segEndX)
            }
            if (cursorX < trackRight) {
                drawRect(scrim, Offset(cursorX, 0f), Size(trackRight - cursorX, size.height))
            }

            // Active segment top/bottom border + left/right outer drag handles
            val activeSeg = segments.getOrNull(activeIndex)
            if (activeSeg != null) {
                val aStartX = trackLeft + trackW * (activeSeg.startMs.toFloat() / durF).coerceIn(0f, 1f)
                val aEndX = trackLeft + trackW * (activeSeg.endMs.toFloat() / durF).coerceIn(0f, 1f)
                val borderH = 3.dp.toPx()
                val segW = (aEndX - aStartX).coerceAtLeast(2f)
                // Top and bottom borders
                drawRect(primaryColor, Offset(aStartX, 0f), Size(segW, borderH))
                drawRect(primaryColor, Offset(aStartX, size.height - borderH), Size(segW, borderH))

                // Left handle
                val leftHandleX = aStartX - handleW
                drawRoundRect(
                    color = primaryColor,
                    topLeft = Offset(leftHandleX, 0f),
                    size = Size(handleW, size.height),
                    cornerRadius = cornerR
                )
                val gripH = 18.dp.toPx()
                val gripY1 = (size.height - gripH) / 2f
                val gripY2 = gripY1 + gripH
                val gripStroke = 2.dp.toPx()
                drawLine(
                    color = onPrimaryColor,
                    start = Offset(leftHandleX + handleW / 2f, gripY1),
                    end = Offset(leftHandleX + handleW / 2f, gripY2),
                    strokeWidth = gripStroke,
                    cap = StrokeCap.Round
                )

                // Right handle
                drawRoundRect(
                    color = primaryColor,
                    topLeft = Offset(aEndX, 0f),
                    size = Size(handleW, size.height),
                    cornerRadius = cornerR
                )
                drawLine(
                    color = onPrimaryColor,
                    start = Offset(aEndX + handleW / 2f, gripY1),
                    end = Offset(aEndX + handleW / 2f, gripY2),
                    strokeWidth = gripStroke,
                    cap = StrokeCap.Round
                )
            }

            // Playhead line (deferred draw-phase read -> zero recomposition while playing)
            val posFrac = (currentPositionMsProvider().toFloat() / durF).coerceIn(0f, 1f)
            val playX = trackLeft + trackW * posFrac
            drawLine(
                color = Color.White,
                start = Offset(playX, 0f),
                end = Offset(playX, size.height),
                strokeWidth = 2.dp.toPx()
            )
        }
    }
}

@Composable
private fun TrimNudgeButtonGroup(
    backEnabled: Boolean,
    forwardEnabled: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    modifier: Modifier = Modifier
) {
    val outlineColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, outlineColor),
        color = Color.Transparent,
        modifier = modifier.height(34.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(enabled = backEnabled, onClick = onBack)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.video_trim_nudge_back_1s),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (backEnabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    }
                )
            }
            VerticalDivider(
                thickness = 1.dp,
                color = outlineColor,
                modifier = Modifier.fillMaxHeight()
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(enabled = forwardEnabled, onClick = onForward)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.video_trim_nudge_forward_1s),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (forwardEnabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    }
                )
            }
        }
    }
}

@Composable
private fun PreviewSeekBar(
    positionMs: Long,
    durationMs: Long,
    onSeekChange: (Long) -> Unit,
    onSeekFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val safeDuration = durationMs.coerceAtLeast(1L)
    val clampedPos = positionMs.coerceIn(0L, safeDuration)
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = VideoEditGeometry.formatDurationMs(clampedPos),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Slider(
            value = clampedPos.toFloat(),
            onValueChange = { raw ->
                onSeekChange(raw.toLong().coerceIn(0L, safeDuration))
            },
            onValueChangeFinished = onSeekFinished,
            valueRange = 0f..safeDuration.toFloat(),
            modifier = Modifier
                .weight(1f)
                .height(32.dp)
        )
        Text(
            text = VideoEditGeometry.formatDurationMs(safeDuration),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RotateFlipControlPanel(
    spec: VideoRotateFlipSpec,
    quality: VideoQuality,
    onSpecChange: (VideoRotateFlipSpec) -> Unit,
    onQualityChange: (VideoQuality) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilledTonalButton(
            onClick = { onSpecChange(spec.rotatedCounterClockwise()) },
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                painter = painterResource(R.drawable.rotate_left_icon_24dp),
                contentDescription = stringResource(R.string.video_rotate_left),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.video_rotate_left_short), maxLines = 1)
        }
        FilledTonalButton(
            onClick = { onSpecChange(spec.rotatedClockwise()) },
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                painter = painterResource(R.drawable.rotate_right_icon_24dp),
                contentDescription = stringResource(R.string.video_rotate_right),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.video_rotate_right_short), maxLines = 1)
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = { onSpecChange(spec.flippedScreenHorizontal()) },
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                painter = painterResource(R.drawable.flip_horizontal_icon_24dp),
                contentDescription = stringResource(R.string.video_flip_horizontal),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.video_flip_horizontal), maxLines = 1)
        }
        OutlinedButton(
            onClick = { onSpecChange(spec.flippedScreenVertical()) },
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                painter = painterResource(R.drawable.flip_vertical_icon_24dp),
                contentDescription = stringResource(R.string.video_flip_vertical),
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(stringResource(R.string.video_flip_vertical), maxLines = 1)
        }
        if (!spec.isIdentity) {
            TextButton(onClick = { onSpecChange(VideoRotateFlipSpec()) }) {
                Text(stringResource(R.string.reset))
            }
        }
    }

    if (spec.isPureRotation || spec.isIdentity) {
        Text(
            text = stringResource(R.string.video_rotate_lossless_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        VideoQualitySelectorRow(
            quality = quality,
            onQualityChange = onQualityChange
        )
    }
}

@Composable
private fun CropControlPanel(
    metadata: VideoMetadata?,
    cropRect: VideoCropRect,
    selectedPreset: CropAspectPreset,
    quality: VideoQuality,
    onPresetSelect: (CropAspectPreset) -> Unit,
    onReset: () -> Unit,
    onQualityChange: (VideoQuality) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val outputLabel = if (metadata != null && metadata.displayWidth > 0 && metadata.displayHeight > 0) {
            val (w, h) = VideoEditGeometry.computeCroppedEvenSize(
                metadata.displayWidth,
                metadata.displayHeight,
                cropRect
            )
            stringResource(R.string.video_crop_output_size_format, w, h)
        } else {
            stringResource(R.string.video_edit_tab_crop)
        }
        Text(
            text = outputLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary
        )
        if (!cropRect.isFullFrame) {
            TextButton(onClick = onReset) {
                Text(stringResource(R.string.reset))
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CROP_ASPECT_CHIPS.forEach { chip ->
            val selected = chip.isSelected(selectedPreset)
            val displayed = chip.displayedPreset(selectedPreset)
            FilterChip(
                selected = selected,
                onClick = { onPresetSelect(chip.nextPresetOnClick(selectedPreset)) },
                label = {
                    val baseLabel = if (displayed == CropAspectPreset.FREE) {
                        stringResource(R.string.video_crop_aspect_free)
                    } else {
                        displayed.label
                    }
                    Text(
                        if (selected && chip.secondary != null) {
                            "$baseLabel ⇄"
                        } else {
                            baseLabel
                        }
                    )
                }
            )
        }
    }

    VideoQualitySelectorRow(
        quality = quality,
        onQualityChange = onQualityChange
    )
}

@Composable
private fun CropOverlay(
    fittedRect: Rect,
    cropRect: VideoCropRect,
    lockedAspectRatio: Float?,
    onCropRectChange: (VideoCropRect) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestCrop by rememberUpdatedState(cropRect)
    val latestFitted by rememberUpdatedState(fittedRect)
    val latestAspect by rememberUpdatedState(lockedAspectRatio)
    val latestOnChange by rememberUpdatedState(onCropRectChange)
    val handleTouchRadiusPx = with(LocalDensity.current) { 28.dp.toPx() }

    Canvas(
        modifier = modifier.pointerInput(Unit) {
            var dragMode = CropDragMode.NONE
            detectDragGestures(
                onDragStart = { pos ->
                    val r = toPixelRect(latestFitted, latestCrop)
                    dragMode = hitTestCropHandle(pos, r, handleTouchRadiusPx)
                },
                onDragEnd = { dragMode = CropDragMode.NONE },
                onDragCancel = { dragMode = CropDragMode.NONE },
                onDrag = { change, dragAmount ->
                    if (dragMode == CropDragMode.NONE) return@detectDragGestures
                    change.consume()
                    val fit = latestFitted
                    if (fit.width <= 1f || fit.height <= 1f) return@detectDragGestures
                    val dx = dragAmount.x / fit.width
                    val dy = dragAmount.y / fit.height
                    val updated = applyCropDrag(
                        rect = latestCrop,
                        mode = dragMode,
                        dx = dx,
                        dy = dy,
                        videoAspect = fit.width / fit.height,
                        lockedAspect = latestAspect
                    )
                    latestOnChange(updated)
                }
            )
        }
    ) {
        val r = toPixelRect(fittedRect, cropRect)
        val scrim = Color.Black.copy(alpha = 0.58f)

        // Dim outside areas within the fitted video frame
        drawRect(scrim, Offset(fittedRect.left, fittedRect.top), Size(fittedRect.width, (r.top - fittedRect.top).coerceAtLeast(0f)))
        drawRect(scrim, Offset(fittedRect.left, r.bottom), Size(fittedRect.width, (fittedRect.bottom - r.bottom).coerceAtLeast(0f)))
        drawRect(scrim, Offset(fittedRect.left, r.top), Size((r.left - fittedRect.left).coerceAtLeast(0f), r.height))
        drawRect(scrim, Offset(r.right, r.top), Size((fittedRect.right - r.right).coerceAtLeast(0f), r.height))

        // Rule-of-thirds grid
        val gridColor = Color.White.copy(alpha = 0.45f)
        val gridStroke = 1.dp.toPx()
        for (i in 1..2) {
            val gx = r.left + r.width * i / 3f
            val gy = r.top + r.height * i / 3f
            drawLine(gridColor, Offset(gx, r.top), Offset(gx, r.bottom), gridStroke)
            drawLine(gridColor, Offset(r.left, gy), Offset(r.right, gy), gridStroke)
        }

        // Border
        drawRect(
            color = Color.White,
            topLeft = Offset(r.left, r.top),
            size = Size(r.width, r.height),
            style = Stroke(width = 2.dp.toPx())
        )

        // Corner L-brackets
        val cornerLen = min(22.dp.toPx(), min(r.width, r.height) / 3f)
        val cornerStroke = 4.dp.toPx()
        // Top-left
        drawLine(Color.White, Offset(r.left, r.top), Offset(r.left + cornerLen, r.top), cornerStroke)
        drawLine(Color.White, Offset(r.left, r.top), Offset(r.left, r.top + cornerLen), cornerStroke)
        // Top-right
        drawLine(Color.White, Offset(r.right, r.top), Offset(r.right - cornerLen, r.top), cornerStroke)
        drawLine(Color.White, Offset(r.right, r.top), Offset(r.right, r.top + cornerLen), cornerStroke)
        // Bottom-left
        drawLine(Color.White, Offset(r.left, r.bottom), Offset(r.left + cornerLen, r.bottom), cornerStroke)
        drawLine(Color.White, Offset(r.left, r.bottom), Offset(r.left, r.bottom - cornerLen), cornerStroke)
        // Bottom-right
        drawLine(Color.White, Offset(r.right, r.bottom), Offset(r.right - cornerLen, r.bottom), cornerStroke)
        drawLine(Color.White, Offset(r.right, r.bottom), Offset(r.right, r.bottom - cornerLen), cornerStroke)
    }
}

private fun computeFittedRect(container: IntSize, aspectRatio: Float): Rect {
    if (container.width <= 0 || container.height <= 0 || aspectRatio <= 0f) return Rect.Zero
    val cw = container.width.toFloat()
    val ch = container.height.toFloat()
    val containerAspect = cw / ch
    return if (containerAspect > aspectRatio) {
        val h = ch
        val w = h * aspectRatio
        val left = (cw - w) / 2f
        Rect(left, 0f, left + w, h)
    } else {
        val w = cw
        val h = w / aspectRatio
        val top = (ch - h) / 2f
        Rect(0f, top, w, top + h)
    }
}

private fun toPixelRect(fitted: Rect, norm: VideoCropRect): Rect =
    Rect(
        left = fitted.left + norm.left * fitted.width,
        top = fitted.top + norm.top * fitted.height,
        right = fitted.left + norm.right * fitted.width,
        bottom = fitted.top + norm.bottom * fitted.height
    )

private fun hitTestCropHandle(pos: Offset, rect: Rect, radius: Float): CropDragMode {
    fun near(x: Float, y: Float) = hypot(pos.x - x, pos.y - y) <= radius
    if (near(rect.left, rect.top)) return CropDragMode.TOP_LEFT
    if (near(rect.right, rect.top)) return CropDragMode.TOP_RIGHT
    if (near(rect.left, rect.bottom)) return CropDragMode.BOTTOM_LEFT
    if (near(rect.right, rect.bottom)) return CropDragMode.BOTTOM_RIGHT

    val inY = pos.y in (rect.top - radius)..(rect.bottom + radius)
    val inX = pos.x in (rect.left - radius)..(rect.right + radius)
    if (inY && abs(pos.x - rect.left) <= radius) return CropDragMode.LEFT
    if (inY && abs(pos.x - rect.right) <= radius) return CropDragMode.RIGHT
    if (inX && abs(pos.y - rect.top) <= radius) return CropDragMode.TOP
    if (inX && abs(pos.y - rect.bottom) <= radius) return CropDragMode.BOTTOM

    if (pos.x in rect.left..rect.right && pos.y in rect.top..rect.bottom) {
        return CropDragMode.MOVE
    }
    return CropDragMode.NONE
}

private fun applyCropDrag(
    rect: VideoCropRect,
    mode: CropDragMode,
    dx: Float,
    dy: Float,
    videoAspect: Float,
    lockedAspect: Float?
): VideoCropRect {
    val minFrac = 0.10f
    var l = rect.left
    var t = rect.top
    var r = rect.right
    var b = rect.bottom

    if (mode == CropDragMode.MOVE) {
        val w = r - l
        val h = b - t
        val newL = (l + dx).coerceIn(0f, 1f - w)
        val newT = (t + dy).coerceIn(0f, 1f - h)
        return VideoCropRect(newL, newT, newL + w, newT + h)
    }

    when (mode) {
        CropDragMode.TOP_LEFT -> {
            l = (l + dx).coerceIn(0f, r - minFrac)
            t = (t + dy).coerceIn(0f, b - minFrac)
        }
        CropDragMode.TOP_RIGHT -> {
            r = (r + dx).coerceIn(l + minFrac, 1f)
            t = (t + dy).coerceIn(0f, b - minFrac)
        }
        CropDragMode.BOTTOM_LEFT -> {
            l = (l + dx).coerceIn(0f, r - minFrac)
            b = (b + dy).coerceIn(t + minFrac, 1f)
        }
        CropDragMode.BOTTOM_RIGHT -> {
            r = (r + dx).coerceIn(l + minFrac, 1f)
            b = (b + dy).coerceIn(t + minFrac, 1f)
        }
        CropDragMode.LEFT -> l = (l + dx).coerceIn(0f, r - minFrac)
        CropDragMode.RIGHT -> r = (r + dx).coerceIn(l + minFrac, 1f)
        CropDragMode.TOP -> t = (t + dy).coerceIn(0f, b - minFrac)
        CropDragMode.BOTTOM -> b = (b + dy).coerceIn(t + minFrac, 1f)
        else -> Unit
    }

    if (lockedAspect != null && lockedAspect > 0f && videoAspect > 0f) {
        // Normalize widthFraction / heightFraction = lockedAspect / videoAspect
        val normRatio = lockedAspect / videoAspect
        var w = r - l
        var h = w / normRatio
        if (mode == CropDragMode.TOP || mode == CropDragMode.BOTTOM) {
            h = b - t
            w = h * normRatio
        }
        if (w > 1f) {
            w = 1f
            h = w / normRatio
        }
        if (h > 1f) {
            h = 1f
            w = h * normRatio
        }
        if (w < minFrac || h < minFrac) return rect

        when (mode) {
            CropDragMode.TOP_LEFT -> {
                l = (r - w).coerceAtLeast(0f)
                t = (b - h).coerceAtLeast(0f)
                r = l + w
                b = t + h
            }
            CropDragMode.TOP_RIGHT -> {
                t = (b - h).coerceAtLeast(0f)
                r = (l + w).coerceAtMost(1f)
                l = r - w
                b = t + h
            }
            CropDragMode.BOTTOM_LEFT -> {
                l = (r - w).coerceAtLeast(0f)
                b = (t + h).coerceAtMost(1f)
                r = l + w
                t = b - h
            }
            else -> {
                r = (l + w).coerceAtMost(1f)
                b = (t + h).coerceAtMost(1f)
                l = (r - w).coerceAtLeast(0f)
                t = (b - h).coerceAtLeast(0f)
            }
        }
    }

    return VideoCropRect(l, t, r, b).normalized()
}

private fun fitCenteredAspectCrop(
    videoWidth: Float,
    videoHeight: Float,
    targetAspect: Float
): VideoCropRect {
    val videoAspect = videoWidth / videoHeight
    val (wFrac, hFrac) = if (videoAspect > targetAspect) {
        (targetAspect / videoAspect).coerceIn(0.1f, 1f) to 1f
    } else {
        1f to (videoAspect / targetAspect).coerceIn(0.1f, 1f)
    }
    val left = (1f - wFrac) / 2f
    val top = (1f - hFrac) / 2f
    return VideoCropRect(left, top, left + wFrac, top + hFrac)
}

@Composable
internal fun RemoteExportDirectoryBar(
    exportDirectory: Path,
    onDirectoryChange: (Path) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(FileListActivity.OpenDirectoryContract()) { picked ->
        if (picked != null) {
            if (picked.isLinuxPath) {
                onDirectoryChange(picked)
            } else {
                context.showToast(R.string.video_edit_export_directory_local_only)
            }
        }
    }
    val initialDir = exportDirectory.takeIf { it.isLinuxPath && it.toFile().isDirectory }
        ?: exportDirectory.parent?.takeIf { it.isLinuxPath && it.toFile().isDirectory }
        ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.value
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { launcher.launch(initialDir) }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                painter = painterResource(R.drawable.directory_icon_white_24dp),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.video_edit_export_directory_label),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = exportDirectory.toUserFriendlyString(),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = stringResource(R.string.video_edit_export_directory_change),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
