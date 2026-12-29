/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.videoedit

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.MdtaMetadataEntry
import androidx.media3.container.Mp4LocationData
import androidx.media3.container.Mp4OrientationData
import androidx.media3.container.Mp4TimestampData
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java8.nio.file.Path
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.linux.isLinuxPath
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer

enum class FastTrimIncompatibleReason {
    UNSUPPORTED_CONTAINER,
    UNSUPPORTED_VIDEO_CODEC,
    UNSUPPORTED_AUDIO_CODEC,
    NON_RIGID_MATRIX,
    INSPECT_FAILED
}

data class FastTrimCheckResult(
    val supported: Boolean,
    val reason: FastTrimIncompatibleReason? = null
)

enum class FastMergeIncompatibleReason {
    TOO_FEW_CLIPS,
    NOT_MP4,
    VIDEO_PARAMS_MISMATCH,
    AUDIO_PARAMS_MISMATCH,
    INSPECT_FAILED
}

data class FastMergeCheckResult(
    val supported: Boolean,
    val reason: FastMergeIncompatibleReason? = null
)

/**
 * Opaque per-clip header snapshot returned by [Mp4LosslessRemuxer.inspectClipForFastMerge] so
 * UI screens (e.g. merge reorder) can evaluate fast-merge compatibility purely in memory without
 * re-reading files from disk.
 */
class FastMergeClipHeader internal constructor(
    internal val info: Mp4LosslessRemuxer.Mp4TrackHeaderInfo?,
    internal val failureReason: FastMergeIncompatibleReason?
)

/**
 * Pure lossless MP4/MOV/M4V remuxer built on Media3 [Mp4Extractor] + [Mp4Muxer].
 *
 * Preserves original bitstreams byte-for-byte without decoding or re-encoding:
 * - Preserves 10-bit HDR (HLG/PQ), Dolby Vision Profile 8.4 (`dvvC` + NAL 62 RPU), and `colr`.
 * - Preserves B-frames cleanly via `Mp4Muxer` (`ctts`).
 * - Aligns audio and video to the exact leading video keyframe (`anchorUs`) with zero hidden
 *   edit-list frames, preventing start-of-playback fast-forward or A/V sync jitter on seek.
 */
@OptIn(UnstableApi::class)
object Mp4LosslessRemuxer {

    private const val SHORT_TRACK_TAIL_TOLERANCE_US = 1_000_000L

    internal data class Mp4TrackHeaderInfo(
        val videoFormat: Format,
        val audioFormat: Format?,
        val durationUs: Long,
        val aspectInfo: Mp4VideoAspectInfo? = null
    )

    private data class RemuxInput(
        val uri: Uri,
        val knownLength: Long,
        val openDataSource: () -> DataSource,
        val releaseDataSource: (DataSource) -> Unit
    )

    private fun inputFromFile(file: File): RemuxInput = RemuxInput(
        uri = Uri.fromFile(file),
        knownLength = file.length(),
        openDataSource = { BufferedFileDataSource(file) },
        releaseDataSource = { ds ->
            if (ds is BufferedFileDataSource) {
                ds.release()
            } else {
                runCatching { ds.close() }
            }
        }
    )

    private fun inputFromPath(path: Path): RemuxInput {
        if (path.isLinuxPath) {
            return inputFromFile(path.toFile())
        }
        return RemuxInput(
            uri = Uri.parse("vfiles-stream://path/${System.identityHashCode(path)}"),
            knownLength = C.LENGTH_UNSET.toLong(),
            openDataSource = {
                PathSeekableDataSource(
                    path = path,
                    keepChannelOpenOnClose = true
                )
            },
            releaseDataSource = { ds ->
                if (ds is PathSeekableDataSource) {
                    ds.release()
                } else {
                    runCatching { ds.close() }
                }
            }
        )
    }

    fun checkFastTrimSupport(context: Context, path: Path): FastTrimCheckResult {
        val header = try {
            readHeader(inputFromPath(path))
        } catch (_: NotMp4Exception) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.UNSUPPORTED_CONTAINER)
        } catch (_: Exception) {
            try {
                val uri = path.fileProviderUri
                readHeader(
                    RemuxInput(
                        uri = uri,
                        knownLength = C.LENGTH_UNSET.toLong(),
                        openDataSource = { ContentDataSource(context) },
                        releaseDataSource = { runCatching { it.close() } }
                    )
                )
            } catch (_: NotMp4Exception) {
                return FastTrimCheckResult(false, FastTrimIncompatibleReason.UNSUPPORTED_CONTAINER)
            } catch (_: Exception) {
                return FastTrimCheckResult(false, FastTrimIncompatibleReason.INSPECT_FAILED)
            }
        }
        return checkHeaderFastTrimSupported(header)
    }

    fun checkFastTrimSupport(file: File): FastTrimCheckResult {
        val header = try {
            readHeader(inputFromFile(file))
        } catch (_: NotMp4Exception) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.UNSUPPORTED_CONTAINER)
        } catch (_: Exception) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.INSPECT_FAILED)
        }
        return checkHeaderFastTrimSupported(header)
    }

    private fun checkHeaderFastTrimSupported(header: Mp4TrackHeaderInfo): FastTrimCheckResult {
        if (header.videoFormat.sampleMimeType !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.UNSUPPORTED_VIDEO_CODEC)
        }
        if (header.aspectInfo?.hasNonRigidMatrix == true) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.NON_RIGID_MATRIX)
        }
        val audio = header.audioFormat
        if (audio != null && audio.sampleMimeType != null &&
            audio.sampleMimeType !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
        ) {
            return FastTrimCheckResult(false, FastTrimIncompatibleReason.UNSUPPORTED_AUDIO_CODEC)
        }
        return FastTrimCheckResult(true, null)
    }

    /**
     * Returns true when every clip has an AAC audio track with identical sample rate, channel
     * count, and codec init data so per-clip slow merge can transmux audio losslessly (preserving
     * original container PTS & gaps without AudioGraph re-encoding drift or muxer deadlocks).
     */
    fun canTransmuxAudioAcrossClips(context: Context, paths: List<Path>): Boolean {
        if (paths.isEmpty()) return false
        var baseAudio: Format? = null
        for (path in paths) {
            val audio = try {
                readAudioOnlyHeader(inputFromPath(path)).first
            } catch (_: Exception) {
                try {
                    val uri = path.fileProviderUri
                    readAudioOnlyHeader(
                        RemuxInput(
                            uri = uri,
                            knownLength = C.LENGTH_UNSET.toLong(),
                            openDataSource = { ContentDataSource(context) },
                            releaseDataSource = { runCatching { it.close() } }
                        )
                    ).first
                } catch (_: Exception) {
                    return false
                }
            }
            if (audio.sampleMimeType != MimeTypes.AUDIO_AAC) return false
            if (baseAudio == null) {
                baseAudio = audio
            } else {
                val match = audio.sampleRate == baseAudio.sampleRate &&
                    audio.channelCount == baseAudio.channelCount &&
                    initDataEquals(audio.initializationData, baseAudio.initializationData)
                if (!match) return false
            }
        }
        return baseAudio != null
    }

    /**
     * Losslessly muxes the video track from [videoFile] and the audio track from [audioFile] into
     * a single MP4 [outputFile]. Used as a deadlock-proof fallback when single-pass A/V
     * transcoding stalls on audio PTS gaps.
     */
    @Throws(IOException::class)
    fun muxVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        onProgress: (Int) -> Unit = {}
    ) {
        val videoInput = inputFromFile(videoFile)
        val audioInput = inputFromFile(audioFile)
        val videoHeader = readHeader(videoInput)
        val (audioFormat, audioDurationUs) = readAudioOnlyHeader(audioInput)
        val videoFormat = videoHeader.videoFormat
        if (videoFormat.sampleMimeType !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES) {
            throw IOException("Unsupported video MIME for A/V mux: ${videoFormat.sampleMimeType}")
        }
        if (audioFormat.sampleMimeType !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES) {
            throw IOException("Unsupported audio MIME for A/V mux: ${audioFormat.sampleMimeType}")
        }

        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null
        try {
            fos = FileOutputStream(outputFile)
            // Single-threaded synchronous remux with default sampleBatchingEnabled=false writes
            // each sample immediately inside writeSampleData(), so copying into DirectByteBuffers
            // is unnecessary overhead.
            val localMuxer = Mp4Muxer.Builder(BufferedSeekableMuxerOutput(fos))
                .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                .setSampleCopyingEnabled(false)
                .setLastSampleDurationBehavior(
                    Mp4Muxer.LAST_SAMPLE_DURATION_BEHAVIOR_SET_FROM_END_OF_STREAM_BUFFER_OR_DUPLICATE_PREVIOUS
                )
                .setAttemptStreamableOutputEnabled(true)
                .build()
            muxer = localMuxer

            val muxerVideoTrackId = localMuxer.addTrack(videoFormat)
            val muxerAudioTrackId = localMuxer.addTrack(audioFormat)
            val orientation = ((videoFormat.rotationDegrees % 360) + 360) % 360
            localMuxer.addMetadataEntry(Mp4OrientationData(orientation))
            copyContainerMetadata(videoFormat, localMuxer)

            val videoDurationUs = videoHeader.durationUs.coerceAtLeast(1L)
            copySingleTrackSamples(
                input = videoInput,
                targetTrackType = C.TRACK_TYPE_VIDEO,
                muxer = localMuxer,
                muxerTrackId = muxerVideoTrackId,
                durationUs = videoDurationUs,
                onTrackProgress = { pct -> onProgress((pct * 70) / 100) }
            )
            copySingleTrackSamples(
                input = audioInput,
                targetTrackType = C.TRACK_TYPE_AUDIO,
                muxer = localMuxer,
                muxerTrackId = muxerAudioTrackId,
                durationUs = audioDurationUs.coerceAtLeast(1L),
                onTrackProgress = { pct -> onProgress(70 + (pct * 29) / 100) }
            )

            localMuxer.close()
            muxer = null
            fos.close()
            fos = null

            val patchTarget = Mp4AspectRatioPatcher.resolvePatchTarget(
                sourceInfo = videoHeader.aspectInfo,
                codedWidth = videoFormat.width,
                codedHeight = videoFormat.height,
                formatPixelWidthHeightRatio = videoFormat.pixelWidthHeightRatio
            )
            if (patchTarget != null) {
                Mp4AspectRatioPatcher.patchOutputFile(outputFile, patchTarget)
            }
            onProgress(100)
        } catch (e: Throwable) {
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            outputFile.delete()
            if (e is InterruptedIOException) throw e
            if (e is IOException) throw e
            throw IOException(e.message ?: "Failed to mux video and audio tracks", e)
        }
    }

    @Throws(IOException::class)
    private fun copySingleTrackSamples(
        input: RemuxInput,
        targetTrackType: Int,
        muxer: Mp4Muxer,
        muxerTrackId: Int,
        durationUs: Long,
        onTrackProgress: (Int) -> Unit
    ) {
        var releaseExtractor: Extractor? = null
        val dataSource = input.openDataSource()
        try {
            val uri = input.uri
            val openedLength = dataSource.open(DataSpec(uri))
            val fileLength = if (input.knownLength > 0L) input.knownLength else openedLength
            if (fileLength == 0L) throw IOException("Empty input file for A/V mux")
            var extractorInput = DefaultExtractorInput(dataSource, 0L, fileLength)
            val (extractor, _) = sniffSupportedExtractor(extractorInput)
            releaseExtractor = extractor

            val tracks = linkedMapOf<Int, RemuxTrack>()
            var seekMap: SeekMap? = null
            var tracksEnded = false
            var muxerReady = false
            var anchorUs = C.TIME_UNSET
            var lastWrittenAudioPtsUs = C.TIME_UNSET
            var lastProgress = -1
            var writtenSamples = 0

            fun onSampleReady(track: RemuxTrack, data: ByteArray, size: Int, timeUs: Long, flags: Int) {
                if (!muxerReady || size <= 0 || track.trackType != targetTrackType) return
                val isKey = (flags and C.BUFFER_FLAG_KEY_FRAME) != 0
                if (anchorUs == C.TIME_UNSET) {
                    if (targetTrackType == C.TRACK_TYPE_VIDEO && !isKey) return
                    anchorUs = timeUs
                }
                val relPts = (timeUs - anchorUs).coerceAtLeast(0L)
                val finalPts = if (targetTrackType == C.TRACK_TYPE_AUDIO) {
                    val coerced = if (lastWrittenAudioPtsUs != C.TIME_UNSET && relPts <= lastWrittenAudioPtsUs) {
                        lastWrittenAudioPtsUs + 1L
                    } else {
                        relPts
                    }
                    lastWrittenAudioPtsUs = coerced
                    coerced
                } else {
                    relPts
                }
                val cleanFlags = if (isKey) C.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(
                    muxerTrackId,
                    ByteBuffer.wrap(data, 0, size),
                    BufferInfo(finalPts, size, cleanFlags)
                )
                writtenSamples++
                val pct = ((finalPts * 100L) / durationUs).toInt().coerceIn(0, 100)
                if (pct != lastProgress) {
                    lastProgress = pct
                    onTrackProgress(pct)
                }
            }

            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = tracks.getOrPut(id) { RemuxTrack(id, type) }
                    return SampleCollectingTrackOutput(track, ::onSampleReady)
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(map: SeekMap) {
                    seekMap = map
                }
            })

            val positionHolder = PositionHolder()
            while (!tracksEnded || seekMap == null) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    throw IOException("Unexpected EOF while parsing track header")
                }
            }

            val map = checkNotNull(seekMap) { "Missing SeekMap for A/V mux" }
            val startSeek = map.getSeekPoints(0L).first
            extractor.seek(startSeek.position, startSeek.timeUs)
            dataSource.close()
            dataSource.open(DataSpec(uri, startSeek.position, C.LENGTH_UNSET.toLong()))
            extractorInput = DefaultExtractorInput(dataSource, startSeek.position, fileLength)
            muxerReady = true

            while (true) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    break
                }
            }

            if (writtenSamples <= 0) {
                throw IOException("No samples written for trackType=$targetTrackType")
            }
        } finally {
            runCatching { releaseExtractor?.release() }
            input.releaseDataSource(dataSource)
        }
    }

    fun inspectClipForFastMerge(context: Context, path: Path): FastMergeClipHeader {
        val header = try {
            readHeader(inputFromPath(path))
        } catch (_: NotMp4Exception) {
            return FastMergeClipHeader(null, FastMergeIncompatibleReason.NOT_MP4)
        } catch (_: Exception) {
            try {
                val uri = path.fileProviderUri
                readHeader(
                    RemuxInput(
                        uri = uri,
                        knownLength = C.LENGTH_UNSET.toLong(),
                        openDataSource = { ContentDataSource(context) },
                        releaseDataSource = { runCatching { it.close() } }
                    )
                )
            } catch (_: NotMp4Exception) {
                return FastMergeClipHeader(null, FastMergeIncompatibleReason.NOT_MP4)
            } catch (_: Exception) {
                return FastMergeClipHeader(null, FastMergeIncompatibleReason.INSPECT_FAILED)
            }
        }
        return FastMergeClipHeader(header, null)
    }

    fun inspectClipForFastMerge(file: File): FastMergeClipHeader {
        val header = try {
            readHeader(inputFromFile(file))
        } catch (_: NotMp4Exception) {
            return FastMergeClipHeader(null, FastMergeIncompatibleReason.NOT_MP4)
        } catch (_: Exception) {
            return FastMergeClipHeader(null, FastMergeIncompatibleReason.INSPECT_FAILED)
        }
        return FastMergeClipHeader(header, null)
    }

    @JvmName("checkFastMergeSupportHeaders")
    fun checkFastMergeSupport(headers: List<FastMergeClipHeader>): FastMergeCheckResult {
        if (headers.size < 2) {
            return FastMergeCheckResult(false, FastMergeIncompatibleReason.TOO_FEW_CLIPS)
        }
        val infos = ArrayList<Mp4TrackHeaderInfo>(headers.size)
        for (clip in headers) {
            if (clip.failureReason != null || clip.info == null) {
                return FastMergeCheckResult(
                    false,
                    clip.failureReason ?: FastMergeIncompatibleReason.INSPECT_FAILED
                )
            }
            infos.add(clip.info)
        }
        return checkHeadersCompatible(infos)
    }

    fun checkFastMergeSupport(context: Context, paths: List<Path>): FastMergeCheckResult {
        if (paths.size < 2) {
            return FastMergeCheckResult(false, FastMergeIncompatibleReason.TOO_FEW_CLIPS)
        }
        val headers = ArrayList<FastMergeClipHeader>(paths.size)
        for (path in paths) {
            val inspected = inspectClipForFastMerge(context, path)
            if (inspected.failureReason != null) {
                return FastMergeCheckResult(false, inspected.failureReason)
            }
            headers.add(inspected)
        }
        return checkFastMergeSupport(headers)
    }

    fun checkFastMergeSupport(files: List<File>): FastMergeCheckResult {
        if (files.size < 2) {
            return FastMergeCheckResult(false, FastMergeIncompatibleReason.TOO_FEW_CLIPS)
        }
        val headers = ArrayList<FastMergeClipHeader>(files.size)
        for (file in files) {
            val inspected = inspectClipForFastMerge(file)
            if (inspected.failureReason != null) {
                return FastMergeCheckResult(false, inspected.failureReason)
            }
            headers.add(inspected)
        }
        return checkFastMergeSupport(headers)
    }

    @Throws(IOException::class)
    fun trimLossless(
        inputPath: Path,
        outputFile: File,
        startMs: Long,
        endMs: Long,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        val safeStartMs = startMs.coerceAtLeast(0L)
        val endUs = if (endMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            endMs.coerceAtLeast(safeStartMs + 100L) * 1000L
        }
        remuxSingle(
            input = inputFromPath(inputPath),
            outputFile = outputFile,
            startUs = safeStartMs * 1000L,
            endUs = endUs,
            deltaRotationClockwise = 0,
            onProgress = onProgress,
            onWarning = onWarning
        )
    }

    @Throws(IOException::class)
    fun trimLossless(
        inputFile: File,
        outputFile: File,
        startMs: Long,
        endMs: Long,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        val safeStartMs = startMs.coerceAtLeast(0L)
        val endUs = if (endMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            endMs.coerceAtLeast(safeStartMs + 100L) * 1000L
        }
        remuxSingle(
            input = inputFromFile(inputFile),
            outputFile = outputFile,
            startUs = safeStartMs * 1000L,
            endUs = endUs,
            deltaRotationClockwise = 0,
            onProgress = onProgress,
            onWarning = onWarning
        )
    }

    @Throws(IOException::class)
    fun rotateLossless(
        inputPath: Path,
        outputFile: File,
        deltaRotationClockwise: Int,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        remuxSingle(
            input = inputFromPath(inputPath),
            outputFile = outputFile,
            startUs = 0L,
            endUs = Long.MAX_VALUE,
            deltaRotationClockwise = ((deltaRotationClockwise % 360) + 360) % 360,
            onProgress = onProgress,
            onWarning = onWarning
        )
    }

    @Throws(IOException::class)
    fun rotateLossless(
        inputFile: File,
        outputFile: File,
        deltaRotationClockwise: Int,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        remuxSingle(
            input = inputFromFile(inputFile),
            outputFile = outputFile,
            startUs = 0L,
            endUs = Long.MAX_VALUE,
            deltaRotationClockwise = ((deltaRotationClockwise % 360) + 360) % 360,
            onProgress = onProgress,
            onWarning = onWarning
        )
    }

    @JvmName("mergeLosslessPaths")
    @Throws(IOException::class)
    fun mergeLossless(
        inputPaths: List<Path>,
        outputFile: File,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        mergeLosslessInputs(inputPaths.map { inputFromPath(it) }, outputFile, onProgress, onWarning)
    }

    @Throws(IOException::class)
    fun mergeLossless(
        inputFiles: List<File>,
        outputFile: File,
        onWarning: ((String) -> Unit)? = null,
        onProgress: (Int) -> Unit
    ) {
        mergeLosslessInputs(inputFiles.map { inputFromFile(it) }, outputFile, onProgress, onWarning)
    }

    @Throws(IOException::class)
    private fun mergeLosslessInputs(
        inputs: List<RemuxInput>,
        outputFile: File,
        onProgress: (Int) -> Unit,
        onWarning: ((String) -> Unit)?
    ) {
        if (inputs.size < 2) {
            throw IOException("Inputs are not compatible for lossless merge: ${FastMergeIncompatibleReason.TOO_FEW_CLIPS}")
        }
        val headers = inputs.map { readHeader(it) }
        val check = checkHeadersCompatible(headers)
        if (!check.supported) {
            throw IOException("Inputs are not compatible for lossless merge: ${check.reason}")
        }
        val first = headers.first()
        val totalDurationUs = headers.sumOf { it.durationUs.coerceAtLeast(0L) }

        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null
        try {
            fos = FileOutputStream(outputFile)
            val localMuxer = Mp4Muxer.Builder(BufferedSeekableMuxerOutput(fos))
                .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                .setSampleCopyingEnabled(false)
                .setLastSampleDurationBehavior(
                    Mp4Muxer.LAST_SAMPLE_DURATION_BEHAVIOR_SET_FROM_END_OF_STREAM_BUFFER_OR_DUPLICATE_PREVIOUS
                )
                .setAttemptStreamableOutputEnabled(true)
                .build()
            muxer = localMuxer

            val muxerVideoTrackId = localMuxer.addTrack(first.videoFormat)
            val muxerAudioTrackId = first.audioFormat?.let { localMuxer.addTrack(it) } ?: -1

            val orientation = ((first.videoFormat.rotationDegrees % 360) + 360) % 360
            localMuxer.addMetadataEntry(Mp4OrientationData(orientation))
            copyContainerMetadata(first.videoFormat, localMuxer)

            var timelineOffsetUs = 0L
            var lastAudioWrittenPtsUs = C.TIME_UNSET
            var lastProgress = -1

            for (clipIndex in inputs.indices) {
                throwIfInterrupted()
                val clipInput = inputs[clipIndex]
                val clipHeader = headers[clipIndex]
                val clipResult = appendClipSamples(
                    input = clipInput,
                    muxer = localMuxer,
                    muxerVideoTrackId = muxerVideoTrackId,
                    muxerAudioTrackId = muxerAudioTrackId,
                    timelineOffsetUs = timelineOffsetUs,
                    initialLastAudioPtsUs = lastAudioWrittenPtsUs,
                    onVideoPtsWritten = { globalVideoPts ->
                        if (totalDurationUs > 0L) {
                            val pct = ((globalVideoPts * 99L) / totalDurationUs)
                                .toInt().coerceIn(0, 99)
                            if (pct != lastProgress) {
                                lastProgress = pct
                                onProgress(pct)
                            }
                        }
                    }
                )
                lastAudioWrittenPtsUs = clipResult.lastAudioPtsUs
                val clipAdvanceUs = maxOf(
                    clipResult.clipVideoEndRelativeUs,
                    clipResult.clipAudioEndRelativeUs,
                    clipHeader.durationUs.takeIf { it > 0L && clipResult.clipVideoEndRelativeUs <= 0L } ?: 0L
                )
                timelineOffsetUs += clipAdvanceUs
            }

            localMuxer.close()
            muxer = null
            fos.close()
            fos = null

            val patchTarget = Mp4AspectRatioPatcher.resolvePatchTarget(
                sourceInfo = first.aspectInfo,
                codedWidth = first.videoFormat.width,
                codedHeight = first.videoFormat.height,
                formatPixelWidthHeightRatio = first.videoFormat.pixelWidthHeightRatio
            )
            if (patchTarget != null) {
                if (!Mp4AspectRatioPatcher.patchOutputFile(outputFile, patchTarget)) {
                    throw IOException("Failed to preserve MP4 aspect ratio metadata")
                }
                emitWarning(
                    onWarning,
                    "Patched merged MP4 aspect ratio: pasp=${patchTarget.paspHSpacing}:${patchTarget.paspVSpacing}"
                )
            }
            onProgress(100)
        } catch (e: Throwable) {
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            outputFile.delete()
            if (e is InterruptedIOException) throw e
            if (e is IOException) throw e
            throw IOException(e.message ?: "Lossless MP4 merge failed", e)
        }
    }

    private data class AppendClipResult(
        val clipVideoEndRelativeUs: Long,
        val clipAudioEndRelativeUs: Long,
        val lastAudioPtsUs: Long
    )

    @Throws(IOException::class)
    private fun appendClipSamples(
        input: RemuxInput,
        muxer: Mp4Muxer,
        muxerVideoTrackId: Int,
        muxerAudioTrackId: Int,
        timelineOffsetUs: Long,
        initialLastAudioPtsUs: Long,
        onVideoPtsWritten: (Long) -> Unit
    ): AppendClipResult {
        var releaseExtractor: Extractor? = null
        val dataSource = input.openDataSource()
        try {
            val uri = input.uri
            val openedLength = dataSource.open(DataSpec(uri))
            val fileLength = if (input.knownLength > 0L) input.knownLength else openedLength
            if (fileLength == 0L) throw IOException("Empty clip file")
            var extractorInput = DefaultExtractorInput(dataSource, 0L, fileLength)
            val (extractor, _) = sniffSupportedExtractor(extractorInput)
            releaseExtractor = extractor

            val tracks = linkedMapOf<Int, RemuxTrack>()
            var seekMap: SeekMap? = null
            var tracksEnded = false
            var muxerReady = false
            var videoAnchorUs = C.TIME_UNSET
            var maxVideoRelativePtsUs = 0L
            var prevVideoRelativePtsUs = C.TIME_UNSET
            var lastVideoFrameDurationUs = 33_333L
            var maxAudioRelativePtsUs = 0L
            var prevAudioRelativePtsUs = C.TIME_UNSET
            var lastAudioFrameDurationUs = 21_333L
            var lastGlobalAudioPtsUs = initialLastAudioPtsUs
            val pendingAudio = ArrayList<BufferedSample>()

            fun writeClipSample(track: RemuxTrack, data: ByteArray, size: Int, ptsUs: Long, flags: Int) {
                val relPts = (ptsUs - videoAnchorUs).coerceAtLeast(0L)
                val cleanFlags = if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                    C.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                if (track.trackType == C.TRACK_TYPE_VIDEO) {
                    if (prevVideoRelativePtsUs != C.TIME_UNSET && relPts > prevVideoRelativePtsUs) {
                        val delta = relPts - prevVideoRelativePtsUs
                        if (delta in 1_000L..200_000L) {
                            lastVideoFrameDurationUs = delta
                        }
                    }
                    prevVideoRelativePtsUs = relPts
                    if (relPts > maxVideoRelativePtsUs) {
                        maxVideoRelativePtsUs = relPts
                    }
                    val globalPts = timelineOffsetUs + relPts
                    muxer.writeSampleData(
                        muxerVideoTrackId,
                        ByteBuffer.wrap(data, 0, size),
                        BufferInfo(globalPts, size, cleanFlags)
                    )
                    track.writtenSamples++
                    onVideoPtsWritten(globalPts)
                } else if (track.trackType == C.TRACK_TYPE_AUDIO && muxerAudioTrackId >= 0) {
                    if (prevAudioRelativePtsUs != C.TIME_UNSET && relPts > prevAudioRelativePtsUs) {
                        val delta = relPts - prevAudioRelativePtsUs
                        if (delta in 1_000L..100_000L) {
                            lastAudioFrameDurationUs = delta
                        }
                    }
                    prevAudioRelativePtsUs = relPts
                    if (relPts > maxAudioRelativePtsUs) {
                        maxAudioRelativePtsUs = relPts
                    }
                    var globalPts = timelineOffsetUs + relPts
                    if (lastGlobalAudioPtsUs != C.TIME_UNSET && globalPts <= lastGlobalAudioPtsUs) {
                        globalPts = lastGlobalAudioPtsUs + 1L
                    }
                    lastGlobalAudioPtsUs = globalPts
                    muxer.writeSampleData(
                        muxerAudioTrackId,
                        ByteBuffer.wrap(data, 0, size),
                        BufferInfo(globalPts, size, cleanFlags)
                    )
                    track.writtenSamples++
                }
            }

            fun onSampleReady(track: RemuxTrack, data: ByteArray, size: Int, timeUs: Long, flags: Int) {
                if (!muxerReady || size <= 0) return
                if (track.trackType == C.TRACK_TYPE_VIDEO) {
                    val isKey = (flags and C.BUFFER_FLAG_KEY_FRAME) != 0
                    if (videoAnchorUs == C.TIME_UNSET) {
                        if (!isKey) return
                        videoAnchorUs = timeUs
                        if (pendingAudio.isNotEmpty()) {
                            for (sample in pendingAudio) {
                                if (sample.timeUs >= videoAnchorUs - 15_000L) {
                                    writeClipSample(sample.track, sample.data, sample.size, sample.timeUs, sample.flags)
                                }
                            }
                            pendingAudio.clear()
                        }
                    }
                    if (timeUs < videoAnchorUs) return
                    writeClipSample(track, data, size, timeUs, flags)
                } else if (track.trackType == C.TRACK_TYPE_AUDIO && muxerAudioTrackId >= 0) {
                    if (videoAnchorUs == C.TIME_UNSET) {
                        if (pendingAudio.size < 512) {
                            pendingAudio.add(BufferedSample(track, data.copyOf(size), size, timeUs, flags))
                        }
                        return
                    }
                    if (timeUs < videoAnchorUs - 15_000L) return
                    writeClipSample(track, data, size, timeUs, flags)
                }
            }

            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = tracks.getOrPut(id) { RemuxTrack(id, type) }
                    return SampleCollectingTrackOutput(track, ::onSampleReady)
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(map: SeekMap) {
                    seekMap = map
                }
            })

            val positionHolder = PositionHolder()
            while (!tracksEnded || seekMap == null) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    throw IOException("Unexpected EOF while parsing clip header")
                }
            }

            val map = checkNotNull(seekMap) { "Missing MP4 SeekMap" }
            val startSeek = map.getSeekPoints(0L).first
            extractor.seek(startSeek.position, startSeek.timeUs)
            dataSource.close()
            dataSource.open(DataSpec(uri, startSeek.position, C.LENGTH_UNSET.toLong()))
            extractorInput = DefaultExtractorInput(dataSource, startSeek.position, fileLength)
            muxerReady = true

            while (true) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    break
                }
            }

            val videoTrack = tracks.values.firstOrNull { it.trackType == C.TRACK_TYPE_VIDEO }
            if (videoTrack == null || videoTrack.writtenSamples <= 0) {
                throw IOException("No video samples written for clip ${input.uri}")
            }

            val videoEndUs = maxVideoRelativePtsUs + lastVideoFrameDurationUs
            val audioEndUs = if (muxerAudioTrackId >= 0 && prevAudioRelativePtsUs != C.TIME_UNSET) {
                maxAudioRelativePtsUs + lastAudioFrameDurationUs
            } else {
                0L
            }
            return AppendClipResult(
                clipVideoEndRelativeUs = videoEndUs,
                clipAudioEndRelativeUs = audioEndUs,
                lastAudioPtsUs = lastGlobalAudioPtsUs
            )
        } finally {
            runCatching { releaseExtractor?.release() }
            input.releaseDataSource(dataSource)
        }
    }

    @Throws(IOException::class)
    private fun remuxSingle(
        input: RemuxInput,
        outputFile: File,
        startUs: Long,
        endUs: Long,
        deltaRotationClockwise: Int,
        onProgress: (Int) -> Unit,
        onWarning: ((String) -> Unit)?
    ) {
        var releaseExtractor: Extractor? = null
        val dataSource = input.openDataSource()
        var muxer: Mp4Muxer? = null
        var fos: FileOutputStream? = null

        try {
            val uri = input.uri
            val openedLength = dataSource.open(DataSpec(uri))
            val fileLength = if (input.knownLength > 0L) input.knownLength else openedLength
            if (fileLength == 0L) throw IOException("Empty input file")
            var extractorInput = DefaultExtractorInput(dataSource, 0L, fileLength)
            val (extractor, isMp4Container) = sniffSupportedExtractor(extractorInput)
            releaseExtractor = extractor

            val tracks = linkedMapOf<Int, RemuxTrack>()
            var seekMap: SeekMap? = null
            var tracksEnded = false

            var muxerReady = false
            var requireAnchorAtOrAfterStart = false
            var videoAnchorUs = C.TIME_UNSET
            var effectiveEndUs = endUs
            var totalDurationUs = 0L
            var lastProgress = -1
            val pendingAudioSamples = ArrayList<BufferedSample>()

            fun writeSampleToMuxer(track: RemuxTrack, data: ByteArray, size: Int, ptsUs: Long, flags: Int) {
                val m = muxer ?: return
                val muxerTrackId = track.muxerTrackId
                if (muxerTrackId < 0) return
                val adjustedPts = (ptsUs - videoAnchorUs).coerceAtLeast(0L)
                val finalPts = if (track.trackType == C.TRACK_TYPE_AUDIO) {
                    val coerced = if (track.lastWrittenPtsUs != C.TIME_UNSET && adjustedPts <= track.lastWrittenPtsUs) {
                        track.lastWrittenPtsUs + 1L
                    } else {
                        adjustedPts
                    }
                    track.lastWrittenPtsUs = coerced
                    coerced
                } else {
                    if (track.lastWrittenPtsUs == C.TIME_UNSET || adjustedPts > track.lastWrittenPtsUs) {
                        track.lastWrittenPtsUs = adjustedPts
                    }
                    adjustedPts
                }
                val cleanFlags = if ((flags and C.BUFFER_FLAG_KEY_FRAME) != 0) {
                    C.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }
                m.writeSampleData(
                    muxerTrackId,
                    ByteBuffer.wrap(data, 0, size),
                    BufferInfo(finalPts, size, cleanFlags)
                )
                track.writtenSamples++

                if (track.trackType == C.TRACK_TYPE_VIDEO && totalDurationUs > 0L) {
                    val pct = ((finalPts * 99L) / totalDurationUs).toInt().coerceIn(0, 99)
                    if (pct != lastProgress) {
                        lastProgress = pct
                        onProgress(pct)
                    }
                }
            }

            var primaryVideoTrack: RemuxTrack? = null
            var primaryAudioTrack: RemuxTrack? = null

            fun onSampleReady(track: RemuxTrack, data: ByteArray, size: Int, timeUs: Long, flags: Int) {
                if (!muxerReady || size <= 0) return
                if (track.trackType != C.TRACK_TYPE_VIDEO && track.trackType != C.TRACK_TYPE_AUDIO) return
                // Stop early if one track ended shorter than effectiveEndUs (e.g. short audio
                // track in a long video when trimming the beginning), once the active track has
                // progressed well past the trim end (1s interleave tolerance).
                if (videoAnchorUs != C.TIME_UNSET &&
                    effectiveEndUs != Long.MAX_VALUE &&
                    timeUs > effectiveEndUs + SHORT_TRACK_TAIL_TOLERANCE_US
                ) {
                    if (primaryVideoTrack?.finished == true) {
                        primaryAudioTrack?.finished = true
                    }
                    if (primaryAudioTrack?.finished == true) {
                        primaryVideoTrack?.finished = true
                    }
                }
                if (track.finished) return

                if (track.trackType == C.TRACK_TYPE_VIDEO) {
                    val isKey = (flags and C.BUFFER_FLAG_KEY_FRAME) != 0
                    if (videoAnchorUs == C.TIME_UNSET) {
                        if (!isKey) return
                        if (requireAnchorAtOrAfterStart && timeUs < startUs) return
                        videoAnchorUs = timeUs
                        if (endUs != Long.MAX_VALUE) {
                            effectiveEndUs = maxOf(endUs, videoAnchorUs + 100_000L)
                            totalDurationUs = (effectiveEndUs - videoAnchorUs).coerceAtLeast(1L)
                        } else {
                            val mapDur = seekMap?.durationUs ?: C.TIME_UNSET
                            totalDurationUs = if (mapDur > videoAnchorUs) mapDur - videoAnchorUs else 0L
                        }
                        if (pendingAudioSamples.isNotEmpty()) {
                            for (sample in pendingAudioSamples) {
                                if (sample.timeUs >= videoAnchorUs - 15_000L && sample.timeUs <= effectiveEndUs) {
                                    writeSampleToMuxer(
                                        sample.track,
                                        sample.data,
                                        sample.size,
                                        sample.timeUs,
                                        sample.flags
                                    )
                                }
                            }
                            pendingAudioSamples.clear()
                        }
                    }

                    if (timeUs < videoAnchorUs) return

                    if (effectiveEndUs != Long.MAX_VALUE && timeUs > effectiveEndUs) {
                        if (isKey || timeUs > effectiveEndUs + 400_000L) {
                            track.finished = true
                        }
                        return
                    }

                    writeSampleToMuxer(track, data, size, timeUs, flags)
                } else {
                    if (videoAnchorUs == C.TIME_UNSET) {
                        if (pendingAudioSamples.size < 512) {
                            pendingAudioSamples.add(
                                BufferedSample(track, data.copyOf(size), size, timeUs, flags)
                            )
                        }
                        return
                    }
                    if (timeUs < videoAnchorUs - 15_000L) return
                    if (effectiveEndUs != Long.MAX_VALUE && timeUs > effectiveEndUs) {
                        track.finished = true
                        return
                    }
                    writeSampleToMuxer(track, data, size, timeUs, flags)
                }
            }

            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = tracks.getOrPut(id) { RemuxTrack(id, type) }
                    return SampleCollectingTrackOutput(track, ::onSampleReady)
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(map: SeekMap) {
                    seekMap = map
                }
            })

            val positionHolder = PositionHolder()
            while (!tracksEnded || seekMap == null) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    throw IOException("Unexpected EOF while parsing MP4 header")
                }
            }

            val videoTrack = tracks.values.firstOrNull { it.trackType == C.TRACK_TYPE_VIDEO }
                ?: throw IOException("No video track found")
            val videoFormat = videoTrack.format
                ?: throw IOException("Missing video track format")
            val videoMime = videoFormat.sampleMimeType
                ?: throw IOException("Missing video MIME type")
            if (videoMime !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES) {
                throw IOException("Unsupported video MIME for lossless MP4 remux: $videoMime")
            }

            val aspectInfo = if (isMp4Container) {
                Mp4AspectRatioPatcher.inspect(dataSource, uri, fileLength)
            } else {
                null
            }
            if (aspectInfo?.hasNonRigidMatrix == true) {
                throw IOException("Non-rigid tkhd transform matrix requires re-encode")
            }
            val patchTarget = Mp4AspectRatioPatcher.resolvePatchTarget(
                sourceInfo = aspectInfo,
                codedWidth = videoFormat.width,
                codedHeight = videoFormat.height,
                formatPixelWidthHeightRatio = videoFormat.pixelWidthHeightRatio
            )

            val nullMimeAudioCount = tracks.values.count {
                it.trackType == C.TRACK_TYPE_AUDIO && it.format?.sampleMimeType == null
            }
            if (nullMimeAudioCount > 0) {
                emitWarning(
                    onWarning,
                    "Ignored $nullMimeAudioCount audio track(s) with null MIME type during lossless remux"
                )
            }
            val unsupportedAudioTrack = tracks.values.firstOrNull {
                it.trackType == C.TRACK_TYPE_AUDIO &&
                    it.format?.sampleMimeType != null &&
                    it.format?.sampleMimeType !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
            }
            val audioTrack = tracks.values.firstOrNull {
                it.trackType == C.TRACK_TYPE_AUDIO &&
                    it.format?.sampleMimeType in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
            }
            if (unsupportedAudioTrack != null && audioTrack == null) {
                throw IOException(
                    "Unsupported audio MIME for lossless MP4 remux: ${unsupportedAudioTrack.format?.sampleMimeType}"
                )
            }
            if (unsupportedAudioTrack != null && audioTrack != null) {
                emitWarning(
                    onWarning,
                    "Skipped unsupported audio track (${unsupportedAudioTrack.format?.sampleMimeType}); " +
                        "using ${audioTrack.format?.sampleMimeType}"
                )
            }

            primaryVideoTrack = videoTrack
            primaryAudioTrack = audioTrack

            fos = FileOutputStream(outputFile)
            val localMuxer = Mp4Muxer.Builder(BufferedSeekableMuxerOutput(fos))
                .setAnnexBToAvccConverter(TolerantAnnexBToAvccConverter)
                .setSampleCopyingEnabled(false)
                .setLastSampleDurationBehavior(
                    Mp4Muxer.LAST_SAMPLE_DURATION_BEHAVIOR_SET_FROM_END_OF_STREAM_BUFFER_OR_DUPLICATE_PREVIOUS
                )
                .setAttemptStreamableOutputEnabled(true)
                .build()
            muxer = localMuxer

            videoTrack.muxerTrackId = localMuxer.addTrack(videoFormat)
            audioTrack?.format?.let { audioFormat ->
                audioTrack.muxerTrackId = localMuxer.addTrack(audioFormat)
            }

            val finalOrientation =
                (((videoFormat.rotationDegrees + deltaRotationClockwise) % 360) + 360) % 360
            localMuxer.addMetadataEntry(Mp4OrientationData(finalOrientation))
            copyContainerMetadata(videoFormat, localMuxer)

            val map = checkNotNull(seekMap) { "Missing container SeekMap" }
            requireAnchorAtOrAfterStart = startUs > 0L && !map.isSeekable
            if (requireAnchorAtOrAfterStart) {
                emitWarning(
                    onWarning,
                    "Container SeekMap is not seekable; scanning sequentially to keyframe at/after ${startUs / 1000L}ms"
                )
            }
            val targetSeek = if (startUs > 0L && map.isSeekable) {
                map.getSeekPoints(startUs).first
            } else {
                map.getSeekPoints(0L).first
            }
            extractor.seek(targetSeek.position, targetSeek.timeUs)
            dataSource.close()
            dataSource.open(DataSpec(uri, targetSeek.position, C.LENGTH_UNSET.toLong()))
            extractorInput = DefaultExtractorInput(dataSource, targetSeek.position, fileLength)
            muxerReady = true

            val activeTracks = listOfNotNull(videoTrack, audioTrack)
            while (activeTracks.any { !it.finished }) {
                throwIfInterrupted()
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    dataSource.open(DataSpec(uri, positionHolder.position, C.LENGTH_UNSET.toLong()))
                    extractorInput = DefaultExtractorInput(dataSource, positionHolder.position, fileLength)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    break
                }
            }

            if (videoTrack.writtenSamples <= 0) {
                throw IOException("No video samples written during lossless remux")
            }

            localMuxer.close()
            muxer = null
            fos.close()
            fos = null

            if (patchTarget != null) {
                if (!Mp4AspectRatioPatcher.patchOutputFile(outputFile, patchTarget)) {
                    throw IOException("Failed to preserve MP4 aspect ratio metadata")
                }
                emitWarning(
                    onWarning,
                    "Patched remuxed MP4 aspect ratio: pasp=${patchTarget.paspHSpacing}:${patchTarget.paspVSpacing}"
                )
            }
            onProgress(100)
        } catch (e: Throwable) {
            runCatching { muxer?.close() }
            runCatching { fos?.close() }
            outputFile.delete()
            if (e is InterruptedIOException) throw e
            if (e is IOException) throw e
            throw IOException(e.message ?: "Lossless MP4 remux failed", e)
        } finally {
            runCatching { releaseExtractor?.release() }
            input.releaseDataSource(dataSource)
        }
    }

    @Throws(IOException::class)
    private fun sniffSupportedExtractor(
        extractorInput: DefaultExtractorInput
    ): Pair<Extractor, Boolean> {
        val mp4 = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED, 0)
        if (mp4.sniff(extractorInput)) {
            extractorInput.resetPeekPosition()
            return mp4 to true
        }
        extractorInput.resetPeekPosition()
        mp4.release()

        val mkv = MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED, 0)
        if (mkv.sniff(extractorInput)) {
            extractorInput.resetPeekPosition()
            return mkv to false
        }
        extractorInput.resetPeekPosition()
        mkv.release()

        throw NotMp4Exception("Input is not a supported MP4/MOV/MKV/WebM container")
    }

    @Throws(IOException::class)
    private fun readAudioOnlyHeader(input: RemuxInput): Pair<Format, Long> {
        var releaseExtractor: Extractor? = null
        val dataSource = input.openDataSource()
        val uri = input.uri
        try {
            val openedLength = dataSource.open(DataSpec(uri))
            val length = if (input.knownLength > 0L) input.knownLength else openedLength
            var extractorInput = DefaultExtractorInput(dataSource, 0L, length)
            val (extractor, _) = sniffSupportedExtractor(extractorInput)
            releaseExtractor = extractor

            val tracks = linkedMapOf<Int, RemuxTrack>()
            var seekMap: SeekMap? = null
            var tracksEnded = false

            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = tracks.getOrPut(id) { RemuxTrack(id, type) }
                    return HeaderOnlyTrackOutput(track)
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(map: SeekMap) {
                    seekMap = map
                }
            })

            val positionHolder = PositionHolder()
            while (!tracksEnded || seekMap == null) {
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    val pos = positionHolder.position
                    val reopened = dataSource.open(DataSpec(uri, pos, C.LENGTH_UNSET.toLong()))
                    val effectiveLen = if (length > 0L) length else if (reopened > 0L) pos + reopened else C.LENGTH_UNSET.toLong()
                    extractorInput = DefaultExtractorInput(dataSource, pos, effectiveLen)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    throw IOException("Unexpected EOF while reading audio-only header")
                }
            }

            val audioFormat = tracks.values.firstOrNull {
                it.trackType == C.TRACK_TYPE_AUDIO &&
                    it.format?.sampleMimeType in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES
            }?.format ?: tracks.values.firstOrNull {
                it.trackType == C.TRACK_TYPE_AUDIO && it.format?.sampleMimeType != null
            }?.format ?: throw IOException("No audio track found")
            val durationUs = checkNotNull(seekMap).durationUs
                .takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            return audioFormat to durationUs
        } finally {
            runCatching { releaseExtractor?.release() }
            input.releaseDataSource(dataSource)
        }
    }

    @Throws(IOException::class)
    private fun readHeader(input: RemuxInput): Mp4TrackHeaderInfo {
        var releaseExtractor: Extractor? = null
        val dataSource = input.openDataSource()
        val uri = input.uri
        try {
            val openedLength = dataSource.open(DataSpec(uri))
            val length = if (input.knownLength > 0L) input.knownLength else openedLength
            var extractorInput = DefaultExtractorInput(dataSource, 0L, length)
            val (extractor, isMp4Container) = sniffSupportedExtractor(extractorInput)
            releaseExtractor = extractor

            val tracks = linkedMapOf<Int, RemuxTrack>()
            var seekMap: SeekMap? = null
            var tracksEnded = false

            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val track = tracks.getOrPut(id) { RemuxTrack(id, type) }
                    return HeaderOnlyTrackOutput(track)
                }

                override fun endTracks() {
                    tracksEnded = true
                }

                override fun seekMap(map: SeekMap) {
                    seekMap = map
                }
            })

            val positionHolder = PositionHolder()
            while (!tracksEnded || seekMap == null) {
                val res = extractor.read(extractorInput, positionHolder)
                if (res == Extractor.RESULT_SEEK) {
                    dataSource.close()
                    val pos = positionHolder.position
                    val reopened = dataSource.open(DataSpec(uri, pos, C.LENGTH_UNSET.toLong()))
                    val effectiveLen = if (length > 0L) length else if (reopened > 0L) pos + reopened else C.LENGTH_UNSET.toLong()
                    extractorInput = DefaultExtractorInput(dataSource, pos, effectiveLen)
                } else if (res == Extractor.RESULT_END_OF_INPUT) {
                    throw IOException("Unexpected EOF while reading MP4 header")
                }
            }

            val videoFormat = tracks.values.firstOrNull { it.trackType == C.TRACK_TYPE_VIDEO }?.format
                ?: throw IOException("No video track")
            val audioFormat = tracks.values.firstOrNull { it.trackType == C.TRACK_TYPE_AUDIO }?.format
            val durationUs = checkNotNull(seekMap).durationUs
                .takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
            val aspectInfo = if (isMp4Container) {
                Mp4AspectRatioPatcher.inspect(dataSource, uri, length)
            } else {
                null
            }
            return Mp4TrackHeaderInfo(videoFormat, audioFormat, durationUs, aspectInfo)
        } finally {
            runCatching { releaseExtractor?.release() }
            input.releaseDataSource(dataSource)
        }
    }

    private fun checkHeadersCompatible(headers: List<Mp4TrackHeaderInfo>): FastMergeCheckResult {
        val base = headers.first()
        val baseV = base.videoFormat
        if (baseV.sampleMimeType !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES ||
            base.aspectInfo?.hasNonRigidMatrix == true
        ) {
            return FastMergeCheckResult(false, FastMergeIncompatibleReason.VIDEO_PARAMS_MISMATCH)
        }
        val baseSar = base.aspectInfo?.effectivePixelWidthHeightRatio(baseV.pixelWidthHeightRatio)
            ?: baseV.pixelWidthHeightRatio
        val baseA = base.audioFormat
        if (baseA != null && baseA.sampleMimeType !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES) {
            return FastMergeCheckResult(false, FastMergeIncompatibleReason.AUDIO_PARAMS_MISMATCH)
        }

        for (i in 1 until headers.size) {
            val h = headers[i]
            val v = h.videoFormat
            val vSar = h.aspectInfo?.effectivePixelWidthHeightRatio(v.pixelWidthHeightRatio)
                ?: v.pixelWidthHeightRatio
            val videoMatch = h.aspectInfo?.hasNonRigidMatrix != true &&
                v.sampleMimeType == baseV.sampleMimeType &&
                v.codecs == baseV.codecs &&
                v.width == baseV.width &&
                v.height == baseV.height &&
                kotlin.math.abs(vSar - baseSar) <= Mp4VideoAspectInfo.SAR_EPSILON &&
                ((v.rotationDegrees % 360) + 360) % 360 == ((baseV.rotationDegrees % 360) + 360) % 360 &&
                v.colorInfo == baseV.colorInfo &&
                initDataEquals(v.initializationData, baseV.initializationData)
            if (!videoMatch) {
                return FastMergeCheckResult(false, FastMergeIncompatibleReason.VIDEO_PARAMS_MISMATCH)
            }

            val a = h.audioFormat
            val audioMatch = if (baseA == null && a == null) {
                true
            } else if (baseA == null || a == null) {
                false
            } else {
                a.sampleMimeType == baseA.sampleMimeType &&
                    a.sampleRate == baseA.sampleRate &&
                    a.channelCount == baseA.channelCount &&
                    initDataEquals(a.initializationData, baseA.initializationData)
            }
            if (!audioMatch) {
                return FastMergeCheckResult(false, FastMergeIncompatibleReason.AUDIO_PARAMS_MISMATCH)
            }
        }
        return FastMergeCheckResult(true, null)
    }

    private fun initDataEquals(a: List<ByteArray>, b: List<ByteArray>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) {
            if (!a[i].contentEquals(b[i])) return false
        }
        return true
    }

    private fun copyContainerMetadata(videoFormat: Format, muxer: Mp4Muxer) {
        val metadata = videoFormat.metadata ?: return
        for (i in 0 until metadata.length()) {
            when (val entry = metadata.get(i)) {
                is Mp4TimestampData,
                is Mp4LocationData,
                is MdtaMetadataEntry -> muxer.addMetadataEntry(entry)
            }
        }
    }

    private fun emitWarning(onWarning: ((String) -> Unit)?, message: String) {
        Log.w(TAG, message)
        onWarning?.invoke(message)
    }

    private fun throwIfInterrupted() {
        if (Thread.interrupted()) {
            throw InterruptedIOException("Lossless remux cancelled")
        }
    }

    private const val TAG = "Mp4LosslessRemuxer"

    private class NotMp4Exception(message: String) : IOException(message)

    private class RemuxTrack(
        val id: Int,
        val trackType: Int
    ) {
        var format: Format? = null
        var muxerTrackId: Int = -1
        var lastWrittenPtsUs: Long = C.TIME_UNSET
        var writtenSamples: Int = 0
        var finished: Boolean = false
    }

    private class BufferedSample(
        val track: RemuxTrack,
        val data: ByteArray,
        val size: Int,
        val timeUs: Long,
        val flags: Int
    )

    private class HeaderOnlyTrackOutput(private val track: RemuxTrack) : TrackOutput {
        private val scratch = ByteArray(16 * 1024)

        override fun format(format: Format) {
            track.format = format
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            val read = input.read(scratch, 0, minOf(length, scratch.size))
            if (read == C.RESULT_END_OF_INPUT && !allowEndOfInput) {
                throw IOException("Unexpected EOF")
            }
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) = Unit
    }

    /**
     * Read-ahead buffered local file [DataSource] that coalesces hundreds of thousands of small
     * per-frame extractor reads into large 512 KiB sequential reads and reuses the open
     * [RandomAccessFile] across seek-induced [close]/[open] calls.
     */
    private class BufferedFileDataSource(
        private val file: File,
        bufferSize: Int = 512 * 1024
    ) : BaseDataSource(/* isNetwork = */ false) {
        private var raf: RandomAccessFile? = null
        private var fileSize: Long = -1L
        private var openedUri: Uri? = null
        private var opened = false

        private val buffer = ByteArray(bufferSize)
        private var bufferStartPos = -1L
        private var bufferLength = 0
        private var currentPos = 0L
        private var bytesRemaining = 0L

        @Throws(IOException::class)
        override fun open(dataSpec: DataSpec): Long {
            openedUri = dataSpec.uri
            transferInitializing(dataSpec)
            val handle = ensureOpen()
            if (fileSize < 0L) {
                fileSize = handle.length()
            }
            val startPos = dataSpec.position
            if (startPos < 0L || startPos > fileSize) {
                throw IOException("Seek position $startPos out of bounds for size $fileSize")
            }
            currentPos = startPos
            val available = fileSize - startPos
            bytesRemaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                available
            } else {
                minOf(dataSpec.length, available)
            }
            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        }

        @Throws(IOException::class)
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
            val toRead = minOf(length.toLong(), bytesRemaining).toInt()
            if (bufferLength <= 0 || currentPos < bufferStartPos || currentPos >= bufferStartPos + bufferLength) {
                val handle = ensureOpen()
                handle.seek(currentPos)
                val maxRead = minOf(buffer.size.toLong(), fileSize - currentPos).toInt()
                var filled = 0
                while (filled < maxRead) {
                    val n = handle.read(buffer, filled, maxRead - filled)
                    if (n <= 0) break
                    filled += n
                }
                bufferStartPos = currentPos
                bufferLength = filled
                if (filled <= 0) {
                    bytesRemaining = 0L
                    return C.RESULT_END_OF_INPUT
                }
            }
            val bufOffset = (currentPos - bufferStartPos).toInt()
            val copyLen = minOf(toRead, bufferLength - bufOffset)
            System.arraycopy(buffer, bufOffset, target, offset, copyLen)
            currentPos += copyLen
            bytesRemaining -= copyLen
            bytesTransferred(copyLen)
            return copyLen
        }

        override fun getUri(): Uri? = openedUri

        override fun close() {
            val wasOpened = opened
            opened = false
            openedUri = null
            if (wasOpened) {
                transferEnded()
            }
        }

        fun release() {
            runCatching { close() }
            val handle = raf
            raf = null
            bufferStartPos = -1L
            bufferLength = 0
            if (handle != null) {
                runCatching { handle.close() }
            }
        }

        @Throws(IOException::class)
        private fun ensureOpen(): RandomAccessFile {
            raf?.let { return it }
            val handle = RandomAccessFile(file, "r")
            raf = handle
            return handle
        }
    }

    private class SampleCollectingTrackOutput(
        private val track: RemuxTrack,
        private val onSample: (RemuxTrack, ByteArray, Int, Long, Int) -> Unit
    ) : TrackOutput {
        private var buf = ByteArray(256 * 1024)
        private var count = 0
        private val skipScratch = ByteArray(16 * 1024)

        override fun format(format: Format) {
            track.format = format
        }

        override fun sampleData(
            input: DataReader,
            length: Int,
            allowEndOfInput: Boolean,
            sampleDataPart: Int
        ): Int {
            if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) {
                val read = input.read(skipScratch, 0, minOf(length, skipScratch.size))
                if (read == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                    throw IOException("Unexpected EOF skipping non-main sample data")
                }
                return read
            }
            ensureCapacity(count + length)
            val bytesRead = input.read(buf, count, length)
            if (bytesRead == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw IOException("Unexpected EOF reading sample data")
            }
            count += bytesRead
            return bytesRead
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            if (sampleDataPart == TrackOutput.SAMPLE_DATA_PART_MAIN) {
                ensureCapacity(count + length)
                data.readBytes(buf, count, length)
                count += length
            } else {
                data.skipBytes(length)
            }
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?
        ) {
            val totalWritten = count
            val sampleLen = minOf(size, totalWritten)
            val startOffset = (totalWritten - sampleLen - offset).coerceAtLeast(0)
            if (sampleLen > 0) {
                val sampleBytes = if (startOffset == 0) {
                    buf
                } else {
                    buf.copyOfRange(startOffset, startOffset + sampleLen)
                }
                onSample(track, sampleBytes, sampleLen, timeUs, flags)
            }
            count = 0
        }

        private fun ensureCapacity(minCapacity: Int) {
            if (minCapacity <= buf.size) return
            var newSize = buf.size shl 1
            while (newSize < minCapacity) {
                newSize = newSize shl 1
            }
            buf = buf.copyOf(newSize)
        }
    }
}
