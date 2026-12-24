# CLPS Talk Android 拍照/录影路径修复记录

- 日期：2026-12-23
- 状态：**代码已修改，CLPS Debug Kotlin 编译通过；2026-12-24 用户确认华为 P50 录影上传正常；其它厂商/回归待验证**
- 修改文件：`app/src/main/java/com/nextcloud/talk/chat/ChatActivity.kt`
- 底层依赖/页面未改：`TakePhotoActivity`、`picture-selector`、上传 Worker

---

## 一、背景与范围

用户反馈：会话页 → 附件 → 录影/拍摄视频，拍完后视频发送不出去。

本次明确**保留原模式，不迁移到 PictureSelector**：

- 拍照继续使用 App 内 `TakePhotoActivity`（CameraX 自研相机）；
- 录影继续使用系统相机 `ACTION_VIDEO_CAPTURE`，仍由 App 生成 `cacheDir` 输出文件；
- 图库继续使用现有 PictureSelector 图库选择流程，不改；
- 本次只修拍照/录影返回后的**路径、URI 授权、结果选择和权限门禁**问题。

---

## 二、修复前的问题

### 1. 视频输出 URI 没有授权给外部相机

`sendVideoFromCamIntent()` 原来只做：

```kotlin
videoURI = FileProvider.getUriForFile(context, context.packageName, it)
takeVideoIntent.putExtra(MediaStore.EXTRA_OUTPUT, videoURI)
startPickCameraIntentForResult.launch(takeVideoIntent)
```

`EXTRA_OUTPUT` 中的 `content://` URI 不会像 `intent.data` 一样自动授予相机 App。缺少
`FLAG_GRANT_WRITE_URI_PERMISSION` 时，华为系统相机可能出现：能打开、能拍，但目标文件为空或没有写入，
随后上传失败。

### 2. 返回结果优先取了 `intent.data`

原 `onPickCameraResult()`：

```kotlin
if (intent != null && intent.data != null) {
    filesToUpload.add(intent.data.toString())
} else if (videoURI != null) {
    filesToUpload.add(videoURI.toString())
    videoURI = null
} else {
    error("Failed to get data from intent and uri")
}
```

使用 `EXTRA_OUTPUT` 时，真正的视频在 `videoURI` 指向的 cache 文件里；部分厂商相机返回的
`intent.data` 可能是缩略图或临时 URI。原逻辑先信 `intent.data`，可能忽略真正的输出文件。

### 3. 拍摄完成后被无关的媒体权限门禁拦住

原 `onPickCameraResult()` 在进入附件预览前检查：

```kotlin
if (permissionUtil.isFilesPermissionGranted()) {
    // preview + upload
} else {
    UploadAndShareFilesWorker.requestStoragePermission(this)
}
```

拍照、录影的文件都在 App 自己的 `cacheDir`，通过自己的 `FileProvider`/`file://` 访问，
不需要 `READ_MEDIA_VIDEO`、`READ_MEDIA_IMAGES`、`READ_MEDIA_AUDIO` 或 `READ_EXTERNAL_STORAGE`。
如果用户没有授予这些媒体权限，已经拍好的文件会停在这里，不能进入预览和发送。

### 4. `videoURI` 只是内存字段

打开系统相机期间，P50 如果因内存压力回收 `ChatActivity`，返回时 `videoURI` 会变成 `null`；
如果相机又按 `EXTRA_OUTPUT` 约定返回空 `intent.data`，就无法找回本次录制文件。

### 5. 没有校验文件是否真的可读、非空

原逻辑只要 URI 字符串不为空就进入预览；空文件/不存在的文件要到后台 Worker 才失败，用户只看到
“发送不出去”，定位困难。

---

## 三、已实施的修改

### 1. 给输出 URI 授予相机读写权限

`sendVideoFromCamIntent()`：

- 检查相机 Activity，不存在时不再静默；
- 在 `cacheDir` 预先创建本次目标文件，创建失败显示通用错误并记录日志；
- `FileProvider.getUriForFile(...)` 后设置：

```kotlin
takeVideoIntent.putExtra(MediaStore.EXTRA_OUTPUT, outputUri)
takeVideoIntent.clipData = ClipData.newRawUri("video", outputUri)
takeVideoIntent.addFlags(
    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION
)
```

这样系统相机通过 `EXTRA_OUTPUT` 拿到可写权限，同时 `ClipData` 帮助 URI 权限随 Intent 传播。

### 2. 优先使用 `videoURI`，并校验非空

新增 `hasReadableMedia(Uri)`：实际 `openInputStream(uri)` 并尝试读取第一个字节，只有可读且非空才返回 true。

`onPickCameraResult(intent, pendingVideoUri)` 逻辑：

1. 本次是录影且 `pendingVideoUri` 可读非空 → 使用 `pendingVideoUri`；
2. 否则仅当相机返回的 `intent.data` 的 MIME 是 `video/*` 且可读非空，才作为回退；缩略图 `image/*` 不接受；
3. 本次是拍照 → 使用 `TakePhotoActivity` 返回的 `intent.data`，同样要求可读非空；
4. 文件为空/不存在 → 显示 `nc_upload_failed` 并记录日志，不再继续上传或 crash。

### 3. 结果只消费一次；取消时清理

`startPickCameraIntentForResult` 回调开头：

```kotlin
val pendingVideoUri = videoURI
videoURI = null
```

- 成功：传递给 `onPickCameraResult(result.data, pendingVideoUri)`；
- 取消/失败：如果存在待消费视频 URI，尝试 `contentResolver.delete(...)` 清掉本次空文件；
- 不再让上一次录影的 `videoURI` 残留到下一次拍照结果。

### 4. 跳过自有拍摄结果的媒体权限门禁

拍照/录影返回后直接进入 `FileAttachmentPreviewFragment`，再由已有 `uploadFiles` 走原上传链路。
不再在这个路径调用 `UploadAndShareFilesWorker.requestStoragePermission(this)`。

图库、本地文件、云文件等其它入口的权限逻辑未改。

### 5. 保存/恢复待消费的视频 URI

- `onSaveInstanceState()`：把 `videoURI` 写入 `STATE_PENDING_VIDEO_URI`；
- `onCreate()`：从 `savedInstanceState` 恢复到 `videoURI`；
- `startPickCameraIntentForResult` 消费/取消后清空。

覆盖打开系统相机期间 Activity 因内存压力/配置变化被重建的场景。

### 6. 诊断日志

新增/保留日志定位点：

- `launch video capture: camera=<package>, output=<name>, initialSize=<bytes>`
- `video capture output is missing or empty, outputType=<mime>`
- `video output URI is empty, use camera-returned video URI`
- `unable to delete cancelled video output`
- `no activity found for ACTION_VIDEO_CAPTURE`

---

## 四、修改前后行为对比

| 场景 | 修改前 | 修改后 |
|---|---|---|
| 华为相机收到输出 | 只有 `EXTRA_OUTPUT` URI，无写授权 | 带读写 URI 权限 + ClipData |
| 录完返回 | 先看 `intent.data`，可能拿错/拿空 | 先验证并使用本次 `videoURI`，仅视频 MIME 才回退 |
| 没有 READ_MEDIA_VIDEO/READ_EXTERNAL_STORAGE | 请求无关权限，可能被拦下 | 对自有 cache 文件直接进预览，不再索要媒体权限 |
| 空文件/未写入 | 仍进预览，Worker 失败 | 返回时立即提示失败并记录日志 |
| 录影取消 | `videoURI` 可能残留 | 立即清空并删除临时文件 |
| 打开相机时 Activity 被回收 | `videoURI` 丢失 | 从 savedInstanceState 恢复 |
| 没有可处理相机 | 静默无反应 | 显示通用错误并记录日志 |

---

## 五、验证

### 已执行

```text
.\gradlew.bat :app:compileClpsDebugKotlin --console=plain
BUILD SUCCESSFUL
```

首次编译发现 `Intent.resolveActivity()` 返回的是 `ComponentName`，日志中误用了 `activityInfo`；
已改为 `cameraResolveInfo.packageName`，第二次编译成功。随后将 `hasReadableMedia` 调整为符合
ktlint `function-expression-body` 的写法，再次编译仍为 `BUILD SUCCESSFUL`；仅既有 warning，无新增编译错误。

另外执行了 `:app:ktlintMainSourceSetCheck`：整仓任务因大量既有格式问题仍返回失败，但本次新增/修改区域
没有 ktlint finding。没有运行 `ktlintFormat`，避免改动无关文件。

### 真机验证结果

- [x] **华为 P50：2026-12-24 用户确认修改后录影可以正常上传**（现场复测结论；未附本次 logcat，
  因此录制时长、文件大小、是否走分块上传、Wi‑Fi 状态等细节未知）。
- [ ] 录影取消：不应出现预览，不发送；`cacheDir` 不残留本次空文件；
- [ ] 拍照回归：附件 → 拍照 → TakePhotoActivity 确认 → 预览 → 发送正常；
- [ ] 关闭或拒绝 READ_MEDIA_VIDEO/READ_EXTERNAL_STORAGE 后录影仍应能发送（自有 cache 不需该权限）；
- [ ] 录影时切后台/旋转/触发 Activity 重建后确认仍可预览发送；
- [ ] 其它厂商/ Android 版本矩阵：小米、OPPO/vivo/荣耀、三星及其它定制 ROM；
- [ ] 观察日志：
   - 应有 `launch video capture: ... output=Video recording from ... initialSize=0`
   - 返回后应能进入预览（`filesToUpload` 可读）；
   - 上传应出现 `UploadAndShareFilesWorker` 日志及会话消息。

**P50 验证结论：** 当前修复路径对 P50 有效，原问题与相机输出 URI 授权/自有结果路径问题高度相关；
但未做单因子回退试验，不能进一步区分是 URI grant、权限门禁还是结果处理中的哪一项单独起决定作用。

### 本次未覆盖

- 如果返回后可读且非空视频已经进入预览，但点击发送仍无消息，需要继续查
  `UploadAndShareFilesWorker` → `ChunkedFileUploader`（大于 1,024,000 字节）→ `ShareOperationWorker`；
- 本次不改变分组上传、网络重试、服务端 Share API，也未改图库和拍照相机本身。

---

## 六、回滚

仅修改 `ChatActivity.kt`，可按以下 hunk 回滚：

1. 删除 `STATE_PENDING_VIDEO_URI` 常量及 `onCreate`/`onSaveInstanceState` 两处持久化；
2. 恢复 `startPickCameraIntentForResult` 为 `executeIfResultOk { onPickCameraResult(it) }`；
3. 恢复 `onPickCameraResult(intent)` 的旧逻辑和 `isFilesPermissionGranted` 分支；
4. 恢复 `sendVideoFromCamIntent()` 的旧 Intent 构造；
5. 删除 `hasReadableMedia`。

不要回滚 `picture-selector` 图库、`TakePhotoActivity` 或上传链路的其它无关修改。
