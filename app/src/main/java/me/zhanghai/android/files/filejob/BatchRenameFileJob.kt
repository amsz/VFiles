/*
 * Copyright (c) 2026 VFiles Contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.widget.Toast
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.mainExecutor
import me.zhanghai.android.files.batchrename.BatchRenameEngine
import me.zhanghai.android.files.batchrename.BatchRenameRequest
import me.zhanghai.android.files.provider.common.UserActionRequiredException
import me.zhanghai.android.files.util.showToast
import java.io.IOException
import java.io.InterruptedIOException

class BatchRenameFileJob(
    private val requests: List<BatchRenameRequest>
) : FileJob() {

    @Throws(IOException::class)
    override fun run() {
        val grouped = LinkedHashMap<Path, MutableList<Pair<String, String>>>()
        for (request in requests) {
            val parent = request.path.parent ?: continue
            val oldName = request.path.fileName?.toString() ?: continue
            if (oldName == request.newName) continue
            grouped.getOrPut(parent) { mutableListOf() }.add(oldName to request.newName)
        }
        val total = grouped.values.sumOf { it.size }
        if (total == 0) {
            return
        }

        var completed = 0
        var renamedCount = 0
        var failedCount = 0
        var skipAllErrors = false

        for ((parent, pairs) in grouped) {
            throwIfInterrupted()
            val finalTargets = pairs.map { it.second }.toSet()
            val steps = BatchRenameEngine.planDirectorySteps(pairs)
            val skippedTempNames = HashSet<String>()

            for (step in steps) {
                throwIfInterrupted()
                val isFinalStep = step.targetName in finalTargets
                if (step.sourceName in skippedTempNames) {
                    if (isFinalStep) {
                        failedCount++
                        completed++
                        postProgressNotification(step.targetName, completed, total)
                    }
                    continue
                }

                val sourcePath = parent.resolve(step.sourceName)
                val targetPath = parent.resolve(step.targetName)
                if (isFinalStep) {
                    postProgressNotification(step.targetName, completed, total)
                }

                when (val outcome = renameWithErrorHandling(sourcePath, targetPath, skipAllErrors)) {
                    StepOutcome.SUCCESS -> {
                        if (isFinalStep) {
                            renamedCount++
                            completed++
                        }
                    }
                    is StepOutcome.SKIPPED -> {
                        if (outcome.skipAll) {
                            skipAllErrors = true
                        }
                        if (!isFinalStep) {
                            skippedTempNames.add(step.targetName)
                        } else {
                            failedCount++
                            completed++
                        }
                    }
                }
            }
        }

        postProgressNotification("", total, total)
        showSummaryToast(buildSummaryMessage(renamedCount, failedCount))
    }

    @Throws(IOException::class)
    private fun renameWithErrorHandling(
        source: Path,
        target: Path,
        skipAllErrors: Boolean
    ): StepOutcome {
        var retry: Boolean
        do {
            retry = false
            try {
                moveAtomically(source, target)
                return StepOutcome.SUCCESS
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                e.printStackTrace()
                if (e is UserActionRequiredException) {
                    if (showUserAction(e)) {
                        retry = true
                        continue
                    }
                }
                if (skipAllErrors) {
                    return StepOutcome.SKIPPED(skipAll = true)
                }
                val result = showErrorDialog(
                    getString(R.string.file_job_rename_error_title_format, getFileName(source)),
                    getString(
                        R.string.file_job_rename_error_message_format,
                        getFileName(target),
                        getErrorMessage(e)
                    ),
                    getReadOnlyFileStore(source, e),
                    true,
                    getString(R.string.retry),
                    getString(R.string.skip),
                    getString(android.R.string.cancel)
                )
                when (result.action) {
                    FileJobErrorAction.POSITIVE -> {
                        retry = true
                        continue
                    }
                    FileJobErrorAction.NEGATIVE -> {
                        return StepOutcome.SKIPPED(skipAll = result.isAll)
                    }
                    FileJobErrorAction.NEUTRAL, FileJobErrorAction.CANCELED ->
                        throw InterruptedIOException()
                }
            }
        } while (retry)
        return StepOutcome.SUCCESS
    }

    private fun postProgressNotification(currentFileName: String, completed: Int, total: Int) {
        val title = getString(
            R.string.file_job_batch_rename_notification_title_format,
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

    private fun buildSummaryMessage(renamedCount: Int, failedCount: Int): String =
        when {
            renamedCount > 0 && failedCount == 0 ->
                getQuantityString(
                    R.plurals.batch_rename_summary_success,
                    renamedCount,
                    renamedCount
                )
            renamedCount > 0 ->
                getString(
                    R.string.batch_rename_summary_partial,
                    renamedCount,
                    failedCount
                )
            else ->
                getString(R.string.batch_rename_summary_failed)
        }

    private fun showSummaryToast(message: String) {
        mainExecutor.execute {
            service.showToast(message, Toast.LENGTH_LONG)
        }
    }

    private sealed interface StepOutcome {
        data object SUCCESS : StepOutcome
        data class SKIPPED(val skipAll: Boolean) : StepOutcome
    }
}
