/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@OptIn(UnstableApi::class)
class DolbyVisionCompatTest {

    @Test
    fun rewritesDolbyVisionProfile8ToHevcBaseAndPreservesColorInfoAndCsd() {
        val colorInfo = ColorInfo.Builder()
            .setColorSpace(C.COLOR_SPACE_BT2020)
            .setColorRange(C.COLOR_RANGE_LIMITED)
            .setColorTransfer(C.COLOR_TRANSFER_HLG)
            .build()
        val csd = listOf(byteArrayOf(1, 2, 3, 4), byteArrayOf(5, 6))
        val dv8 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.08.07")
            .setWidth(1920)
            .setHeight(1080)
            .setColorInfo(colorInfo)
            .setInitializationData(csd)
            .build()

        val rewritten = DolbyVisionCompat.rewriteToCompatibleBaseFormatIfPossible(dv8)

        assertEquals(MimeTypes.VIDEO_H265, rewritten.sampleMimeType)
        assertNull("Dolby Vision codec string should be cleared so HEVC decoder does not receive DV profile", rewritten.codecs)
        assertEquals(1920, rewritten.width)
        assertEquals(1080, rewritten.height)
        assertEquals(colorInfo, rewritten.colorInfo)
        assertEquals(csd, rewritten.initializationData)
    }

    @Test
    fun leavesDolbyVisionProfile5UntouchedBecauseItHasNoBaseLayer() {
        val dv5 = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
            .setCodecs("dvhe.05.06")
            .setWidth(1920)
            .setHeight(1080)
            .build()

        val result = DolbyVisionCompat.rewriteToCompatibleBaseFormatIfPossible(dv5)

        assertSame(dv5, result)
        assertEquals(MimeTypes.VIDEO_DOLBY_VISION, result.sampleMimeType)
    }

    @Test
    fun leavesStandardHevcAndAvcFormatsUntouched() {
        val hevc = Format.Builder()
            .setSampleMimeType(MimeTypes.VIDEO_H265)
            .setCodecs("hvc1.2.4.L120.B0")
            .build()
        assertSame(hevc, DolbyVisionCompat.rewriteToCompatibleBaseFormatIfPossible(hevc))
    }

    @Test
    fun fallbackCodecSelectorOmitsDolbyVisionMime() {
        val decoders = DolbyVisionFallbackCodecSelector.getDecoderInfos(
            MimeTypes.VIDEO_DOLBY_VISION,
            requiresSecureDecoder = false,
            requiresTunnelingDecoder = false
        )
        assertTrue(decoders.isEmpty())
    }
}
