# 聊天消息初始加载缺失与旧消息落到底部修复计划

- 日期：2026-12-29
- 状态：**P0 与 P1 基础改造已实施并编译通过，待真机回归与日志验证**
- 来源：补录 2026-12-22 会话中的问题分析和 2026-12-22 的断网重发风险评估
- 适用端：Android CLPS Talk
- 关联但独立的计划：`message-send-optimization-plan.md`、`PLAN-chat-skeleton-loading.md`

> 本文只处理首次进入会话时“缺少最新 2–3 条消息”和“旧的 2–3 条消息偶尔显示到最底部”。
> 不处理发送中临时消息 150–180ms 消失闪烁，也不处理骨架图长期不消失；两者分别见上述关联计划。

---

## 一、问题描述

用户反馈：

> 首次进入 ChatActivity 会话页面，无法加载最新的 2–3 条消息；偶尔会把之前的 2–3 条旧消息加载到消息列表最底部。

两个现象可能来自同一批加载竞态，但必须分开验证：

1. 最新消息缺口：本地有部分消息，但比服务器最新状态少 2–3 条；
2. 顺序/位置错误：旧消息出现在最新消息所在的视觉底部。

聊天 Adapter 的 `reverseLayout=true`，**列表 index 0 是屏幕最底部**：

- `addToStart()` → 插到 index 0 → 视觉最底部；
- `addToEnd()` → 追加到数组尾部 → 历史上方。

因此“旧消息落到最底部”的直接含义是：旧消息进入了本应只处理新消息的 `addToStart()` 路径，或者重复加载没有清理/去重。

---

## 二、当前加载链路

以下行号基于 2026-12-29 的当前源码。

### 2.1 初始加载

1. `ChatActivity.initObservers()`：
   - `ChatActivity.kt` **L878–1083**
   - `conversationFlow → getCapabilities → GetCapabilitiesInitialLoadState → chatViewModel.loadMessages()`
2. `ChatViewModel.loadMessages()`：
   - `ChatViewModel.kt` **L550–557**
   - 调 `chatRepository.initScopeAndLoadInitialMessages(bundle)`
3. `OfflineFirstChatRepository.initScopeAndLoadInitialMessages()`：
   - `OfflineFirstChatRepository.kt` **L152–155**
   - 每次都新建 `CoroutineScope(Dispatchers.IO)` 并启动 `loadInitialMessages()`，没有 single-flight job。
4. `loadInitialMessages()`：
   - **L157–220**
   - 入口执行 `chatDao.resetStuckSendingMessages()`（**L161**）；
   - 取 `chatBlocksDao.getNewestMessageIdFromChatBlocks()`（**L167**）；
   - 本地最新 ID 已达到 `lastReadMessage` 时跳过网络（**L175–181**）；
   - `handleMessagesFromDb(newestMessageIdFromDb)`（**L217**）；
   - `initMessagePolling(newestMessageIdFromDb)`（**L219**）。
5. `handleMessagesFromDb()`：
   - **L222–249**
   - `getCappedMessagesAmountOfChatBlock()` 算 limit（**L224**）；
   - 从 DB 查询并 `handleNewAndTempMessages(..., lookIntoFuture=false, ...)`（**L226–236**）；
   - 触发 `sendUnsentChatMessages()`（**L240**）；
   - 固定 delay 100ms 后更新已读/最新状态（**L242–247**）。
6. `getCappedMessagesAmountOfChatBlock()`：
   - **L251–274**
   - 找不到 ChatBlock 时直接返回 0（**L270–273**）。

### 2.2 长轮询

`initMessagePolling()`：

- `OfflineFirstChatRepository.kt` **L320–388**
- 初始 `lookIntoFuture=true, timeout=0, includeLastKnown=false, lastKnown=initialMessageId`；
- 返回非空时调用 `handleNewAndTempMessages(..., lookIntoFuture=true, ...)`（**L356–361**）；
- 下一轮 `lastKnown` 取 `chatBlocksDao.getNewestMessageIdFromChatBlocks()`（**L371–382**），仍完全信任 ChatBlock。

### 2.3 新旧消息统一入口

`handleNewAndTempMessages()`：

- **L390–463**
- 当前对全部 `oldTempMessages` emit remove（**L403–414**）；
- 直接把收到消息通过 `Triple(lookIntoFuture, ...)` emit（**L416–418**）；
- 用精确 `referenceId in set` 匹配临时消息（**L420–438**），没有处理服务端截断的合并转发 ref；
- `remainingTempMessages` 过滤 SENDING 后以 `Triple(true, false, ...)` 重新 emit（**L447–462**）。

### 2.4 Adapter 插入

- `ChatActivity.processMessagesFromTheFuture()`：
  - **L3687–3776**
  - 对收到的消息按原列表顺序循环；
  - 不存在时 `adapter.addToStart(chatMessage, scrollToBottom)`（**L3734–3754**）；
  - 没有统一排序，只有按服务端 `id` 的去重。
- `ChatActivity.processMessagesNotFromTheFuture()`：
  - **L3803–3822**
  - `adapter.addToEnd(chatMessageList, false)`（**L3818–3820**）；
  - 没有清空、没有去重、没有校验当前是首次加载还是 loadMore。
- `ChatActivity.updateMessageInsideAdapter()`：
  - **L5342–5390**
  - 临时消息确认场景按 `referenceId` 原位替换；
  - 找不到时 fallback `adapter.addToStart(newMessage, true)`（**L5379–5386**）。

### 2.5 后台写入

`NotificationWorker.syncLatestMessagesToDb()`：

- `NotificationWorker.kt` **L1278–1398**
- 独立从 ChatBlock 取 newest（**L1300–1304**）；
- 后台请求 `buildBackgroundChatSyncRequestParameters(newestMessageIdFromDb)`：
  - `BackgroundChatSyncRequest.kt` **L15–22**
  - 本地有消息时 `includeLastKnown=1`；
- 独立写 ChatMessages（**L1360–1363**）和 ChatBlock（**L1365–1392**）；
- 与 `OfflineFirstChatRepository` 的同步/长轮询无共享事务或互斥。

### 2.6 暂停和恢复

- `ChatViewModel.onPause()`：
  - `ChatViewModel.kt` **L119–129**
  - `chatRepository.handleOnPause()`
- `OfflineFirstChatRepository.handleOnPause()`：
  - **L901–906**
  - `itIsPaused=true` 后 `scope.cancel()`
- `ChatViewModel.onResume()`：
  - **L111–117**
  - 调 `chatRepository.handleOnResume()`
- `handleOnResume()`：
  - **L908–910**
  - 只有 `itIsPaused=false`，没有重建 scope、没有重启 polling。
- `ChatViewModel.leaveRoom()` 成功后：
  - **L453–475**
  - 把 `_getCapabilitiesViewState` 重置为 `GetCapabilitiesStartState`；
  - 下次 `onResume/getRoom` 的 Room 结果可再次驱动 `loadMessages()`。

---

## 三、已分析出的根因假设

以下按优先级记录 2026-12-22 的分析结论。尚未根据本次新日志确认唯一根因，修复时应先加验证日志。

### A. 生命周期导致长轮询永久停止

`onPause` cancel 整个 repository scope，`onResume` 不重建。首次进入时只要短暂 pause：

- 锁屏/切后台；
- 打开图片、文件预览、其他 Activity；
- 系统权限弹窗；
- 来电浮层；

初始 load 或长轮询就可能被取消。若 `loadInitialMessages()` 因本地已有旧消息而跳过网络，则最新 2–3 条依赖的 long-poll 已死，缺口一直保留。

历史上下文：此前 `handleOnResume()` 有重启 scope 和 polling 的逻辑，后来被消息更新机制重构删除。

### B. ChatBlock 不是可靠的最新消息依据

- `getNewestMessageIdFromChatBlocks()` 只读 ChatBlock，不读实际 `MAX(chat_messages.id)`；
- `getCappedMessagesAmountOfChatBlock()` 无 block 返回 0，初始列表可能为空或被错误范围截断；
- `OfflineFirstChatRepository` 与 `NotificationWorker` 两套逻辑分别读写 ChatMessages/ChatBlock；
- 无事务、无共享 Mutex，可能交错形成重叠或不连续 block；
- 后台同步 `includeLastKnown=1` 会把旧 `lastKnown` 再带回；
- `oldestForBlock`/`newestForBlock` 依赖旧 block 的最大 ID，可能与实际 DB 不一致。

### C. Adapter 插入没有统一的排序和去重

- `processMessagesFromTheFuture()` 默认上游列表顺序，逐条 `addToStart()`；
- 服务端 `lookIntoFuture=1` 批次、`remainingTempMessages`、其他恢复路径都不保证严格升序；
- 任何旧消息若进入该路径，就会出现在 index 0，即最底部；
- `processMessagesNotFromTheFuture()` 对已有 Adapter 直接 `addToEnd()`，重复加载会产生重复项；
- `remainingTempMessages` 被强制作为 `lookIntoFuture=true` 发回 UI，旧的 `SENT_PENDING_ACK`/失败重发占位也可能被插到底部；
- `updateMessageInsideAdapter()` 的 fallback 也是 `addToStart()`：若旧临时消息已丢失匹配位置，确认消息可能被插到最新位置而不是原时间位置。

### D. id 边界与 timestamp 排序混用

- 服务端新旧消息查询的排序规则不同；
- Android 查询使用 `WHERE id <= newestMessageId ORDER BY timestamp DESC,id DESC`；
- 本地把 `id` 当分页边界、把 `timestamp` 当显示排序；同秒多条、编辑/系统消息等情况下可能不一致；
- 重试时请求 `limit` 会降为 50/10/5，但 `lastKnown/includeLastKnown` 不一定同步调整，可能导致分页范围假设错误。

---

## 四、实施必须遵守的约束

来自 2026-12-22 对断网重发重复问题的风险分析，任何修复都不能破坏：

1. 保留 `claimMessageForSending` 的 DB CAS；
2. 保留 `sendMessageMutex` 的批量串行；
3. 保留 `SENT_PENDING_ACK` 状态语义，不能丢确认占位；
4. 保留 `handleNewAndTempMessages` 的 `filter { sendStatus != SENDING }`；
5. `onResume` 只能恢复轮询/增量，**不能再次执行 `loadInitialMessages()`**；
6. `resetStuckSendingMessages()` 只能冷启动/进程首次初始化调用一次，不能随重载重复执行；
7. 加载/轮询的取消不能取消正在发送的协程；
8. 不新增 `onResume → sendUnsentChatMessages()` 重发触发源；
9. `SENDING` 临时消息不能重新加入 UI；
10. 临时消息不能按服务端 `jsonMessageId` 与正式消息直接混排。

---

## 五、修复方案

### P0-1：修复加载生命周期和 single-flight（最高优先）

目标文件：

- `OfflineFirstChatRepository.kt` **L152–220、L320–388、L901–910**
- `ChatViewModel.kt` **L111–129、L453–475、L550–557**

建议：

1. `initScopeAndLoadInitialMessages()` 增加单一 `initialLoadJob`，重复调用先取消旧加载任务，不并发启动两套 scope/polling；
2. 把“发送任务”与“加载/轮询 scope”分开；暂停或重建 scope 时不能取消发送；
3. 可保留 `handleOnPause()` 只置暂停标志，由 polling 循环自行 sleep，不必 cancel scope；若必须 cancel，则 `handleOnResume()` 必须：
   - 设置 `itIsPaused=false`；
   - 确认 scope 仍 active，否则重建；
   - 使用当前可信最新 ID 重启**增量 polling**；
   - 不调用 `loadInitialMessages()`；
   - 不调用 `sendUnsentChatMessages()`；
4. 保存 `pollingJob`，保证只有一个 polling 协程；
5. `resetStuckSendingMessages()` 移到 repository 真正首次初始化的入口，避免每次进入/恢复把仍在发送的 SENDING 重置为 FAILED；
6. `ChatViewModel.leaveRoom()` 成功后的状态复位不能成为重复全量 `loadMessages()` 的触发器；改为 `ChatActivity` 明确调用一次增量刷新。

验收核心：`onPause` 后恢复必须有 `polling resumed` 日志；没有新的 `resetStuckSendingMessages` 调用。

### P0-2：不要只信 ChatBlock，进入会话即补齐最新

目标文件：

- `OfflineFirstChatRepository.kt` **L157–274、L320–388**
- `ChatMessagesDao.kt` **L234 附近**
- `ChatBlocksDao.kt` **L63–71**

建议：

1. ChatMessagesDao 新增：
   ```sql
   SELECT MAX(id) FROM ChatMessages
   WHERE internalConversationId = :conversationId
     AND isTemporary = 0
     AND (:threadId IS NULL OR threadId = :threadId)
   ```
2. 新增不依赖 ChatBlock 的兜底查询：
   ```sql
   SELECT * FROM ChatMessages
   WHERE internalConversationId = :conversationId
     AND isTemporary = 0
   ORDER BY timestamp DESC, id DESC
   LIMIT :limit
   ```
3. `effectiveNewest = max(latest ChatBlock.newestMessageId, latest ChatMessages.MAX(id))`；
4. `getCappedMessagesAmountOfChatBlock()` 找不到 block 时返回兜底数量（如最小默认100/实际总数），不能返回0；
5. 初始 DB 加载后，无论是否认为“本地已到 lastRead”，在线时都做一次非长轮询增量同步：
   ```text
   lookIntoFuture=1
   timeout=0
   includeLastKnown=0
   lastKnown=effectiveNewest
   ```
   再走正常长轮询；
6. polling 每轮更新 `lastKnown` 使用 `effectiveNewest`，不再只取 ChatBlock。

注意：新增“进入即增量同步”不能再触发 resetStuckSendingMessages 或修改正在发送状态。

### P0-3：统一消息列表语义、排序和去重

目标文件：

- `ChatActivity.kt` **L3687–3822、L5342–5390**
- `OfflineFirstChatRepository.kt` **L390–463**

建议把现有 `Triple<Boolean, Boolean, List<ChatMessage>>` 替换为明确的事件类型，例如：

```kotlin
sealed interface ChatMessageListEvent {
    data class ReplaceAll(val messages: List<ChatMessage>) : ChatMessageListEvent
    data class PrependOlder(val messages: List<ChatMessage>) : ChatMessageListEvent
    data class AppendNew(val messages: List<ChatMessage>) : ChatMessageListEvent
    data class TempMessagesChanged(val messages: List<ChatMessage>) : ChatMessageListEvent
}
```

语义：

| 事件 | 场景 | Adapter 处理 |
|---|---|---|
| `ReplaceAll` | 首次加载、重新进入全量快照 | 清空/原子替换，再按 desc 排好后 `addToEnd` 或等价 setter |
| `PrependOlder` | 上滑加载历史 | 仅追加未存在的旧消息，不重复 |
| `AppendNew` | 长轮询/推送新消息 | 按时间/id 升序规范化后插入 |
| `TempMessagesChanged` | 临时消息状态变化 | 按临时消息自身规则原位更新，不按服务端 id 混排 |

具体规则：

1. `processMessagesFromTheFuture()`：
   - 按稳定排序键（优先服务端 id/timestamp 的明确顺序）排序；
   - `distinctBy { id/jsonMessageId }`；
   - 已存在项可选原地更新内容/状态，不重复添加。
2. `processMessagesNotFromTheFuture()`：
   - 首载/重载使用 `ReplaceAll`，先清再加载，避免 `addToEnd` 叠在缓存 Adapter 上；
   - loadMore 使用 `PrependOlder`，按 `oldestMessageId` 去重；
   - 不再继续复用同一个 boolean 同时表示首载和 loadMore。
3. `remainingTempMessages`：
   - 不强制以 `Triple(true, false, ...)` 走新消息路径；
   - 独立 temp 事件或按原始创建时间合并；
   - 只保留 `PENDING/SENT_PENDING_ACK/FAILED` 中确实需要展示的占位；
   - `SENDING` 仍不进重新 add 的列表。
4. `updateMessageInsideAdapter()`：
   - 仍优先按 id 原位更新；
   - 再按完整客户端 referenceId 原位替换；
   - fallback `addToStart` 仅作为已确认没有历史位置的最后手段，并记录为什么找不到；
   - 可依据 timestamp/id 找到应插入的稳定位置，而不是无条件插到最新底部。

### P0-4：消除重复 `loadMessages()` 和 Adapter 重载

目标文件：

- `ChatActivity.kt` **L878–1083、L3307 附近 onStop**
- `ChatViewModel.kt` **L453–475、L550–557**

建议：

1. 增加 `currentLoadedRoomToken` / `hasLoadedMessages`，同一房间同一次进入只触发一次初始 load；
2. `leaveRoom → GetCapabilitiesStartState → conversationFlow → getCapabilities → loadMessages` 不应成为返回会话时的刷新机制；
3. `onResume/getRoom` 只更新房间状态；
4. 必须在返回时刷新则显式调用一次 `refreshMessagesFromDb/增量同步`，使用 `ReplaceAll` 语义，不能向缓存 Adapter 再 `addToEnd`；
5. 审计 `onStop` 是否清空 Adapter、`onPause` 是否保留 Adapter，确保生命周期一致；
6. 只有首次进入或明确重新加载才创建/重置列表。

### P1：Repository 与 NotificationWorker 统一事务化写入

目标文件：

- `OfflineFirstChatRepository.kt` **L680–730、L811–858**
- `NotificationWorker.kt` **L1278–1440**
- `BackgroundChatSyncRequest.kt` **L15–22**

建议：

1. 抽出共享 `ChatMessageStore` / `applySync()`，Repository 和 Worker 共用一个实例/Mutex；
2. 把 upsert ChatMessages + 更新 ChatBlocks 放入同一 DB 事务；
3. 插入后从实际 ChatMessages 表计算 min/max 并重新生成该会话/线程的单一连续 block；
4. 删除按 `oldestForBlock = 新消息块之前的最大 ID` 猜测范围；
5. 后台 `includeLastKnown` 改为0，避免拉回旧 lastKnown；若协议必须1，则写入/展示前按 id 去重并确认边界；
6. `updateBlocksIfNeeded` 只在读取后修改，无法防跨调用并发；必须由同一 Mutex/事务包裹；
7. 为旧数据做一次性校验：recompute block bounds from messages；发现不连续/重叠时修复。

---

## 六、实施顺序

### 阶段 0：补日志/取证，不改行为

在首次进入和从后台恢复时记录：

```text
roomToken / lifecycle event
loadInitialMessages start/end
effectiveNewest(ChatBlock, ChatMessages.MAX)
selected ChatBlock range / computed limit
messageFlow batch source + lookIntoFuture + ids in input order
adapter insert mode ReplaceAll/PrependOlder/AppendNew and skipped ids
polling started/resumed/cancelled
```

目标：若样本复现，能区分 A/B/C/D 各自是否发生；避免在没有证据时一次改太多。

### 阶段 1：P0-1 + P0-4

- 修生命周期/single-flight/重复 load。
- 风险最低，直接解决“首次短暂 pause 后永不补最新”。
- 保留 reset 约束和发送独立。

### 阶段 2：P0-2

- effectiveNewest + 无 block 兜底 + 进入即增量。
- 改动 DAO/Repository，需专门验证 Cursor 线程和空列表。

### 阶段 3：P0-3

- Adapter 事件模型、排序/去重、旧消息位置、临时消息独立处理。
- 必须先覆盖断网发送回归，确认不破坏防重复。

### 阶段 4：P1

- ChatMessageStore 事务化和 Worker 合并。
- 改动面最大，作为稳定性加固，不和前面混在同一提交。

---

## 七、验证矩阵

| # | 场景 | 期望 |
|---|------|------|
| V1 | 冷启动首次进入有 3 条新未读的会话 | 3 条新消息全部在最底，不出现旧消息 |
| V2 | 本地 DB 只到旧 lastRead，直接打开聊天 | 不操作上滑也能补齐服务器最新 |
| V3 | 进入后立即锁屏/切后台/打开图片再回来 | 恢复 polling 或增量；补齐最新，不重复、不空白 |
| V4 | 停留会话，另一设备连续发 2–3 条 | 顺序正确、无重复、缺口补齐 |
| V5 | 有 PENDING/SENDING/SENT_PENDING_ACK/FAILED 临时消息时首次进入 | 不出现旧消息到最底部；占位位置正确，SENDING 不被重新加入 |
| V6 | 收到聊天推送后立即从通知进入，Worker 与页面并发 | 不丢最新、不重复、block 范围正确 |
| V7 | 弱网/断网→恢复，长轮询 304/412/重试 | 不产生错序 block，恢复后不缺消息 |
| V8 | 多次从通知/返回键/切后台进入同一 ChatActivity | Adapter 不叠加、不丢消息、不重跑 reset |
| V9 | 上滑加载历史（loadMore） | 不清空当前列表、不重复、旧消息在视觉历史侧而非最新底部 |
| V10 | 断网发 1–5 条→切后台/锁屏→恢复网络 | 每条只发一次、顺序正确，不因重载变 FAILED 再发 |
| V11 | 发送中立即切后台再回来 | 不重复发送，不出现 resetStuckSendingMessages |
| V12 | 断网发送→服务器已收到但回包丢失→恢复/重进 | 无重复；temp 最终被确认消息替换，无孤儿 |
| V13 | 停留会话收到确认（长轮询） | 临时消息变正式只显示一次，不重新插到底部 |

日志过滤建议：

```powershell
adb logcat -v time | Select-String "MESSAGEBUG|OfflineFirstChatRepository|ChatActivity|NotificationWorker"
```

关键新增日志应包含：

```text
loadInitial effectiveNewest: chatBlock=X, chatMessagesMax=Y, chosen=Y
messageFlow source=polling, ids=...
adapter apply mode=AppendNew, inputIds=..., outputIndex0Id=...
skip duplicate id=...
```

---

## 八、初始涉及文件清单

| 文件 | 当前行号 | 计划内容 |
|---|---|---|
| `app/src/main/java/com/nextcloud/talk/chat/data/network/OfflineFirstChatRepository.kt` | L152–274、L320–388、L390–463、L901–910 | 生命周期、single-flight、effectiveNewest、消息事件、临时消息 |
| `app/src/main/java/com/nextcloud/talk/chat/viewmodels/ChatViewModel.kt` | L111–129、L453–475、L550–557 | pause/resume、防重复 load、leaveRoom 刷新语义 |
| `app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt` | L878–1083、L3687–3822、L5342–5390、onStop 附近 | 首次 load、Adapter 排序去重、事件处理、生命周期 |
| `app/src/main/java/com/nextcloud/talk/data/database/dao/ChatMessagesDao.kt` | L234 附近 | MAX(id)、无 block 最新列表查询 |
| `app/src/main/java/com/nextcloud/talk/data/database/dao/ChatBlocksDao.kt` | L63–71 | block 边界/合并所需查询 |
| `app/src/main/java/com/nextcloud/talk/jobs/NotificationWorker.kt` | L1278–1440 | 后台同步与 block 事务化 |
| `app/src/main/java/com/nextcloud/talk/jobs/BackgroundChatSyncRequest.kt` | L15–22 | includeLastKnown 与增量边界 |

---

## 九、与现有计划的关系

- `message-send-optimization-plan.md`：
  - 处理发送中的临时消息被 remove 后补位造成的闪烁、顺序及重复；
  - 不是本计划的替代。本计划的 P0-3 与其“原地替换”方向一致，但触发场景、状态和改动点更多，必须先保留该计划的过滤 SENDING 约束。
- `PLAN-chat-skeleton-loading.md`：
  - 处理加载状态机和骨架图消失；
  - 与本计划共享初始加载入口，但不得互相覆盖终态：消息内容可先显示历史，骨架结束由独立状态决定。
- `PLAN-file-temp-message.md` / `PLAN-chat-local-file-upload-message.md`：
  - 属于上传临时消息；本计划不修改上传协议/状态机。

---

## 十、决策记录

| 日期 | 记录 |
|---|---|
| 2026-12-22 | 会话内完成根因分析、P0/P1 修复建议和断网重发风险评估；当时未写入计划、未修改代码。 |
| 2026-12-29 | 补录本计划，状态为“待实施”；先取证和按阶段实施，不直接一次性修改全部文件。 |
| 2026-12-29 | 按本计划完成 P0-1～P0-4 及 P1 的共享锁/事务基础改造，源码编译成功；真机验证待执行。 |

---

## 十一、实施记录（2026-12-29）

### 已完成

1. **加载生命周期 / single-flight**
   - `OfflineFirstChatRepository.handleOnPause()` 不再取消整个 scope，发送和加载不会被暂停打断；
   - 增加 `initialLoadJob`、`pollingJob` 防重复；
   - `ChatViewModel.onCleared()` 调用 `chatRepository.close()`，销毁时统一取消；
   - 活跃 polling 时再次请求初始加载，只从 DB 发射快照，不重复发起网络加载。
2. **resetStuckSendingMessages**
   - 通过进程级 `AtomicBoolean` 限制为每进程最多调用一次，不再随每次进入/恢复执行。
3. **可信最新消息 ID**
   - `ChatMessagesDao` 增加 `getNewestMessageIdFromMessages()`、`getLatestMessages()`；
   - Repository 使用 `max(ChatBlock.newest, MAX(ChatMessages.id))`；
   - 无可用 ChatBlock 时不再返回 limit=0。
4. **明确消息事件**
   - 新增 `ChatMessageListEvent.ReplaceAll / PrependOlder / AppendNew / TempMessagesChanged`；
   - 初次/DB 快照使用 `ReplaceAll`；loadMore 使用 `PrependOlder`；长轮询使用 `AppendNew`；新增临时消息使用 `TempMessagesChanged`。
5. **排序、去重与旧消息落底**
   - `AppendNew` 按 id/timestamp 规范化后插入；
   - `PrependOlder` 过滤 Adapter 已有 id；
   - `ReplaceAll` 按 timestamp/id 降序去重，若当前 Adapter id 序列完全相同则跳过 clear；
   - `onStop()` 不再清空 Adapter，仅 `onDestroy()` 清理，配合 `ReplaceAll` 防重建叠加。
6. **同时吸收发送闪烁计划的临时消息约束**
   - 长轮询不再先移除再重新添加全部临时消息；
   - 已确认匹配的 `SENDING` 临时消息通过 `_updateMessageFlow` 原位替换；
   - referenceId 支持服务端截断前缀匹配；
   - 未被匹配的临时消息保持原位，不再造成发送中消息闪烁。
7. **P1 基础**
   - 新增 `ChatSyncCoordinator` 共享 Mutex；
   - Repository 的 `updateMessagesData()` 在共享锁 + Room `withTransaction` 内写消息和 ChatBlock；
   - NotificationWorker 同锁同事务写 ChatMessages/ChatBlock，不再在事务外分段写；
   - 后台增量请求 `includeLastKnown=0`；
   - 新后台增量 block 的 oldest 使用本次响应实际最早 id，不再人为设为旧的 `newestMessageIdFromDb`。

### 验证

- `:app:compileClpsDebugKotlin`：`BUILD SUCCESSFUL`；
- 新增源文件 `ChatMessageListEvent.kt`、`ChatSyncCoordinator.kt` 带 SPDX；
- 尚未真机验证以下矩阵：V1–V13；
- 尚需重点观察：Room Flow `.first()` 在事务内首次查询、后台推送并发写、SENDING 原位替换是否全部命中。

### 后续仍需确认/可能迭代

- ChatBlock 仍以增量边界合并为主，尚未增加“从 ChatMessages 全量重算并迁移旧异常 block”的一次性修复任务；
- 仅靠静态编译不能证明 OEM 推送后台同步与前台长轮询的真实并发时序，需要按 V5/V6/V10/V11/V12 回归；
- 若日志仍显示旧消息通过 `fallback addToStart` 插入，应进一步把 fallback 改为按 timestamp/id 定位插入。
