/*
 * Nextcloud Talk - Android Client
 *
 * SPDX-FileCopyrightText: 2021-2025 Marcel Hibbe <dev@mhibbe.de>
 * SPDX-FileCopyrightText: 2022 Andy Scherzinger <info@andy-scherzinger.de>
 * SPDX-FileCopyrightText: 2017-2018 Mario Danic <mario@lovelyhq.com>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.nextcloud.talk.jobs

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import android.util.Base64
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.emoji2.text.EmojiCompat
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.Worker
import androidx.work.WorkerParameters
import autodagger.AutoInjector
import coil.executeBlocking
import coil.imageLoader
import coil.request.ImageRequest
import com.bluelinelabs.logansquare.LoganSquare
import com.nextcloud.talk.R
import com.nextcloud.talk.activities.MainActivity
import com.nextcloud.talk.api.NcApi
import com.nextcloud.talk.application.NextcloudTalkApplication
import com.nextcloud.talk.application.NextcloudTalkApplication.Companion.sharedApplication
import com.nextcloud.talk.arbitrarystorage.ArbitraryStorageManager
import com.nextcloud.talk.callnotification.CallNotificationActivity
import com.nextcloud.talk.chat.data.network.ChatNetworkDataSource
import com.nextcloud.talk.conversationlist.clps.ConversationListRefreshEvent
import com.nextcloud.talk.data.user.model.User
import com.nextcloud.talk.models.SignatureVerification
import com.nextcloud.talk.models.domain.ConversationModel
import com.nextcloud.talk.models.json.chat.ChatUtils.Companion.getParsedMessage
import com.nextcloud.talk.models.json.conversations.ConversationEnums
import com.nextcloud.talk.models.json.notifications.NotificationOverall
import com.nextcloud.talk.models.json.participants.Participant
import com.nextcloud.talk.models.json.push.DecryptedPushMessage
import com.nextcloud.talk.models.json.push.NotificationUser
import com.nextcloud.talk.receivers.DirectReplyReceiver
import com.nextcloud.talk.receivers.DismissRecordingAvailableReceiver
import com.nextcloud.talk.receivers.MarkAsReadReceiver
import com.nextcloud.talk.receivers.ShareRecordingToChatReceiver
import com.nextcloud.talk.users.UserManager
import com.nextcloud.talk.utils.ApiUtils
import com.nextcloud.talk.utils.CapabilitiesUtil
import com.nextcloud.talk.utils.ConversationUtils
import com.nextcloud.talk.utils.NotificationUtils
import com.nextcloud.talk.utils.NotificationUtils.cancelAllNotificationsForAccount
import com.nextcloud.talk.utils.NotificationUtils.cancelNotification
import com.nextcloud.talk.utils.NotificationUtils.findNotificationForRoom
import com.nextcloud.talk.utils.NotificationUtils.getCallRingtoneUri
import com.nextcloud.talk.utils.NotificationUtils.loadAvatarSync
import com.nextcloud.talk.utils.ParticipantPermissions
import com.nextcloud.talk.utils.PushUtils
import com.nextcloud.talk.utils.SpreedFeatures
import com.nextcloud.talk.utils.singletons.ApplicationWideCurrentRoomHolder
import com.nextcloud.talk.utils.bundle.BundleKeys
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_DISMISS_RECORDING_URL
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_FROM_NOTIFICATION_START_CALL
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_INTERNAL_USER_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_MESSAGE_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_ID
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_RESTRICT_DELETION
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_NOTIFICATION_TIMESTAMP
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_OPENED_VIA_NOTIFICATION
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_REMOTE_TALK_SHARE
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_ROOM_ONE_TO_ONE
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_ROOM_TOKEN
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_SHARE_RECORDING_TO_CHAT_URL
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_SYSTEM_NOTIFICATION_ID
import com.nextcloud.talk.data.database.dao.ChatBlocksDao
import com.nextcloud.talk.data.database.mappers.asEntity
import com.nextcloud.talk.data.database.model.ChatBlockEntity
import com.nextcloud.talk.data.source.local.TalkDatabase
import com.nextcloud.talk.models.json.chat.ChatOverall
import com.nextcloud.talk.utils.bundle.BundleKeys.KEY_THREAD_ID
import com.nextcloud.talk.utils.preferences.AppPreferences
import io.reactivex.Observer
import io.reactivex.disposables.Disposable
import io.reactivex.schedulers.Schedulers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import okhttp3.JavaNetCookieJar
import okhttp3.OkHttpClient
import org.greenrobot.eventbus.EventBus
import retrofit2.Retrofit
import java.net.CookieManager
import java.security.InvalidKeyException
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.util.concurrent.TimeUnit
import java.util.function.Consumer
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.NoSuchPaddingException
import javax.inject.Inject

@AutoInjector(NextcloudTalkApplication::class)
class NotificationWorker(context: Context, workerParams: WorkerParameters) : Worker(context, workerParams) {

    @Inject
    lateinit var appPreferences: AppPreferences

    @JvmField
    @Inject
    var arbitraryStorageManager: ArbitraryStorageManager? = null

    @JvmField
    @Inject
    var retrofit: Retrofit? = null

    var chatNetworkDataSource: ChatNetworkDataSource? = null
        @Inject set

    @Inject
    lateinit var userManager: UserManager

    @JvmField
    @Inject
    var okHttpClient: OkHttpClient? = null
    private lateinit var credentials: String
    private lateinit var ncApi: NcApi
    private lateinit var pushMessage: DecryptedPushMessage
    private lateinit var signatureVerification: SignatureVerification
    private var context: Context? = null
    private var conversationType: String? = "one2one"
    private lateinit var notificationManager: NotificationManagerCompat
    private var imagePreviewUrl: String? = null
    private var imageMimeType: String? = null

    override fun doWork(): Result {
        sharedApplication!!.componentApplication.inject(this)
        context = applicationContext

        // 此方法subject和signature异常数据会报错
        initDecryptedData(inputData)
        initNcApiAndCredentials()

        notificationManager = NotificationManagerCompat.from(context!!)

        pushMessage.timestamp = System.currentTimeMillis()

        Log.d(TAG, pushMessage.toString())
        Log.d(TAG, "pushMessage.id (=KEY_ROOM_TOKEN): " + pushMessage.id)
        Log.d(TAG, "pushMessage.notificationId: " + pushMessage.notificationId)
        Log.d(TAG, "pushMessage.notificationIds: " + pushMessage.notificationIds)
        Log.d(TAG, "pushMessage.timestamp: " + pushMessage.timestamp)
        if (pushMessage.delete) {
            cancelNotification(context, signatureVerification.user!!, pushMessage.notificationId)
        } else if (pushMessage.deleteAll) {
            cancelAllNotificationsForAccount(context, signatureVerification.user!!)
        } else if (pushMessage.deleteMultiple) {
            for (notificationId in pushMessage.notificationIds!!) {
                cancelNotification(context, signatureVerification.user!!, notificationId)
            }
        } else if (isTalkNotification()) {
            Log.d(TAG, "pushMessage.type: " + pushMessage.type)
            when (pushMessage.type) {
                TYPE_CHAT, TYPE_ROOM, TYPE_RECORDING, TYPE_REMINDER -> handleNonCallPushMessage()
                TYPE_REMOTE_TALK_SHARE -> handleRemoteTalkSharePushMessage()
                TYPE_CALL -> handleCallPushMessage()
                else -> Log.e(TAG, pushMessage.type + " is not handled")
            }
        } else if (isAdminTalkNotification()) {
            Log.d(TAG, "pushMessage.type: " + pushMessage.type)
            when (pushMessage.type) {
                TYPE_ADMIN_NOTIFICATIONS -> handleTestPushMessage()
                else -> Log.e(TAG, pushMessage.type + " is not handled")
            }
        } else {
            Log.d(TAG, "a pushMessage that is not for spreed was received.")
        }

        return Result.success()
    }

    private fun handleTestPushMessage() {
        val intent = Intent(context, MainActivity::class.java)
        intent.flags = getIntentFlags()
        showNotification(intent, null)
    }

    private fun handleNonCallPushMessage() {
        val mainActivityIntent = createMainActivityIntent()
        getNcDataAndShowNotification(mainActivityIntent)
        // 主动拉去最新消息，同步到本地数据
        if (TYPE_CHAT == pushMessage.type) {
            syncLatestMessagesToDb()
        }
    }

    private fun handleRemoteTalkSharePushMessage() {
        val mainActivityIntent = Intent(context, MainActivity::class.java)
        mainActivityIntent.flags = getIntentFlags()
        val bundle = Bundle()
        bundle.putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
        bundle.putBoolean(KEY_REMOTE_TALK_SHARE, true)
        mainActivityIntent.putExtras(bundle)
        getNcDataAndShowNotification(mainActivityIntent)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun handleCallPushMessage() {
        Log.d("RAYCALL", "handleCallPushMessage start")
        NotificationUtils.ensureNotificationChannels(applicationContext, appPreferences)
        // 新来电响铃前跨账户清理残留的旧来电横幅，避免上一次其他账户的来电通知混入
        NotificationUtils.cancelAllIncomingCallNotifications(applicationContext)
        // 重置上一通来电的“本机已接听”标记（新响铃周期开始）
        ApplicationWideCurrentRoomHolder.getInstance().answeredLocallyRoomToken = ""
        val user = signatureVerification.user!!
        val userBeingCalled = userManager.getUserWithId(user.id!!).blockingGet()
        val roomToken = pushMessage.id
        val systemNotificationId = pushMessage.timestamp.toInt()
        Log.d(
            "RAYCALL",
            "roomToken=$roomToken systemNotificationId=$systemNotificationId nid=${pushMessage.notificationId}"
        )

        // 在 Worker 工作线程同步取房间（带超时）；失败时用 push subject 兜底最小通知
        val conversation: ConversationModel? = try {
            if (userBeingCalled != null && roomToken != null) {
                chatNetworkDataSource?.getRoom(userBeingCalled, roomToken = roomToken)
                    ?.subscribeOn(Schedulers.io())
                    ?.timeout(CALL_GET_ROOM_TIMEOUT_SEC, TimeUnit.SECONDS)
                    ?.blockingFirst()
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e("RAYCALL", "Failed to get room for call push, fallback to minimal notification", e)
            null
        }

        // setUserAsActive 是阻塞 DB 调用，保持在 Worker 工作线程，不切主线程
        if (userBeingCalled != null) {
            try {
                userManager.setUserAsActive(userBeingCalled).blockingGet()
            } catch (e: Exception) {
                Log.e("RAYCALL", "Failed to set user as active", e)
            }
        }

        val callNotification = buildIncomingCallNotification(userBeingCalled, conversation, systemNotificationId)

        var wakeLock: PowerManager.WakeLock? = null
        try {
            wakeLock = acquireCallWakeLock()
            // 前台保活通知与来电横幅彻底解耦：使用独立固定 id 的静默通知承载 dataSync FGS，
            // 避免 WorkManager 前台服务通知与来电横幅共用 id 导致横幅/铃声循环复现。
            try {
                val foregroundNotification = buildCallRingingForegroundNotification()
                val foregroundInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ForegroundInfo(
                        CALL_RINGING_FOREGROUND_NOTIFICATION_ID,
                        foregroundNotification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    ForegroundInfo(CALL_RINGING_FOREGROUND_NOTIFICATION_ID, foregroundNotification)
                }
                setForegroundAsync(foregroundInfo).get()
                Log.d("RAYCALL", "setForegroundAsync ok")
            } catch (e: Exception) {
                Log.e("RAYCALL", "setForeground for call ringing failed", e)
            }
            // 来电横幅单独发布，状态机结束时只移除该 id；前台通知由 Worker 结束时自动移除
            sendNotification(systemNotificationId, callNotification)

            if (!roomToken.isNullOrEmpty()) {
                runCallRingingStateMachine(conversation, roomToken, systemNotificationId)
            }
        } finally {
            wakeLock?.let {
                try {
                    if (it.isHeld) it.release()
                } catch (e: Exception) {
                    Log.e("RAYCALL", "Failed to release call wake lock", e)
                }
            }
            Log.d("RAYCALL", "handleCallPushMessage end")
        }
    }

    /**
     * 仅用于 WorkManager 前台服务保活的静默通知：独立固定 id、低重要性渠道、无铃声、
     * 无 fullScreenIntent、无 FLAG_INSISTENT，因此不会弹来电横幅或触发响铃循环。
     */
    private fun buildCallRingingForegroundNotification(): Notification {
        return NotificationCompat.Builder(
            applicationContext,
            NotificationUtils.NotificationChannels.NOTIFICATION_CHANNEL_UPLOADS.name
        )
            .setSmallIcon(R.drawable.ic_call_black_24dp)
            .setContentTitle(EmojiCompat.get().process(pushMessage.subject))
            .setContentText(applicationContext.getString(R.string.nc_app_name))
            .setOngoing(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .build()
    }

    private fun createCallBundle(userBeingCalled: User?, conversation: ConversationModel?): Bundle {
        val bundle = Bundle()
        bundle.putString(KEY_ROOM_TOKEN, pushMessage.id)
        bundle.putInt(KEY_NOTIFICATION_TIMESTAMP, pushMessage.timestamp.toInt())
        bundle.putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
        bundle.putBoolean(KEY_FROM_NOTIFICATION_START_CALL, true)

        if (conversation == null) {
            bundle.putString(BundleKeys.KEY_CONVERSATION_DISPLAY_NAME, pushMessage.subject)
            return bundle
        }

        val isOneToOneCall = conversation.type == ConversationEnums.ConversationType.ROOM_TYPE_ONE_TO_ONE_CALL
        bundle.putBoolean(KEY_ROOM_ONE_TO_ONE, isOneToOneCall)
        bundle.putString(BundleKeys.KEY_CONVERSATION_NAME, conversation.name)
        bundle.putString(BundleKeys.KEY_CONVERSATION_DISPLAY_NAME, conversation.displayName)
        bundle.putInt(BundleKeys.KEY_CALL_FLAG, conversation.callFlag)

        val participantPermission = ParticipantPermissions(
            userBeingCalled?.capabilities?.spreedCapability,
            conversation
        )
        bundle.putBoolean(
            BundleKeys.KEY_PARTICIPANT_PERMISSION_CAN_PUBLISH_AUDIO,
            participantPermission.canPublishAudio()
        )
        bundle.putBoolean(
            BundleKeys.KEY_PARTICIPANT_PERMISSION_CAN_PUBLISH_VIDEO,
            participantPermission.canPublishVideo()
        )
        bundle.putBoolean(
            BundleKeys.KEY_IS_MODERATOR,
            ConversationUtils.isParticipantOwnerOrModerator(conversation)
        )
        return bundle
    }

    private fun buildIncomingCallNotification(
        userBeingCalled: User?,
        conversation: ConversationModel?,
        systemNotificationId: Int
    ): Notification {
        val callActivityIntent = Intent(context, CallNotificationActivity::class.java)
        callActivityIntent.putExtras(createCallBundle(userBeingCalled, conversation))
        // 从通知栏/前台服务以 Application Context 拉起 singleTask 来电页需 NEW_TASK，否则只把应用带到前台
        callActivityIntent.flags = getIntentFlags() or Intent.FLAG_ACTIVITY_NEW_TASK

        val pendingIntentFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        // 点击横幅与全屏弹出使用各自独立的 PendingIntent，避免部分 ROM 复用同一实例导致点击无响应
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            systemNotificationId,
            callActivityIntent,
            pendingIntentFlags
        )
        val fullScreenPendingIntent = PendingIntent.getActivity(
            context,
            systemNotificationId + 1,
            callActivityIntent,
            pendingIntentFlags
        )
        Log.d("RAYCALL", "buildIncomingCallNotification id=$systemNotificationId")

        val soundUri = getCallRingtoneUri(applicationContext, appPreferences)
        val notificationChannelId = NotificationUtils.NotificationChannels.NOTIFICATION_CHANNEL_CALLS_V4.name
        val baseUrl = signatureVerification.user!!.baseUrl!!.toUri().host

        // 关键：两类 ID 分离——系统通知 id 用 timestamp；extras KEY_NOTIFICATION_ID 用服务端 nid
        val extras = Bundle().apply {
            putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
            putString(KEY_ROOM_TOKEN, pushMessage.id)
            putLong(KEY_NOTIFICATION_ID, pushMessage.notificationId ?: -1L)
        }

        val notification =
            NotificationCompat.Builder(applicationContext, notificationChannelId)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setSmallIcon(R.drawable.ic_call_black_24dp)
                .setSubText(baseUrl)
                .setShowWhen(true)
                .setWhen(pushMessage.timestamp)
                .setContentTitle(EmojiCompat.get().process(pushMessage.subject))
                .setAutoCancel(false)
                .setOngoing(true)
                .setContentIntent(contentPendingIntent)
                .setFullScreenIntent(fullScreenPendingIntent, true)
                .setSound(soundUri)
                .setExtras(extras)
                .build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        return notification
    }

    /**
     * 来电响铃统一状态机，运行在 Worker 工作线程内（对齐 iOS CallKitManager + CallResiliencePolicy）。
     * - 5s 间隔、45s 上限；
     * - 支持 call-notification-state-api 时优先用 /notification-state（200 保持 / 201 未接来电 / 403,404 连续 3 次未接来电）；
     * - 否则或请求异常退化 getPeersForCall（空 → 未接来电；含自己 → 他端接听，静默移除响铃通知）；
     * - 不以“通知是否可见”为结束条件，避免 CallNotificationActivity.onStop 取消通知导致误判；
     * - 结束动作幂等（finished 标志），同一响铃周期只触发一次。
     */
    @Suppress("TooGenericExceptionCaught")
    private fun runCallRingingStateMachine(
        conversation: ConversationModel?,
        roomToken: String,
        systemNotificationId: Int
    ) {
        val user = signatureVerification.user!!
        val apiVersion = ApiUtils.getConversationApiVersion(user, intArrayOf(ApiUtils.API_V4, 1))
        val callUrl = ApiUtils.getUrlForCall(apiVersion, user.baseUrl, roomToken)
        val hasStateApi = CapabilitiesUtil.hasSpreedFeatureCapability(
            user.capabilities?.spreedCapability,
            SpreedFeatures.CALL_NOTIFICATION_STATE
        )

        val start = SystemClock.elapsedRealtime()
        var consecutiveNotFound = 0
        var finished = false

        fun isAnsweredLocally(): Boolean {
            val holder = ApplicationWideCurrentRoomHolder.getInstance()
            return (holder.answeredLocallyRoomToken == roomToken) ||
                (holder.isInCall && holder.currentRoomToken == roomToken)
        }

        fun finish(missed: Boolean, answeredElsewhere: Boolean = false) {
            if (finished) return
            finished = true
            // 本机已从横幅接听或正在该房间通话时，绝不弹“错过了通话”
            val localAnswered = isAnsweredLocally()
            if (missed && !localAnswered) {
                showMissedCallNotification(conversation)
            }
            removeNotification(systemNotificationId)
            Log.d(
                "RAYCALL",
                "call ringing finished: missed=$missed answeredElsewhere=$answeredElsewhere localAnswered=$localAnswered"
            )
        }

        while (!finished && SystemClock.elapsedRealtime() - start < CALL_RINGING_TIMEOUT_MS) {
            Thread.sleep(CALL_RINGING_POLL_INTERVAL_MS)
            if (finished) break
            // 本机已接听则立即静默结束响铃状态机，避免对方挂断后被误判为未接来电
            if (isAnsweredLocally()) {
                finish(missed = false, answeredElsewhere = true)
                break
            }
            try {
                if (hasStateApi) {
                    val response = ncApi.getCallNotificationState(
                        credentials,
                        "$callUrl/notification-state"
                    ).blockingFirst()
                    when (response.code()) {
                        200 -> consecutiveNotFound = 0
                        201 -> {
                            finish(missed = true)
                            break
                        }
                        403, 404 -> {
                            consecutiveNotFound++
                            if (consecutiveNotFound >= CALL_NOTIFICATION_MAX_NOT_FOUND) {
                                finish(missed = true)
                                break
                            }
                        }
                        else -> Log.d("RAYCALL", "unexpected call notification state: ${response.code()}")
                    }
                } else {
                    val peers = ncApi.getPeersForCall(credentials, callUrl)
                        .blockingFirst().ocs?.data.orEmpty()
                    if (peers.isEmpty()) {
                        finish(missed = true)
                        break
                    }
                    if (peers.any {
                            it.actorId == user.userId && it.actorType == Participant.ActorType.USERS
                        }) {
                        finish(missed = false, answeredElsewhere = true)
                        break
                    }
                    consecutiveNotFound = 0
                }
            } catch (e: Exception) {
                // 瞬时网络失败仅重试，不结束响铃
                Log.e("RAYCALL", "call state poll failed", e)
            }
        }
        if (!finished) {
            finish(missed = true)
        }
    }

    private fun acquireCallWakeLock(): PowerManager.WakeLock? {
        return try {
            val powerManager = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "nctalk:callringing"
            )
            wakeLock.acquire(CALL_RINGING_TIMEOUT_MS + CALL_RINGING_POLL_INTERVAL_MS)
            wakeLock
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire wake lock", e)
            null
        }
    }

    private fun initNcApiAndCredentials() {
        credentials = ApiUtils.getCredentials(
            signatureVerification.user!!.username,
            signatureVerification.user!!.token
        )!!
        ncApi = retrofit!!.newBuilder().client(
            okHttpClient!!.newBuilder().cookieJar(
                JavaNetCookieJar(
                    CookieManager()
                )
            ).build()
        ).build().create(
            NcApi::class.java
        )
    }

    @Suppress("TooGenericExceptionCaught", "NestedBlockDepth", "ComplexMethod", "LongMethod")
    private fun initDecryptedData(inputData: Data) {
        val subject = inputData.getString(BundleKeys.KEY_NOTIFICATION_SUBJECT)
        val signature = inputData.getString(BundleKeys.KEY_NOTIFICATION_SIGNATURE)
        try {
            val base64DecodedSubject = Base64.decode(subject, Base64.DEFAULT)
            val base64DecodedSignature = Base64.decode(signature, Base64.DEFAULT)
            val pushUtils = PushUtils()
            val privateKey = pushUtils.readKeyFromFile(false) as PrivateKey
            try {
                signatureVerification = pushUtils.verifySignature(
                    base64DecodedSignature,
                    base64DecodedSubject
                )
                if (signatureVerification.signatureValid) {
                    val cipher = Cipher.getInstance("RSA/None/PKCS1Padding")
                    cipher.init(Cipher.DECRYPT_MODE, privateKey)
                    val decryptedSubject = cipher.doFinal(base64DecodedSubject)

                    pushMessage = LoganSquare.parse(
                        String(decryptedSubject),
                        DecryptedPushMessage::class.java
                    )
                }
            } catch (e: NoSuchAlgorithmException) {
                Log.e(TAG, "No proper algorithm to decrypt the message ", e)
            } catch (e: NoSuchPaddingException) {
                Log.e(TAG, "No proper padding to decrypt the message ", e)
            } catch (e: InvalidKeyException) {
                Log.e(TAG, "Invalid private key ", e)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error occurred while initializing decoded data ", e)
        }
    }

    private fun isTalkNotification() = SPREED_APP == pushMessage.app

    private fun isAdminTalkNotification() = ADMIN_NOTIFICATION_TALK == pushMessage.app

    private fun getNcDataAndShowNotification(intent: Intent) {
        val user = signatureVerification.user

        // see https://github.com/nextcloud/notifications/blob/master/docs/ocs-endpoint-v2.md
        Log.e("Ray", ApiUtils.getUrlForNcNotificationWithId(
            user!!.baseUrl!!,
            (pushMessage.notificationId!!).toString()
        ))
        ncApi.getNcNotification(
            credentials,
            ApiUtils.getUrlForNcNotificationWithId(
                user!!.baseUrl!!,
                pushMessage.notificationId.toString()
            )
        )
            .blockingSubscribe(object : Observer<NotificationOverall> {
                override fun onSubscribe(d: Disposable) {
                    // unused atm
                }

                override fun onNext(notificationOverall: NotificationOverall) {
                    val ncNotification = notificationOverall.ocs!!.notification
                    if (ncNotification != null) {
                        enrichPushMessageByNcNotificationData(ncNotification)

                        val threadId = parseThreadId(ncNotification.objectId)
                        threadId?.let { intent.putExtra(KEY_THREAD_ID, it) }

                        showNotification(intent, ncNotification)

                        // 通过 EventBus 通知会话列表页刷新
                        notifyConversationListRefresh(user)
                    }
                }

                override fun onError(e: Throwable) {
                    fun setContentsFromPushNotificationSubject() {
                        if (pushMessage.subject.contains(LINEBREAK)) {
                            pushMessage.text = pushMessage.subject.substringAfter(LINEBREAK)
                            pushMessage.subject = pushMessage.subject.substringBefore(LINEBREAK)
                        }
                    }

                    setContentsFromPushNotificationSubject()
                    showNotification(intent, null)

                    Log.e(TAG, "Failed to get NC notification. Using decrypted data from push notification itself", e)
                    // if (BuildConfig.DEBUG) {
                    //     Handler(Looper.getMainLooper()).post {
                    //         Toast.makeText(context, "Failed to get NC notification", Toast.LENGTH_LONG).show()
                    //     }
                    // }
                }

                override fun onComplete() {
                    // unused atm
                }
            })
    }

    private fun enrichPushMessageByNcNotificationData(
        ncNotification: com.nextcloud.talk.models.json.notifications.Notification
    ) {
        pushMessage.objectId = ncNotification.objectId
        pushMessage.timestamp = ncNotification.datetime!!.millis

        if (ncNotification.messageRichParameters != null &&
            ncNotification.messageRichParameters!!.isNotEmpty()
        ) {
            pushMessage.text = getParsedMessage(
                ncNotification.messageRich,
                ncNotification.messageRichParameters
            )
        } else {
            pushMessage.text = ncNotification.message
        }

        val subjectRichParameters = ncNotification.subjectRichParameters
        if (subjectRichParameters != null && subjectRichParameters.isNotEmpty()) {
            val callHashMap = subjectRichParameters["call"]
            val userHashMap = subjectRichParameters["user"]
            val guestHashMap = subjectRichParameters["guest"]
            if (callHashMap != null && callHashMap.isNotEmpty() && callHashMap.containsKey("name")) {
                if (subjectRichParameters.containsKey("reaction")) {
                    pushMessage.subject = ""
                } else if (ncNotification.objectType == "chat") {
                    pushMessage.subject = callHashMap["name"]!!
                } else {
                    pushMessage.subject = ncNotification.subject!!
                }

                if (subjectRichParameters.containsKey("reaction")) {
                    pushMessage.text = ncNotification.subject
                }

                if (callHashMap.containsKey("call-type")) {
                    conversationType = callHashMap["call-type"]
                }
            }
            val notificationUser = NotificationUser()
            if (userHashMap != null && userHashMap.isNotEmpty()) {
                notificationUser.id = userHashMap["id"]
                notificationUser.type = userHashMap["type"]
                notificationUser.name = userHashMap["name"]
                pushMessage.notificationUser = notificationUser
            } else if (guestHashMap != null && guestHashMap.isNotEmpty()) {
                notificationUser.id = guestHashMap["id"]
                notificationUser.type = guestHashMap["type"]
                notificationUser.name = guestHashMap["name"]
                pushMessage.notificationUser = notificationUser
            }
        } else {
            pushMessage.subject = ncNotification.subject.orEmpty()
        }

        checkAndExtractImagePreviewData(ncNotification)
    }

    private fun checkAndExtractImagePreviewData(
        notification: com.nextcloud.talk.models.json.notifications.Notification
    ) {
        imagePreviewUrl = null
        imageMimeType = null
        val msgParams = notification.messageRichParameters
        if (msgParams != null) {
            for ((_, param) in msgParams) {
                if (extractImagePreviewData(param)) break
            }
        }
    }

    private fun extractImagePreviewData(param: HashMap<String?, String?>): Boolean {
        if (param["type"] == "file") {
            val mimetype = param["mimetype"].orEmpty()
            val fileId = param["id"]
            if (mimetype.startsWith("image/") && fileId != null) {
                val baseUrl = signatureVerification.user!!.baseUrl!!
                val px = context!!.resources.displayMetrics.widthPixels
                imagePreviewUrl = ApiUtils.getUrlForFilePreviewWithFileId(baseUrl, fileId, px)
                imageMimeType = mimetype
                return true
            }
        }
        return false
    }

    @Suppress("MagicNumber")
    private fun showNotification(
        intent: Intent,
        ncNotification: com.nextcloud.talk.models.json.notifications.Notification?
    ) {
        var category = ""
        when (pushMessage.type) {
            TYPE_CHAT, TYPE_ROOM, TYPE_RECORDING, TYPE_REMINDER, TYPE_ADMIN_NOTIFICATIONS, TYPE_REMOTE_TALK_SHARE ->
                category = Notification.CATEGORY_MESSAGE

            TYPE_CALL ->
                category = Notification.CATEGORY_CALL

            else -> Log.e(TAG, "unknown pushMessage.type")
        }

        // if (TYPE_CALL != pushMessage.type) {
            // 在 showNotification 方法开始处添加计数
            // runBlocking {
                val currentCount = appPreferences.getNotificationCount()
                Log.e("Ray", "showNotification currentCount = $currentCount")
                val newCount = currentCount + 1
                appPreferences.setNotificationCount(newCount)
                Log.e("Ray", "showNotification set = ${appPreferences.getNotificationCount()}")
            // }
        // }

        val pendingIntent = createUniquePendingIntent(intent)
        val uri = signatureVerification.user!!.baseUrl!!.toUri()
        val baseUrl = uri.host

        var contentTitle: CharSequence? = ""
        if (!TextUtils.isEmpty(pushMessage.subject)) {
            contentTitle = EmojiCompat.get().process(pushMessage.subject)
        }

        var contentText: CharSequence? = ""
        if (!TextUtils.isEmpty(pushMessage.text)) {
            contentText = EmojiCompat.get().process(pushMessage.text)
        }

        val autoCancelOnClick = TYPE_RECORDING != pushMessage.type

        val notificationBuilder =
            createNotificationBuilder(
                category,
                contentTitle,
                contentText,
                baseUrl,
                pendingIntent,
                autoCancelOnClick
            )

        if (ncNotification != null) {
            notificationBuilder.setLargeIcon(getLargeIcon())
        }

        val activeStatusBarNotification = findNotificationForRoom(
            context,
            signatureVerification.user!!,
            pushMessage.id!!
        )

        // NOTE - systemNotificationId is an internal ID used on the device only.
        // It is NOT the same as the notification ID used in communication with the server.
        val systemNotificationId: Int =
            activeStatusBarNotification?.id ?: calculateCRC32(System.currentTimeMillis().toString()).toInt()

        if (TYPE_CHAT == pushMessage.type || TYPE_REMINDER == pushMessage.type) {
            notificationBuilder.setOnlyAlertOnce(false)
            if (pushMessage.notificationUser != null) {
                if (imagePreviewUrl != null) {
                    styleImageNotification(notificationBuilder)
                } else {
                    styleChatNotification(notificationBuilder, activeStatusBarNotification)
                }
                addReplyAction(notificationBuilder, systemNotificationId)
                addMarkAsReadAction(notificationBuilder, systemNotificationId)
            }
        }

        if (TYPE_RECORDING == pushMessage.type && ncNotification != null) {
            addDismissRecordingAvailableAction(notificationBuilder, systemNotificationId, ncNotification)
            addShareRecordingToChatAction(notificationBuilder, systemNotificationId, ncNotification)
        }
        sendNotification(systemNotificationId, notificationBuilder.build())
    }

    private fun createNotificationBuilder(
        category: String,
        contentTitle: CharSequence?,
        contentText: CharSequence?,
        baseUrl: String?,
        pendingIntent: PendingIntent?,
        autoCancelOnClick: Boolean
    ): NotificationCompat.Builder {
        val count = appPreferences.getNotificationCount()
        Log.e("Ray", "createNotificationBuilder count = $count")
        val notificationBuilder = NotificationCompat.Builder(context!!, "1")
            .setNumber(count)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(category)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(contentTitle)
            .setContentText(contentText)
            .setSubText(baseUrl)
            .setWhen(pushMessage.timestamp)
            .setShowWhen(true)
            .setContentIntent(pendingIntent)
            .setAutoCancel(autoCancelOnClick)
            .setColor(context!!.resources.getColor(R.color.colorPrimary, null))

        val notificationInfoBundle = Bundle()
        notificationInfoBundle.putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
        // could be an ID or a TOKEN
        notificationInfoBundle.putString(KEY_ROOM_TOKEN, pushMessage.id)
        notificationInfoBundle.putLong(KEY_NOTIFICATION_ID, pushMessage.notificationId!!)

        if (pushMessage.type == TYPE_RECORDING) {
            notificationInfoBundle.putBoolean(KEY_NOTIFICATION_RESTRICT_DELETION, true)
        }

        notificationBuilder.setExtras(notificationInfoBundle)

        when (pushMessage.type) {
            TYPE_CHAT,
            TYPE_ROOM,
            TYPE_RECORDING,
            TYPE_REMINDER,
            TYPE_ADMIN_NOTIFICATIONS,
            TYPE_REMOTE_TALK_SHARE -> {
                notificationBuilder.setChannelId(
                    NotificationUtils.NotificationChannels.NOTIFICATION_CHANNEL_MESSAGES_V4.name
                )
            }
        }

        notificationBuilder.setContentIntent(pendingIntent)
        val groupName = signatureVerification.user!!.id.toString() + "@" + pushMessage.id
        notificationBuilder.setGroup(calculateCRC32(groupName).toString())
        return notificationBuilder
    }

    private fun getLargeIcon(): Bitmap {
        val largeIcon: Bitmap
        if (pushMessage.type == TYPE_RECORDING) {
            largeIcon = ContextCompat.getDrawable(context!!, R.drawable.ic_baseline_videocam_24)?.toBitmap()!!
        } else {
            when (conversationType) {
                "one2one" -> {
                    pushMessage.subject = ""
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_baseline_person_black_24)?.toBitmap()!!
                }

                "group" ->
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_people_group_black_24px)?.toBitmap()!!

                "public" ->
                    largeIcon =
                        ContextCompat.getDrawable(context!!, R.drawable.ic_link_black_24px)?.toBitmap()!!

                else -> // assuming one2one
                    largeIcon = if (TYPE_CHAT == pushMessage.type || TYPE_ROOM == pushMessage.type) {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_comment)?.toBitmap()!!
                    } else if (TYPE_REMINDER == pushMessage.type) {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_timer_black_24dp)?.toBitmap()!!
                    } else {
                        ContextCompat.getDrawable(context!!, R.drawable.ic_call_black_24dp)?.toBitmap()!!
                    }
            }
        }
        return largeIcon
    }

    private fun calculateCRC32(s: String): Long {
        val crc32 = CRC32()
        crc32.update(s.toByteArray())
        return crc32.value
    }

    private fun styleImageNotification(notificationBuilder: NotificationCompat.Builder) {
        val bitmap = loadImageBitmapSync(imagePreviewUrl!!)
        if (bitmap != null) {
            notificationBuilder
                .setLargeIcon(bitmap)
                .setStyle(
                    NotificationCompat.BigPictureStyle()
                        .bigPicture(bitmap)
                        .bigLargeIcon(null as Bitmap?)
                )
        }
    }

    private fun loadImageBitmapSync(imageUrl: String): Bitmap? {
        var bitmap: Bitmap? = null
        val request = ImageRequest.Builder(context!!)
            .data(imageUrl)
            .allowHardware(false)
            .addHeader("Authorization", credentials)
            .target(
                onSuccess = { result -> bitmap = (result as BitmapDrawable).bitmap },
                onError = { Log.w(TAG, "Failed to load notification image: $imageUrl") }
            )
            .build()
        context!!.imageLoader.executeBlocking(request)
        return bitmap
    }

    private fun styleChatNotification(
        notificationBuilder: NotificationCompat.Builder,
        activeStatusBarNotification: StatusBarNotification?
    ) {
        val notificationUser = pushMessage.notificationUser ?: return

        val userType = notificationUser.type
        var style: NotificationCompat.MessagingStyle? = null
        if (activeStatusBarNotification != null) {
            style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(
                activeStatusBarNotification.notification
            )
        }
        val person = Person.Builder()
            .setKey(signatureVerification.user!!.id.toString() + "@" + notificationUser.id)
            .setName(EmojiCompat.get().process(notificationUser.name!!))
            .setBot("bot" == userType)

        if ("user" == userType || "guest" == userType) {
            val baseUrl = signatureVerification.user!!.baseUrl
            val avatarUrl = if ("user" == userType) {
                ApiUtils.getUrlForAvatar(
                    baseUrl!!,
                    notificationUser.id,
                    false
                )
            } else {
                ApiUtils.getUrlForGuestAvatar(baseUrl!!, notificationUser.name, false)
            }
            val avatarIcon = loadAvatarSync(avatarUrl, context!!)
                ?: IconCompat.createWithResource(context!!, R.mipmap.ic_launcher)
            person.setIcon(avatarIcon)
        }
        notificationBuilder.setStyle(getStyle(person.build(), style))
    }

    private fun buildIntentForAction(cls: Class<*>, systemNotificationId: Int, messageId: Int): PendingIntent {
        val actualIntent = Intent(context, cls)

        // NOTE - systemNotificationId is an internal ID used on the device only.
        // It is NOT the same as the notification ID used in communication with the server.
        actualIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        actualIntent.putExtra(KEY_INTERNAL_USER_ID, signatureVerification.user?.id)
        actualIntent.putExtra(KEY_ROOM_TOKEN, pushMessage.id)
        actualIntent.putExtra(KEY_MESSAGE_ID, messageId)

        val intentFlag: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(context, systemNotificationId, actualIntent, intentFlag)
    }

    private fun addMarkAsReadAction(notificationBuilder: NotificationCompat.Builder, systemNotificationId: Int) {
        if (pushMessage.objectId != null) {
            val messageId: Int = try {
                parseMessageId(pushMessage.objectId!!)
            } catch (nfe: NumberFormatException) {
                Log.e(TAG, "Failed to parse messageId from objectId, skip adding mark-as-read action.", nfe)
                return
            }

            val pendingIntent = buildIntentForAction(
                MarkAsReadReceiver::class.java,
                systemNotificationId,
                messageId
            )
            val markAsReadAction = NotificationCompat.Action.Builder(
                R.drawable.ic_mark_chat_read_24px,
                context!!.resources.getString(R.string.nc_mark_as_read),
                pendingIntent
            )
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                .setShowsUserInterface(false)
                .build()
            notificationBuilder.addAction(markAsReadAction)
        }
    }

    private fun addReplyAction(notificationBuilder: NotificationCompat.Builder, systemNotificationId: Int) {
        val replyLabel = context!!.resources.getString(R.string.nc_reply)
        val remoteInput = RemoteInput.Builder(NotificationUtils.KEY_DIRECT_REPLY)
            .setLabel(replyLabel)
            .build()

        val replyPendingIntent = buildIntentForAction(
            DirectReplyReceiver::class.java,
            systemNotificationId,
            0
        )
        val replyAction = NotificationCompat.Action.Builder(R.drawable.ic_reply, replyLabel, replyPendingIntent)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .addRemoteInput(remoteInput)
            .build()
        notificationBuilder.addAction(replyAction)
    }

    private fun addDismissRecordingAvailableAction(
        notificationBuilder: NotificationCompat.Builder,
        systemNotificationId: Int,
        ncNotification: com.nextcloud.talk.models.json.notifications.Notification
    ) {
        var dismissLabel = ""
        var dismissRecordingUrl = ""

        for (action in ncNotification.actions!!) {
            if (!action.primary) {
                dismissLabel = action.label.orEmpty()
                dismissRecordingUrl = action.link.orEmpty()
            }
        }

        val dismissIntent = Intent(context, DismissRecordingAvailableReceiver::class.java)
        dismissIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        dismissIntent.putExtra(KEY_DISMISS_RECORDING_URL, dismissRecordingUrl)

        val intentFlag: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(context, systemNotificationId, dismissIntent, intentFlag)

        val dismissAction = NotificationCompat.Action.Builder(R.drawable.ic_delete, dismissLabel, dismissPendingIntent)
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        notificationBuilder.addAction(dismissAction)
    }

    private fun addShareRecordingToChatAction(
        notificationBuilder: NotificationCompat.Builder,
        systemNotificationId: Int,
        ncNotification: com.nextcloud.talk.models.json.notifications.Notification
    ) {
        var shareToChatLabel = ""
        var shareToChatUrl = ""

        for (action in ncNotification.actions!!) {
            if (action.primary) {
                shareToChatLabel = action.label.orEmpty()
                shareToChatUrl = action.link.orEmpty()
            }
        }

        val shareRecordingIntent = Intent(context, ShareRecordingToChatReceiver::class.java)
        shareRecordingIntent.putExtra(KEY_SYSTEM_NOTIFICATION_ID, systemNotificationId)
        shareRecordingIntent.putExtra(KEY_SHARE_RECORDING_TO_CHAT_URL, shareToChatUrl)
        shareRecordingIntent.putExtra(KEY_ROOM_TOKEN, pushMessage.id)

        val intentFlag: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val shareRecordingPendingIntent = PendingIntent.getBroadcast(
            context,
            systemNotificationId,
            shareRecordingIntent,
            intentFlag
        )

        val shareRecordingAction = NotificationCompat.Action.Builder(
            R.drawable.ic_delete,
            shareToChatLabel,
            shareRecordingPendingIntent
        )
            .setShowsUserInterface(false)
            .setAllowGeneratedReplies(true)
            .build()
        notificationBuilder.addAction(shareRecordingAction)
    }

    private fun getStyle(person: Person, style: NotificationCompat.MessagingStyle?): NotificationCompat.MessagingStyle {
        val newStyle = NotificationCompat.MessagingStyle(person)
        newStyle.conversationTitle = pushMessage.subject
        newStyle.isGroupConversation = "one2one" != conversationType
        style?.messages?.forEach(
            Consumer { message: NotificationCompat.MessagingStyle.Message ->
                newStyle.addMessage(
                    NotificationCompat.MessagingStyle.Message(
                        message.text,
                        message.timestamp,
                        message.person
                    )
                )
            }
        )
        newStyle.addMessage(pushMessage.text, pushMessage.timestamp, person)
        return newStyle
    }

    @Throws(NumberFormatException::class)
    private fun parseMessageId(objectId: String): Int {
        val objectIdParts = objectId.split("/".toRegex()).toTypedArray()
        return if (objectIdParts.size < 2) {
            throw NumberFormatException("Invalid objectId, doesn't contain at least one '/'")
        } else {
            objectIdParts[1].toInt()
        }
    }

    private fun parseThreadId(objectId: String?): Long? = objectId?.split("/")?.getOrNull(2)?.toLongOrNull()

    private fun sendNotification(notificationId: Int, notification: Notification) {
        Log.d(TAG, "show notification with id $notificationId")
        if (ActivityCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // here to request the missing permissions, and then overriding
            //   public void onRequestPermissionsResult(int requestCode, String[] permissions,
            //                                          int[] grantResults)
            // to handle the case where the user grants the permission. See the documentation
            // for ActivityCompat#requestPermissions for more details.
            return
        }
        notificationManager.notify(notificationId, notification)

        return
    }

    private fun removeNotification(notificationId: Int) {
        Log.d(TAG, "removed notification with id $notificationId")
        notificationManager.cancel(notificationId)
    }

    /**
     * 未接来电通知：无条件展示（对齐 iOS），不再要求“来电通知仍可见”。
     * conversation 为空（getRoom 失败兜底）时用 push subject/roomToken 构造标题。
     */
    fun showMissedCallNotification(conversation: ConversationModel?) {
        val notificationBuilder = NotificationCompat.Builder(
            context!!,
            NotificationUtils.NotificationChannels
                .NOTIFICATION_CHANNEL_MESSAGES_V4.name
        )

        val intent = createMainActivityIntent()
        val displayName = conversation?.displayName?.takeIf { it.isNotBlank() }
            ?: pushMessage.subject?.takeIf { it.isNotBlank() }
            ?: pushMessage.id.orEmpty()

        val notification: Notification = notificationBuilder
            .setContentTitle(
                String.format(
                    context!!.resources.getString(R.string.nc_missed_call),
                    displayName
                )
            )
            .setSmallIcon(R.drawable.ic_baseline_phone_missed_24)
            /**
             * 无法被用户手动滑动清除‌
             * ‌不会被“清除所有通知”操作移除‌
             * ‌通常用于表示正在进行的后台任务‌，如音乐播放、文件下载、导航或通话等
             */
            .setOngoing(true)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(createUniquePendingIntent(intent))
            .build()

        val notificationId: Int = SystemClock.uptimeMillis().toInt()
        if (ActivityCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // here to request the missing permissions, and then overriding
            //   public void onRequestPermissionsResult(int requestCode, String[] permissions,
            //                                          int[] grantResults)
            // to handle the case where the user grants the permission. See the documentation
            // for ActivityCompat#requestPermissions for more details.
            return
        }
        notificationManager.notify(notificationId, notification)
        Log.d("RAYCALL", "'you missed a call' notification was created")
    }

    private fun createMainActivityIntent(): Intent {
        val intent = Intent(context, MainActivity::class.java)
        intent.flags = getIntentFlags()
        val bundle = Bundle()
        bundle.putString(KEY_ROOM_TOKEN, pushMessage.id)
        bundle.putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
        bundle.putBoolean(KEY_OPENED_VIA_NOTIFICATION, true)
        intent.putExtras(bundle)
        return intent
    }

    private fun createUniquePendingIntent(intent: Intent): PendingIntent? {
        // Use unique request code to make sure that a new PendingIntent gets created for each notification
        // See https://github.com/nextcloud/talk-android/issues/2111
        val requestCode = System.currentTimeMillis().toInt()
        val intentFlag: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(context, requestCode, intent, intentFlag)
    }

    private fun getIntentFlags(): Int = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP

    /**
     * 通过 EventBus 通知会话列表页刷新
     */
    private fun notifyConversationListRefresh(user: User) {
        try {
            val event = ConversationListRefreshEvent(userId = user.id!!)
            EventBus.getDefault().post(event)

            Log.d(TAG, "Posted ConversationListRefreshEvent for user: ${user.id}")
        } catch (e: Exception) {
            Log.e(TAG, "Error posting ConversationListRefreshEvent", e)
        }
    }

    @Suppress("TooGenericExceptionCaught", "LongMethod")
    private fun syncLatestMessagesToDb() {
        val user = signatureVerification.user ?: run {
            Log.w(TAG, "syncLatestMessagesToDb: user is null, skip")
            return
        }
        val roomToken = pushMessage.id ?: run {
            Log.w(TAG, "syncLatestMessagesToDb: roomToken is null, skip")
            return
        }

        try {
            // Step 1: 获取 Conversation 信息 (token, accountId, capabilities)
            val conversation = chatNetworkDataSource?.getRoom(user, roomToken)
                ?.blockingFirst()
                ?: run {
                    Log.w(TAG, "syncLatestMessagesToDb: getRoom returned null")
                    return
                }

            val internalConversationId = "${user.id}@$roomToken"

            // Step 2: 获取本地最新消息 ID
            val db = TalkDatabase.getInstance(applicationContext)
            val newestMessageIdFromDb = runBlocking {
                db.chatBlocksDao().getNewestMessageIdFromChatBlocks(internalConversationId, null)
            }
            Log.d(TAG, "syncLatestMessagesToDb: newestMessageIdFromDb=$newestMessageIdFromDb for $internalConversationId")

            // Step 3: 获取 Chat API 版本 (chat endpoint 用 v1，不是 conversation v4)
            val spreedCapabilities = chatNetworkDataSource?.getCapabilities(user, roomToken)
                ?.blockingFirst()
                ?: run {
                    Log.w(TAG, "syncLatestMessagesToDb: capabilities unavailable, skip background sync")
                    return
                }
            if (!canSafelySyncChatMessagesInBackground(spreedCapabilities.features)) {
                Log.w(
                    TAG,
                    "syncLatestMessagesToDb: chat-keep-notifications is unavailable, skip background sync"
                )
                return
            }
            val chatApiVersion = try {
                ApiUtils.getChatApiVersion(spreedCapabilities, intArrayOf(ApiUtils.API_V1))
            } catch (e: Exception) {
                Log.w(TAG, "syncLatestMessagesToDb: getChatApiVersion failed, fallback to 1", e)
                ApiUtils.API_V1
            }

            /**
             * Step 4: 构建请求参数 - 使用 lookIntoFuture=1, timeout=0 获取最新消息（非长轮询）
             * setReadMarker=0 保留聊天未读状态，markNotificationsAsRead=0 保留桌面端依赖的服务端通知。
             */
            val fieldMap = buildBackgroundChatSyncRequestParameters(newestMessageIdFromDb)

            val credentialsForSync = ApiUtils.getCredentials(user.username, user.token)
            val urlForChatting = ApiUtils.getUrlForChat(chatApiVersion, user.baseUrl, roomToken)

            // Step 5: 拉取消息
            val response = chatNetworkDataSource?.pullChatMessages(credentialsForSync!!, urlForChatting, fieldMap)
                ?.blockingFirst()

            if (response == null || !response.isSuccessful || response.code() != 200) {
                Log.d(
                    TAG,
                    "syncLatestMessagesToDb: pullChatMessages returned no data or error, code=${response?.code()}"
                )
                return
            }

            val chatOverall = response.body() as? ChatOverall
            val messagesJson = chatOverall?.ocs?.data

            if (messagesJson.isNullOrEmpty()) {
                Log.d(TAG, "syncLatestMessagesToDb: no new messages from server")
                return
            }

            Log.d(TAG, "syncLatestMessagesToDb: received ${messagesJson.size} messages")
            // appPreferences.setSyncLatestMessage(System.currentTimeMillis())

            // Step 5: JSON -> Entity 并写入 DB
            val messageEntities = messagesJson.map { it.asEntity(user.id!!) }
            runBlocking {
                db.chatMessagesDao().upsertChatMessages(messageEntities)
            }

            // Step 6: 创建/更新 ChatBlock
            val oldestIdFromSync = messageEntities.minByOrNull { it.id }!!.id
            val newestIdFromSync = messageEntities.maxByOrNull { it.id }!!.id

            var oldestForBlock = oldestIdFromSync
            var newestForBlock = newestIdFromSync

            // 如果本地已有 block，合并范围
            if (newestMessageIdFromDb > 0) {
                // lookIntoFuture 模式，新消息在已知消息之后，oldest 取自已有 block 的 oldest
                oldestForBlock = newestMessageIdFromDb
            }

            val newChatBlock = ChatBlockEntity(
                internalConversationId = internalConversationId,
                accountId = conversation.accountId,
                token = roomToken,
                threadId = null,
                oldestMessageId = oldestForBlock,
                newestMessageId = newestForBlock,
                hasHistory = true
            )
            runBlocking {
                db.chatBlocksDao().upsertChatBlock(newChatBlock)
            }

            // Step 7: 合并相邻的 ChatBlocks
            updateBlocksIfNeeded(db.chatBlocksDao(), internalConversationId, newChatBlock)

            Log.d(TAG, "syncLatestMessagesToDb: completed successfully for $roomToken")
        } catch (e: Exception) {
            Log.e(TAG, "syncLatestMessagesToDb: error", e)
        }
    }

    private fun updateBlocksIfNeeded(chatBlocksDao: ChatBlocksDao, internalConversationId: String, chatBlock: ChatBlockEntity) {
        try {
            val connectedBlocks = runBlocking {
                chatBlocksDao.getConnectedChatBlocks(
                    internalConversationId = internalConversationId,
                    threadId = chatBlock.threadId,
                    oldestMessageId = chatBlock.oldestMessageId,
                    newestMessageId = chatBlock.newestMessageId
                ).first()
            }

            when {
                connectedBlocks.size <= 1 -> {
                    Log.d(TAG, "updateBlocksIfNeeded: single or no connected block, nothing to merge")
                }
                else -> {
                    val mergedOldest = connectedBlocks.minByOrNull { it.oldestMessageId }!!.oldestMessageId
                    val mergedNewest = connectedBlocks.maxByOrNull { it.newestMessageId }!!.newestMessageId
                    val hasHistory = connectedBlocks.any { it.hasHistory }

                    runBlocking {
                        chatBlocksDao.deleteChatBlocks(connectedBlocks)
                        chatBlocksDao.upsertChatBlock(
                            ChatBlockEntity(
                                internalConversationId = internalConversationId,
                                accountId = chatBlock.accountId,
                                token = chatBlock.token,
                                threadId = chatBlock.threadId,
                                oldestMessageId = mergedOldest,
                                newestMessageId = mergedNewest,
                                hasHistory = hasHistory
                            )
                        )
                    }
                    Log.d(TAG, "updateBlocksIfNeeded: merged ${connectedBlocks.size} blocks into one [$mergedOldest..$mergedNewest]")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "updateBlocksIfNeeded: error", e)
        }
    }

    companion object {
        val TAG = NotificationWorker::class.simpleName
        private const val TYPE_CHAT = "chat"
        private const val TYPE_ROOM = "room"
        private const val TYPE_CALL = "call"
        private const val TYPE_RECORDING = "recording"
        private const val TYPE_REMOTE_TALK_SHARE = "remote_talk_share"
        private const val TYPE_REMINDER = "reminder"
        private const val TYPE_ADMIN_NOTIFICATIONS = "admin_notifications"
        private const val SPREED_APP = "spreed"
        private const val ADMIN_NOTIFICATION_TALK = "admin_notification_talk"
        private const val CALL_RINGING_POLL_INTERVAL_MS: Long = 5_000
        private const val CALL_RINGING_TIMEOUT_MS: Long = 45_000
        private const val CALL_NOTIFICATION_MAX_NOT_FOUND = 3
        private const val CALL_GET_ROOM_TIMEOUT_SEC: Long = 10
        // 前台保活通知专用固定 id，与来电横幅的 timestamp id 严格分离
        private const val CALL_RINGING_FOREGROUND_NOTIFICATION_ID = -0x2612221C
        private const val LINEBREAK: String = "\n"
    }
}
