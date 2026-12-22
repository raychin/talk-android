# iOS 发起视频通话后 iOS 离开通话、Android 端无响应 — 修复计划

> 状态：待评审 / 未实施
> 场景：iOS 发起视频通话 → Android 收到来电 → **iOS 离开（挂断）通话** → Android 无任何反应
> 参考实现：`nctalk-ios`（PushKit + CallKit + 状态轮询）；分析对象：`talk-android`

---

## 一、预期行为（对齐 iOS）

| 时机 | iOS 行为 |
|------|----------|
| 收到 VoIP push `type=call` | 立即 `reportIncomingCall`（不依赖网络），随后异步补房间信息 |
| 来电响铃期间 | 每 5s 调 `call-notification-state-api`（`GET /ocs/v2.php/apps/spreed/api/v4/call/{token}/notification-state`） |
| 200 stillCurrent | 保持响铃、继续轮询 |
| **201 missedCall** | **无条件弹未接来电本地通知 + 结束来电界面** |
| 403/404 | 连续 3 次才结束（`CallResiliencePolicy.maxConsecutiveNotFound = 3`） |
| 无状态 API | 退化 `getPeersForCall`：peers 为空 → 未接来电 + 结束；peers 含自己 → 其他设备已接听，结束响铃 |
| 最长响铃 | 45s（`kCallKitManagerMaxRingingTimeSeconds`）→ 未接来电 + 结束 |
| 聊天内 | `call_started` → `room.hasCall=true`；`call_ended/call_ended_everyone/call_missed/call_tried` → `false` |

---

## 二、Android 现状与根因（按优先级）

| # | 根因 | 代码位置 |
|---|------|----------|
| 1 | `handleCallPushMessage()` 异步 `subscribe(getRoom)`，`doWork()` 立即 `Result.success()`；进程被回收后，后续来电通知与 `checkIfCallIsActive` 轮询（每 5s×12 次）不再运行 → iOS 离开后无任何响应 | `NotificationWorker.kt` L199、L227-336 |
| 2 | 未使用服务器 `call-notification-state-api` capability 与 `/call/{token}/notification-state`，仅用 `getPeersForCall`；无 200/201/403/404 语义与“连续 3 次 404 才结束”的容错；`onError` 首次失败即 `showMissedCallNotification + removeNotification` | `NotificationWorker.kt` L1008-1084；`CapabilitiesUtil.kt` L15-68 缺 `call-notification-state-api`；`NcApi.java` 无状态接口 |
| 3 | 未接来电通知只在“当前来电通知仍可见”时才创建；而 `CallNotificationActivity.onStop()` 会取消来电通知 → 用户切后台/划掉后，iOS 离开不会产生未接来电提示（iOS 无条件展示） | `NotificationWorker.kt` L1086-1136；`CallNotificationActivity.kt` L292-299 |
| 4 | 来电通知未 `setExtras(...)`（无 `KEY_INTERNAL_USER_ID` / `KEY_ROOM_TOKEN` / `KEY_NOTIFICATION_ID`）→ `NotificationUtils.cancelNotification`（delete 推送）、`cancelExistingNotificationsForRoom`（聊天系统消息联动）、`findNotificationForRoom` 均无法取消响铃通知 | `NotificationWorker.kt` L288-305 vs 聊天通知 L679-689；`NotificationUtils.kt` L212-241 |
| 5 | 聊天内 `processMostRecentMessage` 未处理 `CALL_LEFT` / `CALL_JOINED`，而 `processCallStartedMessages` 已把 `CALL_LEFT` 纳入候选；iOS 离开后最近系统消息为 `call_left` 时 banner 不会收起 | `ChatActivity.kt` L3520-3544、L5476-5495 |
| 6 | 已接听后 1:1 对方离开的自动挂断仅依赖信令 `CallParticipantList` 的 `left` 事件，无轮询兜底；信令断连/丢包则停在通话界面 | `CallActivity.kt` L2297-2312 |
| 7 | `CallNotificationActivity.setupNotificationCanceledRoutine` 在通知不可见且 `!isResumed` 时 `notificationHandler.post(this)` 立即重投递，主线程忙等 | `CallNotificationActivity.kt` L184-197 |
| 8 | 服务端在对方离开且无人通话时由 `CallEndedEvent` 生成 `call_missed`（1:1）/`call_ended`（群），但 Android 从这些聊天系统消息到“取消响铃通知”无联动 | server `Activity/Listener.php` L77-99；`ChatActivity.kt` L5476-5495 |

---

## 三、详细修改文件清单

| # | 文件 | 修改内容 |
|---|------|----------|
| 1 | `app/src/main/java/com/nextcloud/talk/utils/CapabilitiesUtil.kt` | `SpreedFeatures` 增加 `CALL_NOTIFICATION_STATE("call-notification-state-api")`；新增 `hasCallNotificationStateApi(spreedCapabilities)` |
| 2 | `app/src/main/java/com/nextcloud/talk/api/NcApi.java` | 新增 `getCallNotificationState(auth, url)`（`@GET`，`Observable<Response<ResponseBody>>`） |
| 3 | `app/src/main/java/com/nextcloud/talk/jobs/NotificationWorker.kt` | ① `handleCallPushMessage()` 在 Worker 内同步取房间（带超时；失败用推送 `subject` 兜底）；② 来电状态轮询对齐 iOS（5s/45s、状态 API 优先、连续 3 次 404 容错、`getPeersForCall` 退化）；③ `showMissedCallNotification` 去掉“来电通知可见”门槛、始终展示未接来电；④ 来电通知 `setExtras` 补 `KEY_INTERNAL_USER_ID`/`KEY_ROOM_TOKEN`/`KEY_NOTIFICATION_ID`；⑤ `setUserAsActive` 等阻塞 DB 调用移出主线程；⑥ 轮询放入 `CoroutineWorker` 生命周期内（或独立 Worker）保证进程存活 |
| 4 | `app/src/main/java/com/nextcloud/talk/utils/NotificationUtils.kt` | 新增 `ensureNotificationChannels(context, appPreferences)`（幂等，推送冷启动可调）；新增 `cancelCallNotificationForRoom(context, user, roomToken)` |
| 5 | `app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt` | `processMostRecentMessage` 处理 `CALL_LEFT`/`CALL_JOINED`；收到 `CALL_ENDED/CALL_MISSED/CALL_ENDED_EVERYONE` 时调用 `cancelCallNotificationForRoom(...)` |
| 6 | `app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt` | 增加兜底：通话中每 5s 检查（或收到聊天 `call_ended` 消息）房间 `hasCall=false` 或对方已离开 → `hangup(true,false)`；1:1 自动挂断同时处理 `updated` 中 `inCall==DISCONNECTED` 的参与者 |
| 7 | `app/src/main/java/com/nextcloud/talk/callnotification/CallNotificationActivity.kt` | 修复 `setupNotificationCanceledRoutine` 忙等（用 `postDelayed`）；`onStop` 不再无条件取消通知；对 `userBeingCalled!!`、`capabilities!!`、`conversationName!!` 空安全 |
| 8 | `app/src/main/java/com/nextcloud/talk/jpush/CJPushMessageReceiver.kt` | 增加 `type=call` / `delete` 推送日志，确认 custom/notification 两条路径都进入 `NotificationWorker` |
| 9 | `app/src/main/AndroidManifest.xml` | 检查 `USE_FULL_SCREEN_INTENT`、`CallNotificationActivity` 的 `showOnLockScreen`/`singleTask`；Android 14+ 全屏权限引导入口（设置/诊断页跳转 `Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT`） |

---

## 四、关键代码方案

### 4.1 通知状态接口（文件 2）

```java
@GET
Observable<Response<ResponseBody>> getCallNotificationState(
        @Header("Authorization") String authorization,
        @Url String url);
```

URL：`ApiUtils.getUrlForCall(apiVersion, baseUrl, roomToken) + "/notification-state"`。

### 4.2 来电状态轮询（文件 3，对齐 iOS）

```kotlin
private fun startCallStatePolling(conversation: ConversationModel, roomToken: String, user: User) {
    val scope = CoroutineScope(Dispatchers.IO)
    var notFoundCount = 0
    val start = SystemClock.elapsedRealtime()

    scope.launch {
        while (SystemClock.elapsedRealtime() - start < 45_000) {
            delay(5_000)
            if (!NotificationUtils.isNotificationVisible(context, pushMessage.timestamp.toInt())) break

            try {
                if (CapabilitiesUtil.hasSpreedFeatureCapability(
                        user.capabilities?.spreedCapability, SpreedFeatures.CALL_NOTIFICATION_STATE)) {
                    val response = ncApi.getCallNotificationState(
                        credentials,
                        ApiUtils.getUrlForCall(apiVersion, user.baseUrl, roomToken) + "/notification-state"
                    ).blockingFirst()
                    when (response.code()) {
                        200 -> notFoundCount = 0                       // still current
                        201 -> { endWithMissedCall(conversation); break } // missed call
                        403, 404 -> if (++notFoundCount >= 3) { endWithMissedCall(conversation); break }
                    }
                } else {
                    val peers = ncApi.getPeersForCall(
                        credentials, ApiUtils.getUrlForCall(apiVersion, user.baseUrl, roomToken)
                    ).blockingFirst().ocs?.data.orEmpty()
                    if (peers.isEmpty()) { endWithMissedCall(conversation); break }
                    if (peers.any { it.actorId == user.userId && it.actorType == Participant.ActorType.USERS }) {
                        removeNotification(pushMessage.timestamp.toInt()); break
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "call state poll failed", e)   // 不因瞬时失败结束响铃
            }
        }
    }
}

private fun endWithMissedCall(conversation: ConversationModel) {
    showMissedCallNotification(conversation)   // 无条件展示
    removeNotification(pushMessage.timestamp.toInt())
}
```

### 4.3 未接来电通知无条件化 + 通知 extras（文件 3）

```kotlin
// showMissedCallNotification: 去掉 if (isOngoingCallNotificationVisible) 限制
// 来电通知构建处补 extras：
val extras = Bundle().apply {
    putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
    putString(KEY_ROOM_TOKEN, pushMessage.id)
    putLong(KEY_NOTIFICATION_ID, pushMessage.notificationId ?: -1L)
}
notificationBuilder.setExtras(extras)
```

### 4.4 聊天系统消息联动（文件 5）

```kotlin
ChatMessage.SystemMessageType.CALL_ENDED,
ChatMessage.SystemMessageType.CALL_MISSED,
ChatMessage.SystemMessageType.CALL_TRIED,
ChatMessage.SystemMessageType.CALL_ENDED_EVERYONE,
ChatMessage.SystemMessageType.CALL_LEFT -> {
    callStarted = recent.systemMessageType == ChatMessage.SystemMessageType.CALL_LEFT && /* 仍有其他参与者 */ ...
    messageInputViewModel.showCallStartedIndicator(recent, callStarted)
    if (recent.systemMessageType != ChatMessage.SystemMessageType.CALL_LEFT) {
        NotificationUtils.cancelCallNotificationForRoom(this, conversationUser!!, roomToken)
    }
}
```

> `CALL_JOINED`：保持 `callStarted = true`（若已有通话进行）。
> `CALL_LEFT`：仅在“没有其他参与者仍在通话”时 `callStarted=false` 收起 banner。

---

## 五、验证清单

| # | 场景 | 预期 |
|---|------|------|
| 1 | iOS 发起视频通话 → iOS 挂断（Android 未接） | Android 5s 内停止响铃、弹“未接来电”，来电界面关闭（无论来电通知是否被划掉） |
| 2 | 来电通知被用户划掉后再 iOS 挂断 | 仍出现未接来电通知 |
| 3 | Android 接听后 iOS 挂断（1:1） | Android 自动退出通话界面 |
| 4 | 群通话 iOS 离开但其他人仍在 | Android 不结束，banner 保持；最后一人离开后收起并提示 |
| 5 | 弱网 / 瞬时 404 | 不误判；连续 3 次 404 或 45s 超时才结束响铃 |
| 6 | 服务端 delete 推送 | 能取消响铃通知（extras 生效） |
| 7 | 回归 | 普通聊天通知、聊天来电 banner、来电接听、屏幕分享不受影响 |

---

## 六、实施顺序建议

```
1) CapabilitiesUtil + NcApi（接口/capability）
2) NotificationWorker（同步取房间 + 状态轮询 + 未接来电/通知 extras）
3) NotificationUtils（渠道保证 + 房间级取消）
4) ChatActivity（CALL_LEFT/CALL_JOINED + 系统消息联动取消响铃）
5) CallActivity（通话中兜底结束）
6) CallNotificationActivity（忙等修复 + 空安全）
7) 编译 + 按验证清单回归
```
