/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import java.util.concurrent.atomic.AtomicInteger

object NotificationIds {
    const val FTP_SERVER = 1
    const val FILE_JOB_FOREGROUND_PLACEHOLDER = 2

    private val nextVideoEditResultId = AtomicInteger(1000)

    fun nextVideoEditResultId(): Int = nextVideoEditResultId.getAndIncrement()
}
