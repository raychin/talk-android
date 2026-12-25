# Android 聊天附件下载进度、恢复与自动打开修复计划

- 日期：2026-12-25
- 状态：**最终计划（已逐文件复核并吸收两轮评审），待实施；尚未修改业务代码**
- 适用：图片、视频、PDF、文本、音频及其他走本地下载的聊天附件
- 不在范围：文件上传、分享接口、上传通知栏、服务器端文件权限

---

## 一、问题现象

接收方在更新后的 Android 客户端点击群会话中的大文件（已观察到 168 MB MP4）：

1. 网络/服务器下载较慢；
2. 第一次点击有时没有可见 progress bar；
3. 下载未完成时退出会话再进入，看不到进度条；
4. 下载期间再次点击没有任何反应；
5. 下载完成后再次点击即可进入预览；
6. 旧版未更新客户端可以正常打开；
7. 发送端 P50 更新后可以打开，因为本机上传时已有同名缓存文件；
8. 日志中 Coil 请求 `core/preview?fileId=...` 返回 HTTP 404，但文件本身下载地址/参数完整。

该问题适用于所有“下载到本地缓存后再打开”的附件，不是 MP4 或 PDF 特例。

---

## 二、与近期上传/通知改造的关系

当前问题**不是由阶段一上传实现引入**：

- 本次修改的文件中不包含 `ComposeChatAdapter.kt`、`FileViewerUtils.kt`、`DownloadFileToCacheWorker.kt`；
- 服务端返回正式消息中文件 id/name/path/link/size/mimetype 完整；
- 新增的 `referenceId` 不参与本地附件下载；
- 旧版客户端能打开，发送端本机缓存能打开；
- 下载完成后接收端也能打开，证明文件和服务器权限正常。

网络慢/大文件只是放大问题持续时间和无反馈窗口。客户端 UI 状态缺失是直接原因。

---

## 三、当前代码链路与缺陷

### 3.1 Compose 把所有附件统一路由到 `ImageMessage`

`ComposeChatAdapter.GetComposableForMessage()`：

```kotlin
SINGLE_NC_ATTACHMENT_MESSAGE -> ImageMessage(message, state)
```

`ImageMessage()` 对图片、视频、PDF 等都使用同一个点击处理：

```kotlin
.clickable { handleImageOrFileClickLikeChat(message) }
```

### 3.2 传入的 ProgressUi 是不可见 View

`ComposeChatAdapter.handleImageOrFileClickLikeChat()`：

```kotlin
val progressUi = FileViewerUtils.ProgressUi(
    progressBar = null,
    messageText = null,
    previewImage = ImageView(context)
)
fileViewerUtils.openFile(message, progressUi)
```

问题：

- `progressBar=null`：Worker 的进度更新没有可见进度条；
- `messageText=null`：没有百分比文本；
- `ImageView(context)` 未加入任何窗口/布局，因此 `isShown == false`。

### 3.3 下载完成条件依赖未挂载 View 的 `isShown`

`FileViewerUtils.updateViewsByProgress()`：

```kotlin
WorkInfo.State.SUCCEEDED -> {
    if (progressUi.previewImage.isShown && openWhenDownloaded) {
        openFileByMimetype(...)
    } else {
        Log.d(TAG, "file ... was downloaded but it's not opened because view is not shown ...")
    }
}
```

Compose 临时 ImageView 必然 `isShown=false`，所以：

- Worker 下载成功；
- 文件已重命名到 `cacheDir/<filename>`；
- 不会自动启动预览；
- 后续再次点击命中 `file.exists()` 分支才打开。

### 3.4 下载期间点击会静默 return

`FileViewerUtils.downloadFileToCache()`：

```kotlin
val workers = WorkManager.getInstance(context).getWorkInfosByTag(fileInfo.fileId)
for (workInfo in workers.get()) {
    if (workInfo.state == RUNNING || workInfo.state == ENQUEUED) {
        Log.d(TAG, "Download worker ... already running or scheduled")
        return
    }
}
```

已有下载任务时直接返回，不更新 UI、不提示当前百分比，也不给用户任何反馈。

### 3.5 重新进入会话不恢复状态

- 旧 `PreviewMessageViewHolder` 有 `resumeToUpdateViewsByProgress()`；
- `SharedItemsViewHolder` 也调用；
- **ComposeChatAdapter 没有对应调用**，也没有按 fileId 观察 WorkManager；
- 退出再进入后，新 Composition 只看到附件缩略图/图标，不知道已有 RUNNING/ENQUEUED 下载任务；
- `FileViewerUtils` 还使用 `observeForever` 且不移除，可能泄漏并绑定已销毁旧 View。

### 3.6 Coil HTTP 404 不是文件下载失败

服务器对 MP4 返回：

```json
"mimetype": "video/mp4",
"preview-available": "no"
```

Coil 请求的是缩略图 `/core/preview?fileId=...`，不是文件下载。没有预览时返回 HTTP 404 只导致通用图标，不应作为“文件打不开”的判断依据。

---

## 四、目标

1. 所有需下载的附件点击后立即进入明确状态，Compose 卡片上显示进度：
   - 图片/视频：缩略图上显示进度覆盖层/进度环；
   - PDF/普通文件/文本：文件卡片上显示进度条和百分比。
2. 下载过程中退出会话再进入，按 `fileId` 恢复当前 Worker 状态和进度。
3. 下载中点击不静默无反应：
   - 保持显示进度；
   - 可提示正在下载/当前百分比；
   - 不重复入队。
4. 下载完成后：
   - 当前会话在前台时，根据 `openWhenDownloaded` 自动打开一次；
   - 若页面已不在前台，不弹出预览；状态更新为 Downloaded，下次点击直接打开；
   - 不再依赖任何 View 的 `isShown`。
5. 失败时显示明确失败态，提供重试；清理部分临时文件或支持安全重试。
6. 去掉 Compose 路径的 `observeForever`/dummy View 依赖，使用生命周期安全的状态观察。
7. 不改变上传、分享、服务器协议。

---

## 五、非目标

- 不恢复上传通知 group summary 相关旧逻辑；
- 不修改 `UploadAndShareFilesWorker` 业务；
- 不强制增加下载前台通知（产品是否允许下载通知另行确认）；
- 不要求一开始实现 HTTP Range 断点续传；
- 不改写 Nextcloud 文件权限/分享模型；
- 不为了 PDF 单独写特例，按附件类型统一处理。

---

## 六、推荐架构

### 6.1 统一下载状态领域模型

新增文件建议：

```text
attachments/download/AttachmentDownloadState.kt
attachments/download/AttachmentDownloadRepository.kt
attachments/download/AttachmentDownloadRepositoryImpl.kt
```

或放在现有 `chat/data/` / repository 子包，保持项目既有 feature 风格。

建议状态：

```kotlin
data class AttachmentDownloadKey(
    val accountId: Long,
    val fileId: String
)

sealed interface AttachmentDownloadState {
    data object Idle : AttachmentDownloadState
    data object Enqueued : AttachmentDownloadState
    data class Downloading(
        val progressPercent: Int?,
        val bytesDownloaded: Long? = null,
        val totalBytes: Long? = null
    ) : AttachmentDownloadState

    data class Downloaded(val cachedFilePath: String) : AttachmentDownloadState
    data class Failed(val retryable: Boolean, val errorCode: String? = null) : AttachmentDownloadState
}
```

`progressPercent=null` 表示 indeterminate；只有 Worker 已上报有效进度才 determinate。

### 6.2 Repository 作为状态唯一来源

Repository 负责：

```text
observeState(key): Flow<AttachmentDownloadState>
startDownload(fileInfo, openWhenDownloaded): Flow/Job
retry(key)
cancel(key)（可选 P1）
```

数据来源优先级：

1. `cacheDir/<fileName>` 已存在且长度/文件有效 → `Downloaded`；
2. WorkManager 同 key 未完成任务：
   - ENQUEUED/BLOCKED → Enqueued；
   - RUNNING → Downloading(progress=WorkInfo.progress[PROGRESS])；
3. 最近任务 SUCCEEDED 但文件不存在 → Failed（缓存被清/重命名失败），允许重试；
4. FAILED → Failed(retryable)；
5. 无任务且无文件 → Idle；
6. CANCELLED → Idle/Cancelled。

WorkManager 有持久化任务与 progress Data，退出 Activity、进程恢复后可通过 tag/uniqueName 查询。第一阶段可不用新增 Room 下载表；WorkManager + cache 文件足以支撑恢复。如果后续需要历史/离线多账号更强管理，再评估 Room。

### 6.3 任务标识

现有 Worker 用 tag `fileId` 查重。建议新 Repository：

- `uniqueWorkName = "attachment-download-$accountId-$fileId"`；
- 保留 `addTag(fileId)` 兼容旧 `FileViewerUtils` 调用；
- 可新增 account/fileId 组合 tag；
- `ExistingWorkPolicy.KEEP`，同账号同文件只保留一个下载任务；
- 同一条文件消息在不同位置展示，共享同一个任务状态。

### 6.4 Activity/ViewModel 集成

推荐 `ChatViewModel` 注入 `AttachmentDownloadRepository`，内部使用当前用户 `accountId` 封装 Repository 的 `AttachmentDownloadKey(accountId, fileId)`；Compose 侧只传 `fileId`，不自行拼 accountId。暴露：

```kotlin
fun attachmentDownloadState(fileId: String): StateFlow<AttachmentDownloadState>
fun startAttachmentDownload(message: ChatMessage, openWhenDownloaded: Boolean)
fun retryAttachmentDownload(message: ChatMessage)
fun consumeOpenDownloadedEvent(fileId: String)
```

或新增与 Chat 会话作用域绑定的附件下载 ViewModel/manager，但必须：

- 新业务逻辑在 ViewModel/Repository，不写在 Composable/Activity；
- Compose 通过 `collectAsStateWithLifecycle()`；
- 不持有 Activity/View 引用；
- `observeForever` 全部替换为协程 Flow/有 lifecycle 的 observer。

---

## 七、Compose UI 改造

### 7.1 不在点击时创建 ProgressUi/ImageView

`ComposeChatAdapter.handleImageOrFileClickLikeChat()` 删除：

```kotlin
ProgressUi(null, null, ImageView(context))
```

改为调用 ViewModel/Repository：

```text
if state == Downloaded → openCachedFile
if state == Downloading/Enqueued → 保持进度，不重复启动
if state == Failed → 重试
if state == Idle → startDownload(openWhenDownloaded = message.openWhenDownloaded)
```

### 7.2 附件卡片观察状态

`ImageMessage` 或其拆出的 `AttachmentMessage`：

```kotlin
val fileParams = message.messageParameters?.get("file")
val fileId = fileParams?.get("id") ?: return
// PreviewAble 经现有 chatViewModel 暴露；ChatViewModel 内部封装当前 accountId
val state by viewModel.chatViewModel.attachmentDownloadState(fileId).collectAsStateWithLifecycle()
```

按 `fileId` 每一条消息展示自己的状态。不要复用 `message.selectedIndividualHashMap` 作为全局状态来源。

### 7.3 进度显示

- 图片/视频/有缩略图 PDF：
  - 缩略图上覆盖半透明遮罩；
  - 中央 `CircularProgressIndicator(progress = { percent/100f })`；
  - 或文件卡片下方 `LinearProgressIndicator` + `正在下载 45%`。
- 无缩略图 PDF/普通文件/文本/音频：
  - 保留文件类型图标、文件名；
  - 用线性进度条和百分比；
  - `progress=null` 时用 indeterminate。
- `Enqueued`：显示“等待下载…”/indeterminate。
- `Downloaded`：显示正常附件，不持续显示进度。
- `Failed`：显示“下载失败，点击重试”。

不要一次性把整个聊天列表重组到卡顿；状态 map 仅变化对应 fileId。

### 7.4 下载期间点击

行为至少满足：

- 不重复 enqueue；
- 不静默 return；
- 当前进度已可见；
- 可选点击显示 Snackbar“正在下载 xx%”或打开下载详情/取消确认。

推荐保持简单：点击无额外动作但进度可见；若产品需要，可点击弹“取消下载/继续后台下载”。

---

## 八、下载完成自动打开（一次性事件）

### 8.1 用状态/事件替代 isShown

Worker 完成后 Repository 产生“已下载成功”事件：

```text
DownloadCompleted(key, localFilePath, shouldOpen)
```

`shouldOpen` 来自用户此次点击 intent（`message.openWhenDownloaded`），由 Repository 在活动任务中记住；重新进入时仅恢复下载状态，不应因为任务历史 SUCCEEDED 就每次自动弹预览。

### 8.2 生命周期约束

- Compose `LaunchedEffect` 在 `Lifecycle.State.RESUMED` 收集一次性事件；
- `openWhenDownloaded=true` 且当前聊天页面 resumed → 调用 `openFileByMimetype` 一次；
- 若用户退出会话/App 后台，事件不启动 Activity；
- 回到会话时只更新为 `Downloaded`，用户点击打开；
- 每个任务事件只消费一次，避免重组/旋转重复打开。

### 8.3 打开逻辑解耦

保留/拆分 `FileViewerUtils`：

- 纯打开能力：提供公开的 `openDownloadedFile(fileInfo)`（内部可调用当前 private 的 `openFileByMimetype` / `openFileByExternalApp`）；若由 Compose 的打开协调器调用，必须先将入口提升为可访问（internal/public），或明确仍由 `FileViewerUtils` 的公开封装方法负责启动，不能直接依赖 private 方法；
- 旧 `downloadFileToCache(ProgressUi)` 仅供未迁移旧 ViewHolder 使用，标记 deprecated；
- Compose 路径不再调用依赖 View 的旧入口；
- 下载调度/状态统一到 Repository。

长期可把旧 ViewHolder、SharedItems 也迁统一 state，当前先用最小范围保证不回归。

---

## 九、DownloadFileToCacheWorker 改造建议

### P0：保持可观察任务

- 继续用 WorkManager Worker，不需新增前台服务即可支持当前前台/短时后台下载；
- 进度 Data：
  - 启动后能确定 total 时先发 `PROGRESS=0`；
  - 下载中沿用 setProgressAsync；
  - 完成时可发 100 或直接 SUCCEEDED；
  - progress 范围0–100，total无效时用 indeterminate。
- 任务 tag/unique name 按第六节。

### P0：错误处理

当前：

- 失败通常返回 Result.failure；UI没有持久失败状态；
- 临时 `filename_` 文件可能残留；
- 只 catch 部分异常。

建议：

- 捕获 IOException/HttpException/取消；
- 失败清理 `filename_`（或让下一次安全覆盖）；成功后保留 `filename` 缓存；
- 对明确可重试的网络错误返回 retry/backoff，或用 Repository retry；
- 403/404 等不可重试错误返回 Failed，UI可回退 Files App link；
- 目标 rename 失败检查原因（cache 文件冲突/空间不足）。

### P1：后台可靠性

- 168 MB 普通 Worker 在 App 被回收/Doze 时可能暂停；WorkManager 会持久化任务；
- 不建议默认恢复下载通知（用户已选择上传策略 A，但下载通知会重新产生常驻/进度通知）；
- 可先保证“前台/会话切换恢复”，后台继续 best-effort；
- 如需后台可靠大文件下载，再单独产品决策是否允许 generic 下载通知或 FGS。

### P2：断点续传

当前每次重试可能从0开始。慢网络+大文件建议后续评估 HTTP Range：

- 支持 Range 时可保存已下载 bytes、临时文件续写；
- 服务器/分享 link 是否支持 Range需验证；
- 不与本期 P0 混在一起。

---

## 十、缩略图 404 优化

当前所有附件在 `ImageMessage` 中先请求 `/core/preview`。对于：

```text
preview-available = "no"
```

- 跳过 Coil preview 请求；
- 根据 mimetype/文件名显示视频、PDF、通用文件图标；
- 减少 404 日志和破图闪烁；
- 不影响真正下载状态。

对有 preview 的 PDF/视频仍可显示缩略图并叠加进度。

---

## 十一、涉及文件（建议）

| 文件 | 内容 |
|---|---|
| 新增 `attachments/download/AttachmentDownloadState.kt` | 状态/Key 模型 |
| 新增 `AttachmentDownloadRepository.kt` + Impl | 按 fileId 观察 WorkManager/cache；enqueue/retry/事件 |
| `chat/viewmodels/ChatViewModel.kt` | 暴露下载状态/动作；必要时注入 Repository |
| `ui/ComposeChatAdapter.kt` | 去掉 dummy ProgressUi；观察状态、进度、点击/重试/完成后打开 |
| `utils/FileViewerUtils.kt` | 拆分纯打开逻辑；旧方法留兼容；移除 Compose 路径 observeForever |
| `jobs/DownloadFileToCacheWorker.kt` | 初始/最终进度、错误处理、清理临时文件、统一 task id/tag |
| Dagger 模块 | Repository 绑定（若用 interface+impl） |
| 新增单测/Robolectric | Repository 状态映射、Worker/cache 逻辑 |

---

## 十二、实施步骤

### 阶段 1：基础观察与恢复（P0）

1. 新增 AttachmentDownloadState/Repository；
2. 用 WorkManager tag/unique name 查询任务；
3. cache 文件存在 → Downloaded；
4. RUNNING → 进度；ENQUEUED → Enqueued；FAILED → Failed；
5. Compose 订阅状态，页面旋转/退出重进自动恢复。

### 阶段 2：Compose 点击/进度/完成打开（P0）

1. Compose 点击不再创建 dummy ImageView；
2. 按状态分派：打开/继续/重试/首次入队；
3. 所有附件卡片显示进度条/进度环；
4. 完成事件只在 RESUMED 自动打开一次；
5. 后台完成不弹预览，下次点击直接打开。

### 阶段 3：失败/重试/稳定性（P1）

1. Failed UI + 重试按钮；
2. Worker清理临时文件、错误分类；
3. 可选取消下载；
4. 旧 ViewHolder/SharedItems 回归验证。

### 阶段 4：预览与网络优化（P1/P2）

1. `preview-available=no` 不再请求图片 preview；
2. 可选 Range 断点续传/下载任务持久观察；
3. 可选后台保活通知决策。

---

## 十三、验证矩阵

| # | 场景 | 预期 |
|---|---|---|
| D1 | 首次点击慢速大 PDF/MP4 | 立即出现进度条/进度环和百分比，不重复任务 |
| D2 | 下载中退出会话再进 | 进度条仍在，百分比按当前 Worker progress，绝不回到无状态 |
| D3 | 下载中重复点击 | 无重复 Worker；有可见进度/适当提示，不静默无反应 |
| D4 | 下载完成且聊天在前台 | 自动打开预览一次，不依赖 isShown |
| D5 | 下载完成后离开/回前台 | 不偷弹预览；卡片显示已下载，点击直接打开 |
| D6 | 下载已完成后再次点击 | cache 命中，不新建 Worker |
| D7 | 下载失败 | 卡片显示失败与重试，不残留不可见 running |
| D8 | 重试成功 | 同 key 状态转 Downloaded，自动打开规则一致 |
| D9 | 旋转/Composable重建 | 状态恢复，事件不重复触发 |
| D10 | 同文件多条消息/多会话 | 共享同一 key/work 状态，无重复下载 |
| D11 | 不同文件并发下载 | 各 fileId 独立进度，不串 |
| D12 | 图片/视频/PDF/TXT/音频 | 统一进度与打开逻辑；外部 PDF app 可用时正常 |
| D13 | 发送端本地缓存文件 | 命中缓存直接打开，不新增下载 |
| D14 | 无预览 MP4 | 不请求/不展示破图，使用文件类型图标；404 消失 |
| D15 | 旧 ViewHolder/SharedItems | 原有下载/进度不回归 |
| D16 | App后台一段时间再回 | WorkManager任务/进度可查询；若暂停状态不显示假100% |

---

## 十四、风险与注意

1. **WorkManager 历史任务**：完成记录可能被清理/限制；cache 文件存在是 Downloaded 的最终依据。
2. **同名不同文件**：缓存键目前只用 fileName，可能冲突；当前问题范围可先按 fileId work 状态，后续可把缓存文件名加入 fileId/hash 避免同名覆盖。
3. **FileViewerUtils 旧调用方**：修改时保留旧方法兼容，避免 Old ViewHolder、SharedItems 回归。
4. **自动打开副作用**：只在当前会话 resumed 时一次性触发，避免后台弹 Activity 或重进重复弹。
5. **PDF 外部 App 差异**：某些设备没有 PDF 阅读器，需回退 Files App link；这属于设备能力，不是下载失败。
6. **后台下载可靠性**：无 FGS 的普通 WorkManager 可能被暂停；不能承诺 App 长期后台必然完成。
7. **不恢复到上传通知常驻**：下载通知策略另行确认，避免刚刚修复的常驻通知问题回归。

---

## 十五、当前结论

- 问题是更新版 Compose 附件下载状态缺失 + dummy View + isShown 门控，不是上传/分享改造引入；
- PDF、图片、视频、文本、音频等通用附件都有同类风险；
- 最优先用 fileId 状态流统一驱动进度、恢复、点击与完成打开；
- 可先做前台/会话内恢复与进度，后台可靠大文件下载/断点续传单独评估；
- 本计划只新增文档，不改代码。

---

## 十六、逐文件评审采纳记录（2026-12-25）

评审结论：根因、架构与范围整体成立。采纳以下 P0/P1/P2 补强；其中一处理论节流判断经源码复核需要纠正。

### 16.1 P0：必须纳入实施

#### A. Worker 初始 PROGRESS=0 是死代码

`DownloadFileToCacheWorker.doWork()` 当前顺序：

```kotlin
if (totalFileSize > -1) { setProgressAsync(PROGRESS=0) } // totalFileSize 初始 -1
...
totalFileSize = inputData.getLong(KEY_FILE_SIZE, -1)     // 之后才赋值
```

因此首次进度0从未上报。

实施要求：

- 输入参数/`totalFileSize` 在初始进度上报前读取；
- **仅当 total>0** 时立即 `setProgressAsync(PROGRESS=0)`；total<=0/未知时不上报任何 progress，保持 indeterminate；
- 进入下载循环后按时间/百分比上报，成功前可最终上报100或直接 SUCCEEDED；
- 这只是解决 Worker 初始进度缺失；Compose 进度不可见的直接原因仍是 dummy ProgressUi，两者都要修。

#### B. HTTP 状态码、流和临时文件

当前 `downloadFile()`：

```kotlin
val downloadCall = ncApi.downloadFile(credentials, url)
return executeDownload(downloadCall.execute().body(), fileName)
```

问题成立：

- 未检查 HTTP Response `isSuccessful`；
- 403/404/500 错误 body 可能被写入并 rename 成正式缓存文件，产生“假下载成功、文件打不开”；
- `executeDownload` 的 InputStream/OutputStream 无 `use`/finally，异常时会泄漏；
- 失败时 `cacheDir/<filename>_` 可能残留；
- `doWork()` 只 catch 部分异常，网络 IOException 可能直接抛出。

实施要求：

- `val response = downloadCall.execute()`；
- `if (!response.isSuccessful) { log code; 清理临时文件; return Result.failure/retry策略 }`；
- body 为空也失败并清理 temp；
- `BufferedInputStream`、`FileOutputStream` 使用 `use` 或 finally 关闭；
- 只有完整读写成功才 `renameTo` 正式缓存并返回 SUCCEEDED；
- `catch IOException`（及可预期网络异常）清理 `filename_`，映射 Failed/retry；
- 不得把 HTTP 错误页当文件保存。
- **保留现有 DAV fileId/文件名解析逻辑**：`resolveRemotePathById`、`resolvePathByName` 是合并转发跨用户下载能力，错误处理改造不能删除或回归它。

#### C. shouldOpen 的进程/生命周期边界

成立。需写死以下语义：

- `DownloadCompleted` 仅用于“当前进程存活、当前会话 RESUMED、且用户此次点击要求下载后打开”的一次性事件；
- 不能把消息字段 `openWhenDownloaded=true` 直接当作每个历史 SUCCEEDED 任务都自动打开的条件；
- 进程被杀后 WorkManager 下载完成：Repository 内存事件可以不存在，重新进入只根据 cache 文件恢复 `Downloaded`，不自动弹预览；用户点击后打开；
- 离开会话后完成同样不自动弹 Activity；下次点击直接打开；
- 事件必须消费一次，配置变更不重复打开。

### 16.2 P1：建议同步纳入

#### A. accountId 一致性

评审成立。状态模型、uniqueWorkName、API 与查询必须统一带 account：

- Key：`AttachmentDownloadKey(accountId, fileId)`；
- uniqueWorkName：`attachment-download-$accountId-$fileId`；
- 按 16.6-3 定稿：Repository 内部以 `AttachmentDownloadKey(accountId,fileId)` 为准，`ChatViewModel` 封装当前账号，对外只暴露单参数 `attachmentDownloadState(fileId)`；
- `addTag(fileId)` 仅保留兼容旧 ViewHolder/SharedItems；
- 新 Repository 查询以 unique work name/专属 tag 为准，不能仅用 fileId 跨账号合并。

#### B. Compose 的 viewModel 类型是 PreviewAble

评审成立。`ComposeChatAdapter.ViewModel` 是 `PreviewAble`，只暴露 `val chatViewModel: ChatViewModel`。

实施时先明确：

- 在 `ChatViewModel` 提供下载 state/动作；
- `PreviewAble` 通过现有 `chatViewModel` 暴露，或新增只读 delegate 方法/属性；
- 不把 Activity/Context 传入 Repository；
- `collectAsStateWithLifecycle` 在项目中已被多处使用（Location、Contacts、ScheduledMessages 等），依赖实际可用；若做依赖卫生可显式声明 `lifecycle-runtime-compose`，不作为阻塞项。

#### C. preview-available 保守判定

评审成立。`ChatMessage.getImageUrl()` 当前对所有 file 类型使用 preview URL，并没有读取 preview-available。

- 仅当 `messageParameters["file"]["preview-available"] == "no"` 才跳过 Coil preview；
- 字段缺失或为其它值时保持原行为，避免误伤有缩略图的图片/视频；
- 跳过时显示视频/PDF/文件图标；
- 不影响下载任务。

### 16.3 P2：范围/回归说明

- 不是所有附件都必然本地下载：
  - path 为空但有 link → 直接 `openFileInFilesApp`；
  - 不支持内部查看且无外部 App 可处理 → 走 Files App link；
  这些分支不显示进度条属预期，应在验证矩阵中区分。
- DAV 解析逻辑必须保留并做回归。
- `observeForever` 清理范围：本计划 P0 只要求 Compose 新路径不使用它；旧 ViewHolder/SharedItems 的旧方法暂保留兼容，不能以旧路径仍存在 observeForever 判为计划未完成。

### 16.4 对评审中“进度节流线性变长”的纠正

评审认为：

```kotlin
if (currentTime > PROGRESS_THRESHOLD * timeCount) { ...; timeCount++ }
```
会让间隔变成 50、100、150ms 逐步拉长。经源码复核该判断不成立：

- `currentTime` 是距启动的累计时间，`timeCount` 也递增；
- 条件等价于 `elapsed > 50ms * n`，发送时间约为 50ms、100ms、150ms…；
- 相邻发送间隔仍约50ms，是固定节流，不是线性变长。

因此不需要以“修复线性间隔”为由改算法。可保留现有 ~50ms 节流；若后续性能测试需要，可改为百分比变化≥1%上报，但不是当前 P0/P1 缺陷。它唯一的问题是初始0从未发送（16.1 A）。

### 16.5 更新后的实施优先级

1. P0：Compose fileId 状态流 + 可见进度 + 恢复 + 下载中点击响应；
2. P0：Worker 初始进度顺序、HTTP 状态码、流关闭、临时文件清理、失败分类；
3. P0：下载完成打开仅用生命周期安全的一次性事件，隔离历史 SUCCEEDED/消息 openWhenDownloaded；
4. P1：accountId 统一、PreviewAble 接入、preview-available 保守显隐、失败重试；
5. P2：范围回归、旧 ViewHolder 兼容、后台可靠性/断点续传后续评估。

本记录仅更新计划，不修改业务代码。

### 16.6 第二轮细节复核：全部采纳

以下 4 项细节均成立，作为实施硬约束补充进计划：

1. **`totalFileSize == 0` 除零**
   - 当前循环只判断 `totalFileSize > -1`，size 为 `0` 时仍会执行 `total * 100 / totalFileSize`，触发 ArithmeticException；
   - 实施时统一口径：初始读取 total 后，**只有 `total > 0` 才 `setProgressAsync(PROGRESS=0)`**；total<=0/未知时不上报任何 progress，保持 indeterminate（`progressPercent=null`）；循环内同样必须 `if (totalFileSize > 0)` 才计算百分比和上报；
   - Worker 异常处理还要覆盖 ArithmeticException/IOException 等可预期异常，不能仅 catch IllegalStateException。

2. **`preview-available` 安全访问**
   - 不得照搬 `SharedItemsRepositoryImpl.kt` 的 `fileParameters["preview-available"]!!`；
   - Compose 判断必须使用安全访问，例如：
     ```kotlin
     fileParameters["preview-available"]?.equals("no", ignoreCase = true) == true
     ```
   - 仅明确 `"no"` 时跳过 Coil preview；字段缺失/null 不抛 NPE，并保持原预览行为。

3. **accountId API 口径统一**
   - 定稿：Repository 使用 `AttachmentDownloadKey(accountId, fileId)`、uniqueWorkName 带 accountId；
   - `ChatViewModel` 内部注入当前用户 Provider 并从当前账号构造 key/名称；
   - Compose/PreviewAble 对外只调用 `chatViewModel.attachmentDownloadState(fileId)` 等单参数方法，不自行传 accountId；
   - 正文 6.4、7.2 与 16.2 A 均按此口径执行，旧 tag `fileId` 仅兼容旧 ViewHolder/SharedItems。

4. **打开逻辑可见性**
   - 当前 `FileViewerUtils.openFileByMimetype()`、`openFileByExternalApp()` 是 private；
   - 实施时在 `FileViewerUtils` 提供 public/internal 的 `openDownloadedFile(fileInfo)` 封装，由 Compose 的打开协调器调用；
   - 或明确打开动作仍由 FileViewerUtils 的公开方法负责，但不能从其他类直接调用 private 方法；
   - 不改变原有 PDF/图片/视频/文本/音频的外部 App 打开行为。

文档状态已更新为“最终计划（已逐文件复核并吸收两轮评审），待实施；尚未修改业务代码”。
