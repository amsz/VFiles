/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import java8.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.NotificationIds
import me.zhanghai.android.files.compat.mainExecutorCompat
import me.zhanghai.android.files.compat.removeFirstCompat
import me.zhanghai.android.files.batchrename.BatchRenameRequest
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.imagecompress.ImageCompressionOptions
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.util.ForegroundNotificationManager
import me.zhanghai.android.files.util.WakeWifiLock
import me.zhanghai.android.files.util.removeFirst
import me.zhanghai.android.files.videoedit.VideoEditRequest

class FileJobService : Service() {
    private lateinit var wakeWifiLock: WakeWifiLock

    internal lateinit var notificationManager: ForegroundNotificationManager
        private set

    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val runningJobs = mutableMapOf<FileJob, Job>()

    private var isStopping = false

    override fun onCreate() {
        super.onCreate()

        wakeWifiLock = WakeWifiLock(FileJobService::class.java.simpleName)
        notificationManager = ForegroundNotificationManager(this)
        instance = this

        val initialJobs = synchronized(pendingJobs) {
            val drained = pendingJobs.toList()
            pendingJobs.clear()
            drained
        }
        if (initialJobs.isNotEmpty()) {
            ensureForegroundPlaceholder(initialJobs)
            initialJobs.forEach { startJob(it) }
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val pending = synchronized(pendingJobs) {
            val drained = pendingJobs.toList()
            pendingJobs.clear()
            drained
        }
        if (pending.isNotEmpty()) {
            isStopping = false
            ensureForegroundPlaceholder(pending)
            pending.forEach { startJob(it) }
        } else if (jobCount == 0) {
            runCatching {
                ensureForegroundPlaceholder(emptyList())
                notificationManager.cancel(NotificationIds.FILE_JOB_FOREGROUND_PLACEHOLDER)
            }
            isStopping = true
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private val jobCount: Int
        get() = synchronized(runningJobs) { runningJobs.size }

    internal fun notifyJob(id: Int, notification: Notification) {
        val serviceType = synchronized(runningJobs) {
            computeForegroundServiceTypeLocked()
        }
        notificationManager.notify(id, notification, serviceType)
        notificationManager.cancel(NotificationIds.FILE_JOB_FOREGROUND_PLACEHOLDER)
    }

    private fun startJob(job: FileJob) {
        // Synchronize on runningJobs to prevent a job from removing itself before being added.
        synchronized(runningJobs) {
            // Cancelling interrupts the job, which blocks on I/O.
            runningJobs[job] = coroutineScope.launch {
                try {
                    runInterruptible { job.runOn(this@FileJobService) }
                } finally {
                    val shouldCheckStop = synchronized(runningJobs) {
                        runningJobs.remove(job)
                        updateWakeWifiLockLocked()
                        runningJobs.isEmpty()
                    }
                    if (shouldCheckStop) {
                        mainExecutorCompat.execute { checkStopSelf() }
                    }
                }
            }
            updateWakeWifiLockLocked()
            notificationManager.updateForegroundServiceType(computeForegroundServiceTypeLocked())
        }
    }

    @MainThread
    private fun checkStopSelf() {
        val hasActive = synchronized(runningJobs) { runningJobs.isNotEmpty() } ||
            synchronized(pendingJobs) { pendingJobs.isNotEmpty() }
        if (!hasActive) {
            isStopping = true
            notificationManager.cancel(NotificationIds.FILE_JOB_FOREGROUND_PLACEHOLDER)
            stopSelf()
        }
    }

    private fun ensureForegroundPlaceholder(jobs: List<FileJob>) {
        val serviceType = synchronized(runningJobs) {
            computeForegroundServiceType(runningJobs.keys + jobs)
        }
        val placeholder = fileJobNotificationTemplate.createBuilder(this)
            .setContentTitle(getString(R.string.file_job_starting_notification_title))
            .setProgress(0, 0, true)
            .build()
        notificationManager.notify(
            NotificationIds.FILE_JOB_FOREGROUND_PLACEHOLDER,
            placeholder,
            serviceType
        )
    }

    private fun computeForegroundServiceTypeLocked(): Int =
        synchronized(pendingJobs) {
            computeForegroundServiceType(runningJobs.keys + pendingJobs)
        }

    private fun computeForegroundServiceType(jobs: Collection<FileJob>): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return 0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            var type = 0
            if (jobs.any { it.isMediaProcessing }) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            }
            if (jobs.any { !it.isMediaProcessing }) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            return if (type != 0) type else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
    }

    private fun cancelJob(id: Int) {
        synchronized(runningJobs) {
            runningJobs.removeFirst { it.key.id == id }?.value?.cancel()
            updateWakeWifiLockLocked()
        }
    }

    private fun cancelAllJobs() {
        synchronized(runningJobs) {
            while (runningJobs.isNotEmpty()) {
                runningJobs.removeFirst().value.cancel()
            }
            updateWakeWifiLockLocked()
        }
    }

    // Called when data sync foreground services have run for their daily time limit.
    override fun onTimeout(startId: Int, fgsType: Int) {
        cancelAllJobs()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()

        instance = null

        cancelAllJobs()
    }

    // Synchronize on runningJobs to avoid the potential race condition that the lock is
    // acquired after all jobs are finished in a very short time.
    private fun updateWakeWifiLockLocked() {
        val needWake = runningJobs.isNotEmpty()
        val needWifi = runningJobs.keys.any { it.needsWifiLock }
        wakeWifiLock.setAcquired(wake = needWake, wifi = needWifi)
    }

    companion object {
        @Volatile
        private var instance: FileJobService? = null

        private val pendingJobs = mutableListOf<FileJob>()

        val runningJobCount: Int
            @MainThread
            get() = instance?.jobCount ?: 0

        internal fun hasRunningOrPendingJobs(): Boolean =
            (instance?.jobCount ?: 0) > 0 || synchronized(pendingJobs) { pendingJobs.isNotEmpty() }

        @MainThread
        private fun startJob(job: FileJob, context: Context) {
            val activeInstance = instance?.takeUnless { it.isStopping }
            if (activeInstance != null) {
                activeInstance.startJob(job)
            } else {
                synchronized(pendingJobs) {
                    pendingJobs.add(job)
                }
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, FileJobService::class.java)
                )
            }
        }

        fun archive(
            sources: List<Path>,
            archiveFile: Path,
            format: Int,
            filter: Int,
            password: String?,
            deleteSources: Boolean,
            context: Context
        ) {
            startJob(
                ArchiveFileJob(sources, archiveFile, format, filter, password, deleteSources),
                context
            )
        }

        fun compressImages(
            sources: List<Path>,
            options: ImageCompressionOptions,
            context: Context
        ) {
            startJob(CompressImagesFileJob(sources, options), context)
        }

        fun editVideo(request: VideoEditRequest, context: Context) {
            startJob(VideoEditFileJob(request), context)
        }

        fun copy(sources: List<Path>, targetDirectory: Path, context: Context) {
            startJob(CopyFileJob(sources, targetDirectory), context)
        }

        fun create(path: Path, createDirectory: Boolean, context: Context) {
            startJob(CreateFileJob(path, createDirectory), context)
        }

        fun delete(paths: List<Path>, context: Context) {
            startJob(DeleteFileJob(paths), context)
        }

        fun move(sources: List<Path>, targetDirectory: Path, context: Context) {
            startJob(MoveFileJob(sources, targetDirectory), context)
        }

        fun installApk(file: Path, context: Context) {
            startJob(InstallApkJob(file), context)
        }

        fun open(file: Path, mimeType: MimeType, withChooser: Boolean, context: Context) {
            startJob(OpenFileJob(file, mimeType, withChooser), context)
        }

        fun rename(path: Path, newName: String, context: Context) {
            startJob(RenameFileJob(path, newName), context)
        }

        fun batchRename(requests: List<BatchRenameRequest>, context: Context) {
            startJob(BatchRenameFileJob(requests), context)
        }

        fun restoreSeLinuxContext(path: Path, recursive: Boolean, context: Context) {
            startJob(RestoreFileSeLinuxContextJob(path, recursive), context)
        }

        fun save(source: Path, target: Path, context: Context) {
            startJob(SaveFileJob(source, target), context)
        }

        fun setGroup(path: Path, group: PosixGroup, recursive: Boolean, context: Context) {
            startJob(SetFileGroupJob(path, group, recursive), context)
        }

        fun setMode(
            path: Path,
            mode: Set<PosixFileModeBit>,
            recursive: Boolean,
            uppercaseX: Boolean,
            context: Context
        ) {
            startJob(SetFileModeJob(path, mode, recursive, uppercaseX), context)
        }

        fun setOwner(path: Path, owner: PosixUser, recursive: Boolean, context: Context) {
            startJob(SetFileOwnerJob(path, owner, recursive), context)
        }

        fun setSeLinuxContext(
            path: Path,
            seLinuxContext: String,
            recursive: Boolean,
            context: Context
        ) {
            startJob(SetFileSeLinuxContextJob(path, seLinuxContext, recursive), context)
        }

        fun write(
            file: Path,
            content: ByteArray,
            context: Context,
            listener: ((Boolean) -> Unit)?
        ) {
            startJob(WriteFileJob(file, content, listener), context)
        }

        @MainThread
        fun cancelJob(id: Int) {
            pendingJobs.removeFirst { it.id == id }
            instance?.cancelJob(id)
        }
    }
}
