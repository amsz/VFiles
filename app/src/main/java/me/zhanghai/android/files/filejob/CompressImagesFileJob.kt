/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.widget.Toast
import java8.nio.file.FileVisitResult
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.SimpleFileVisitor
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.mainExecutor
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.imagecompress.ImageCompressOutputMode
import me.zhanghai.android.files.imagecompress.ImageCompressResult
import me.zhanghai.android.files.imagecompress.ImageCompressionOptions
import me.zhanghai.android.files.imagecompress.ImageCompressor
import me.zhanghai.android.files.imagecompress.ImageFormatDetector
import me.zhanghai.android.files.provider.common.deleteIfExists
import me.zhanghai.android.files.provider.common.exists
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.newOutputStream
import me.zhanghai.android.files.util.showToast
import java.io.IOException
import java.io.InterruptedIOException

class CompressImagesFileJob(
    private val sources: List<Path>,
    private val options: ImageCompressionOptions
) : FileJob() {

    @Throws(IOException::class)
    override fun run() {
        val imageFiles = collectImageFiles()
        if (imageFiles.isEmpty()) {
            showSummaryToast(getString(R.string.image_compress_no_images_found))
            return
        }

        val compressor = ImageCompressor(service.cacheDir)
        var compressedCount = 0
        var skippedCount = 0
        var failedCount = 0
        var savedBytes = 0L
        val total = imageFiles.size

        for ((index, sourceFile) in imageFiles.withIndex()) {
            throwIfInterrupted()
            val fileName = sourceFile.fileName?.toString().orEmpty()
            postProgressNotification(fileName, index, total)

            try {
                val inputBytes = sourceFile.newInputStream().use { it.readBytes() }
                throwIfInterrupted()

                when (val result = compressor.compress(inputBytes, options)) {
                    is ImageCompressResult.Compressed -> {
                        throwIfInterrupted()
                        writeCompressedResult(sourceFile, fileName, result)
                        compressedCount++
                        if (result.originalSize > result.compressedSize) {
                            savedBytes += result.originalSize - result.compressedSize
                        }
                    }
                    is ImageCompressResult.SkippedAlreadyMinimal -> skippedCount++
                    is ImageCompressResult.SkippedUnsupported -> skippedCount++
                }
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: OutOfMemoryError) {
                e.printStackTrace()
                failedCount++
            } catch (e: IOException) {
                e.printStackTrace()
                failedCount++
            } catch (e: RuntimeException) {
                e.printStackTrace()
                failedCount++
            }
        }

        postProgressNotification("", total, total)
        showSummaryToast(buildSummaryMessage(compressedCount, skippedCount, failedCount, savedBytes))
    }

    @Throws(IOException::class)
    private fun collectImageFiles(): List<Path> {
        val result = mutableListOf<Path>()
        val seen = HashSet<String>()
        var lastNotifyTime = 0L

        fun notifyScan() {
            val now = System.currentTimeMillis()
            if (now - lastNotifyTime < 300L) return
            lastNotifyTime = now
            val title = getQuantityString(
                R.plurals.file_job_compress_images_scan_notification_title_format,
                result.size,
                result.size
            )
            postNotification(title, null, null, null, 0, 0, true, true)
        }

        notifyScan()
        for (source in sources) {
            throwIfInterrupted()
            Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes
                ): FileVisitResult {
                    throwIfInterrupted()
                    if (attrs.isRegularFile) {
                        val name = file.fileName?.toString().orEmpty()
                        val isDirectSource = (file == source)
                        if (isDirectSource || ImageFormatDetector.isCompressibleFileName(name)) {
                            val key = file.toString()
                            if (seen.add(key)) {
                                result.add(file)
                                notifyScan()
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    throwIfInterrupted()
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return result
    }

    @Throws(IOException::class)
    private fun writeCompressedResult(
        sourceFile: Path,
        originalName: String,
        result: ImageCompressResult.Compressed
    ) {
        val parent = sourceFile.parent ?: throw IOException("Missing parent directory for $sourceFile")
        val targetName = ImageCompressor.resolveTargetFileName(
            originalName = originalName,
            outputFormat = result.outputFormat,
            outputMode = options.outputMode,
            formatChanged = result.formatChanged,
            exists = { candidate -> parent.resolve(candidate).exists() }
        )
        val targetFile = parent.resolve(targetName)
        val tempFile = parent.resolve(".${targetName}.vfiles_tmp_${System.nanoTime()}")

        var written = false
        try {
            tempFile.newOutputStream(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            ).use { out ->
                out.write(result.bytes)
            }
            try {
                tempFile.moveTo(targetFile, StandardCopyOption.REPLACE_EXISTING)
                written = true
            } catch (_: IOException) {
                // Fallback for providers (e.g. certain SAF/WebDAV backends) that do not support atomic replace-move.
                targetFile.newOutputStream(
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                ).use { out ->
                    out.write(result.bytes)
                }
                written = true
            }
        } finally {
            try {
                tempFile.deleteIfExists()
            } catch (_: Exception) {
                // Best-effort temp cleanup.
            }
        }

        if (written && options.outputMode == ImageCompressOutputMode.OVERWRITE && targetFile != sourceFile) {
            try {
                sourceFile.deleteIfExists()
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
    }

    private fun postProgressNotification(currentFileName: String, completed: Int, total: Int) {
        val title = getString(
            R.string.file_job_compress_images_notification_title_format,
            completed,
            total
        )
        postNotification(
            title = title,
            text = currentFileName.ifEmpty { null },
            subText = null,
            info = null,
            max = total,
            progress = completed,
            indeterminate = false,
            showCancel = true
        )
    }

    private fun buildSummaryMessage(
        compressedCount: Int,
        skippedCount: Int,
        failedCount: Int,
        savedBytes: Long
    ): String {
        val savedHuman = savedBytes.asFileSize().formatHumanReadable(service)
        return when {
            compressedCount > 0 && skippedCount == 0 && failedCount == 0 ->
                getString(
                    R.string.image_compress_summary_success,
                    compressedCount,
                    savedHuman
                )
            compressedCount > 0 ->
                getString(
                    R.string.image_compress_summary_partial,
                    compressedCount,
                    skippedCount + failedCount,
                    savedHuman
                )
            skippedCount > 0 && failedCount == 0 ->
                getString(R.string.image_compress_summary_all_minimal)
            else ->
                getString(R.string.image_compress_summary_failed)
        }
    }

    private fun showSummaryToast(message: String) {
        mainExecutor.execute {
            service.showToast(message, Toast.LENGTH_LONG)
        }
    }

    private fun throwIfInterrupted() {
        if (Thread.interrupted()) {
            throw InterruptedIOException()
        }
    }
}
