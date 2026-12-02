/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.provider.linux.isLinuxPath
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object ZipArchiveEditor {
    private val SUPPORTED_EXTENSIONS = setOf("zip", "cbz")

    fun isEditableZipEntry(path: Path): Boolean {
        if (!path.isArchivePath || path.fileName == null) {
            return false
        }
        val archiveFile = path.archiveFile
        if (!archiveFile.isLinuxPath) {
            return false
        }
        val extension = archiveFile.fileName?.toString()
            ?.substringAfterLast('.', "")
            ?.lowercase()
            .orEmpty()
        return extension in SUPPORTED_EXTENSIONS
    }

    suspend fun deleteEntries(paths: List<Path>) {
        if (paths.isEmpty()) {
            return
        }
        val firstPath = paths.first()
        val archiveFile = firstPath.archiveFile
        require(archiveFile.isLinuxPath) { "Archive file must be a local LinuxPath: $archiveFile" }
        val targetRelPaths = paths.map { it.toString().trim('/') }.filter { it.isNotEmpty() }
        if (targetRelPaths.isEmpty()) {
            return
        }

        withContext(Dispatchers.IO) {
            val file = archiveFile.toFile()
            val parentDir = file.parentFile
                ?: throw IOException("Archive file has no parent directory: $file")
            val tempFile = File.createTempFile(".vfiles_zip_", ".tmp", parentDir)
            try {
                ZipFile.builder().setFile(file).get().use { zipFile ->
                    val entries = zipFile.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.generalPurposeBit.usesEncryption()) {
                            throw IOException("Encrypted ZIP archives cannot be modified in place")
                        }
                    }
                    ZipArchiveOutputStream(tempFile).use { outputStream ->
                        zipFile.copyRawEntries(outputStream) { entry: ZipArchiveEntry ->
                            !shouldExclude(entry.name, targetRelPaths)
                        }
                        outputStream.finish()
                    }
                }
                if (!tempFile.renameTo(file)) {
                    Files.move(
                        tempFile.toPath(), file.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } finally {
                if (tempFile.exists()) {
                    tempFile.delete()
                }
            }
            (firstPath.fileSystem as? ArchiveFileSystem)?.refresh()
        }
    }

    private fun shouldExclude(entryName: String, targetRelPaths: List<String>): Boolean {
        val normalized = entryName.trim('/')
        return targetRelPaths.any { target ->
            normalized == target || normalized.startsWith("$target/")
        }
    }
}
