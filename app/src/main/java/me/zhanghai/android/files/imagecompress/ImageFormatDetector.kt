/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType

enum class DetectedImageFormat(val defaultExtension: String) {
    JPEG("jpg"),
    PNG("png"),
    WEBP("webp"),
    GIF("gif"),
    BMP("bmp"),
    HEIF("heic"),
    UNKNOWN("")
}

object ImageFormatDetector {
    private val SUPPORTED_EXTENSIONS = setOf(
        "jpg", "jpeg", "jpe",
        "png",
        "webp",
        "bmp",
        "heic", "heif"
    )

    private val SUPPORTED_MIME_TYPES = setOf(
        "image/jpeg",
        "image/png",
        "image/webp",
        "image/bmp",
        "image/x-ms-bmp",
        "image/heic",
        "image/heif"
    )

    fun isCompressibleImage(file: FileItem): Boolean {
        if (file.attributes.isDirectory) return false
        if (file.mimeType.value.lowercase() in SUPPORTED_MIME_TYPES) return true
        return isCompressibleFileName(file.name)
    }

    fun isCompressibleFileName(fileName: String): Boolean {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return false
        return fileName.substring(dot + 1).lowercase() in SUPPORTED_EXTENSIONS
    }

    fun canCompressSelection(files: Collection<FileItem>): Boolean =
        files.any { it.attributes.isDirectory || isCompressibleImage(it) }

    fun detect(bytes: ByteArray): DetectedImageFormat {
        if (bytes.size < 4) return DetectedImageFormat.UNKNOWN
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return DetectedImageFormat.JPEG
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
        ) {
            return DetectedImageFormat.PNG
        }
        // WebP: RIFF....WEBP
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return DetectedImageFormat.WEBP
        }
        // GIF: GIF87a / GIF89a
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return DetectedImageFormat.GIF
        }
        // BMP: BM
        if (bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) {
            return DetectedImageFormat.BMP
        }
        // HEIF/HEIC/AVIF: ....ftyp(heic|heix|hevc|mif1|msf1)
        if (bytes.size >= 12 &&
            bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
            bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
        ) {
            val brand = String(bytes, 8, 4, Charsets.US_ASCII)
            if (brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")) {
                return DetectedImageFormat.HEIF
            }
        }
        return DetectedImageFormat.UNKNOWN
    }

    /**
     * Detect animated WebP (`VP8X` chunk with animation bit 0x02 set) so we never silently
     * flatten an animated WebP into a static frame.
     */
    fun isAnimatedWebp(bytes: ByteArray): Boolean {
        if (detect(bytes) != DetectedImageFormat.WEBP || bytes.size < 21) return false
        if (bytes[12] == 'V'.code.toByte() && bytes[13] == 'P'.code.toByte() &&
            bytes[14] == '8'.code.toByte() && bytes[15] == 'X'.code.toByte()
        ) {
            val flags = bytes[20].toInt() and 0xFF
            return (flags and 0x02) != 0
        }
        return false
    }

    /**
     * Detect APNG (`acTL` chunk before `IDAT`) so we never silently flatten animated PNGs.
     */
    fun isAnimatedPng(bytes: ByteArray): Boolean {
        if (detect(bytes) != DetectedImageFormat.PNG) return false
        var offset = 8
        while (offset + 8 <= bytes.size) {
            val length = ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
            if (length < 0) return false
            val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (type == "acTL") return true
            if (type == "IDAT") return false
            val next = offset.toLong() + 12L + length.toLong()
            if (next > bytes.size) return false
            offset = next.toInt()
        }
        return false
    }

    fun isAnimatedImage(bytes: ByteArray): Boolean = when (detect(bytes)) {
        DetectedImageFormat.GIF -> true
        DetectedImageFormat.WEBP -> isAnimatedWebp(bytes)
        DetectedImageFormat.PNG -> isAnimatedPng(bytes)
        else -> false
    }

    fun isSupportedMimeType(mimeType: MimeType): Boolean =
        mimeType.value.lowercase() in SUPPORTED_MIME_TYPES
}
