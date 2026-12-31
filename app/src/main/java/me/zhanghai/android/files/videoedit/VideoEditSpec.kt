/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.os.Parcelable
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.util.ParcelableParceler
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

object VideoFormatDetector {
    private val EDITABLE_EXTENSIONS = setOf(
        "mp4", "m4v", "mov", "mkv", "webm", "3gp", "3gpp",
        "ts", "m2ts", "mts", "avi", "wmv", "asf", "flv", "f4v",
        "mpg", "mpeg", "vob", "rmvb", "rm", "ogv"
    )

    // Containers that Android Media3 does not natively demux; route straight to FFmpeg fallback.
    private val FFMPEG_PREFERRED_EXTENSIONS = setOf(
        "wmv", "asf", "rmvb", "rm", "vob", "ogv"
    )

    fun isEditableVideoFileName(fileName: String): Boolean {
        val ext = extractLowerExtension(fileName) ?: return false
        return ext in EDITABLE_EXTENSIONS
    }

    fun isFfmpegPreferredContainer(fileName: String): Boolean {
        val ext = extractLowerExtension(fileName) ?: return false
        return ext in FFMPEG_PREFERRED_EXTENSIONS
    }

    fun isEditableVideo(file: FileItem): Boolean {
        if (file.attributes.isDirectory) return false
        return file.mimeType.isVideo || isEditableVideoFileName(file.path.fileName?.toString().orEmpty())
    }

    fun canMergeSelection(files: Collection<FileItem>): Boolean =
        files.size >= 2 && files.all { isEditableVideo(it) }

    private fun extractLowerExtension(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }
}

/**
 * Normalized crop rectangle in visual display coordinates ([0, 1] top-left origin).
 */
@Parcelize
data class VideoCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f
) : Parcelable {
    val widthFraction: Float get() = (right - left).coerceIn(0f, 1f)
    val heightFraction: Float get() = (bottom - top).coerceIn(0f, 1f)

    val isFullFrame: Boolean
        get() = left <= 0.001f && top <= 0.001f && right >= 0.999f && bottom >= 0.999f

    fun normalized(): VideoCropRect {
        val l = left.coerceIn(0f, 0.95f)
        val t = top.coerceIn(0f, 0.95f)
        val r = right.coerceIn(l + 0.05f, 1f)
        val b = bottom.coerceIn(t + 0.05f, 1f)
        return VideoCropRect(l, t, r, b)
    }

    /**
     * Converts visual [0, 1] (top-down Y) into Media3 [androidx.media3.effect.Crop] NDC [-1, 1]
     * (bottom-up Y: top = +1, bottom = -1).
     */
    fun toMedia3Ndc(): NdcCrop {
        val norm = normalized()
        return NdcCrop(
            left = (2f * norm.left - 1f).coerceIn(-1f, 1f),
            right = (2f * norm.right - 1f).coerceIn(-1f, 1f),
            bottom = (1f - 2f * norm.bottom).coerceIn(-1f, 1f),
            top = (1f - 2f * norm.top).coerceIn(-1f, 1f)
        )
    }

    data class NdcCrop(
        val left: Float,
        val right: Float,
        val bottom: Float,
        val top: Float
    )
}

/**
 * Rotation & flip state where transforms apply in canonical order:
 * flip in source display orientation FIRST, then rotate clockwise by [rotationDegrees].
 * This matches both Compose `graphicsLayer` and Media3 `ScaleAndRotateTransformation`.
 */
@Parcelize
data class VideoRotateFlipSpec(
    val rotationDegrees: Int = 0,
    val flipHorizontal: Boolean = false,
    val flipVertical: Boolean = false
) : Parcelable {
    val normalizedRotationDegrees: Int
        get() = ((rotationDegrees % 360) + 360) % 360

    val isIdentity: Boolean
        get() = normalizedRotationDegrees == 0 && !flipHorizontal && !flipVertical

    val isPureRotation: Boolean
        get() = !flipHorizontal && !flipVertical && normalizedRotationDegrees != 0

    /** Counter-clockwise degrees expected by Media3 `ScaleAndRotateTransformation`. */
    val media3RotationDegrees: Float
        get() = ((360 - normalizedRotationDegrees) % 360).toFloat()

    val scaleX: Float get() = if (flipHorizontal) -1f else 1f
    val scaleY: Float get() = if (flipVertical) -1f else 1f

    fun rotatedClockwise(): VideoRotateFlipSpec =
        copy(rotationDegrees = (normalizedRotationDegrees + 90) % 360)

    fun rotatedCounterClockwise(): VideoRotateFlipSpec =
        copy(rotationDegrees = (normalizedRotationDegrees + 270) % 360)

    /** Flips horizontally relative to what the user currently sees on screen. */
    fun flippedScreenHorizontal(): VideoRotateFlipSpec =
        if (normalizedRotationDegrees == 90 || normalizedRotationDegrees == 270) {
            copy(flipVertical = !flipVertical)
        } else {
            copy(flipHorizontal = !flipHorizontal)
        }

    /** Flips vertically relative to what the user currently sees on screen. */
    fun flippedScreenVertical(): VideoRotateFlipSpec =
        if (normalizedRotationDegrees == 90 || normalizedRotationDegrees == 270) {
            copy(flipHorizontal = !flipHorizontal)
        } else {
            copy(flipVertical = !flipVertical)
        }
}

@Parcelize
data class VideoTrimSegment(
    val startMs: Long,
    val endMs: Long
) : Parcelable {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * Pure non-overlapping, time-ordered multi-segment trim logic shared by [VideoEditorScreen] and
 * [VideoTransformEngine].
 */
object VideoTrimSegments {
    const val MIN_SEGMENT_DURATION_MS = 100L
    const val MIN_ADD_GAP_MS = 500L

    /**
     * Sorts segments by [VideoTrimSegment.startMs], clamps them within `[0, durationMs]`,
     * removes overlaps, and drops segments shorter than [MIN_SEGMENT_DURATION_MS].
     */
    fun normalize(
        segments: List<VideoTrimSegment>,
        durationMs: Long
    ): List<VideoTrimSegment> {
        if (segments.isEmpty()) return emptyList()
        val hasDuration = durationMs > 0L
        val sorted = segments.sortedWith(compareBy<VideoTrimSegment> { it.startMs }.thenBy { it.endMs })
        val result = ArrayList<VideoTrimSegment>(sorted.size)
        var minAllowedStart = 0L
        for (seg in sorted) {
            val clampedStart = seg.startMs.coerceAtLeast(minAllowedStart)
            val clampedEnd = if (hasDuration) {
                seg.endMs.coerceIn(clampedStart, durationMs)
            } else {
                seg.endMs.coerceAtLeast(clampedStart)
            }
            if (clampedEnd - clampedStart >= MIN_SEGMENT_DURATION_MS) {
                result.add(VideoTrimSegment(clampedStart, clampedEnd))
                minAllowedStart = clampedEnd
            }
        }
        return result
    }

    /**
     * Returns the non-overlapping legal `[minStart, maxEnd]` range for editing segment [index].
     */
    fun boundsForIndex(
        segments: List<VideoTrimSegment>,
        index: Int,
        durationMs: Long
    ): LongRange {
        val safeDur = durationMs.coerceAtLeast(0L)
        if (segments.isEmpty() || index !in segments.indices) return 0L..safeDur
        val minStart = if (index > 0) segments[index - 1].endMs.coerceIn(0L, safeDur) else 0L
        val maxEnd = if (index < segments.lastIndex) {
            segments[index + 1].startMs.coerceIn(minStart, safeDur)
        } else {
            safeDur
        }
        return minStart..maxEnd
    }

    /**
     * Updates segment [index] clamped strictly within its non-overlapping neighbor bounds.
     */
    fun updateSegment(
        segments: List<VideoTrimSegment>,
        index: Int,
        newStartMs: Long,
        newEndMs: Long,
        movedEnd: Boolean,
        durationMs: Long,
        minGapMs: Long = MIN_SEGMENT_DURATION_MS
    ): List<VideoTrimSegment> {
        if (index !in segments.indices) return segments
        val bounds = boundsForIndex(segments, index, durationMs)
        val effectiveMinGap = minGapMs.coerceAtLeast(MIN_SEGMENT_DURATION_MS)
            .coerceAtMost((bounds.last - bounds.first).coerceAtLeast(0L))
        var start = newStartMs.coerceIn(bounds.first, bounds.last)
        var end = newEndMs.coerceIn(bounds.first, bounds.last)
        if (end - start < effectiveMinGap) {
            if (!movedEnd) {
                start = (end - effectiveMinGap).coerceAtLeast(bounds.first)
                end = (start + effectiveMinGap).coerceAtMost(bounds.last)
            } else {
                end = (start + effectiveMinGap).coerceAtMost(bounds.last)
                start = (end - effectiveMinGap).coerceAtLeast(bounds.first)
            }
        }
        return segments.toMutableList().apply {
            this[index] = VideoTrimSegment(start, end)
        }
    }

    /**
     * Finds the best gap to insert a new segment:
     * 1. Right after [activeIndex] if that gap is at least [MIN_ADD_GAP_MS] wide.
     * 2. Otherwise the largest remaining gap of at least [MIN_ADD_GAP_MS].
     * Returns `null` when no gap is available.
     */
    fun findNextGap(
        segments: List<VideoTrimSegment>,
        activeIndex: Int,
        durationMs: Long
    ): VideoTrimSegment? {
        if (durationMs < MIN_ADD_GAP_MS) return null
        if (segments.isEmpty()) return VideoTrimSegment(0L, durationMs)

        val safeActive = activeIndex.coerceIn(0, segments.lastIndex)
        val rightStart = segments[safeActive].endMs.coerceIn(0L, durationMs)
        val rightEnd = if (safeActive < segments.lastIndex) {
            segments[safeActive + 1].startMs.coerceIn(rightStart, durationMs)
        } else {
            durationMs
        }
        if (rightEnd - rightStart >= MIN_ADD_GAP_MS) {
            return VideoTrimSegment(rightStart, rightEnd)
        }

        var bestGap: VideoTrimSegment? = null
        fun consider(gapStart: Long, gapEnd: Long) {
            val s = gapStart.coerceIn(0L, durationMs)
            val e = gapEnd.coerceIn(s, durationMs)
            if (e - s >= MIN_ADD_GAP_MS && (bestGap == null || (e - s) > bestGap!!.durationMs)) {
                bestGap = VideoTrimSegment(s, e)
            }
        }
        consider(0L, segments.first().startMs)
        for (i in 0 until segments.lastIndex) {
            consider(segments[i].endMs, segments[i + 1].startMs)
        }
        consider(segments.last().endMs, durationMs)
        return bestGap
    }

    /**
     * Returns whether another segment can be added (either an unused gap exists, or there is a
     * single full-video segment long enough to split into two initial segments).
     */
    fun canAddSegment(
        segments: List<VideoTrimSegment>,
        activeIndex: Int,
        durationMs: Long
    ): Boolean {
        if (findNextGap(segments, activeIndex, durationMs) != null) return true
        return isFullSingleSegmentSplittable(segments, durationMs)
    }

    /**
     * Adds a new segment into the next available gap (or splits a full-length single segment into
     * `[0..40%]` and `[60%..100%]`), returning the updated sorted list and the new active index.
     */
    fun addSegment(
        segments: List<VideoTrimSegment>,
        activeIndex: Int,
        durationMs: Long
    ): Pair<List<VideoTrimSegment>, Int>? {
        val gap = findNextGap(segments, activeIndex, durationMs)
        if (gap != null) {
            val updated = (segments + gap).sortedBy { it.startMs }
            val newIndex = updated.indexOfFirst { it.startMs == gap.startMs && it.endMs == gap.endMs }
                .coerceAtLeast(0)
            return updated to newIndex
        }
        if (isFullSingleSegmentSplittable(segments, durationMs)) {
            val firstEnd = (durationMs * 4L) / 10L
            val secondStart = (durationMs * 6L) / 10L
            val split = listOf(
                VideoTrimSegment(0L, firstEnd),
                VideoTrimSegment(secondStart, durationMs)
            )
            return split to 1
        }
        return null
    }

    /**
     * Removes segment [index] (keeping at least 1 segment) and returns `(updatedList, newActiveIndex)`.
     */
    fun removeSegment(
        segments: List<VideoTrimSegment>,
        index: Int
    ): Pair<List<VideoTrimSegment>, Int> {
        if (segments.size <= 1 || index !in segments.indices) {
            return segments to index.coerceIn(0, (segments.size - 1).coerceAtLeast(0))
        }
        val updated = segments.toMutableList().apply { removeAt(index) }
        val nextActive = index.coerceAtMost(updated.lastIndex)
        return updated to nextActive
    }

    /**
     * Resolves whether active preview playback at [currentPosMs] should jump to the next kept
     * segment (skipping cut-out gaps) or loop back to the first segment's start. Returns `null`
     * when [currentPosMs] is already inside a kept segment.
     */
    fun resolvePlaybackTargetMs(
        currentPosMs: Long,
        segments: List<VideoTrimSegment>
    ): Long? {
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (currentPosMs in (seg.startMs - 100L) until seg.endMs) {
                return null
            }
            if (currentPosMs < seg.startMs - 100L) {
                return seg.startMs
            }
        }
        return segments.first().startMs
    }

    private fun isFullSingleSegmentSplittable(
        segments: List<VideoTrimSegment>,
        durationMs: Long
    ): Boolean {
        if (segments.size != 1 || durationMs < 2_000L) return false
        val only = segments.first()
        return only.startMs <= 100L && only.endMs >= durationMs - 100L
    }
}

sealed interface VideoEditRequest : Parcelable {
    val primarySource: Path
    val outputSuffix: String
    val outputDirectory: Path?

    @Parcelize
    data class Trim(
        val source: @WriteWith<ParcelableParceler> Path,
        val startMs: Long,
        val endMs: Long,
        val quickMode: Boolean,
        val quality: VideoQuality,
        override val outputDirectory: @WriteWith<ParcelableParceler> Path? = null,
        val segments: List<VideoTrimSegment> = emptyList()
    ) : VideoEditRequest {
        override val primarySource: Path get() = source
        override val outputSuffix: String get() = "trimmed"

        val effectiveSegments: List<VideoTrimSegment>
            get() = if (segments.isNotEmpty()) segments else listOf(VideoTrimSegment(startMs, endMs))
    }

    @Parcelize
    data class RotateFlip(
        val source: @WriteWith<ParcelableParceler> Path,
        val spec: VideoRotateFlipSpec,
        val quality: VideoQuality,
        override val outputDirectory: @WriteWith<ParcelableParceler> Path? = null
    ) : VideoEditRequest {
        override val primarySource: Path get() = source
        override val outputSuffix: String get() = "rotated"
    }

    @Parcelize
    data class Crop(
        val source: @WriteWith<ParcelableParceler> Path,
        val cropRect: VideoCropRect,
        val quality: VideoQuality,
        override val outputDirectory: @WriteWith<ParcelableParceler> Path? = null
    ) : VideoEditRequest {
        override val primarySource: Path get() = source
        override val outputSuffix: String get() = "cropped"
    }

    @Parcelize
    data class Merge(
        val sources: List<@WriteWith<ParcelableParceler> Path>,
        val quickMode: Boolean,
        val quality: VideoQuality,
        override val outputDirectory: @WriteWith<ParcelableParceler> Path? = null
    ) : VideoEditRequest {
        override val primarySource: Path get() = sources.first()
        override val outputSuffix: String get() = "merged"
    }
}

object VideoEditGeometry {
    fun toEvenDimension(value: Int, minSize: Int = 16): Int {
        val clamped = max(value, minSize)
        return (clamped and 1.inv()).coerceAtLeast(minSize)
    }

    fun computeCroppedEvenSize(
        displayWidth: Int,
        displayHeight: Int,
        crop: VideoCropRect
    ): Pair<Int, Int> {
        val norm = crop.normalized()
        val rawW = floor((displayWidth * norm.widthFraction).toDouble()).roundToInt()
        val rawH = floor((displayHeight * norm.heightFraction).toDouble()).roundToInt()
        return toEvenDimension(rawW) to toEvenDimension(rawH)
    }

    private val FILE_TIMESTAMP_FORMATTER: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)

    fun formatFileTimestamp(dateTime: LocalDateTime = LocalDateTime.now()): String =
        dateTime.format(FILE_TIMESTAMP_FORMATTER)

    /**
     * Resolves the exported `.mp4` file name keeping the original stem (used for single-video edits
     * after the original file has been renamed to its backup name).
     */
    fun resolveExportedOriginalFileName(
        sourceFileName: String,
        exists: (String) -> Boolean
    ): String {
        val (stem, _) = splitFileName(sourceFileName)
        return resolveUniqueFileName(stem, ".mp4", exists)
    }

    /**
     * Resolves the backup file name `{stem}_{suffix}_{timestamp}.{originalExt}` for the original
     * source file in single-video edits.
     */
    fun resolveBackupFileName(
        sourceFileName: String,
        suffix: String,
        timestamp: String,
        exists: (String) -> Boolean
    ): String {
        val (stem, extWithDot) = splitFileName(sourceFileName)
        return resolveUniqueFileName("${stem}_${suffix}_${timestamp}", extWithDot, exists)
    }

    /**
     * Resolves a new `.mp4` output file name `{stem}_{suffix}_{timestamp}.mp4` without modifying
     * the original source file (used for multi-video merge).
     */
    fun resolveTimestampedOutputFileName(
        sourceFileName: String,
        suffix: String,
        timestamp: String,
        exists: (String) -> Boolean
    ): String {
        val (stem, _) = splitFileName(sourceFileName)
        return resolveUniqueFileName("${stem}_${suffix}_${timestamp}", ".mp4", exists)
    }

    private fun splitFileName(fileName: String): Pair<String, String> {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0) return fileName to ""
        val stem = fileName.substring(0, dot)
        val extWithDot = if (dot < fileName.length - 1) fileName.substring(dot) else ""
        return stem to extWithDot
    }

    private fun resolveUniqueFileName(
        stem: String,
        extWithDot: String,
        exists: (String) -> Boolean
    ): String {
        var candidate = "$stem$extWithDot"
        if (!exists(candidate)) return candidate
        var index = 1
        while (true) {
            candidate = "$stem ($index)$extWithDot"
            if (!exists(candidate)) return candidate
            index++
        }
    }

    fun formatDurationMs(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        val tenths = ((durationMs.coerceAtLeast(0L) % 1000L) / 100L)
        return if (hours > 0) {
            "%d:%02d:%02d.%d".format(hours, minutes, seconds, tenths)
        } else {
            "%02d:%02d.%d".format(minutes, seconds, tenths)
        }
    }
}
