# CLPS Talk Android 通话网络中断优化计划

- 日期：2026-12-23
- 状态：**计划稿 v1，仅新增本文档，不修改业务源码**
- 关联计划：`PLAN-call-end-android-response.md`（第十三、十四、十五节）
- 目标版本：CLPS Talk Android `v30.4.12` 之后版本
- 日志关键字：`RAYCALL`

---

## 一、结论摘要

1. 2026-12-23 16:19 与 16:35–16:36 两次现场日志表明，直接触发 P50 退出的是**本机 publisher 的 ICE 进入 `FAILED`**，随后客户端主动执行软挂断、`leaveCall` 收到 404、`onError` 调用 `finish()`。
2. 16:35:42 在本地 ICE `FAILED` **之前约 65 秒**，P50 已连续收到 8 次服务端 `client_not_found: No MCU client found to send message to`。这可能是更早的异常：P50 的 MCU publisher client 已在 HPB/MCU 侧不存在，也可能只是 P50 向刚离开的其它参与者发送残留信令。必须先查清目标 sessionId。
3. 当前不能把根因定性为“共享 Wi‑Fi 整体断开”：
   - K70 在同一 Wi‑Fi 下仍保持在通话中；
   - P50 的 WebSocket 能持续收到服务端错误，后续 `isConnected=true`；
   - 16:36:48 的 `no_such_room` 是 P50 用旧 session 重新 join 的业务错误，不是 Wi‑Fi 恢复提示。
4. 但也不能完全排除 **P50 单机 Wi‑Fi/媒体链路瞬断**：P50 仅使用 Wi‑Fi、没有蜂窝备份；即使路由器/K70 一直正常，P50 本身仍可能短暂失去 5GHz 链路、发生漫游或收发暂停。用户看到的绿色“网络恢复”提示说明第一起事件期间确实发生过网络断开后恢复，但不能证明是全员共享网络中断。
5. **可以确定的是客户端放大了故障**：第一次 publisher ICE `FAILED` 就清 `resumeId`、销毁全部 PeerConnection、移除参与者并发 `leaveCall`；404 又无条件 `finish()`；随后聊天页用旧 session 重新 join 收到 `no_such_room`；Activity 销毁时再次 `hangup(true)`，把状态改成 `LEAVING` 并发出第二次 404。网络只短暂抖动，客户端却完成了不可逆退出。

**当前最需要回答的问题不是“是否与网络有关”，而是：**

> 16:35:42 HPB/MCU 为什么已经找不到某个 MCU client？这个 client 是 P50 自己的 publisher，还是已经离开的电脑端？

---

## 二、现场证据

### 2.1 用户环境与现象

- P50 仅连接 Wi‑Fi，没有蜂窝数据备份。
- 通话中 P50 自动退出，回到聊天页后输入框出现绿色“网络恢复”提示。
- 电脑网页版此前也退出通话，页面停留在“等待其他人加入通话”。
- 后续一次现场中只有 K70 与 P50 在视频，P50 约两分钟后退出；最终只有 K70 留在通话中。
- 三个设备处于同一个 Wi‑Fi 网络。
- 后续通话是群组通话：`isOneToOneConversation=false`、`isModerator=false`、`roomToken=imfpbbdx`。

> “同一 Wi‑Fi”不等于同频段、同一 AP、同一信号质量；K70 存活只能说明共享出口没有整体中断，不能排除 P50 单机链路问题。

### 2.2 第一次日志（16:19:07）

```text
16:19:07.269 CallActivity setCallState PUBLISHER_FAILED -> LEAVING roomToken=imfpbbdx
16:19:07.336 leaveCall request ... /call/imfpbbdx
16:19:07.478 leaveCall onError HTTP 404
```

判断：

- `PUBLISHER_FAILED -> LEAVING` 不是 ICE `FAILED` 分支直接产生的；该分支调用 `hangup(false,false)`，不会设置 `LEAVING`。说明后面还有一次硬挂断/销毁清理。
- 404 是 `leaveCall` 的结果，不是最早的根因。

### 2.3 第二次日志（16:35:42–16:36:49）

```text
16:35:42.997–43.020  8 次 WS processErrorMessage:
                     {"code":"client_not_found","message":"No MCU client found to send message to."}
16:36:47.387         setCallState IN_CONVERSATION -> PUBLISHER_FAILED roomToken=imfpbbdx
16:36:47.387         hangup shutDownView=false endCallForAll=false ... roomToken=imfpbbdx
16:36:48.065         leaveCall onError HTTP 404
16:36:48.257         WS joinRoom roomToken=imfpbbdx curRoomToken= sessionSame=false isConnected=true
16:36:48.371         WS processErrorMessage: no_such_room
16:36:48.951         hangup shutDownView=true endCallForAll=false ... roomToken=imfpbbdx
16:36:48.951         CallActivity setCallState PUBLISHER_FAILED -> LEAVING roomToken=imfpbbdx
16:36:49.023         leaveCall request ... /call/imfpbbdx
16:36:49.136         leaveCall onError HTTP 404
```

另外有 `PROCESS STARTED/ENDED (12673)`，只能说明出现了一次新进程启动/结束，不能直接关联到 pid 1075 的通话状态，先不作为根因证据。

### 2.4 第二次日志的因果解释

1. `client_not_found` 是 **WebSocket 层服务端应用错误**，由 HPB/MCU 返回，不是本地 ICE 状态，也不是 HTTP 404。
2. 8 次错误发生在 23ms 内，像一次批量信令发送产生的错误，早于本地 `PUBLISHER_FAILED` 约 65 秒。
3. P50 的 publisher 使用 `webSocketClient.sessionId` 作为自身 `PeerConnectionWrapper` 的 sessionId；publisher 的 offer/answer/candidate 信令 `to` 指向该 sessionId。若这 8 条的 `to` 是 P50 自己的 sessionId，则代表 **HPB 在 16:35:42 就已经找不到 P50 的 MCU publisher client**。
4. 如果这 8 条的 `to` 是刚退出的电脑端或其它参与者，则它们只是对失效对端发残留信令的噪声，和 P50 在 16:36:47 的失败未必相关。
5. 16:36:47 本地 publisher ICE `FAILED` 后：
   - 当前代码设置 `PUBLISHER_FAILED`；
   - `clearResumeId()`；
   - `hangup(false,false)`：销毁 PeerConnection、移除参与者、`holder.isInCall=false`、发第一次 `leaveCall`；
   - 服务端回 404，登录仍有效（否则不会是带 OCS 语义的 404）；
   - `onError` 无条件 `finish()`。
6. `finish()` 后 `ChatActivity` 在前台开始恢复：
   - 16:36:48.257 的 `joinRoom curRoomToken=` 说明 WS 本地房间状态已空；
   - `sessionSame=false` 说明所提供的 session 与 WS 当前记录不一致；
   - 16:36:48.371 返回 `no_such_room`：旧 session 已无法用于重新绑定房间。
7. 16:36:48.951 的第二次 `hangup(shutDownView=true)` 与 `finish()` 后旧 `CallActivity.onDestroy()` 的清理链高度吻合：
   ```kotlin
   if (currentCallStatus !== CallStatus.LEAVING) {
       hangup(true, false)
   }
   ```
   此时状态还是 `PUBLISHER_FAILED`，因此 onDestroy 设置 `LEAVING` 并再次 `leaveCall`，再次得到 404。**这不是新的远端挂断事件，而是客户端重复清理。**

---

## 三、可能性与验证方法

| 编号 | 可能性 | 当前判断 | 支持证据 | 还需要验证 |
|---|---|---|---|---|
| H1 | P50 自身 Wi‑Fi 短暂中断/重关联导致 MCU publisher 被移除 | **高** | P50 仅 Wi‑Fi；用户看到绿色“网络恢复”；`client_not_found` 早于本地 FAILED；WebRTC ICE 只报告媒体连接失败 | 16:35:35–16:35:45 的 NetworkMonitor、Wi‑Fi RSSI、`NetworkEvent`、Wi‑Fi disconnect、本地信令 `to` |
| H2 | HPB/MCU/Janus 侧先丢失 P50 publisher client | **高，不能排除** | `client_not_found` 明确是服务器找不到 MCU client；WebSocket 仍可收发；本地 ICE 晚 65 秒才失败 | HPB/Janus 侧 publisher 解除注册时间、原因、sessionId；是否收到 P50 网络失联超时 |
| H3 | 8 次 `client_not_found` 只是电脑端退出后的残留信令，与 P50 无关 | **中** | 同一时间有电脑网页版退出过；P50 给失效参与者发信令也会收到该错误 | 电脑端精确退出时间；P50 发送信令的 `type/to/roomType` 与错误时序 |
| H4 | 三台设备共享 Wi‑Fi/路由器整体瞬断 | **低** | 只看 P50 首次现象似乎可能；但 K70 全程仍在，WS 未整体断开 | K70、电脑、路由器日志；同一时段是否有全网中断 |
| H5 | 对端用户主动挂断或服务端正常结束会议 | **低** | 目前无 `participants incall=0` / `call_ended`；K70 仍留在通话；第二次 `LEAVING` 可由 onDestroy 解释 | 服务端 participant/call 日志、K70 通话状态 |
| H6 | 客户端故障处理策略把可恢复网络错误放大成退出 | **确定存在** | 第一次 ICE FAILED 立即拆连接；404 无条件 finish；旧 session 重 join 得 no_such_room；onDestroy 二次 hangup | 修复后回归验证 |
| H7 | RTC 配置/编解码/H264 导致 | **低（当前无证据）** | 失败形态是 ICE FAILED，不是 SDP 协商失败；同一配置 K70 正常 | 暂不调参，避免再次盲调 RTC |

**如果 H1/H2 成立，则 P50 的 Wi‑Fi/媒体通路是触发条件，客户端处理是放大器；如果 H3 成立，则 `client_not_found` 是噪声，真正最早的异常是 16:36:47 本地 ICE FAILED。**

---

## 四、当前代码问题清单

文件：`app/src/main/java/com/nextcloud/talk/activities/CallActivity.kt`

| 编号 | 位置/行为 | 问题 |
|---|---|---|
| D1 | `CallActivitySelfPeerConnectionObserver.onIceConnectionStateChanged`：`FAILED` 时 `setCallState(PUBLISHER_FAILED)` + `clearResumeId()` + `hangup(false,false)` | 第一次 publisher ICE FAILED 就不可逆销毁媒体，没有宽限期，也没尝试 `restartIce()` |
| D2 | `hangup(false,false)` 内清 participant、holder `isInCall=false`、发 `leaveCall` | 本意是“软恢复”，实际已经把本机从通话中拆掉；之后只靠 HTTP `onNext` 重新 `initiateCall()`，链路非常脆弱 |
| D3 | `leaveCall.onError` 无条件 `finish()` | 软恢复路径遇到 404/网络错误即退出；404 很可能是“已经不在通话中”的幂等结果，不是致命错误 |
| D4 | `onCallSetupFailed()` 条件是 `!isConnectionEstablished` | `PUBLISHER_FAILED`/`RECONNECTING` 时 `isConnectionEstablished` 也为 false，并发旧请求失败可把软恢复覆盖成硬 `hangup(true)` → `LEAVING` |
| D5 | `handleCallParticipantsChanged()` 的 self-not-in-call / 1:1 left 分支未排除 `PUBLISHER_FAILED` | 服务端状态更新可能在本机软恢复时触发硬挂断 |
| D6 | `NETWORK_CONNECTED` 只重试 `CONNECTING`/`RECONNECTING`/`OFFLINE`，不含 `PUBLISHER_FAILED` | P50 Wi‑Fi 恢复后，`CallActivity` 不会据此恢复 publisher；而 ChatActivity 的绿色提示已经出现 |
| D7 | `hangup(false,false)` 后 holder/session 仍是旧 X；404 后旧 session 已经失效 | 即便改成“404 不 finish、继续 initiateCall”，仍可能复用 X，出现 16:36:48 的 `no_such_room` |
| D8 | `onDestroy` 在状态非 `LEAVING` 时再次 `hangup(true)` | 第一次 `leaveCall.onError -> finish` 后，onDestroy 会再次硬挂断/发第二次 404、设置 `LEAVING`，造成重复清理和日志误判 |
| D9 | `client_not_found` 只打印 error；发送信令无 `type/to` 日志 | 无法定位是 P50 自己的 MCU publisher 丢失，还是向已离开的参与者发残留信令 |
| D10 | `PeerConnectionWrapper` 没有暴露 ICE restart 方法 | 无法在短时断网时尝试恢复现有 publisher，只能整通退出重来 |

---

## 五、优化目标与非目标

### 目标

1. 网络短暂中断不得自动退出通话；至少进入明确的 `RECONNECTING/OFFLINE` 并在网络恢复后自动重试。
2. 软恢复不被重复清理、并发回调、旧请求或 `onDestroy` 覆盖为 `LEAVING`。
3. 404、`no_such_room` 等“服务端状态已前进/已失效”的结果可以触发重建会话，但不得直接结束 Activity。
4. 真正结束时（用户挂断、服务端 end call、超过最大恢复时间）仍能可靠退出且只清理一次。
5. 日志可以回答：为什么失败、谁调用 hangup、最后发给哪个 MCU client、是网络断还是 MCU client 丢失。

### 非目标（本轮先不做）

- 不改 STUN/TURN 配置、不恢复 T1 那 4 项 RTCConfiguration 自定义项；
- 不把 WiFi-only 设备强制切成蜂窝；
- 不通过放宽 socket 超时掩盖 MCU/服务端问题；
- 不在没有 HPB/Janus 日志前修改服务端；
- 不把 WebSocket 全局重连 P1 与本文档的 publisher 恢复混成一个补丁。

---

## 六、分阶段实施方案

建议四个独立阶段，分别提交、分别真机验证。

**以下均为候选参考代码，当前尚未落地；实施前仍需根据补抓日志确认 H1/H2/H3。**

### 阶段 0：只补观测，不改行为（低风险）

#### 0.1 记录发送信令的目标和类型

文件：`WebSocketInstance.kt`，`sendCallMessage()`：

```kotlin
private fun sendCallMessage(ncSignalingMessage: NCSignalingMessage) {
    Log.d(
        "RAYCALL",
        "WS send signaling type=${ncSignalingMessage.type} to=${ncSignalingMessage.to} " +
            "roomType=${ncSignalingMessage.roomType} currentRoomToken=$currentRoomToken " +
            "normalBackendSession=${currentNormalBackendSession == null}"
    )
    try {
        val message = LoganSquare.serialize(
            webSocketConnectionHelper.getAssembledCallMessageModel(ncSignalingMessage)
        )
        sendMessage(message)
    } catch (e: IOException) {
        Log.e(TAG, "Failed to serialize signaling message", e)
    }
}
```

要求：不用输出完整 session/ticket；`to` 可打印前 8 位 + hash，避免日志泄漏完整凭证。

#### 0.2 记录 publisher ICE 全过程

`CallActivitySelfPeerConnectionObserver.onIceConnectionStateChanged()` 目前仅处理 `FAILED`。建议至少改为：

```kotlin
override fun onIceConnectionStateChanged(iceConnectionState: IceConnectionState) {
    runOnUiThread {
        Log.d(
            "RAYCALL",
            "self publisher ICE state=$iceConnectionState status=$currentCallStatus " +
                "callSessionHash=${callSession?.hashCode()} wsSessionHash=${webSocketClient?.sessionId?.hashCode()}"
        )

        if (iceConnectionState == IceConnectionState.FAILED) {
            // 原行为先保留，仅加日志；确认根因后再在 P0/P1 中改行为
            setCallState(CallStatus.PUBLISHER_FAILED)
            webSocketClient!!.clearResumeId()
            hangup(false, false)
        }
    }
}
```

#### 0.3 `hangup()` 记录调用来源

当前日志只有 `shutDownView/endCallForAll`，无法知道谁调用。建议加有界的调用栈摘要：

```kotlin
private fun hangup(shutDownView: Boolean, endCallForAll: Boolean) {
    val caller = Throwable().stackTrace
        .firstOrNull { it.className == CallActivity::class.java.name && it.methodName != "hangup" }
        ?.methodName ?: "unknown"

    Log.d(
        "RAYCALL",
        "hangup caller=$caller shutDownView=$shutDownView endCallForAll=$endCallForAll " +
            "status=$currentCallStatus roomToken=$roomToken"
    )
    // 后续原代码
}
```

#### 阶段 0 验收

- 16:35:42 类型的错误能对应到具体 `type/to/roomType`；
- 能看到 `CONNECTED -> DISCONNECTED -> FAILED` 的完整顺序；
- 能看到 `hangup` 的调用来源（onDestroy / participant / user / recovery timeout）。

---

### 阶段 1（P0）：止血，禁止软恢复自动退出（低风险，建议最先落地）

核心原则：**网络中断后先保留 Activity 和恢复机会，不能因为 404/旧 session 直接 `finish()`。**

#### 1.1 增加软恢复重试 Handler 和恢复清理函数

`CallActivity.kt` 字段：

```kotlin
private val softRecoveryRetryHandler = Handler(Looper.getMainLooper())
```

新增方法：

```kotlin
private fun invalidateLocalRoomSessionForRecovery() {
    val holder = ApplicationWideCurrentRoomHolder.getInstance()

    Log.w(
        "RAYCALL",
        "invalidate local room session for recovery oldSessionHash=${holder.session.hashCode()} " +
            "oldRoom=${holder.currentRoomToken} roomToken=$roomToken"
    )

    holder.session = ""
    holder.currentRoomToken = roomToken.orEmpty()
    callSession = ""
}
```

#### 1.2 `hangup()` 开头清理软重试

```kotlin
private fun hangup(shutDownView: Boolean, endCallForAll: Boolean) {
    softRecoveryRetryHandler.removeCallbacksAndMessages(null)

    Log.d(
        "RAYCALL",
        "hangup shutDownView=$shutDownView endCallForAll=$endCallForAll " +
            "isOneToOneConversation=$isOneToOneConversation isModerator=$isModerator roomToken=$roomToken"
    )

    // 原逻辑后续保持不变
}
```

#### 1.3 `onCallSetupFailed()` 只在初始 CONNECTING 硬退出

```kotlin
private fun onCallSetupFailed(stage: String, e: Throwable) {
    Log.e("RAYCALL", "onCallSetupFailed stage=$stage status=$currentCallStatus", e)

    runOnUiThread {
        when {
            currentCallStatus === CallStatus.LEAVING ||
                currentCallStatus === CallStatus.OFFLINE -> {
                Log.w("RAYCALL", "ignore setup failure after leaving/offline stage=$stage")
            }

            isConnectionEstablished -> {
                Log.w("RAYCALL", "ignore setup failure after established stage=$stage")
            }

            currentCallStatus === CallStatus.PUBLISHER_FAILED ||
                currentCallStatus === CallStatus.RECONNECTING -> {
                Log.w("RAYCALL", "setup failed during recovery stage=$stage -> OFFLINE")
                setCallState(CallStatus.OFFLINE)
            }

            else -> {
                Snackbar.make(binding!!.root, R.string.nc_common_error_sorry, Snackbar.LENGTH_LONG).show()
                hangup(shutDownView = true, endCallForAll = false)
            }
        }
    }
}
```

#### 1.4 `leaveCall.onError`：404 清旧 session 后重试，不 finish

```kotlin
override fun onError(e: Throwable) {
    Log.e("RAYCALL", "leaveCall onError endCall=$endCall", e)

    val softRecovering = !shutDownView &&
        (currentCallStatus === CallStatus.PUBLISHER_FAILED ||
            currentCallStatus === CallStatus.RECONNECTING)

    if (softRecovering) {
        val httpCode = (e as? retrofit2.HttpException)?.code()
        Log.w(
            "RAYCALL",
            "leaveCall failed during soft recovery httpCode=$httpCode, keep Activity and retry"
        )

        // 404 表明服务端已经不认旧 session；继续用旧 X 会得到 no_such_room。
        if (httpCode == 404) {
            invalidateLocalRoomSessionForRecovery()
        }

        softRecoveryRetryHandler.postDelayed({
            if (currentCallStatus === CallStatus.PUBLISHER_FAILED ||
                currentCallStatus === CallStatus.RECONNECTING
            ) {
                Log.d("RAYCALL", "retry initiateCall after soft leaveCall failure")
                initiateCall()
            }
        }, SOFT_RECOVERY_RETRY_DELAY_MS)
        return
    }

    Log.w(TAG, "Something went wrong when leaving the call", e)
    finish()
}
```

companion 常量：

```kotlin
private const val SOFT_RECOVERY_RETRY_DELAY_MS: Long = 1000L
```

> 这里只对 404 清旧 session。其它网络错误保留 session，等网络恢复后再判断；不要在未确认服务端删除 session 时主动换 X。

#### 1.5 `PUBLISHER_FAILED` 期间屏蔽 participant 触发的硬挂断

`handleCallParticipantsChanged()`：

```kotlin
if (!isSelfInCall &&
    currentCallStatus !== CallStatus.LEAVING &&
    currentCallStatus !== CallStatus.PUBLISHER_FAILED &&
    ApplicationWideCurrentRoomHolder.getInstance().isInCall
) {
    Log.d(TAG, "Most probably a moderator ended the call for all.")
    hangup(shutDownView = true, endCallForAll = false)
    return
}

if (isOneToOneConversation &&
    left.isNotEmpty() &&
    currentCallStatus !== CallStatus.PUBLISHER_FAILED
) {
    // 原一对一 left 逻辑
}
```

`onCallEndedForAll()` 不屏蔽：它代表服务端真的结束了会议，应正常退出。

#### 1.6 `onDestroy` 不重复硬挂断已进入 finish 清理的 Activity

增加一个终态/清理标记，避免 `onError -> finish()` 后 `onDestroy` 又 `hangup(true)` 造成 `LEAVING` 和第二次 404：

```kotlin
private var callCleanupRequested = false
```

在 `finish()` 前的错误清理路径设置，例如 `leaveCall.onError` 的硬退出分支：

```kotlin
callCleanupRequested = true
finish()
```

`onDestroy()`：

```kotlin
if (!callCleanupRequested && currentCallStatus !== CallStatus.LEAVING) {
    hangup(true, false)
}
```

> 若采用该标记，需同时审计其它 `finish()` 调用点，避免漏设导致正常退出不清理；也可以改用显式 `markHardHangupStarted()` 替代。

#### 阶段 1 验收

- `leaveCall` 404 时不再直接回到聊天页，也不 `finish()`；
- 一次软恢复失败最多触发一次重试，不出现重复 `leaveCall`；
- 不出现 `PUBLISHER_FAILED -> LEAVING` 的 onDestroy 二次清理；
- 网络恢复后重新获取 session 并 join，不再复用已失效 X。

---

### 阶段 2（P1）：publisher ICE restart + 5 秒宽限（中风险）

**适用条件：** 日志确认本地 ICE 先 `DISCONNECTED -> FAILED`，而 HPB 侧 P50 publisher client 仍存在，或 `client_not_found` 是噪声。

**不适用：** `client_not_found` 已证明 MCU 侧 P50 publisher 被移除；此时 restartIce 无效，应直接走阶段 3 重建。

#### 2.1 `PeerConnectionWrapper.java` 增加 restartIce

当前依赖 `android-talk-webrtc:132.6834.0` 的 `PeerConnection` 已提供 `restartIce()`。

```java
public synchronized boolean restartIce() {
    PeerConnection current = peerConnection;
    if (current == null) {
        return false;
    }

    try {
        current.restartIce();
        current.createOffer(sdpObserver, mediaConstraints);
        return true;
    } catch (RuntimeException e) {
        Log.e(TAG, "Failed to restart ICE", e);
        return false;
    }
}
```

#### 2.2 `CallActivity.kt` 增加恢复状态

```kotlin
private var publisherIceRecoveryPending = false
private var callStatusBeforePublisherFailure: CallStatus? = null
```

复用阶段 1 的 `softRecoveryRetryHandler`。

`hangup()` 开头补充：

```kotlin
publisherIceRecoveryPending = false
callStatusBeforePublisherFailure = null
softRecoveryRetryHandler.removeCallbacksAndMessages(null)
```

#### 2.3 替换 publisher ICE observer

```kotlin
private inner class CallActivitySelfPeerConnectionObserver : PeerConnectionObserver {
    override fun onStreamAdded(mediaStream: MediaStream) {
        // unused atm
    }

    override fun onStreamRemoved(mediaStream: MediaStream) {
        // unused atm
    }

    override fun onIceConnectionStateChanged(iceConnectionState: IceConnectionState) {
        runOnUiThread {
            Log.d(
                "RAYCALL",
                "self publisher ICE state=$iceConnectionState status=$currentCallStatus"
            )

            when (iceConnectionState) {
                IceConnectionState.CONNECTED,
                IceConnectionState.COMPLETED -> onPublisherIceConnected()
                IceConnectionState.FAILED -> onPublisherIceFailed()
                IceConnectionState.DISCONNECTED -> {
                    Log.w("RAYCALL", "publisher ICE DISCONNECTED, wait for recovery")
                }
                else -> Unit
            }
        }
    }
}
```

#### 2.4 恢复方法

```kotlin
private fun onPublisherIceFailed() {
    if (currentCallStatus === CallStatus.LEAVING ||
        currentCallStatus === CallStatus.OFFLINE
    ) {
        return
    }

    if (currentCallStatus !== CallStatus.IN_CONVERSATION &&
        currentCallStatus !== CallStatus.JOINED
    ) {
        Log.w("RAYCALL", "ignore publisher ICE FAILED in status=$currentCallStatus")
        return
    }

    if (publisherIceRecoveryPending ||
        currentCallStatus === CallStatus.PUBLISHER_FAILED
    ) {
        Log.w("RAYCALL", "publisher ICE FAILED duplicate, recovery already pending")
        return
    }

    callStatusBeforePublisherFailure = currentCallStatus
    publisherIceRecoveryPending = true

    Log.w("RAYCALL", "publisher ICE FAILED, try ICE restart")
    setCallState(CallStatus.PUBLISHER_FAILED)

    var restarted = false
    for (wrapper in peerConnectionWrapperList) {
        if (wrapper.isMCUPublisher && wrapper.restartIce()) {
            restarted = true
        }
    }

    if (!restarted) {
        Log.e("RAYCALL", "no publisher PeerConnection restarted ICE -> soft reconnect")
        publisherIceRecoveryPending = false
        callStatusBeforePublisherFailure = null
        webSocketClient?.clearResumeId()
        hangup(shutDownView = false, endCallForAll = false)
        return
    }

    softRecoveryRetryHandler.postDelayed({
        if (!publisherIceRecoveryPending ||
            currentCallStatus !== CallStatus.PUBLISHER_FAILED
        ) {
            return@postDelayed
        }

        Log.e("RAYCALL", "publisher ICE recovery timeout -> soft reconnect")
        publisherIceRecoveryPending = false
        callStatusBeforePublisherFailure = null
        webSocketClient?.clearResumeId()
        hangup(shutDownView = false, endCallForAll = false)
    }, PUBLISHER_ICE_RECOVERY_TIMEOUT_MS)
}

private fun onPublisherIceConnected() {
    if (!publisherIceRecoveryPending) {
        return
    }

    val restoreStatus = callStatusBeforePublisherFailure
    publisherIceRecoveryPending = false
    callStatusBeforePublisherFailure = null
    softRecoveryRetryHandler.removeCallbacksAndMessages(null)

    Log.w("RAYCALL", "publisher ICE recovered -> restoreStatus=$restoreStatus")
    if (currentCallStatus === CallStatus.PUBLISHER_FAILED && restoreStatus != null) {
        setCallState(restoreStatus)
    }
}
```

companion 常量：

```kotlin
private const val PUBLISHER_ICE_RECOVERY_TIMEOUT_MS: Long = 5000L
```

#### 阶段 2 验收

- P50 仅断 WiFi 2–3 秒：先出现 DISCONNECTED，不立即拆连接；ICE restart 后 CONNECTED，状态回到 IN_CONVERSATION；
- 连续多个 FAILED 只重启一次；
- 宽限超时才执行一次软恢复；
- 若 HPB 返回 `client_not_found` 指向 P50 自己，说明 MCU 侧的 publisher 已丢失，不依赖本阶段的 ICE restart，直接进入阶段 3。

---

### 阶段 3（P2）：publisher client 已丢失时受控重建

如果 HPB/Janus 日志确认 16:35:42 已经移除了 P50 的 MCU publisher（或阶段 2 宽限后仍失败），需要重新注册，而不是只 restart ICE：

1. **停止旧恢复链路**：`publisherIceRecoveryPending=false`，取消 recovery/timer。
2. **旧 WS 不能继续复用旧房间状态**：
   - 旧 WS 仍在已失效 session 上；直接复用可能 `no_such_room`；
   - 若服务端仍有旧 session，再次 `/participants/active` 会触发 `roomSessionsRemoved`/`disinvite`，把 WS 关闭。
3. **受控清理旧 WS**：
   - `WebSocketInstance.shutdown()`：置 `shuttingDown=true`、清内部 socket/resumeId/currentRoomToken/currentNormalBackendSession/messagesQueue、取消旧 socket、取消 EventBus 注册；
   - `onOpen/onFailure/restartWebSocket` 对 `shuttingDown` 直接返回，避免旧 socket 被取消时又重连；
   - `WebSocketConnectionHelper.invalidateExternalSignalingInstanceForUserEntity(userId)` 从 map 移除并调用 shutdown。
4. **重建 WS 实例与绑定**：
   - 用当前 `externalSignalingServer.externalSignalingTicket` 重新 `getExternalSignalingInstanceForServer`（ticket 过期则重新拉 signaling/settings）；
   - `CallActivity.bindWebSocketClient(newClient)` 重新绑定 signaling listener/sender/hasMCU/messageSender。
5. **清旧房间 session**：
   ```kotlin
   val holder = ApplicationWideCurrentRoomHolder.getInstance()
   holder.session = ""
   holder.currentRoomToken = roomToken.orEmpty()
   callSession = ""
   ```
6. **重新申请并加入**：
   - `joinRoomAndCall()` → `POST /participants/active` 新 session Y；
   - 新 WS `hello` → `joinRoom(Y)` → `roomJoined` → `performCall` → `IN_CONVERSATION`；
   - 新 WS 未 hello 时 join 进入现有 `messagesQueue`，hello 后补发。
7. **只自动尝试一次**：`rawRecoveryAttempted` 防止 `client_not_found`/`no_such_room` 循环；第二次失败进入明确错误态/让用户重试，不无限重建。

阶段 3 是全局单例 WebSocket 生命周期改动，风险中高，应在阶段 1 验证后单独提交。现有主计划第十四节 14.5 已记录 B 方案的风险提示。

---

## 七、验证矩阵

| # | 场景 | 操作 | 预期 |
|---|---|---|---|
| V1 | 正常群组视频通话 | K70、P50 同 Wi‑Fi 通话 10 分钟 | 无自动退出、无额外 RESTART/LEAVE |
| V2 | P50 短时 Wi‑Fi 中断 | 仅关闭 P50 Wi‑Fi 2–3 秒再开 | 不退出；状态经历 RECONNECTING/OFFLINE；ICE 恢复或受控重 join；最终回到 IN_CONVERSATION |
| V3 | P50 较长 Wi‑Fi 中断 | P50 Wi‑Fi 关闭 10–20 秒 | 不自动 finish；保持 Activity/等待；恢复后一次新 session join；其他参与者不被打扰 |
| V4 | leaveCall 404 | P50 断网后服务端回 404 | P0 不 finish；清旧 session；重新申请 Y；不出现 no_such_room |
| V5 | `client_not_found` 指自己 | 服务端丢 P50 MCU client | 进入受控重建 P2；不要只 restartIce 空转；不要无限重建 |
| V6 | `client_not_found` 指已离开参与者 | 第三设备退出后 P50 发残留信令 | 仅噪声，不影响 P50/K70 通话 |
| V7 | 重复 ICE FAILED / 重复回调 | 注入多次 FAILED / participant 更新 | 只有一个恢复任务、一次 hangup；不出现 `PUBLISHER_FAILED -> LEAVING` 竞争 |
| V8 | 用户在恢复中主动挂断 | 断网恢复提示中点击挂断 | 仍正常退出一次；不因自动恢复重新拉回；不再发第二次 404 |
| V9 | 对方/服务端正常结束 | 主持人 end call / 最后一人离开 | 正常退出，不进入无限自动重连 |
| V10 | K70 同时段回归 | P50 切换/断网时观察 K70 | K70 不掉线，P50 恢复后重新加入；证明不是把全员拖出 |
| V11 | 日志验收 | 复现 V2/V4/V5 | 可看到 hangup caller、signaling type/to、ICE 状态、404 后 recovery、最终 session hash 变化 |

---

## 八、发布计划与风险

| 阶段 | 内容 | 风险 | 发布建议 |
|---|---|---|---|
| S0 | 只加日志 | 极低 | 先发诊断包/复现包，采集 HPB、K70、PC 同时段日志 |
| P0 | 404 不退出、软恢复状态保护、旧 session 清理、防二次 onDestroy 清理 | 低–中 | 第一批候选修复；同房间连续通话与断网切换回归 |
| P1 | ICE restart + 5s 宽限 | 中 | 只在确认 MCU publisher 仍在 / 网络瞬断时启用 |
| P2 | WS 重建 + 新 session 受控重入 | 中高 | 单独提交，不能与 P0/P1 混在一起；保留开关/回滚 |

### 重要风险提醒

- 404 不代表一定“网络坏”：也可能是服务端已 end call、session 被别处替换。P0 需要结合 endpoint 语义和 E2E 测试，避免把真正结束的通话又重连回来。
- `no_such_room` 是前一轮 A 修复之外的另一条旧 session 复用路径：A 只防旧 `LeaveRoomSuccessState` 重放，不解决 **服务端已删除 X 但本地 holder 仍保存 X**。必须在恢复前显式清 X。
- ICE restart 需要新 offer/answer，必须验证 MCU/Janus；不要在没有完整日志前大改。
- 不要通过延长 WebRTC 超时或关闭 ICE 来“掩盖”故障。

---

## 九、待补充的关键证据

### P50

- 16:35:35–16:35:45 和 16:36:40–16:36:50 的完整 logcat（同 PID）；
- `NetworkMonitorAutoDetect capabilities changed`、SSID 隐藏但 RSSI/频段/链路速率；
- `NetworkEvent` CONNECTED/DISCONNECTED；
- publisher ICE `CONNECTED/DISCONNECTED/FAILED` 的准确时间和 hash；
- P50 发出的 `offer/answer/candidate` 的 `to/type/roomType`，尤其 `client_not_found` 前最后几条；
- WS 是否有 `onClosing/onClosed/onFailure`、`hello`/重连；
- `CallActivity.onDestroy`/`ChatActivity.onStart` 的时间顺序。

### HPB / MCU / Janus

- 16:35:42.997 前后 `client_not_found` 对应的请求及目标 sessionId；
- 目标是否为 P50 的 WS sessionId（发布者）；
- P50 的 MCU publisher 何时注册、何时被移除、原因（超时/断开/重复session/服务器异常）；
- 16:36:47 前后 `/call/imfpbbdx` 的 participant inCall 状态变化、DELETE 404 原因。

### K70 与电脑端

- K70 16:35–16:37 是否一直 ICE CONNECTED、是否发生 WS 重连；
- 电脑网页版退出的精确时间；
- 如果电脑是 16:35:42 左右退出，P50 的 8 条 `client_not_found` 是否只是向电脑端旧 MCU client 发残留信令；
- PC 使用有线还是 Wi‑Fi，P50/K70 的 Wi‑Fi 频段、AP/RSSI。

### 路由器/AP

- 16:35–16:37 是否有 deauth、AP 切换、DHCP 续租、WAN 重拨；
- 三台设备是否在同一 AP 或 2.4/5GHz 不同频段。

---

## 十、当前决定

- **暂不修改本地业务代码。**
- 先补 S0 日志和 HPB/MCU/K70/PC 同时段证据。
- 若复现，优先落 P0；P1/P2 等根因证据明确后按阶段实施。
- 本文档为计划，不代表修复已经落地。
