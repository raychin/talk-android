/*
 * SPDX-FileCopyrightText: 2026 Nextcloud GmbH
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.upload.progress

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.work.WorkManager
import com.nextcloud.talk.R
import com.nextcloud.talk.activities.MainActivity
import com.nextcloud.talk.utils.NotificationUtils
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_INTERNAL_USER_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_ROOM_TOKEN
import java.util.UUID

@Suppress("Detekt.LongParameterList")
class UploadNotificationRenderer(
    context: Context,
    private val notificationManager: NotificationManager,
    private val notificationId: Int,
    private val failureNotificationId: Int,
    private val workId: UUID,
    private val referenceId: String,
    private val fileName: String,
    private val conversationName: String,
    private val roomToken: String,
    private val internalUserId: Long
) {
    private val appContext = context.applicationContext

    fun initialNotification(): Notification = buildProgressNotification(0, indeterminate = true)

    fun render(snapshot: UploadTaskSnapshot) {
        if (snapshot.referenceId != referenceId) return

        when (snapshot.phase) {
            UploadPhase.UPLOADING -> notifyProgress(
                snapshot.progressPercent ?: 0,
                indeterminate = snapshot.progressPercent == null
            )
            UploadPhase.UPLOADED, UploadPhase.SHARING -> notifyProgress(
                HUNDRED_PERCENT,
                indeterminate = false
            )
            UploadPhase.SUCCEEDED, UploadPhase.CANCELLED -> cancelUploadNotification()
            UploadPhase.FAILED -> showFailedNotification()
            else -> Unit
        }
    }

    private fun notifyProgress(percentage: Int, indeterminate: Boolean) {
        notificationManager.notify(
            notificationId,
            buildProgressNotification(percentage, indeterminate)
        )
    }

    private fun buildProgressNotification(percentage: Int, indeterminate: Boolean): Notification {
        val safePercentage = percentage.coerceIn(0, HUNDRED_PERCENT)
        val text = if (indeterminate) {
            shortenedFileName()
        } else {
            String.format(
                appContext.getString(R.string.nc_upload_notification_text),
                shortenedFileName(),
                conversationName,
                safePercentage
            )
        }

        return NotificationCompat.Builder(appContext, uploadChannel())
            .setContentTitle(appContext.getString(R.string.nc_upload_in_progess))
            .setContentText(text)
            .setSmallIcon(R.drawable.upload_white)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(HUNDRED_PERCENT, if (indeterminate) 0 else safePercentage, indeterminate)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(getIntentToOpenConversation())
            .addAction(
                R.drawable.ic_cancel_white_24dp,
                appContext.getString(R.string.nc_cancel),
                getCancelUploadIntent()
            )
            .build()
    }

    private fun showFailedNotification() {
        cancelUploadNotification()

        val failureNotification = NotificationCompat.Builder(appContext, uploadChannel())
            .setContentTitle(appContext.getString(R.string.nc_upload_failed_notification_title))
            .setContentText(
                String.format(
                    appContext.getString(R.string.nc_upload_failed_notification_text),
                    fileName
                )
            )
            .setSmallIcon(R.drawable.baseline_error_24)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(getIntentToOpenConversation())
            .build()
        notificationManager.notify(failureNotificationId, failureNotification)
    }

    private fun cancelUploadNotification() {
        notificationManager.cancel(notificationId)
    }

    private fun uploadChannel(): String = NotificationUtils.NotificationChannels.NOTIFICATION_CHANNEL_UPLOADS.name

    private fun shortenedFileName(): String =
        if (fileName.length > NOTIFICATION_FILE_NAME_MAX_LENGTH) {
            THREE_DOTS + fileName.takeLast(NOTIFICATION_FILE_NAME_MAX_LENGTH)
        } else {
            fileName
        }

    private fun getCancelUploadIntent(): PendingIntent =
        WorkManager.getInstance(appContext).createCancelPendingIntent(workId)

    private fun getIntentToOpenConversation(): PendingIntent {
        val bundle = Bundle()
        val intent = Intent(appContext, MainActivity::class.java)
        intent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        bundle.putString(KEY_ROOM_TOKEN, roomToken)
        bundle.putLong(KEY_INTERNAL_USER_ID, internalUserId)
        intent.putExtras(bundle)

        val intentFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        return PendingIntent.getActivity(
            appContext,
            System.currentTimeMillis().toInt(),
            intent,
            intentFlag
        )
    }

    companion object {
        private const val HUNDRED_PERCENT = 100
        private const val NOTIFICATION_FILE_NAME_MAX_LENGTH = 20
        private const val THREE_DOTS = "…"
    }
}
