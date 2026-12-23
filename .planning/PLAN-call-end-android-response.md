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
| 1 | `app/src/main/java/com/nextcloud/talk/utils/CapabilitiesUtil.kt` | `SpreedFeatures` 仅增加枚举值 `CALL_NOTIFICATION_STATE("call-notification-state-api")`；**不新增专用函数**，统一使用已有 `hasSpreedFeatureCapability(..., SpreedFeatures.CALL_NOTIFICATION_STATE)`（与 `CallNotificationActivity` L156 一致） |
| 2 | `app/src/main/java/com/nextcloud/talk/api/NcApi.java` | 新增 `getCallNotificationState(auth, url)`（`@GET`，`Observable<Response<ResponseBody>>`） |
| 3 | `app/src/main/java/com/nextcloud/talk/jobs/NotificationWorker.kt`（新增 `CallNotificationWorker` / `CallRingingStateMachine` 或同文件内实现） | ① `handleCallPushMessage()` 在 Worker 内同步取房间（带超时；失败用推送 `subject` 兜底最小通知）；② **删除旧 `checkIfCallIsActive`（L1008-1084）及 `prepareCallNotificationScreen` L311 调用**，用统一状态机替换（5s/45s、状态 API 优先、201/连续3次403/404 语义、`getPeersForCall` 退化、结束动作幂等）；③ 轮询放入 **CoroutineWorker 的 `doWork()` + `setForeground`（dataSync FGS）** 生命周期内，不能裸 `CoroutineScope`；Android 12+ `ForegroundServiceStartNotAllowedException`/`SecurityException` 降级为 `CallNotificationActivity` 接管；期间 `PARTIAL_WAKE_LOCK` 并在 finally 释放；④ `showMissedCallNotification` 去掉“来电通知可见”门槛、无条件展示；无 `ConversationModel` 时用 push subject/roomToken 最小通知兜底；⑤ 来电通知 `setExtras` 补 `KEY_INTERNAL_USER_ID`/`KEY_ROOM_TOKEN`/`KEY_NOTIFICATION_ID`（服务端 nid；系统通知 id 仍用 timestamp）；⑥ `setUserAsActive` 等阻塞 DB 调用移出主线程；⑦ 明确“通知消失=取消轮询”的语义，防止与 `CallNotificationActivity.onStop` 取消通知冲突 |
| 4 | `app/src/main/java/com/nextcloud/talk/utils/NotificationUtils.kt` | 新增 `ensureNotificationChannels(context, appPreferences)`（幂等，推送冷启动可调）；新增 `cancelCallNotificationForRoom(context, user, roomToken)` |
| 5 | `app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt` | `processMostRecentMessage`：`CALL_STARTED` 显示 banner；`CALL_JOINED`/`CALL_LEFT` **不改变 banner 状态**（对齐 iOS，不猜测是否有其他参与者）；收到 `CALL_ENDED/CALL_MISSED/CALL_TRIED/CALL_ENDED_EVERYONE` 时隐藏 banner 并调用 `cancelCallNotificationForRoom(...)`（`conversationUser` 判空） |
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

### 4.2 来电状态机与响铃存活承载（文件 3，修订后）

**关键设计（解决根因 1：Worker 提前结束导致进程被回收）**

1. **统一状态机**：新增 `CallRingingStateMachine`（可放在 `jobs/CallNotificationWorker.kt` 或独立文件），负责：
   - 输入：`roomToken`、`pushMessage.timestamp`（系统通知 id）、`pushMessage.notificationId`（服务端 nid）、`subject`、`credentials`、`conversation`；
   - 状态：`RINGING → MISSED`（201 / 连续 3 次 404 / 45s 超时） / `ANSWERED`（他端接听或用户接听） / `CANCELLED`；
   - **唯一轮询入口、结束动作幂等**（同一 roomToken/timestamp 不重复弹未接来电、不重复 remove）。
2. **替换旧轮询**：删除 `NotificationWorker.checkIfCallIsActive()`（L1008-1084）及 `prepareCallNotificationScreen()` L311 的调用；不得与 4.2 新状态机并存。
3. **存活承载（禁止裸 `CoroutineScope(Dispatchers.IO)`）**，双保险：
   - ① `CallNotificationWorker : CoroutineWorker`（由 `NotificationWorker` 解密出 `type=call` 后入队；或把 `NotificationWorker` 改为 CoroutineWorker 的来电路径）：在 `doWork()` 内完成 取房间（带超时；失败用 push subject 兜底）→ 发响铃通知 → `setForeground(ForegroundInfo(timestampId, callNotification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))` → 5s 轮询循环直到结束或 45s 上限 → 返回 `Result.success()`；**`doWork()` 不可在响铃期间提前返回**；期间持有 `PARTIAL_WAKE_LOCK`（在 finally 释放，替代现有 L338-363 的 `FULL_WAKE_LOCK` 2 分钟定时释放方案）。
   - ② `CallNotificationActivity`（full-screen intent 启动后为可见前台 Activity）作为第二道保障：`onStart` 启动/接管同一状态机轮询（或监听共享状态，**不重复弹未接来电**）；`onStop` 仅停止观察，**不再自行取消响铃通知**（配合根因 3）。
   - ③ `setForeground` 在 Android 12+ 可能抛 `ForegroundServiceStartNotAllowedException`/`SecurityException`：捕获并记录日志，仍发出来电通知，由 `CallNotificationActivity` 接管轮询作为降级。FGS 类型使用 `dataSync`（Manifest L47 已声明 `FOREGROUND_SERVICE_DATA_SYNC`；Android 14+ 由 WorkManager `ForegroundInfo` 传入类型）。

```kotlin
// 概念示例：在 CallNotificationWorker (CoroutineWorker) 的 doWork() 内运行
override suspend fun doWork(): Result {
    // 1. 解密/取房间（带超时；失败用 push subject 构造最小通知）...
    val callNotification = buildIncomingCallNotification(...) // 系统通知 id = timestamp.toInt()
    // 2. WorkManager 前台化；Android 12+ 捕获异常降级
    try {
        setForeground(
            ForegroundInfo(
                timestampId,
                callNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        )
    } catch (e: Exception) {
        Log.e(TAG, "setForeground failed, fallback to Activity-owned polling", e)
    }
    // 3. 在 doWork() 生命周期内轮询（不要裸 CoroutineScope）
    val stateMachine = CallRingingStateMachine(...)
    stateMachine.runBlocking(timeoutMs = 45_000, intervalMs = 5_000) { ... }
    return Result.success()
}
```

**状态轮询逻辑（对齐 iOS `CallKitManager` + `CallResiliencePolicy`）**：
- 5s 间隔；最长 45s；
- 支持 `CALL_NOTIFICATION_STATE` capability 时调用 `/call/{token}/notification-state`：
  - 200 → 保持；
  - 201 → 未接来电 + 移除响铃通知（结束）；
  - 403/404 → 连续 3 次才未接来电 + 结束（瞬时异常只重试，不结束）；
- 否则/请求异常退化 `getPeersForCall`：空列表 → 未接来电 + 结束；含自己 → 他端已接听 → 移除响铃通知（结束）；失败不立即结束只重试；
- 45s 超时 → 未接来电 + 结束；
- **通知消失语义（修订）**：轮询**不得**以“通知是否可见”作为结束条件（原计划 4.2 的 `if (!isNotificationVisible) break` 与新语义冲突，会重现根因 3）。通知被系统/用户移除不终止轮询；仅当用户显式点击来电界面的“拒绝/挂断”或“接听”，或状态机自然结束（201 / 连续 3 次 404 / 45s 超时）时才结束：显式拒绝 → `CANCELLED`（不弹未接来电）；201/超时/404×3 → `MISSED`；他端接听/本机接听 → `ANSWERED`（移除响铃通知）。`CallNotificationActivity.onStop` 不再无故取消通知，也不停止共享状态机；`onDestroy` 仅在显式拒绝/接听时触发结束；
- 结束动作必须幂等；`showMissedCallNotification` 无 `ConversationModel` 时使用推送 `subject`/roomToken 的最小通知兜底，`CallNotificationActivity` 对缺失字段空安全。

### 4.3 未接来电通知无条件化 + 通知 extras（文件 3，修订后）

> **两类 ID 必须区分，不可混用**（核实 `NotificationUtils.kt` L212-255、`NotificationWorker.kt` L174/L307/L683、`CallNotificationActivity` L259-288）：
> - **系统通知 id（NotificationManager）** = `pushMessage.timestamp.toInt()`：用于 `sendNotification(...)`、`NotificationUtils.isNotificationVisible`（比较 `statusBarNotification.id`）、`removeNotification`、`CallNotificationActivity.cancelIncomingCallNotification`。
> - **extras `KEY_NOTIFICATION_ID`** = `pushMessage.notificationId`（服务端 **nid**）：用于 `NotificationUtils.cancelNotification`（L212-218）匹配 delete 推送（`NotificationWorker.kt` L174）后取消系统通知。
> - **extras `KEY_ROOM_TOKEN` / `KEY_INTERNAL_USER_ID`**：用于 `cancelExistingNotificationsForRoom` / `cancelCallNotificationForRoom`（按房间取消）与 `scanNotifications` 账号过滤。
> - **不要把 `KEY_NOTIFICATION_ID` 改成 timestamp**，否则 delete 推送的 nid 匹配不上，响铃通知无法取消（与聊天通知 L679-689 同源）。

```kotlin
// showMissedCallNotification：去掉 if (isOngoingCallNotificationVisible) 限制，无条件展示
// 来电通知构建处补 extras：
val extras = Bundle().apply {
    putLong(KEY_INTERNAL_USER_ID, signatureVerification.user!!.id!!)
    putString(KEY_ROOM_TOKEN, pushMessage.id)
    putLong(KEY_NOTIFICATION_ID, pushMessage.notificationId ?: -1L) // 服务端 nid，不是 timestamp
}
notificationBuilder.setExtras(extras)
// 系统通知 id 仍为：sendNotification(pushMessage.timestamp.toInt(), notification)
```

> `pushMessage.notificationId` 为空时：extras 写 -1，删除推送路径用 `cancelCallNotificationForRoom`（roomToken）兜底；`showMissedCallNotification` 在无 `ConversationModel` 时使用 `pushMessage.subject`/roomToken 的最小通知（`conversation.displayName` 当前假设非空，需空安全）。

### 4.4 聊天系统消息联动（文件 5，修订后）

对齐 iOS（`NCChatController.m` 只对 `call_started` 与 `call_ended/call_ended_everyone/call_missed/call_tried` 改状态，不处理 `call_left`）：

```kotlin
when (recent.systemMessageType) {
    ChatMessage.SystemMessageType.CALL_STARTED -> {
        if (!callStarted) {
            messageInputViewModel.showCallStartedIndicator(recent, true)
            callStarted = true
        }
    }
    ChatMessage.SystemMessageType.CALL_JOINED -> { /* 保持 banner 状态不变 */ }
    ChatMessage.SystemMessageType.CALL_LEFT -> {
        /* 不改 callStarted；服务端最后一人离开时会补发 call_ended/call_missed/call_ended_everyone */
    }
    ChatMessage.SystemMessageType.CALL_ENDED,
    ChatMessage.SystemMessageType.CALL_MISSED,
    ChatMessage.SystemMessageType.CALL_TRIED,
    ChatMessage.SystemMessageType.CALL_ENDED_EVERYONE -> {
        callStarted = false
        messageInputViewModel.showCallStartedIndicator(recent, false)
        conversationUser?.let {
            NotificationUtils.cancelCallNotificationForRoom(this, it, roomToken)
        }
    }
    else -> {}
}
```

> 去掉原占位符 `/* 仍有其他参与者 */`；`CALL_TRIED` 原本已包含在列表中；`cancelCallNotificationForRoom(context, user, roomToken)` 签名已在第三节文件 4 定义（见 L46）。如要在 `CALL_LEFT` 时精准判断是否仍有他人在通话，只能查询服务器 peers/状态，不采用前端猜测。

---

## 五、验证清单

| # | 场景 | 预期 |
|---|------|------|
| 1 | iOS 发起视频通话 → iOS 挂断（Android 未接） | Android 5s 内停止响铃、弹“未接来电”，来电界面关闭（无论来电通知是否被划掉） |
| 2 | 来电通知被用户划掉/`CallNotificationActivity.onStop` 后再 iOS 挂断 | 轮询不被通知可见性中断（不再 `break`），仍出现未接来电通知 |
| 3 | Android 接听后 iOS 挂断（1:1） | Android 自动退出通话界面 |
| 4 | 群通话 iOS 离开但其他人仍在 | Android 不结束，banner 保持；最后一人离开后收起并提示 |
| 5 | 弱网 / 瞬时 404 | 不误判；连续 3 次 404 或 45s 超时才结束响铃 |
| 6 | 服务端 delete 推送 | 能取消响铃通知（extras 中 KEY_NOTIFICATION_ID=nid 生效；系统通知 id=timestamp） |
| 7 | 回归 | 普通聊天通知、聊天来电 banner、来电接听、屏幕分享不受影响 |
| 8 | 响铃期间按 Home/锁屏/进程被系统回收（荣耀 4.2） | CoroutineWorker `setForeground`（dataSync FGS）继续轮询；若 FGS 启动受限，CallNotificationActivity 接管；iOS 离开后仍能停止响铃并弹未接来电（logcat 验证 setForeground 成功/异常降级） |

---

## 六、实施顺序建议（修订为阶段 A / B / C）

> 三个问题相互独立，拆开实施/回归；先做主诉问题（阶段 A），再处理锁屏接听（阶段 B），最后做依赖外部配置的长期静默推送（阶段 C）。

### 阶段 A（P0，主诉：iOS 离开通话 → Android 无响应）

```
0) A0 响铃存活承载：CallNotificationWorker（CoroutineWorker）+ setForeground(dataSync FGS)
   + PARTIAL_WAKE_LOCK；Android 12+ FGS 启动异常时降级为 CallNotificationActivity 接管
1) CapabilitiesUtil 仅加枚举值 + NcApi.getCallNotificationState
2) NotificationWorker：删除旧 checkIfCallIsActive，改统一状态机/新轮询
   （5s/45s、200/201/403/404 语义、连续 3 次 404 容错、getPeersForCall 退化、结束动作幂等）
   + getRoom 失败最小通知兜底 + showMissedCallNotification 无条件化
   + 来电通知 extras（KEY_NOTIFICATION_ID=nid；系统通知 id=timestamp）
3) NotificationUtils：ensureNotificationChannels + cancelCallNotificationForRoom
4) ChatActivity：CALL_JOINED/CALL_LEFT 不改 banner；
   CALL_ENDED/CALL_MISSED/CALL_TRIED/CALL_ENDED_EVERYONE 隐藏 banner 并 cancelCallNotificationForRoom
5) 验证第五节（含 FGS 后台/锁屏/进程被杀场景）
```

### 阶段 B（P1，锁屏来电接听偶尔一直转圈）

```
6) CallActivity：session 校验/清理 + CONNECTING 超时 + onError 统一错误兜底 + capabilities 空安全
7) CallActivity：showWhenLocked/turnScreenOn + Keyguard/权限兜底
   + 恢复 CallForegroundService.start（捕获异常）；网络恢复/onResume 重试
8) WebSocketInstance：保留消息队列 + 重连/hello 重新 join；
   CallNotificationActivity：锁屏接听流程/空安全/onStop 不再取消通知；AndroidManifest 属性
9) 按 7.6 真机回归（荣耀 HarmonyOS 4.2）
```

### 阶段 C（P2，长期静默收不到推送；配置+服务端独立推进）

```
10) 华为 HMS / 荣耀 Honor 厂商通道配置（AGC Push、签名指纹、agconnect-services.json、JPush 控制台）
11) 服务端改发 JPush 通知消息（title/content + extras subject/signature）
12) 用户系统设置指引：应用启动管理、电池后台活动、休眠保持网络、通知/横幅、悬浮窗、多任务锁定
13) 长期静默验证（30 分钟 / 2 小时 / 过夜；抓 RayPush 与厂商 token 日志）
```

---

## 七、补充分析：荣耀等手机长期静默、锁屏来电接听偶尔一直转圈

> 场景：荣耀 HarmonyOS 4.2.0 等强后台管控 ROM 上，应用长期静默（长时间未打开 / 锁屏几小时 / 被系统冻结）后：
> 1) 收不到消息/来电推送，直到手动打开 App；
> 2) 锁屏状态来电，点击接听后**偶尔无法进入通话，界面一直转圈（CallActivity CONNECTING）**。

### 7.1 长期静默为什么收不到推送/来电

| # | 原因 | 说明 / 代码位置 |
|---|------|----------------|
| 1 | HarmonyOS/EMUI 的应用冻结（App Freezer）与 Doze 会挂起/回收应用与 JPush `:pushcore` 进程 | 静置后 JPush 自建长连接断开，`CJPushMessageReceiver.onMessage`（自定义消息）收不到；此时只能靠厂商通知通道 |
| 2 | **厂商通道未生效** | `app/build.gradle` L466-502：仅接入华为 HMS（`com.huawei.hms:push:6.13.0.301` + `cn.jiguang.sdk.plugin:huawei`）；**荣耀插件被注释**（`cn.jiguang.sdk.plugin:honor`、`HiPushSDK` aar），`HONOR_APPID` 仍为占位符 `"Honor的APP ID"`（L84）。HarmonyOS 4.2 荣耀机应走 **华为 HMS**（需 AGC Push 开通、签名 SHA-256、agconnect-services.json 与包名 `com.nextcloud.talk2.clps` 匹配、JPush 控制台华为通道参数）；新荣耀 MagicOS 设备则必须启用 **荣耀 Honor 通道** |
| 3 | **服务端推送类型不对** | 厂商通道只能展示「通知消息」（JPush notification，含 title/content），**自定义消息**（CustomMessage）在进程被冻结/杀死后无法送达。`CJPushMessageReceiver` 有 `onMessage`（自定义，要求进程存活）与 `onNotifyMessageArrived`（通知消息，读 `notificationExtras`）两条入口；服务端必须发送带 `subject`/`signature` extras 的通知消息，不能只发自定义消息 |
| 4 | 保活机制在 ROM 冻结下不可靠 | `KeepAliveManager`（JobScheduler 9 分钟 + AlarmManager）与 `TalkBackgroundWorker`（WorkManager 15 分钟）均受 Doze/ROM 管控，只能兜底，**不能替代厂商通道**；`NextcloudTalkApplication.initPush()` 的网络恢复监听仅在进程存活时有效 |
| 5 | 长期静默后 token/注册状态过期 | JPush RegistrationID、厂商 token、登录 token 可能变化/过期；`initPush()` 的前台 `onStart`（`NextcloudTalkApplication.kt` L268-284）与 `TalkBackgroundWorker` 只在进程能运行时才重注册；服务端 push token 需保持有效 |
| 6 | 系统省电与网络限制 | 荣耀「应用启动管理→自动管理」、电池优化、省电模式、`休眠时始终保持网络连接` 关闭 → 后台网络/定时器被冻结 |

> 处理方向：用户侧开启应用启动管理（自启动/关联启动/后台活动）、电池允许后台活动、休眠时保持网络连接、多任务锁定；工程侧补齐华为/荣耀厂商通道并让服务端发通知消息（与原计划波及其他推送问题一致）。

### 7.2 锁屏来电接听偶发一直转圈的根因（CallActivity 连接链路）

| # | 根因 | 代码位置 / 说明 | 触发条件 |
|---|------|-----------------|---------|
| 1 | **`CONNECTING` 没有超时** | `CallActivity.kt` L466 设 `setCallState(CallStatus.CONNECTING)`；`setCallState()` L2729-2751 只在 `JOINED` 后调度 `CALLING_TIMEOUT`（45s）；连接阶段卡在任何一步都会**永久转圈** | 锁屏/弱网下 SignalingSettings/Capabilities/joinRoom/WebSocket 任一步挂起 |
| 2 | **关键网络失败只打日志/Snackbar，不结束不重试** | `fetchSignalingSettings.onError` L1484-1486（仅 Log）；`checkCapabilities.onError` L1562-1566（Snackbar 后订阅结束、仍转圈）；`joinRoomAndCall` 的 `joinRoom.onError` L1613-1615（仅 Log）；`performCall.getRoomAndContinue.onError` L1686-1688（仅 Log）；录制同意 `getRoom.onError` L658-661（Snackbar，未继续）；只有 `joinCall.onError` L1747-1751 有 Snackbar+hangup | 锁屏后网络被冻结/请求超时、解锁后网络恢复但**流程已终止** |
| 3 | **复用 `ApplicationWideCurrentRoomHolder.session` 未校验房间/有效期** | `joinRoomAndCall()` L1580-1624：只要 `session` 非空就跳过 `joinRoom`，不校验 `currentRoomToken == roomToken` 或 session 是否过期；`hangup()` L2058-2099 不清理 `session`；`ChatActivity` 仅在 `onDestroy` 且不在通话时 `clear()`（`ChatActivity.kt` L3293-3299），按 Home 退后台时 session 保留 | 上次停留在**另一个会话**（或长时间静置 session 过期）后收到来电接听 → 用错 session join，`roomJoined` 不回 → 转圈；这也是“偶尔”的直接来源 |
| 4 | **WebSocket 重连丢 join 消息且不会重新 join** | `WebSocketInstance.closeWebSocket()` L123-132 在连接失败时清空 `messagesQueue`（L128），排队的 join 消息丢失；`processErrorMessage` 的 `no_such_session`/`hello_expected`（L292-305）仅 `restartWebSocket()`；`CallActivity.onMessageEvent` L1936-2008 只有收到 `roomJoined` 才 `performCall()`（L1990-1994），`hello` 只重设 sender 不重发 join；网络恢复仅 `WebSocketInstance.onMessageEvent(NetworkEvent)` L451-458 重启 WebSocket，上层无重试 | 锁屏/弱网导致 WebSocket 断开重连后 `roomJoined` 永远不来 |
| 5 | **锁屏权限/Keyguard 流程不完整** | `CallActivity` 没有 `setShowWhenLocked(true)`/`setTurnScreenOn(true)`（仅 `CallNotificationActivity.wakeUpScreen()` L94-119 有）；Manifest 中 `CallActivity`/`CallNotificationActivity` 用的是非标准 `android:showOnLockScreen="true"`（`AndroidManifest.xml` L245、L255）。`CallNotificationActivity.requestDismissKeyguard` 失败仅日志（L107-117）。`CallActivity.checkInitialDevicePermissions()` L1026-1068 依赖 `requestPermissionLauncher` 回调（L317-358）后才 `prepareCall()`；锁屏下系统权限弹窗可能被挂起/打断 | 首次权限未授予、安全锁屏、解锁前后切换时接听 → 卡在权限/Keyguard，UI 停在转圈 |
| 6 | **`CallForegroundService.start` 被注释** | `prepareCall()` L1083 `// CallForegroundService.start(...)` 被注释，但 `CallActivity.onDestroy()` L1425 仍 stop；Manifest L389-392 已声明服务（`foregroundServiceType="microphone|camera"`）。连接/通话期间无前台服务 → 锁屏/切后台后被冻结、网络受限 | 锁屏后接听或连接中锁屏 → 进程被冻结、WS/HTTP 超时 → 转圈 |
| 7 | **长静默/数据缺失时能力为 null 引发崩溃** | `checkRecordingConsentAndInitiateCall()` L632 `conversationUser.capabilities!!.spreedCapability!!`；`onResume()` L673-676 同样 `!!`；`CallNotificationActivity.setupCallTypeDescription()` L156-158 `userBeingCalled?.capabilities?.spreedCapability!!` | 冷启动/长期未同步 capabilities 时 NPE 崩溃或无法接听（非转圈但表现为“接不起来”） |
| 8 | **通知入口缺房间密码** | `NotificationWorker.createBundle()` L230-261 未携带 `KEY_CONVERSATION_PASSWORD`；`CallActivity.processExtras` L573 默认 `""` → 密码保护的房间从通知接听时 `joinRoom` 403，且仅日志 → 转圈 | 仅在密码保护的会话触发（偶发） |
| 9 | **与前述来电结束/取消缺陷联动** | iOS 已离开后用户才点接听：后端 `joinRoom`/`joinCall` 返回错误，`joinRoom.onError` 无提示 → 转圈；`CallNotificationActivity.onStop` 取消通知、未接来电受可见性限制等（见第二、三节） | 来电结束与接听竞态 |

### 7.3 修复建议（在原计划基础上新增/变更）

| # | 文件 | 修改内容 |
|---|------|----------|
| 1 | `app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt` | **① session 校验**：`joinRoomAndCall()` 复用 `ApplicationWideCurrentRoomHolder.session` 前校验 `holder.currentRoomToken == roomToken` 且 session 未过期（可加时间戳），否则清空并重新 `joinRoom`；`hangup()`/`onDestroy()` 清理 `session`/`currentRoomToken`（不影响仍在聊天的其他房间时谨慎处理，最低限度不再跨房间复用）。<br>**② CONNECTING 超时**：在 `setCallState(CallStatus.CONNECTING)` 时 `handler.postDelayed(...)` 设置 30s 超时；`JOINED/IN_CONVERSATION/LEAVING/onDestroy` 时移除；超时 UI 提示并 `hangup(true, false)` 或提供“重试”。<br>**③ 统一错误处理**：`fetchSignalingSettings`、`checkCapabilities`、`joinRoom`、`getRoom`、录制同意 `getRoom` 的 `onError` 全部改为：显示错误提示 + 退出 spinner（设置 `OFFLINE`/`LEAVING` 或给出重试按钮），不再仅 `Log.e` 或只弹 Snackbar 而继续转圈。<br>**④ 锁屏支持**：`onCreate` 中调用 `setShowWhenLocked(true)`、`setTurnScreenOn(true)`（API 27+），必要时 `keyguardManager.requestDismissKeyguard(...)`；`onResume` 时若仍 `CONNECTING` 且未在权限请求中，重试/继续连接。<br>**⑤ 权限流程兜底**：增加“权限请求超时/未回调”处理（如 30s 后按仅音频继续或提示），`requestPermissionLauncher` 回调后确保 `prepareCall()` 一定执行；锁屏/后台时先解锁再请求权限。<br>**⑥ 恢复前台服务**：解除 L1083 注释，在权限允许后启动 `CallForegroundService.start(applicationContext, conversationDisplayName, intent.extras)`，捕获启动异常；确保 `onDestroy` 停止，避免锁屏/切后台被冻结。<br>**⑦ 空安全**：`conversationUser.capabilities?.spreedCapability` 空安全，capabilities 为空时跳过录制同意查询直接 `initiateCall()`；`onResume` 同样处理。<br>**⑧ 网络恢复重试**：监听 `NetworkEvent.NETWORK_CONNECTED`，若 `currentCallStatus == CONNECTING`（或失败状态），重新执行连接流程（`fetchSignalingSettings`/`joinRoomAndCall`）。<br>**⑨ WebSocket `hello` 重连**：`hello` 事件中若仍 `CONNECTING` 且未 established，重新 `callOrJoinRoomViaWebSocket()` 发送 join；`no_such_session` 重连后同样恢复。<br>**⑩ 房间密码**：`joinRoom` 403/密码错误时提示用户；`NotificationWorker.createBundle` 尽量携带 `KEY_CONVERSATION_PASSWORD`（或从 getRoom 结果补全） |
| 2 | `app/src/main/java/com/nextcloud/talk/webrtc/WebSocketInstance.kt` | ① `closeWebSocket()` L123-132 不要清空 `messagesQueue`（至少保留待发送的 join room 消息），保证重连后补发；② `no_such_session`/`hello_expected`（L292-305）处理后通知上层或重发当前房间 join；③ 重连成功后向 EventBus 发事件，供 CallActivity 重新 join |
| 3 | `app/src/main/java/com/nextcloud/talk/callnotification/CallNotificationActivity.kt` | ① `proceedToCall()`/`doProceedToCall()` 在 `!isResumed`/锁屏未解锁时的处理改为等待 `onResume` 或先请求解锁，不无限 pending；② `requestDismissKeyguard` 失败时提示“请解锁后接听”；③ `setupCallTypeDescription`/`setupAvatar`/`handleExtras` capabilities/name 空安全；④ `onStop` 不再无条件取消来电通知（见前述计划） |
| 4 | `app/src/main/java/com/nextcloud/talk/services/CallForegroundService.kt` | 确认 `startForeground` 类型（microphone/camera）与权限配合 Android 14+；`start()` 被 `prepareCall` 调用；对前台服务启动失败（`ForegroundServiceStartNotAllowedException`/`SecurityException`）做降级日志，不崩溃 |
| 5 | `app/src/main/AndroidManifest.xml` | 为 `CallActivity`、`CallNotificationActivity` 增加 `android:showWhenLocked="true"`、`android:turnScreenOn="true"`（或仅以代码设置为准），替换非标准 `android:showOnLockScreen`；核对 `CallForegroundService` 的 `foregroundServiceType` 及 `FOREGROUND_SERVICE_MICROPHONE/CAMERA` 权限 |
| 6 | `app/build.gradle`（配置/厂商通道） | 荣耀 HarmonyOS 4.2：确认华为 HMS 通道配置（AGC Push + 签名指纹 + `agconnect-services.json` 包名匹配 + JPush 控制台华为参数）；新荣耀 MagicOS：启用 `cn.jiguang.sdk.plugin:honor`、`HiPushSDK` aar、填真实 `HONOR_APPID`。确保服务端向 JPush 发送「通知消息」（含 `subject`/`signature` extras），否则后台/冻结时无推送 |
| 7 | `app/src/main/java/com/nextcloud/talk/jobs/NotificationWorker.kt` | 在原有计划（同步取房间、状态轮询、未接来电、extras）之外：`createBundle` 补充 `KEY_CONVERSATION_PASSWORD`（如会话数据可得）；对 `getRoom` 失败给出兜底来电通知，避免接听后才发现无房间信息 |
| 8 | `app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt` / `ApplicationWideCurrentRoomHolder` | 离开聊天/通话结束清理 session/holder（结合原计划 CALL_LEFT/CALL_ENDED 处理），避免跨房间/过期 session 被复用；`onStop` 后台期间的保留策略需与 CallActivity 的 session 校验配合 |

### 7.4 关键代码建议（示例）

```kotlin
// CallActivity.joinRoomAndCall(): 仅在同房间且 session 有效时复用
val holder = ApplicationWideCurrentRoomHolder.getInstance()
val canReuseSession = !TextUtils.isEmpty(holder.session) && holder.currentRoomToken == roomToken
if (!canReuseSession) {
    holder.session = ""
    holder.currentRoomToken = roomToken
    // 走 joinRoom(credentials, url, conversationPassword) 重新拿 session
} else {
    callSession = holder.session
    callOrJoinRoomViaWebSocket()
}
```

```kotlin
// CallActivity: CONNECTING 整体超时（避免永久转圈）
private val connectingTimeout = Runnable {
    if (currentCallStatus === CallStatus.CONNECTING) {
        Snackbar.make(binding!!.root, R.string.nc_common_error_sorry, Snackbar.LENGTH_LONG).show()
        hangup(true, false)
    }
}
// setCallState(): CONNECTING -> handler.postDelayed(connectingTimeout, 30_000L)
// JOINED/IN_CONVERSATION/LEAVING/onDestroy -> handler.removeCallbacks(connectingTimeout)
```

```kotlin
// CallActivity 网络失败统一处理（所有 onError 调用）
private fun onCallSetupFailed(stage: String, e: Throwable) {
    Log.e(TAG, "call setup failed at $stage", e)
    runOnUiThread {
        if (currentCallStatus === CallStatus.CONNECTING) {
            Snackbar.make(binding!!.root, R.string.nc_common_error_sorry, Snackbar.LENGTH_LONG).show()
            hangup(true, false)
        }
    }
}
```

```kotlin
// CallActivity.prepareCall(): 恢复前台服务保护（锁屏/后台时不被冻结）
try {
    CallForegroundService.start(applicationContext, conversationDisplayName, intent.extras)
} catch (e: Exception) {
    Log.e(TAG, "start CallForegroundService failed", e)
}
```

```kotlin
// WebSocketInstance.closeWebSocket(): 不清空 queued join 消息
private fun closeWebSocket(webSocket: WebSocket) {
    webSocket.close(NORMAL_CLOSURE, null)
    webSocket.cancel()
    if (webSocket === internalWebSocket) {
        isConnected = false
        // 保留 messagesQueue：重连后补发 join/leave 消息；若确需清理，须由 CallActivity 在 hello 后重发 join
    }
    sleep(ONE_SECOND)
    restartWebSocket()
}
```

```xml
<!-- AndroidManifest.xml: 锁屏显示 -->
<activity
    android:name=".activities.CallActivity"
    android:showWhenLocked="true"
    android:turnScreenOn="true" ... />
<activity
    android:name=".callnotification.CallNotificationActivity"
    android:showWhenLocked="true"
    android:turnScreenOn="true" ... />
```

### 7.5 荣耀/HarmonyOS 系统设置建议（用户指引）

1. `设置 → 应用和服务 → 应用启动管理 → CLPS Talk → 关闭“自动管理” → 开启 允许自启动 / 允许关联启动 / 允许后台活动`
2. `设置 → 电池 → 应用耗电管理 → CLPS Talk → 允许后台活动`；`设置 → 电池 → 更多电池设置 → 休眠时始终保持网络连接 = 开`；关闭省电模式
3. `设置 → 通知和状态栏 → 应用通知管理 → CLPS Talk → 允许通知、横幅通知（悬浮通知）、锁屏通知、响铃`；确认渠道“通话 / 消息”均允许
4. `设置 → 应用和服务 → 权限管理 → CLPS Talk → 悬浮窗（显示在其他应用上层）→ 允许`；`电话/麦克风/相机` 权限允许（接听需要）
5. 多任务界面锁定 CLPS Talk；`设置 → 声音和振动 → 免打扰` 关闭或放行
6. 修改后重启 App 一次（重新建立 JPush 连接/获取厂商 token）

### 7.6 补充验证清单

| # | 场景 | 预期 |
|---|------|------|
| 1 | 荣耀 HarmonyOS 4.2 锁屏静置 30 分钟 / 2 小时 / 过夜后发消息/来电（已开后台权限与厂商通道） | 通知/来电能到达；不依赖打开 App |
| 2 | 锁屏（密码/图案/指纹）来电 → 点视频/语音接听 | 30s 内进入通话，不出现永久转圈；弱网超时应提示并退出而非无限等待 |
| 3 | 未授予麦克风/相机权限时锁屏接听 | 权限弹窗/解锁后流程可继续，或明确提示失败；不卡在 CONNECTING |
| 4 | 先前停留在会话 A 后退后台，来电来自会话 B 接听 | 不使用 A 的旧 session，能正确 joinRoom B 进入通话 |
| 5 | 长时间静置/弱网导致 WebSocket 断开重连后接听 | 重连后重新 join，`roomJoined` 到达，正常进入通话 |
| 6 | 密码保护会话从通知接听 | 能正确提示密码/进入，不因密码为空转圈 |
| 7 | 连接中锁屏/切换 App 再回来 | 前台服务保持连接/或超时明确提示，不无限转圈 |
| 8 | 回归原第二~六节全部场景 | iOS 发起并离开、未接来电、已接听对方挂断、群通话等均正常 |

### 7.7 建议实施顺序

已统一整合进第六节的三阶段方案：本节涉及的锁屏/WebSocket/Activity 项对应 **阶段 B**（步骤 6-9）；长期静默推送配置对应 **阶段 C**（步骤 10-13）；主诉来电状态轮询对应 **阶段 A**（步骤 0-5）。

---

## 八、iOS 参考代码 / 接口对照

> iOS 参考工程：`nctalk-ios/talk-ios-main`。以下为 Android 修复可直接对标的实现与服务器接口。

### 8.1 服务器接口

| 接口 | 用途 | iOS 参考位置 |
|------|------|--------------|
| `POST /ocs/v2.php/apps/spreed/api/v4/room/{token}/participants/active` | 进入房间并取得 `sessionId` | `NCAPIControllerExtensions.swift` L28-58 `joinRoom` |
| `DELETE /ocs/v2.php/apps/spreed/api/v4/room/{token}/participants/active` | 离开房间 | `NCAPIControllerExtensions.swift` L61-76 `exitRoom` |
| `POST /ocs/v2.php/apps/spreed/api/v4/call/{token}` | 加入通话：`flags`（inCall/withAudio/withVideo）、`silent`、`silentFor`、`participantIds`、`recordingConsent` | `NCAPIController.m` L665-735 `joinCall` |
| `DELETE /ocs/v2.php/apps/spreed/api/v4/call/{token}` | 离开通话；`all=1` 结束所有人 | `NCAPIController.m` L736-762 `leaveCall` |
| `GET /ocs/v2.php/apps/spreed/api/v4/call/{token}` | 当前通话中的 peer 列表 | `NCAPIController.m` L640-663 `getPeersForCall` |
| `GET /ocs/v2.php/apps/spreed/api/v4/call/{token}/notification-state` | 来电状态：200 保持响铃、201 未接来电、403 房间不存在、404 他端接听 | `NCAPIControllerExtensions.swift` L989-1013 |
| `GET /ocs/v2.php/apps/spreed/api/v1/signaling/settings` | 信令配置 | `NCAPIControllerExtensions.swift` L680 `getSignalingSettings` |
| `GET .../cloud/capabilities` | 判断 `call-notification-state-api` capability | `NCDatabaseManager.m` L81 |

### 8.2 iOS 逻辑与 Android 改造对照

| iOS 机制 | iOS 位置 | Android 可参考/对应改造 |
|----------|----------|------------------------|
| 来电 5s 状态轮询 + 45s 最长响铃 | `CallKitManager.m` L28-29、L257-259、L447-459 | `NotificationWorker`：5s 轮询、45s 上限（可先于原计划的 5s×12=60s 调整） |
| 优先 `/notification-state`，退化 `getPeersForCall` | `CallKitManager.m` L454-458、L461-518、L520-574 | `CapabilitiesUtil` 增加 `call-notification-state-api`；`NcApi` 增加 `getCallNotificationState`；`NotificationWorker` 状态轮询 |
| 200/201/403/404 语义；连续 3 次 404 才结束 | `CallResiliencePolicy.swift` L9-21 | 同上：201 直接未接来电；404 容忍 3 次；避免首次错误即结束 |
| 未接来电无条件展示 | `CallKitManager.m` L436-445 | `NotificationWorker.showMissedCallNotification` 去掉“来电通知仍可见”门槛 |
| `joinCall` 重试 3 次；**404 → `forceReconnect`**；最终失败回调 | `NCCallController.m` L216-271 | `CallActivity`：joinRoom/joinCall/getRoom 失败重试与统一错误回调；404/会话过期先清 session 重连；最终失败退出 spinner |
| `shouldRejoinCall` / `willRejoinCall` / `forceReconnect` / `rejoinCallUsingInternalSignaling` | `NCCallController.m` L302-349、L453-482、L484-491 | `CallActivity.forceReconnect`：取消当前请求、清理 peer、重连 WebSocket/重新 join；Wi-Fi/网络恢复触发 |
| 外部信令断连先 `forceConnect` 再 join；信令重连后自动 rejoin | `NCRoomsManager.m` L776-781；`NCCallController.m` L1694-1715 | `WebSocketInstance`：`restartWebSocket`、重连后重发 join；`CallActivity` 在 `hello`/`roomConnected` 后重新 join |
| **按房间保存 session**：`activeRooms[token]` 的 `NCRoomController.userSessionId` | `NCRoomsManagerExtensions.swift` L17-118、L138-160 | `CallActivity.joinRoomAndCall` 校验 `holder.currentRoomToken == roomToken` 再复用；否则重新 `joinRoom`；必要时把 `ApplicationWideCurrentRoomHolder` 改为按房间存储 |
| 房间 join 失败重试 3 次（403 不重试）、错误通过 `NCRoomsManagerDidJoinRoom` 回传 | `NCRoomsManagerExtensions.swift` L95-116、L138-160 | `joinRoomAndCall` 失败重试与错误提示；`onError` 不再只日志 |
| `joinRoom` 取消/离开竞态处理（998/999） | `NCRoomsManagerExtensions.swift` L58-78、L120-153 | `CallActivity` 在 `LEAVING`/切房间时取消 join、避免迟到响应污染状态 |
| 接听时按 `accountId` 切账号、已有通话时 pending、`checkForPendingToStartCalls` | `CallKitManager.m` L752-774；`NCRoomsManager.m` L972-990、L833-841 | `CallNotificationActivity`/`CallActivity`：账号切换、通话中/离开房间时 pending 队列 |
| `getRoom` 后再启动 call | `NCRoomsManager.m` L802-831 | `CallActivity` 已有 getRoom 步骤，需补充失败兜底 |
| `updateSignalingSettings` 失败也回调（不阻塞） | `NCSignalingController.m` L42-64 | `CallActivity.fetchSignalingSettings.onError`：超时/失败时明确处理（重试或失败退出），不再无限转圈 |
| 等待/失败 UI：`.joining/.waitingParticipants/.reconnecting`；`callControllerDidFailedJoiningCall` | `CallViewController.swift` L1272-1281、L1769-1822 | `CallActivity`：`CONNECTING` 超时 + 统一失败提示/退出；`JOINED` 后保持等待状态 |
| 推送：PushKit VoIP（`type=call`） | `AppDelegate.m` L456-513；`NCNotificationController.m` L220-234 | Android 无 CallKit：用 JPush 通知消息 + 华为 HMS/荣耀 Honor 厂商通道 + 全屏通知 + `CallForegroundService` |

### 8.3 iOS 有但 Android 必须自研

- **厂商通道**：华为 HMS / 荣耀 Honor 通道配置（`app/build.gradle` 当前仅华为插件；Honor 插件被注释、`HONOR_APPID` 占位）。
- **锁屏/全屏展示**：CallKit 在 iOS 由系统处理；Android 需 `showWhenLocked/turnScreenOn`、Keyguard 解除、全屏 Intent 权限、通知渠道。
- **前台服务**：iOS 由 CallKit 保活；Android 需恢复 `CallForegroundService.start`。
- **JPush/厂商消息类型**：服务端需按 JPush 通知消息发送并确保 extras `subject`/`signature`（`CJPushMessageReceiver.onNotifyMessageArrived` 已兼容该路径）。

---

## 九、整体评估

### 9.1 计划完整性

| 维度 | 评估 |
|------|------|
| 覆盖场景 | 已覆盖：来电结束/未接响应（第二~六节）、荣耀长期静默推送（7.1）、锁屏接听转圈（7.2）、iOS 参考对照（第八节） |
| 根因定位 | 每条根因均有代码位置（Android + iOS）与触发条件；静态分析较充分 |
| 修复可落地性 | `CallActivity`/`NotificationWorker`/`WebSocketInstance`/`CallNotificationActivity` 改动明确；给出了代码骨架 |
| 外部依赖 | **厂商通道与服务端推送类型是最大外部依赖**（华为 AGC、JPush 控制台、服务端是否发通知消息）；客户端无法单独根治“长期静默收不到推送” |
| 待验证项 | 荣耀 HarmonyOS 4.2 真机验证、Android 14+ 全屏权限/FGS 行为、服务端实际推送 payload（自定义 vs 通知）、设备端厂商 token 日志 |

### 9.2 风险与时序

| 风险 | 说明 | 对策 |
|------|------|------|
| `ApplicationWideCurrentRoomHolder` 清理影响聊天会话 | 该 holder 同时被 `ChatActivity` 使用；若清理过宽会导致聊天 session 丢失 | 仅在 `CallActivity` 接听/通话结束且 `holder.currentRoomToken == roomToken` 时清理；或改为按房间存储 |
| 前台服务启动失败（Android 12+/14+） | 从后台/通知间接启动 `foregroundServiceType=microphone|camera` 可能抛 `ForegroundServiceStartNotAllowedException`/`SecurityException` | 仅在 `CallActivity` 已可见且权限授予后启动；捕获异常并继续；按 `KEY_CALL_VOICE_ONLY`/`canPublishVideo` 选择 FGS 类型 |
| 锁屏权限弹窗 | 锁屏下权限请求可能被挂起；不能简单跳过权限（会导致采集失败） | 等待解锁后请求；提供“仅音频继续/跳过相机”的分支；30s 连接超时兜底 |
| 厂商通道配置/证书 | 华为 HMS 需 AGC 开通 Push、签名指纹、`agconnect-services.json` 包名匹配、JPush 控制台配置；荣耀 MagicOS 需 Honor 插件 | 作为独立配置项由运维/发布确认；先抓取 `CJPushMessageReceiver.onCommandResult` 厂商 token 日志与 JPush 后台记录 |
| 忽略 `notification-state` 能力 | 老版本服务端无该 capability | Android 端保留 `getPeersForCall` 退化路径（与 iOS 一致） |
| 多账号/秒接竞态 | iOS 已专门处理 `accountId`（CallKit completion 后才切换账号） | Android 来电接听以 push 的 userId 设 active user（已有）；若切换失败需提示而非继续旧账号 |

### 9.3 优先级建议（对应第六节阶段）

1. **阶段 A / P0（本次优先，主诉）**：先做 A0 响铃存活承载（`CallNotificationWorker` CoroutineWorker + `setForeground` dataSync FGS + `PARTIAL_WAKE_LOCK`，失败由 `CallNotificationActivity` 接管）；再做 `NotificationWorker`（`/notification-state` 状态机替换旧 `checkIfCallIsActive`、3 次容错、45s、未接来电无条件、来电通知 extras 中 `KEY_NOTIFICATION_ID`=nid）；`NotificationUtils.ensureNotificationChannels`/`cancelCallNotificationForRoom`；`ChatActivity` 的 CALL_JOINED/CALL_LEFT 不改 banner、结束类消息才取消。
2. **阶段 B / P1（锁屏接听转圈）**：`CallActivity` session 校验/清理 + `CONNECTING` 超时 + 所有 `onError` 统一兜底 + `capabilities!!` 空安全 + 恢复 `CallForegroundService.start` + 锁屏 `showWhenLocked/turnScreenOn`；`WebSocketInstance` 保留队列/重连重 join；`CallNotificationActivity` 锁屏/Keyguard 接听与空安全；网络恢复重试；密码房间处理。
3. **阶段 C / P2（配置+服务端，独立推进）**：华为 HMS / 荣耀 Honor 厂商通道开通与验证；服务端将推送改为 JPush 通知消息并保留 extras；用户侧开启荣耀后台/自启动/休眠保持网络指引。
4. **P3**：长期静默的持续观察（推送 token 刷新、`TalkBackgroundWorker` 15 分钟被 ROM 延迟的监控日志），必要时增加前台服务保活（需权衡耗电/合规）。

### 9.4 代码量/周期估算（粗略）

| 模块 | 文件数 | 估算 |
|------|--------|------|
| 来电状态/未接/通知 extras + 同步化 | 2-3 文件 | 0.5-1 人日 |
| CallActivity 连接链路（session、超时、错误、FGS、锁屏） | 1 文件（改动大） | 1-2 人日 |
| WebSocket/信令重连 | 2 文件 | 0.5 人日 |
| 锁屏/权限/空安全 | 2 文件 | 0.5 人日 |
| 厂商通道/服务端推送类型配置 | 配置/服务端 | 0.5-1 人日 + 发布验证 |
| 荣耀 HarmonyOS 4.2 真机回归 | 验证 | 0.5-1 人日 |

### 9.5 结论

- 计划**可实施**，逻辑闭环完整；iOS 的 `NCCallController` 重试/`forceReconnect`、`NCRoomsManagerExtensions` 每房间 session、`CallKitManager` 状态轮询与 `CallResiliencePolicy` 是最直接的参考实现。
- **长期静默收不到推送**不能只靠客户端：需同时完成（a）荣耀/HarmonyOS 系统设置、（b）华为/荣耀厂商通道配置、（c）服务端发 JPush 通知消息；否则前两部分只解决前台/进程存活时的表现。
- **锁屏接听转圈**中，客户端可根治的部分主要是：session 校验、`CONNECTING` 超时与错误兜底、WebSocket 队列/重连重新 join、恢复前台服务、锁屏/权限流程、空安全；需先在真机按 7.6 验证确认“卡在哪一步”（取 `CallActivity`/`WebSocketInstance` 日志），再决定是否把 `CONNECTING_TIMEOUT_MS` 设为 30s 或 45s（与 iOS 45s 对齐）。

---

## 十、修订记录（v2）— 二次复核后的计划更新

### 10.1 复核结论

| 项 | 结论 | 处理（已写入本文档） |
|----|------|----------------------|
| 缺陷 1：4.2 裸 `CoroutineScope` 与根因 1 矛盾 | ✅ 准确；`NotificationWorker` 继承 `Worker`、`doWork()` L199 立即 `Result.success()`，裸协程不随 Worker 生命周期 | 重写 4.2：统一状态机 + `CoroutineWorker.setForeground(dataSync FGS)` 的 `doWork()` 长生命周期 + `PARTIAL_WAKE_LOCK` + `CallNotificationActivity` 双保险 + Android 12+ FGS 异常降级；删除裸协程示例 |
| 缺陷 2：未定义与旧 `checkIfCallIsActive` 的关系 | ✅ 准确；旧方法 L1008-1084 仍会被 L311 调用 | 明确**替换**：删除旧方法及调用，不能并存；4.2 已写明；结束动作幂等防止重复未接来电 |
| 缺陷 3：`KEY_NOTIFICATION_ID` 应改 timestamp | ❌ 上一轮建议错误；`cancelNotification`（L212-218）用 extras 的 nid 匹配，`isNotificationVisible`（L243-255）才比较系统通知 id | **保留** `KEY_NOTIFICATION_ID = pushMessage.notificationId`（nid）；系统通知 id 仍为 `timestamp.toInt()`；4.3 新增两类 ID 的明确说明；delete 推送失效时用 `cancelCallNotificationForRoom` 兜底 |
| 缺陷 4：漏 `CALL_TRIED` / 缺方法签名 | ⚠️ 部分误读：计划 4.4 已含 `CALL_TRIED`，第三节文件 4 已有 `cancelCallNotificationForRoom(context, user, roomToken)`；只有占位符是真问题 | 重写 4.4：`CALL_JOINED`/`CALL_LEFT` 不改 banner；`CALL_ENDED/CALL_MISSED/CALL_TRIED/CALL_ENDED_EVERYONE` 才隐藏并取消；去掉 `/* 仍有其他参与者 */` |
| 缺陷 5：CapabilitiesUtil 冗余 | ✅ 准确 | 文件 1 只保留枚举值 `CALL_NOTIFICATION_STATE`，删除 `hasCallNotificationStateApi(...)` 要求；4.2 用已有 `hasSpreedFeatureCapability` |
| 缺陷 6：范围过大 | ✅ 准确 | 第六节改为阶段 A（P0 主诉）/阶段 B（P1 锁屏转圈）/阶段 C（P2 长期静默配置与服务端）；7.7 指向阶段 B；9.3 同步阶段化 |
| 拼写 `NotificationsWorker` | ✅ 准确 | 9.3 已改为 `NotificationWorker` |
| 额外发现：`!isNotificationVisible` 直接 `break` | ✅ 准确 | 4.2 删除该语义：轮询不以通知可见性为结束条件；通知被移除（含 `onStop` 不再取消后）不终止轮询；显式拒绝 → CANCELLED，201/404×3/45s → MISSED，他端接听 → ANSWERED |
| 额外发现：`getRoom` 失败时无 ConversationModel | ✅ 准确 | 已写入 4.2/4.3：用 push `subject`/roomToken 构造最小通知兜底，`CallNotificationActivity` 空安全 |

### 10.2 关键设计决定（阶段 A A0）

1. **不要裸 `CoroutineScope(Dispatchers.IO)`**：轮询必须运行在存活组件内；采用 `CallNotificationWorker : CoroutineWorker`，在 `doWork()` 内完成“取房间 → 发响铃通知 → `setForeground(ForegroundInfo(timestampId, callNotification, FOREGROUND_SERVICE_TYPE_DATA_SYNC))` → 5s 状态轮询 → 结束”，**响铃结束前不返回 `Result.success()`**。
2. **FGS 失败降级**：Android 12+ 可能抛 `ForegroundServiceStartNotAllowedException`/`SecurityException`，必须 `try/catch` 并记录日志，不能崩溃；降级路径下仍发通知，由 `CallNotificationActivity`（full-screen intent 后为可见 Activity）启动/接管同一状态机；`doWork()` 正常路径与 Activity 路径必须共享幂等状态机，禁止重复弹未接来电。
3. **WakeLock**：使用 `PARTIAL_WAKE_LOCK`，获取/释放配对（`try/finally`），替代原有 L338-363 的 `FULL_WAKE_LOCK` 2 分钟定时释放；响铃结束、201/404×3/45s、显式拒绝、接听时释放。
4. **不再用通知可见性作为结束条件**；显式拒绝（来电界面 hangup 按钮）与自然结束区分：拒绝 → 不弹未接来电；201/超时/404×3 → 弹未接来电；他端接听/本机接听 → 移除响铃通知。
5. **ID 不混用**：NotificationManager id = `timestamp.toInt()`；extras `KEY_NOTIFICATION_ID` = `pushMessage.notificationId`（服务端 nid）；`KEY_ROOM_TOKEN`/`KEY_INTERNAL_USER_ID` 用于房间/账号过滤。
6. **范围拆分**：阶段 A 不改 `CallActivity`/`WebSocketInstance`；阶段 B 不改推送配置；阶段 C 为配置+服务端+用户指引专项。

### 10.3 本轮已修改的章节

- 第三节：文件 1（去掉冗余函数）、文件 3（FGS/状态机/替换旧轮询/幂等/extras）、文件 5（CALL_JOINED/CALL_LEFT 不改 banner，结束类消息含 CALL_TRIED）
- 第四节：4.2（重写状态机与存活承载）、4.3（ID 分工说明）、4.4（去掉占位符）
- 第五节：验证项 2 更新为“不以通知可见性中断轮询”，新增第 8 项 FGS/后台/进程被回收验证
- 第六节：重写为阶段 A/B/C；7.7 改为指向阶段 B；9.3 阶段化并修正拼写

> 仅更新计划文档，未修改任何业务源码。

---

## 十一、实施记录（v3）— 阶段 A 补丁与阶段 B 接听/挂断修复（已落地源码）

> 本节记录**已实际写入业务源码**的修复（区别于上述 v2 及之前为“计划”）。所有新增/调整日志统一使用固定字面量 `"RAYCALL"`，**不定义 TAG 常量**，可直接 `adb logcat -s RAYCALL:D` 过滤。多设备场景用 `adb -s <serial> logcat -s RAYCALL:D`。

### 11.1 缺陷登记表

| # | 现象 | 根因（已由代码 / 真机日志确认） | 归属 | 状态 |
|---|------|----------------------------------|------|------|
| 1 | 出现上一次其他账户的来电横幅 | 来电通知 `ongoing`+`FLAG_INSISTENT`+`autoCancel(false)` 只靠显式 cancel；`scanNotifications` 按 `KEY_INTERNAL_USER_ID` 按账户过滤，跨账户清理不到，旧横幅残留 | 阶段 A 补丁 | 已修 |
| 2 | 点击横幅无法拉起来电页 / 点击无响应 | ① `fullScreenIntent.flags` 缺 `FLAG_ACTIVITY_NEW_TASK`（`singleTask`+独立 `taskAffinity=".call"`）；② `CallNotificationActivity` 为 `singleTask` 却未重写 `onNewIntent()`，复用实例沿用旧 `notificationTimestamp` 被 `setupNotificationCanceledRoutine` 立即 `finish()`；③ `contentIntent`/`fullScreenIntent` 共用同一 PendingIntent；④ `conversation==null` 时 `capabilities` 等强解引用 NPE | 阶段 A 补丁 | 已修 |
| 4 | 横幅/铃声一直循环出现 | 第一阶段 `setForegroundAsync` 与 `sendNotification`/`removeNotification` **共用 `systemNotificationId`**；WorkManager `SystemForegroundService` 在 doWork 未返回前反复恢复前台通知，叠加 `FLAG_INSISTENT` 形成「取消→系统重贴→铃声/横幅再起」循环 | 阶段 A 补丁 | 已修 |
| — | 点击横幅崩溃 `foregroundServiceType 0x00000001 is not a subset of 0x00000000` | `ForegroundInfo` 传 `FOREGROUND_SERVICE_TYPE_DATA_SYNC`(0x1)，但 manifest 中 `androidx.work.impl.foreground.SystemForegroundService` 未声明 `android:foregroundServiceType`，Android 12+ `startForeground` 子集校验失败 | 阶段 A 补丁 | 已修 |
| — | 正常接通后对方挂断，本机弹「错过了 xx 的通话」 | 第一阶段响铃状态机 `runCallRingingStateMachine` 不知道本机已从横幅接听，对方挂断后服务端 peers 空 / notification-state 201 → `finish(missed=true)` 误判未接来电 | 阶段 A 补丁 | 已修 |
| 3 | 一对一本机挂断后对方仍在通话中 | `CallActivity` 通话结束同步（对方未退依赖 `participantsObserver` 的 `left`/`updated` 判定，需对端 logcat + 服务端返回确认） | 阶段 B | 补日志待定位 |
| — | 横幅点击接听后一直转圈（偶发→必现复现） | 真机 `RAYCALL` 日志确认：首次建连 `initiateCall()` 已发 `joinRoom`，随后**首次 `hello`（无 `oldResumeId`）**被 `onMessageEvent("hello")` 误判为重连 → `setCallState(RECONNECTING)` + `runOnUiThread { initiateCall() }` → 重复 `joinRoom`，此后**无 `roomJoined` / `performCall` / `JOINED`**，状态机卡死在 `RECONNECTING` | 阶段 B | 已修 |
| — | 语音来电接听无法接入、45s 后对方显示「45秒内无响应」、本机一直转圈 | 真机 `RAYCALL` 日志 `WS joinRoom roomToken=mppd98hf curRoomToken=rnur244z sessionSame=true isConnected=true`：`ApplicationWideCurrentRoomHolder` 单例残留**上一通房间 `rnur244z`** 的 `session`/`currentRoomToken`，`joinRoomAndCall()` L1580 无条件复用旧 session，未重新 `joinRoom` 获取本房间 session → 用旧 session join 新房间，信令服务器不回 `room` 消息 → 无 `roomJoined` → `performCall()` 不执行 | 阶段 B① | 已修 |

### 11.2 按文件改动清单

**`app/src/main/java/com/nextcloud/talk/jobs/NotificationWorker.kt`**
- 前台保活与来电横幅**解耦**（修缺陷 4）：`setForegroundAsync` 改用独立固定 id `CALL_RINGING_FOREGROUND_NOTIFICATION_ID = -0x2612221C` + 静默保活通知 `buildCallRingingForegroundNotification()`（`NOTIFICATION_CHANNEL_UPLOADS`、`PRIORITY_LOW`、`setSilent(true)`、无 fullScreenIntent、无 `FLAG_INSISTENT`）；来电横幅仍由 `sendNotification(systemNotificationId, callNotification)` 单独发布，状态机结束只 `removeNotification(systemNotificationId)`，前台通知由 Worker 结束自动移除。
- 新来电开始前调用 `NotificationUtils.cancelAllIncomingCallNotifications(applicationContext)` 并重置 `ApplicationWideCurrentRoomHolder.answeredLocallyRoomToken`（修缺陷 1 + 防标记残留）。
- `buildIncomingCallNotification`：`callActivityIntent.flags = getIntentFlags() or Intent.FLAG_ACTIVITY_NEW_TASK`；拆分两个独立 PendingIntent `contentPendingIntent`(requestCode=`systemNotificationId`) 与 `fullScreenPendingIntent`(requestCode=`systemNotificationId + 1`)（修缺陷 2）。
- `runCallRingingStateMachine` 新增 `isAnsweredLocally()`（判断 `answeredLocallyRoomToken == roomToken` 或 `isInCall && currentRoomToken == roomToken`）：轮询每轮开始与 `finish()` 中均判断，命中则静默 `finish(missed=false)`，绝不弹未接来电（修「接通后对方挂断误弹未接」）。
- 来电/状态机/未接来电日志统一改为 `"RAYCALL"`。

**`app/src/main/java/com/nextcloud/talk/utils/NotificationUtils.kt`**
- 新增 `cancelAllIncomingCallNotifications(context)`：按 `CALLS_V4` 渠道 + `KEY_ROOM_TOKEN` 非空跨账户清理陈旧来电横幅（不按 `KEY_INTERNAL_USER_ID` 过滤）。

**`app/src/main/java/com/nextcloud/talk/jpush/CJPushMessageReceiver.kt`**
- 入队去重：`enqueueUniqueWork("nctalk_push_" + (subject + signature).hashCode(), ExistingWorkPolicy.KEEP, notificationWork)`，避免同一来电经极光/厂商多通道或重发产生多个 Worker 各自弹横幅。

**`app/src/main/AndroidManifest.xml`**
- 新增 `<service android:name="androidx.work.impl.foreground.SystemForegroundService" android:foregroundServiceType="dataSync" tools:node="merge" />`（与 `ForegroundInfo` 类型一致），修复前台服务类型子集校验崩溃。权限 `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` 已具备。

**`app/src/main/java/com/nextcloud/talk/utils/singletons/ApplicationWideCurrentRoomHolder.java`**
- 新增字段 `answeredLocallyRoomToken` + getter/setter，`clear()` 中重置；作为「本机已从横幅接听该房间」的跨组件标记。

**`app/src/main/java/com/nextcloud/talk/callnotification/CallNotificationActivity.kt`**
- 空安全（修缺陷 2 崩溃点）：`handleExtras(intent)` extras/`internalUserId` 缺省、`setupAvatar` 判空、`setupCallTypeDescription` 对 `userBeingCalled`/`spreedCapability` 判空兜底。
- 重写 `onNewIntent(intent)` + 抽 `bindFromIntent(intent)`：刷新 intent/extras/user/UI 并调用 `setupNotificationCanceledRoutine()`（修 singleTask 复用点击无响应）。
- `setupNotificationCanceledRoutine()` 改为可重启（先 `removeCallbacks` 旧 Runnable 再 post、空安全），`onDestroy` 清理回调。
- `doProceedToCall()` 置位 `answeredLocallyRoomToken = roomToken`。
- 点击监听 / `onCreate` / `onNewIntent` / `bindFromIntent` 日志用 `"RAYCALL"`。

**`app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt`**
- 缺陷 3 挂断链路补 `"RAYCALL"` 日志：`hangup()` 入口、`hangupNetworkCalls()` 的 `leaveCall` 请求与 `onNext/onError`、`handleCallParticipantsChanged()` 一对一 `left`/`active` sessionId 判定。
- 建连链路补 `"RAYCALL"` 日志：`setCallState`、`initiateCall`、`callOrJoinRoomViaWebSocket`、`performCall`、`onMessageEvent` 的 `hello`/`roomJoined`。
- **修复接听转圈（hello 竞态）**：`onMessageEvent("hello")` 中无 `oldResumeId` 时，仅 `RECONNECTING` 状态才 `hangup(false,false)`；`CONNECTING` 下的首次握手不再 `setCallState(RECONNECTING)` + `runOnUiThread { initiateCall() }`，静待 `roomJoined` 驱动 `performCall()` → `JOINED` → `IN_CONVERSATION`。
- **修复接听无法接入（阶段 B① session 校验）**：`joinRoomAndCall()` 复用 `ApplicationWideCurrentRoomHolder.session` 前校验 `holder.currentRoomToken == roomToken && session.isNotEmpty()`，不匹配则清空 `holder.session`/`currentRoomToken` 并走 `joinRoom` 重新获取本房间 session（对应 7.3 文件1① / 7.4 示例）；~~`hangup()` 中清理 `session`/`currentRoomToken` 作为双保险~~（**2026-12-23 已回退**：挂断后 `ChatActivity` 仍留在同一房间，清空 holder 会让下一通来电强制申请新 session，触发服务端移除旧 session → `disinvite` → WebSocket 关闭；见第十三节 P0）。

**`app/src/main/java/com/nextcloud/talk/webrtc/WebSocketInstance.kt`**
- 补 `"RAYCALL"` 日志：`WS hello`、`WS joinRoom`、`WS processJoinedRoomMessage`（含 `roomId`/`hasProperties`）、`WS processErrorMessage`，用于兜底确认服务端 `room` 消息与错误码。

### 11.3 关键诊断依据（真机 `RAYCALL` 日志）

接听转圈复现日志（2026-12-22 14:14）关键片段：
```
14:14:14.152 callOrJoinRoomViaWebSocket hasExternalSignalingServer=true ...  ← 首次已发 joinRoom
14:14:14.674 onMessageEvent hello ... currentCallStatus=CONNECTING oldResumeId=false
14:14:14.674 CallActivity setCallState CONNECTING -> RECONNECTING           ← 误判重连
14:14:14.700 initiateCall ... webSocketClient=true
14:14:14.953 callOrJoinRoomViaWebSocket ...                               ← 重复 joinRoom
（此后无 roomJoined / performCall / JOINED，停在 RECONNECTING → 转圈）
```
修复后预期链路：`hello without oldResumeId on CONNECTING, wait for roomJoined` → `WS processJoinedRoomMessage` → `onMessageEvent roomJoined ... match=true` → `performCall` → `setCallState ... -> JOINED` → `IN_CONVERSATION`。

语音来电接听无法接入复现日志（2026-12-22 15:26）关键片段：
```
15:26:54.494 callOrJoinRoomViaWebSocket hasExternalSignalingServer=true roomToken=mppd98hf callSession=cpQ8...
15:26:54.494 WS joinRoom roomToken=mppd98hf curRoomToken=rnur244z sessionSame=true isConnected=true  ← 跨房间复用旧 session
（此后无 WS processJoinedRoomMessage / onMessageEvent roomJoined / performCall，本机转圈、对方 45s 无响应）
```
修复后预期链路：`joinRoomAndCall session stale, reset holder ...` → `joinRoom` 获取本房间 session → `WS joinRoom roomToken=mppd98hf curRoomToken=... sessionSame=false` → `WS processJoinedRoomMessage` → `roomJoined ... match=true` → `performCall` → `JOINED` → `IN_CONVERSATION`。

### 11.4 验证与遗留

- 编译：`./gradlew compileDebugKotlin compileDebugJavaWithJavac` 通过；`read_lints` 0 错误；合并 manifest 已确认 `SystemForegroundService` 带 `android:foregroundServiceType="dataSync"`。
- 待真机回归：缺陷 1/2/4、接通后对方挂断不弹未接、接听不再转圈（均需抓 `RAYCALL` 确认）。
- 遗留 1：**缺陷 3**（一对一本机挂断对方未退）仅补了挂断链路日志，需对端 logcat + 服务端 `leaveCall(endCall=true)` 行为确认后再修。
- 遗留 2：**已修（2026-12-22）**：`CallNotificationActivity.bindFromIntent` 的 `RAYCALL` 日志不再打印完整 `User` 对象，改为仅输出非敏感的 `userId=${userBeingCalled?.userId} id=${userBeingCalled?.id}`，避免 token/pushToken/公钥落入 logcat。
- 遗留 3：缺陷 1/2/4 的“系统反复恢复前台通知”触发条件为静态推断，最终以真机 `RAYCALL` 日志为准。

---

## 十二、实施记录（v4）— 阶段 B 全量落地（已落地源码）

> 对应第六节「阶段 B」与 7.3 表，目标：锁屏/后台/弱网下建连健壮性，杜绝任何原因导致的「永久转圈」。均使用固定 TAG `"RAYCALL"`。

### 12.1 逐项落地对照（7.3 表）

| 7.3 项 | 文件 | 落地内容 |
|--------|------|----------|
| 文件1① session 校验 | `CallActivity` | v3 已落地：`joinRoomAndCall()` 校验 `holder.currentRoomToken == roomToken`；**`hangup()` 中清理 `session`/`currentRoomToken` 已于 2026-12-23 回退（见第十三节 P0）** |
| 文件1② CONNECTING 超时 | `CallActivity` | 新增 `CONNECTING_TIMEOUT = 30000`；`setCallState` 在 `CONNECTING`/`RECONNECTING` 挂超时 → `handleCallStateConnectingTimeout()` 弹错误并 `hangup(true,false)`；进入其他状态自动 `removeCallbacksAndMessages` 移除 |
| 文件1③ 统一错误处理 | `CallActivity` | 新增 `onCallSetupFailed(stage, e)`：`fetchSignalingSettings`/`checkCapabilities`/`joinRoom`/录制同意 `getRoom` 的 `onError` 统一提示并 `hangup(true,false)`（仅在未建立连接且非 LEAVING/OFFLINE 时） |
| 文件1④ 锁屏支持 | `CallBaseActivity` + Manifest | 父类 `onCreate` 已调 `dismissKeyguard()`；Manifest 两 Activity 补标准 `showWhenLocked`/`turnScreenOn` |
| 文件1⑤ 权限流程兜底 | `CallActivity` | `requestPermissionLauncher` 回调确保 `prepareCall()`；CONNECTING 超时提供最终兜底 |
| 文件1⑥ 恢复前台服务 | `CallActivity` + `CallForegroundService` | 解除 `CallForegroundService.start(...)` 注释并 `try/catch` 降级；`onStartCommand.startForeground` 加 `try/catch` + `stopSelf()` 降级 |
| 文件1⑦ capabilities 空安全 | `CallActivity` | `checkRecordingConsentAndInitiateCall`、`onResume` 的 `capabilities!!.spreedCapability!!` 改为安全调用，空时跳过录制同意直接 `initiateCall()` |
| 文件1⑧ 网络恢复重试 | `CallActivity` | `onMessageEvent(NetworkEvent)` 的 `NETWORK_CONNECTED` 分支：仍 `CONNECTING`/`RECONNECTING`/`OFFLINE` 时 `runOnUiThread { initiateCall() }` 并重新挂超时 |
| 文件1⑨ hello 重连 | `CallActivity` + `WebSocketInstance` | 见文件2②③ |
| 文件1⑩ 房间密码 | — | 未实施（来电通常无密码，且需 push/服务端配合，留待后续） |
| 文件2① 保留消息队列 | `WebSocketInstance` | `closeWebSocket()` 不再清空 `messagesQueue`，重连收到 hello 后补发 join |
| 文件2②③ 重连恢复 | `WebSocketInstance` + `CallActivity` | `processHelloMessage` 记录 `wasReconnecting`，重连后 post `WebSocketCommunicationEvent("helloReconnected")`；`CallActivity` 收到且仍 `CONNECTING` 时 `runOnUiThread { callOrJoinRoomViaWebSocket() }` 补发 join |
| 文件3①~④ | `CallNotificationActivity` | `pendingProceedToCall` 已有；`wakeUpScreen` 解锁失败补日志；空安全已在 v3 落地；**`onStop` 不再无条件取消通知**（与 4.2 状态机对齐，避免误 finish/横幅丢失） |
| 文件4 前台服务 | `CallForegroundService` | `startForeground` 异常降级（见文件1⑥） |
| 文件5 Manifest | `AndroidManifest.xml` | `showOnLockScreen` → `showWhenLocked`/`turnScreenOn`（`CallActivity`、`CallNotificationActivity`） |

### 12.2 验证

- `processClpsDebugMainManifest compileDebugKotlin compileDebugJavaWithJavac`：`BUILD SUCCESSFUL`；`read_lints` 无新增 error（仅既有 warning）。
- 待真机回归：锁屏/弱网接听、权限流程、网络恢复重连、重连补发 join，均抓 `RAYCALL` 确认。

### 12.3 剩余未实施（阶段 B 外或需外部依赖）

- 文件1⑩ 房间密码提示 + `createBundle` 补 `KEY_CONVERSATION_PASSWORD`（需 push/服务端配合）。
- 缺陷 3（一对一挂断对方未退）实际修复：需对端 logcat + 服务端 `leaveCall(endCall=true)` 行为确认。
- 遗留 2：`bindFromIntent` 敏感凭据日志精简 —— 已修（见 11.4 遗留 2）。
- 阶段 C（厂商通道/服务端/用户设置指引）：独立推进。

---

## 十三、实施记录（v5）— 2026-12-23 真机复现、P0 会话回归修复与 P1 信令断流自愈预案

> 状态：**T1、T2（P0）已落地源码；P1 仅记录方案，未实施，先观察 P0 真机效果。**
> P0 修正第十二节 12.1 及 11.2 中“`hangup()` 清空 `session`/`currentRoomToken` 作为双保险”的错误做法。

### 13.1 今日已落地修改

| 编号 | 文件 | 修改 | 状态 |
|------|------|------|------|
| T1 | `app/src/main/java/com/nextcloud/talk/webrtc/PeerConnectionWrapper.java` | 回退 2026-12-22 新增的 4 项自定义 RTC 配置 | 已回退 |
| T2（P0） | `app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt` | `hangup()` 不再清空 `ApplicationWideCurrentRoomHolder.session` / `currentRoomToken` | 已修，待真机回归 |

#### 13.1.1 T1：回退 RTCConfiguration 自定义项

- 已注释回退以下 4 项，仅保留既有的 `sdpSemantics = UNIFIED_PLAN` 和 `continualGatheringPolicy = GATHER_CONTINUALLY`：
  - `bundlePolicy = MAXBUNDLE`
  - `tcpCandidatePolicy = DISABLED`
  - `iceCandidatePoolSize = 2`
  - `presumeWritableWhenFullyRelayed = true`
- 原因：2026-12-23 11:02–11:03 的 Android 侧日志显示 Wi‑Fi 环境、当前自己的 publisher（`_ItE...`）DataChannel 已 OPEN 并能 `Sending`，失败点是服务端参与者列表中对端 Ctalk13 `inCall:0`，对端未入会；本轮失败与 Android RTC 参数无关，不再继续盲调 RTC 配置。
- TURN 下发的仍只有 `turn:turn.clpsgroup.com.cn:3478?transport=udp`，无 TCP/TLS TURN；这是后续真正出现“本机 publisher 一直 Queuing”时的独立排查项，不是本次根因。
- 注意：日志 `User-Agent` 只显示 `v30.4.12`，验证时必须确认安装的是回退后重新构建的 APK。

#### 13.1.2 T2（P0）：修复同房间连续来电被强制换 session 的回归

**问题现象**

- 同一一对一会话中，第一通来电接通并挂断后，对方再次来电，点击接听后一直停在 `CONNECTING`，无法接通。

**根因**

- v4 的 `hangup()` 新增了两句无条件清理（本次已删除）：

  ```kotlin
  ApplicationWideCurrentRoomHolder.getInstance().session = ""
  ApplicationWideCurrentRoomHolder.getInstance().currentRoomToken = ""
  ```

- 第一通挂断后 `ChatActivity` 仍在同一房间、WebSocket 仍绑定原房间会话；holder 被清空后，第二通来电在 `joinRoomAndCall()` 得到 `canReuseSession=false`，调用 `POST /participants/active` 申请新 Nextcloud session。
- Nextcloud 服务端认为同一登录态在房间已有会话，会删除旧会话（`RoomController.php:1984`，`leaveRoomAsSession(..., true)`），并通过信令后端发出 `disinvite`；本机旧 WebSocket 随机关闭，之后发出的 join 永远不会得到 `roomJoined`，流程走不到 `performCall()` / RTC。

**真机日志证据（2026-12-23 11:18–11:19，pid 13081，账号 Ctalk13）**

| 时间 | 事实 |
|------|------|
| 11:18:15.679 | 第一通 publisher `fkOVV...` ICE `CONNECTED` |
| 11:18:26.123 | 第一通到 `3ycgc...`（Ctalk16）的 subscriber ICE `CONNECTED`，并收到对方 `nickChanged/audioOn/speaking` DataChannel 消息 |
| 11:18:29.223 | 第一通由 Ctalk16 结束，本机正常挂断 |
| 11:18:52–54 | Ctalk16 发起第二通；本机收到 call push 并弹出来电通知 |
| 11:19:08.635 | `joinRoomAndCall session stale, reset holder holderRoom= roomToken=mppd98hf oldSession=` / `canReuseSession=false` |
| 11:19:08.788 | WebSocket 收到 `roomlist / disinvite / {"reason":"disinvited","roomid":"mppd98hf"}` |
| 11:19:08.791 | `WebSocketInstance onClosing : 1000 /` |
| 11:19:08.820–825 | `joinRoom` 返回新 session `i1+28rMv...` 并向正在关闭的 WS 发送 join |
| 之后 | 无 `roomJoined`、无 `performCall`、无新 PeerConnection；停在 `CONNECTING` |

**修复内容**

- 删除 `CallActivity.hangup()` 中清空 `holder.session` 和 `holder.currentRoomToken` 的两句及对应注释。
- 保留 `isInCall = false`、`isDialing = false`、`callParticipantSessionIds.clear()` 和 `hangupNetworkCalls()`。
- 保留 `joinRoomAndCall()` 的 `canReuseSession = holder.session.isNotEmpty() && holder.currentRoomToken == roomToken` 校验，用于跨房间场景。
- 房间会话生命周期交回 `ChatActivity`：用户真正离开聊天页且不在通话/拨号中时，`ChatActivity.onPause()` 的 `isNotInCall()` 分支已有 `ApplicationWideCurrentRoomHolder.getInstance().clear()`。

**修复后预期日志**

```text
joinRoomAndCall canReuseSession=true callSession=ffK2...
WS joinRoom ... sessionSame=true isConnected=true
（本地触发 roomJoined）
CallActivity onMessageEvent roomJoined ... match=true
performCall ... → JOINED → IN_CONVERSATION
```

不再出现第二通建立前的 `session stale`、`roomlist disinvite`、`onClosing : 1000`。旧版泄漏的 `Queuing data channel message ... fkOVV` 是历史 wrapper 的昵称定时器，不是该通连接状态判据。

**验证状态**

- `git diff --check -- app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt` 通过。
- 尚未执行完整 Gradle 构建和真机回归。
- 真机回归场景：同一聊天内“第一通接通 → 挂断 → 对方再次来电 → 接听”，连续 10～20 次；覆盖通话结束后停留聊天页、前后台切换、Wi‑Fi/移动网络切换。若仍复现，抓取 `RAYCALL`、`WebSocketInstance`、`PeerConnectionWrapper` 日志并检查是否出现 `disinvite` / `onClosing`。

### 13.2 P1：信令 WebSocket 断流自愈（计划，未实施）

**要修复的问题**

- 当前 `WebSocketInstance.onClosing()` 只打印日志，`onClosed()` 只置 `isConnected=false`，均不安排重连；只有 `onFailure()` 会走 `closeWebSocket()` 重连。
- 服务端正常关闭（例如 HPB 重启、信令会话被服务端移除或 idle close 的 `1000`）时，客户端会留在半关闭/已断开状态，后续 `joinRoom` 发出后等不到 `roomJoined`，表现为通话在 `CONNECTING` 一直转圈。
- 本次日志中的 `1000` 是 P0 的重复会话导致的；P1 是防御其他原因造成的信令断开，不能替代 P0。

**决定：先观察 P0，暂不实施 P1。** 仅当 P0 包已验证且仍出现“无 `disinvite` 强制换 session，但 WS `onClosing`/`onClosed`/`onFailure` 后不恢复”的卡住时，再落地 P1-A。

#### 13.2.1 P1-A：建议实现的最小闭环

| 编号 | 拟修改位置 | 具体内容 | 作用 |
|------|------------|----------|------|
| P1-1 | `WebSocketInstance.kt:367–379` | `onClosing` 按协议回 close 帧；`onClosing/onClosed/onFailure` 统一调用 `handleSocketDisconnected(webSocket, reason)`；只处理 `webSocket === internalWebSocket`，其余回调忽略 | 服务端正常关闭也能进入恢复流程；旧 socket 的迟到回调不会误伤新连接 |
| P1-2 | `WebSocketInstance.kt:123–144` 及 `restartWebSocket()` | 去掉回调线程内的 `sleep(1000)`；用 `Handler(Looper.getMainLooper()).postDelayed` 或单线程调度器安排 1 秒后重连；增加 `reconnectScheduled` / `connecting` 单实例标志；`onOpen` 校验当前 socket；重复触发只保留一个重连任务 | 不阻塞 OkHttp 线程；不会因 `onClosing/onClosed/onFailure/NetworkEvent` 重复创建多条 WebSocket |
| P1-3 | `WebSocketInstance.kt` 断线处理 | 断线时只把连接状态置为断开并释放当前 socket 引用，**不清** `resumeId`、`currentRoomToken`、`currentNormalBackendSession`、`messagesQueue`；`onClosing` 即置 `isConnected=false`，期间新消息进入队列，hello 后由现有 `processHelloMessage()` 补发 | 短暂断线可用 resume 恢复同一 session/room；CONNECTING 期间发出的 join 不会写进半关闭 socket 而丢失 |
| P1-4 | `CallActivity.kt:2033–2041` | `helloReconnected` 时补发 join 的条件从仅 `CONNECTING` 扩展为 `CONNECTING || RECONNECTING`（且 `!isConnectionEstablished`），并重算/延后 `CONNECTING_TIMEOUT` | hello 成功后自动重新 join，`roomJoined` 继续驱动 `performCall()`，不需用户退出重进 |
| P1-5 | `WebSocketInstance.kt` `sendBye()` / `"bye"` 分支 | 增加 `shouldReconnect`（或等价标记）；主动退出/`sendBye()`/收到服务端 `bye` 时置 false，统一断线处理不再调度重连 | 防止主动断开/退出后又被自动重连拉起，或服务端已拒绝时无限重试 |

**P1-A 刻意不改的部分**

- 不改 `RTCPeerConnection`、ICE restart、TURN、DataChannel；P1 只恢复信令控制面。
- 不在普通断线时清 `resumeId` 或 `messagesQueue`；仅在服务端返回 `no_such_session` / `bye` 时按既有逻辑处理。
- 已 `IN_CONVERSATION` 的通话若仅 WS 断开，不主动 `hangup` 或重建媒体；resume 成功则媒体连接继续。若 resume 失败且通话已建立，需要额外评估是否重建 joinCall/PeerConnection，不属于 P1-A。

#### 13.2.2 P1-B：后续可选增强（不属于本次补丁）

- 指数退避（例如 1/2/4/8/16/30 秒）和最大尝试次数，避免长期离线/过期 ticket 下的重连风暴。
- 连接前刷新 ticket；认证/权限类错误停止重试并让上层重新获取 `signaling/settings` 或重建 `WebSocketInstance`。
- `ChatActivity` 在 `no_such_session` 后重新获取会话并恢复房间订阅；P1-A 只覆盖通话建连阶段的恢复。

#### 13.2.3 P1 验证场景

| # | 场景 | 操作/注入 | 期望结果 |
|---|------|-----------|----------|
| V1 | 建连中服务端正常关闭 | `CONNECTING` 阶段让 HPB 发送 close 1000（或重启 HPB） | 1 秒内发起且只发起 1 条新连接；`hello` 正常；`helloReconnected` → 补发 join → `roomJoined ... match=true` → `performCall` 继续，最终 `IN_CONVERSATION` |
| V2 | 多回调去重 | 同一 socket 连续触发 `onClosing`、`onClosed`、`onFailure`，并叠加 `NetworkEvent.NETWORK_CONNECTED` | 仍只有 1 个重连任务、1 条活跃 WebSocket，日志可见单次重连 |
| V3 | 旧 socket 迟到回调 | 新 socket 已连上后，旧 socket 再回调 `onClosed/onFailure` | 因为 `ws !== internalWebSocket` 被忽略，新连接不受影响 |
| V4 | 断线期间上层发消息 | 关闭 WS 后模拟 `joinRoom` / 信令发送，再恢复连接 | 消息进入 `messagesQueue`；新连接 hello 后按顺序补发，不漏 join |
| V5 | 网络从无到有 | 飞行模式 → 恢复网络 | 离线期间不产生大量并发连接；网络恢复能更快重试并完成 hello/join |
| V6 | 主动退出/服务端 bye | 调用 `sendBye()` 或注入服务端 `"bye"` | 不自动重连、不出现后台重连循环 |
| V7 | 已入会且仅信令断开 | `IN_CONVERSATION` 时短暂断开 WS 后恢复 | resume 成功时媒体不断、信令事件恢复；若 `no_such_session`，记录现有局限，不把它误判为 P1-A 已验证 |
| V8 | 正常通话回归 | 呼出、来电、同房间连续来电、聊天页收发/房间事件 | 行为与 P0 版本一致，无新增重复连接、重复 join、额外挂断 |

建议日志过滤：

```text
adb -s <serial> logcat -v threadtime | findstr /i "RAYCALL WebSocketInstance PeerConnectionWrapper"
```

**当前结论**：今日只落地 T1（RTC 配置回退）和 T2（P0 会话清理回退）。P1 已记录为后续稳定化方案，暂不修改；先用 P0 包按 13.1.2 的场景连续验证，再依据是否仍出现无 `disinvite` 的 WS 断流决定是否实施 P1-A。

---

## 十四、实施记录（v6）— 2026-12-23 华为 P50 日志：旧 `LeaveRoomSuccessState` 重放导致会话被注销

> 状态：**A 修复已落地源码**；B（`no_such_room` 后重建 WS + 新 session）已评估，暂未实施。
> 本节更新对根因的认识：T2（P0）保留 session 的方向仍成立，但**仅保留 holder 不够**。第一通结束后 `ChatActivity` 回到前台时会把旧的 `LeaveRoomSuccessState` 再执行一次，主动把刚保留的会话从房间注销；第二通再复用该 session 就被服务端回 `no_such_room`。

### 14.1 新日志证据（2026-12-23 13:41–13:44，pid 13082，账号 Ctalk13）

| 时间 | 日志事实 | 结论 |
|---|---|---|
| 13:41:53.691 | `joinRoomAndCall canReuseSession=false ... oldSession=` | 第一通没有可复用 session，走 `/participants/active` 新申请 |
| 13:41:53.845 | 新 session `XfeGI9c7...`（下称 X） | 第一通 session 正常取得 |
| 13:41:54.022–54.731 | `roomJoined` → `performCall` → `IN_CONVERSATION`；publisher/subscriber 均 `ICE CONNECTED` | 第一通信令和媒体都成功 |
| 13:43:13.539 | 对端结束通话，本机 `hangup ... shutDownView=true` | 第一通正常结束，并非崩溃/RTC 失败 |
| **13:43:14.327** | `ChatActivity: method: leaveRoom#onNext`，随后 `sending 'leave room' via websocket` | **返回聊天页时重复执行旧离开结果，向 WS 发 leave** |
| 13:43:14.468–14.595 | 用 X 发 join 后收到 `roomid=""` 的 leave 确认，紧接着 `no_such_room` | X 已随 leave 失效 |
| 13:43:25.875 | 第二通 `joinRoomAndCall canReuseSession=true callSession=X...` | P0 的本地复用判断已生效 |
| 13:43:25.976 | `WS joinRoom ... curRoomToken= sessionSame=true` 后 `no_such_room` | 服务端不再接受 X；无 `roomJoined`、无 `performCall`、无新 PeerConnection |
| 13:43:55.389 | `handleCallStateConnectingTimeout status=CONNECTING -> hangup` | 客户端没处理 `no_such_room`，空等 30 秒超时 |
| 13:44:44.507–44.617 | 第三通再次 `canReuseSession=true`，再次 `no_such_room` | 失效是持久状态，不是偶发 |

补充判据：

- WS 全程 `isConnected=true`，没有 `onClosing`/`onClosed`/`onFailure`，也没有 11:19 那次的 `disinvite` / `roomSessionsRemoved`。
- 失败发生在大厅信令阶段，第二、三通都没到 `performCall()` / ICE，所以不是 RTC 参数或 TURN 问题。
- 服务端 `SignalingController::backendRoom()` 在按 session 找不到参与者时统一返回 `no_such_room`；这是通用的“找不到参与者”错误，不代表真的被移出邀请名单。

### 14.2 根因链（A）

1. `ChatViewModel.leaveRoom()` 成功后写入 `_leaveRoomViewState.value = LeaveRoomSuccessState(...)`。
2. `leaveRoomViewState` 是普通 `MutableLiveData`。`ChatActivity` 因进入通话页而停止观察后，回到前台 `onStart` 时 LiveData 会把它保存的最后一个 `LeaveRoomSuccessState` 再次投递给观察者。
3. 观察者再次发送 `joinRoomWithRoomTokenAndSession("", sessionIdAfterRoomJoined)`，即向 WS 发 `leave room`；服务端离开逻辑会删除该会话的 Session。
4. 此时 P0 保留的 holder 仍是 X。下一次 `CallActivity.joinRoomAndCall()` 只校验 holder 的 roomToken/session 非空且一致，于是 `canReuseSession=true`，但服务端已不认识 X，返回 `no_such_room`。
5. `WebSocketInstance.processErrorMessage()` 只处理 `no_such_session` 和 `hello_expected`，忽略 `no_such_room`；`CallActivity` 也没有对应兜底，最终等 `CONNECTING_TIMEOUT`。

### 14.3 A 修复内容（已落地，代码注释日期 `26/12/23`）

| 文件 | 修改 |
|------|------|
| `app/src/main/java/com/nextcloud/talk/chat/viewmodels/ChatViewModel.kt` | 新增 `consumeLeaveRoomResult()`：当状态为 `LeaveRoomSuccessState` 时复位为 `LeaveRoomStartState` |
| `app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt` | 处理 `LeaveRoomSuccessState` 时增加 holder 保留 session 的旧事件判断；每次处理后调用 `consumeLeaveRoomResult()` |

关键行为：

```kotlin
// ChatActivity.kt
val holder = ApplicationWideCurrentRoomHolder.getInstance()
if (holder.session.isNotEmpty() && holder.currentRoomToken == roomToken) {
    // holder 仍保留当前房间 session：属于返回聊天页时旧 LiveData 结果，不能再发 WS leave
    Log.d("RAYCALL", "ignore stale leaveRoom result, keep session for room=$roomToken")
} else {
    // 真正离开（onPause 已先 holder.clear）才执行原逻辑：WS leave、sessionIdAfterRoomJoined="0"、回调
}
chatViewModel.consumeLeaveRoomResult()
```

```kotlin
// ChatViewModel.kt
fun consumeLeaveRoomResult() {
    if (_leaveRoomViewState.value is LeaveRoomSuccessState) {
        _leaveRoomViewState.value = LeaveRoomStartState
    }
}
```

设计理由：

- **仅加一次性消费还不够完整**：如果旧 `LeaveRoomSuccessState` 是在 Activity 后台、观察者不活跃时产生，第一次回到前台仍会先投递一次。因此同时用 `holder.session` 保留状态作为业务 guard，拦住“通话结束后返回聊天页”的旧结果。
- 真正离开时 `ChatActivity.onPause()` 已先 `ApplicationWideCurrentRoomHolder.clear()`，所以 `holder.session` 为空，仍走原分支，不影响正常离开聊天页。
- 不改 `CallActivity.hangup()` 的 P0 逻辑，不清空 holder session；不改 WebSocket/RTC。

### 14.4 A 预期日志与回归项

期望第一通结束返回聊天页：

```text
ignore stale leaveRoom result, keep session for room=mppd98hf
```

不再出现：

```text
leaveRoom#onNext
sending 'leave room' via websocket
```

第二通期望：

```text
joinRoomAndCall canReuseSession=true callSession=X...
roomToken & session are unchanged. Joining locally without to send websocket message
onMessageEvent roomJoined ... match=true
performCall ...
JOINED -> IN_CONVERSATION -> ICE CONNECTED
```

真机回归：同一会话连续 10–20 次“接通 → 对方挂断 → 再来电”，覆盖停留聊天页、前后台切换、Wi‑Fi/移动网络切换；以及正常按返回离开聊天页时确保只 leave 一次。

### 14.5 B 评估（暂不实施）

B 目标：若未来仍收到 `no_such_room`，由 `WebSocketInstance` 上报 `roomError`，`CallActivity` 仅尝试一次“shutdown 旧 WS → 新建 WS → 清 holder → `/participants/active` 新 session → 新 WS join”。

- 评估风险：**中高**。涉及全局单例 WebSocket 的销毁/重建、旧 socket 回调隔离、signaling listener 重绑、复用当前 signaling ticket（可能过期）；影响面大于 A。
- 不能简单在旧 WS 上再次调 `/participants/active`；否则服务端删除旧 session 时仍可能触发 `roomSessionsRemoved` → `disinvite` → WS 关闭（第十三节的旧故障）。
- B 的价值是防御其它原因导致的 session 失效；A 已针对本次日志根因。建议先只上 A，确认无 `leave room` 重放后再决定是否增加 B 的错误事件与快速失败；不要 A/B 同时上，避免无法判断收益。

### 14.6 检查状态

- `git diff --check -- app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt app/src/main/java/com/nextcloud/talk/chat/viewmodels/ChatViewModel.kt`：通过。
- `.\gradlew.bat compileClpsDebugKotlin --console=plain`：`BUILD SUCCESSFUL`（仅既有 deprecation/unchecked/unnecessary `!!` 等 warning）。
- 尚未安装新 APK 做真机回归；需按 14.4 验证 `ignore stale leaveRoom result` 及第二通 `roomJoined → performCall`。

---

## 十五、当前修改整理与日志 TAG 统一（2026-12-23）

> 状态：A 修复（第十四节）和既有通话稳定性修改均在当前工作区；B 未实施。日志过滤 TAG 由 `RAYCALL261222` 统一改为 `RAYCALL`。
> 说明：本节“修改前”指当前 Git HEAD（本轮之前已提交的基线），不包含工作区里之前尚未提交的改动。P0 中间曾加入、随后从 `hangup()` 删除的 session 清理语句最终相对 HEAD 无差异，因此不产生 Git diff；其最终状态仍是“挂断不清空 holder”。

### 15.1 日志 TAG 统一

| 项目 | 修改前 | 修改后 |
|---|---|---|
| 通话日志 TAG | `"RAYCALL261222"` | `"RAYCALL"` |
| 过滤命令 | `adb logcat -s RAYCALL261222:D` | `adb logcat -s RAYCALL:D` |
| 多设备过滤 | `adb -s <serial> logcat -s RAYCALL261222:D` | `adb -s <serial> logcat -s RAYCALL:D` |
| PowerShell/Windows | `findstr /i "RAYCALL261222 ..."` | `findstr /i "RAYCALL ..."`（也能匹配历史旧 TAG） |

替换统计：源码 8 个文件共 55 处；计划文档 19 处字符串替换（`grep RAYCALL261222 app/src` 已为 0）。此前已经抓到的历史 logcat 仍显示旧字面量 `RAYCALL261222`；安装新 APK 后按 `RAYCALL` 过滤。

| 源码文件 | 替换次数 |
|---|---:|
| `CallActivity.kt` | 21 |
| `CallNotificationActivity.kt` | 10 |
| `NotificationWorker.kt` | 13 |
| `WebSocketInstance.kt` | 6 |
| `CJPushMessageReceiver.kt` | 2 |
| `ChatActivity.kt` | 1 |
| `CallForegroundService.kt` | 1 |
| `NotificationUtils.kt` | 1 |

### 15.2 当前工作区修改前后对比（`git diff`，源码 13 个文件）

| 文件 | 修改前 | 修改后 |
|---|---|---|
| `AndroidManifest.xml` | `CallActivity`、`CallNotificationActivity` 仅 `showOnLockScreen=true`；无 WorkManager 前台服务类型声明 | 两 Activity 改为 `showWhenLocked=true` + `turnScreenOn=true`；合并声明 `SystemForegroundService` 为 `dataSync`，匹配 WorkManager 的 `ForegroundInfo` |
| `activities/CallActivity.kt` | `conversationUser.capabilities!!...` 直接解引用；首轮 `hello` 无 `oldResumeId` 时切 `RECONNECTING` 并重跑 `initiateCall`；未校验 holder 是否属于当前房间；onError 仅打日志/极少数 Snackbar | capability 为空直接继续建连并写日志；仅 `RECONNECTING` 才在无 `oldResumeId` 时挂断；新增 `joinRoomAndCall` 的 roomToken/session 复用校验；新增 `CONNECTING/RECONNECTING` 30s 超时、统一 `onCallSetupFailed` 退出转圈、`CONNECTING` 网络恢复重试、`helloReconnected` 补发 join、`roomJoined` token 匹配和全链路 `RAYCALL` 诊断日志 |
| `api/NcApi.java` | 无来电通知状态接口 | 新增 `GET /call/{token}/notification-state`，返回 `Observable<Response<ResponseBody>>`，用于响铃状态机区分 200/201/403/404 |
| `callnotification/CallNotificationActivity.kt` | 只处理 `onCreate` 的 intent；用 `intent.extras!!`、`userBeingCalled!!`；onStop 无条件取消来电通知；旧轮询 Runnable 不清理 | 新增 `onNewIntent`/`bindFromIntent` 处理 singleTask 复用并防旧 timestamp 误 finish；extras/user/capability 空值保护；补充头像/类型说明空值判断；保留 `answeredLocallyRoomToken` 标记；onStop 不再取消通知；清理 Handler/Runnable；关键点击/生命周期日志改 `RAYCALL` |
| `chat/ChatActivity.kt` | 收到任意 `LeaveRoomSuccessState` 都执行 leave；`CALL_JOINED/CALL_LEFT` 会猜测并改动 banner；通话结束不清来电通知 | A 修复：holder 仍保留当前房间 session 时忽略旧的 leave 结果，并调用 `consumeLeaveRoomResult()`；`CALL_JOINED/CALL_LEFT` 保持 banner 不变；`CALL_ENDED/MISSED/ENDED_EVERYONE` 时取消房间来电通知；日志改 `RAYCALL` |
| `chat/viewmodels/ChatViewModel.kt` | `LeaveRoomSuccessState` 写入 LiveData 后不复位 | 新增 `consumeLeaveRoomResult()`，处理后复位 `LeaveRoomStartState`，防止下次 `onStart` 重新投递 |
| `jobs/NotificationWorker.kt` | 主线程 RxJava 链取房间；来电横幅/前台服务复用通知；用 getPeersForCall 定时轮询、无统一状态机；接听后可能误弹未接；wake lock 为 2 分钟 full wake lock | `handleCallPushMessage` 工作线程同步取房间（120s 超时）+ 失败最小通知兜底；重置/记录本机已接听标记；响铃前台静默通知与来电横幅 ID 分离；PendingIntent/ extras 拆分；新增 5s×45s 响铃状态机（优先 `notification-state`，否则退化 `getPeersForCall`），本地已接听不弹未接；结束幂等；改为有时限 `PARTIAL_WAKE_LOCK`；全链路日志改 `RAYCALL` |
| `jpush/CJPushMessageReceiver.kt` | 每次 push 都 `enqueue(notificationWork)`，重发/多通道可能并发多个 Worker | 用 `(subject + signature).hashCode()` 生成 `nctalk_push_*` 唯一任务名，`enqueueUniqueWork(..., ExistingWorkPolicy.KEEP, ...)` 去重；TAG 改 `RAYCALL` |
| `services/CallForegroundService.kt` | `startForeground` 异常可直接崩溃 | `startForeground` 包 try/catch，异常记录 `RAYCALL` 日志并 `stopSelf()` 降级，不崩溃 |
| `utils/CapabilitiesUtil.kt` | `SpreedFeatures` 无来电通知状态能力 | 新增 `CALL_NOTIFICATION_STATE("call-notification-state-api")` |
| `utils/NotificationUtils.kt` | 无幂等通知渠道入口；无房间/全账户来电通知清理 | 新增 `ensureNotificationChannels()` 包装；新增 `cancelCallNotificationForRoom()`；新增跨账户扫描 `CALLS_V4` 且带 `KEY_ROOM_TOKEN` 的 `cancelAllIncomingCallNotifications()`；日志改 `RAYCALL` |
| `utils/singletons/ApplicationWideCurrentRoomHolder.java` | 只有 session/currentRoomToken/isInCall 等字段 | 新增 `answeredLocallyRoomToken` 字段、getter/setter，并在 `clear()` 中清空，阻止接听后误报未接 |
| `webrtc/WebSocketInstance.kt` | onFailure/closeWebSocket 时清空 `messagesQueue`；hello 仅发 `hello`；joinRoom 无请求前诊断日志 | 保留队列等待重连后 hello 补发；hello 记录 `wasReconnecting`，重连成功额外 post `helloReconnected`；补齐 joinRoom/roomJoined/error/hello 日志；TAG 改 `RAYCALL` |
| `.planning/PLAN-call-end-android-response.md` | 旧版计划（无第十四、十五节，TAG 仍为旧名） | 第十四节记录 A 根因/修复/验证；第十五节记录 TAG 统一及当前 13 个源码文件修改前后对比 |

### 15.3 本次验证

- `grep RAYCALL261222 app/src`：无匹配；源码 TAG 已统一 `RAYCALL`。
- `git diff --check -- app/src .planning/PLAN-call-end-android-response.md`：通过。
- `.\gradlew.bat compileClpsDebugKotlin --console=plain`：`BUILD SUCCESSFUL`（53 actionable tasks；仅有既有 deprecation/unchecked/unnecessary `!!` 等 warning）。
