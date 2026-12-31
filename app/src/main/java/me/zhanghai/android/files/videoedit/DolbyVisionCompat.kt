/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.media.metrics.LogSessionId
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.ExportException

/**
 * Compatibility helpers for Dolby Vision inputs on devices whose proprietary Dolby decoder
 * (e.g. `c2.dolby.decoder.hevc`) fails on offscreen `TextureView` preview or Media3 transcode
 * tone-mapping pipelines.
 *
 * Dolby Vision Profiles 4/7/8/9/10 carry a standard backward-compatible base layer (e.g. 10-bit
 * HEVC HLG/PQ for Profile 8 `dvhe.08.*`). Routing those profiles to the standard hardware base
 * decoder avoids proprietary Dolby codec crashes while preserving Profile 5 compatibility (which
 * has no base layer and therefore keeps `video/dolby-vision`).
 */
@OptIn(UnstableApi::class)
internal object DolbyVisionCompat {

    fun rewriteToCompatibleBaseFormatIfPossible(format: Format): Format {
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return format
        val altMime = MediaCodecUtil.getAlternativeCodecMimeType(format) ?: return format
        return format.buildUpon()
            .setSampleMimeType(altMime)
            .setCodecs(null)
            .build()
    }
}

/**
 * [MediaCodecSelector] that omits proprietary `video/dolby-vision` decoders so ExoPlayer's
 * soft-match fallback automatically selects the standard hardware base-layer decoder (e.g.
 * `c2.mtk.hevc.decoder`) for compatible profiles like Profile 8 (`dvhe.08.*`).
 */
@OptIn(UnstableApi::class)
internal object DolbyVisionFallbackCodecSelector : MediaCodecSelector {
    override fun getDecoderInfos(
        mimeType: String,
        requiresSecureDecoder: Boolean,
        requiresTunnelingDecoder: Boolean
    ): List<MediaCodecInfo> {
        if (mimeType == MimeTypes.VIDEO_DOLBY_VISION) {
            return emptyList()
        }
        return MediaCodecSelector.DEFAULT.getDecoderInfos(
            mimeType,
            requiresSecureDecoder,
            requiresTunnelingDecoder
        )
    }
}

/**
 * [Codec.DecoderFactory] wrapper for Media3 `Transformer` that rewrites backward-compatible
 * Dolby Vision formats (such as Profile 8 `dvhe.08.*`) to their standard base MIME (`video/hevc`)
 * and strips the Dolby Vision codec string before delegating to [DefaultDecoderFactory]. This
 * prevents passing Dolby Vision profile/level constants (e.g. profile=256) into an HEVC decoder
 * while keeping Profile 5 untouched.
 */
@OptIn(UnstableApi::class)
internal class DolbyVisionSafeDecoderFactory(
    context: Context,
    private val onFallbackNotice: ((String) -> Unit)? = null
) : Codec.DecoderFactory {

    private val delegate = DefaultDecoderFactory.Builder(context).build()

    @Throws(ExportException::class)
    override fun createForAudioDecoding(
        format: Format,
        logSessionId: LogSessionId?
    ): Codec = delegate.createForAudioDecoding(format, logSessionId)

    @Throws(ExportException::class)
    override fun createForVideoDecoding(
        format: Format,
        outputSurface: Surface,
        requestSdrToneMapping: Boolean,
        logSessionId: LogSessionId?
    ): Codec {
        val effectiveFormat = DolbyVisionCompat.rewriteToCompatibleBaseFormatIfPossible(format)
        if (effectiveFormat !== format) {
            onFallbackNotice?.invoke(
                "Decoding Dolby Vision (${format.codecs ?: "unknown"}) via base MIME ${effectiveFormat.sampleMimeType}"
            )
        }
        return delegate.createForVideoDecoding(
            effectiveFormat,
            outputSurface,
            requestSdrToneMapping,
            logSessionId
        )
    }
}
