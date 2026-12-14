/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class EffectiveOutputFormat(val extension: String) {
    JPEG("jpg"),
    PNG("png"),
    WEBP_LOSSY("webp"),
    WEBP_LOSSLESS("webp")
}

sealed class ImageCompressResult {
    data class Compressed(
        val bytes: ByteArray,
        val outputFormat: EffectiveOutputFormat,
        val formatChanged: Boolean,
        val originalSize: Long,
        val compressedSize: Long
    ) : ImageCompressResult()

    data class SkippedAlreadyMinimal(val originalSize: Long) : ImageCompressResult()

    data class SkippedUnsupported(val reason: String) : ImageCompressResult()
}

interface BitmapEncoder {
    fun encode(
        bitmap: Bitmap,
        format: EffectiveOutputFormat,
        quality: Int,
        isSmartDefault: Boolean
    ): ByteArray
}

object DefaultBitmapEncoder : BitmapEncoder {
    override fun encode(
        bitmap: Bitmap,
        format: EffectiveOutputFormat,
        quality: Int,
        isSmartDefault: Boolean
    ): ByteArray {
        val argbBitmap = ensureArgb8888(bitmap)
        val recycleTemp = argbBitmap !== bitmap
        try {
            return when (format) {
                EffectiveOutputFormat.JPEG -> encodeJpeg(argbBitmap, quality)
                EffectiveOutputFormat.PNG -> encodePng(argbBitmap, quality, isSmartDefault)
                EffectiveOutputFormat.WEBP_LOSSY -> encodeWebpLossy(argbBitmap, quality)
                EffectiveOutputFormat.WEBP_LOSSLESS -> encodeWebpLossless(argbBitmap)
            }
        } finally {
            if (recycleTemp) {
                argbBitmap.recycle()
            }
        }
    }

    private fun ensureArgb8888(bitmap: Bitmap): Bitmap {
        if (bitmap.config == Bitmap.Config.ARGB_8888) return bitmap
        return bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: bitmap
    }

    private fun encodeJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val q = quality.coerceIn(1, 100)
        // PPDuck3 uses 4:4:4 chroma subsampling (`-sample 1x1`) + MozJPEG ImageMagick table (`-quant-table 3`)
        // at normal quality; drop to 4:2:0 below q=50 so aggressive target-size budgets can converge smaller.
        val subsample444 = q >= 50
        NativeImageCompressor.encodeJpeg(
            bitmap = bitmap,
            quality = q,
            subsample444 = subsample444,
            quantTable = ImageCompressionOptions.MOZJPEG_QUANT_TABLE_IMAGEMAGICK
        )?.let { return it }

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)
        return out.toByteArray()
    }

    private fun encodePng(bitmap: Bitmap, quality: Int, isSmartDefault: Boolean): ByteArray {
        val quantized = if (isSmartDefault) {
            // Exact PPDuck3 pngquant range: 10-98, falling back to lossless on quality-too-low.
            NativeImageCompressor.encodePngQuant(
                bitmap = bitmap,
                minQuality = ImageCompressionOptions.SMART_PNG_MIN_QUALITY,
                maxQuality = ImageCompressionOptions.SMART_PNG_MAX_QUALITY,
                speed = 4
            )
        } else if (quality < 100) {
            val maxQ = quality.coerceIn(1, 99)
            val minQ = max(0, maxQ - 20)
            NativeImageCompressor.encodePngQuant(
                bitmap = bitmap,
                minQuality = minQ,
                maxQuality = maxQ,
                speed = 4
            )
        } else {
            null
        }
        if (quantized != null) {
            // Hook point for future oxipng lossless post-optimization.
            return quantized
        }
        NativeImageCompressor.encodePngLossless(bitmap)?.let { return it }

        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun encodeWebpLossy(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, quality.coerceIn(1, 100), out)
        return out.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun encodeWebpLossless(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSLESS
        } else {
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, 100, out)
        return out.toByteArray()
    }
}

class ImageCompressor(
    private val cacheDir: File,
    private val encoder: BitmapEncoder = DefaultBitmapEncoder
) {
    fun compress(
        inputBytes: ByteArray,
        options: ImageCompressionOptions
    ): ImageCompressResult {
        val originalSize = inputBytes.size.toLong()
        if (originalSize <= 0L) {
            return ImageCompressResult.SkippedUnsupported("Empty file")
        }

        val detectedFormat = ImageFormatDetector.detect(inputBytes)
        if (detectedFormat == DetectedImageFormat.UNKNOWN) {
            return ImageCompressResult.SkippedUnsupported("Unsupported image format")
        }
        if (ImageFormatDetector.isAnimatedImage(inputBytes)) {
            return ImageCompressResult.SkippedUnsupported("Animated image preserved")
        }

        val effectiveOutputFormat = resolveOutputFormat(detectedFormat, options.outputFormat)
        val isFormatChanged = !isSameFormat(detectedFormat, effectiveOutputFormat)

        val exifMetadata = ExifHelper.readMetadata(inputBytes)

        val decodeOptions = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val rawBitmap = BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, decodeOptions)
            ?: return ImageCompressResult.SkippedUnsupported("Failed to decode image")

        val orientedBitmap = ExifHelper.applyOrientation(rawBitmap, exifMetadata.orientation)
        try {
            val encodedBytes = when (options.mode) {
                ImageCompressMode.SMART -> encodeSmart(orientedBitmap, effectiveOutputFormat)
                ImageCompressMode.QUALITY -> encoder.encode(
                    bitmap = orientedBitmap,
                    format = effectiveOutputFormat,
                    quality = options.quality.coerceIn(
                        ImageCompressionOptions.MIN_QUALITY,
                        ImageCompressionOptions.MAX_QUALITY
                    ),
                    isSmartDefault = false
                )
                ImageCompressMode.TARGET_SIZE -> compressToTargetSize(
                    bitmap = orientedBitmap,
                    format = effectiveOutputFormat,
                    targetSizeBytes = options.targetSizeBytes.coerceAtLeast(4L * 1024L),
                    strategy = options.targetSizeStrategy
                )
            }

            val finalBytes = if (options.preserveExif) {
                ExifHelper.writeMetadata(encodedBytes, effectiveOutputFormat, exifMetadata, cacheDir)
            } else {
                encodedBytes
            }

            // Anti-bloat guard: never replace or emit a larger file when format did not change.
            if (!isFormatChanged && finalBytes.size.toLong() >= originalSize) {
                return ImageCompressResult.SkippedAlreadyMinimal(originalSize)
            }

            return ImageCompressResult.Compressed(
                bytes = finalBytes,
                outputFormat = effectiveOutputFormat,
                formatChanged = isFormatChanged,
                originalSize = originalSize,
                compressedSize = finalBytes.size.toLong()
            )
        } finally {
            orientedBitmap.recycle()
        }
    }

    private fun encodeSmart(bitmap: Bitmap, format: EffectiveOutputFormat): ByteArray {
        val defaultQuality = when (format) {
            EffectiveOutputFormat.JPEG -> ImageCompressionOptions.SMART_JPEG_QUALITY
            EffectiveOutputFormat.PNG -> ImageCompressionOptions.SMART_PNG_MAX_QUALITY
            EffectiveOutputFormat.WEBP_LOSSY -> ImageCompressionOptions.SMART_WEBP_QUALITY
            EffectiveOutputFormat.WEBP_LOSSLESS -> 100
        }
        return encoder.encode(bitmap, format, defaultQuality, isSmartDefault = true)
    }

    /**
     * Target-size solver modeled directly after PPDuck3 (`0x14043ecc0` / `0x140440360`):
     * effective target = 0.95 * targetSize with tolerance 1/19 (~5%), converging inside
     * [0.90 * targetSize, targetSize] in at most 8 iterations.
     */
    private fun compressToTargetSize(
        bitmap: Bitmap,
        format: EffectiveOutputFormat,
        targetSizeBytes: Long,
        strategy: TargetSizeStrategy
    ): ByteArray {
        val effectiveTarget = (targetSizeBytes * TARGET_SAFETY_RATIO).toLong().coerceAtLeast(1024L)
        val tolerance = (effectiveTarget * TARGET_TOLERANCE_RATIO).toLong().coerceAtLeast(512L)
        val minAcceptable = (effectiveTarget - tolerance).coerceAtLeast(512L)

        // Fast path: check smart default first; if already under target, return immediately.
        val baseline = encodeSmart(bitmap, format)
        if (baseline.size.toLong() <= targetSizeBytes) {
            return baseline
        }

        // Lossless WebP has no quality parameter; always use resize strategy for target size.
        val effectiveStrategy = if (format == EffectiveOutputFormat.WEBP_LOSSLESS) {
            TargetSizeStrategy.RESIZE
        } else {
            strategy
        }

        return when (effectiveStrategy) {
            TargetSizeStrategy.QUALITY -> binarySearchQuality(
                bitmap = bitmap,
                format = format,
                targetSizeBytes = targetSizeBytes,
                minAcceptable = minAcceptable,
                initialBest = baseline
            )
            TargetSizeStrategy.RESIZE -> binarySearchScale(
                bitmap = bitmap,
                format = format,
                targetSizeBytes = targetSizeBytes,
                minAcceptable = minAcceptable,
                baselineBytes = baseline
            )
        }
    }

    private fun binarySearchQuality(
        bitmap: Bitmap,
        format: EffectiveOutputFormat,
        targetSizeBytes: Long,
        minAcceptable: Long,
        initialBest: ByteArray
    ): ByteArray {
        var low = if (format == EffectiveOutputFormat.PNG) 5 else 10
        var high = 95
        var bestUnder: ByteArray? = null
        var smallestOverall: ByteArray = initialBest

        repeat(MAX_BINARY_SEARCH_ITERATIONS) {
            if (low > high) return@repeat
            val mid = (low + high) ushr 1
            val candidate = encoder.encode(bitmap, format, mid, isSmartDefault = false)
            val size = candidate.size.toLong()

            if (size < smallestOverall.size.toLong()) {
                smallestOverall = candidate
            }
            if (size <= targetSizeBytes) {
                bestUnder = candidate
                if (size >= minAcceptable) {
                    return candidate
                }
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return bestUnder ?: smallestOverall
    }

    private fun binarySearchScale(
        bitmap: Bitmap,
        format: EffectiveOutputFormat,
        targetSizeBytes: Long,
        minAcceptable: Long,
        baselineBytes: ByteArray
    ): ByteArray {
        var minScale = MIN_RESIZE_SCALE
        var maxScale = 1.0
        var bestUnder: ByteArray? = null
        var smallestOverall: ByteArray = baselineBytes

        // Initial guess using area-proportional sqrt ratio, clamped inside [minScale, 0.95].
        var scale = sqrt(targetSizeBytes.toDouble() / baselineBytes.size.toDouble())
            .coerceIn(minScale, 0.95)

        for (step in 0 until MAX_BINARY_SEARCH_ITERATIONS) {
            val targetW = max(1, (bitmap.width * scale).roundToInt())
            val targetH = max(1, (bitmap.height * scale).roundToInt())
            val scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
            val candidate = try {
                encodeSmart(scaled, format)
            } finally {
                if (scaled !== bitmap) {
                    scaled.recycle()
                }
            }

            val size = candidate.size.toLong()
            if (size < smallestOverall.size.toLong()) {
                smallestOverall = candidate
            }
            if (size <= targetSizeBytes) {
                bestUnder = candidate
                if (size >= minAcceptable) {
                    return candidate
                }
                minScale = scale
            } else {
                maxScale = scale
            }
            if (maxScale - minScale < MIN_SCALE_DELTA) {
                break
            }
            scale = (minScale + maxScale) / 2.0
        }
        return bestUnder ?: smallestOverall
    }

    companion object {
        private const val TARGET_SAFETY_RATIO = 0.95
        private const val TARGET_TOLERANCE_RATIO = 1.0 / 19.0
        private const val MAX_BINARY_SEARCH_ITERATIONS = 8
        private const val MIN_RESIZE_SCALE = 0.05
        private const val MIN_SCALE_DELTA = 0.015

        fun resolveOutputFormat(
            detected: DetectedImageFormat,
            requested: ImageCompressFormat
        ): EffectiveOutputFormat = when (requested) {
            ImageCompressFormat.WEBP_LOSSY -> EffectiveOutputFormat.WEBP_LOSSY
            ImageCompressFormat.WEBP_LOSSLESS -> EffectiveOutputFormat.WEBP_LOSSLESS
            ImageCompressFormat.JPEG -> EffectiveOutputFormat.JPEG
            ImageCompressFormat.ORIGINAL -> when (detected) {
                DetectedImageFormat.JPEG -> EffectiveOutputFormat.JPEG
                DetectedImageFormat.PNG -> EffectiveOutputFormat.PNG
                DetectedImageFormat.WEBP -> EffectiveOutputFormat.WEBP_LOSSY
                DetectedImageFormat.BMP -> EffectiveOutputFormat.PNG
                DetectedImageFormat.HEIF -> EffectiveOutputFormat.JPEG
                DetectedImageFormat.GIF, DetectedImageFormat.UNKNOWN -> EffectiveOutputFormat.PNG
            }
        }

        fun isSameFormat(
            detected: DetectedImageFormat,
            effective: EffectiveOutputFormat
        ): Boolean = when (detected) {
            DetectedImageFormat.JPEG -> effective == EffectiveOutputFormat.JPEG
            DetectedImageFormat.PNG -> effective == EffectiveOutputFormat.PNG
            DetectedImageFormat.WEBP ->
                effective == EffectiveOutputFormat.WEBP_LOSSY ||
                    effective == EffectiveOutputFormat.WEBP_LOSSLESS
            else -> false
        }

        /**
         * Pure helper for computing target file name given original file name, output mode,
         * whether format changed, and existing-file collision check.
         */
        fun resolveTargetFileName(
            originalName: String,
            outputFormat: EffectiveOutputFormat,
            outputMode: ImageCompressOutputMode,
            formatChanged: Boolean,
            exists: (String) -> Boolean
        ): String {
            val dot = originalName.lastIndexOf('.')
            val baseName = if (dot > 0) originalName.substring(0, dot) else originalName
            val origExt = if (dot > 0 && dot < originalName.lastIndex) {
                originalName.substring(dot + 1)
            } else {
                ""
            }
            val targetExt = if (formatChanged || origExt.isEmpty()) {
                outputFormat.extension
            } else {
                origExt
            }

            if (outputMode == ImageCompressOutputMode.OVERWRITE) {
                val direct = "$baseName.$targetExt"
                if (!formatChanged || direct.equals(originalName, ignoreCase = true) || !exists(direct)) {
                    return direct
                }
                // Format changed and a file with the new extension already exists; avoid clobbering unrelated file.
                var index = 1
                while (true) {
                    val candidate = "$baseName ($index).$targetExt"
                    if (!exists(candidate)) return candidate
                    index++
                }
            }

            // NEW_FILE mode
            val firstCandidate = if (formatChanged) {
                "$baseName.$targetExt"
            } else {
                "${baseName}_compressed.$targetExt"
            }
            if (!firstCandidate.equals(originalName, ignoreCase = true) && !exists(firstCandidate)) {
                return firstCandidate
            }
            val stem = if (formatChanged) baseName else "${baseName}_compressed"
            var index = 1
            while (true) {
                val candidate = "$stem ($index).$targetExt"
                if (!candidate.equals(originalName, ignoreCase = true) && !exists(candidate)) {
                    return candidate
                }
                index++
            }
        }
    }
}
