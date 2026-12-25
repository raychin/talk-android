/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2024 Parneet Singh <gurayaparneet@gmail.com>
 * SPDX-FileCopyrightText: 2021-2022 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.net.toUri
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import autodagger.AutoInjector
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.upload.chunked.ChunkedFileUploader
import com.nextcloud.talk.upload.chunked.OnDataTransferProgressListener
import com.nextcloud.talk.upload.normal.FileUploader
import com.nextcloud.talk.upload.progress.UploadNotificationIdProvider
import com.nextcloud.talk.upload.progress.UploadNotificationRenderer
import com.nextcloud.talk.upload.progress.UploadPhase
import com.nextcloud.talk.upload.progress.UploadTaskProgressSource
import com.nextcloud.talk.upload.progress.UploadTaskSnapshot
import com.nextcloud.talk.users.UserManager
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.CapabilitiesUtil
import com.nextcloud.talk.utils.FileUtils
import com.nextcloud.talk.utils.RemoteFileUtils
import com.nextcloud.talk.utils.database.user.CurrentUserProviderOld
import com.nextcloud.talk.utils.message.SendMessageUtils
import com.nextcloud.talk.utils.permissions.PlatformPermissionUtil
import com.nextcloud.talk.utils.preferences.AppPreferences
import io.reactivex.schedulers.Schedulers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import java.io.File
import javax.inject.Inject

@AutoInjector(NextcloudTalkApplication::class)
class UploadAndShareFilesWorker(val context: Context, workerParameters: WorkerParameters) :
    Worker(context, workerParameters),
    OnDataTransferProgressListener {
    @Inject
    lateinit var ncApi: NcApi

    @Inject
    lateinit var userManager: UserManager

    @Inject
    lateinit var currentUserProvider: CurrentUserProviderOld

    @Inject
    lateinit var appPreferences: AppPreferences

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var platformPermissionUtil: PlatformPermissionUtil

    var fileName: String = ""

    lateinit var roomToken: String
    lateinit var conversationName: String
    lateinit var currentUser: User

    private var referenceId: String = ""
    private var notificationId: Int = 0
    private var notificationManager: NotificationManager? = null
    private var notificationRenderer: UploadNotificationRenderer? = null
    private var isChunkedUploading = false
    private var file: File? = null
    private var chunkedFileUploader: ChunkedFileUploader? = null
    private var totalBytes: Long = 0
    private var currentPhase: UploadPhase = UploadPhase.QUEUED
    private var lastReportedProgress: Int = -1
    private var lastUploadedBytes: Long = 0
    private val stateLock = Any()

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    private var terminalHandled: Boolean = false

    @Suppress("Detekt.LongMethod", "Detekt.ReturnCount", "Detekt.TooGenericExceptionCaught")
    override fun doWork(): Result {
        NextcloudTalkApplication.sharedApplication!!.componentApplication.inject(this)

        return try {
            referenceId = inputData.getString(REFERENCE_ID)
                ?.takeIf { it.isNotBlank() }
                ?: SendMessageUtils().generateReferenceId()
            currentUser = currentUserProvider.currentUser.blockingGet()
            val sourceFile = inputData.getString(DEVICE_SOURCE_FILE)
            roomToken = inputData.getString(ROOM_TOKEN)!!
            conversationName = inputData.getString(CONVERSATION_NAME)!!
            val metaData = inputData.getString(META_DATA)

            checkNotNull(currentUser)
            checkNotNull(sourceFile)
            require(sourceFile.isNotEmpty())
            checkNotNull(roomToken)

            val sourceFileUri = sourceFile.toUri()
            fileName = FileUtils.getFileName(sourceFileUri, context)
            file = FileUtils.getFileFromUri(context, sourceFileUri)
            totalBytes = file?.length() ?: 0L
            isChunkedUploading = totalBytes > CHUNK_UPLOAD_THRESHOLD_SIZE

            startForegroundUpload()

            if (isUploadStopped()) {
                finishCancelled()
                return Result.failure()
            }

            currentPhase = UploadPhase.UPLOADING
            publishPhase(UploadPhase.UPLOADING)

            val remotePath = getRemotePath(currentUser)
            val uploadSuccess: Boolean = uploadFile(sourceFileUri, metaData, remotePath)

            if (isUploadStopped()) {
                finishCancelled()
                return Result.failure()
            }
            if (!uploadSuccess) {
                finishTask(UploadPhase.FAILED, UploadPhase.UPLOADING, UPLOAD_FAILED_CODE)
                return Result.failure()
            }

            reportProgress(totalBytes, totalBytes)
            publishPhase(UploadPhase.UPLOADED)
            if (isUploadStopped()) {
                finishCancelled()
                return Result.failure()
            }
            currentPhase = UploadPhase.SHARING
            publishPhase(UploadPhase.SHARING)
            if (isUploadStopped()) {
                finishCancelled()
                return Result.failure()
            }

            if (!shareUploadedFile(remotePath, metaData)) {
                if (isUploadStopped()) {
                    finishCancelled()
                } else {
                    finishTask(UploadPhase.FAILED, UploadPhase.SHARING, SHARE_FAILED_CODE)
                }
                return Result.failure()
            }

            finishTask(UploadPhase.SUCCEEDED)
            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Something went wrong when trying to upload file", e)
            if (isUploadStopped()) {
                finishCancelled()
            } else {
                val failedPhase = if (currentPhase == UploadPhase.SHARING) {
                    UploadPhase.SHARING
                } else {
                    UploadPhase.UPLOADING
                }
                finishTask(UploadPhase.FAILED, failedPhase, e.javaClass.simpleName)
            }
            Result.failure()
        }
    }

    private fun startForegroundUpload() {
        notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationId = UploadNotificationIdProvider.progressIdFor(referenceId)

        val renderer = UploadNotificationRenderer(
            context = context,
            notificationManager = notificationManager!!,
            notificationId = notificationId,
            failureNotificationId = UploadNotificationIdProvider.failureIdFor(referenceId),
            workId = id,
            referenceId = referenceId,
            fileName = fileName,
            conversationName = conversationName,
            roomToken = roomToken,
            internalUserId = currentUser.id!!
        )
        notificationRenderer = renderer

        val foregroundInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                notificationId,
                renderer.initialNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(notificationId, renderer.initialNotification())
        }
        setForegroundAsync(foregroundInfo).get()
        UploadTaskProgressSource.publish(buildSnapshot(UploadPhase.QUEUED))
    }

    private fun uploadFile(sourceFileUri: android.net.Uri, metaData: String?, remotePath: String): Boolean =
        if (file == null) {
            false
        } else if (isChunkedUploading) {
            Log.d(TAG, "starting chunked upload because size is " + file!!.length())
            reportProgress(0, totalBytes)
            val mimeType = context.contentResolver.getType(sourceFileUri)?.toMediaTypeOrNull()

            chunkedFileUploader = ChunkedFileUploader(okHttpClient, currentUser, roomToken, metaData, this)
            chunkedFileUploader!!.upload(file!!, mimeType, remotePath)
        } else {
            Log.d(TAG, "starting normal upload (not chunked) of $fileName")
            FileUploader(okHttpClient, context, currentUser, roomToken, ncApi, file!!)
                .upload(sourceFileUri, fileName, remotePath, metaData)
                .blockingFirst()
        }

    @Suppress("Detekt.TooGenericExceptionCaught")
    private fun shareUploadedFile(remotePath: String, metaData: String?): Boolean =
        try {
            val credentials = ApiUtils.getCredentials(currentUser.username, currentUser.token)!!
            val response = ncApi.createRemoteShare(
                credentials,
                ApiUtils.getSharingUrl(currentUser.baseUrl!!),
                remotePath,
                roomToken,
                SHARE_TYPE_ROOM,
                metaData,
                referenceId
            )
                .subscribeOn(Schedulers.io())
                .blockingFirst()
            val statusCode = response.ocs?.meta?.statusCode
            val successful = statusCode == null || statusCode in HTTP_SUCCESS_RANGE
            if (!successful) {
                Log.e(TAG, "Sharing uploaded file failed with OCS status $statusCode")
            }
            successful
        } catch (e: Exception) {
            Log.e(TAG, "Failed to share uploaded file", e)
            false
        }

    private fun getRemotePath(currentUser: User): String {
        val remotePath = CapabilitiesUtil.getAttachmentFolder(
            currentUser.capabilities!!.spreedCapability!!
        ) + "/" + fileName
        return RemoteFileUtils.getNewPathIfFileExists(ncApi, currentUser, remotePath)
    }

    override fun onTransferProgress(uploadedBytes: Long, totalBytes: Long) {
        reportProgress(uploadedBytes, totalBytes)
    }

    private fun reportProgress(uploadedBytes: Long, totalBytes: Long) {
        synchronized(stateLock) {
            if (isUploadStopped()) return

            val safeTotalBytes = totalBytes.takeIf { it > 0 } ?: this.totalBytes
            val safeUploadedBytes = if (safeTotalBytes > 0) {
                uploadedBytes.coerceIn(0L, safeTotalBytes)
            } else {
                0L
            }
            val percentage = if (safeTotalBytes > 0) {
                ((safeUploadedBytes * HUNDRED_PERCENT) / safeTotalBytes).toInt().coerceIn(0, HUNDRED_PERCENT)
            } else {
                0
            }

            if (percentage <= lastReportedProgress) return

            lastReportedProgress = percentage
            lastUploadedBytes = safeUploadedBytes
            this.totalBytes = safeTotalBytes
            publishLocked(buildSnapshot(UploadPhase.UPLOADING))
        }
    }

    private fun publishPhase(phase: UploadPhase) {
        synchronized(stateLock) {
            if (isUploadStopped() || terminalHandled) return
            publishLocked(buildSnapshot(phase))
        }
    }

    private fun publishLocked(snapshot: UploadTaskSnapshot) {
        UploadTaskProgressSource.publish(snapshot)
        notificationRenderer?.render(snapshot)
    }

    private fun finishTask(phase: UploadPhase, failedPhase: UploadPhase? = null, errorCode: String? = null) {
        synchronized(stateLock) {
            if (terminalHandled || isUploadStopped()) return
            terminalHandled = true
            currentPhase = phase
            val snapshot = buildSnapshot(phase, failedPhase, errorCode)
            publishLocked(snapshot)
            UploadTaskProgressSource.remove(referenceId)
            UploadNotificationIdProvider.releaseProgressId(referenceId)
            if (phase != UploadPhase.FAILED) {
                UploadNotificationIdProvider.releaseFailureId(referenceId)
            }
        }
    }

    private fun finishCancelled() {
        val shouldAbortUpload = synchronized(stateLock) {
            cancelRequested = true
            if (terminalHandled) return
            terminalHandled = true
            currentPhase = UploadPhase.CANCELLED
            val snapshot = buildSnapshot(UploadPhase.CANCELLED)
            publishLocked(snapshot)
            UploadTaskProgressSource.remove(referenceId)
            if (notificationId != 0) {
                UploadNotificationIdProvider.releaseProgressId(referenceId)
                UploadNotificationIdProvider.releaseFailureId(referenceId)
            }
            isChunkedUploading
        }
        if (shouldAbortUpload) {
            chunkedFileUploader?.abortUpload { }
        }
    }

    private fun buildSnapshot(
        phase: UploadPhase,
        failedPhase: UploadPhase? = null,
        errorCode: String? = null
    ): UploadTaskSnapshot =
        UploadTaskSnapshot(
            referenceId = referenceId,
            fileName = fileName,
            phase = phase,
            uploadedBytes = lastUploadedBytes,
            totalBytes = totalBytes,
            progressPercent = lastReportedProgress.takeIf { it >= 0 },
            failedPhase = failedPhase,
            errorCode = errorCode
        )

    private fun isUploadStopped(): Boolean = cancelRequested || terminalHandled || isStopped

    override fun onStopped() {
        finishCancelled()
        super.onStopped()
    }

    companion object {
        private val TAG = UploadAndShareFilesWorker::class.simpleName
        private const val DEVICE_SOURCE_FILE = "DEVICE_SOURCE_FILE"
        private const val ROOM_TOKEN = "ROOM_TOKEN"
        private const val CONVERSATION_NAME = "CONVERSATION_NAME"
        private const val META_DATA = "META_DATA"
        private const val REFERENCE_ID = "REFERENCE_ID"
        private const val CHUNK_UPLOAD_THRESHOLD_SIZE: Long = 1024000
        private const val HUNDRED_PERCENT = 100
        private const val SHARE_TYPE_ROOM = "10"
        private const val UPLOAD_FAILED_CODE = "UPLOAD_FAILED"
        private const val SHARE_FAILED_CODE = "SHARE_FAILED"
        private val HTTP_SUCCESS_RANGE = 200..299
        const val REQUEST_PERMISSION = 3123

        fun requestStoragePermission(activity: Activity) {
            when {
                Build.VERSION
                    .SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    activity.requestPermissions(
                        arrayOf(
                            Manifest.permission.READ_MEDIA_IMAGES,
                            Manifest.permission.READ_MEDIA_VIDEO,
                            Manifest.permission.READ_MEDIA_AUDIO
                        ),
                        REQUEST_PERMISSION
                    )
                }

                Build.VERSION.SDK_INT > Build.VERSION_CODES.Q -> {
                    activity.requestPermissions(
                        arrayOf(
                            Manifest.permission.READ_EXTERNAL_STORAGE
                        ),
                        REQUEST_PERMISSION
                    )
                }

                else -> {
                    activity.requestPermissions(
                        arrayOf(
                            Manifest.permission.WRITE_EXTERNAL_STORAGE
                        ),
                        REQUEST_PERMISSION
                    )
                }
            }
        }

        fun upload(
            fileUri: String,
            roomToken: String,
            conversationName: String,
            metaData: String?,
            referenceId: String = SendMessageUtils().generateReferenceId()
        ) {
            val data: Data = Data.Builder()
                .putString(DEVICE_SOURCE_FILE, fileUri)
                .putString(ROOM_TOKEN, roomToken)
                .putString(CONVERSATION_NAME, conversationName)
                .putString(META_DATA, metaData)
                .putString(REFERENCE_ID, referenceId)
                .build()
            val uploadWorker: OneTimeWorkRequest = OneTimeWorkRequest.Builder(UploadAndShareFilesWorker::class.java)
                .setInputData(data)
                .build()
            WorkManager.getInstance().enqueueUniqueWork(
                "upload-$referenceId",
                ExistingWorkPolicy.KEEP,
                uploadWorker
            )
        }
    }
}
