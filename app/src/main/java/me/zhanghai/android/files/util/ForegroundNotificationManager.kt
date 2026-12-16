/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.util

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.ServiceCompat
import me.zhanghai.android.files.app.notificationManager
import me.zhanghai.android.files.compat.startForegroundCompat
import me.zhanghai.android.files.compat.stopForegroundCompat

class ForegroundNotificationManager(private val service: Service) {
    private val notifications = mutableMapOf<Int, Notification>()

    private var foregroundId = 0
    private var foregroundServiceType = 0

    @SuppressLint("MissingPermission")
    fun notify(
        id: Int,
        notification: Notification,
        serviceType: Int = defaultForegroundServiceType()
    ) {
        synchronized(notifications) {
            if (notifications.isEmpty()) {
                service.startForegroundCompat(id, notification, serviceType)
                notifications[id] = notification
                foregroundId = id
                foregroundServiceType = serviceType
            } else {
                notifications[id] = notification
                if (id == foregroundId || serviceType != foregroundServiceType) {
                    val fgNotification = notifications[foregroundId] ?: notification
                    service.startForegroundCompat(foregroundId, fgNotification, serviceType)
                    foregroundServiceType = serviceType
                }
                if (id != foregroundId) {
                    notificationManager.notify(id, notification)
                }
            }
        }
    }

    fun updateForegroundServiceType(serviceType: Int) {
        synchronized(notifications) {
            if (notifications.isEmpty() || serviceType == foregroundServiceType) {
                return
            }
            val fgNotification = notifications[foregroundId] ?: return
            service.startForegroundCompat(foregroundId, fgNotification, serviceType)
            foregroundServiceType = serviceType
        }
    }

    fun cancel(id: Int) {
        synchronized(notifications) {
            if (id !in notifications) {
                return
            }
            if (id == foregroundId) {
                if (notifications.size == 1) {
                    service.stopForegroundCompat(ServiceCompat.STOP_FOREGROUND_REMOVE)
                    notifications -= id
                    foregroundId = 0
                    foregroundServiceType = 0
                } else {
                    notifications.entries.find { it.key != id }!!.let {
                        service.startForegroundCompat(it.key, it.value, foregroundServiceType)
                        foregroundId = it.key
                    }
                    notificationManager.cancel(id)
                    notifications -= id
                }
            } else {
                notificationManager.cancel(id)
                notifications -= id
            }
        }
    }

    companion object {
        fun defaultForegroundServiceType(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
    }
}
