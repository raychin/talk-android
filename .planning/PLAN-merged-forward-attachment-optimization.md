# 合并转发附件下载解析优化计划（暂缓执行）

> 状态：**暂缓**。持续观察线上表现后，再决定是否实施。
> 前置：主体修复已完成并验证——新合并转发的消息附件可正常下载（接收者命名空间解析链路：SEARCH by fileId → PROPFIND by name → 回退）。

---

## 一、背景

合并转发消息中的附件，转发 JSON 快照内保存的是转发者视角的 `file.id` / `file.path`。接收者点击下载时：

- 标准 Nextcloud DAV 只允许访问自己的 `/files/<uid>/`（`apps/dav/lib/Files/RootCollection.php` L32-36），跨用户路径必 404
- 已通过日志坐实：`DAV SEARCH code=207 无结果`、`PROPFIND dir=Talk 无匹配` 的场景即接收者无共享挂载

当前实现（已上线）：

```
合并消息附件下载（DownloadFileToCacheWorker）：
  ① DAV SEARCH 按 fileId 在接收者命名空间解析（对齐 iOS getFileById）
  ② PROPFIND 接收者快照目录（Depth 1）按文件名匹配
  ③ 回退：转发者 id + 快照路径（跨用户，当前部署必 404）
普通消息：行为不变（/files/<自己>/<快照path>）
```

涉及文件：`NcApi.java`（SEARCH/PROPFIND 接口）、`FileViewerUtils.kt`（downloadUserId 透传 + link 回退）、`DownloadFileToCacheWorker.kt`（解析级联）、`ChatMessage.kt`（downloadUserId + GIF 分支）、`ChatMessageExtensions.kt`（applyMergedForwardDownloadUser）、`MultiMessageDetailActivity.kt` + 4 个入口（转发者传参）。

---

## 二、优化项（待评估）

### 建议实施（收益明确）

#### O1 失败时无用户提示

- 现状：解析全部失败后 Worker 静默 `Result.failure()`，用户点击无任何反馈（历史合并消息即此体验）
- 方案：`FileViewerUtils.downloadFileToCache` 的 `observeForever` 失败分支（`updateViewsByProgress`）增加 Snackbar/Toast 提示："该文件未随转发共享，请在原会话中打开"
- 收益：消除"点了没反应"的困惑
- 改动量：小（1 处）

#### O2 懒解析，省请求

- 现状：合并消息每次首次下载都先发 SEARCH + 可能 PROPFIND（2 个请求），即使接收者挂载就在快照路径上
- 方案：Worker 内先直接 GET `/files/<自己>/<快照path>`，仅 404 时走解析级联后重试下载
- 收益：常见场景（接收者有挂载）每次下载省 1-2 个请求
- 风险：下载重试逻辑变复杂（需区分"路径错误 404"与"网络失败"），改动量中

#### O3 去除重复解析代码

- 现状：`parseHrefFromMultistatus` 与 `parseAllHrefs` 逻辑重复
- 方案：前者复用后者取第一个 href
- 收益：可维护性
- 改动量：小（1 处重构）

### 可选项（视需求决定）

#### O4 移除"转发者路径回退"

- 日志已证明本部署跨用户 DAV 必 404，回退分支每次白发一个请求
- 保留它仅在未来服务端放行跨用户 DAV 时有意义
- 建议：保留（无害），或移除（省一次请求）

#### O5 重名冲突模糊匹配

- 接收者目录存在同名文件时挂载带 `(2)` 后缀，精确 `endsWith("/name")` 匹配会漏
- 低概率；出现时日志可见（`PROPFIND: no entry matches`）
- 建议：后续按需添加前缀/后缀模糊匹配

#### O6 GIF 一致性问题

- `ChatMessage.getImageUrl()` 的 GIF 直链分支不走解析级联（同步代码无法做网络解析）
- 合并详情里 GIF 缩略图对无权限接收者会裂图（JPG 不受影响，走 preview 端点）
- 若 GIF 转发常见：需改为"先经 Worker 下载到本地再显示"（改动大）；否则接受现状
- 建议：观察 GIF 转发的实际使用频率后再定

---

## 三、不动的部分

| 项 | 原因 |
|----|------|
| 解析顺序（SEARCH 先、PROPFIND 兜底） | SEARCH 命中时是单行索引查询，成本低于目录列表 |
| downloadUserId 传递链 | 与 iOS `NCMessageFileParameter.downloadUserId` 同构，嵌套合并归属传递已验证正确 |
| 正常消息下载路径 | `downloadUserId == null` 时完全跳过解析，零影响 |

---

## 四、历史数据说明

修复前转发的合并消息（如 fileId 524741/524748 那条），其快照数据已冻结在已发送消息文本中，接收者无共享时客户端无法回溯修复。如需挽回，仅能在服务端对该 fileId 补一条 room share（`oc_share` 插入 share_type=10 记录），无需改客户端。

---

## 五、观察指标（决定是否启动优化的依据）

| 观察点 | 判断 |
|--------|------|
| 线上是否有用户反馈"点击下载无反应"（O1） | 有 → 实施 O1 |
| 合并附件下载频次（可从 SEARCH/PROPFIND 日志量估算） | 高频 → 实施 O2 省请求 |
| 是否出现 `PROPFIND: no entry matches` 但文件实际存在（O5） | 出现 → 实施模糊匹配 |
| GIF 转发的使用频率（O6） | 高频 → 评估 GIF 下载后显示方案 |
