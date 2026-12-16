/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.compat

import android.app.Notification
import android.app.Service
import android.os.Build
import androidx.core.app.ServiceCompat

fun Service.startForegroundCompat(
    id: Int,
    notification: Notification,
    foregroundServiceType: Int
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(id, notification, foregroundServiceType)
    } else {
        startForeground(id, notification)
    }
}

fun Service.stopForegroundCompat(flags: Int) {
    ServiceCompat.stopForeground(this, flags)
}
