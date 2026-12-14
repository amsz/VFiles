/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class ImageCompressMode {
    /** Smart defaults modeled after PPDuck3 (MozJPEG q=67 4:4:4 qt=3, PNG quant 10-98 -> lossless, WebP q=75). */
    SMART,
    /** User-selected quality percentage (10..98). */
    QUALITY,
    /** Binary search to fit within [ImageCompressionOptions.targetSizeBytes]. */
    TARGET_SIZE
}

enum class TargetSizeStrategy {
    /** Keep original width/height and binary-search compression quality. */
    QUALITY,
    /** Keep high visual quality and binary-search image scale factor. */
    RESIZE
}

enum class ImageCompressFormat {
    ORIGINAL,
    WEBP_LOSSY,
    WEBP_LOSSLESS,
    JPEG
}

enum class ImageCompressOutputMode {
    /** Atomically replace original file (skips if compressed size >= original). */
    OVERWRITE,
    /** Save as a new sibling file (with `_compressed` suffix when name would collide). */
    NEW_FILE
}

enum class TargetSizeUnit(val multiplier: Long) {
    KB(1024L),
    MB(1024L * 1024L)
}

@Parcelize
data class ImageCompressionOptions(
    val mode: ImageCompressMode = ImageCompressMode.SMART,
    val quality: Int = DEFAULT_CUSTOM_QUALITY,
    val targetSizeBytes: Long = DEFAULT_TARGET_SIZE_BYTES,
    val targetSizeStrategy: TargetSizeStrategy = TargetSizeStrategy.QUALITY,
    val outputFormat: ImageCompressFormat = ImageCompressFormat.ORIGINAL,
    val outputMode: ImageCompressOutputMode = ImageCompressOutputMode.OVERWRITE,
    val preserveExif: Boolean = true
) : Parcelable {
    companion object {
        const val SMART_JPEG_QUALITY = 67
        const val SMART_WEBP_QUALITY = 75
        const val SMART_PNG_MIN_QUALITY = 10
        const val SMART_PNG_MAX_QUALITY = 98
        const val DEFAULT_CUSTOM_QUALITY = 80
        const val DEFAULT_TARGET_SIZE_BYTES = 200L * 1024L
        const val MIN_QUALITY = 10
        const val MAX_QUALITY = 98
        const val MOZJPEG_QUANT_TABLE_IMAGEMAGICK = 3
    }
}
