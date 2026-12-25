# 文件上传后台进度通知修复计划（阶段一）

- 日期：2026-12-25
- 状态：**阶段一已实施（2026-12-25）：源码已修改并通过 CLPS Debug Kotlin 编译；待真机验证**
- 后续关联：`PLAN-chat-local-file-upload-message.md`（阶段二：会话内本地临时文件消息）
- 参考实现：Nextcloud Talk Web `fileUploadStore.js`、`filesSharingServices.ts`、Android 当前上传代码

---

## 一、背景与问题

用户在聊天会话页发送文件后切到后台，通知栏中的上传进度显示不正确，可能表现为：

- 进度停在某个百分比不变；
- 重新回前台后进度跳变或从旧值继续；
- 连续出现多个进度通知；
- 上传已失败/取消，进度通知仍留在通知栏；
- 网络状态变化后通知进度与实际字节数不一致；
- 小于 1MB 的文件没有进度条。

本阶段目标是把“后台上传进度通知”修好，同时为阶段二“微信式本地临时文件消息”预留稳定任务标识、进度上报接口和状态模型，避免阶段二重写上传链路。

---

## 二、当前实现与根因

### 2.1 当前上传链路

```text
ChatViewModel.uploadFile()
  → UploadAndShareFilesWorker.upload(fileUri, roomToken, conversationName, metaData)
  → WorkManager.enqueueUniqueWork(fileUri, KEEP, UploadAndShareFilesWorker)
      → getRemotePath()
      → 分块上传 ChunkedFileUploader
          或普通上传 FileUploader
      → 上传完成后异步触发 ShareOperationWorker.shareFile()
      → Worker 返回 success，取消通知
```

### 2.2 根因 1：普通 Worker 没有真正进入前台服务

`UploadAndShareFilesWorker` 是普通 `Worker`，当前只是手动调用：

```kotlin
mNotifyManager!!.notify(notificationId, progressUpdateNotification)
```

`NotificationManager.notify()` 只显示通知，**不会让 WorkManager Worker 获得前台服务执行保障**。App 切后台后：

- 进程可能被降级/回收；
- Worker 可能被 JobScheduler 停止；
- 上传线程可能暂停；
- 通知保留上一次百分比，看起来“卡住”；
- 被停止后重新调度时可能产生新通知 ID，留下旧进度通知。

`AndroidManifest.xml` 已有：

- `FOREGROUND_SERVICE_DATA_SYNC`；
- `SystemForegroundService` 的 `foregroundServiceType="dataSync"`。

但上传 Worker 没有调用 `setForegroundAsync(ForegroundInfo(...))`。

### 2.3 根因 2：分块进度不是实际已完成字节比例

`ChunkFromFileRequestBody` 当前以文件偏移初始化累计字节：

```kotlin
mTransferred = offset
```

当服务器已有部分 chunk、断点续传、chunk 不连续时：

- 当前 chunk 的开始偏移不等于服务端已经完成的总字节；
- 最后一个 chunk 已存在时进度可能永远不到 100%；
- 不同请求体里局部 `percentageOld` 重置为 0，导致重复/跳变；
- 多个上传/重试时通知 id 不稳定，可能出现旧进度和新进度并存。

### 2.4 根因 3：通知更新没有统一状态与生命周期

- `mBuilder` 是可变共享对象，进度在 OkHttp 写线程回调，失败/取消在 Worker 线程执行；
- `onTransferProgress(percentage)` 没有取整、范围限制、去重和单调保护；
- `notificationId = SystemClock.uptimeMillis().toInt()` 每次 Worker/重启都变化；
- `onStopped()` 只处理分块 abort 回调中的部分清理，普通上传不清理通知；
- 失败后取消当前 id 再随机 id 发失败通知，group summary 可能残留；
- 通知未设置 `setOnlyAlertOnce(true)`。

### 2.5 根因 4：普通文件路径没有真实进度

`initNotificationWithPercentage()` 只在 `isChunkedUploading` 分支调用；`FileUploader` 没有给通知进度回调。小于约 1MB 文件可能没有任何进度提示。

### 2.6 为什么不能只继续修通知 UI

如果仍由 `UploadAndShareFilesWorker.onTransferProgress()` 直接 `NotificationManager.notify()`，阶段二改成“会话内本地消息进度”时又要修改 Worker、Uploader、通知逻辑。

阶段一必须把**进度产生**与**进度展示**拆开。

---

## 三、目标与非目标

### 目标

1. 大文件上传进入 Android WorkManager Foreground（`dataSync`），切后台/锁屏时仍可持续上传；
2. 通知进度严格基于“总字节中已经上传的字节”，单调、0–100、断点续传一致；
3. 每个上传任务有稳定 ID，进度通知只更新同一 id；
4. 成功、失败、取消、Worker 被停止时通知生命周期正确；
5. 小文件无确定进度时显示 indeterminate 转圈，不伪造成固定 0%；
6. 进度来源与通知 renderer 解耦，阶段二可以把 renderer 换成聊天内本地消息 UI。

### 非目标（阶段二处理）

- 不在本阶段插入会话本地图片/文件气泡；
- 不实现失败消息点击重发/取消 UI；
- 不实现离开会话后再次进入查看本地消息进度；
- 不改造 `referenceId` 文件消息替换；
- 不改变服务器上传协议/分块大小；
- 不实现微信式无通知后台上传（Android 平台限制单列）。

---

## 四、面向阶段二的兼容架构

### 4.1 先建立上传任务身份

阶段一引入稳定 `uploadTaskId` / `referenceId`。推荐两者使用同一个值，避免双 ID 映射；生成规则可与阶段二一致，例如 32 位 UUID hex 或 64 位 SHA-256 hex，**<=64 字符**：

- **按一次用户发送动作生成一个**，不是按文件内容哈希固定，也不是 Worker 启动后临时生成；
- 同一文件作为新消息再次发送，必须生成新的 `referenceId`；
- 同一发送任务重试、进程重启、阶段二失败重发，必须复用原 `referenceId`；
- 不透明随机值，不包含文件名、路径或用户信息；
- 写入 `UploadAndShareFilesWorker.upload(...)` 的 inputData；作为 DB/阶段二临时消息的业务主键；
- 作为 WorkManager 的 `uniqueWorkName`，替换现在的 `fileUri`，不能再以 `ExistingWorkPolicy.KEEP` 因同一路径误吞第二次发送；
- 阶段二直接把它作为临时消息 `referenceId` 发送给 share API，前后端关联。

Worker 通知 id 可由该值派生，但必须经过集中 `NotificationIdProvider` 分配（见 4.4），不能直接 `hashCode()` 后裸用。

阶段一若暂时不显示本地消息，也必须在 `ChatViewModel.uploadFile` 调用处生成并传入，避免阶段二再改所有入口。

### 4.2 上传进度模型

新增与通知无关的模型，例如：

```kotlin
data class UploadTaskSnapshot(
    val taskId: String,
    val referenceId: String,
    val fileName: String,
    val phase: UploadPhase,
    val uploadedBytes: Long,
    val totalBytes: Long,
    val progressPercent: Int?,
    val errorCode: String? = null
)

enum class UploadPhase {
    PREPARING,   // 阶段二预留：复制到私有目录/预处理；阶段一不产生
    QUEUED,
    UPLOADING,
    UPLOADED,
    SHARING,
    WAITING_ECHO, // 阶段二使用：share 成功，等待服务端消息回显
    SUCCEEDED,
    FAILED,
    CANCELLED
}
```

阶段一至少区分：

- `QUEUED`；
- `UPLOADING`；
- `UPLOADED`（字节上传/合并完成，开始 share 前）；
- `SHARING`（同一个 Foreground Worker 内正在执行 share）；
- `SUCCEEDED`（share 请求成功返回）；
- `FAILED`（需带 `failedPhase=UPLOADING` 或 `SHARING`）；
- `CANCELLED`。

`PREPARING` 只为阶段二“复制私有文件/预处理”预留，阶段一不负责本地复制，不把它作为阶段一阻塞项。阶段一 `SUCCEEDED` 表示上传+分享请求成功，不等同于阶段二收到服务端消息；阶段二会增加 Room 持久化与 `WAITING_ECHO`，模型不需要推倒重来。

`UploadTaskSnapshot` 建议同时带 `failedPhase: UploadPhase?`，所有 `FAILED` 必须标明是上传失败还是分享失败，不能只有笼统 errorCode。

### 4.3 分层

```text
[阶段一 NotificationProgressRenderer] ─┐
                                      ├─ 订阅 UploadTaskSnapshot  → UI/通知
[阶段二 LocalMessageProgressRenderer] ─┘

ChunkFromFileRequestBody
  → 字节级进度回调（不是直接操作通知）
  → ChunkedFileUploader 聚合总字节
  → UploadAndShareFilesWorker 发布 UploadTaskSnapshot
  → UploadTaskProgressSource（阶段一 StateFlow，阶段二可切 Room+Flow）
```

`UploadTaskProgressSource` 定义接口，阶段一用进程内实现即可；阶段二换为 Room 实现，并补进程重启恢复。

### 4.4 任务 ID 与通知 ID

新增集中 `NotificationIdProvider`，不再由 Worker 零散计算：

- 上传前台进度通知使用**专用正整数区间**，避开 `GROUP_SUMMARY_NOTIFICATION_ID = -1`、0、`CALL_RINGING_FOREGROUND_NOTIFICATION_ID = -0x2612221C` 以及其他消息通知 id；
- 同一发送任务重试/Worker 重启必须得到同一个稳定 id；
- 多个并发上传必须不同 id，分配时检查冲突；
- 当前 `SystemClock.uptimeMillis().toInt()` 在长开机后可能溢出为负值，不能继续使用；
- 失败通知使用独立 id 区间/类型，不能被进度通知覆盖后又被旧进度回调覆盖；
- WorkManager 的 `ForegroundInfo` 与后续手动 `NotificationManager.notify` 必须使用同一个 id；
- 任务终态时取消进度/失败相应 id，并清理 group summary；
- 上传 FGS 与来电响铃 FGS 都使用 `SystemForegroundService(dataSync)`，必须实测并发时两者通知与 id 不冲突。

### 4.5 进度上报线程模型

- `ChunkFromFileRequestBody.writeTo` 中只上报“已写字节数/总量”，不做通知、不 sleep、不做 binder 调用；
- 若保留 `OnDataTransferProgressListener`，将其签名改为 `(uploadedBytes: Long, totalBytes: Long)`；或新增字节监听接口；
- `ChunkedFileUploader` 聚合总字节；
- Worker/Repository 单线程串行更新状态，或加锁保证顺序；
- **全局去重放在 Worker/ProgressSource/renderer 层**：记录每个任务的 `lastReportedPercent`，只接受比它更大的百分比；
- 百分比计算 `coerceIn(0,total)`，通知前限制 0–100；
- 可选在 renderer 做 50–100ms 节流/合并，不能放在读取线程里；
- 当前 listener 只在局部整数百分比增长时回调，数量级约为 `100 + chunk 数`，不是每读4096B就回调数万次；改成字节监听后更应保持 listener 轻量，由上层统一去重/节流。

---

## 五、详细修复设计

### 5.1 Foreground Worker

在 `UploadAndShareFilesWorker.doWork()`：

1. 注入依赖、解析输入、取得 `file`；
2. 获取 NotificationManager，并检查上传渠道存在、未被用户关闭、通知权限状态；上传渠道已由 Application 启动时创建，不需要新建渠道逻辑；
3. 通过 `NotificationIdProvider` 获取该任务稳定 `notificationId`；
4. **在任何网络请求（包括 getRemotePath）之前**：
   ```kotlin
   setForegroundAsync(
       ForegroundInfo(
           notificationId,
           initialNotification,
           ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC // API29+
       )
   ).get()
   ```
5. 初始通知使用 indeterminate 或 determinate 0%；
6. 然后进入 getRemotePath、分块/普通上传。

说明：

- `AndroidManifest.xml` 的 SystemForegroundService 已声明 dataSync，不改 Manifest；
- API<29 使用普通 `ForegroundInfo(id, notification)`；
- WorkManager 会在 Worker 结束时自动移除 FGS 通知，但 summary/失败通知仍需手工清理；
- `NotificationWorker` 已有类似 `setForegroundAsync` 用法可复用。
- `NotificationUtils.registerNotificationChannels()` 已在 Application 初始化（`NextcloudTalkApplication.kt`）调用；`NOTIFICATION_CHANNEL_UPLOADS` 已创建为 `IMPORTANCE_LOW`、无声，不是缺失项。只需处理用户后来禁用权限/渠道的情况。

### 5.2 通知 builder 统一

新建 `UploadNotificationFactory`（或 Worker 内独立函数）：

- title：上传中；
- text：
  - determinate：`已上传/正在上传 45%`；
  - indeterminate：文件名/正在上传；
- `setSmallIcon`、`setOngoing(true)`、`setOnlyAlertOnce(true)`、`setSilent(true)`；
- 使用已有低优先级上传 channel `NOTIFICATION_CHANNEL_UPLOADS`（已核实存在）；
- group 统一；
- progress：
  - determinate：`setProgress(100, percent, false)`；
  - indeterminate：`setProgress(0, 0, true)`；
- 取消 action 需要在阶段二与本地消息“取消”一致（可先保留）。

禁止在多个线程复用同一个 `NotificationCompat.Builder`；每次构建新通知或由通知层串行持有。

### 5.3 分块进度改造

#### `ChunkFromFileRequestBody`

新增参数 `alreadyTransferredBytes: Long`：

- **`offset` 只负责文件定位，`alreadyTransferredBytes`/`mTransferred` 只负责进度，两者彻底分离**；
- 进入当前 chunk 前已完成的总字节 = `alreadyTransferredBytes`；
- 以下三处只能使用真实文件偏移 `offset/chunkSize/endExclusive`：
  - `contentLength()`：仍由 `mChunkSize` 与 `offset` 计算；
  - `mChannel.position(mOffset)`：从当前 chunk 的文件起点读取；
  - 读取循环：使用半开区间
    ```kotlin
    val endExclusive = (mOffset + mChunkSize).coerceAtMost(mTotalSize)
    while (mChannel.position() < endExclusive) {
        ...
    }
    ```
- **必须删除/重写当前第 61 行 `if (mTransferred < maxCount)`**：`mTransferred` 改成全局已完成字节后该条件不再表示文件读取边界，错误情况下会停止累加；读取边界只能由 `mChannel.position()` 与 `endExclusive` 决定；
- 每写入 `readCount`：
  ```kotlin
  mTransferred += readCount
  percent = (mTransferred * 100 / totalFileLength).coerceIn(0,100)
  ```
- 用 `sink.write(...)` 正常写入，读 EOF 时停止，范围受 chunk end 限制；
- 回调给上传器的是精确字节进度，不放通知操作。

#### `ChunkedFileUploader`

- `totalBytes = localFile.length()`；
- `missingChunks = checkMissingChunks(existing, totalBytes)`；
- `initialUploadedBytes = totalBytes - sum(missingChunks.length())`；
- 初始上报 `initialUploadedBytes`；
- 每上传成功一个 chunk：
  ```kotlin
  uploadedBytes = min(totalBytes, uploadedBytes + chunk.length())
  report(uploadedBytes)
  ```
- 所有 chunk 完成并 `assembleChunks` 成功后，才上报 upload phase `UPLOADED` / 100%；
- 上传线程只产生 `(bytes,total)`，百分比及通知由上层处理。

注意：

- 不能用 `offset` 直接作为已经完成字节；
- 不能保留 `if (mTransferred < maxCount)` 这种把进度变量当读取边界条件的写法；
- 不能每上传一个 chunk 就重置进度；
- 断点续传时初始值要包含服务器已有 chunk 字节；
- 进度条 100% 出现在服务器合并完成前是可接受的仅当 phase 标为“上传完成/分享中”；建议 UI 用“处理中”状态区别。

### 5.4 普通文件

阶段一：

- Worker 一开始就进入 Foreground；
- 初始 indeterminate 通知；
- `FileUploader` 完成成功/失败后结束通知；
- 不伪造百分比。

可选增强（评估工作量后再做）：

- 给 `FileUploader` 的自定义请求体也增加进度回调，使其显示 determinate；
- 若做，复用阶段一的 `UploadTaskSnapshot`，通知层无需区分上传器类型。
- 现状 `FileUploader.createRequestBody()` 通过 `input.available()` 分配 `ByteArray` 并 `RequestBody.create`，对部分 ContentProvider `available()` 不可靠，也不是真正流式；要做普通文件 determinate，需改成真正的流式 `RequestBody` 并自行按已读字节上报，工作量单独评估。**不列入阶段一 P0**。

### 5.5 进度与通知更新

`UploadAndShareFilesWorker` 不再直接 `mBuilder.setProgress()`：

```text
onTransferProgress(percent/bytes)
  → publish UploadTaskSnapshot(UPLOADING,...)
  → UploadNotificationProgressRenderer.collect
  → 安全百分比、节流、去重
  → NotificationManager.notify(notificationId,...)
```

阶段一推荐把 `UploadTaskProgressSource` 放在 `upload/progress` 包：

- `StateFlow<Map<String, UploadTaskSnapshot>>`；
- Worker 开始/更新/结束更新；
- 通知层在主进程存活时观察；
- 进程死亡后 WorkManager 重启 Worker 会重新发布，通知 id 保持稳定。

阶段二替换为 Room 持久化时，只改 Source 实现及 UI collector。

### 5.6 成功/失败/取消

### 5.6.1 P0：上传与分享必须在同一个 Foreground Worker 生命周期内

现状已核实：

- `ChunkedFileUploader.assembleChunks()` fire-and-forget 调用 `ShareOperationWorker.shareFile()`；
- `FileUploader.upload()` 成功响应后也 fire-and-forget 入队 `ShareOperationWorker`，然后直接 `Observable.just(true)`；
- `ShareOperationWorker.doWork()` 用 `blockingSubscribe` 只记录错误，最终永远 `Result.success()`。

阶段一最终方案选择**在 `UploadAndShareFilesWorker` 内同步执行 share**，不用松散的两个独立 Worker；`WorkContinuation` 需跨 Worker 持久化阶段性结果，不如同一 Worker 直接：

```text
上传字节完成并 assembleChunks 成功
  → phase = UPLOADED / 记录 remotePath
  → phase = SHARING
  → 直接执行 createRemoteShare(path, shareWith, shareType, talkMetaData, referenceId?)
  → API 成功 → phase = SUCCEEDED → 清理通知
  → API 失败/异常 → phase = FAILED, failedPhase = SHARING → 失败通知/Result.failure
```

要求：

- 阶段一 `SUCCEEDED` 指上传+share 请求成功，**不等于**阶段二收到服务端正式消息；
- 分享请求必须抛出/带回真实失败，不得吞错返回 success；
- 保存 `remotePath` 到任务状态/阶段二 PendingUploadEntity，阶段二分享失败只重试 share，不重新上传；
- `ShareOperationWorker` 可保留给非上传旧调用；本上传路径不得再通过它 fire-and-forget；
- 这样 P8“上传完成但 share 失败”才能在阶段一被观察与验证；否则必须缩减 P8/状态承诺。

### 5.6.2 失败分类

- `UPLOADING` 失败 → `FAILED(failedPhase=UPLOADING)`，显示失败通知；
- `SHARING` 失败 → `FAILED(failedPhase=SHARING)`，必须区别于上传失败，阶段二“重试分享”不重传文件；
- 阶段一 Worker 所有 catch 不能只笼统显示失败，要带阶段/错误码给进度 Source；
- `PREPARING/COPY` 失败属于阶段二私有副本准备阶段；阶段一输入已经有 `fileUri/file`，不把它算阶段一必须状态。

### 5.6.3 原子取消/终态出口与回调竞态

`onStopped()` 可能在另一个线程触发，与 `doWork()` 的失败、成功、`onTransferProgress` 交错。必须用统一状态机收口：

- 每个任务维护原子 `cancelRequested`/`terminalState`（`AtomicBoolean` 或 Repository 内 CAS）；
- `onStopped()` 先设置取消/终止标记；任何取消后的 `onTransferProgress`、成功、catch 都直接忽略；
- `doWork()` 每个出口只调用一个 `finishTask(finalState)`，由它决定成功/失败通知或取消清理，禁止 catch 无条件贴失败通知；
- 先提交终态快照，再更新通知，保证旧回调不能覆盖新终态；
- 用户取消时：分块调用 `abortUpload`，尽力删除服务器临时块，清通知/summary；
- 普通上传无法立即中断阻塞调用：标记 cancelled，返回后不得再发成功/失败通知；
- 系统中断/用户取消的进一步区分与回前台自动恢复属于阶段二策略 B 预留；阶段一先保证取消后无迟到通知。

### 5.7 通知权限

- Android 13+ 未授予 `POST_NOTIFICATIONS`：无法强制用户看到通知栏；应在 UI 说明并仍能查看阶段二本地消息进度；
- 上传渠道已存在；仍需运行时检查用户是否手动关闭该渠道或系统通知权限，不能重复创建渠道当作修复；
- 当前阶段二暂采用策略 A、保留上传通知，无需为取消周期通知补代码；若未来实施策略 B 再补无通知路径测试。

---

## 六、涉及文件

| 文件 | 修改 |
|---|---|
| `jobs/UploadAndShareFilesWorker.kt` | setForegroundAsync；集中分配稳定通知 id/referenceId；同一个 Worker 内上传后直接 share；发布 progress snapshot；原子终态出口与生命周期清理；不再直接复用共享 builder |
| `upload/chunked/ChunkFromFileRequestBody.kt` | offset 只定位、alreadyTransferredBytes 只计进度；删除/重写 `if (mTransferred < maxCount)`；读取边界使用 `endExclusive`；按实际写字节报进度；正常 `sink.write` |
| **`upload/chunked/OnDataTransferProgressListener.kt`** | **补入清单**：改为 bytes/total 签名并同步 Worker/Uploader/RequestBody 三处；或新增独立 bytes listener。当前全仓仅上述三处引用 |
| `upload/chunked/ChunkedFileUploader.kt` | 计算已有字节/缺失字节；每 chunk 聚合总进度；成功后不 fire-and-forget；在同一 Worker 内进入 share 并上报结果 |
| `upload/normal/FileUploader.kt` | 阶段一可只 indeterminate；成功 upload 后不再异步入队 Share 后直接返回；可选 determinate 需另改真正流式 RequestBody |
| `jobs/ShareOperationWorker.kt` | 本上传路径不再经它 fire-and-forget；如保留给其他旧调用，至少不能吞错返回 success；分享逻辑应可被同 Worker 直接调用并返回真实结果 |
| `api/NcApi.java` | 阶段一 share 同步调用不一定需要 referenceId 字段；阶段二必须为 `createRemoteShare` 增加独立 `referenceId` 参数（本阶段为阶段二预留） |
| `chat/viewmodels/ChatViewModel.kt` | 一次发送生成一个稳定 referenceId 并传入 Worker inputData；不是按文件内容哈希 |
| 新增 `upload/progress/...` | UploadTaskSnapshot、UploadTaskProgressSource、NotificationProgressRenderer、NotificationIdProvider |
| 通知资源/字符串/图标 | 进度/失败/处理中/取消文案 |

---

## 七、验证矩阵

| # | 场景 | 预期 |
|---|---|---|
| P1 | >1MB 文件上传，立刻切后台 | Worker 处于 foreground，通知持续更新到完成 |
| P2 | 锁屏/回桌面 30 秒再回 App | 进度不倒退、不长时间冻结；返回会话仍正确 |
| P3 | 上传过程中系统回收进程/重启 Worker | 通知 id 不产生重复旧通知；断点续传从服务器已有进度继续 |
| P4 | 服务端已有部分 chunk | 初始进度等于已有字节比例，不显示 0 或旧 offset 跳变 |
| P5 | 上传失败后重试 | 失败通知/进度不残留，重发后使用同一任务 id 连续递增 |
| P6 | 用户取消 | Worker onStopped，通知取消，summary 清理，上传不继续 |
| P7 | 两次文件同时上传 | 各自独立进度，不互相覆盖，summary 数量正确 |
| P8 | 上传完成但分享失败 | 不把字节 100% 误报为整条消息成功；失败可被阶段二重试复用 |
| P9 | 小文件 <1MB | indeterminate 通知或可选确定的进度；不显示固定 0% 卡住 |
| P10 | Android 13+ 无通知权限 | 不崩溃；上传仍可进行/失败可见；有提示 |
| P11 | 切换前后台多次 | 无重复通知、无旧百分比覆盖新值 |
| P12 | 用户取消与失败 catch/onTransferProgress 并发 | 原子终态生效，取消后不再出现失败通知或旧进度覆盖 |
| P13 | 上传 Worker 与来电响铃 FGS 同时存在 | 两者通知 id 不同，不互相取消，均可辨识 |
| P14 | 同一文件连续发送两次 | 两个不同 referenceId，两个任务均执行，不被 KEEP 忽略 |
| P15 | 上传成功后 share API 返回失败 | 显示分享失败而不是成功；保留 remotePath/failedPhase，阶段二可只重试分享 |
| P16 | 上传大文件 | listener 回调不直接做 binder/通知，Worker 全局只接受递增百分比，无 chunk 开头重复更新 |

---

## 八、实施顺序（建议）

1. **P0：任务身份与稳定性底座**
   - 一次发送一个 referenceId，重试复用，unique work name 使用它；
   - 集中 NotificationIdProvider + 专用正整数区间；
   - `setForegroundAsync`；
   - 通知 factory/权限与渠道运行时检查；
2. **P0：进度计算正确性**
   - offset / alreadyTransferredBytes 分离；
   - 删除/重写 `if (mTransferred < maxCount)`，半开区间 endExclusive；
   - 同步修改/替代 OnDataTransferProgressListener；
   - Worker 全局单调去重；
3. **P0：统一上传→分享生命周期**
   - 将 share 纳入同一 Foreground Worker；
   - UPLOADED → SHARING → SUCCEEDED/FAILED(failedPhase)；
   - 保存 remotePath，错误不吞；
4. **P0：原子取消/终态出口**
   - onStopped/失败/成功/进度回调统一状态机；
   - 取消后忽略迟到回调；
5. **P1：解耦进度源**
   - UploadTaskSnapshot + ProgressSource；
   - Notification renderer；
   - Worker/Uploader 只发状态；
6. **P2：普通文件 determinate（可选）**
   - 需改成真正流式 RequestBody，另行评估工作量；不是阶段一阻塞项。

---

## 九、风险/平台限制

1. **Android 前台服务通知不可完全隐藏**  
   大文件后台上传如果需要可靠执行，Android 要求持续 FGS 通知。阶段二最新决定是**暂时采用策略 A**：
   - 保留阶段一修复后的上传通知和 FGS，与会话内本地消息进度并存，不取消/隐藏当前上传通知；
   - 系统通知继续按阶段一的准确字节进度/Foreground 方案工作；
   - 策略 B（严格无通知、普通 WorkManager、回前台自动恢复）仅保留为后续优化，暂不实施；其设计保存在 `PLAN-chat-local-file-upload-message.md` 第 9.5、9.6 节。

2. **OEM 后台策略**  
   华为/小米等可能仍限制 FGS/WorkManager；需真机验证。

3. **来电响铃 Worker 共用 SystemForegroundService**  
   两者都使用 dataSync 前台服务，虽然 WorkManager 支持多任务，但厂商通知行为需测试。

4. **阶段二会改分享关联**  
   本阶段不要把 `referenceId` 只放到 `talkMetaData` 里；Nextcloud Web/服务端实际把它作为 share API 独立字段。阶段二必须修改 `NcApi.createRemoteShare` 和 `ShareOperationWorker`。

---

## 十、阶段二接口预留检查清单

- [ ] 上传入口生成稳定 `referenceId`（<=64 字符），不是 Worker 启动后临时生成
- [ ] `referenceId` 按发送次数生成；同一任务重试复用；同一文件再次发送生成新值
- [ ] Worker inputData 包含 referenceId/uploadTaskId
- [ ] Worker/Uploader 不直接依赖 NotificationManager 才能上报进度
- [ ] 有 `UploadPhase` 能区分上传/分享/等待服务端消息；`PREPARING` 可预留但阶段一不产生
- [ ] 进度是字节数 + 总量，UI 可自行计算百分比
- [ ] 失败可区分阶段：阶段一至少区分 upload/share；copy/local prepare/ack timeout 属于阶段二扩展
- [ ] 取消调用 WorkManager cancel + abort，通知/状态统一收口
- [ ] 取消后所有迟到成功/失败/进度回调都被原子终态忽略
- [ ] 上传与 share 在同一 Foreground Worker 生命周期，失败不吞错
- [ ] 同一任务唯一 work name；重试不会创建重复上传
- [ ] 阶段二可用同一接口把通知 renderer 换成本地消息进度 renderer
- [ ] 普通文件 determinate 未作为阶段一 P0；若做必须改流式 RequestBody

---

## 十一、当前决定

- 本计划已吸收逐文件评审和复核结论，阶段一源码已按本计划实施；
- 已实现：Foreground Worker/dataSync、稳定 referenceId/通知 ID、全局单调字节进度、Chunk offset 与进度分离、同一 Worker 上传→分享、原子取消终态、通知 renderer 与进度 Source 解耦；
- 验证边界：CLPS Debug Kotlin 编译通过、修改区域 ktlint 无 finding、detekt 无本次修改文件 finding；尚未真机验证后台上传/取消/多文件/来电并发；
- 建议先实施本阶段，再实施阶段二；
- 阶段二事项不在本阶段实施：本地副本 `PREPARING/COPY`、Room PendingUploads、本地消息 UI、WAITING_ECHO、失败消息重发/取消、后台策略 B；
- 阶段二入口见 `PLAN-chat-local-file-upload-message.md`；
- 阶段二会取代早期 `PLAN-file-temp-message.md` 草案，旧的“主动发送 confirm 消息”方案不采用。

---

## 十二、评审校正记录（最终口径）

以下事项已通过源码复核，不再作为待修复项：

| 事项 | 最终结论 |
|---|---|
| `NOTIFICATION_CHANNEL_UPLOADS` 是否缺失 | **已存在**：`NextcloudTalkApplication` 启动时调用 `NotificationUtils.registerNotificationChannels`，上传渠道为 `IMPORTANCE_LOW`、无声；不是缺口。只保留运行时检查用户禁用权限/渠道 |
| 每个 4KB 读取是否都回调、大文件数万次 | **不成立**：当前只有整数百分比增长才回调，局部 `percentageOld` 每 chunk 重置，约 `100 + chunk数` 次；改成字节监听后也不在 listener 里节流 |
| 是否应把节流前置到 listener | **不必要**：listener 只报字节/百分比；全局单调去重和可选节流放 Worker/ProgressSource/renderer |
| `PREPARING/COPY` 是否为阶段一 P0 | **不是**：阶段一输入已有文件；归阶段二准备本地私有副本/错误模型，枚举可预留 |
| 普通文件 determinate | **可选、非阶段一 P0**：现有 `FileUploader.createRequestBody` 非真正流式且 `available()` 不可靠；做的话需单独改为流式 RequestBody |

最终保留的 P0/P1 结论：同一 Worker 生命周期完成上传→share；offset 与累计字节彻底分离并删除 `mTransferred < maxCount` 条件；同步处理 `OnDataTransferProgressListener`；referenceId 一次发送一个且重试复用；集中通知 ID 分配；原子取消与单一终态出口。

---

## 十三、实施后修正：上传完成后的常驻通知

真机验证发现上传完成后仍有一个上传通知组 summary（id = -1）残留。已核对 `dumpsys notification` 确认残留的是 `GROUP_SUMMARY_NOTIFICATION_ID`，不是 FGS 进度通知。

根因：`UploadNotificationRenderer.showSummary()` 为所有上传创建共享 summary；取消时依赖异步 `activeNotifications` 即时计数，单任务也可能因刚 cancel 的通知仍出现在快照中而跳过取消 summary，多任务更无法明确由哪个 Worker 清理。

已修正（方案 A）：

- 删除 `UploadNotificationRenderer.showSummary()` 及 Worker 对它的调用；
- 进度通知移除 `.setGroup(KEY_UPLOAD_GROUP)`，完全不创建上传组 summary；
- `cancelUploadNotification()` 只取消当前任务自己的 `notificationId`，不依赖 `activeNotifications`；
- 失败通知仍为独立、非 ongoing、autoCancel 的 `failureNotificationId`；
- 删除已不再使用的 `KEY_UPLOAD_GROUP` 常量，仅保留 `GROUP_SUMMARY_NOTIFICATION_ID` 用于清理旧版本残留；
- `NotificationUtils.cancelLegacyUploadSummary(context)` 在 Application 启动注册通知渠道后调用一次，升级后清除旧版残留的 id `-1`。

多任务：每个 Worker 有独立正整数 `notificationId`，成功后只清理自己的 id；WorkManager 继续管理自己的 ForegroundInfo 生命周期。已完成 CLPS Debug Kotlin 编译；真机完成后无残留与多任务并发需后续复测。
