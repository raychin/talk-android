# 消息发送抖动优化计划（Message Send Optimization Plan）

> 状态：**待定 / 暂缓执行**
> 建立日期：2026-12-18
> 决策原则：先持续观察现网表现，抖动可接受则保持现状；若抖动明显或顺序异常复发，再执行本计划。
> 执行前需切换 IDE 到 craft 模式（当前观察阶段为只读）。

---

## 1. 背景与现状

### 1.1 已修复的问题（均已通过 MESSAGEBUG 日志验证）
- **转发 / 合并转发消息不显示**：已通过"回包即时替换临时消息（方案 A）"修复。
- **断网发送消息、网络恢复后本机显示重复消息**：已通过在 `handleNewAndTempMessages` 的 `remainingTempMessages` 中过滤 `SENDING` 状态修复。日志确认 SENDING 消息不再被 re-add，仅 PENDING 消息保留占位。
- **消息顺序错乱 / 多一条临时消息**：改用 `_updateMessageFlow` 原地替换临时消息 + fallback addToStart 后，日志显示顺序正常、无孤儿临时消息。

### 1.2 残留问题（本计划的优化目标）
- 回包前，长轮询会先把 `SENDING` 临时消息从 UI 全量 remove，回包才补位确认消息，中间产生约 **150–180ms 的消息消失空窗（视觉抖动）**。
- 日志中普通消息（1111/2222/3333）均走 `updateMessageInsideAdapter fallback addToStart`，说明**原地替换主路径几乎未命中**，全靠兜底。
- 这是体验问题，非功能 BUG；当前功能正确、顺序稳定。

---

## 2. 关键事实确认（已通过代码 + 日志双重验证）

### 2.1 批量重发是严格串行的，无需为"顺序"做优化
位置：`OfflineFirstChatRepository.sendUnsentChatMessages`

```kotlin
sendMessageMutex.withLock {
    val tempMessages = chatDao.getTempUnsentMessagesForConversation(internalConversationId, threadId).first()
    tempMessages.sortedBy { it.internalId }.onEach { message ->
        sendChatMessage(...).collect { ... }
    }
}
```

三重保证：
1. `sendMessageMutex.withLock` 包住整个循环；
2. `sortedBy { it.internalId }` 固定发送顺序（按入库先后 = 用户发送先后）；
3. `onEach` 中 `sendChatMessage(...).collect{}` 逐条挂起，等上一条回包处理完才发下一条。

日志佐证：`CAS 1111 → RESPONSE 1111 → CAS 2222 → RESPONSE 2222 → CAS 3333`，每条 CAS 都在上一条 RESPONSE 之后。
**结论：批量重发路径下回包完成顺序必然等于 `internalId` 顺序，顺序稳定是串行保证的结果，不是巧合。**

### 2.2 存在跨触发源并发，由 DB CAS 保证幂等
| 触发源 | 是否持有 sendMessageMutex |
|---|---|
| 手动发送（`viewModelScope.launch`） | 否 |
| 网络恢复重发（`sendUnsentMessages`） | 是 |
| 进入会话初始化（`sendUnsentChatMessages`） | 是 |

同一 `referenceId` 会出现 `claimed=1` 后又 `claimed=0`（两个源同时尝试），由 `claimMessageForSending` 的原子 CAS 保证同一条只发送一次。CAS 保证幂等但不保证跨源顺序；跨源场景是"手动发新消息 + 恢复重发旧消息"，无严格顺序语义，风险很低。

### 2.3 服务端会截断合并转发的 referenceId（关键陷阱）
```
客户端本地 ref: forwarded-messages-<64位hash>
服务端回传 ref: forwarded-messages-<45位hash>   // hash 被截断
```
这导致按完整 referenceId 精确匹配时，合并转发永远匹配不上，是本计划必须处理的核心风险点。

---

## 3. 优化方案（三处联动改动，缺一不可）

### 改动 1 — `handleNewAndTempMessages`：全量 remove 时跳过 SENDING
让正在发送的消息保留在 UI 原位，由回包原地替换，消除空窗。

```kotlin
val oldTempMessages = chatDao.getTempMessagesForConversation(internalConversationId)
    .first()
    .map(ChatMessageEntity::asModel)

oldTempMessages
    .filter { it.sendStatus != SendStatus.SENDING }
    .forEach {
        Log.d("MESSAGEBUG", "oldTempMessage to be removed from UI: ...")
        _removeMessageFlow.emit(it)
    }
```

### 改动 2 — referenceId 匹配改为前缀匹配
兼容服务端截断的合并转发 referenceId，使 SENDING 临时消息能被正确识别为"已被确认消息替代"。

```kotlin
val confirmedRefs = receivedChatMessages.mapNotNull { it.referenceId }.toSet()
val tempChatMessagesThatCanBeReplaced = oldTempMessages.filter { temp ->
    confirmedRefs.any { serverRef -> temp.referenceId?.startsWith(serverRef) == true }
}
```

### 改动 3 — 匹配到的 SENDING 消息走原地替换（而非单纯 remove）
```kotlin
tempChatMessagesThatCanBeReplaced.forEach { temp ->
    if (temp.sendStatus == SendStatus.SENDING) {
        val confirmed = receivedChatMessages.first {
            temp.referenceId?.startsWith(it.referenceId.orEmpty()) == true
        }
        confirmed.referenceId = temp.referenceId   // 还原为客户端完整 ref，确保 updateMessageInsideAdapter 命中
        _updateMessageFlow.emit(confirmed)          // 原地替换：无空窗、无 fallback、无重复
    }
}
```

---

## 4. 收益与风险

### 收益
- SENDING 消息不再从 UI 抽走，原地替换命中 → 消除 150–180ms 抖动。
- 不再走 fallback addToStart，顺序天然正确。
- 前缀匹配解决合并转发截断 ref 导致匹配失败的问题。

### 风险与规避
| 风险 | 规避手段 |
|---|---|
| 服务端截断合并转发 ref，精确匹配失败 | 改动 2 前缀匹配 |
| 长轮询先于回包推送确认消息，可能造成重复 | 改动 3 原地替换 + `updateMessageInsideAdapter` 中按 id 去重（ChatActivity 约 5299 行）兜底 |
| `SENT_PENDING_ACK` 状态被误伤 | 只针对 `SENDING` 过滤，不碰 `SENT_PENDING_ACK`（它是回包补位失败时的兜底占位） |
| 改动覆盖长轮询与回包竞态边界 | 执行前完整回归三个场景（见第 5 节） |

### 不建议优化的理由（当前倾向）
- 核心 BUG 已修复，功能正确、顺序稳定。
- 抖动仅 150–180ms，在串行重发下表现稳定，用户可能无感。
- 消除抖动需改动竞态边界，风险收益比不佳，可能引入新的重复消息问题。
- **建议：先持续观察，抖动可接受则保持现状；只有在抖动明显或顺序异常复发时才执行本计划。**

---

## 5. 验证清单（执行本计划后必须完整回归）

1. **断网恢复批量重发**：断网发送多条 → 恢复网络 → 确认无重复消息、顺序正确、无残留临时消息。
2. **合并转发**：断网发送合并转发 → 恢复网络 → 确认原地替换命中、无重复、ref 前缀匹配生效。
3. **快速连续发送**：连续发送 5 条以上 → 确认顺序稳定、无 fallback 导致的顺序错乱。
4. **抖动观察**：对比优化前后 SENDING 消息是否在回包前保持原位（关注是否还存在 `oldTempMessage to be removed from UI ... sendStatus=SENDING`）。
5. **日志监控**：过滤 `MESSAGEBUG`，确认 `updateMessageInsideAdapter fallback addToStart` 是否减少或消失。

---

## 6. 决策记录

| 日期 | 决策 |
|---|---|
| 2026-12-18 | 计划建立，状态 = 待定/暂缓。先持续观察，暂不执行改动。 |

**触发执行本计划的条件（满足任一）**：
- 用户明确反馈 150–180ms 空窗抖动不可接受；
- 现网再次出现消息顺序错乱；
- 现网再次出现重复消息或孤儿临时消息。
