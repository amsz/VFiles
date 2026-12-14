/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import android.graphics.Bitmap

/**
 * JNI bridge to libimagecompress.so (MozJPEG 4.1.5 + libimagequant 2.18.0 + libpng 1.6.47).
 */
object NativeImageCompressor {
    val isAvailable: Boolean = try {
        System.loadLibrary("imagecompress")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    /**
     * Encode an ARGB_8888 [bitmap] using MozJPEG with trellis quantization, progressive scan
     * optimization, baseline-compatible quant tables, and optional 4:4:4 chroma subsampling.
     */
    fun encodeJpeg(
        bitmap: Bitmap,
        quality: Int,
        subsample444: Boolean = true,
        quantTable: Int = ImageCompressionOptions.MOZJPEG_QUANT_TABLE_IMAGEMAGICK
    ): ByteArray? {
        if (!isAvailable) return null
        return nativeEncodeJpeg(
            bitmap,
            quality.coerceIn(1, 100),
            subsample444,
            quantTable,
            bitmap.isPremultiplied
        )
    }

    /**
     * Quantize an ARGB_8888 [bitmap] to palette-indexed PNG-8 (+ tRNS alpha) via libimagequant
     * and encode at zlib level 9 via libpng. Returns `null` when image cannot meet [minQuality]
     * (matching pngquant exit status 99) so the caller can fall back to lossless PNG.
     */
    fun encodePngQuant(
        bitmap: Bitmap,
        minQuality: Int = ImageCompressionOptions.SMART_PNG_MIN_QUALITY,
        maxQuality: Int = ImageCompressionOptions.SMART_PNG_MAX_QUALITY,
        speed: Int = 4
    ): ByteArray? {
        if (!isAvailable) return null
        return nativeEncodePngQuant(
            bitmap,
            minQuality.coerceIn(0, 100),
            maxQuality.coerceIn(0, 100),
            speed.coerceIn(1, 10),
            bitmap.isPremultiplied
        )
    }

    /**
     * Encode an ARGB_8888 [bitmap] as optimized lossless PNG via libpng (automatically strips
     * opaque alpha / converts grayscale, uses zlib level 9 and all row filters).
     */
    fun encodePngLossless(bitmap: Bitmap): ByteArray? {
        if (!isAvailable) return null
        return nativeEncodePngLossless(bitmap, bitmap.isPremultiplied)
    }

    @JvmStatic
    private external fun nativeEncodeJpeg(
        bitmap: Bitmap,
        quality: Int,
        subsample444: Boolean,
        quantTable: Int,
        premultiplied: Boolean
    ): ByteArray?

    @JvmStatic
    private external fun nativeEncodePngQuant(
        bitmap: Bitmap,
        minQuality: Int,
        maxQuality: Int,
        speed: Int,
        premultiplied: Boolean
    ): ByteArray?

    @JvmStatic
    private external fun nativeEncodePngLossless(
        bitmap: Bitmap,
        premultiplied: Boolean
    ): ByteArray?
}
