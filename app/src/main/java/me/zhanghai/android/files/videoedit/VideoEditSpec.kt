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
        override val outputDirectory: @WriteWith<ParcelableParceler> Path? = null
    ) : VideoEditRequest {
        override val primarySource: Path get() = source
        override val outputSuffix: String get() = "trimmed"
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
