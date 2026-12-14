/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ImageCompressorTest {

    @Test
    fun detectMagicBytesForAllFormats() {
        assertEquals(
            DetectedImageFormat.JPEG,
            ImageFormatDetector.detect(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        )
        assertEquals(
            DetectedImageFormat.PNG,
            ImageFormatDetector.detect(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        )
        val staticWebp = "RIFF\u0020\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        assertEquals(DetectedImageFormat.WEBP, ImageFormatDetector.detect(staticWebp))
        assertFalse(ImageFormatDetector.isAnimatedWebp(staticWebp))

        val animatedWebp = ByteArray(24).apply {
            "RIFF".toByteArray().copyInto(this, 0)
            "WEBPVP8X".toByteArray().copyInto(this, 8)
            this[20] = 0x02 // animation flag bit
        }
        assertEquals(DetectedImageFormat.WEBP, ImageFormatDetector.detect(animatedWebp))
        assertTrue(ImageFormatDetector.isAnimatedWebp(animatedWebp))

        val gif = "GIF89a\u0001\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(DetectedImageFormat.GIF, ImageFormatDetector.detect(gif))
        assertTrue(ImageFormatDetector.isAnimatedImage(gif))

        val bmp = byteArrayOf('B'.code.toByte(), 'M'.code.toByte(), 0, 0)
        assertEquals(DetectedImageFormat.BMP, ImageFormatDetector.detect(bmp))

        val heic = "\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1)
        assertEquals(DetectedImageFormat.HEIF, ImageFormatDetector.detect(heic))
    }

    @Test
    fun detectApngVsRegularPng() {
        // Regular PNG: signature + IHDR(0 bytes) + IDAT(0 bytes)
        val regularPng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 0, 'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0
        )
        assertFalse(ImageFormatDetector.isAnimatedPng(regularPng))

        // APNG: signature + acTL chunk before IDAT
        val apng = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 0, 'a'.code.toByte(), 'c'.code.toByte(), 'T'.code.toByte(), 'L'.code.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 'I'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0
        )
        assertTrue(ImageFormatDetector.isAnimatedPng(apng))
    }

    @Test
    fun resolveTargetFileNameHandlesOverwriteAndNewFileCollisions() {
        // Overwrite same format preserves original extension casing
        assertEquals(
            "IMG_001.JPG",
            ImageCompressor.resolveTargetFileName(
                originalName = "IMG_001.JPG",
                outputFormat = EffectiveOutputFormat.JPEG,
                outputMode = ImageCompressOutputMode.OVERWRITE,
                formatChanged = false,
                exists = { true }
            )
        )

        // Overwrite with format change avoids clobbering existing sibling
        assertEquals(
            "shot (1).webp",
            ImageCompressor.resolveTargetFileName(
                originalName = "shot.png",
                outputFormat = EffectiveOutputFormat.WEBP_LOSSY,
                outputMode = ImageCompressOutputMode.OVERWRITE,
                formatChanged = true,
                exists = { it == "shot.webp" }
            )
        )

        // New file same format appends _compressed and increments on collision
        assertEquals(
            "photo_compressed (1).png",
            ImageCompressor.resolveTargetFileName(
                originalName = "photo.png",
                outputFormat = EffectiveOutputFormat.PNG,
                outputMode = ImageCompressOutputMode.NEW_FILE,
                formatChanged = false,
                exists = { it == "photo_compressed.png" }
            )
        )

        // New file with format change uses new extension directly if free
        assertEquals(
            "photo.webp",
            ImageCompressor.resolveTargetFileName(
                originalName = "photo.png",
                outputFormat = EffectiveOutputFormat.WEBP_LOSSY,
                outputMode = ImageCompressOutputMode.NEW_FILE,
                formatChanged = true,
                exists = { false }
            )
        )
    }

    @Test
    fun targetSizeBinarySearchConvergesUnderLimitForQualityAndResize() {
        // Create a real minimal PNG input so BitmapFactory decodes cleanly under Robolectric.
        val srcBitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        srcBitmap.eraseColor(Color.BLUE)
        val inputPng = ByteArrayOutputStream().use { baos ->
            srcBitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            baos.toByteArray()
        }
        srcBitmap.recycle()

        // Synthetic monotonic encoder: size scales linearly with area and quality.
        val syntheticEncoder = object : BitmapEncoder {
            override fun encode(
                bitmap: Bitmap,
                format: EffectiveOutputFormat,
                quality: Int,
                isSmartDefault: Boolean
            ): ByteArray {
                val effectiveQ = if (isSmartDefault) 80 else quality
                val areaRatio = (bitmap.width.toDouble() * bitmap.height.toDouble()) / (200.0 * 200.0)
                val size = (areaRatio * effectiveQ * 1000.0).toInt().coerceAtLeast(1024)
                return ByteArray(size) { 0x42 }
            }
        }

        val cacheDir = createTempDir(prefix = "vfiles_test_cache")
        try {
            val compressor = ImageCompressor(cacheDir, syntheticEncoder)

            // Pad original input so anti-bloat guard does not reject synthetic outputs.
            val targetBytes = 35_000L
            val paddedInput = inputPng + ByteArray(90_000)

            val qualityRes = compressor.compress(
                paddedInput,
                ImageCompressionOptions(
                    mode = ImageCompressMode.TARGET_SIZE,
                    targetSizeBytes = targetBytes,
                    targetSizeStrategy = TargetSizeStrategy.QUALITY,
                    outputFormat = ImageCompressFormat.JPEG,
                    preserveExif = false
                )
            )
            assertTrue(qualityRes is ImageCompressResult.Compressed)
            val qSize = (qualityRes as ImageCompressResult.Compressed).compressedSize
            assertTrue("Expected <= $targetBytes, got $qSize", qSize <= targetBytes)
            assertTrue("Expected close to target (>= 25000), got $qSize", qSize >= 25_000L)

            val resizeRes = compressor.compress(
                paddedInput,
                ImageCompressionOptions(
                    mode = ImageCompressMode.TARGET_SIZE,
                    targetSizeBytes = targetBytes,
                    targetSizeStrategy = TargetSizeStrategy.RESIZE,
                    outputFormat = ImageCompressFormat.JPEG,
                    preserveExif = false
                )
            )
            assertTrue(resizeRes is ImageCompressResult.Compressed)
            val rSize = (resizeRes as ImageCompressResult.Compressed).compressedSize
            assertTrue("Expected <= $targetBytes, got $rSize", rSize <= targetBytes)
            assertTrue("Expected close to target (>= 25000), got $rSize", rSize >= 25_000L)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun antiBloatGuardSkipsWhenSameFormatOutputIsNotSmaller() {
        val srcBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        srcBitmap.eraseColor(Color.RED)
        val inputPng = ByteArrayOutputStream().use { baos ->
            srcBitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)
            baos.toByteArray()
        }
        srcBitmap.recycle()

        val bloatedEncoder = object : BitmapEncoder {
            override fun encode(
                bitmap: Bitmap,
                format: EffectiveOutputFormat,
                quality: Int,
                isSmartDefault: Boolean
            ): ByteArray = ByteArray(inputPng.size + 500)
        }

        val cacheDir = createTempDir(prefix = "vfiles_test_cache")
        try {
            val compressor = ImageCompressor(cacheDir, bloatedEncoder)
            val result = compressor.compress(
                inputPng,
                ImageCompressionOptions(
                    mode = ImageCompressMode.SMART,
                    outputFormat = ImageCompressFormat.ORIGINAL,
                    preserveExif = false
                )
            )
            assertTrue(result is ImageCompressResult.SkippedAlreadyMinimal)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    private fun createTempDir(prefix: String): File =
        File(System.getProperty("java.io.tmpdir"), "${prefix}_${System.nanoTime()}").apply {
            mkdirs()
        }
}
