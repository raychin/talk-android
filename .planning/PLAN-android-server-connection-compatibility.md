# Android 同网络无法连接服务器兼容性优化计划

- 日期：2026-12-24
- 状态：**仅计划与代码分析，尚未修改代码；待日志/复现环境确认后再决定是否修复**
- 关联项目：`talk-android`、`nctalk-ios`
- 关联参考：`PLAN-call-network-interruption-android.md`

---

## 一、背景与结论

用户反馈：同一服务器、同一网络环境下，iOS 客户端能连上服务器，Android 客户端无法连上服务器。

补充约束：

- 路由器未对 Android 设备做单独限制；
- 设备未设置代理；
- 因此“路由器针对 Android MAC/主机限流”和“显式手工代理错误”优先级下调，但不完全排除 App 内残留 proxy 配置。

当前没有本次 Android 连接失败的 logcat、具体服务器 URL、证书类型及失败页面提示，**不能直接确定唯一原因**。

从代码对比看，Android 有几条 iOS 不存在或实现不同的失败路径，优先级如下：

1. **Android 自定义 TLS TrustManager、证书信任弹窗及主机名校验流程**（最高怀疑）；
2. **Android 把 `NET_CAPABILITY_VALIDATED` 当作在线硬条件**，内网、Private DNS、企业网络可能被误判离线；
3. IPv6/Private DNS/DNS 解析路径差异；
4. Android 旧系统 TLS/根证书兼容性；
5. URL 规范化、HTTPS→HTTP 自动降级、重定向；
6. Cookie/WebView 登录态/client certificate 差异；
7. App 内残留代理配置（用户认为未设置，低优先级）；
8. 路由器 DHCP/MAC 随机化/AP 隔离等设备级差异（用户认为未单独设置，低优先级）。

---

## 二、iOS 对照实现

### 2.1 URL 规范化与登录错误分类

`nctalk-ios/talk-ios-main/NextcloudTalk/LoginViewController.swift`：

- `trimmingCharacters(in: .whitespacesAndNewlines)`；
- `lowercased().hasPrefix("https://") / "http://"`，协议判断不区分大小写；
- 无协议自动补 `https://`；
- 末尾 `/` 只去掉一层；
- `URL(string:)` 后校验 `host` 非空且 scheme 只能 http/https；
- 对失败分类：
  - 断网、超时、DNS、无法连接 → 清晰展示网络错误；
  - `NSURLErrorServerCertificateUntrusted` → 证书信任界面；
  - HTTP/其它错误 → 服务器未找到提示。

### 2.2 自签证书信任流程

`NextcloudTalk/CCCertificate.m`：

- 在认证 challenge 中保存当前叶证书的 DER；
- 与用户以前接受过的叶证书文件逐一比较；
- 相同则用 `URLCredential(trust:)` 接受该 server trust；
- `LoginViewController.trustedCerticateAccepted()` 后会自动重新调用登录流程。

`NextcloudTalk/NCBaseSessionManager.swift`：

- 默认 `AFSecurityPolicy(pinningMode: .none)`；
- 证书 challenge 交给 `CCCertificate.checkTrustedChallenge`。

`NextcloudTalk/Info.plist`：

- 仅对 `clps.com.cn`、`clpsgroup.com.cn` 及其子域配置 `NSExceptionAllowsInsecureHTTPLoads=true`；
- 不是无差别关闭 ATS，也不是无差别信任所有证书。

### 2.3 iOS 流程特点

- 证书校验失败不会卡死网络线程，而是以错误回调回主线程弹证书界面；
- 用户接受后自动重新尝试登录；
- 接受记录按叶证书 DER 持久化；
- 对主机名 mismatch 的容忍顺序与 Android 不同：iOS 的已保存叶证书匹配路径不一定先经过 Android 那种默认 hostname verifier，因此 IP 访问、SAN 不匹配、内部别名的自签证书可能出现 iOS 接受后可通、Android 仍拒绝。

---

## 三、Android 当前实现和差异

### 3.1 OkHttp 基础配置

`RestModule.java`：

```text
connectTimeout = 45s
readTimeout    = 45s
writeTimeout   = 45s
retryOnConnectionFailure = true
CookieJar = JavaNetCookieJar(cookieManager)
sslSocketFactory = SSLSocketFactoryCompat(trustManager)
hostnameVerifier = TrustManager.getHostnameVerifier(OkHostnameVerifier.INSTANCE)
```

额外注入手动 `Proxy`（来自 AppPreferences）。

`network_security_config.xml`：

- `cleartextTrafficPermitted=true`；
- trust anchors 包含 system 和 user。

注意：实际 TLS 使用自定义 `TrustManager`，并不等于直接使用系统默认 Network Security Config 的信任逻辑；user 安装的 CA 是否被自定义 `TrustManagerFactory.init(null)` 采纳，需要实测。

### 3.2 自定义 TrustManager 的潜在问题

`utils/ssl/TrustManager.java`：

1. `systemTrustManager.checkServerTrusted(x509Certificates, s)` 成功 → 通过；
2. 失败 → 只取 `x509Certificates[0]` 叶子证书发 `CertificateEvent`；
3. 在 `checkServerTrusted` 内用循环等待最多 **15 秒**：
   ```java
   long startTime = System.currentTimeMillis();
   while (!isCertInTrustStore(x509Certificate) &&
          System.currentTimeMillis() <= startTime + 15000) {
       //do nothing
   }
   ```
4. 用户点“是”后 `addCertInTrustStore(cert)`，只保存单个叶子证书到 App 私有 KeyStore；
5. HostnameVerifier 先要求系统默认 hostname 验证通过，再检查本地保存的证书。

潜在失败场景：

- 用户在 15 秒内没有点“信任” → 原 TLS 握手失败；
- 用户超过 15 秒后才点“是” → 证书保存了，但原连接已失败，Android 没有 iOS 的自动重试；
- TLS 发生在后台/无 started Activity → `CertificateEvent` 普通 EventBus 订阅者可能不存在，弹框不出现，等待 15 秒后失败；
- 证书 SAN 与输入地址不匹配（用 IP、内部别名）→ `defaultHostNameVerifier.verify` 先返回 false，即使本地已保存叶证书也不接受；
- 只保存叶子证书不支持完整自定义链信任，某些内部 CA/中间证书环境 iOS 可用而 Android 不行；
- 自签证书被多台服务器共用同一叶证书时，本地按证书 DER 接受可能扩大信任范围；
- `MainActivity.onResume()` 每次 `SecurityUtils.createKey()` 重建同名 KeyStore alias（与应用锁相关，但与网络 TLS 的 `TrustManager` keystore 是不同目录；不要把二者混淆）。

### 3.3 服务器地址探测和 HTTPS 降级

`account/ServerSelectionActivity.kt`：

- 只 `trim()`；
- 判断协议用区分大小写的 `startsWith("http://"/"https://")`；
- 只删一个末尾 `/`；
- 无协议时先 `https://`；
- HTTPS 请求任何失败都会尝试：
  ```kotlin
  checkServer(queryStatusUrl.replace("https://", "http://"), false)
  ```

差异/风险：

- 证书错误被自动 HTTP 降级掩盖，最终可能显示成另一个通用网络错误；
- 如果服务器/网络只允许 HTTPS，HTTP fallback 也失败，用户看到“连不上”；
- URL 包含大写协议、端口、子目录、`/index.php` 时与 iOS 规范化行为不同；
- 重定向到另一主机可能丢 Authorization/跨域 Cookie，Android/iOS 具体行为可能不同。

### 3.4 网络在线状态被过度简化

`NetworkMonitorImpl.kt`：

```kotlin
val connected = capabilities.hasCapability(NET_CAPABILITY_VALIDATED)
```

`onCapabilitiesChanged`、`isConnected()` 都以 `VALIDATED` 为准；`onAvailable` 先 true，随后 capabilities 可能把它改为 false。

可能误判场景：

- 内网/隔离网无法访问 Google/公网探测地址；
- 企业代理、Private DNS、VPN 导致系统验证失败，但目标服务器可直连；
- 门户 Wi‑Fi 尚未登录外网，但内网服务器可用；
- 厂商 ROM 修改连通性探测行为。

业务依赖 `isOnline=false` 后可能跳过请求，例如：

- `ConversationsListActivity.fetchRoomsSilently()` 离线时直接返回；
- Settings 根据 isOnline 隐藏部分入口；
- 多个 NetworkEvent 重试分支依赖这个值。

这与 iOS 系统网络栈不同：iOS 能到目标服务器时通常能发请求；Android 被自有 VALIDATED 判断提前阻断。

### 3.5 代理（降优先级）

用户确认未设置代理，但代码上仍有 App 内独立代理：

- iOS 通常使用系统代理；
- Android 通过 AppPreferences 的 `proxy_type/proxy_host/proxy_port/...` 构造 `Proxy`；
- 中文时代旧版本曾把本地化“不使用代理”存为 proxyType，而 `RestModule` 与 `"No proxy"` 比较，可能误判；
- 该问题已有本地修复（稳定 proxy enum + normalize）待发布，不在本次计划重复修改；
- 若故障设备旧包曾打开过代理界面或切换语言，仍要检查存储值。

---

## 四、候选原因与证据映射

| 编号 | 可能性 | 预期日志/表现 | 还需确认 |
|---|---|---|---|
| H1 | 自签/内部证书，用户未在 15 秒内接受 | `CertificateEvent`、`TrustManager` 日志、15 秒后 `SSLHandshakeException`；首次点信任后重试是否成功 | 服务器是否自签/内部 CA；是否弹过证书框、点击时间 |
| H2 | 证书 SAN 与访问地址不匹配 | Android 仍 TLS 失败，iOS 接受证书后成功；默认 hostname verifier 拒绝 | 证书 SAN；是否用 IP/内部别名；iOS 是否手动信任过 |
| H3 | Android 自定义 TrustManager 不采纳系统用户 CA/内部链 | `TrustAnchor not found`/`unable to find valid certification path`；iOS 系统已安装 CA 正常 | 设备是否安装 CA；CA 位置；完整 chain |
| H4 | `NET_CAPABILITY_VALIDATED=false` 被当离线 | `Network status changed: false` 但 Chrome/Ping 目标可达；请求可能根本不发 | `dumpsys connectivity`、App 日志、是否能浏览器访问 |
| H5 | DNS/Private DNS/IPv6 失败 | `UnknownHostException`、`ConnectException`、`Network is unreachable`；iOS 解析不同 | Android DNS、Private DNS、VPN、IPv4/IPv6 |
| H6 | 旧设备 TLS/加密套件/根证书不兼容 | `SSLHandshakeException: handshake failed`；iOS 新系统成功 | Android 版本、服务器 SSL 扫描 |
| H7 | 地址规范化/HTTPS→HTTP 重定向 | 先用一种 URL 失败；日志显示 downgrade request；iOS 同样地址成功 | 输入 URL、重定向链、尾部斜杠 |
| H8 | Cookie/WebView/客户端证书 | HTTP 层到达但 401/403/重定向登录循环 | 请求日志、Set-Cookie、CA/client cert |
| H9 | App 残留代理 | 实际请求走错 host/port；旧语言值；不是路由器设置 | App 设置/DataStore proxy_type（用户认为未设） |
| H10 | 路由器设备差异 | 只 Android 断；iOS/PC 正常；同一 AP | DHCP、MAC 随机化、AP 隔离（用户认为无特殊配置，最低） |

---

## 五、阶段 0：先取证，不改行为

### 5.1 Android 端日志

从点击登录/启动连接前到失败后抓取：

```powershell
adb logcat -v threadtime > android-connect.log
```

过滤：

```text
okhttp.OkHttpClient
TrustManager
CertificateEvent
NetworkMonitorImpl
NetworkMonitorAutoDetect
ConnectivityService
AndroidRuntime
SSLHandshakeException
CertificateException
UnknownHostException
ConnectException
SocketTimeoutException
Cleartext
```

重点判断停在哪一层：

- 没发出请求：可能 `NetworkMonitor isOnline=false`、UI 流程问题；
- `UnknownHostException`：DNS；
- `ConnectException/SocketTimeoutException/Network unreachable`：路由/IPv6/防火墙；
- `SSLHandshakeException`、`CertificateException`：TLS/证书/主机名；
- 有 HTTP 401/403：认证、Cookie、client certificate；
- 有 HTTP 200 但 UI 仍异常：业务解析/Account 保存问题。

### 5.2 环境信息

- Android 品牌/系统版本/WebView 版本；
- 登录输入的具体 URL（是否带 http/https、端口、尾部斜杠、子目录）；
- iOS 实际成功使用的完整 URL；
- 是否同一 AP、同频段、是否用 MAC 随机化；
- 失败时浏览器打开 `/status.php`、`/ocs/v2.php/cloud/capabilities` 是否可达；
- App 内代理设置值与 DataStore `proxy_type`；
- Android 是否设置 Private DNS、VPN、工作资料；
- 服务器证书链、SAN、自签/内部 CA/公网 CA。

### 5.3 证书检查

在电脑上：

```powershell
openssl s_client -connect <host>:443 -servername <host> -showcerts
```

确认：

- 是否发送完整中间证书链；
- 叶证书 SAN 是否包含输入 hostname；
- 是否自签/内部 CA；
- TLS 版本和加密套件；
- 是否要求客户端证书。

---

## 六、候选修复方案

### P0-1：Android 证书信任流程对齐 iOS 的用户体验（不降低安全性）

涉及：

- `utils/ssl/TrustManager.java`
- `activities/BaseActivity.kt`
- `events/CertificateEvent.java`
- `account/ServerSelectionActivity.kt`
- `account/WebViewLoginActivity.kt`

建议内容：

1. **移除 `checkServerTrusted()` 内 15 秒 while 自旋等待**；
   - 握手线程只负责校验/抛出带证书信息的异常；
   - 不能阻塞 OkHttp 线程，也不能依赖当时必须有 Activity 订阅 EventBus。
2. 捕获证书错误后切换到主线程展示证书信息；
   - 明确显示 subject、SAN、issuer、有效期、SHA-256 指纹；
   - 用户接受 → 保存证书/CA → **自动重试原请求**；
   - 用户拒绝/取消 → 清晰失败，不继续。
3. 对自签/内部 CA：
   - 优先导入完整 CA 根证书，而不是只保存叶子；
   - 校验时使用包含系统 + 用户信任的 `TrustManager`（优先正确接入 Network Security Config，而不是自建仅系统默认的 X509TrustManager）；
   - 若继续支持单叶证书例外，应明确记录用户接受的主机和证书指纹，不能只按叶证书在所有主机通用接受。
4. Android 的网络请求与 WebView 证书信任策略统一，避免 WebView 能打开登录页而 API OkHttp 失败；
5. 主机名不匹配时单独提示风险并显式让用户确认；不能直接复制 iOS 的无条件叶证书接受，避免 MITM。

参考 iOS：

- `CCCertificate` 持久化叶证书 DER 并按指纹比较；
- 用户接受后 `trustedCerticateAccepted()` 自动重新登录；
- Android 的实现应保留“不卡线程、用户接受后自动重试、持久化信任”的优点，同时保留更严格的主机名校验。

### P0-2：修复网络状态误判

涉及：

- `data/network/NetworkMonitorImpl.kt`
- 使用 `isOnline` 阻断请求的业务入口（ConversationsList、Settings 等）

建议：

- 将 `NET_CAPABILITY_VALIDATED` 从“唯一在线条件”降为参考；
- 至少区分：
  - 无任何网络；
  - 有网络但未验证公网（仍可能到达内网服务器）；
  - 已验证公网；
- 对已配置的服务器，以实际请求成功/失败为准；
- 增加针对当前服务器 `/status.php` 的轻量探活；
- 即使 VALIDATED=false，也应允许用户手动重试/登录目标服务器。

### P1：统一 URL 规范化和错误语义

涉及：

- `account/ServerSelectionActivity.kt`
- `account/AccountVerificationActivity.kt`
- `account/WebViewLoginActivity.kt`
- `account/data/LoginRepository.kt`

建议：

- 与 iOS 一致做 trim、大小写不敏感 schema 判断、URL 解析校验；
- 保留服务器子路径但去除多余尾部斜杠；
- 不把任何 HTTPS 错误自动降级为 HTTP：
  - 仅当明确服务端不支持 HTTPS/连接拒绝且允许明文时提示用户切换；
  - 证书错误应单独归类，不要被 HTTP fallback 覆盖；
- 展示失败阶段且不记录敏感凭据。

### P1：代理状态清理

虽然用户确认未设置代理，仍需在代码层保证：

- proxyType 只用稳定枚举（已有本地修复）；
- 设置界面“无代理”时，不因旧语言字符串被误判；
- 默认跟随系统代理，或至少允许“跟随系统”选项；
- `Proxy.Type.valueOf` 前校验枚举，禁止非法值崩溃。

### P1：DNS/IPv6 与 TLS 兼容性

- 先以日志证明，不预先修改网络栈；
- 若确认 IPv6 路由不通：让连接在 IPv6 timeout 后及时回退 IPv4，或提供诊断信息；
- 若确认 Android 旧 TLS：服务器启用 TLS1.2+ 的兼容套件并发送完整证书链；
- 不推荐关闭证书验证或启用 SSLv3/TLS1.0。
- 检查 Private DNS/VPN/办公配置对目标域名的影响。

### P2：Cookie/WebView/client certificate

- 登录成功后确保 WebView Cookie 与 OkHttp CookieJar 同步；
- 若服务器要求 mTLS，检查 Android KeyChain alias 是否已选、certificate chain 是否有效；
- 对 401/403 与网络层连接失败分别提示，避免都显示“无法连接服务器”。

---

## 七、验证矩阵

| 场景 | 操作 | 预期 |
|---|---|---|
| V1 正常公网 HTTPS | Android/iOS 同 WiFi 登录 | 均成功，不出现误报离线 |
| V2 正常但系统 VALIDATED=false 的内网 | Android 连接内网服务器 | 能实际发起请求并登录，不因 isOnline=false 静默跳过 |
| V3 自签证书首次连接 | 清除本地信任后连接 | 弹明确证书信息，不阻塞线程；点信任后自动重试成功 |
| V4 自签证书超过 15 秒才点 | 弹框后等待 >15s 再接受 | 原请求可继续或被放到重试队列，不应出现“点了信任仍失败且无重试” |
| V5 SAN 不匹配/IP 访问 | 证书只含域名，用 IP | 明确风险提示；行为与产品安全策略一致，不静默接受 |
| V6 无证书弹框时机 | 后台/非 Activity 上下文触发 TLS | 不因无 EventBus 订阅者卡 15 秒；错误结构化回传 |
| V7 用户拒绝证书 | 点拒绝 | 立即失败且不保存信任 |
| V8 URL 大小写/尾斜杠 | 输入 `HTTPS://host/` | 正确规范化；证书错误不被 HTTP 降级掩盖 |
| V9 DNS/IPv6 故障 | 断 IPv6 / 配错 Private DNS | 日志能定位到 DNS/路由层，不误判为证书问题 |
| V10 proxy 旧值/无代理 | 升级旧语言版本后连接 | 无代理状态正确，不因本地化字符串崩溃或走错代理 |
| V11 mTLS | 需要客户端证书的服务器 | 正确提示选择/读取凭据，或明确证书错误 |

---

## 八、当前决定与下一步

1. **暂不修改业务代码**；本计划只登记分析、证据需求、候选修复及验证方案。
2. 首先取得故障 Android 设备本次失败日志，分类到 DNS、TCP、TLS、HTTP、认证中的哪一层。
3. 如果日志显示证书/主机名问题，优先按 P0-1 修复 TrustManager 与重试流程；
4. 如果日志显示 App 自判离线且浏览器可访问，按 P0-2 修复 NetworkMonitor；
5. 只有日志证明 IPv6/TLS 兼容问题时再修改网络协议参数，避免无证据调参。

**本轮未修改任何源码；新增本计划文档仅用于后续评估。**
