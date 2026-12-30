# Android 崩溃与异常退出日志自研上报计划

- 日期：2026-12-30
- 状态：**计划与可行性评估，待确认；尚未修改业务源码**
- 目标：复用 iOS 已接入的 Nextcloud Talk `reportlog` 接口，为 Android 增加本地持久化、重启后自动上传的崩溃诊断能力
- 范围：JVM 未捕获异常、进程异常退出原因、可选 watchdog/阶段诊断
- 非目标：实时拦截/阻止崩溃、替代系统 ANR 机制、保证上传完整 native minidump、上传完整 logcat、采集业务消息内容

---

## 一、现状与问题

### 1. Android 当前 handler 不完整

`app/src/main/java/com/nextcloud/talk/application/NextcloudTalkApplication.kt` **L176–180**：

```kotlin
Thread.setDefaultUncaughtExceptionHandler { thread, exception ->
    Log.e("UncaughtException", "Thread: ${thread.name}, Error: ${exception.message}")
    // TODO RAY 保存或上报异常详情
}
```

问题：

1. 没有记录 `stackTraceToString()`，只剩一行 message；
2. 覆盖系统之前安装的 default handler，可能破坏系统崩溃终止/统计；
3. 没有持久化，进程退出后日志丢失；
4. 没有上报；
5. handler 中不能安全直接发网络请求，特别是主线程/低内存崩溃时；
6. `Thread.setDefaultUncaughtExceptionHandler`只能接 JVM 未捕获异常，不能接 native signal、ANR、SIGKILL/LMK、system_server crash。

### 2. iOS 已有可复用的日志上传接口

上传接口：

```http
POST /ocs/v2.php/apps/spreed/api/v4/reportlog
```

参考：

- `nctalk-ios/talk-ios-main/NextcloudTalk/NCAPIController.m` **L3804–3874**
  - 使用当前 Talk 账号的 API 认证；
  - `application/x-www-form-urlencoded; charset=utf-8`；
  - `X-Request-ID` 使用随机 UUID；
  - `Content-Length` 为磁盘 body 文件大小；
  - timeout 120秒；
  - 通过 OCS `meta.statuscode` 判断成功，而不是只看 HTTP status。
- `nctalk-ios/talk-ios-main/NextcloudTalk/NCUtils.swift` **L725–857**
  - HTTP body 前缀：
    ```text
    client=iOS&clientModule=Log&level=info&logMessage=
    ```
  - 后续是百分号编码后的日志内容；
  - 使用文件流写临时 body，避免大日志整段驻留内存；
  - 只选最近5天 `debug-YYYY-MM-DD.log`；
  - 单个日志文件超过1MiB则跳过该天，不做截断上传。
- `nctalk-ios/talk-ios-main/NextcloudTalk/SettingsTableViewController.swift` **L875–928**
  - 当前为设置页用户手动触发上传，带进度和取消；
  - 上传前检查活动账号未切换。
- `nctalk-ios/talk-ios-main/NextcloudTalk/AppDelegate.m` **L53–93、L106–165**
  - ObjC 异常和部分 signal 写 `crash_log.txt`；
  - 同时调用 `[NCUtils log:crashLog]` 把崩溃文本写入日常日志；
  - iOS 的 signal handler 只是额外取证，不是完整的 Process-wide crash reporter。

结论：

- iOS 已经证明线上 `reportlog` 接收“表单字段 + logMessage 文本”；
- iOS 当前主要仍是**手动上传普通日志**，并没有 Android 计划中的自动重启后补传；
- 当前本地 `nctalk-server` 快照未检到 `reportlog` 实现，可能是部署环境定制分支，Android 接入前必须确认线上接口契约。

---

## 二、总体设计

### 1. 崩溃时只落盘，不在 handler 上网

```text
JVM/Android 未捕获异常
  → 原始 handler 链保留
  → CrashReportStore 同步、无依赖、原子写 pending JSON
  → 调用旧 handler，让进程正常终止

下次主进程启动
  → 扫描 pending
  → WorkManager 唯一任务上传
  → HTTP 2xx + OCS meta 成功 → 删除本地文件
  → 网络/5xx 指数退避，401等登录恢复
```

### 2. 分层补齐系统级退出

```text
Java/Kotlin crash    → Thread default handler
Native/ANR/LMK等退出 → Android 11+ ApplicationExitInfo，下次启动补录
主线程卡顿/阶段      → 可选轻量 watchdog + 滚动阶段标记
system_server异常    → 应用无法直接捕获，仅记录上次异常退出/间接迹象
```

### 3. 只复用现有接口，不新增第三方 SDK

- 不新增 Sentry、Crashlytics 等依赖；
- 不存 JPush/Firebase 私钥；
- 使用当前账号 Nextcloud 认证与现有 `/spreed/api/v4/reportlog`；
- 如果现有接口只允许 `client=iOS`，由后端显式增加 `Android` 枚举，客户端不伪装 iOS。

---

## 三、Android 数据采集设计

### 1. JVM 未捕获异常

建议新增独立模块，例如：

```text
app/src/main/java/com/nextcloud/talk/diagnostics/crash/
  CrashReport.kt
  CrashReportStore.kt
  CrashReportUncaughtExceptionHandler.kt
  CrashReportUploadWorker.kt
  CrashReportScheduler.kt
  ApplicationExitInfoCollector.kt
```

处理器原则：

1. `Application.onCreate()`尽早安装，但必须拿旧的：
   ```kotlin
   val previous = Thread.getDefaultUncaughtExceptionHandler()
   Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
       runCatching { CrashReportStore.save(...) }
       previous?.uncaughtException(thread, throwable)
           ?: // kill process 兜底
   }
   ```
2. 整个保存过程 `runCatching`，不能再次抛异常；
3. 保存只做：
   - 获取有限字段；
   - 序列化小 JSON；
   - 写 `.tmp`、flush/close、rename 到 `.json`；
4. 不访问 Room、WorkManager 同步等待、SharedPreferences commit、网络；
5. 记录 exception class、message、完整 stackTraceToString、caused-by；
6. 不直接记录 `throwable.toString()`之外的自定义本地对象内容，防止 toString 泄漏 Token；
7. 使用 `Process.myPid()`、`Thread.currentThread().name`、`Application.getProcessName()`。

### 2. 建议的本地 DTO

```json
{
  "schemaVersion": 1,
  "eventId": "uuid",
  "kind": "JVM_UNCAUGHT",
  "occurredAt": 1798622400000,
  "processName": "com.nextcloud.talk2.clps",
  "threadName": "main",
  "appVersion": "30.4.12",
  "versionCode": 230000029,
  "buildType": "clpsDebug",
  "androidApi": 36,
  "manufacturer": "HUAWEI",
  "model": "P50",
  "exceptionClass": "java.lang.IllegalStateException",
  "message": "truncated/sanitized message",
  "stackTrace": "raw stack after redaction",
  "fingerprint": "sha256(...)"
}
```

约束：

- message 最多500–2000字符；
- stackTrace 最大化有界，例如64KB，只保留头部，不截断 half surrogate；
- 单文件硬上限例如128KB；
- pending 文件最多20个、总大小例如5MiB；
- 超限删除最旧；
- eventId 随机 UUID，同一事件重试使用同一 id。

### 3. ApplicationExitInfo（Android 11/API30+）

在每次主进程正常启动后查询：

```kotlin
val am = context.getSystemService(ActivityManager::class.java)
val exits = am.getHistoricalProcessExitReasons(
    context.packageName,
    0,
    0
)
```

对每条新记录采集：

- `timestamp`；
- `reason`；
- `processName`；
- `description`；
- `status`；
- `importance`；
- 可用时 `getTraceInputStream()`（ANR/native trace，需最大字节限制并脱敏）；
- API可用时 pss/rss。

需处理：

- `REASON_CRASH`：可能已有 JVM handler 报告，用时间/进程/指纹去重；ExitInfo可补充系统视角；
- `REASON_CRASH_NATIVE` / `REASON_SIGNALED`：记录 native/系统终止原因，trace 可能为空；
- `REASON_ANR`：记录系统 ANR trace（若系统保留且有权限读取）；
- `REASON_LOW_MEMORY`：低内存被杀；没有 Java stack；
- `REASON_EXIT_SELF` / `REASON_USER_REQUESTED` / `REASON_PACKAGE_UPDATED` 等：默认不上传，避免噪声；
- 持久化已处理的最大 event id/timestamp，避免每次启动重复上传。

限制：

- API30以下不提供此能力；
- OEM可能不保留 trace 或清理历史；
- trace 不属于可靠实时栈，只能作为系统诊断证据；
- 读取必须限流/截断，不能把整个文件无限读入内存。

### 4. :pushcore 多进程

`CJCommonService` 配置了 `android:process=":pushcore"`，需要确认 JPush 进程也会执行自定义 Application。

计划：

- handler 在每个进程安装；
- 文件名包含：
  ```text
  crash-<occurredAt>-<uuid>-<sanitizedProcessName>.json
  ```
- 存放目录必须是各进程共享的 app data 目录；
- `:pushcore` 进程只负责保存，不启动上传任务；
- 主进程启动时扫描所有进程的报告并统一上传；
- 判断主进程：
  ```kotlin
  Application.getProcessName() == applicationInfo.processName
  ```
  minSdk26需兼容API<28的方式；
- `ApplicationExitInfo` 记录按 `processName` 区分，确保 `:pushcore` native/Java crash 不漏；
- 实机验证：在测试渠道让 `:pushcore` 抛测试异常/进程退出，重启后确认 pending 文件与上传。

---

## 四、上传设计（复用现有 reportlog）

### 1. 字段契约

iOS 已验证字段：

```text
client=iOS
clientModule=Log
level=info
logMessage=<日志正文>
```

Android 必须向服务器确认后使用，例如：

```text
client=Android
clientModule=Log
level=error
logMessage=<JSON 或可读崩溃文本>
```

若服务端不支持 `level=error` 或 `clientModule=Crash`：

- 第一阶段直接用已验证的 `clientModule=Log&level=info`；
- 把 type 放在 `logMessage` 内；
- 后端补上 Android 枚举和新 type 后再升级。

必须确认：

1. `client=Android`是否允许；
2. 单条 form body 最大长度；
3. OCS v4 路由是否正确；
4. `/apps/spreed/api/v4/reportlog` 在生产是否仍可用；
5. 返回 OCS meta 的哪些 statuscode 为成功；
6. 限流与日志保留周期；
7. 服务是否接受重复 eventId 幂等。

### 2. Android API

在 `NcApi`/`NcApiCoroutines` 增加表单上传，避免 JSON body 与 iOS 不一致。

建议经 OkHttp 用 `FormBody` 或 Retrofit `@FormUrlEncoded`：

```text
Authorization: Basic <当前账户应用密码>
OCS-APIRequest: true
X-Request-ID: <eventId>
Content-Type: application/x-www-form-urlencoded; charset=utf-8
```

不应把整份长 log 拼成大量 Kotlin String 多次复制；单条崩溃 JSON 有界后可接受。若扩展普通日志，应像 iOS一样写文件流。

### 3. 上传策略

Worker 约束：

```text
NetworkType.CONNECTED
BackoffPolicy.EXPONENTIAL, 初始30秒
唯一 work name: talk-crash-report-upload
```

处理：

- 有登录账号才取 token；无账号保留；
- 多账号：报告记录 accountIdHash，优先对应账号；找不到则当前账号或等待；
- 2xx + OCS成功 → 删除；
- 401 → 保留，等账号/Token恢复；超期后丢弃；
- 429 → 保留，服务端 Retry-After/指数退避；
- 5xx/timeout → 保留重试，最大重试次数后仍可下轮再试；
- 400/413 → 不重试；记录日志并移到 rejected（或删除），可尝试更小截断版本一次；
- 上传成功但删除失败 → 下次重复上传，依赖 eventId 幂等/服务端去重；
- 单次只取少量，例如最多3条，避免大流量。

### 4. 启动调度

在下一次主进程初始化 WorkManager 后调度。

- 不在 `onCreate` 主线程同步读大量文件/发网络；
- 调度本身可以快速扫描目录计数；
- `:pushcore` 不调度 Worker；
- 应用未登录时也入队，Worker运行后等待/返回 retry；
- 用户清除数据/卸载则本地队列消失，这是系统预期。

---

## 五、可选增强：watchdog 与阶段日志

### 1. 主线程 watchdog

- 后台线程每1秒看主线程心跳；
- 主线程通过 `Handler.post` 更新时间戳；
- 超过例如5秒未更新：
  - 取 `Looper.getMainLooper().thread.stackTrace` 或 `Thread.getAllStackTraces` 的主线程栈；
  - 写一条 `MAIN_THREAD_STALL`（不是“系统 ANR”）；
- 连续卡死只写一次，恢复后再允许写；
- watchdog 自身必须单独线程，不能依赖主线程调度。

局限：

- 无法阻止系统 ANR；
- 极低内存时写盘不一定成功；
- 普通卡顿可能误报，需要阈值/冷却；
- 需确认不会造成额外功耗。

### 2. 最后阶段标记

关键业务路径写轻量持久化标记，例如：

```text
lastStage=JOIN_CALL
lastStageAt=...
```

只保留最近一个值，原子写小文件。  
在 SIGKILL/LMK 下一次启动时与 `ApplicationExitInfo` 一起上传，用于知道“死前在做什么”。

不能把每条聊天消息/每次网络请求都写入，这会造成性能和隐私问题。

---

## 六、隐私与安全

### 必须脱敏

上传前对 message、stackTrace、ExitInfo description 做统一 `CrashLogSanitizer`：

- `Authorization/Bearer/Basic/Cookie/token/password/secret`；
- URL userinfo、query 参数值；
- 邮箱、手机号；
- 本地绝对路径中的用户名；
- 内网域名是否允许保留需企业策略确认；
- 消息正文不纳入；
- 用户 ID 只保留不可逆 hash 或完全不传；
- 设备型号可以保留，但设备唯一 ID/IMEI/AndroidID/token绝对不上传。

iOS 代码注释已经指出 exception.reason可能包含 PII，并做500字截断；Android 不能仅截断，还需要替换。

### 存储

- 使用 `noBackupFilesDir`/私有 files，不放外部存储；
- 可选 Android Keystore AES-GCM 加密 pending 文件；
- 权限最小化、保留期限；
- 上传后立即删除；
- 日志访问仅调试版本/企业内部管理员。

### 网络

- 只走 HTTPS；
- 使用当前 Nextcloud应用密码/会话，不存明文密码新副本；
- 不把 `Authorization`写日志；
- 服务端认证、限流、大小限制、内容校验；
- 服务端保存周期明确，如30天后自动清除。

---

## 七、覆盖范围与诚实边界

| 故障类型 | 自研方案覆盖 | 说明 |
|---|---|---|
| Kotlin/Java 未捕获异常 | 可完整上报栈 | handler 落盘 + 下次启动上传 |
| Native C/C++ crash/tombstone | API30+部分覆盖 | ExitInfo读`REASON_CRASH_NATIVE`+可选trace；完整符号化栈需Crashpad/Sentry NDK |
| 系统 ANR | API30+部分覆盖 | ExitInfo `REASON_ANR` getTraceInputStream，OEM可能不给 |
| 主线程卡死但未ANR | watchdog可记录 | 自研堆栈，不是系统ANR报告 |
| 系统直接 SIGKILL/LMK | 只能事后原因 | ExitInfo/最后阶段，无栈 |
| Java OOM | best effort | handler可捕获但分配/写盘可能失败 |
| handler写盘前强杀 | 无法保证 | 下次 ExitInfo + 阶段日志 |
| system_server异常 | 无法捕获/上传 | 只能间接知道上次异常；需要系统/MDM日志 |
| :pushcore crash | JVM可；native靠ExitInfo | 多进程共享目录、主进程统一上传 |
| 完整原生 minidump | 不实现 | 自研成本/风险高；需第三方 native SDK |

---

## 八、分阶段实施建议

### 阶段 A：JVM 崩溃闭环（优先）

1. 修复 default handler，保存旧 handler链；
2. `CrashReportStore` 原子落盘；
3. 主进程启动扫描 pending；
4. `CrashReportUploadWorker`复用 reportlog；
5. 测试认证、OCS success、重试/删除。

风险低，收益最高。先覆盖当前 TODO 的最大价值。

### 阶段 B：进程退出原因

1. `ApplicationExitInfoCollector` API30+；
2. native/ANR/LMK记录；
3. 去重 JVM handler 与 ExitInfo REASON_CRASH；
4. `:pushcore` processName 采集与统一上传。

### 阶段 C：增强可观测

1. lastStage 标记；
2. watchdog 主线程栈；
3. 上传队列监控/诊断页入口（可选）。

### 暂不实施

- 自研 native signal + unwind；
- 上传完整 logcat；
- 自动上传普通调试日志（需单独隐私评估）；
- 一次接入第三方崩溃平台。

---

## 九、验证矩阵

| # | 场景 | 期望 |
|---|---|---|
| C1 | 调试构建主线程主动 throw RuntimeException | 崩溃前生成 pending JSON；进程按系统默认退出；下次启动上传成功并删除 |
| C2 | 后台线程未捕获异常 | 同上，threadName正确 |
| C3 | 异常 message 含 token/email/手机号 | 上传 body 已脱敏；无原始凭证 |
| C4 | 断网时启动，缓存有 pending | Worker等待；联网后重试成功 |
| C5 | 服务端401/会话失效 | 文件保留；登录恢复后可再传 |
| C6 | 服务端500/timeout | 指数退避，不丢文件 |
| C7 | 服务端400/413 | 不死循环重试；记录拒绝 |
| C8 | 上传成功但本地删除前杀进程 | 下次重复上传同eventId，服务端可去重 |
| C9 | 连续崩溃循环 | pending有上限，旧文件被清理，不占满磁盘 |
| C10 | P50 API30+ native crash模拟/ANR样本 | 下次启动能读ExitInfo原因；trace若系统保留则上传 |
| C11 | 系统低内存杀 | ExitInfo `REASON_LOW_MEMORY` 或下次可识别；无伪造堆栈 |
| C12 | :pushcore 被杀/异常 | 主进程启动扫描到其报告；只上传一次 |
| C13 | system_server异常模拟 | 不声称应用捕获；不崩溃循环；无错误日志 |
| C14 | 多账号/无账号 | 不串账号；401保留；无账号不丢pending |
| C15 | 正常启动/退出 | 不误报普通启动或主动退出 |

---

## 十、决策待确认事项

1. 线上 `/ocs/v2.php/apps/spreed/api/v4/reportlog` 是否可用，且是否允许 `client=Android`；
2. `clientModule`/`level` 的允许值、大小限制、限流、OCS成功码；
3. 是否允许上传设备型号/Android版本/应用版本，是否需企业隐私告知/开关；
4. 报告保留周期和服务端访问权限；
5. 是否需要覆盖native完整栈；如需，另评估 Crashpad/自托管 Sentry NDK，不采用纯Java handler方案；
6. 是否仅上报 `JVM_UNCAUGHT`，还是同时自动上报 `REASON_CRASH_NATIVE/ANR/LOW_MEMORY`；
7. 是否先在 CLPS 调试/企业内测渠道灰度，再全量。

**评估结论：建议先实施阶段 A；阶段 B可作为第二阶段扩展；阶段 C按排查需求决定。当前不修改源码，不引入第三方 SDK。**

