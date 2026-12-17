/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import java8.nio.file.Path
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File

data class VideoMetadata(
    val durationMs: Long,
    val rawWidth: Int,
    val rawHeight: Int,
    val rotationDegrees: Int,
    val bitrateBps: Int,
    val frameRate: Float,
    val hasAudio: Boolean
) {
    val displayWidth: Int
        get() = if (rotationDegrees % 180 == 90) rawHeight else rawWidth

    val displayHeight: Int
        get() = if (rotationDegrees % 180 == 90) rawWidth else rawHeight
}

object VideoMediaInspector {
    fun inspect(context: Context, uri: Uri): VideoMetadata {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            readRetrieverMetadata(retriever)
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun inspect(context: Context, path: Path): VideoMetadata {
        if (path.isLinuxPath) {
            return inspect(path.toFile())
        }
        val uri = path.fileProviderUri
        var meta = inspect(context, uri)
        if (meta.frameRate <= 0f || !meta.hasAudio) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                var fps = meta.frameRate
                var hasAudio = meta.hasAudio
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("video/") && fps <= 0f) {
                        fps = extractFrameRate(format)
                    } else if (mime.startsWith("audio/")) {
                        hasAudio = true
                    }
                }
                meta = meta.copy(
                    frameRate = if (fps > 0f) fps else 30f,
                    hasAudio = hasAudio
                )
            } catch (_: Exception) {
                // Keep retriever values.
            } finally {
                runCatching { extractor.release() }
            }
        }
        return meta
    }

    fun inspect(file: File): VideoMetadata {
        val retriever = MediaMetadataRetriever()
        var meta = try {
            retriever.setDataSource(file.absolutePath)
            readRetrieverMetadata(retriever)
        } finally {
            runCatching { retriever.release() }
        }

        // Supplement frame rate and audio presence from MediaExtractor when missing.
        if (meta.frameRate <= 0f || !meta.hasAudio) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.absolutePath)
                var fps = meta.frameRate
                var hasAudio = meta.hasAudio
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("video/") && fps <= 0f) {
                        fps = extractFrameRate(format)
                    } else if (mime.startsWith("audio/")) {
                        hasAudio = true
                    }
                }
                meta = meta.copy(
                    frameRate = if (fps > 0f) fps else 30f,
                    hasAudio = hasAudio
                )
            } catch (_: Exception) {
                // Keep retriever values.
            } finally {
                runCatching { extractor.release() }
            }
        }
        return meta
    }

    fun extractFilmstripThumbnails(
        context: Context,
        uri: Uri,
        count: Int = 8,
        targetHeightPx: Int = 96
    ): List<Bitmap> {
        if (count <= 0) return emptyList()
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return emptyList()
            val result = ArrayList<Bitmap>(count)
            val stepUs = (durationMs * 1000L) / count
            for (i in 0 until count) {
                val timeUs = (i * stepUs + stepUs / 2L).coerceIn(0L, durationMs * 1000L)
                val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        targetHeightPx * 2,
                        targetHeightPx
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
                if (frame != null) {
                    result.add(frame)
                }
            }
            result
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun extractThumbnail(context: Context, uri: Uri, maxSizePx: Int = 160): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    maxSizePx,
                    maxSizePx
                )
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readRetrieverMetadata(retriever: MediaMetadataRetriever): VideoMetadata {
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull() ?: 0
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull() ?: 0
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull()?.let { ((it % 360) + 360) % 360 } ?: 0
        val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            ?.toIntOrNull() ?: 0
        val captureFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
            ?.toFloatOrNull() ?: 0f
        val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
            ?.equals("yes", ignoreCase = true) == true
        return VideoMetadata(
            durationMs = durationMs,
            rawWidth = width,
            rawHeight = height,
            rotationDegrees = rotation,
            bitrateBps = bitrate,
            frameRate = if (captureFps > 0f) captureFps else 30f,
            hasAudio = hasAudio
        )
    }

    private fun extractFrameRate(format: MediaFormat): Float {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0f
        return runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
            .recoverCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
            .getOrDefault(0f)
    }
}
