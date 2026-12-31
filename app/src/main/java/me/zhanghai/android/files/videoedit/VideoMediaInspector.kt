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
import android.provider.OpenableColumns
import java8.nio.file.Files
import java8.nio.file.Path
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

data class VideoMetadata(
    val durationMs: Long,
    val rawWidth: Int,
    val rawHeight: Int,
    val rotationDegrees: Int,
    val bitrateBps: Int,
    val frameRate: Float,
    val hasAudio: Boolean,
    val pixelWidthHeightRatio: Float = 1f,
    val fileSizeBytes: Long = 0L
) {
    private val sarAdjustedWidth: Int
        get() {
            if (rawWidth <= 0) return 0
            val sar = pixelWidthHeightRatio
            if (!sar.isFinite() || sar <= 0f || abs(sar - 1f) <= Mp4VideoAspectInfo.SAR_EPSILON) {
                return rawWidth
            }
            return (rawWidth * sar).roundToInt().coerceAtLeast(1)
        }

    val displayWidth: Int
        get() = if (rotationDegrees % 180 == 90) rawHeight else sarAdjustedWidth

    val displayHeight: Int
        get() = if (rotationDegrees % 180 == 90) sarAdjustedWidth else rawHeight
}

object VideoMediaInspector {
    fun inspect(context: Context, uri: Uri): VideoMetadata {
        val retriever = MediaMetadataRetriever()
        val base = try {
            retriever.setDataSource(context, uri)
            readRetrieverMetadata(retriever)
        } finally {
            runCatching { retriever.release() }
        }
        val sizeBytes = queryUriFileSize(context, uri)
        return enrichWithExtractor(base.copy(fileSizeBytes = sizeBytes)) { extractor ->
            extractor.setDataSource(context, uri, null)
        }
    }

    fun inspect(context: Context, path: Path): VideoMetadata {
        val platformMeta = runCatching {
            if (path.isLinuxPath) {
                inspect(path.toFile())
            } else {
                val meta = inspect(context, path.fileProviderUri)
                if (meta.fileSizeBytes > 0L) {
                    meta
                } else {
                    val pathSize = runCatching { Files.size(path) }.getOrDefault(0L).coerceAtLeast(0L)
                    if (pathSize > 0L) meta.copy(fileSizeBytes = pathSize) else meta
                }
            }
        }.getOrNull()
        if (platformMeta != null && platformMeta.durationMs > 0L &&
            platformMeta.rawWidth > 0 && platformMeta.rawHeight > 0
        ) {
            return platformMeta
        }
        val ffMeta = FfmpegFallbackEngine.inspectMetadata(context, path)
        if (ffMeta != null && ffMeta.durationMs > 0L) {
            return ffMeta
        }
        return platformMeta ?: VideoMetadata(
            durationMs = 0L,
            rawWidth = 0,
            rawHeight = 0,
            rotationDegrees = 0,
            bitrateBps = 0,
            frameRate = 30f,
            hasAudio = false
        )
    }

    /**
     * Inspects video metadata and extracts a representative thumbnail using a single
     * [MediaMetadataRetriever] session so callers like [VideoMergeScreen] avoid initializing
     * two separate cross-process retriever instances per clip. Falls back to FFprobe/FFmpeg for
     * legacy containers (WMV, legacy AVI, RMVB, etc.).
     */
    fun inspectWithThumbnail(
        context: Context,
        path: Path,
        maxSizePx: Int = 160
    ): Pair<VideoMetadata, Bitmap?> {
        val platformResult = runCatching {
            if (path.isLinuxPath) {
                val file = path.toFile()
                val retriever = MediaMetadataRetriever()
                val (base, thumbnail) = try {
                    retriever.setDataSource(file.absolutePath)
                    val meta = readRetrieverMetadata(retriever)
                    val thumb = runCatching {
                        extractFirstFrame(retriever, maxSizePx)
                    }.getOrNull()
                    meta to thumb
                } finally {
                    runCatching { retriever.release() }
                }
                finalizeFileMetadata(file, base) to thumbnail
            } else {
                val uri = path.fileProviderUri
                val retriever = MediaMetadataRetriever()
                val (base, thumbnail) = try {
                    setRetrieverDataSource(retriever, context, uri)
                    val meta = readRetrieverMetadata(retriever)
                    val thumb = runCatching {
                        extractFirstFrame(retriever, maxSizePx)
                    }.getOrNull()
                    meta to thumb
                } finally {
                    runCatching { retriever.release() }
                }
                val sizeBytes = queryUriFileSize(context, uri)
                var meta = enrichWithExtractor(base.copy(fileSizeBytes = sizeBytes)) { extractor ->
                    extractor.setDataSource(context, uri, null)
                }
                if (meta.fileSizeBytes <= 0L) {
                    val pathSize = runCatching { Files.size(path) }.getOrDefault(0L).coerceAtLeast(0L)
                    if (pathSize > 0L) {
                        meta = meta.copy(fileSizeBytes = pathSize)
                    }
                }
                meta to thumbnail
            }
        }.getOrNull()

        val meta = if (platformResult != null &&
            platformResult.first.durationMs > 0L &&
            platformResult.first.rawWidth > 0 &&
            platformResult.first.rawHeight > 0
        ) {
            platformResult.first
        } else {
            FfmpegFallbackEngine.inspectMetadata(context, path)
                ?: platformResult?.first
                ?: VideoMetadata(0L, 0, 0, 0, 0, 30f, false)
        }
        val thumb = platformResult?.second ?: FfmpegFallbackEngine.extractFrameAtMs(
            context = context,
            path = path,
            timeMs = 0L,
            maxWidthPx = maxSizePx,
            maxHeightPx = maxSizePx
        )
        return meta to thumb
    }

    fun inspect(file: File): VideoMetadata {
        val retriever = MediaMetadataRetriever()
        val base = try {
            retriever.setDataSource(file.absolutePath)
            readRetrieverMetadata(retriever)
        } finally {
            runCatching { retriever.release() }
        }
        return finalizeFileMetadata(file, base)
    }

    private fun finalizeFileMetadata(file: File, base: VideoMetadata): VideoMetadata {
        var meta = enrichWithExtractor(
            base.copy(fileSizeBytes = file.length().coerceAtLeast(0L))
        ) { extractor ->
            extractor.setDataSource(file.absolutePath)
        }
        if (abs(meta.pixelWidthHeightRatio - 1f) <= Mp4VideoAspectInfo.SAR_EPSILON) {
            val mp4Sar = Mp4AspectRatioPatcher.inspect(file)?.effectivePixelWidthHeightRatio(1f)
            if (mp4Sar != null && mp4Sar.isFinite() && mp4Sar > 0f &&
                abs(mp4Sar - 1f) > Mp4VideoAspectInfo.SAR_EPSILON
            ) {
                meta = meta.copy(pixelWidthHeightRatio = mp4Sar)
            }
        }
        return meta
    }

    private inline fun enrichWithExtractor(
        base: VideoMetadata,
        setSource: (MediaExtractor) -> Unit
    ): VideoMetadata {
        val extractor = MediaExtractor()
        return try {
            setSource(extractor)
            val formats = ArrayList<MediaFormat>(extractor.trackCount)
            for (i in 0 until extractor.trackCount) {
                formats.add(extractor.getTrackFormat(i))
            }
            applyExtractorTrackFormats(base, formats)
        } catch (_: Exception) {
            base.copy(frameRate = if (base.frameRate > 0f) base.frameRate else 30f)
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun applyExtractorTrackFormats(
        base: VideoMetadata,
        formats: Iterable<MediaFormat>
    ): VideoMetadata {
        var width = base.rawWidth
        var height = base.rawHeight
        var rotation = base.rotationDegrees
        var fps = base.frameRate
        var hasAudio = base.hasAudio
        var sar = base.pixelWidthHeightRatio
        for (format in formats) {
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("video/")) {
                if (width <= 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                    width = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
                }
                if (height <= 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                    height = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
                }
                if (rotation == 0 && format.containsKey(MediaFormat.KEY_ROTATION)) {
                    rotation = runCatching {
                        ((format.getInteger(MediaFormat.KEY_ROTATION) % 360) + 360) % 360
                    }.getOrDefault(0)
                }
                val extractedFps = extractFrameRate(format)
                if (extractedFps > 0f && fps <= 0f) {
                    fps = extractedFps
                }
                val extractedSar = extractPixelWidthHeightRatio(format)
                if (abs(extractedSar - 1f) > Mp4VideoAspectInfo.SAR_EPSILON) {
                    sar = extractedSar
                }
            } else if (mime.startsWith("audio/")) {
                hasAudio = true
            }
        }
        return base.copy(
            rawWidth = width,
            rawHeight = height,
            rotationDegrees = rotation,
            frameRate = if (fps > 0f) fps else 30f,
            hasAudio = hasAudio,
            pixelWidthHeightRatio = sar
        )
    }

    fun extractFilmstripThumbnails(
        context: Context,
        uri: Uri,
        count: Int = 8,
        targetHeightPx: Int = 96,
        shouldContinue: () -> Boolean = { true },
        onFrameDecoded: ((Int, Bitmap) -> Unit)? = null
    ): List<Bitmap> {
        if (count <= 0) return emptyList()
        val retriever = MediaMetadataRetriever()
        return try {
            setRetrieverDataSource(retriever, context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (durationMs <= 0L) return emptyList()
            val result = ArrayList<Bitmap>(count)
            val stepUs = (durationMs * 1000L) / count
            for (i in 0 until count) {
                if (!shouldContinue()) break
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
                    onFrameDecoded?.invoke(i, frame)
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
            setRetrieverDataSource(retriever, context, uri)
            extractFirstFrame(retriever, maxSizePx)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractFirstFrame(retriever: MediaMetadataRetriever, maxSizePx: Int): Bitmap? =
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

    private fun setRetrieverDataSource(
        retriever: MediaMetadataRetriever,
        context: Context,
        uri: Uri
    ) {
        if (uri.scheme == "file" && !uri.path.isNullOrEmpty()) {
            retriever.setDataSource(uri.path)
        } else {
            retriever.setDataSource(context, uri)
        }
    }

    internal fun readRetrieverMetadata(retriever: MediaMetadataRetriever): VideoMetadata {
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
        // Leave frameRate as 0f when CAPTURE_FRAMERATE is absent so enrichWithExtractor() can
        // populate the actual track frame rate (e.g. 60fps) before falling back to 30f.
        return VideoMetadata(
            durationMs = durationMs,
            rawWidth = width,
            rawHeight = height,
            rotationDegrees = rotation,
            bitrateBps = bitrate,
            frameRate = if (captureFps > 0f) captureFps else 0f,
            hasAudio = hasAudio
        )
    }

    private fun queryUriFileSize(context: Context, uri: Uri): Long {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it).length().coerceAtLeast(0L) } ?: 0L
        }
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                val col = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (col >= 0 && cursor.moveToFirst() && !cursor.isNull(col)) {
                    cursor.getLong(col).coerceAtLeast(0L)
                } else {
                    0L
                }
            } ?: 0L
        }.getOrDefault(0L)
        if (queried > 0L) return queried
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                afd.length.coerceAtLeast(0L)
            } ?: 0L
        }.getOrDefault(0L)
    }

    private fun extractFrameRate(format: MediaFormat): Float {
        if (!format.containsKey(MediaFormat.KEY_FRAME_RATE)) return 0f
        return runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }
            .recoverCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
            .getOrDefault(0f)
    }

    private fun extractPixelWidthHeightRatio(format: MediaFormat): Float {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            format.containsKey(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH) &&
            format.containsKey(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT)
        ) {
            val sarW = runCatching {
                format.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH)
            }.getOrDefault(0)
            val sarH = runCatching {
                format.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT)
            }.getOrDefault(0)
            if (sarW > 0 && sarH > 0) {
                return sarW.toFloat() / sarH.toFloat()
            }
        }
        if (format.containsKey("sar-width") && format.containsKey("sar-height")) {
            val sarW = runCatching { format.getInteger("sar-width") }.getOrDefault(0)
            val sarH = runCatching { format.getInteger("sar-height") }.getOrDefault(0)
            if (sarW > 0 && sarH > 0) {
                return sarW.toFloat() / sarH.toFloat()
            }
        }
        if (format.containsKey("display-width") && format.containsKey("display-height") &&
            format.containsKey(MediaFormat.KEY_WIDTH) && format.containsKey(MediaFormat.KEY_HEIGHT)
        ) {
            val dispW = runCatching { format.getInteger("display-width") }.getOrDefault(0)
            val dispH = runCatching { format.getInteger("display-height") }.getOrDefault(0)
            val codedW = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
            val codedH = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
            if (dispW > 0 && dispH > 0 && codedW > 0 && codedH > 0) {
                val ratio = (dispW.toDouble() / dispH.toDouble()) /
                    (codedW.toDouble() / codedH.toDouble())
                if (ratio.isFinite() && ratio > 0.0) {
                    return ratio.toFloat()
                }
            }
        }
        return 1f
    }
}
