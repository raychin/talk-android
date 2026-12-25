# Android 聊天/会话列表加载骨架长期不消失优化计划

- 日期：2026-12-25
- 状态：**仅计划与代码分析，尚未修改代码**
- 关联计划：`PLAN-android-server-connection-compatibility.md`
- 涉及界面：会话列表（首页）、聊天会话页、相关 ViewModel / Repository

---

## 一、背景

现场出现“页面一直显示鱼骨图/骨架加载占位”的问题，需要区分：

1. 会话列表首页一直显示 `loading_content` 骨架；
2. 进入某个聊天会话后 `progressBar` 骨架一直不消失；
3. 这些问题与当前尚未修复的“Android 服务器连接兼容性计划”是否有关。

本文只处理**加载状态机及骨架显示的终止条件**，不修改 TLS、DNS、代理、NetworkMonitor 等服务器连接实现。

---

## 二、与服务器连接计划的关系

### 2.1 有因果关系的是聊天页

典型链路：

```text
Android 实际无法访问服务器（TLS 证书/握手/超时/DNS/代理等）
    ↓
聊天消息接口重试 4 次后返回 null
    ↓
Repository 只在内部 Log.e，不发出 messageFlow，也不设置加载失败状态
    ↓
ChatViewModel 一直保持 ChatMessageInitialState
    ↓
ChatActivity 的 progressBar 一直 VISIBLE
    ↓
用户看到永久鱼骨图
```

`PLAN-android-server-connection-compatibility.md` 解决的是前半段“为什么连不上”；本计划解决的是后半段“即使连不上，也不允许界面永久 Loading”。

### 2.2 会话列表首页关系较弱

首页是离线优先：

1. `OfflineFirstConversationsRepository.getRooms()` 先读取本地 Room 数据并 `emit`；
2. 即使本地为空，也会发空列表；
3. 然后才检查 `networkMonitor.isOnline` 并尝试请求服务器；
4. 服务器错误一般在 `getRoomsFromServer()` 内部被 catch，不影响前面的本地列表发射；
5. 首页收到第一次 `GetRoomsSuccessState` 后，若 `adapterWasNull=true`，会隐藏 `loading_content`。

所以单纯服务器连不上，首页通常应显示缓存或空状态，而不是永久鱼骨。仍可能长期鱼骨的路径：

- `GetRoomsErrorState` 只显示 Snackbar，没有隐藏鱼骨、没有停止 SwipeRefresh；
- `getRooms()` 在首次发射本地列表前异常退出；
- `onResume()` 因 EOL 等分支提前 return，导致 `fetchRooms()` 没有启动；
- `roomListFlow` 是无 replay 的 `MutableSharedFlow`，首次发射没有被 Activity 收集到；
- 没有任何独立“加载超时”终止骨架。

### 2.3 先不修复服务器连接计划，有没有影响？

**没有硬依赖，可以先做本计划。**

| 项目 | 只修本计划（服务器计划暂不做） |
|---|---|
| 永久鱼骨是否消失 | 可以。聊天页会从无限 Loading 转为明确错误/空/离线状态；首页错误分支可以隐藏骨架并显示重试 |
| 实际能否连上服务器 | **不能**。TLS、DNS、NetworkMonitor 等原因仍然存在，连接失败继续发生 |
| 有缓存的聊天 | 应立即显示缓存；后续拉取失败显示错误/离线提示，不阻止阅读历史 |
| 首次无缓存且服务器不可达 | 不再永久鱼骨，显示“加载失败/重试/离线” |
| 空会话（服务器成功但无消息） | 本计划可独立修好，显示明确空状态 |
| 会话列表 | 网络失败时可稳定从骨架进入缓存列表或错误/重试状态，而不是卡住 |
| 用户体验影响 | 服务器问题仍然存在，但由“无期限卡死”变为“可理解、可重试的失败”，不会让连接错误消失 |

结论：

- **本计划可以独立实施和验证**；
- 服务器计划决定“是否最终能连上”，本计划决定“连不上时界面是否正确结束加载”；
- 建议先做本计划作为兜底，再按证据推进服务器兼容计划，二者互不阻塞；
- 本计划不需要等待 TLS TrustManager 或 NetworkMonitor 方案确认。

---

## 三、当前代码证据

### 3.1 聊天页骨架显示与隐藏

`app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt`

- 进入页面时：
  ```kotlin
  binding.progressBar.visibility = View.VISIBLE
  ```
- `chatMessageViewState`：
  - `ChatMessageStartState` → 隐藏 `progressBar`，显示消息列表；
  - `ChatMessageUpdateState` → 隐藏 `progressBar`，显示消息列表；
  - `ChatMessageErrorState` → `// unused atm`，没有 UI 处理。

`progressBar` 是包含三块 `item_custom_incoming_text_message_shimmer` 的骨架容器。

### 3.2 消息 Flow 只在有消息发射时才发状态

`ChatViewModel.kt`：

```kotlin
val getMessageFlow = chatRepository.messageFlow
    .onEach {
        _chatMessageViewState.value =
            if (_chatMessageViewState.value == ChatMessageInitialState) {
                ChatMessageStartState
            } else {
                ChatMessageUpdateState
            }
    }.catch {
        _chatMessageViewState.value = ChatMessageErrorState
    }
```

没有消息发射时，状态不会迁移。

### 3.3 初始加载失败/空结果不会发射 messageFlow

`OfflineFirstChatRepository.kt`：

- `loadInitialMessages()` 在本地无消息时调用 `sync()`；
- 请求失败时 `getMessagesFromServer()` 重试最多 4 次，最后只打日志返回 `null`；
- `sync()` 返回 `null` 后不抛异常、不发状态；
- `newestMessageIdFromDb` 仍为 0；
- `handleMessagesFromDb(0)` 内：
  ```kotlin
  if (newestMessageIdFromDb.toInt() != 0) {
      ...
      if (list.isNotEmpty()) {
          handleNewAndTempMessages(...)
      }
  }
  ```
  条件不满足时 `_messageFlow` 不发射；
- `initMessagePolling(0)` 循环请求失败/空结果时也只记录日志；
- 因此 `ChatViewModel` 永远停留 `ChatMessageInitialState`，`progressBar` 保持 `VISIBLE`。

### 3.4 请求重试和超时较长

- OkHttp `connectTimeout/readTimeout/writeTimeout` 均 45 秒；
- `getMessagesFromServer()` 循环 `attempts = 1..4`，没有退避；
- 最坏一次初始加载要等数分钟；
- 失败后长轮询继续循环，UI 没有任何失败终态。

### 3.5 即使成功，但新会话没有任何消息，也可能一直鱼骨

- 本地无缓存；
- 服务器返回成功但消息列表为空；
- `sync()` 返回 `null/empty` 时 `handleMessagesFromDb(0)` 不发射；
- 直到第一条真实消息到来才离开 Loading；
- 这是独立于网络故障的状态机缺陷。

### 3.6 首页骨架

`ConversationsListActivity.kt`：

```kotlin
conversationsListViewModel.getRoomsViewState.observe(this) { state ->
    when (state) {
        is GetRoomsSuccessState -> {
            if (adapterWasNull) {
                adapterWasNull = false
                binding.loadingContent.visibility = View.GONE
            }
            initOverallLayout(state.listIsNotEmpty)
            binding.swipeRefreshLayoutView.isRefreshing = false
        }

        is GetRoomsErrorState -> {
            Snackbar.make(...).show()
        }
    }
}
```

问题：

- Error 分支不处理骨架，不停止刷新；
- 只有第一次 Success 才隐藏骨架；
- 没有 Start 状态对应 UI、没有超时结束；
- `GetRoomsErrorState` 在 `getRoomsFlow.catch` 才触发，而仓库通常把网络异常在内部 catch 掉，实际更难进入 Error，可能显示空状态而不是错误。

---

## 四、目标与非目标

### 目标

1. 聊天页每次进入后，首次加载必须在有限时间内进入明确的终态：
   `Content / Empty / Offline / Error`；
2. 任何网络失败、HTTP 错误、空响应、非常空的会话，都不能让骨架永久显示；
3. 有本地缓存时优先显示历史消息，不用鱼骨遮住内容；
4. 首页错误时隐藏骨架、停止刷新，并提供重试/缓存列表；
5. 错误、离线、空状态可区分，用户能重试；
6. 不依赖服务器兼容计划即可独立开发、测试、回滚。

### 非目标

- 不修改 TLS/证书信任逻辑；
- 不修改 DNS、IPv6、代理、NetworkMonitor 的 `VALIDATED` 判定；
- 不保证连接成功率提升（由服务器兼容计划负责）；
- 不重做整个聊天分页/WebSocket 架构；
- 不把无限重试改成无限请求。

---

## 五、推荐方案

### 方案 1：明确初始加载状态（推荐）

建议把“消息流”和“首次加载是否完成”分开建模，避免把 UI Loading 结束条件绑定在是否有消息发射上。

#### 状态定义

可在 Chat 相关层新增：

```kotlin
sealed interface InitialLoadState {
    data object Loading : InitialLoadState
    data object Content : InitialLoadState
    data object Empty : InitialLoadState
    data object Offline : InitialLoadState
    data class Error(val message: String? = null) : InitialLoadState
}
```

或复用 `ChatViewModel.ViewState` 新增平级状态，不能只靠 `messageFlow` 是否发射推断。

#### Repository 责任

`OfflineFirstChatRepository.loadInitialMessages()`：

1. 加载中 → 发布 Loading；
2. 本地有缓存时先发出消息，再标记 `Content`；
3. 本地无缓存且 `networkMonitor.isOnline == false` → `Offline`；
4. 请求成功且有消息 → `Content`；
5. 请求成功但消息为空 → `Empty`；
6. 请求失败（超时/TLS/DNS/HTTP 4xx/5xx） → `Error`；
7. 不论成功/失败，都必须进入终态，不能只留日志；
8. 进入终态后，后台 polling 可继续；后续收到第一条消息时从 `Empty` 转 `Content`。

注意：不能用 `_messageFlow.emit(emptyList())` 同时代表“成功但空”和“网络失败”，必须保留区分。

#### ViewModel / Activity 责任

- `ChatActivity` 只观察 `initialLoadState`：
  - `Loading`：progressBar 可见；
  - `Content`：隐藏 progressBar，显示 messagesListView；
  - `Empty`：隐藏 progressBar，显示空会话提示（可新增空状态布局/文案）；
  - `Offline`：隐藏 progressBar，显示现有 offline 页；
  - `Error`：隐藏 progressBar，显示错误+重试按钮或复用 offline/错误布局。
- 删除“仅当 `_messageFlow` 发消息才隐藏 progressBar”的隐含依赖；
- `ChatMessageErrorState` 不再 `unused atm`，要么合并，要么明确废弃。

### 方案 2（最小改动兜底）

如果不希望新增完整 sealed 状态：

1. `handleMessagesFromDb(newestMessageId)` 在 id==0 时也发射：
   ```kotlin
   _messageFlow.emit(Triple(false, false, emptyList()))
   ```
   ChatViewModel 会从 Initial→Start/Update，ChatActivity 即隐藏 progressBar；
2. `sync()` 返回 null 时也发一个独立 `_generalUIFlow.emit(CHAT_LOAD_FAILED)`；
3. ChatActivity 收到新增的 CHAT_LOAD_FAILED 后隐藏 progressBar，显示错误/重试页；
4. 空聊天时显示空消息提示，而不是空白。

此方案改动小，但仍建议新增语义清晰的状态，避免 `emptyList` 歧义。

---

## 六、首屏骨架单独处理

### 6.1 全局 UI 状态

`ConversationsListActivity` 建议渲染：

```text
首次加载且无缓存 → Skeleton
首次加载完成且有缓存/在线结果 → 列表
首次加载成功但为空 → 空会话状态
首次加载失败 → 错误 + 重试（隐藏骨架，停止刷新）
有缓存时刷新 → 保留列表 + SwipeRefresh/顶部网络提示
```

### 6.2 修复 `GetRoomsErrorState`

至少：

```kotlin
is GetRoomsErrorState -> {
    binding.loadingContent.visibility = View.GONE
    binding.swipeRefreshLayoutView.isRefreshing = false
    // 显示可重试错误布局或错误 Snackbar+重试按钮
}
```

### 6.3 不要吞掉网络错误

`OfflineFirstConversationsRepository.getRoomsFromServer()` 当前 catch 后返回 `null`，ViewModel 无法区分：

- 服务器成功返回空列表；
- 服务器失败但本地为空；
- 服务器失败但有本地缓存。

建议返回结果类型，例如：

```text
Cached(list)
RefreshSuccess(list)
RefreshError(hasCache, throwable)
```

或 Repository 同时维护 `syncState`：

```text
Refreshing
Success
Failed(hasCachedData)
```

UI：

- 有缓存 + 刷新失败 → 保留缓存列表，显示“刷新失败/离线”提示；
- 无缓存 + 刷新失败 → 隐藏骨架，显示错误+重试；
- 无缓存 + 成功但空 → 空状态；
- 有缓存 + 成功 → 正常列表。

### 6.4 Start 状态处理

- 如果已经有 adapter/缓存，`GetRoomsStartState` 不应重新显示整页骨架；
- 只有 `adapterWasNull && 本地无缓存` 才显示骨架；
- 再次绑定或旋转后由已保存列表恢复并隐藏骨架；
- 首次进入加最大 Loading 超时（例如 10–15 秒）；超时后显示重试态，不无限等待。

### 6.5 `getRoomsFlow` 首次发射可靠性

- 当前 `roomListFlow` / `messageFlow` 是 `MutableSharedFlow` 无 replay；
- UI 重建、后台挂起或协程启动顺序可能错过首次状态；
- 首屏状态建议用 `StateFlow` 或可重放的一次性状态，确保新订阅者能拿到当前终态；
- 至少 ViewModel 应保存当前 loadState，不让 Activity 只能等下一次 emit。

---

## 七、超时与重试建议

### Chat 首次加载

- 首次请求不要用 4 次 × 45 秒的完全隐藏重试；
- 建议：
  - 总首次加载反馈时间控制在约 10–15 秒；
  - 首轮失败后先显示“加载失败，点击重试”或“网络较慢，重试”；
  - 自动重试放到后台/网络恢复时；
  - HTTP 401/403/404 不重试；TLS 证书错误转证书流程；超时/连接失败可重试；
  - 后续每次重试后更新 state，重试仍显示 Loading 但必须有上限。

### Conversation 首次加载

- 本地缓存发射应立即结束骨架；
- 在线刷新失败显示错误条/重试，不恢复整页骨架；
- `GetRoomsErrorState` 必须停止 `isRefreshing`。

---

## 八、涉及文件（建议）

| 文件 | 建议修改 |
|---|---|
| `chat/data/network/OfflineFirstChatRepository.kt` | 新增初始加载状态流；所有 sync 成功/空/失败路径发终态；空列表也完成 Initial load |
| `chat/viewmodels/ChatViewModel.kt` | 暴露 `initialLoadState`，失败/空状态明确映射；不再仅由 messageFlow 驱动 Loading |
| `chat/ChatActivity.kt` | 按状态控制 progressBar、messagesList、offline、错误/空状态；添加重试入口 |
| `conversationlist/viewmodels/ConversationsListViewModel.kt` | ViewState 保留 cache/source/error 信息；避免 ErrorState 不可达 |
| `conversationlist/ConversationsListActivity.kt` | Error 隐藏骨架、停止刷新、显示重试；只有首次无缓存才显示 skeleton |
| `conversationlist/data/network/OfflineFirstConversationsRepository.kt` | 网络失败不静默吞；返回同步结果状态；空缓存失败交给 UI 显示错误 |
| `res/layout/activity_chat.xml` / 相关布局 | 如需，增加空会话/加载失败/重试视图（优先复用现有 offline 布局） |

---

## 九、验证矩阵

| # | 场景 | 预期 |
|---|---|---|
| V1 | 无本地缓存 + 服务器正常 + 有消息 | Loading → Content，骨架消失 |
| V2 | 无本地缓存 + 服务器正常 + 会话为空 | Loading → Empty，显示“暂无消息”，不是无限鱼骨 |
| V3 | 无本地缓存 + 服务器超时/TLS/DNS失败 | 有限时间内 Loading → Error/Offline，显示重试，无永久骨架 |
| V4 | 有本地缓存 + 服务器失败 | 直接显示缓存消息，不被骨架遮挡；提示离线/刷新失败 |
| V5 | 本地无缓存 + NetworkMonitor=false | Loading → Offline，不显示无限鱼骨 |
| V6 | 进入聊天后服务器慢慢返回第一条消息 | Loading 有上限，可先错误，后续消息到达仍可更新为 Content |
| V7 | 首页首次无缓存，服务器失败 | 骨架结束 → 错误/重试，不无限骨架 |
| V8 | 首页有缓存，刷新失败 | 保留列表，不重新显示整页骨架，停止刷新动画 |
| V9 | 首页 `GetRoomsErrorState` | 骨架 GONE，`isRefreshing=false`，显示重试 |
| V10 | 旋转/后台恢复 | 不因 SharedFlow 丢首次事件回到永久 Loading |
| V11 | 不修复服务器兼容计划 | 连接失败仍存在，但用户看到可知的错误/重试而不是永久骨架 |

---

## 十、实施优先级与决定

### P0

- 聊天页初始加载：无论成功、空、失败，都必须进入终态并隐藏 `progressBar`；
- 首页 `GetRoomsErrorState` 隐藏骨架并停止刷新；
- 首次无缓存失败显示错误/重试，不能空白/无限骨架。

### P1

- 拆分 cache/source/error UI 状态；
- 本地缓存优先展示，刷新失败保留缓存；
- 首次加载超时与重试入口；
- 修复无 replay Flow 导致的状态丢失风险。

### P2

- 统一鱼骨组件使用规范、动画时长与可访问性；
- 监控上报：页面进入后超过 N 秒仍 Loading 的会话/账号信息（不含敏感内容）；
- 把服务器连接失败原因映射成更精确的提示（证书/超时/离线/服务器错误）。

### 当前决定

- 本计划**可独立于 `PLAN-android-server-connection-compatibility.md` 实施**；
- 不先修服务器计划不会阻止本计划解决永久鱼骨；
- 服务器计划决定连通性，本计划保证所有连接结果都有可结束的加载 UI；
- 本文件为新增计划，不修改业务代码。
