/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.imagecompress

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.File

internal object ExifHelper {
    // Essential metadata tags to preserve (excludes Thumbnail tags so embedded EXIF thumbnails are stripped).
    private val PRESERVED_TAGS = arrayOf(
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_ARTIST,
        ExifInterface.TAG_BRIGHTNESS_VALUE,
        ExifInterface.TAG_CAMERA_OWNER_NAME,
        ExifInterface.TAG_COLOR_SPACE,
        ExifInterface.TAG_CONTRAST,
        ExifInterface.TAG_COPYRIGHT,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
        ExifInterface.TAG_EXPOSURE_INDEX,
        ExifInterface.TAG_EXPOSURE_MODE,
        ExifInterface.TAG_EXPOSURE_PROGRAM,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_GAIN_CONTROL,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LATITUDE_REF,
        ExifInterface.TAG_GPS_LONGITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF,
        ExifInterface.TAG_GPS_PROCESSING_METHOD,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_LENS_MAKE,
        ExifInterface.TAG_LENS_MODEL,
        ExifInterface.TAG_LIGHT_SOURCE,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_SATURATION,
        ExifInterface.TAG_SCENE_CAPTURE_TYPE,
        ExifInterface.TAG_SHARPNESS,
        ExifInterface.TAG_SHUTTER_SPEED_VALUE,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_SUBSEC_TIME,
        ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_USER_COMMENT,
        ExifInterface.TAG_WHITE_BALANCE
    )

    data class ExifMetadata(
        val orientation: Int,
        val attributes: Map<String, String>
    )

    fun readMetadata(inputBytes: ByteArray): ExifMetadata {
        return try {
            val exif = ExifInterface(ByteArrayInputStream(inputBytes))
            val orientation = exif.getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
            val attrs = LinkedHashMap<String, String>()
            for (tag in PRESERVED_TAGS) {
                val value = exif.getAttribute(tag)
                if (!value.isNullOrEmpty()) {
                    attrs[tag] = value
                }
            }
            ExifMetadata(orientation, attrs)
        } catch (_: Exception) {
            ExifMetadata(ExifInterface.ORIENTATION_NORMAL, emptyMap())
        }
    }

    /**
     * Rotates/flips [bitmap] according to EXIF [orientation]. Returns the original instance
     * untouched when no transformation is needed; recycles [bitmap] when creating a new one.
     */
    fun applyOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                matrix.setRotate(180f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            else -> return bitmap
        }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated !== bitmap) {
            bitmap.recycle()
        }
        return rotated
    }

    /**
     * Writes preserved EXIF metadata into [encodedBytes] when the output format supports EXIF
     * writing via [ExifInterface] (JPEG on all API levels; WebP on API 29+). Sets orientation to
     * NORMAL because pixels are already rotated upright, and omits any embedded EXIF thumbnail.
     */
    fun writeMetadata(
        encodedBytes: ByteArray,
        targetFormat: EffectiveOutputFormat,
        metadata: ExifMetadata,
        cacheDir: File
    ): ByteArray {
        if (metadata.attributes.isEmpty()) return encodedBytes
        val supported = when (targetFormat) {
            EffectiveOutputFormat.JPEG -> true
            EffectiveOutputFormat.WEBP_LOSSY, EffectiveOutputFormat.WEBP_LOSSLESS ->
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            EffectiveOutputFormat.PNG -> false
        }
        if (!supported) return encodedBytes

        val suffix = ".${targetFormat.extension}"
        val tempFile = File.createTempFile("vfiles_exif_", suffix, cacheDir)
        return try {
            tempFile.writeBytes(encodedBytes)
            val exif = ExifInterface(tempFile)
            for ((tag, value) in metadata.attributes) {
                exif.setAttribute(tag, value)
            }
            exif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL.toString()
            )
            exif.saveAttributes()
            tempFile.readBytes()
        } catch (_: Exception) {
            encodedBytes
        } finally {
            tempFile.delete()
        }
    }
}
