# 会话内本地文件/图片临时消息与上传进度改造计划（阶段二）

- 日期：2026-12-25
- 状态：**仅计划与可行性分析，待评估；尚未修改代码**
- 前置计划：`PLAN-upload-progress-foreground.md`（阶段一：上传进度/通知基础设施）
- 取代：`PLAN-file-temp-message.md`（早期草案，含不可靠假设，禁止直接按旧稿实施）
- 目标：实现“微信式”先本地显示、后台上传、失败重试/取消、成功后由服务器消息替换；任务栏不展示上传进度。

---

## 一、先说清楚：“微信的文件上传方式”是什么

微信未开源，无法确认其内部实现细节；从公开可观察行为看，它的核心不是“上传完才显示一条消息”，而是**乐观本地消息 + 后台传输 + 服务端确认替换**：

1. 用户选择图片/文件后，会话里立刻出现一条本地消息（缩略图或文件卡片）；
2. 消息带本地传输状态和进度，用户可继续聊天、退出会话；
3. 上传在后台进行，重新进入会话仍能看到这条本地消息及进度/状态；
4. 失败时本地消息保留，可重试/取消；
5. 上传并分享成功后，本地临时消息变为服务器生成的正式消息；别人也能看到；
6. 收到服务端回显时，与本地消息按客户端标识去重/关联，不产生两条。

Nextcloud Talk Web 已有同类机制参考：

- `nctalk-web/spreed/src/utils/prepareTemporaryMessage.ts`：为临时消息生成 `referenceId`；
- `nctalk-web/spreed/src/store/fileUploadStore.js`：先创建临时消息及本地 URL，上传并分享，状态有 `initialised → pendingUpload → uploading → successUpload → sharing → shared/failedUpload`；
- `filesSharingServices.ts`：分享文件时向 OCS files_sharing API 传：
  ```text
  shareType=10
  path=remotePath
  shareWith=roomToken
  referenceId=<客户端临时消息标识>
  talkMetaData=<caption/reply/thread 等 JSON>
  ```
- Nextcloud Server `apps-extra/spreed/lib/Chat/SystemMessage/Listener.php` 的分享事件监听会从 share 请求读取 `referenceId` 并写入生成的聊天消息。服务端 `ChatManager` 对 referenceId 做 trim 并截断到 64 字符。

所以 Android 正确路线是：

> 复用服务器文件分享生成聊天消息的标准链路，并且把同一个 `referenceId` 从本地临时消息带到 share 请求；服务端回显的 message.referenceId 用来替换本地条目。

**不要采用旧计划 `PLAN-file-temp-message.md` 中“客户端再调用 sendChatMessage 手动确认”的方案**：服务器分享本身会生成聊天消息，再发一条会重复。也不应把本地文件伪造成一个最终正式 `ChatMessageEntity` 后等待可能不会返回的普通发送确认。

---

## 二、当前 Android 缺口

### 2.1 已有文字临时消息基础

- `ChatMessageEntity.isTemporary`、`referenceId`、`sendStatus`；
- `SendStatus` 已有 `PENDING/SENDING/SENT_PENDING_ACK/FAILED`；
- `OfflineFirstChatRepository` 有 `getTempMessagesForConversation`、`getTempMessageForConversation`、`handleNewAndTempMessages`、删除/重发等逻辑；
- 现有文字临时消息靠 `referenceId` 在长轮询/推送回来时删除临时行、插入正式消息。

这些能说明方向可行，但文字临时消息的状态机较绕，不能简单把所有文件上传塞进现有 `SendStatus` 和 `handleNewAndTempMessages` 旧逻辑中。

### 2.2 文件目前没有临时消息

- `ChatViewModel.uploadFile()` 直接调用 `UploadAndShareFilesWorker.upload(fileUri,...)`；
- `UploadAndShareFilesWorker` 直接上传文件，成功后通过 `ChunkedFileUploader.assembleChunks`/`FileUploader` 调用 `ShareOperationWorker.shareFile()`；
- `ShareOperationWorker` 用 `blockingSubscribe` 注册错误只打日志，最终永远 `Result.success()`；
- 上传成功即取消进度通知，但聊天中真正文件消息尚未产生；
- 失败只在后台通知，不在会话列表中保留可重试的本地消息。

### 2.3 `NcApi.createRemoteShare` 当前缺少 referenceId 入参

Android `NcApi.java`：

```java
@FormUrlEncoded
@POST
Observable<GenericOverall> createRemoteShare(
    @Header("Authorization") String authorization,
    @Url String url,
    @Field("path") String remotePath,
    @Field("shareWith") String roomToken,
    @Field("shareType") String shareType,
    @Field("talkMetaData") String talkMetaData);
```

Web 会传 `referenceId`，服务端 Listener 会读取并写入消息。Android 当前没传，所以服务端回显没有可用于匹配的客户端标识。

**阶段二必须补：**

```java
@Field("referenceId") @Nullable String referenceId
```

并修改所有调用方（主要是 `ShareOperationWorker`）；保持其他分享调用兼容可给 null/空字符串，但上传文件必须传。

### 2.4 旧计划不可直接采用的问题

`PLAN-file-temp-message.md` 存在的问题：

- 误以为文件 share 创建的消息不可靠携带 referenceId，建议主动再发 confirm 消息，实际会重复；
- 建议将 `messageType` 写成 `MessageType.SINGLE_NC_ATTACHMENT_MESSAGE.name`，与服务端消息类型/当前渲染真实模型未必一致；
- 直接存 Content URI，进程死亡/权限回收后不可用；
- 只展示静态状态，没有真实进度持久化；
- 失败重发调用文字消息 `resendChatMessage`，不适用文件；
- 只修改 `PreviewMessageViewHolder`，但当前规范要求新增功能优先 Compose，不应继续扩大旧 ViewHolder；
- 24 小时自动删除失败临时消息可能造成用户数据丢失。

本计划明确**取代**旧计划。

---

## 三、核心目标与边界

### 目标

1. 选择图片/文件后，会话列表立刻显示本地临时消息：
   - 图片：本地缩略图预览；
   - 文件：文件图标/类型、文件名、大小；
   - 本地“发送中”状态和进度条。
2. 退出当前会话或旋转/页面重建，再进入后仍能读取本地消息、当前上传阶段与进度。
3. 上传失败时本地消息保留，可直接点击“重新发送”或“取消”。
4. 上传/分享成功且收到服务器文件消息后，用服务端正式消息替换本地临时消息，且不重复。
5. 与服务端文件消息的关联优先用 `referenceId`，不靠文件名/时间猜测。
6. 阶段二暂定采用策略 A：保留阶段一修复后的上传通知/前台服务，与会话内本地消息进度并存；无通知策略 B 仅保留为后续优化。
7. 上传/进度/失败状态持久化，进程回收或 App 重启后可恢复或明确进入可重试状态。

### 非目标

- 不实现微信私有协议或压缩策略；
- 不重写所有消息同步/推送系统；
- 不修改文字临时消息已工作的发送逻辑（除非抽出公共工具）；
- 不改变服务器 API 协议（使用已有 referenceId/talkMetaData）；
- 暂不实施无通知后台策略 B；Android 在零通知条件下大文件后台不保证持续执行（见第九节，B 仅保留为后续优化）；
- 本阶段暂不包含语音录制消息的本地预览，先覆盖选择的图片/普通文件；语音上传可后续复用同一模型。

---

## 四、端到端流程

### 4.1 正常流程

```text
用户从聊天页选择图片/文件
  ↓
发送入口（ViewModel → UploadRepository）
  1. 复制文件到 App 私有暂存目录（可选压缩/缩略图生成）
  2. 生成稳定 clientReferenceId（<=64 字符）
  3. 写 PendingUploadEntity: phase=QUEUED, progress=0
  4. Room Flow 立刻发射 → 会话内显示本地临时消息
  5. enqueueUniqueWork(referenceId, KEEP/REPLACE, UploadWorker)
  ↓
Worker: phase=UPLOADING, bytes=...
  - 分块上传/普通上传
  - 每次累计字节写入 PendingUploadEntity（节流）
  - 会话内进度条由 Room Flow 自动更新，不依赖通知或 Activity 存活
  ↓
上传完成: phase=UPLOADED
  ↓
同步调用 createRemoteShare(path, shareWith, shareType=10,
                          referenceId=<同一个>, talkMetaData)
  phase=SHARING
  ↓
Share API 成功: phase=WAITING_ECHO（不是最终成功）
  ↓
长轮询/推送/主动刷新收到服务端 file 消息，message.referenceId 匹配
  ↓
Room 事务:
  - 插入/更新服务器消息
  - 删除 PendingUploadEntity/本地临时消息
  ↓
Flow 发射 → 本地卡片消失、正式文件/图片消息出现
```

### 4.2 失败流程

```text
任意阶段失败:
  - phase=FAILED
  - 记录 failedPhase: PREPARE / UPLOAD / SHARE
  - 记录 errorCode（可映射成简短 UI 文案）
  - 保留 localFilePath 和临时消息
  - 进度可保留或显示上次值，UI 显示失败/重发/取消
```

### 4.3 取消流程

- 用户点本地消息的“取消”；
- WorkManager `cancelUniqueWork(referenceId)`；
- Worker `onStopped()` 中断/标记取消，分块上传 abort 并尽力删除服务器临时分块；
- 更新数据库：删除临时消息（或短时显示已取消后删除）；
- 删除 App 私有暂存文件；
- 通知/前台状态由 renderer 响应 phase CANCELLED 清理；
- 如果已进入 SHARING/WAITING_ECHO，取消语义复杂：服务器可能已经创建正式消息，此时不应宣称已取消。建议：
  - QUEUED/UPLOADING：可取消；
  - UPLOADED/SHARING：显示“正在发送”，不提供取消，或取消仅放弃等待但正式消息可能仍出现；
  - WAITING_ECHO：只等待/重试同步，不允许本地撤回。

---

## 五、数据模型设计

### 5.0 referenceId 存储方式评估

推荐：**Room 的 PendingUploadEntity 作为唯一可靠来源，referenceId 建唯一索引；`workId` 等调度辅助字段可同表保存。**

| 方案 | 是否能跨进程/重启 | 并发与事务 | 评估 |
|---|---|---|---|
| Room/SQLite（推荐） | 是 | 支持事务、唯一约束、Flow 查询 | 与消息替换、进度、取消可在同一数据层一致管理 |
| `SharedPreferences`/DataStore | 是 | 仅单 key/value，不适合列表/原子业务 | 只可存简单映射，不推荐作唯一来源 |
| App 私有 JSON/文件 | 是但易损坏 | 无事务、并发写需自己处理 | 不推荐 |
| WorkManager inputData/outputData | WorkManager DB 持久化 | 只适合任务元数据，不便于按会话查询/清理 | 可复制一份 referenceId 作为入口参数，但不是主存储 |
| 内存 Map/StateFlow | 否 | 进程死亡即丢，不能用于待发送恢复 | 只适合阶段一瞬时通知进度 |
| Intent/ViewModel SavedState | 页面重建短期 | 进程/任务恢复不完整 | 仅界面临时传值，不可作主存储 |

建议同时保留两处副本：

1. DB 中 PendingUploadEntity.referenceId：业务主记录、唯一索引、进度/阶段/本地文件路径；
2. Worker inputData.referenceId：让任务独立可识别，配合 unique work name；启动时仍回查 DB 验证行存在。

不推荐从文件名/路径/时间哈希现场推算 referenceId：重命名、同名、重复重试会不稳定/碰撞。生成一次 UUID/SHA 后持久化。

### 5.1 推荐：独立 PendingUploadEntity 表（Room v24）

不要继续往 `ChatMessageEntity` 增加上传专用字段。临时文件是“传输任务”，不是服务器 ChatMessage；独立表更清晰，避免服务端消息同步/替换逻辑误处理进度字段。

建议字段：

```text
PendingUploadEntity
  referenceId           TEXT PK      // 客户端生成，<=64，稳定不变
  accountId             INTEGER
  roomToken             TEXT
  internalConversationId TEXT
  threadId              INTEGER?      // 若线程消息支持
  parentMessageId       INTEGER?      // 回复目标
  actorId               TEXT
  actorDisplayName      TEXT
  caption               TEXT?
  localFileName         TEXT
  localMimeType         TEXT
  localSizeBytes        INTEGER
  localFilePath         TEXT          // App 私有目录，不是临时 Content URI
  localThumbnailPath    TEXT?         // 图片可选；也可直接 Coil 加载本地文件
  mediaKind             TEXT          // IMAGE / FILE
  phase                 TEXT          // QUEUED/UPLOADING/UPLOADED/SHARING/WAITING_ECHO/FAILED/CANCELLED
  uploadedBytes         INTEGER       // 持久化当前累计
  totalBytes            INTEGER
  remotePath            TEXT?         // 上传目标路径，重试 share 不再换路径
  workId                TEXT?         // WorkManager UUID 字符串，用于取消/对账
  failedPhase           TEXT?
  errorCode             TEXT?
  createdAt             INTEGER
  updatedAt             INTEGER
```

索引：`(internalConversationId, createdAt)`；`referenceId` 唯一；Work name 也用 referenceId。

可选：独立 `localTempId` 作为内部主键，referenceId 唯一索引；如果直接使用 referenceId 主键更简单。

### 5.2 与 ChatMessage 的关系

不把 PendingUploadEntity 行当成 ChatMessageEntity 插入消息表。渲染层需将两类消息按时间合并：

```text
ChatMESSAGE timeline = server/offline ChatMessage list
                    + local pending upload list
                    merged by timestamp/id
```

推荐新增 UI model：

```kotlin
sealed interface ChatTimelineItem {
    data class ServerMessage(val message: ChatMessage) : ChatTimelineItem
    data class PendingFileUpload(val upload: PendingUploadUiModel) : ChatTimelineItem
}
```

Repository/ViewModel 组合 Room Flow：`chatMessageDao.observe...` + `pendingUploadDao.observe(conversationId)`，按 `timestamp` 与本地唯一 ID 排序。这样：

- 临时消息不会污染 `getTempMessages` 的文字发送流程；
- 进度更新只更新 PendingUploadEntity，不会触发整个消息表重写；
- 服务器消息插入后 pending 行删除，Flow 自动切换；
- 现有文字临时消息不动。

### 5.3 Domain/UI Model

```kotlin
enum class PendingUploadPhase {
    QUEUED,
    UPLOADING,
    UPLOADED,
    SHARING,
    WAITING_ECHO,
    FAILED,
    CANCELLED
}

data class PendingUploadUiModel(
    val referenceId: String,
    val actorId: String,
    val actorDisplayName: String,
    val localFilePath: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val mediaKind: MediaKind,
    val caption: String?,
    val phase: PendingUploadPhase,
    val uploadedBytes: Long,
    val totalBytes: Long,
    val progressPercent: Int?,
    val canRetry: Boolean,
    val canCancel: Boolean,
    val createdAt: Long,
    val errorMessage: String?
)
```

`progressPercent` 由 domain 计算，不直接信任持久值；`totalBytes<=0` 时为 null/indeterminate。

### 5.4 Room 迁移

- 当前 TalkDatabase `version=23`；
- 新增 PendingUploadEntity 需升到 24，添加 MIGRATION_23_24 或 AutoMigration（视项目迁移方式）；
- 同步更新 `app/schemas/` schema JSON、数据库迁移测试；
- 旧库无损，新表默认空；
- 降级/卸载回滚导致未发送临时任务丢失需接受：它们是未发送草稿，不是服务器消息；
- 若发布后回滚旧版本，旧版本不识别新表；数据库降级可能阻止启动，需要发布策略确认（通常 Room 迁移版本只升不降）。

---

## 六、本地文件准备与持久化

### 6.1 先复制到 App 私有目录

用户选择的是 Content URI，如 Photo Picker/SAF/DocumentProvider 返回的 URI：

```text
只在当前授权/进程内可能可用，进程死亡/权限回收后失效
```

所以选择后、创建临时消息前：

1. 在 `context.filesDir` 或 `context.noBackupFilesDir` 下建立专用目录，例如 `pending_uploads/<referenceId>/`；
2. 流式复制到 `source.<extension>`；
3. 读取并保存显示文件名、MIME、字节数；MIME 缺失用扩展名/MimeTypeMap 兜底；
4. 后续上传、预览、重试只访问 App 私有副本；
5. 成功后待服务器消息替换本地行再清理副本；失败/取消保留直到用户处理或删除；
6. 原始用户文件永不删除。

安全/体验：

- 不把本地绝对路径写入日志或服务器；
- 私有目录已受 Android sandbox 保护；
- 复制失败（空间不足/读取权限失效）→ 不创建“可重试上传”假消息，显示明确错误；
- 可对大图生成缩略图，避免列表解码原图 OOM；缩略图也存私有目录，
- 控制副本最大存储，取消/成功后清理；可选过期清理只清无对应 pending 行的孤儿文件，不静默删失败消息。

### 6.2 发送入口改造

`ChatViewModel.uploadFile()` 目前直接发 Worker。改为调用 `UploadRepository.enqueueFileUpload(...)`：

- 输入：URI、文件名/MIME/大小、conversation、threadId、replyTo、caption、isVoiceMessage 等；
- 先生成 referenceId，再准备本地副本并插 PendingUploadEntity，然后 enqueue Work；
- ViewModel 不在 Composable/Activity 里做 IO；
- 新业务逻辑放 ViewModel/Repository/UseCase，UI 仅 observe。

---

## 七、上传执行与进度持久化

### 7.1 建议合并上传+分享为同一可观测 Worker

当前：

```text
UploadAndShareFilesWorker → 上传完成 → ShareOperationWorker.enqueue()
                                         返回 success 永远
```

问题：

- 上传成功和分享成功状态割裂；
- 分享失败无法重试；
- Worker 已结束时本地状态无法知道 share 结果；
- 分段重试可能重复上传或换路径。

阶段二建议：

- 在上传 Worker 上传完成后**同步执行 share 请求**（Rx blocking 转同步，或用 CoroutineWorker + await），拿到结果/异常；
- `ShareOperationWorker` 之外的其他调用方仍可使用旧逻辑，但文件上传路径统一走新 Worker；
- 分享成功只设置 `WAITING_ECHO`，不直接删除本地消息；
- 只有服务器正式消息出现（referenceId 匹配）才替换。

### 7.2 Worker 输入

```text
referenceId
accountId / roomToken / internalConversationId
localFilePath（或由 referenceId 查 PendingUploadEntity）
parentMessageId / threadId / caption
```

Worker 以 `referenceId` 从 Repository 查完整任务，避免 inputData 复制大量字段不一致。需要确保 work 启动前 DB 已提交行（事务顺序：写本地副本 -> insert row -> enqueue）。

### 7.3 阶段状态

```text
QUEUED → UPLOADING → UPLOADED → SHARING → WAITING_ECHO → (server echo) → removed/replaced
              ↘ FAILED(UPLOAD)   ↘ FAILED(SHARE)
任意可取消阶段 → CANCELLED
```

`UPLOADED` 只是内部瞬态，UI 可显示“正在发送…”或100%进度+“处理中”。不要把上传字节100%立即显示“已发送”，因为 share/服务器消息还没成功。

### 7.4 进度写入

- 复用阶段一的 `UploadTaskSnapshot` 字节模型；
- 阶段二把 source 换成 Room/DAO 持久化；
- 更新频率：
  - 按百分比变化且距上次写 >= 100ms；
  - 每个 chunk 结束/阶段切换强制写入；
  - 最后100%flush；
- 用单事务更新 `uploadedBytes,totalBytes,phase,updatedAt`，避免多条 flow 抖动；
- UI 只 observe Room，不直接订阅 Worker 内部回调；
- App 进程死亡时已写进度保留；重启恢复后以服务端实际已有 chunk 重新校准，不倒退显示旧值。

### 7.5 任务重启/对账

App 启动或进入会话时：

1. 读取 PendingUploadEntity 非终态行；
2. 查 WorkManager `getWorkInfoById`/unique work 状态：
   - RUNNING/ENQUEUED → 继续等进度；
   - SUCCEEDED 但行还在 → 触发同步/补查聊天接口，找 referenceId；
   - FAILED/CANCELLED → 根据 work output/异常映射为失败/取消；
   - 没对应 work（进程清理/enqueue失败）→ 标 FAILED，允许重发，不自动伪装成功；
3. `WAITING_ECHO` 超时 → 主动拉一次聊天消息；仍无则标“等待确认/重试同步”，不重复上传；
4. 不静默删除失败临时文件（不同于旧稿 24h 自动删）。

---

## 八、服务端正式消息关联（最关键）

### 8.1 首选机制：share API 的 `referenceId`

证据链：

- Web 临时消息生成 referenceId；
- Web `shareFile` POST `/ocs/v2.php/apps/files_sharing/api/v1/shares`，参数包含 `referenceId`；
- Server `SystemMessage\Listener` 从 request 读取 `referenceId`，调用 `ChatManager::addSystemMessage` 写入生成的消息；
- 消息序列化包含 `referenceId`。

Android 改造：

1. `NcApi.createRemoteShare` 增加 `@Field("referenceId")`；
2. `ShareOperationWorker`/新上传 Worker 把 PendingUploadEntity.referenceId 传入；
3. `talkMetaData` 只放 caption/replyTo/messageType/silent/threadTitle 等，不要把 referenceId 只塞 JSON；
4. referenceId 用客户端生成的稳定不透明值：UUID 去横线 32 hex 或 SHA-256 hex 64；必须 <=64 字符（服务端截断）；
5. 同一任务重试必须复用同一个 referenceId，不能重新生成。

### 8.2 服务端回显到达时的原子替换

在服务端消息入库的公共路径（长轮询结果、推送、主动 refresh、单条获取都应收敛到同一 upsert/ingest 方法）：

```text
收到服务器聊天消息 M，M.referenceId = R
  → repository.completePendingUpload(R, M, accountId, roomToken)
      → Room withTransaction:
          if PendingUpload where referenceId=R exists:
              insert/upsert M into ChatMessages
              delete PendingUpload R
          else:
              upsert M normally
      → 清理本地暂存文件（异步，失败只记日志不阻塞 UI）
```

要求：

- 必须按 `accountId + roomToken + referenceId` 匹配，避免跨账号/跨会话碰撞；
- 插入正式消息与删 pending 在同一事务，不能出现两者同时消失/同时显示；
- 若服务器消息先到（比 share API 返回还早）：事务先完成替换；Worker 后收到成功响应时发现 pending 行已不存在，只能幂等 no-op，不能重新插入或回退状态；
- 若 share API 成功先到：置 WAITING_ECHO，等待轮询/推送；不删除 pending；
- 若同 referenceId 重复回显：ChatMessages 唯一键/upsert 去重，pending 已删就正常 upsert 一条；不能出现两条本地/服务器消息；
- 不能在 sync 中只看到服务器消息就立即删除其他 pending；必须逐个 ref 匹配。

### 8.3 duplicate/race 场景

| 时序 | 预期 |
|---|---|
| Upload完成→Share成功→Echo后到 | WAITING_ECHO → Echo事务替换 |
| Echo先到（长轮询）→Share响应后到 | Echo先替换删pending；响应只幂等确认 |
| Echo重复两次 | 服务器消息按 id/referenceId upsert 一次；不重复视图 |
| App重启时 Echo已入库但 pending 未删 | 对账发现 ref匹配→补删 pending/清理文件 |
| pending行已被替换，Worker retry成功 | 不再创建本地/服务器确认消息 |
| Share请求超时但服务器实际已处理 | 先刷新查找 referenceId；找到→视为成功；找不到才能按策略重试，可能产生重复需服务端去重 |
| 同名文件不同用户/不同时间 | 只按 referenceId，不按文件名误配 |
| 同一文件同时发两次 | 两个不同 referenceId，各有独立 pending/进度 |

### 8.4 旧服务器/意外无 referenceId 的回退

虽然当前 Web/服务端支持 referenceId，仍需健壮：

- 首选等待/刷新到带同 referenceId 的服务器消息；
- 只有明确确认服务端版本不支持 referenceId 时才启用受限回退匹配：
  - 同账号、同 room、当前用户 actor；
  - 上传后时间窗口内新出现的 file 消息；
  - 远端文件路径/文件名与 `remotePath`/上传结果一致；
  - 只匹配唯一候选，多个候选不猜；
- 回退匹配必须记录日志但不含敏感路径；
- 不建议长期用文件名匹配作为主机制。

### 8.5 服务端文件消息形态

Nextcloud 分享文件会生成 `file_shared` 系统消息/rich object，客户端已有附件渲染逻辑。需确认：

- 本地预览图片与正式服务器图片消息视觉一致；
- 本地临时文件卡片字段与正式文件卡片可衔接；
- 服务端返回的 messageId/actor/timestamp 以服务器为准，不能把本地临时 id 当正式 id。

---

## 九、UI/UX 设计

### 9.1 临时消息外观

沿用当前聊天消息左右布局；只为自己创建的 pending 显示在 outgoing 右侧，样式与正式 outgoing 一致。

图片：

- 本地缩略图（Coil 从私有路径加载，`memory/disk`可缓存缩略图）；
- 圆角图片缩略图；
- 覆盖半透明遮罩 + 进度环/水平进度条 + `上传中 45%`；
- 失败显示红色重试图标/“发送失败”；
- caption若有在图片下方显示，与正式媒体消息一致。

普通文件：

- 文件类型图标 + 文件名（省略中间保留扩展名）+ 大小；
- 下方水平进度条（ProgressIndicator）；
- 状态文字：等待发送/上传中/正在发送/发送失败；
- 失败时显示操作按钮：`重新发送`、`取消`（或长按弹出，但需求是“可点击”优先直接按钮/可点击状态区域）。

### 9.2 状态映射

| phase | 文案 | 进度 | 操作 |
|---|---|---|---|
| QUEUED | 等待发送 | indeterminate/0 | 取消 |
| UPLOADING | 上传中 x% | determinate | 取消 |
| UPLOADED/SHARING | 正在发送… | 100%或indeterminate处理中 | 暂不提供取消 |
| WAITING_ECHO | 正在确认… | 处理中 | 可选“重新同步” |
| FAILED | 发送失败：网络/文件/分享 | 保留最后值或隐藏 | 重新发送、取消 |
| CANCELLED | 本地已移除 | - | - |

### 9.3 Compose 与 MVVM

依据 `AGENTS.md`：

- 新 UI 用 Compose，不新增 RecyclerView/ViewHolder；
- 在现有聊天列表 Compose item 模型中加入 `PendingFileUpload` 分支；
- `ChatViewModel` 暴露 `StateFlow`，UI `collectAsStateWithLifecycle`；
- 所有本地/网络/数据库操作在 Repository/UseCase，UI 仅渲染和转发点击事件；
- 新 ViewModel 必须注册 ViewModelModule；优先扩展现有 ChatViewModel/ChatRepository 而非新 Activity；
- 预览需 Light/Dark/RTL 状态 Preview。

### 9.4 点击预览

- 图片本地条目点击可打开本地大图预览（现有图片查看器，传入私有文件 URI/FileProvider Uri）或在未上传完成时禁用；
- 文件本地条目点击是否打开：建议未完成时点击显示重试/取消操作，不打开；完成后由正式服务器消息的现有点击下载逻辑处理；
- 本地预览不向服务器暴露未完成文件。

### 9.5 通知栏行为（阶段二）

**最新决定：阶段二暂时采用策略 A，保持阶段一修复后的上传通知/FGS，不取消或隐藏现有上传进度通知；会话内本地消息同时显示进度。策略 B 的“无通知”方案保留为后续优化，暂不实施。**

但 Android 平台限制必须明确：

- 大文件/长时间后台上传需要 `ForegroundService`，系统强制显示一条常驻通知；
- WorkManager 普通后台任务在进程被回收/Doze 时不保证继续，可能暂停到下次前台或系统调度；
- 本 App 不是系统特权应用，无法复制微信的厂商保活能力。

**当前实施口径：策略 A（保留上传通知，可靠优先）**

- 阶段一已经实现 Foreground Worker、后台上传进度通知和准确的进度计算；
- 阶段二保留这套通知和 `setForegroundAsync(dataSync)`，不在本阶段移除通知、不隐藏进度；
- 会话内新增本地图片/文件临时消息及本地进度，系统通知和本地消息可以同时存在；
- 后台继续上传的可靠性仍由阶段一 FGS 保证；
- 持久化到 Room 的本地进度除服务本地消息 UI 外，也可作为通知 renderer 的数据来源，二者保持一致。

**后续优化：策略 B（严格无通知，暂不实施）**

- 不调用 `setForegroundAsync`，仅普通 WorkManager；
- 后台可能被暂停/杀掉；后续若启用，需要同时实现下面的自动恢复设计，不要求用户点击重试；
- 需接受大文件后台不保证完成，不能承诺微信级可靠性。

**其他备选：策略 C（折中，暂不实施）**

- 前台不显示通知；
- 检测到 App 进后台且还有长任务时转 generic foreground notification；
- Android 12+ 后台启动 FGS 限制/cap 需实测，复杂度较高。

阶段一先实现带百分比的 Foreground 进度并验证可靠；阶段二继续沿用该通知，同时接入持久化本地消息进度。策略 B 的自动恢复设计继续保存在 9.6，作为后续优化参考。

### 9.6 策略 B 后续优化：回前台自动继续（暂缓，非当前必需）

策略 B 不等于“后台一定停止”，也不等于“回来必须人工点重试”。应区分：

1. **仍被系统允许时继续**：进程存活、未命中 Doze/厂商限制时普通 WorkManager 可继续上传；
2. **系统暂停/停止**：后台时长、Doze、内存回收、WorkManager 普通任务执行时限等可能暂停/终止 Worker；
3. **App 回前台自动恢复**：应由客户端主动对账并重新排队，不依赖用户点击“重新发送”。

实现约束：

- App 级 `UploadRecoveryManager` 监听 `ProcessLifecycleOwner` 的 `onStart`（或 Application 前台事件），并扫描 DB 中未终态的 PendingUploadEntity；
- 对 `QUEUED/UPLOADING/PAUSED/...` 且没有 RUNNING/ENQUEUED Work 的任务，自动 enqueue unique work（同一 referenceId）；
- 进程被系统杀死后，WorkManager DB 可能自动恢复部分任务；reconciler 仍需幂等检查，不能重复入队/重复上传；
- WorkManager 若仍处于 RUNNING 则只恢复观察 UI，不再新建任务；
- 用户强制停止 App 时系统不会运行任务；用户再次打开 App 时由 reconciler 自动重新入队，也不要求用户先点重试；
- 网络约束导致的暂停由 WorkManager 在恢复网络后重试；App 回前台也可主动触发一次；
- 上传失败必须分“系统中断（可自动恢复）”与“真实终态失败”：
  - 系统中断：保持 pending 行，UI 可显示“已暂停，将在前台继续/正在恢复”，不标永久失败；
  - 本地文件丢失、权限403、用户取消等：进入 FAILED/CANCELLED，需处理；
- 用持久化字段 `cancelRequested` 或直接以 phase=CANCELLED 标记用户取消：
  - `onStopped` 若为用户取消：abort/清除服务器临时 chunk，删本地状态；
  - `onStopped` 若为系统中断：**不得 abort/删除服务器已有 chunk**，保留用于自动断点续传；
- chunked 大文件回前台后按服务器已有 chunk 自动续传；普通文件重新上传整个文件（<1MB，成本低）；
- 若中断发生在 UPLOADED/SHARING/WAITING_ECHO：保留已上传的 remotePath，只恢复分享/等待回显，不重新上传。

当前采用策略 A 时仍使用 Foreground Worker，后台可靠性优先由 FGS 提供。不过“系统中断”和“用户主动取消”的状态区分可保留为通用正确性设计：用户取消才应 abort 服务器 chunk；进程被系统回收后的恢复对账仍可用于本地消息持久化。若后续切到策略 B，9.6 的自动恢复要求必须全部实现；当前不因 B 移除 FGS 或通知。

---

## 十、重试与取消详细设计

### 10.1 重新发送

入口：失败本地消息上的“重新发送”按钮（同时保留长按菜单可选）。

- 对 pending 行做 CAS：`FAILED → QUEUED`，重置 errorCode，只有一次成功；
- 同一 referenceId、同一本地私有文件、同一 Work unique name；
- 使用 `ExistingWorkPolicy.REPLACE` 或确认旧 work 已结束后 enqueue，避免并行两个 Worker 上传同一任务；
- 新 workId 写回行；UI 立即显示等待/上传中；
- 上传失败重试：
  - 保留同一本地文件；
  - chunk 上传可依据服务器已有 chunk 断点续传（需保持同一 remotePath/附件目录路径）；
  - 进度从服务端已有字节重新计算，不从0虚报；
- 分享失败重试：
  - 不重新上传文件；
  - 保存 remotePath，直接重发 share 请求（同 referenceId）；
  - 若服务器返回文件已不存在→回退重新上传；
- WAITING_ECHO 不当作可随意重发 share；优先主动刷新。若确认 share 未成功才重发，避免重复创建消息。

### 10.2 取消

- `QUEUED/UPLOADING`：允许取消；
- 调用 WorkManager cancel by id/unique name；
- 用户取消时 Worker onStopped `abortUpload`，删除远程未完成 chunk/partial file（best effort）；
- 系统因后台限制/进程回收触发的 onStopped 不是用户取消：保留 pending 与服务器 chunk，回前台自动续传（见 9.6）；
- 更新数据库删除 pending 或先 CANCELLED（UI transition），删除暂存文件；
- 若取消失败/Worker 仍回调 onTransferProgress，Repository 根 referenceId 检查 phase 已 CANCELLED 后拒绝更新/不重建 pending；
- `UPLOADED/SHARING/WAITING_ECHO`：上传已发往服务器，不能保证取消；UI 不提供“取消”，避免用户误以为已撤回。
- App 进程死亡后 WorkManager 取消状态仍生效；启动对账发现 CANCELLED 清理本地文件。

### 10.3 暂存文件生命周期

```text
创建 pending → 复制私有文件
成功收到 Echo → 删除 pending 和暂存文件（短延迟/IO）
用户取消 → 删除 pending 和暂存文件
失败 → 保留，等待重试/取消
数据库无对应 pending 的孤儿文件 → 启动清理
```

不要自动删除“失败但用户还没看”的本地文件；可设置很大保留期或仅在用户确认/退出登录清理。

---

## 十一、失败原因与可重试模型

`errorCode` 建议枚举化而不是存原始异常给 UI：

```text
LOCAL_COPY_FAILED      本地复制/空间不足，可能不可重试（重新选择）
LOCAL_FILE_MISSING     暂存文件被清理/损坏，需要重新选择
NETWORK_UNAVAILABLE    等待网络/重试
TIMEOUT                自动/手动重试
TLS_CERTIFICATE        转证书信任流程（与服务器连接计划关联）
UPLOAD_HTTP_ERROR      可重试部分阶段
SHARE_FAILED_403       权限不足，不盲目重试；展示原因
SHARE_FAILED_OTHER     可重试 share
ECHO_TIMEOUT           可重试同步/刷新
CANCELLED
```

- 界面不要只显示“发送失败”；至少区分网络/空间/无权限。
- 自动重试策略谨慎：网络瞬时错误可自动1–2次，403/TLS不自动循环；手动重试始终入口。
- 重试必须幂等，不重复本地消息。

---

## 十二、涉及文件（预估）

| 文件/新增 | 内容 |
|---|---|
| `data/database/model/PendingUploadEntity.kt`（新增） | 上传任务持久化实体 |
| `data/database/dao/PendingUploadDao.kt`（新增） | upsert/observe/phase CAS/delete/cleanup |
| `TalkDatabase.kt`、`Migrations.kt`、`app/schemas/...` | 升 v24、迁移、schema |
| `upload/UploadRepository.kt` 或 feature package | 准备文件、创建 pending、enqueue、retry/cancel/reconcile |
| `chat/viewmodels/ChatViewModel.kt` | 组合 timeline；上传入口改走 UploadRepository |
| `chat/data/network/OfflineFirstChatRepository.kt` | 服务端消息 ingest 按 referenceId 原子替换 pending；推送/轮询/主动刷新统一 |
| `chat/ChatActivity.kt` | 移除直接上传调用，观察新 UI state；保持现有文字发送不变 |
| Compose 消息列表/Adapter | `PendingFileUpload` item：图片缩略图/文件卡片/进度/按钮 |
| `jobs/UploadAndShareFilesWorker.kt` | 读取 pending；同步上传+share；更新阶段；保持 referenceId；取消/重试 |
| `upload/chunked/ChunkedFileUploader.kt` | 已有进度基础设施；持久化 remotePath/断点 |
| `jobs/ShareOperationWorker.kt` | 不再吞错；从 share endpoint 结果返回；保留旧调用兼容 |
| `api/NcApi.java` | `createRemoteShare` 增加 `referenceId` 参数 |
| `chat/data/model/ChatMessage.kt`/mapper | 解析服务器 file_shared referenceId，UI 合并模型 |
| 资源 | 待发送/上传/处理中/失败/重试/取消/文件大小等文案和图标 |

---

## 十三、分阶段实施建议

### Stage 2A：基础数据与本地预览（先最小可用）

- Room v24 PendingUploadEntity/DAO/Domain；
- 复制本地私有文件，referenceId，enqueue；
- Compose 本地文件/图片卡片 + 静态/基础进度（可用阶段一进度源，不持久化时先内存）；
- 上传成功后先用现有 Worker 流程跑通；
- 此阶段验证 UI 与生命周期基础，不急于替换服务端消息。

### Stage 2B：持久化进度 + 正确终态

- Worker/Uploader 将 bytes/phase 写 DAO；
- 退出/重进/进程死亡恢复；
- 上传/分享同步状态；
- failed 状态/重试/取消。

### Stage 2C：referenceId 服务端消息替换

- NcApi/share Worker referenceId；
- ChatRepository ingest 事务替换；
- race/echo before ack/重复/旧服务器 fallback；
- 清理本地文件。

### Stage 2D：通知策略与 UX 收尾

- 当前采用策略 A：保留阶段一的上传进度通知和 FGS，确认系统通知与会话内本地进度一致、没有重复/卡住；
- 不实施策略 B（无通知）的移除 FGS/自动恢复，其设计保留在 9.6 作为后续优化；
- 本地图片点击预览、缩略图性能、RTL/暗色；
- 自动重试/错误文案、对账、无障碍。

---

## 十四、验证矩阵

### 本地预览/进度持久化

| # | 场景 | 预期 |
|---|---|---|
| L1 | 发送图片 | 选择后立即出现本地缩略图+上传进度 |
| L2 | 发送文件 | 立即出现文件图标/文件名/大小+进度条 |
| L3 | 上传中退出会话再进入 | 本地消息仍在，进度按最新值，不重新从0/不丢失 |
| L4 | 上传中旋转/进程回后台再回前台 | ViewModel/Activity重建不重建数据；WorkManager续传，进度连续 |
| L5 | App被系统杀后重启 | pending行保留；WorkManager/Room对账；回到前台自动续传或在可恢复错误后自动重试，不要求用户先点 |
| L6 | 多个图片同时上传 | 每条独立本地消息、独立进度，不串台 |
| L7 | 取消上传 | WorkManager取消，本地消息消失，私有临时文件清理，服务器临时chunk尽力清理 |
| L8 | 上传失败 | 本地卡片保留+失败文案+可点击重发/取消 |
| L9 | 失败后重发 | 同一referenceId/同一消息；进度恢复；不重复创建两个本地消息 |
| L10 | 上传成功但分享失败 | 仍本地消息，显示发送失败/重试；重试不重复上传文件 |
| L11 | App重启后暂存文件仍在 | 可重试；不依赖失效Content URI |

### 服务端关联

| # | 场景 | 预期 |
|---|---|---|
| S1 | 正常上传分享 | 本地pending先显示；服务端消息 echo 后替换，一条正式消息 |
| S2 | Echo先于Share API响应 | echo先原子替换；later响应幂等，不重复 |
| S3 | Share成功但echo延迟 | pending保持WAITING_ECHO/处理中，不误认为已经完成；轮询后替换 |
| S4 | Echo重复/长轮询历史重发 | 只一条正式消息，pending已删不再出现 |
| S5 | 同名文件并发 | 各自 referenceId独立，不串 |
| S6 | 他人发送同名文件 | 不影响本地pending |
| S7 | 分享请求超时但服务器实际成功 | 先查echo；不盲目重复发share；若重试产生重复可被ref去重 |
| S8 | 旧服务器不返回referenceId | 明确受限fallback/不匹配不误删，需人工同步策略 |
| S9 | 服务端返回正式file_shared消息 | 本地图片/文件卡片平滑替换为正式渲染，消息顺序/时间以服务器为准 |

### 通知/后台

| # | 场景 | 预期 |
|---|---|---|
| N1 | 前台会话上传（当前策略A） | 本地消息显示缩略图/进度；保留阶段一的上传通知，两者状态一致 |
| N2 | 切后台后上传（当前策略A） | Foreground Worker/通知继续存在，进度持续准确，不冻结/不重复 |
| N3 | 上传完成/失败/取消（当前策略A） | 系统通知清理符合阶段一设计；本地消息转为正式/失败/取消状态 |
| N4 | 后续优化策略B（暂不实施） | 无通知；WorkManager可能暂停，回前台自动恢复，产品接受限制 |

---

## 十五、评估结论（建议）

### 可行

- Nextcloud Web 已证明 `referenceId` 的临时消息→share→服务端回显替换路线可行；
- Android 已有 Room、WorkManager、Compose、临时文字消息基础；
- 推荐分阶段一（通知进度/前台可靠/进度模型）→阶段二（本地 pending 表、Compose进度、referenceId关联）。

### 不建议

- 不按旧 `PLAN-file-temp-message.md` 主动发送 confirm 消息；
- 不在 ViewHolder/Activity 中保存进度；
- 不把 Content URI 直接存 DB 当作可持续重试来源；
- 不把通知百分比当作阶段二唯一进度来源；
- 不承诺零通知、零前台服务条件下 Android 大文件后台上传必然完成。

### 已确认事项与仍需产品确认

1. 阶段二通知策略：**暂定采用策略 A，保留阶段一上传通知/FGS，与本地消息进度并存；策略 B 的无通知/自动恢复设计保留为后续优化，暂不实施**；
2. 暂不覆盖语音消息，只做选择图片/文件，是否接受；
3. 图片是否压缩/重新编码（微信式压缩）还是原图上传；建议先原图以与 Nextcloud 正式消息一致，压缩另列需求；
4. 失败是否允许自动重试；建议只对瞬时网络错误自动1次，其余手动；
5. 本地失败消息保留期限；建议不自动删，仅用户取消/成功替换/清理孤儿副本。

### 当前决定

- 两阶段均仅文档计划，未修改业务代码；
- 先评估阶段一，确认后再执行；阶段二在阶段一稳定后实施；
- **阶段二通知策略暂定策略 A：保持阶段一修复后的上传通知/FGS，会话内本地消息增加独立持久化进度；不取消或隐藏现有上传通知。**
- **策略 B（严格无通知、普通 WorkManager、回前台自动恢复）仅保留为后续优化，当前不实施。**
- 旧计划 `PLAN-file-temp-message.md` 已被本计划取代，不应直接执行。
