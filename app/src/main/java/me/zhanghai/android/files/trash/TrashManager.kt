/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import android.os.Environment
import androidx.core.content.ContextCompat
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.provider.linux.media.MediaScanner
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.StorageVolumeList
import me.zhanghai.android.files.util.isMounted
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID

data class TrashItem(
    val id: String,
    val trashRootPath: String,
    val originalPath: String,
    val trashedPath: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val deletedAt: Long
)

enum class TrashOperation {
    RESTORE,
    DELETE,
    EMPTY
}

data class TrashProgress(
    val operation: TrashOperation,
    val current: Int,
    val total: Int,
    val currentName: String
)

object TrashManager {
    private const val TRASH_DIR_NAME = ".VFilesTrash"
    private const val ITEMS_DIR_NAME = "items"
    private const val META_DIR_NAME = "meta"
    private const val NOMEDIA_FILE_NAME = ".nomedia"
    private const val TRASH_ITEM_EXTENSION = ".vtrash"
    private const val COPY_BUFFER_SIZE = 256 * 1024

    private val _versionFlow = MutableStateFlow(0)
    val versionFlow: StateFlow<Int>
        get() = _versionFlow

    private val _progressFlow = MutableStateFlow<TrashProgress?>(null)
    val progressFlow: StateFlow<TrashProgress?>
        get() = _progressFlow

    private fun notifyChanged() {
        _versionFlow.value++
    }

    fun isEnabled(): Boolean = Settings.ENABLE_TRASH.value

    fun canTrash(path: Path): Boolean {
        if (!isEnabled() || !path.isLinuxPath || path.isArchivePath) {
            return false
        }
        val file = path.toFile()
        return file.parentFile != null && !isInsideTrash(file)
    }

    fun canTrashAll(paths: Collection<Path>): Boolean =
        paths.isNotEmpty() && paths.all { canTrash(it) }

    private fun isInsideTrash(file: File): Boolean {
        val segments = file.absolutePath.split(File.separatorChar)
        return segments.any { it == TRASH_DIR_NAME }
    }

    private fun File.canonicalOrAbsolutePath(): String =
        runCatching { canonicalPath }.getOrElse { absolutePath }

    private fun isSameOrChildPath(path: String, rootPath: String): Boolean =
        path == rootPath || path.startsWith(rootPath + File.separatorChar)

    private fun isInsideAndroidRestrictedDir(path: String, volumeRootPath: String): Boolean {
        val androidDataPath = File(volumeRootPath, "Android/data").canonicalOrAbsolutePath()
        val androidObbPath = File(volumeRootPath, "Android/obb").canonicalOrAbsolutePath()
        return isSameOrChildPath(path, androidDataPath) || isSameOrChildPath(path, androidObbPath)
    }

    private fun getVolumeRoots(): List<File> {
        val roots = linkedMapOf<String, File>()
        StorageVolumeList.value
            .filter { it.isMounted }
            .mapNotNull { it.pathCompat }
            .map(::File)
            .forEach { roots[it.canonicalOrAbsolutePath()] = it }
        val primary = Environment.getExternalStorageDirectory()
        roots.putIfAbsent(primary.canonicalOrAbsolutePath(), primary)
        return roots.values.toList()
    }

    private fun getAppExternalDirs(): List<File> =
        ContextCompat.getExternalFilesDirs(application, null).filterNotNull()

    private fun getTrashRoots(): List<File> {
        val roots = linkedMapOf<String, File>()
        getVolumeRoots().forEach { volume ->
            val trashDir = File(volume, TRASH_DIR_NAME)
            roots[trashDir.canonicalOrAbsolutePath()] = trashDir
        }
        getAppExternalDirs().forEach { dir ->
            val trashDir = File(dir, TRASH_DIR_NAME)
            roots.putIfAbsent(trashDir.canonicalOrAbsolutePath(), trashDir)
        }
        val internalFallback = File(application.filesDir, TRASH_DIR_NAME)
        roots.putIfAbsent(internalFallback.canonicalOrAbsolutePath(), internalFallback)
        return roots.values.toList()
    }

    private fun resolveTrashRoot(source: File): File {
        val sourceDirPath = (source.parentFile ?: source).canonicalOrAbsolutePath()
        val matchedVolume = getVolumeRoots()
            .filter { isSameOrChildPath(sourceDirPath, it.canonicalOrAbsolutePath()) }
            .maxByOrNull { it.canonicalOrAbsolutePath().length }
        if (matchedVolume != null) {
            val volumeRootPath = matchedVolume.canonicalOrAbsolutePath()
            // On Android 11+, <volume>/Android/data and <volume>/Android/obb are separate bind mounts
            // from <volume>. Keep trashed items on the same mount as source so renameTo() stays O(1).
            if (!isInsideAndroidRestrictedDir(sourceDirPath, volumeRootPath)) {
                val volumeTrashRoot = File(matchedVolume, TRASH_DIR_NAME)
                if (tryEnsureTrashStructure(volumeTrashRoot)) {
                    return volumeTrashRoot
                }
            }
            val matchedAppDir = getAppExternalDirs().firstOrNull {
                isSameOrChildPath(it.canonicalOrAbsolutePath(), volumeRootPath)
            }
            if (matchedAppDir != null) {
                return File(matchedAppDir, TRASH_DIR_NAME)
            }
        }
        return File(application.filesDir, TRASH_DIR_NAME)
    }

    private fun tryEnsureTrashStructure(trashRoot: File): Boolean =
        runCatching {
            ensureTrashStructure(trashRoot)
            val itemsDir = File(trashRoot, ITEMS_DIR_NAME)
            val metaDir = File(trashRoot, META_DIR_NAME)
            itemsDir.isDirectory && itemsDir.canWrite() && metaDir.isDirectory && metaDir.canWrite()
        }.getOrDefault(false)

    private fun ensureTrashStructure(trashRoot: File) {
        val itemsDir = File(trashRoot, ITEMS_DIR_NAME)
        val metaDir = File(trashRoot, META_DIR_NAME)
        if (!itemsDir.exists() && !itemsDir.mkdirs()) {
            throw IOException("Failed to create trash items directory: $itemsDir")
        }
        if (!metaDir.exists() && !metaDir.mkdirs()) {
            throw IOException("Failed to create trash metadata directory: $metaDir")
        }
        ensureNoMediaFile(trashRoot)
        ensureNoMediaFile(itemsDir)
    }

    private fun ensureNoMediaFile(dir: File) {
        val noMedia = File(dir, NOMEDIA_FILE_NAME)
        if (!noMedia.exists()) {
            val created = runCatching { noMedia.createNewFile() }.getOrDefault(false)
            if (created) {
                runCatching { MediaScanner.scan(noMedia) }
            }
        }
    }

    private fun notifyMediaScannerDeleted(source: File, dest: File) {
        runCatching { MediaScanner.scan(source, isDeleted = true) }
        runCatching { MediaScanner.scan(dest) }
    }

    private fun notifyMediaScannerRestored(target: File) {
        runCatching { MediaScanner.scan(target) }
    }

    suspend fun moveToTrash(paths: List<Path>): List<TrashItem> =
        withContext(Dispatchers.IO) {
            val movedItems = mutableListOf<TrashItem>()
            for (path in paths) {
                val source = path.toFile()
                if (!source.exists()) {
                    continue
                }
                val trashRoot = resolveTrashRoot(source)
                ensureTrashStructure(trashRoot)
                val id = UUID.randomUUID().toString()
                // Dot-prefixed with a non-media extension inside .VFilesTrash/items (.nomedia)
                // prevents MediaStore and OEM galleries from indexing trashed media files.
                val dest = File(File(trashRoot, ITEMS_DIR_NAME), ".$id$TRASH_ITEM_EXTENSION")
                val isDirectory = source.isDirectory
                val size = if (isDirectory) 0L else source.length()
                val deletedAt = System.currentTimeMillis()
                moveFileOrDirectory(source, dest)
                notifyMediaScannerDeleted(source, dest)
                val metaFile = File(File(trashRoot, META_DIR_NAME), "$id.json")
                val item = TrashItem(
                    id = id,
                    trashRootPath = trashRoot.absolutePath,
                    originalPath = source.absolutePath,
                    trashedPath = dest.absolutePath,
                    name = source.name,
                    isDirectory = isDirectory,
                    size = size,
                    deletedAt = deletedAt
                )
                val json = JSONObject().apply {
                    put("id", item.id)
                    put("trashRootPath", item.trashRootPath)
                    put("originalPath", item.originalPath)
                    put("trashedPath", item.trashedPath)
                    put("name", item.name)
                    put("isDirectory", item.isDirectory)
                    put("size", item.size)
                    put("deletedAt", item.deletedAt)
                }
                metaFile.writeText(json.toString())
                movedItems.add(item)
            }
            if (movedItems.isNotEmpty()) {
                notifyChanged()
            }
            movedItems
        }

    suspend fun listItems(): List<TrashItem> =
        withContext(Dispatchers.IO) {
            val items = mutableListOf<TrashItem>()
            for (trashRoot in getTrashRoots()) {
                val metaDir = File(trashRoot, META_DIR_NAME)
                val metaFiles = metaDir.listFiles { file -> file.extension == "json" } ?: continue
                for (metaFile in metaFiles) {
                    val item = runCatching {
                        val json = JSONObject(metaFile.readText())
                        TrashItem(
                            id = json.getString("id"),
                            trashRootPath = json.getString("trashRootPath"),
                            originalPath = json.getString("originalPath"),
                            trashedPath = json.getString("trashedPath"),
                            name = json.getString("name"),
                            isDirectory = json.optBoolean("isDirectory", false),
                            size = json.optLong("size", 0L),
                            deletedAt = json.optLong("deletedAt", 0L)
                        )
                    }.getOrNull() ?: continue
                    if (File(item.trashedPath).exists()) {
                        items.add(item)
                    } else {
                        cleanupMetadata(item)
                    }
                }
            }
            items.sortedByDescending { it.deletedAt }
        }

    suspend fun restore(items: List<TrashItem>): Int = restoreAndGetPaths(items).size

    suspend fun restoreAndGetPaths(items: List<TrashItem>): List<Path> =
        withContext(Dispatchers.IO) {
            val restoredPaths = mutableListOf<Path>()
            val total = items.size
            try {
                items.forEachIndexed { index, item ->
                    if (total > 1) {
                        _progressFlow.value = TrashProgress(
                            TrashOperation.RESTORE, index + 1, total, item.name
                        )
                    }
                    val trashed = File(item.trashedPath)
                    if (trashed.exists()) {
                        val original = File(item.originalPath)
                        val parent = original.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw IOException("Failed to create restore parent directory: $parent")
                        }
                        val target = createUniqueTarget(original)
                        moveFileOrDirectory(trashed, target)
                        notifyMediaScannerRestored(target)
                        val restoredPath = if (File.separatorChar == '/') {
                            Paths.get(target.absolutePath)
                        } else {
                            Paths.get(URI.create(target.toURI().toASCIIString()))
                        }
                        restoredPaths.add(restoredPath)
                    }
                    cleanupMetadata(item)
                }
            } finally {
                _progressFlow.value = null
                if (restoredPaths.isNotEmpty() || items.isNotEmpty()) {
                    notifyChanged()
                }
            }
            restoredPaths
        }

    suspend fun deletePermanently(
        items: List<TrashItem>,
        operation: TrashOperation = TrashOperation.DELETE
    ) =
        withContext(Dispatchers.IO) {
            val total = items.size
            try {
                items.forEachIndexed { index, item ->
                    if (total > 1 || operation == TrashOperation.EMPTY) {
                        _progressFlow.value = TrashProgress(
                            operation, index + 1, total, item.name
                        )
                    }
                    val trashed = File(item.trashedPath)
                    if (trashed.exists()) {
                        trashed.deleteRecursively()
                    }
                    cleanupMetadata(item)
                }
            } finally {
                _progressFlow.value = null
                if (items.isNotEmpty()) {
                    notifyChanged()
                }
            }
        }

    suspend fun emptyTrash() {
        deletePermanently(listItems(), TrashOperation.EMPTY)
    }

    private fun cleanupMetadata(item: TrashItem) {
        val trashRoot = File(item.trashRootPath)
        File(File(trashRoot, META_DIR_NAME), "${item.id}.json").delete()
        val wrapperDir = File(File(trashRoot, ITEMS_DIR_NAME), item.id)
        if (wrapperDir.exists()) {
            wrapperDir.deleteRecursively()
        }
    }

    private fun moveFileOrDirectory(source: File, target: File) {
        if (source.renameTo(target)) {
            return
        }
        try {
            if (source.isDirectory) {
                copyDirectory(source, target)
                if (!source.deleteRecursively()) {
                    throw IOException("Failed to remove original directory $source")
                }
            } else {
                source.copyTo(target, overwrite = true, bufferSize = COPY_BUFFER_SIZE)
                if (!source.delete()) {
                    throw IOException("Failed to remove original file $source")
                }
            }
        } catch (e: IOException) {
            target.deleteRecursively()
            throw e
        }
    }

    private fun copyDirectory(source: File, target: File) {
        if (!target.exists() && !target.mkdirs()) {
            throw IOException("Failed to create target directory: $target")
        }
        val children = source.listFiles()
            ?: throw IOException("Failed to list source directory: $source")
        for (child in children) {
            val destChild = File(target, child.name)
            if (child.isDirectory) {
                copyDirectory(child, destChild)
            } else {
                child.copyTo(destChild, overwrite = true, bufferSize = COPY_BUFFER_SIZE)
            }
        }
    }

    private fun createUniqueTarget(desired: File): File {
        if (!desired.exists()) {
            return desired
        }
        val parent = desired.parentFile
        val baseName = desired.nameWithoutExtension
        val extension = desired.extension
        var index = 1
        while (true) {
            val candidateName = if (extension.isNotEmpty() && !desired.isDirectory) {
                "$baseName ($index).$extension"
            } else {
                "${desired.name} ($index)"
            }
            val candidate = if (parent != null) File(parent, candidateName) else File(candidateName)
            if (!candidate.exists()) {
                return candidate
            }
            index++
        }
    }
}
