/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.NotificationChannelTemplate
import me.zhanghai.android.files.util.NotificationTemplate

val fileJobNotificationTemplate =
    NotificationTemplate(
        NotificationChannelTemplate(
            "file_job",
            R.string.notification_channel_file_job_name,
            NotificationManagerCompat.IMPORTANCE_LOW,
            descriptionRes = R.string.notification_channel_file_job_description,
            showBadge = false
        ),
        smallIcon = R.drawable.notification_icon,
        ongoing = true,
        onlyAlertOnce = true,
        category = NotificationCompat.CATEGORY_PROGRESS,
        priority = NotificationCompat.PRIORITY_LOW
    )

val videoEditResultNotificationTemplate =
    NotificationTemplate(
        NotificationChannelTemplate(
            "video_edit_result",
            R.string.notification_channel_video_edit_result_name,
            NotificationManagerCompat.IMPORTANCE_DEFAULT,
            descriptionRes = R.string.notification_channel_video_edit_result_description,
            showBadge = true
        ),
        smallIcon = R.drawable.notification_icon,
        ongoing = false,
        onlyAlertOnce = true,
        autoCancel = true,
        category = NotificationCompat.CATEGORY_STATUS,
        priority = NotificationCompat.PRIORITY_DEFAULT
    )
