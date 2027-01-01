# 綦桐AI网关 完整更新日志
> 包名：com.qtwl.gateway
> 签名证书：qitong.jks (别名: qitong)
> 最后更新：2027-01-01
---
## 🔥 v3.18.55（正式发布）
> 主题：**服务商/模型卡片收进 ⋮ 菜单（名称不再被按钮挤压）+ 远程管理登录态 Cookie 双通道注入 + MCP 支持绑定头 Key 并可直接拉线上模型**

### 🎨 一、服务商名「看不全」→ 操作按钮收进 ⋮ 菜单
- 服务商卡片原来一行右侧堆了 7 个图标按钮（▲▼🔴🔍🔄✏️🗑），把标题压到只剩「P5·日…」几个字。
- 现在右侧只留一个 **⋮**（MoreVert）溢出菜单，标题 `maxLines` 放宽到 2 行，服务商全名完整可读。
- 菜单项：▲上移 / ▼下移 / 🔴停用·🟢启用 / 获取模型（可测速筛选）/ 同步模型（全量覆盖）/ 编辑 / 删除（红字）。
- 模型卡片同样改造：把整排「测速/别名/删除/代理/开关」文字按钮收进 ⋮ 菜单（测速 / 编辑别名 / 删除 / 走代理↔直连切换）+ 保留 Switch。

### 🔐 二、远程管理「显示登录了但打开管理没登录态」
- 根因：线上 `AuthManager.currentUser` 同时认 `Authorization` 头和 cookie `qt_session`，而 APP 之前只往 localStorage 写 token、没写 cookie，部分页面请求仍被当未登录。
- 修复：打开网页管理时，向 WebView 的 CookieManager 同步注入 `qt_session` / `qt_token` cookie（对 `baseUrl` 与 `https://host` 各设一遍并 flush），登录态双通道送达。

### 🔑 三、MCP 支持「绑定头 Key」+ 直接拉线上模型
- 站点新增「MCP 头名称 / 头值」可选字段（默认头名 `X-MCP-Token`），与线上 `resolveMcpAuth` 对齐：
  - 填 **6 位账号授权码** → 拿该账号权限；填 **sk- API Key** → 拿 owner 权限；留空 → 自动走「登录 token 换 6 位码」。
  - 头 Key 在界面一律打码显示，绝不明文。
- MCP 控制台新增「通过 MCP 获取线上模型」：调线上 `model_get_all` 工具，**即使会话 token 过期，只要有头 Key 也能拉到模型清单**。

---
## 🔥 v3.18.54（正式发布）
> 主题：**同步 5 个 P0 根因全修 + 远程管理登录态自动续期 + 本地模型可被外部 APP 使用 + 「获取→测速→勾选添加」**

### 🧠 一、方法：派子代理并行审计
按你的要求派了「移动应用开发专家」分身做只读排查（同步模块 + 远程管理），拿到逐条带行号的证据后动手。
（远程管理那个分身因网络超时挂了，我自己接着查完。）

### 📦 二、同步模块 —— 子代理审计出的 5 个 P0（这就是「上传成功仍拉不到」的真凶）

| # | 缺陷 | 为什么致命 |
|---|---|---|
| P0-1 | **WebDAV `listFiles` 把「PROPFIND 失败」当「目录为空」**：`exec()` 丢弃非 2xx 状态码，`listFiles` 一律 `return emptyList()`；`test()` 还把 405 判成连通正常 | 只要服务端 PROPFIND 回 401/403/405，**PUT 照样 200 → 界面✅；PROPFIND 空 → 说「目录为空」**。用户永远看不出是权限/能力问题。这正是「上传成功拉不到」第二条独立根因 |
| P0-2 | **导入计数是「设备数」不是「记录数」**，且 `importFromSnapshot` 返回 `Unit`、三段全 `runCatching` 静默吞错 | 只要快照能解码就 `imported++`，哪怕 0 条服务商 0 条模型。模型靠 `providerNameById[m.providerId] ?: continue` 关联 —— 快照没 providers 域就**整批模型静默全丢** |
| P0-3 | **30 天过期过滤是静默 `continue`** | `updatedAt==0`（脏快照）或对方设备时间偏差 → 必被滤掉，然后 `ok=true` 显示「拉取成功」 |
| P0-4 | **WebDAV `base()` 端口/scheme 拼错**：`effectivePort()` 不管 scheme 恒返回 80 | `https://host`（port 留空）→ 拼出 **`https://host:80`** 必连不上；host 自带 `:8443` 再叠 `:443` → 非法 URL；basePath 无前导 `/` → `http://hostqitong-sync`。而 UI placeholder 原文就是「https://dav.example.com」，按提示填就中招 |
| P0-5 | **`others` 为空时返回 `ok=true`**；`devicesOnline` 全仓库无赋值点 | 恒显示「✅ 同步完成，在线设备 0 台」，用户以为成功了其实什么都没导 |

**修复（全部落地）**
- `RemoteFs`：`listFiles` 失败原因记入 `listError()`（401/403/404/405 各带中文说明）；href 正则放宽（带属性 `xmlns:`、`ns0:` 前缀）；跳过目录集合项
- `WebDavFs.base()`：https→443、host 自带端口优先、basePath 自动补前导 `/`
- `importFromSnapshot` 改为返回 **`ImportReport`**（providersIn/Up/Up、modelsIn/Up/Skipped、settings、errors），**更新服务商时保留本机 apiKey**（旧实现整行替换会把本机 key 冲掉），模型更新顺带对齐 contextWindow/useProxy
- `pullOnly`：读 `lastListError()` 区分「列举失败 / 目录真空 / 身份串货」；被过期过滤**显式写进提示**；**只有真写出记录才 ok=true**（`importedRecords > 0`）
- 身份自愈后**保留设备名与首次加入时间**，并把旧 id 记入「已退役」集合 —— 否则远端 `state/<旧id>.json` 会被当成「另一台设备」反复导入本机
- 手动同步与后台自动同步**互斥**（`SyncScheduler.isSyncing` 检查）

### 🌐 三、远程管理「打开管理拿不到登录态」—— 找到真因
线上会话是 **7 天过期**（`Database.saveSession`），而 APP 把 token 一直存着、界面永远显示「已登录」。
过期后「打开管理」把旧 token 注进 WebView → **页面能开、每个 API 都 401、前端 `location.href='/login'`** → 用户看到的就是登录页。

**修复**
- `RemoteClient` 新增 `isTokenValid()`（调 `/api/auth/me` 验）与 `refreshSession()`（用已存账密静默续期）
- 「打开管理」前**先验 token**：有效直接进；过期则**自动用存的账号密码续期**再进；续期失败给明确提示
- `RemoteWebActivity`：**被踢回 `/login` 时自动重新注入 token 并跳回首页**（最多重试 1 次，防死循环）

### 💻 四、本地模型「别的 APP 用不了」—— 两个架构级根因
1. **端口写死 8080**：`registerLocalModelProvider` 把本地服务商写成 `http://127.0.0.1:8080`，而 `LocalLlmEngine` 的 llama-server 实际在 **18080~18099 里动态选端口**（`pickFreePort`）——端口永远对不上。
2. **本地地址被走了代理**：`AiModel.useProxy` 默认 `true`，用户在代理设置里配了代理后，**发往 127.0.0.1 的请求也被扔进代理**，而代理访问不到手机回环地址 → 必失败。

**修复**
- 本地服务商 baseUrl/port **改为取引擎真实端口**（`LocalLlmEngine.serverPort()`），每次加载都跟着修正
- `UpstreamClient.createClient()` 加 **`ProxySelector`**：host 是 localhost/127.*/::1/0.0.0.0 → `NO_PROXY` 直连（SOCKS5 那条在 `Socks5SocketFactory` 里同样加回环直连）
- 新增 `getClientForUrl(url, useProxy)` / `isLoopbackUrl(url)` 备用

### 📥 五、「获取 → 单独测速 → 勾选添加到本地」
- 服务商卡片新增 **「获取」（放大镜）** 按钮：拉上游 `/v1/models` 到**候选面板**（不落库）
- 面板里每个候选模型：**可单独测速**（TTFT / tps / 总耗时，失败显示真实原因）、可搜索、已存在的自动灰掉
- 勾选后「**添加所选**」——只新增选中的，不删除已有模型（旧「同步」是全量覆盖，等于只能全加）
- 数据层：`candidateModels` / `candidateProviderId` / `candidateLoading` / `candidateMessage` + `fetchCandidateModels` / `testCandidateSpeed` / `addSelectedCandidates`

双轨 v3.18.54 / v3.18.54-1（vC=243）

---
## 🔥 v3.18.53（正式发布）
> 主题：**多设备同步「上传成功但拉取不到」根因修复（设备身份串货自愈）+ 拉取诊断可读化**

### 🐛 一、需求：多设备同步还是不能用，上传提示成功但获取不了
**用户原话**：「多设备同步 还是不能用 上传提示成功了 获取不了 继续更新」

### 🔍 二、根因（架构性缺陷，不是网络/凭证问题）
关键背景：你刚**换了手机**（V2171A → V2452A）。换机走「手机搬家 / 互传 / 数据克隆」时，APP 的 `shared_prefs`（含 `sync_device_identity`）会被整包复制到新手机，于是**两台设备的 `deviceId` 完全相同**。

后果链条：
1. `SyncEngine.pushOnly` 把本机快照写到 `state/<deviceId>.json` —— 两台设备写**同一个文件名**，互相覆盖，都返回「上传成功」；
2. `SyncEngine.readOthersWithSnapshots` 里 `listFiles(...).filter { !it.startsWith(self.deviceId) }` —— 因为文件名（=deviceId）和本机 `deviceId` 相同，**唯一的快照被自己过滤掉**；
3. `pullOnly` 拿到空的 `others` → 永远提示「远端暂无其它设备数据」，永远拉不到。

**现象与代码路径完全吻合**：上传成功（写自己那份，当然成功）、拉取拿不到（对方那份被当成自己滤掉）。

### 📦 三、改动清单（4 处）
- `sync/SyncModels.kt`：`DeviceIdentity` 新增 `fingerprint` 字段（机型 | ANDROID_ID，换机必变）。
- `sync/SyncEngine.kt` `getIdentity()`：**身份撞车自愈**——落盘身份的指纹与本机当前指纹不一致时，判定该 `deviceId` 是被搬家/互传串过来的，**自动重新生成本机 `deviceId`**；老身份（无指纹字段）只补指纹、不换 id，避免打断既有设备。
- `sync/SyncEngine.kt` `readOthersWithSnapshots()`：过滤依据从「文件名 `startsWith` 本机 id」改为「解码后快照内容里的真实 `deviceId` ≠ 本机 id」，不再被文件名/脏数据误滤。
- `sync/SyncEngine.kt` `pullOnly`：**拉取诊断可读化**——区分「目录真为空 / 只有本机一份（身份串货，提示检查设备标识）/ 有 N 份但无 1 份与他机不同」，直接告诉用户是哪一种，不再笼统说「暂无数据」。
- `ui/screens/SyncScreen.kt`：本机设备卡新增**「设备指纹」展示行**，两台手机可直接肉眼对比是否不同，一眼判断有没有串货。

### ⚠️ 四、你需要配合确认的一点
装上新版后：两台手机的「同步」页顶部各自看一眼**设备ID 和设备指纹**——
- 两台**不同** → 正常，拉取应该就能拿到对方数据了；
- 两台**相同** → 说明旧版数据把身份也同步/复制过来了，新版的自愈逻辑会在指纹确实不一致的机器上自动换新 id；若仍显示相同（极少数 ANDROID_ID 撞车），到「修改设备名」旁我会再加一个「重新生成本机设备ID」按钮，你点头我下一版补上。

双轨 v3.18.53 / v3.18.53-1（vC=242）

---
## 🔥 v3.18.52（正式发布）
> 主题：**线上网关 MCP 全能力直连 —— APP 可操控线上全部业务，线上新能力自动同步可见**

### 🔌 一、需求：把线上直接对接 APP，通过 MCP 线性同步线上数据
**用户原话**：「把线上直接对接 APP，可以直接通过 mcp 线性同步线上数据，直接打通 APP 可操控线上所有业务」

### 🔍 二、先查证再动手（不凭猜）
1. 线上网关容器 `qitong-ai-gateway` 运行 v1.318.20，healthy。
2. jar 里确实有 `http/McpServer.class` + `McpAuth.class`。
3. 线上源码 `Main.kt` 挂载 `post("/mcp")` + `get("/mcp")`，JSON-RPC 2.0 单端点，支持 `initialize` / `tools/list` / `tools/call`。
4. 实测 `https://ai.jili5.cn/mcp` 外部可达：GET 返回端点说明，POST `initialize` 返回 protocolVersion 2024-11-05，匿名 `tools/list` 返回 38 个只读工具。

### 🔐 三、鉴权机制（本项目踩坑重点）
`resolveMcpAuth` 只认三种凭证：① 6 位纯数字账号授权码；② `sk-` 开头且 enabled 的网关 API Key；③ 不带凭证 → 匿名只读降级（写类工具一律拒绝）。
**APP 现有的会话 token 不被 /mcp 识别**，所以链路是：
`会话 token → POST /api/mcp/tokens 换 6 位授权码 → 用授权码调 /mcp`，码按站点缓存在 prefs，失效自动重取。
实测差距：**匿名 38 个只读工具 / 带授权码 164 个（管理员全权限）**。

### 📦 四、改动清单（4 个新文件 + 5 处接入）
- 新增 `remote/RemoteMcpClient.kt`（338 行）：probe / initialize / listTools / callTool / ensureCode / rotateCode
- 新增 `ui/screens/RemoteMcpScreen.kt`（397 行）：MCP 控制台（连接状态、搜索、只读可写徽章、参数对话框执行回显）
- 新增 `agent/RemoteMcpTools.kt`（110 行）：给云端模型的 `remote_mcp` 工具
- `utils/AgentTools.kt`：BUILTIN 加 `remote_mcp` + 实现 `runRemoteMcp()`（本地模型链路）
- `agent/AgentExecutor.kt`、`utils/AgentToolBridge.kt`：defaultTools / 桥接层追加 RemoteMcpTools
- `ui/screens/RemoteSitesScreen.kt`：每站加 MCP 入口按钮 + 状态 + 页面跳转 + Build 图标 import
- `app/build.gradle.kts`：vC 240→241，versionName 3.18.51→3.18.52（cs 轨 3.18.52-1）

### 💡 五、设计取舍：为什么是「1 个工具 + 2 个动作」而不是 164 个工具
线上能力会持续增长，逐个硬编码进 APP 的工具表等于永远追不上；且本地小模型上下文只有 4K~8K，164 个工具定义直接撑爆提示词、放大模型瞎编概率。改成两步式（先 `action=list` 看有什么，再 `action=call` 精准调用），准确率与可维护性都高。

---
## 🔥 v3.18.51（正式发布）
> 主题：**测速全失败根因修复（代理绕过）+ 测速错误可读化与自动诊断 + 模型组多选编辑/启用开关/组内测速**

### 🩺 一、测速全盘失败的根因：测速器绕过了代理配置
**用户原话**：「测速 为啥全提示 错误 失败 修」

**根因（架构性缺陷，不是参数问题）**：`ModelSpeedTester` 原先通过 `defaultClient()` **自建了一个裸 OkHttpClient**——

```kotlin
OkHttpClient.Builder()
    .connectTimeout(15, SECONDS).readTimeout(30, SECONDS)
    .followRedirects(true).retryOnConnectionFailure(false)
    .build()
```

这个客户端**完全绕过**了 APP 在 `UpstreamClient.createClient()` 里配置的 `java.net.Proxy(HTTP, InetSocketAddress(host, port))` 与 `Socks5SocketFactory`。

后果链条：用户在「代理设置」里配了代理 → 网关转发上游一切正常 → **但测速器走的是直连** → 需要代理才能访问的上游（OpenAI / Claude / 各类海外中转）在直连下必然超时 → 排行榜**满屏「错误/失败」**。

也就是说：**网关明明是通的，测速却在报错**，用户自然会怀疑「测速坏了」。

**修法**：测速器不再自建客户端，改为运行时取
`UpstreamClient.getClientForModel(useProxy)` —— 与真实转发**同一条网络路径**。模型侧 `AiModel.useProxy`（`@ColumnInfo("use_proxy")`，默认 true）作为开关，逐一透传到三个调用点：引擎批量测速、`GatewayViewModel.testModelSpeed`（单模型测速）、`precheckForcedPoolModels`（强制池预热探测）。**测速能通 = 转发能通**，两边口径彻底对齐。

### ⏱ 二、修掉「无限读」把测速挂死的反向坑
转发用的客户端是 `readTimeout(0)` + `callTimeout(0)`（无限，为了支持长流式对话）。测速若原样复用它，遇到「上游接了连接却一个字节都不吐」的情况会**永久阻塞**——协程的 `withTimeoutOrNull` 中断不了 OkHttp 的阻塞 `execute()`，线程就此泄漏，用户看到的是**一直转圈**（比「失败」体验更差）。

现通过 `newBuilder()` 派生**子客户端**，只覆盖超时参数（不新建连接池，代理与 TLS 配置原样继承）：
- `connectTimeout` 15s / `readTimeout` 30s / `callTimeout` 40s
- `callTimeout > readTimeout`，否则会把正常的慢流式请求提前砍掉
- 三项均低于总预算一半，保证单请求失败后还有余量做降级重试

总预算 `DEFAULT_TIMEOUT_MS` 由 45s → **90s**（warmup + 3 轮采样，慢模型 45s 容易撞线被误判超时失败）。

### 🧠 三、测速失败原因可读化 + 界面自动诊断
**旧体验**：测速失败只显示「测速失败」四个字，用户无法判断是网络、代理、Base URL 还是 Key 的问题。

**新实现**（三件套）：
1. `extractErrorDetail(raw)` —— 从上游错误体依次尝试 `{error:{message}}` → `{message}` → 原文截前 100 字，把 `HTTP 404 · model not found` 这类真实原因抽出来；
2. `describeException(e)` —— 网络异常翻译成人话：`SocketTimeoutException→连接超时`、`UnknownHostException→域名解析失败（检查 Base URL）`、`SSLException→TLS 握手失败（证书/代理）`、`ConnectException→连接被拒绝（端口/代理未启动）`；
3. `singleRound(..., onFail)` 失败回调 —— 把原因一路带回 `measure()` 写入 `SpeedMetrics.errorMessage`，排行榜每行**直接展示真实原因**（最多 2 行）。

**界面自动诊断卡片**：全部模型失败时，在红点下方按失败原因归类给出**可操作处置建议**——超时 → 查「走代理」开关与代理端口白名单；域名解析 → 核对 Base URL 是否含 /v1；TLS → 代理中间人证书问题；连接被拒绝 → 代理未启动/端口错/防火墙；HTTP 401/403 → Key 无效或无权限；HTTP 404 → modelId 与 chatPath 路径错（多为 /v1 重复或缺失）；HTTP 429 → 限流或余额不足。排障思路直接内置进界面，不用再去猜。

### 🔀 四、突破「代理改写 Content-Type」造成的假失败
旧判定 `val isSSE = "text/event-stream" in ct` 只信响应头。但代理/中转经常把 Content-Type 改写成 `text/plain` 或干脆不返回 → 流式响应被当成非流式解析 → `choices[0].message` 不存在 → 判「无 content」→ **整轮失败（假失败）**。

新增 `peekLooksLikeSSE(source)`：用 `source.request(512)` 预读 + `source.buffer.clone()` **只窥探不消费**，判断前 512 字节是否出现行首 `data:`（SSE 的唯一硬特征）。最终判定 `"text/event-stream" in ct || peekLooksLikeSSE(peekSource)`，比单看 Content-Type 可靠得多。

### 🗂 五、模型组：多选批量添加 / 单个删除 / 启用开关 / 组内测速
**用户原话**：「点击编辑 还可以 多选啊 添加 或删掉单个模型 你看看有的就不用加了 没有的加一下」

**发现真缺陷**：编辑对话框里只列「已选成员」，旁边写着「请在下方列表勾选」——但对话框是**模态**的，下面那份模型列表被它挡住了，**根本点不到**。等于「只能删、不能加」，改成员只能删组重建。

**修复**：对话框内自带**全量模型勾选清单**
- 勾上即入组、取消即出组（**单删就是这个动作**）
- 支持**多选批量添加**，已选成员自动排到最前
- 顶部搜索框（别名 / 模型名 / 模型ID / 路由键都能搜）
- 「全选」只对**当前搜索结果**生效，不会误伤被筛掉的模型；「清空」一键清空
- 模型名 + 副标题（有别名时显示真实 modelId），勾选的加粗

**同时补齐三处缺失能力**（数据模型早就有 `enabled` 字段，但**一直没有 UI 入口**）：
1. **启用/禁用开关**（Switch）—— 此前想停用某个组只能删掉，删掉后客户端配置就 404。现在可随时停用并保留配置。
2. **⚡ 测这一组** —— 只测该组成员，不惊动全站几百个模型，测完即可判断「这个组现在能不能用」。
3. **🧹 清失效(N)** —— 模型被真删后残留的孤儿 routeKey 一键清除，不再让「5 个模型 · 2 个已失效」一直挂着。

### ✅ 验证结果
| 项 | 结果 |
|---|---|
| `compileFormalDebugKotlin` | BUILD SUCCESSFUL（零 error） |
| `clean + assembleFormalRelease + assembleCsRelease` | BUILD SUCCESSFUL |
| 双轨签名（apksigner 34.0.0） | 正式版 / 测试版均 verified |
| 版本号 | 正式 vC=240 / 3.18.51，测试 vC=240 / 3.18.51-1 |

---
## 🔄 v3.18.50（正式发布）
> 主题：**模型组改为可展开列表（编辑/删除）+ 测速引擎按线上标准重做 + 组路由三处缺陷修复**
### 🗂 一、模型组 UI 重构：平铺 Chip → 可展开列表行
**用户原话**：「那个多选建组 我觉得不够好，为啥呢，没有编辑 没有单独删除 能不能做成列表那种 点击展开 有哪些模型，然后 后面有删除和编辑按钮」
**旧版问题**：`FilterChip` 平铺，只显示组名，看不到组里有哪些模型；点 Chip 直接删除**无二次确认**；没有编辑入口，改成员只能删组重建。
**新形态**（新增 `ModelGroupRow` 组件）：每个组一行，左侧状态点（灰=已禁用 / 绿=有可用成员 / 红=全部失效），中间组名 + `N 个模型 · M 个已失效` 副标题，右侧常驻 **编辑** 与 **删除** 按钮，最右侧展开箭头。点击行任意位置展开，逐条列出组内模型及其**实时测速状态**（在线/离线/待测 + TTFT 延迟），模型已被删除的成员标注「模型已删除」。
**编辑态**：复用建组对话框，标题变「编辑模型组」，组名输入框锁定不可改（`readOnly`），理由写在 `supportingText`——改名会让已接入的客户端配置失效，要换名请删除重建。成员可增可减，每行右侧「✕」就地移除。
**删除**：新增二次确认对话框，明确列出四条后果（含 N 个模型 / 只删组名不动模型 / 调用该组将返回 404 / 不可撤销），确认按钮用 Error 色。
### ⚡ 二、测速引擎按线上大模型测速标准重做
**用户原话**：「希望那个测速 你看看 线上 如何模型测速的 目前 我感觉 目前的测速 有点太垃圾了」
**旧实现四个硬伤**：①每个模型只打**一次**请求，单次噪声直接进排行榜 → 排名乱跳；②冷启动（TCP/TLS 握手 + 上游加载模型）算进 TTFT → 系统性高估延迟；③token 数靠字符数瞎估 → TPS 不准；④没有稳定性维度，平均 300ms 但偶尔 3s 的模型被误判为优秀。
**新实现**：
- **warmup 预热轮**：先发一次极短请求丢弃，把冷启动开销排除在采样之外；
- **多轮采样 + P50 中位数**：默认 3 轮，TTFT 取中位数（分布长尾重，均值会被单次异常拉爆）；
- **真实 token**：读上游 `usage.completion_tokens`，读不到才本地估算，并标记来源 `usage`/`estimate`；
- **TPS 加权正确**：用「总 token / 总 decode 秒」而不是「各轮 TPS 求平均」（各轮 token 数不同，算术平均会让短轮权重过高）；
- **抖动 jitter**：TTFT 多轮极差，单独记录并作为评分惩罚项；
- **综合评分 score**：`ttft + (1000/tps*1000)*0.008 + jitter*0.5`，排行榜统一按它排序（例：ttft=300/tps=50 → 460；ttft=800/tps=80 → 900）。
**健壮性增强**（自动降级，避免整轮必挂）：
- 部分 OpenAI 兼容上游（one-api/new-api 老版、自建代理）不认 `stream_options`，收到即 400。现用 warmup 兼作能力探测，失败后自动去掉该字段重试并全局降级，不再让整个模型测不出分。
- warmup 的 `max_tokens` 从 1 提到 8：`max_tokens=1` 时很多模型只吐特殊/空 token，会被误判为「不支持 stream_options」。
- 修复 Android `org.json` 的 `optString(name, null)` 陷阱：`JSONObject.NULL.toString()=="null"`，`content` 为 JSON null 时会返回 4 字符字符串 `"null"`，污染内容并虚增 token。改用 `isNull()` 先判定。
- 修复流式 token 虚高：原实现逐包 `estimateTokens` 再累加，而该函数内部 `coerceAtLeast(1)`，短 delta 包会被抬到 ≥1 token，包多则虚高数倍。改为先拼完整文本、最后统一估算一次。
### 🔗 三、组路由链路核查与三处缺陷修复
**核查结论（四条链路原本就通）**：`/v1/models` 暴露组（`owned_by="group"`）✅、`resolve()` 按「精确路由键 > alias > 组名 > 裸 modelId」解析 ✅、`chatAttempts()` 命中组名时**范围锁死组内不外溢** ✅、调用处正确传入 `requestedName` ✅。
**修复的缺陷**：
1. **组内成员全部失效时组会静默消失**：原 `if (visible <= 0) continue` 让组从 `/v1/models` 凭空消失，用户以为组丢了、排查时连组名都找不到。现改为**始终暴露**，新增 `available` / `available_count` 结构化字段，`display_name` 追加「（无可用成员）」，`member_count` 保留原语义（含失效）以兼容旧客户端。
2. **`pruneToValidKeys` 是死代码**（全项目 0 处调用）：组数据会永久脏化，残留幽灵成员。现接入「删除模型」与「删除服务商连带删模型」两条**真删除**路径。
3. **剪枝口径陷阱**：不能拿「已启用模型表」剪枝——用户临时禁用模型或停用服务商就会**永久丢失组成员**（不可逆数据丢失）。改为按**全量模型表**（`getAllModelsOnce`）剪枝，只认模型行是否还在；剪到 0 成员的组保留不删，由 UI 标红与 `available=false` 提示。
### 🧹 四、排行榜双写竞态修复
**问题**：`PipelineSpeedRunner.publishRanking`（引擎 IO 协程）与 `GatewayViewModel.publishRankingOrder`（ViewModel 协程）两处都写 `GatewayScheduler.pipelineSortedModelKeys`，谁后写谁生效，表现为「排名偶尔跳回旧顺序」。
**修法**：新增顶层 `@Synchronized publishRankingToScheduler()` 作为**全项目唯一排序 + 写入点**，统一桶排序（成功→新增→失败→其它；桶内按 `score` 升序，无效退 `latencyMs`，再退 `Double.MAX_VALUE`），两个调用方全部改为委托。
### ✅ 验证结果
| 项 | 结果 |
|---|---|
| `:app:compileFormalDebugKotlin` | **BUILD SUCCESSFUL / EXIT=0**（零 error，零 warning） |
| 版本号 | 正式 `com.qtwl.gateway` vC=239 / 3.18.50；测试 `com.qtwl.gateway.cs` vC=239 / **3.18.50-1** |
---
## 🔄 v3.18.49（正式发布）
> 主题：**修两处 UI 遮挡：关于页底部按钮被胶囊挡住 + 服务商对话框内容滚动**

### 🎛 一、关于页代理设置按钮被底部胶囊遮挡
**根因**：`DataManagementScreen.kt` 内嵌 `AboutScreen`，两者各自创建 `Scaffold`，内层 Scaffold 吃掉了外层预留的 `padding(bottom=96.dp)`，内容滚到底时代理按钮、开关正好压在悬浮玻璃胶囊底下。

**修法**：`AboutScreen` 的滚动 Column 补上 `padding(bottom = 96.dp)`，与外层 `DataManagementScreen`、其他二级页面（`InstancesScreen` / `StatsScreen` / `LocalModelScreen` / `SettingsScreen`）保持一致。

### 📜 二、添加/编辑服务商对话框内容过长、确认按钮被顶没
**现象**：对话框字段含名称、类型、URL、端口、路径、API Key、自定义 ID、system 角色开关共 8 项，小屏（如 vivo V2171A）上 Confirm/Cancel 被推出可视区。

**修法**：`AddProviderDialog` 与 `EditProviderDialog` 的正文 Column 统一加 `modifier = Modifier.verticalScroll(rememberScrollState())`，内容可上下滑动，按钮始终可达。

### ✅ 验证结果
| 项 | 结果 |
|---|---|
| `:app:compileFormalDebugKotlin` | **BUILD SUCCESSFUL / EXIT=0**（仅 warning） |
| `:app:assembleFormalRelease` + `:app:assembleCsRelease` | **BUILD SUCCESSFUL in 2m 30s / EXIT=0** |
| APK 条目数 | 501（formal 50214007 B / cs 50214015 B） |
| 关键文件 | `AndroidManifest.xml` + `resources.arsc` = 2 |
| 签名 | `apksigner verify` 正式版与测试版均通过；证书 SHA-256 `c3f6f55c01b0b84141ffd454b87bc5e3211aa945db3a58cf016d62bcb976e43f` |
| 版本号 | 正式 `com.qtwl.gateway` vC=238 / 3.18.49；测试 `com.qtwl.gateway.cs` vC=238 / **3.18.49-1** |
| 落盘 | `/sdcard/Download/QiTongGateway/QiTongGateway-v3.18.49.apk` + `-cs.apk` |

---
> 主题：**10 条清单集中修复：网页管理爆闪终极方案 + 多 key 并发组网 + 模型组路由**

### 🎯 一、网页管理爆闪（第 4 代方案 / 结构性根治）
前三代全部误判，逐层排除后定论：
| 版本 | 判断 | 结果 |
|---|---|---|
| v3.18.42 | Compose 树重建 | ❌ 仍闪 |
| v3.18.43/44 | 尺寸抖动 | ❌ 仍闪 |
| v3.18.45 | 宿主 `layerBackdrop` 毛玻璃逐帧采样 | ❌ 用户实测仍爆闪 |
| **v3.18.48** | **`android.app.Dialog` 本身** | ✅ 结构性根治 |

根因：`Dialog` 是 **floating window**，配 `FLAG_LAYOUT_NO_LIMITS` + `setLayout(MATCH_PARENT, MATCH_PARENT)` 后窗口尺寸由系统反复协商，进度条 2dp 槽位 VISIBLE↔INVISIBLE、软键盘弹出、滚动条出现——任何一次内容变化都会触发**窗口级**重测量/重定位/重绘 → 爆闪。这是 Dialog 固有特性，改布局只能减轻不能消除。

修法：
- 新建 `ui/screens/RemoteWebActivity.kt`（`ComponentActivity` + 原生 `LinearLayout`：56dp 顶栏 / 恒 2dp `ProgressBar` 只切 visibility / `FrameLayout` + `WebView`）
- **明确移除 `FLAG_LAYOUT_NO_LIMITS`**（注释里写明它是 Dialog 版爆闪的帮凶）
- `window` 只设深色背景 + `SOFT_INPUT_ADJUST_RESIZE`
- `onBackPressedDispatcher` 回调：`canGoBack() ? goBack() : finish()`
- `AndroidManifest.xml` 注册：`exported=false` / `launchMode=singleTop` / `configChanges=orientation|screenSize|screenLayout|keyboardHidden|uiMode|smallestScreenSize`（转屏不重建，不重新加载页面）
- `RemoteWebAdminScreen.kt` 退化为 **57 行纯启动器**：`LaunchedEffect(site.id)` 内 `startActivity(...)` 后立刻 `currentOnBack()`，让上层把 `webSite` 置 null，组合立即退出，**杜绝两层叠加**

判据：Activity 窗口是全屏非浮动窗口，尺寸由 WindowManager 一次性给定，内容变化不触发窗口重测量，且与 Compose 渲染管线完全解耦 —— 结构上不可能再爆闪。

### ⚡ 二、多 key 并发不再串行（需求 8 真因）
用户反馈：「多 key 调用时，不妨碍大模型正常新提交，不是接着上一个在工作」。

真因不在密钥轮转（`KeyPoolManager` 轮转 + 冷却 429→60s/401,403→600s/402→300s/5xx→30s/网络→15s，并发安全），也不在限流器（`ProviderRateLimiter` 60s 滑动窗口 RPM + inflight 计数 + 25s 排队上限），而在 **`UpstreamClient` 的 OkHttpClient 从未调用 `.dispatcher(...)`**，因此吃 OkHttp 默认 `maxRequestsPerHost = 5`；`ConnectionPool(5, 30s)` 也只有 5 条连接。网关所有上游请求多打在同一 host，**第 6 个并发请求必然排队等前面跑完** —— 这就是用户说的"接着上一个在工作"。

修法：新增常量 `MAX_REQUESTS=128` / `MAX_REQUESTS_PER_HOST=64` / `CONNECTION_POOL=64`，新增 `tuneDispatcher(builder)` 构造 `okhttp3.Dispatcher` 设置两项上限后 `builder.dispatcher(...)`；`createClient()`（走代理）与 `createDirectClient()`（直连）**两个客户端都改**，否则模型级 `useProxy=false` 时仍会被 5 并发卡住。上限不设 `Int.MAX_VALUE`，避免 429 风暴时内存暴涨。

### 🗂 三、模型组（组路由，需求 9）
用户需求：「组多选可以，通过比如自定义 ai001 调用他时只跑对应他的模型」。

- 新增 `data/model/ModelGroup.kt`：`@Serializable data class ModelGroup(name, routeKeys, enabled)` + `object ModelGroupStore`（SharedPreferences `"model_groups"/"groups_json"` + `@Volatile cache` + `synchronized` 双检）；API：`all()` / `enabledGroups()` / `find()`(大小写不敏感) / `nameTaken()` / `replaceAll()`(去空名、`distinct routeKeys`、`distinctBy{name.lowercase()}`) / `upsert()` / `remove()` / `pruneToValidKeys()` / `invalidate()`
- **刻意不建 Room 表**（理由写在文件头）：升 version 10→11 手写 Migration 一旦失败，`fallbackToDestructiveMigration()` 会清库，代价远高于收益；组数据只有几十条，全量读内存即可
- 解析优先级（`GatewayModels.resolve()`）：①精确路由键 `p<pid>-<mid>` ②`customAlias` ③**组名** ④裸 `modelId`。组名排在裸 id 之前 —— 组是用户显式命名的意图，否则裸 id 撞车会让组被悄悄旁路
- `chatAttempts(...)` 新增末位参数 `requestedName: String? = null`；命中组名且非 `forcedKeys` 时，按 `rankedKeys` 索引对组内成员排序、`lastGoodKey` 优先；**组内无可用模型则 `return emptyList()`，绝不外溢到全局故障转移池**（这是「只跑对应他的模型」的硬保证）
- `/v1/models` 追加组条目：`owned_by="group"` / `provider_id=0` / `display_name="组 · {name}"` / `member_count`；成员须在当前 key 白名单内且 `visible > 0`
- UI：模型页新增「＋ 多选建组」，`Checkbox` 多选卡片 → 命名 → 校验（空名 / `nameTaken` / 与 `models` 的 alias·modelId·routeKey 冲突）→ `supportingText` 动态提示「调用时 `model="ai001"` 只在该组的 N 个模型里跑」；已有组以 `FilterChip` 展示，点击即删除

### 🏷 四、服务商卡片标题改用自定义ID（需求 5）
此前 `ProviderCard` 标题写死 `"P${provider.id}·${name}"`，用户填的自定义 ID **根本没被使用**（`GatewayForegroundService.getProviderCustomId()` 只在别处调用）。

- 新增 `providerDisplayTitle(provider)`：取 customId，空则回退数据库 id，统一补 `P` 前缀（已含 P 不重复）
- 左侧由 `Row` 改 `Column(weight 1f)`：标题 `maxLines=1` + `Ellipsis`，状态标签移到标题下方（间距 2dp），6 个操作按钮（▲▼ 30dp、🔴/🟢/Sync/Edit/Delete 36dp）不再把标题挤到百来 dp
- 添加/编辑对话框 customId 输入框 label 由超长 `"自定义ID（pID显示用，留空=用数据库ID）"` 缩短为 `"自定义ID"`，长说明移入 `supportingText`

### 🔌 五、代理设置入口恢复可见（需求 6）
`DataManagementScreen.kt` 原入口是 40dp 高、内容仅 `"🔌"` 的半透明 Surface，**需 3 秒内连点 3 次**才 `showProxyConfig()` —— 功能没删，但隐蔽到没人找得到。

改为标准 `OutlinedButton(fillMaxWidth)` + `Icon(Icons.Default.Settings)` + `Text("代理设置"/"Proxy settings")`，并附注释留档。同时删除不再引用的 `clickCount` / `lastClickTime`。

### 🐛 六、`StatusMark.strip()` 补 NEW 前缀剥离
此前 `[NEW]` 标记会原样显示在 UI 上，现增加 `status.startsWith(NEW) -> status.removePrefix(NEW).trim()` 分支。

### ✅ 验证结果
| 项 | 结果 |
|---|---|
| `:app:compileFormalDebugKotlin` | **BUILD SUCCESSFUL / EXIT=0**（仅 warning） |
| `:app:assembleFormalRelease` + `:app:assembleCsRelease` | **BUILD SUCCESSFUL in 4m 9s / EXIT=0** |
| APK 条目数 | 501（formal 50212183 B / cs 50212191 B） |
| 关键文件 | `AndroidManifest.xml` + `resources.arsc` = 2 |
| 签名 | `apksigner verify` 正式版与测试版均 **CS_RC=0**；证书 SHA-256 `c3f6f55c01b0b84141ffd454b87bc5e3211aa945db3a58cf016d62bcb976e43f`（与 qitong.jks 一致） |
| 版本号 | 正式 `com.qtwl.gateway` vC=237 / 3.18.48；测试 `com.qtwl.gateway.cs` vC=237 / **3.18.48-1** |
| 落盘 | `/sdcard/Download/QiTongGateway/QiTongGateway-v3.18.48.apk` + `-cs.apk` |

---
> 主题：**合入上游 6 个提交（模型路由/流式中继/Android 7 兼容/JVM 测试）+ 升版本发布**

### 🔀 一、拉取合并上游更新
从远端 `main` 拉取并**快进合并**（本地 0 领先、上游 6 个提交，无冲突）：

| 提交 | 内容 |
|---|---|
| `cb73901` | **Android 7 兼容**：进程检查、超时处理、后台日志都改为兼容 API 24/25 的写法（新增 `utils/ProcessCompat.kt`） |
| `e505879` | **模型路由一致性**：公开模型名解析 + 路由规则、代理设置、服务商限制统一生效（新增 `gateway/GatewayModels.kt`、`gateway/UpstreamPayload.kt`） |
| `7a2e57d` | **流式响应优化**：聊天事件增量推送，续写完成后才发 `DONE`（避免客户端提前断流） |
| `c662d8a` | 新增 JVM 测试：用回环服务商真实跑通网关路由 |
| `8491d7a` | 在 Kotlin 版本目录中声明 JVM 测试依赖 |
| `4adcd66` | 上述内容的 PR #4 合并提交 |

**合并前做了三重保护：**
1. 先 `git ls-remote` 确认三个远端真实 HEAD，发现 GitHub 已是 `4adcd66`（比本地新 6 个提交）
2. 确认 `4adcd66` **包含**我们 v3.18.46 的全部新文件（`SecurityActivity.kt` / `shortcuts.xml` / `RemoteWebAdminScreen.kt` / `RemoteStatusSync.kt` 都在），不是被回退
3. 合并前打了 **99MB 完整工作区快照**，并确认「本地 0 领先 → 可快进」，零冲突风险

> 拉取方式：因本地直连 GitHub 仍报 `GnuTLS recv error (-110)`，
> 改用香港服务器 `git clone` → `git bundle create --all` → scp 回本地 → `git fetch <bundle>` → `git merge --ff-only`。
> bundle 100029478 字节、md5 `a4cd14ef…` 两端核对一致。

### 🛡 二、构建验证
- `compileFormalDebugKotlin` 通过 + 双轨 `clean assembleRelease` 通过（3m26s）
- 构建过程中 NDK `llvm-objcopy: unknown argument '-o'` 是并行任务的告警噪音，**不影响产物**
- APK：**501 条目 / 16 个 native 库 / manifest+arsc=2**，与 v3.18.46 结构完全一致，无缺失
- 50188375 / 50188387 字节，双轨同 qitong 证书（SHA-256 `c3f6f55c…`）
- 正式版 `3.18.47`（vC=236）/ 测试版 `3.18.47-33`
---

## 🔄 v3.18.46（正式发布）
> 主题：**修复远程同步全线不可用（FTP/SFTP/WebDAV）+ 长按图标进入安全维护页**

### 🐞 一、远程同步「全不能用」——修掉 FTP 的 3 个致命协议 bug

| # | 旧代码的错误 | 造成的后果 |
|---|---|---|
| ① | `open()` 里已经发了一次 `PASV`，`dataSocket()` 里**又发了一次** | 第一次的数据连接被丢弃，服务端认为还有未完成的数据事务，后续所有命令**全部错位** |
| ② | `cmd()` 的多行解析写成了 `if (l.length >= 4 && l[3] == ' ') break` | 对单行响应（如 `220 Welcome`，第 4 个字符是 `W`）**永远不 break**，于是它会把**下一条命令的响应**也读进来 —— 整个协议流从此彻底乱套 |
| ③ | `writeFile()` 先建数据连接再发 `STOR`，且用 `cmd()` 等 `150` | `150` 已被 ② 吞掉 → 卡死 / 误判失败 |

**重写方案（严格按 RFC 959）：**
- `open()` **只登录**，绝不预发 `PASV`
- `readReply()` 严格解析多行响应：第一行第 4 字符是 `-` 才继续读，直到出现「同码 + 空格」
- 每次数据传输**现开**数据连接：`PASV` 拿地址 → 连 socket → 再发 `STOR`/`RETR` → 写/读 → 关流 → 等 `226`
- `PASV` 返回内网 IP 时**自动回落到控制连接的对端地址**（云主机/NAT 必备兜底）
- 控制流改用 `ISO_8859_1`（FTP 协议标准编码），并开 `tcpNoDelay`

**另外两个协议也修了误判：**
- **SFTP**：`test()` 原来在 `basePath` 不存在时直接报「远端路径不可用」，现在改为**逐级创建**后再判定，不再把「目录没建」误判成「连不上」
- **WebDAV**：`test()` 原来用 `GET` 探目录，多数服务端对目录 `GET` 返回 `405` → 被误判失败。改用标准的 `PROPFIND Depth:0`，并把 `405` 视为「目录存在」放行

### 🛡 二、长按 APP 图标 → 安全维护页（新功能）
长按桌面图标，新增三个快捷方式：

| 快捷方式 | 作用 |
|---|---|
| **安全维护** | 独立的应急页面（见下） |
| **数据同步** | 直接打开「多设备同步」页 |
| **退出网关** | 一键停止网关服务 |

**安全维护页**是一个**完全独立于主界面的纯原生 Activity**（不碰 Compose、不碰 WebView），
所以就算主界面出问题（闪屏、崩溃循环）也能进来救数据：

- 💾 **一键备份**：明文 / 加密两档，存到 `下载/Operit/backup/qtkfbf/`
- 📂 **备份历史**：列出最近 10 个备份（时间 / 大小 / 是否加密），可删除、可定位
- 📋 **日志**：
  - **导出日志包** → 一次打包「应用信息 + 崩溃日志 + 本应用 logcat 最近 500 行」到 `下载/QiTongGateway/logs/`
  - **查看崩溃日志**（有崩溃时顶部会红条提示）
  - 清除崩溃日志 / 打开下载目录
- 🔄 **远程同步快捷**：直接「上传」「拉取」，还有**测试全部通道连通性**（一条条列出 ✅/❌ 和原因）
- ℹ️ **设备信息**：设备名/ID、Android 版本、应用版本、备份目录路径

> 设计取舍：安全页刻意做成独立 Activity + 原生 View，因为它是**应急通道**，
> 绝不能依赖主界面的渲染链路（v3.18.42~45 那几轮闪屏的教训）。

### 🛡 质量保障
- `compileFormalDebugKotlin` 通过 + 双轨 `clean assembleRelease` 通过（4m38s）
- APK：**501 条目**（新增 `res/xml/shortcuts.xml`）、`AndroidManifest.xml`+`resources.arsc` = 2
- 50210451 / 50210463 字节，双轨同 qitong 证书（SHA-256 `c3f6f55c…`）
- 正式版 `3.18.46`（vC=235）/ 测试版 `3.18.46-32`
---

## 🔄 v3.18.45（正式发布）
> 主题：**彻底修「打开管理后一直闪屏」——真凶是 WebView 被埋在 Compose 的毛玻璃子树里，前两版都在治症状**

### 🎯 真根因（第四版才挖到位）
`MainScreen.kt` 的真实层级：
```
Box(Modifier.layerBackdrop(glassBackdrop))     ← 逐帧采样下层像素做毛玻璃
  AnimatedContent(滑入/淡入转场)                ← 动画容器
    RemoteSitesScreen(列表)                     ← 自身多个 state 会重组
      RemoteWebAdminScreen(WebView)             ← ★ WebView 被埋在这里
  Box { LiquidGlassBottomNav }                  ← 悬浮玻璃胶囊，动效不停
```
- WebView 是原生 View（Surface/Texture 合成）。外层 `layerBackdrop` 为了模糊正确要**不断重新采样下层内容** → 把 WebView 拖进每帧重绘（页面静止时也在画）
- 兄弟节点（列表 / 玻璃胶囊）任何重组都会让 Compose 重新定位/测量 WebView
- 两者叠加 = **画面持续抖动**，就是用户看到的「一直闪」

**这也解释了为什么 v3.18.43/v3.18.44 改注入、改进度条完全无效 —— 那些不是根因。**

### ✅ 修法：让 WebView 彻底离开 Compose 渲染管线
1. **整页搬进纯原生 `android.app.Dialog`**（独立 Window + 独立 View 层级）
   - 顶栏、进度条、WebView 全部用原生 `LinearLayout`/`TextView`/`ProgressBar` 手搭
   - Compose 侧只保留一个 `DisposableEffect`，负责「建窗口 / 关窗口」，不渲染任何页面内容
2. **双保险**：Dialog 显示时把 Activity 内容根 View 置 `INVISIBLE`
   - Window 叠加只保证画面盖住，**不保证底层停止绘制**；置 INVISIBLE 直接跳过底层 draw pass
   - 退出时恢复原 visibility，Compose 状态完全不受影响
3. 进度条回归原生 `ProgressBar`，固定 2dp 高度槽位（高度永不变化）
4. WebView 给不透明背景 `#0B0D12`，避免透出底层
5. 关闭时 `stopLoading → about:blank → removeAllViews → destroy` 完整释放

### 🐞 顺带修的隐患
- 上一版 `webViewRef` 用的是**顶层全局变量**，多站点切换会拿到旧 WebView 引用 → 改为**闭包直接持有**，杜绝串台
- token 校验改成真值判断（`t && t!=='null' && t!=='undefined'`）—— 字符串 `"null"` 在 JS 里是 truthy，会「跳过登录 → API 401 → 再跳 /login」形成回环

### 🛡 质量保障
- `compileFormalDebugKotlin` 通过 + 双轨 `clean assembleRelease` 通过（3m32s）
- APK：500 条目、`AndroidManifest.xml`+`resources.arsc` = 2、50191288 / 50191300 字节
- 双轨同 qitong 证书（SHA-256 `c3f6f55c…`）
- 正式版 `3.18.45`（vC=234）/ 测试版 `3.18.45-31`
---

## 🔄 v3.18.44（正式发布）
> 主题：**彻底修「打开管理后浏览器区域一直闪」**（v3.18.43 的进度条高度抖动是元凶）

### 🎯 真根因（v3.18.43 没抓准的那一层）
- 现象特征：**只有网页那块区域一直闪，顶部标题栏完全不闪**
- 根因：v3.18.43 把进度条放在 `Column` 里与 WebView **同列**，
  `Box(Modifier.height(if (progress in 1..99) 4.dp else 0.dp))`
  - WebView 加载会回调 `onProgressChanged` 上百次
  - **线上管理页本身有大量轮询**（`setInterval(tick,1000)` / `scanLoading 4000` / `_perfTimer` / `_sysT` 等），
    每个 XHR 都让 progress 在 **99 ↔ 100 之间反复横跳**
  - 每次跳变 → 进度条高度 4dp ↔ 0dp → **WebView 可用高度反复重新测量**
  - → 页面反复 relayout / repaint → **一直闪**

### ✅ 修法（三管齐下）
1. **进度条改成 overlay，恒定 3dp**
   WebView 铺满 `Box`，进度条用 `align(TopCenter)` 叠在上方，`height(3.dp)` 恒定不变 ——
   **完全不参与 WebView 的测量**，progress 怎么变都不会引起 WebView 尺寸变化
2. **WebView 抽成独立 skippable 子组件 `WebViewHost`**
   `onProgress` 用 `remember` 稳定化的 lambda 传入（不是每次重组新建对象），
   父组件 progress 变化时 WebViewHost 参数不变 → Compose 直接跳过重组
3. **进度 100 才让进度条消失**
   `onProgress` 允许写 0..100（原来限制 0..99 会导致进度卡在 99、进度条永不消失）

### 🛡 质量保障
- `compileFormalDebugKotlin` 通过 + 双轨 `clean assembleRelease` 通过（2m43s）
- APK：500 条目、`AndroidManifest.xml`+`resources.arsc` = 2、50194368 / 50194380 字节
- 双轨同 qitong 证书（SHA-256 `c3f6f55c…`）
- 正式版 `3.18.44`（vC=233）/ 测试版 `3.18.44-30`
---

## 🔄 v3.18.43（正式发布）
> 主题：**修「打开管理」爆闪** + 通知栏改成与 APP 自身网关通知同款样式

### 🐞 「打开管理」一直爆闪 —— 三个根因全部铲掉
上一版点开网页管理页后画面不停闪、完全没法用，这次从根上改掉：

| # | 真根因 | 修法 |
|---|---|---|
| ① | `AndroidView` 的 `factory` 里写了 `webView = this`（**Compose state**）→ 写 state 触发重组 → `AndroidView` 重新执行 factory → 反复重建 WebView → 爆闪 | WebView 引用改用**普通 holder 类**（`class WvHolder { var wv }` + `remember`）承载，`update = { }` 留空，**factory/update 内不写任何 state** |
| ② | `onPageFinished` 的兜底 `reload()` **没有次数上限**，只要有一次 token 判定不一致就无限 reload | `reload` 最多 1 次（`AtomicInteger.compareAndSet(0,1)`），另加 `injectedOnce` 二次保险 |
| ③ | `shouldInterceptRequest` 拦主文档的做法与真实页面导航**互相干扰** | **彻底删掉拦截**，改用 `loadDataWithBaseURL(本站 origin, 引导页)` —— 全流程只导航一次 |

- **附带修掉一个隐藏抖动**：进度条原先用 `if (progress in 1..99)` 条件插入，进度条一出现/消失就改变 `Column` 的 slot 结构，会让后面的 `AndroidView` 被当新节点重建。现改为**恒定占位 `Box` + 动态高度**（4dp / 0dp），slot 永不变。
- **新增资源释放**：`DisposableEffect` 在退出页面时 `stopLoading → about:blank → removeAllViews → destroy`，杜绝内存泄漏与再次进入重复加载。

### 🔔 通知栏改为「跟 APP 一样」的同步样式
- **小图标与本机网关通知完全统一**（`ic_menu_share`），不再是另一套
- **标题**：`🟢 线上网关 · 站点名 · 模型名`（离线用 ⚪ + 「离线」）
- **正文分节**（与本机通知同一套视觉语言）：
  ```
  端口18080 · 已运行 · v1.318.9 · 运行 3h
  📊 当前会话  在途 2 个请求
  📈 当前模型  glm-4.6
  🌐 地址  gw.example.com
  ──────────
  🟢 A站 · glm-4.6 · 在途2
  ⚪ B站 · 离线
  ```
- 多站点时用 `──────────` 分隔后逐行列出，每站带 🟢/⚪ 指示灯、当前模型、在途请求数
- **内容不变不重建**（`lastTitle`/`lastBody` 比对），避免通知栏自己闪
- 通知可展开大文本（BigTextStyle）+ 状态类别 + 锁屏可见（`VISIBILITY_PUBLIC`）

---

## 🔄 v3.18.42（正式发布）
> 主题：**远程站点升级为「网页管理」入口** — 一点直进线上后台、免登录、站点可展开、通知栏按站显示

### 🌐 「打开」按钮 → 直接进入线上网页管理（免登录）
- 站点卡片上的「打开」改成 **「打开管理」**，点击直接进入该站点的**原生网页后台**
  （就是线上 Docker 版那套完整管理界面，WebView 内打开，不用跳出 APP）
- **打开前自动注入该站的登录参数**：
  - 线上前端靠 `localStorage` 三个键识别身份：`qt_token`（token）、`qt_user`（用户名）、`qt_role`（角色）
  - 每台站点这三样都不同，所以按站点分别注入 —— `localStorage` 本身按 origin 隔离，多站点互不污染
- **注入方式（关键，避免闪烁）**：
  拦截首个主文档请求，返回一个几十字节的引导页：
  `localStorage.setItem('qt_token', …); location.replace('/')`
  → 浏览器先写好凭证再跳真实首页，用户看到的是**直接打开且已登录**，不会先闪一下登录框
- 双保险：真实页面加载完还会检查一次 token，若发现没有（引导页被拦截等异常），
  自动再注入一次并刷新，确保一定能免登录进去
- 顶部有进度条 + 刷新按钮；**返回键先回退网页历史，退到底才关闭**（不会一按就退出后台）

### 📋 站点列表改为可展开（原生数据面板独立）
- 每个已登录站点新增 **「展开 / 收起」** 按钮（带 ▼ ▲ 图标）
- 展开后是该站独立的原生面板：实时状态卡、概览、服务商开关、模型开关
- 收起时不占空间，多站点只显示摘要行

### 🔔 通知栏按站显示
- 通知栏状态支持**指定某个站点**：展开面板里新增「通知栏显示本站状态」开关
- 打开后该开关会自动顺带开启通知栏总开关，并立即刷新一次
- 关闭则回退为「显示全部已登录站点」，每站一行

### 🐞 顺带修复
- WebView 的 `shouldInterceptRequest` 在**后台线程**回调，原先若在里面写 Compose state 会崩 —— 改用 `AtomicBoolean`，彻底规避
- 「退出登录」协程补 `try/catch`，避免异常闪退

### 🛡 质量保障
- 4 次增量编译 + 双轨 `assembleRelease` 通过
- APK：500 条目、`AndroidManifest.xml`+`resources.arsc` = 2、各 50.2 MB
- 双轨同 qitong 证书（SHA-256 `c3f6f55c…`）

---
> 主题：**修 3 个真缺陷 + 补 2 项新能力** — 远程登录闪退 / 同步假成功 / 缺上传下载按钮 / 一键登录 / 线上状态进通知栏

### 🐞 致命修复 ①：远程 Docker 登录直接闪退
- **现象**：在「远程站点」里点登录，输完账号密码点确定，APP 直接闪退
- **根因**：`RemoteSite` 是 `@Serializable`，但类型上**漏了 `@Serializable` 注解**。
  登录成功那一步要 `upsertSite()` → `json.encodeToString(list)`，
  运行时抛 `SerializationException`，而这个异常在协程里没被捕获 → 进程崩溃
- **修复**：
  - 补 `@Serializable` 注解
  - `saveSites()` 外面套 `runCatching`，序列化失败最多丢一次保存，绝不崩
  - 登录对话框 `doLogin()` 整段包 `try/catch(Throwable)/finally`，任何异常都只显示成红字提示
  - 顺带护住「一键登录」「上传」「拉取」「同步」四处协程，全部 `try/finally`，`busy` 一定复位

### 🐞 致命修复 ②：远程同步「显示提交成功，远程目录里什么都没有」
- **现象**：点同步提示成功，去 FTP/WebDAV 目录看，`sync/` 一直是空的
- **根因**：`syncNow()` 把 `fs.ensureDir()` / `fs.writeFile()` 的**返回值全丢掉了**。
  建目录失败、写文件失败都照样往下走，最后无条件 `SyncResult(ok = true)` → 假成功
- **修复**：拆成 `pushOnly()` / `pullOnly()` 两步，每一步都严格检查：
  - 建 `sync/`、`sync/state/`、`sync/events/`、`sync/meta/` 任一失败 → 报「无法创建远端目录 /xxx（请检查路径权限）」
  - 写快照失败 → 报「快照上传失败（N 字节）」
  - 写 `device.txt` 失败 → 明确说明「快照已上传，但台账写入失败」
  - 结果消息带**真实字节数**，一眼能看出到底传没传

### 🐞 致命修复 ③：远程开关契约全错（服务商/模型开关点了没反应）
- **根因**：抄了不存在的接口
  - 服务商：原来 POST `/api/providers/{id}/toggle` —— 线上**没有这个端点**，
    真实做法是 POST `/api/providers` 提交完整字段（只改 `isEnabled`）
  - 模型：原来 POST `/api/models/toggle` 传 `providerId + modelId` —— 线上只认 **`id`（模型数字 id）**
  - 同步模型：原来 `/api/models/sync/{providerId}` —— 真实是 `/api/providers/{id}/sync`
- **修复**：三个接口按线上真实契约重写，服务商开关会带全部原字段（避免把 name/baseUrl 写空）

### ✨ 新能力 ①：一键登录
- 站点卡片上直接点「一键登录」，用已存的账号密码立即登录，不再进对话框
- 需要 2FA 时会提示「请点编辑输入验证码」，不会静默失败
- 没存账号密码时自动退化为打开编辑框

### ✨ 新能力 ②：线上状态同步到通知栏
- 远程站点页新增「🔔 线上状态通知」开关（默认关闭）
- 开启后每 60 秒拉一次已登录站点的 `GET /api/status`，
  把 **在线/离线 · 版本 · 网关是否运行 · 当前模型 · 在途请求数 · 运行时长** 挂到通知栏独立通知
- **模型切换了下一轮就能看到新模型名** —— 等于「模型切换直接同步过来」
- 独立通知 ID（2002）+ 独立渠道，不干扰网关自身的前台通知
- 远程面板顶部也新增实时状态卡（在线绿灯/离线红卡），一眼看出版本与当前模型

### 📤 新能力 ③：上传 / 拉取独立按钮
- 同步页新增「📤 上传」「📥 拉取」两个按钮，可单独点：
  - **上传** = 只把本机数据写到远端
  - **拉取** = 只把远端他机数据读进本机（并处理删除审批）
- 「立即同步」保持原样（= 上传 + 拉取）

### 🛡 质量保障
- 5 次增量编译 + 双轨 `assembleRelease` 通过
- APK 完整性：500 条目、`AndroidManifest.xml`+`resources.arsc` = 2、各 50.2 MB
- 双轨同 qitong 证书（SHA-256 `c3f6f55c…`）
- 全部远端/同步协程加 `try/catch(Throwable)/finally`，杜绝闪退；`busy` 状态一定复位

---
> 主题：**四项大功能一次交付** — 测速间隔下拉选 / 对齐线上稳定性内核 / 多设备远程同步 / 远程登录操控

### ⏱ 首页测速间隔：滑块拖动 → 点击下拉选时间（需求①）
- 原来的 iOS 风格滑块（5~240 分钟连续拖动）不好精确选中，且容易误触
- 改为**点击弹下拉**，预设 11 档：5 / 10 / 15 / 20 / 30 / 45 / 60 / 90 / 120 / 180 / 240 分钟
- 当前档位打勾高亮；≥60 分钟自动显示「X 小时」
- 测速运行中切换间隔会自动停→启动一轮，新间隔立即生效

### 🔧 对齐线上 Docker 版稳定性内核（需求②，7 项全落地）
1. **模型对外 ID 规则**：有自定义别名 → 对外就用别名（不加前缀）；无别名 → `p<服务商ID>-<模型名>`
   - 同时保留 `raw_model_id` / `provider_id` 字段，方便客户端识别真实模型
   - **修掉别名模型重复输出两条**的老问题（去重）
2. **向后兼容反查**：老客户端传原始模型名照样能用
   - 三路匹配：`p` 前缀解析 → 自定义别名精确匹配 → 原始模型名
   - 命中后**自动把请求体里的 model 还原成上游真实模型名**再转发，否则上游不认 `p3-gpt-4o`
3. **多密钥轮转（KeyPool）**：服务商的 API Key 支持写多把（英文逗号 / 换行 / 分号分隔）
   - 轮转分配，保证每把均匀用到
   - 失败分级冷却：`429`→60 秒（等配额窗口）、`401/403`→10 分钟（需人工换 key）、
     `402`→5 分钟（余额耗尽）、`5xx`→30 秒、网络/超时→15 秒
   - **同一请求内可换下一把 key 重试**，全部失败才判模型失败
   - 单 key 场景行为与旧版 100% 一致（零回归）
4. **上游自动重试**：同 key 指数退避（600ms → 1.2s → 2.4s，上限 4 秒）
   - `429` 最多等 2.5 秒再试一次；`5xx` 快速重试；`4xx` 立即换 key
5. **服务商级限流排队**：达到并发/RPM 上限不再直接报错，而是**排队等待**（默认最多 25 秒）
   - 总开关默认**关闭** → 完全不限、不排队（延续「聊天不断线」底线）
   - 并发名额用 CAS 抢占，多协程同时来也不会超限
6. **通道动态（只读观测）**：首页新增一行 —— 在途请求数 / 历史峰值 / 近 30 秒活跃模型数
   - 有在途请求时亮绿灯，能直观看出「网关在干活」
7. **supportsSystemRole 真生效**：此前的开关从来没被读取（假开关）
   - 关闭时把全部 `system` 消息文本**合并进第一条 user**；没有 user 就在最前插一条
   - 解析异常一律原样放行，绝不让兜底逻辑污染正常请求
   - 服务商编辑对话框补上这个开关（此前无处可设）

### 🔄 多设备远程同步（需求③，全新模块）
- **支持的协议**：WebDAV / SFTP / FTP，可加多条通道，各自独立开关
- **远端共用目录结构**（多台手机绑同一个目录即互通）：
  ```
  sync/
  ├── device.txt              ← 人类可读设备台账（随时可 cat 查看）
  ├── state/<设备ID>.json     ← 各设备自写自份的数据快照
  ├── events/                 ← 事件流
  └── meta/pending_deletes.json ← 待审批删除清单
  ```
- **可同步内容**：服务商（含多密钥）、模型列表与开关/别名、关键配置项
  - 接收侧可选细粒度：只收服务商 / 只收模型 / 只收配置
- **删除必须其他设备同意**（硬约束，绝不放宽）：
  - 发起删除 → 写入远端 `pending_deletes.json`，**本机不删**
  - 其他设备下一轮同步看到申请 → 在「同步」页点同意/拒绝
  - **全部设备同意**才真正落地删除；任一拒绝即永久保留
  - 只有一台设备时（远端无其他设备）才允许直接删
- **远端自动生成设备台账 `device.txt`**（人类可读 txt）：
  - 设备总数、每台设备名 / ID / 型号 / 在线离线 / 首次加入时间
  - 最近 50 条事件（谁上报了数据、谁完成同步）
  - 文件末尾附说明：删除需其他设备同意
- **自动实时同步**：可开启后台定时同步，间隔 5/10/15/30/60/120 分钟可选（下拉选，不拖动）
  - 可设「仅 Wi-Fi 下同步」省流量
  - 默认关闭；网关前台服务启动时若曾开启会自动拉起

### 🌐 远程登录渠道 · 操控线上 Docker 版（需求④，全新模块）
- 设置页新增「远程站点」，可添加**自己的 Docker 版地址**（自动补 `http://`、去尾斜杠）
- 登录走线上同一套 API：`POST /api/auth/login` → 拿 token；支持 **2FA 二次提交**
- 登录后可远程查看 / 操作：
  - 概览（服务商数、模型数、统计）
  - 服务商启用开关
  - 模型启用开关
  - 触发远端模型同步
- token 与站点列表存在本机配置，可多个站点并存、随时切换

### 🎨 界面补充
- 服务商编辑对话框：API Key 输入框改为多行，实时提示「已识别 N 把密钥，请求会自动轮转」
- 服务商编辑对话框：新增「上游支持 system 角色」开关
- 设置页新增两条入口：「多设备同步」、「远程站点」

### 🛡 质量与回归保障
- 全程 6 次增量编译验证，最后一次双轨 `assembleRelease` 通过
- APK 完整性校验通过：条目 500、`AndroidManifest.xml`+`resources.arsc` = 2、各 50.1 MB
- 双轨签名一致（qitong 证书 SHA-256 `c3f6f55c…`）
- **零数据库迁移**：多密钥用 `apiKey` 字段分隔符承载，Room `version=10` 不变，
  不会触发 `fallbackToDestructiveMigration` 清数据
- **默认全关**：限流总开关、自动同步都默认关闭 → 升级后行为与旧版一致，用户按需开启

---
### 🎨 图标恢复：131 处被抹掉的 emoji 全部找回
- **现象**：服务商启用灯、数据管理各分组标题（数据管理/自启管理/备份恢复/路由规则/大脑记忆/人格设定…）、
  模型排行榜状态、统计卡片（服务商/模型/API Key）、空状态插图等，全部变成空白
- **根因**：v3.18.20→v3.18.30 之间做「去 emoji 统一图标」时，
  把 `Text("🔴")` 这类直接替换成 `Text("")` 空串，而不是替换成 `Icon(AppIcons.get(...))`
  - 全项目遗留 16 处 `Text("")`
  - MainScreen 186→131、DataManagementScreen 281→82、StatsScreen 48→12
- **修复**：
  - 16 处 `Text("")` 逐一补回原 emoji（📋 🔌 🤖 ⚠️ 🔧 👁️ 🎯 🌐 …）
  - 其余 131 处用「v3.18.20 原文 → 去 emoji 归一化 → 比对当前行」的精确匹配算法找回，
    **只补 emoji、零文案改动**（同名多义/重复行自动跳过，避免误改）
  - 新增质量门规：以后去 emoji 必须同时换矢量 Icon，不允许留空串

### 📱 底部导航触碰错位修复（点「服务商」跳到「模型」）
- **根因**：落点判定用 `floor(idx + 0.5f)` 四舍五入。
  第 i 格占据 `[i, i+1)`，右半边 `[i+0.5, i+1)` 被四舍五入判给 i+1
  → 每个格子的右半区都跳到下一格，越靠右越明显
- **修复**：轻点（未拖动）用 `downIdx.toInt()` 取所属格；只有拖动才用四舍五入吸附
- **效果**：点任意格子的任意位置都精准命中，不再串页

### 📊 测速排行榜状态标记（与「模型」页视觉统一）
- 排行榜每行新增状态徽标：**在线**（绿）/ **离线**（红）/ **待测**（灰）
- 之前只有一个小图标没有文字，分不清「没测」还是「测挂了」

### 🔄 排行榜 ↔ 模型库 自动联动
- **问题**：首页开启/停用/删除模型后，测速排行还是旧数据，必须重启 APP 才更新
- **根因**：`_pipelineStatus` 只在 ViewModel `init` 时同步一次数据库，之后无监听
- **修复**：监听 Room `enabledModels` Flow（数据库级响应式），`update{}` 原子合并
  - 已删除模型 → 立即从排行消失
  - 新开启模型 → 立即以「⏳ 等待中」出现
  - 改了别名/显示名 → 排行名称即时跟随
  - **测速归测速**：只同步名单，绝不改动 status / latencyMs，已有测速结果不受影响

### 🔴 构建链致命修复：aarch64 上打出的 APK 装不上
- **现象**：`assembleFormalRelease` 报 BUILD SUCCESSFUL，
  但 APK 只有 48.9MB（正常 60MB），`unzip -l` 只有 142 项、没有 `AndroidManifest.xml`、
  没有 `resources.arsc`、没有 `res/`，装到设备直接「解析包错误」
- **根因**：AGP 9.0.0 在 linux-aarch64 上，`optimizeXxxResources`（aapt2 optimize）跑完
  只写 `output-metadata.json`，它声明的 `resources-*-optimize.ap_` 根本不产出。
  package 阶段读到空目录 → 资源全丢，且**不报任何错**
- **修复**：`gradle.properties` 加 `android.enableResourceOptimizations=false`，
  跳过该优化链路，`processResources` 的产物原样进 package
- **验证**：APK 从 142 项 → 500 项，`AndroidManifest.xml` + `resources.arsc` 齐全，47.7MB

---
## 🔄 v3.18.38（正式发布）

### 🔴 进程崩溃修复：ConcurrentModificationException（用户反馈「APP 好像有 bug」根因）
- **现象**：网关用着用着突然掉线/没网，进程被系统重启
- **实锤证据**：logcat 抓到 `11-27 19:36`（PID 25666）、`11-28 14:02`（PID 18738）两次
  `FATAL EXCEPTION: DefaultDispatcher-worker / java.util.ConcurrentModificationException`
  → `GatewayService.kt cleanupExpiredSessions`
- **根因**：会话缓存用 `mutableMapOf`（LinkedHashMap，fail-fast 迭代器）
  - 清理协程每 10 秒遍历 `sessionLastActive`，同时 Ktor 请求线程在 `updateSessionActivity` 里写入
  - 遍历中集合被改动 → 抛 CME → 协程未捕获 → 进程 FATAL
- **修复（架构级，非打补丁）**：
  - `sessionLastActive` / `sessionModelCache` / `sessionLatencyHistory` 全部换成 `ConcurrentHashMap`
  - `cleanupExpiredSessions` 改为 **快照遍历**（先 `entries.map` 复制，再遍历），彻底规避并发异常
  - `recordSessionLatency` 用 `computeIfAbsent` 原子建 list + `synchronized(list)` 保护 add/removeAt（value 本身仍可变）
  - `getAdaptiveTimeout` 读 list 前先 `synchronized(list) { toList() }` 快照，避免遍历时被改
  - `cleanupExpiredSessions` 整体 `runCatching` 兜底：即使将来再出现意外，也只记 debug log，绝不崩进程

### 🔧 同类并发隐患加固（GatewayScheduler）
- `recentlyUsedModelKeys`（mutableSetOf）的 `add` 与 `isEmpty()/in` 判定全部加 `synchronized`，读时先取 `toSet()` 快照
- `preheatTime` 补 `@Volatile`（原 `preheatedModels` 有、它没有，存在读到新列表配旧时间戳的可见性问题）

### 🟠 /health 版本号错乱修复
- **现象**：`GET /health` 返回 `version: 3.7.4`，实际 APP 版本 3.18.38，外部客户端据此判断版本会误判
- **根因**：`GatewayService.kt` 中硬编码字符串，从未随版本升级
- **修复**：新增 `appVersionName`（懒加载读 PackageManager 的 versionName，失败降级 "unknown" 不抛异常），`/health` 改为输出真实版本

### ✅ 双轨版本
- 正式版：`3.18.38`（包名 com.qtwl.gateway）
- 测试版：`3.18.38-24`（包名 com.qtwl.gateway.cs）
- versionCode=227，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）
- APK badging 校验：versionCode=227 / versionName 正确

---
## 🔄 v3.18.37（正式发布）

### 🔧 后台测速引擎重构（修复「打开 APP 才测速」根因）
- **根因**：测速循环挂在 GatewayViewModel.viewModelScope 上，ViewModel 生命周期 = APP 前台界面，界面不在协程即被取消 → 只有打开 APP 才测速
- **方案**：新增 `PipelineSpeedRunner` 独立后台测速引擎（自带协程作用域，挂常驻前台服务 GatewayForegroundService 管理）
  - 测速循环从 ViewModel 迁至引擎，UI 关闭后仍按配置间隔（5分钟~4小时）持续后台循环
  - ViewModel 的 start/stopPipelineTest 改为委托引擎，UI 状态 StateFlow 零改动
  - 服务启动自动开测速（自动故障转移开启时）、服务停止/销毁同步停引擎
- 状态仍写回包级 StateFlow，首页排行榜/进度/倒计时/qtai-sj 状态全部照常显示

### 🛡️ 安卓 7~最新 闪退加固
- **开启 Core Library Desugaring**（desugar_jdk_libs 2.1.4）：java.time/stream 等 Java 8+ API 在 Android 7/API 24-25 上自动脱糖，修复老系统 NoSuchMethodError 崩溃

### ✅ 双轨版本
- 正式版：`3.18.37`（包名 com.qtwl.gateway）
- 测试版：`3.18.37-23`（包名 com.qtwl.gateway.cs）
- versionCode=226，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）

---
## 🔄 v3.18.36（正式发布）

### 🔧 崩溃修复 + Toast 置顶 + Android 版本适配
- **✅ 修复 ForegroundServiceDidNotStartInTimeException 崩溃**（Android 15 前台服务 5 秒超时）
  - 根因：onCreate 中 startForeground() 抛异常被 catch 后仍把 notificationInitialized = true，后续 updateNotification() 只走 notify() 不调 startForeground() → 系统判定未调 startForeground → 崩溃
  - 修复：失败时不标记已初始化，仅成功才置 true
  - start() 改用 ContextCompat.startForegroundService + Android 12+ 后台启动限制兜底
- **✅ Toast 提示不再被底部玻璃导航盖住** — 全部 2 处 Toast 置顶显示（Gravity.TOP + y=400dp）
- **✅ Android 6~最新适配** — createNotificationChannel() 加 API 26+ 保护（Android 6/7 跳过，避免 NotificationChannel 不存在的崩溃）

### ✅ 双轨版本
- 正式版：`3.18.36`（包名 com.qtwl.gateway）
- 测试版：`3.18.36-22`（包名 com.qtwl.gateway.cs）
- versionCode=225，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL

---
## 🔄 v3.18.35（正式发布）

### 🟢 恢复通知栏绿灯 + 上传下载流量指示
- **根因**：朋友全量迁移时 FGS updateNotification 被改，🟢绿灯换成 ASCII `[·]`，↑↓流量箭头和 📊📈 图标被去掉
- **修复**：恢复绿灯🟢/灰点⚪实时状态指示灯 + ↑上传↓下载流量 + 📊当前会话/📈总统计

### ✅ 双轨版本
- 正式版：`3.18.35`（包名 com.qtwl.gateway）
- 测试版：`3.18.35-21`（包名 com.qtwl.gateway.cs）
- versionCode=224，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL

---
## 🔄 v3.18.34（正式发布）

### 🛠️ 批量修复：列表底部/键盘/署名/乱码/Shizuku保活/唤醒开关
- **✅ 服务商列表 + 模型列表底部留白 96dp** — 最后一项不再被玻璃导航盖住，可拉到底
- **✅ 聊天输入框加 imePadding** — 键盘弹出时输入框跟随上移，不再被键盘遮挡
- **✅ 关于页新增「开发UI设计师: 江」**
- **✅ 全工程 \n 双反斜杠修正** — 后台权限文案/删除确认/抓包页/清理确认不再显示字面 \n（4 文件）
- **✅ Shizuku 初始化 + 本地模型保活心跳恢复** — 全量迁移时被朋友版 GatewayApplication 覆盖丢失（Shizuku 永久挂载消失的根因），已融合回
- **✅ 新增「唤醒保活」开关** — 设置页后台权限卡片：开启 = 前台服务 + 唤醒锁 + 每 5 分钟自唤醒 + deviceidle/appops 白名单 + Shizuku 授权
- **✅ FGS 新增 setWakeKeepAlive/isWakeKeepAliveEnabled** 公开方法

### ✅ 双轨版本
- 正式版：`3.18.34`（包名 com.qtwl.gateway）
- 测试版：`3.18.34-20`（包名 com.qtwl.gateway.cs）
- versionCode=223，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL

---
## 🔄 v3.18.33（正式发布）

### 🔄 修复服务商列表不能滑动
- **根因**：ProviderCard 整卡挂 `combinedClickable(onClick = { }空实现)` 抢占触摸事件，把 LazyColumn 的滚动手势吞掉 → 列表滚不动（朋友版拖拽排序实现带进来的手势拦截器，但拖拽未接入只剩长按菜单）
- **修复**：移除卡片上的 combinedClickable，改为**卡片右侧 ▲▼ 点击式排序按钮**（onMoveUp/onMoveDown）
- **效果**：服务商列表滑动恢复 100%，排序（上移/下移）功能保留且改为点击操作更直观

### ✅ 双轨版本
- 正式版：`3.18.33`（包名 com.qtwl.gateway）
- 测试版：`3.18.33-19`（包名 com.qtwl.gateway.cs）
- versionCode=222，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）

---
## 🔄 v3.18.32（正式发布）

### 🖥️ UI 全面布局修复 + 系统返回键适配
- **✅ ProvidersScreen「添加服务商」FAB 底部避让** — navigationBarsPadding + bottom 76dp 抬升，不再被玻璃导航悬浮层盖住（用户反馈按钮跑最底下）
- **✅ InstancesScreen** — FAB 底部避让 + 列表底部 96dp 留白，最后一项不再被胶囊遮住
- **✅ KeyManagementScreen** — 列表底部 104dp 留白
- **✅ 系统返回键适配** — MainScreen 二级页（统计/管理/实例/关于/本地模型 5-9）按返回键回到设置页(4)；密钥管理/技能管理全屏覆盖层按返回键关闭
- **✅ 全面排查** — 各界面底部 padding 与玻璃导航避让统一核对

### ✅ 双轨版本
- 正式版：`3.18.32`（包名 com.qtwl.gateway）
- 测试版：`3.18.32-18`（包名 com.qtwl.gateway.cs）
- versionCode=221，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）

---
## 🔄 v3.18.31（正式发布）

### 📦 朋友 3.87.0 全量源码拉齐（用户指示：把他源码直接拉过来，但咱的功能不变）
- **✅ 本地模型完整迁移** — jniLibs/arm64-v8a 15 个 .so（llama.cpp 运行时 libllamaserver/libllama/libggml* + libcloudflared 37MB）+ utils/LocalLlmEngine.kt + LocalModelManager.kt（模型商城/断点续传/多源下载/本地推理）
- **✅ 全量 UI/主题/res/assets/manifest** — 液态玻璃导航 + HyperOS 设置 + 双主题 + miuix 色板 + iOS 组件 + extractNativeLibs + MANAGE_EXTERNAL_STORAGE
- **✅ 依赖** — miuix 0.8.8 + jsch 0.2.20 + kyant 三库 + compileSdk/targetSdk 36 + abiFilters arm64
- **✅ coagent/SshTunnel/TunnelManager/LocalDnsProxy/ShellRunner/UiSettings/PluginManager** 全部就位

### 🔧 咱功能全保留（关键）
- **预测式自动切换** — prewarmConnection/getSpeedRanking/PredictivePrewarmManager/notifyThinkingStarted 融合回 class 内（思考阶段预热连接，切换零感知）
- **安全补丁** — validateApiKey 鉴权 18 处
- **双轨包名** — formal(com.qtwl.gateway) / cs(com.qtwl.gateway.cs)，qitong.jks 签名
- **中文修复** — nav_settings/clear_brain 翻译 key
- **输出截断自动续写** + 群聊/技能/备份管理

### ✅ 双轨版本
- 正式版：`3.18.31`（包名 com.qtwl.gateway）
- 测试版：`3.18.31-17`（包名 com.qtwl.gateway.cs）
- versionCode=220，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL
- ⚠️ APK 60MB（含本地模型 + cloudflared 二进制，arm64-only）

---
## 🔄 v3.18.30（正式发布）

### 🌐 修复设置页英文显示
- **✅ 底部导航「设置」显示英文** — 朋友版 MainScreen 用 tr("nav_settings")，但 TranslationManager 缺该 key → fallback 回退显示英文 key。已补齐 nav_settings（15 语言：设置/設定/Settings/設定...）
- **✅ 🧠清除大脑按钮英文** — 补 clear_brain 翻译 key
- **✅ 全量扫描** — ui/screens 所有 tr() key 校验无缺失

### ✅ 双轨版本
- 正式版：`3.18.30`（包名 com.qtwl.gateway）
- 测试版：`3.18.30-16`（包名 com.qtwl.gateway.cs）
- versionCode=219，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL

---
## 🔄 v3.18.29（正式发布 · 打磨收尾版）

### 🪟 UI 实体验证通过 + 液态玻璃质感打磨
- **✅ 綦桐亲自验证测试版** — 液态玻璃胶囊导航 + highlight bubble + HyperOS 页面全部正常，无闪烁
- **✅ 首页顶部标题区玻璃化** — 新增液态玻璃标题卡（app 名 + 发光运行状态指示灯，玻璃质感层次）
- **✅ 首页全部卡片玻璃化** — 状态卡 / 自动故障转移 / 实时会话 / 思考引导 / 强制故障池 / 使用说明 / 局域网提示 全部升级 GlassSurface（顶部亮→底部暗渐变 + 内高光 + 内阴影 + 渐变描边）
- **✅ 设置页外观卡玻璃化** — AppearanceCard 主题切换卡片升级玻璃质感，与 GlassGroup 组件统一风格

### 🪟 界面层完整迁移（朋友 3.87.0 视觉层）
- **✅ 液态玻璃底部导航（LiquidGlassBottomNav）** — iOS 26 风格毛玻璃胶囊 + 弹簧动画 + 滚动隐藏
- **✅ iOS 式页面滑动转场** + 删除顶部标题栏省 56dp
- **✅ HyperOS 风格设置页** + 公网映射入口 + 界面手感开关
- **✅ 双主题系统** — MIUI/HyperOS 蓝 + Apple 蓝（纯 Material3）
- **✅ 依赖打通** — kyant backdrop/capsule/shapes + jsch + compileSdk 36

### 🤖 功能内核（v3.18.28 已迁，本版完整呈现）
- coagent 协同 Agent 引擎 + AgentGuard 权限沙盒 + 时间线系统 + 审批卡片
- 思考档位 / Shell 身份 / 无限轮数（默认 200）/ Shizuku 授权
- 输出截断自动续写 + 流式工具探测 + TunnelManager 内网穿透

### ✅ 双轨版本
- 正式版：`3.18.29`（包名 com.qtwl.gateway，vC=218，含全部打磨）
- 测试版：`3.18.29-15`（包名 com.qtwl.gateway.cs，已实体验证）
- qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL
- 测试版已由用户亲自验证（玻璃导航/HyperOS 页面/无闪烁）
- 打磨后正式版已重新构建（26.9MB）

---
## 🔄 v3.18.29（正式发布）
- **✅ 液态玻璃底部导航（LiquidGlassBottomNav）** — iOS 26 风格：半透明毛玻璃背景（Android 12+ 真实 blur）、顶部渐变高光、胶囊形圆角、选中项浮动胶囊指示器（弹簧位移动画）、图标 1.2x 缩放；滚动自动隐藏版本 LiquidGlassBottomNavAnimated
- **✅ iOS 式页面滑动转场** — 按 tab 差值方向横向整页推移（FastOutSlowInEasing），跨页距离自适应时长
- **✅ 删除顶部标题栏** — 省出 56dp 给内容区，标题/版本号移至设置页顶部
- **✅ HyperOS 风格设置页** — HyperOsCard / HyperOsItem / HyperOsSectionHeader 分组卡片 + 公网映射入口（cloudflared quick tunnel）+ 界面手感开关（navStretch/glassSurfaces）
- **✅ 双主题系统** — ThemeState 支持 MIUI/HyperOS 蓝与 Apple 蓝两套色板切换（纯 Material3，移除 MiuixTheme 包装——miuix 库 404 拉不到）
- **✅ 依赖打通** — kyant backdrop/capsule/shapes 三库（网络恢复，三仓库实测可拉）+ jsch SSH + compileSdk 35→36

### 🤖 v3.18.28 已迁功能内核（本版完整界面呈现）
- coagent 协同 Agent 引擎（AgentRunner 400参数自愈/Wire/Toolkit/Shell/ShizukuBridge）
- AgentGuard 权限沙盒（三档范围 + 危险操作审批卡片）+ DeviceTools + ShellRunner
- Agent 时间线系统（正文/思考/工具卡片流式渲染，修复重复回答）+ 审批卡片 UI
- 设置增强：思考档位 / Shell 身份 / 无限轮数（默认 200）/ Shizuku 授权
- AgentExecutor 流式工具探测 + read_file 上限 60000 + run_script/run_background
- TunnelManager / LocalDnsProxy 内网穿透代码（二进制可选打包）

### 📌 保持我方独立项
- LocalModelScreen 保留我方 Shizuku 方案版（朋友版依赖未打包的 jniLibs .so）
- jniLibs 二进制（libcloudflared.so 37MB / llama .so 系列）不入 APK，保持 ~25MB

### ✅ 双轨版本
- 正式版：`3.18.29`（包名 com.qtwl.gateway）
- 测试版：`3.18.29-15`（包名 com.qtwl.gateway.cs）
- versionCode=218，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）
- 测试版已安装验证（versionName=3.18.29-15, versionCode=218），肉眼可见玻璃导航新界面

---
## 🔄 v3.18.28（正式发布）

### 🤖 全新协同 Agent 引擎（coagent）—— 朋友 3.87.0 增量迁移
- **✅ coagent 全套 5 文件内置** — AgentRunner（全新 ReAct 执行器：请求体最小化、400 参数自愈重试、真取消）、Wire（上游端点/SSE 解析/ThinkingLevel）、Toolkit（文件+Shell+扩展工具，schema 由声明自动生成）、Shell（多身份执行 app/adb/root，严格模式白名单）、ShizukuBridge（无 root 拿 ADB 权限）
- **✅ Agent 权限沙盒 AgentGuard** — 全新权限模型：仅工作区 / 整机只读 / 整机读写三档；危险操作（越界写/rm/pm/root）弹出审批卡片，用户点头才放行；工具分组开关
- **✅ DeviceTools** — 把文件/命令工具包装成 OpenAI function-calling，Agent 可直接读写工作区
- **✅ ShellRunner** — 多身份 shell 执行器（默认 app，支持 adb/root 经 AgentGuard 审批）
- **✅ 时间线系统** — Agent 运行正文/思考/工具卡片按发生顺序在聊天流中追加渲染（AgentTimeline + AgentItem），解决「同一段回答出现两次」的根因
- **✅ 审批卡片 UI** — ChatScreen 危险操作实时审批（允许/拒绝/本次会话都允许）
- **✅ 设置增强** — 思考档位（off/low/medium/high）、Shell 身份（app/adb/root）、无限轮数开关（默认 200 轮，0=无限）、Shizuku 状态/授权入口
- **✅ AgentExecutor 流式工具探测** — 流式工具调用不可用时自动探测并切回非流式，不会退化成纯聊天
- **✅ maxRounds 默认 6→200** — 写完整 HTML/项目需要几十轮工具调用，不再撞墙
- **✅ 工具新能力** — read_file 上限 8000→60000 字符；run_shell 支持管道/重定向/多行脚本（需完全放开开关）；新增 run_script/run_background

### 🧭 隧道 & 内网穿透（代码已内置，二进制可选）
- **✅ TunnelManager / LocalDnsProxy** — cloudflared quick tunnel 公网映射（免账号/免域名），Android DNS 死结解法
- **✅ 未打包 jniLibs 二进制** — libcloudflared.so（37MB）+ llama .so 系列不入 APK，保持 ~25MB 轻量；后续需要可单独打包
- **📌 未迁移 SshTunnel** — 依赖 jsch（SSH 库，离线拉不到），代码已备份

### 📌 上版保留功能（v3.18.27 及之前）
- Agent 核心系统 + 输出截断自动续写 + 玻璃拟态/双主题组件 + 安全补丁 8 项 + 预测式切换

### ✅ 双轨版本
- 正式版：`3.18.28`（包名 com.qtwl.gateway）
- 测试版：`3.18.28-14`（包名 com.qtwl.gateway.cs）
- versionCode=217，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleFormalDebug + assembleCsDebug）
- 测试版已安装验证（versionName=3.18.28-14, versionCode=217）

---
## 🔄 v3.18.27（正式发布）

### 🎨 Agent 自动化 UI 完整接入（迁移朋友更新包 UI 层，修正上版遗漏）
- **✅ ChatScreen 内置 Agent 模式开关条** — `AgentToggleBar`（🤖 一键切换普通对话 / Agent 自动化模式），开启后输入框上方显示 Agent 控制条（开关 + 状态 + 轮次 + 工具数 + 设置按钮）
- **✅ Agent 执行轨迹面板** — `AgentTracePanel` 实时展示每一步工具调用记录（可展开/收起），运行中可见流式实时预览（打字机效果）
- **✅ Agent 设置弹窗** — `AgentSettingsDialog` 完整参数调节：推理强度（low/medium/high）、上下文窗口（2K~2M）、压缩阈值（0.3~0.95）、保留消息数、流式开关、自动续跑开关、最大工具轮次（1~20）
- **✅ ViewModel 全套 Agent 状态与方法** — agentMode / agentRunning / agentRound / agentTrace / agentStatus / agentLiveText + sendAgentMessage（ReAct 循环，模型可多次调工具，最终答案入库会话）+ cancelAgent / clearAgentTrace / 全部 setter
- **✅ 发送按钮分支** — Agent 模式下点发送自动走 `sendAgentMessage()`，普通模式不变

### 🪟 玻璃拟态 & 双主题 UI 组件（纯 Compose，零第三方依赖）
- **✅ GlassEffect.kt** — 液态玻璃卡片 `GlassCard`（Android 12+ 模糊 + 顶部高光 + 玻璃边框）+ 渐变背景 `gradientBackground` + 发光按钮 `GlowButton` + 霓虹状态点 `NeonDot`
- **✅ ThemeStyle.kt** — 双主题系统：MIUI/HyperOS 风色板（HyperOS 蓝 #3482FF）+ Apple 风色板（iOS 系统蓝 #007AFF 全套浅深色），供后续设置页主题切换
- **✅ AppIcons / IconLabel** — 矢量图标工具集 + 图文标签行组件（依赖 PipelineStatusMark 已补齐）
- **✅ StatusMark.kt** — 流水线状态纯文本标记（[OK]/[FAIL]/[WAIT]/[TEST]），剥离 emoji 可机读

### 🤖 Agent 核心系统（v3.18.26 已迁，v3.18.27 完整可用）
- AgentExecutor（ReAct 循环 429行）/ BuiltinTools（时间/计算器/MathEvaluator 表达式解析/单位换算）/ NetworkTools / SkillTools / AppKnowledge 知识库 / SseParser / GroupChatOrchestrator 群聊编排
- AgentTools 682行 / AgentLoop（指纹去重防死循环）/ AgentSettings / AgentToolBridge / ModelMaxOutputProber 模型最大输出探测器
- **输出截断自动续写**：finish_reason=length 自动再请求合并（非流式 JSON 合并 + 流式 SSE 追加，续写拿满模型输出上限）

### 🧭 本地模型方案决策（重要说明）
- 朋友更新包的 LocalLlmEngine 实为 llama.cpp 路线（jniLibs 打包 6 个 .so 进 APK，约 74MB，免 Shizuku）
- **暂不迁移 jniLibs**：会让 APK 从 25MB 暴增到 ~100MB；我方已有 Shizuku + /data/local/tmp 下载 llama-server 方案（功能已具备）
- 后续可做「免 Shizuku 第二通道」优化（设置里二选一），本次不引入体积代价

### 📌 未迁移项
- LiquidGlassBottomNav（600行玻璃拟态底部导航）：依赖 kyant 第三方库（backdrop-android/capsule/shapes），离线拉不到依赖，已备份至 /tmp，后续可自行实现替代
- HyperOsComponents：依赖朋友 ThemeState 架构（我方 Theme 结构不同），已备份

### ✅ 双轨版本
- 正式版：`3.18.27`（包名 com.qtwl.gateway）
- 测试版：`3.18.27-13`（包名 com.qtwl.gateway.cs）
- versionCode=216，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleCsDebug + assembleFormalDebug）
- 测试版已安装验证（versionName=3.18.27-13, versionCode=216）
### 📜 版本链路（本次与之前更新汇总）
- **v3.18.24** 预测式自动切换：思考阶段预判下一模型，提前预热 TCP/TLS/HTTP2 连接，切换零感知
- **v3.18.25** 朋友安全补丁 8 项：局域网免密钥绕过修复 / /chat/completions 漏鉴权 / HTTPS 代理 trust-all 移除 / tool_calls 空 content 修复 / /v1/completions stream 包装 / /v1/messages Claude 格式重写 / 访问日志真实耗时 / 404 一致性
- **v3.18.26** Agent 核心系统迁移 + 输出截断自动续写（服务层）
- **v3.18.27**（本版）Agent 自动化 UI 完整接入 + 玻璃拟态/双主题组件 + 本地模型决策落地

---
## 🔄 v3.18.26（正式发布）

### 🤖 Agent 自动化系统迁移（来自朋友更新包，未写入补丁 md 的隐藏功能）
- **✅ Agent 核心系统已内置** — 迁移朋友 `agent/` 目录完整 ReAct 循环执行器（AgentExecutor 429行：组装系统提示→检查上下文→请求模型→执行工具→回灌结果→自动续跑）+ BuiltinTools（时间/计算器/文本转换/随机数/单位换算 + MathEvaluator 自研表达式解析器）+ NetworkTools + SkillTools + AppKnowledge 软件知识库 + SseParser + GroupChatOrchestrator 群聊编排
- **✅ 工具层已内置** — AgentTools 682行工具集 + AgentLoop（工具结果以 tool 角色回传、指纹去重防死循环）+ AgentSettings + AgentToolBridge + ModelMaxOutputProber 模型最大输出探测器
- **✅ 新增「输出截断自动续写」** — 检测到 `finish_reason=length` 时自动追加一次请求并合并内容，长文输出不中断：
  - 非流式：合并后的完整 JSON 响应返回客户端，usage 累计
  - 流式：续写内容作为新的 SSE chunk 追加（在 `[DONE]` 帧之前）
  - 续写请求强制非流式（避免上游 SSE 流无法 JSON 解析）
  - 续写时使用 ModelMaxOutputProber 探测值拿满上限（≤32768），无探测时按 1.5 倍扩展（≤16384）
  - 开关：`getAutoContinueOnLength()`（默认关闭，需在设置中开启）
- **✅ 红线清理** — 移除 GatewayService 中一处含外部项目名的注释（SSE 兼容层说明）

### 🧩 迁移说明
- 朋友包版本 3.65.0（vC=265），比 md 记录的 8 项补丁多出整个 Agent 自动化系统（26 个新文件 + 23 个公共文件改动）
- 依赖第三方库的 UI（LiquidGlassBottomNav 需 kyant 库 / HyperOsComponents 需 ThemeState）与本项目本地引擎冲突的（LocalLlmEngine MediaPipe 版）暂不迁移，保留备份
- 保留我方 v3.18.24 预测式自动切换 + v3.18.25 全部安全补丁
### ✅ 双轨版本
- 正式版：`3.18.26`（包名 com.qtwl.gateway）
- 测试版：`3.18.26-12`（包名 com.qtwl.gateway.cs）
- versionCode=215，qitong.jks 签名
### ✅ 验证
- 双轨编译 BUILD SUCCESSFUL（assembleCsDebug + assembleFormalDebug）
- 测试版已安装验证（versionName=3.18.26-12, versionCode=215）

---
## 🔄 v3.18.25（正式发布）

### 🔒 安全修复（迁移自朋友 v3.18.23-p1 补丁，共 8 项）
- **局域网免密钥绕过（严重）** — `KeyManager.isLocalRequest()` 旧实现把 `192.168.*/10.*/172.16.*` 全视为本地免密钥，同一 WiFi 下任意设备可无密钥调用网关。现**仅回环地址（127.0.0.1/::1/localhost）免密钥**，局域网设备必须携带 API Key
- **`POST /chat/completions` 漏鉴权（严重）** — 该无 /v1 前缀主端点此前无 `validateApiKey` 检查，可去前缀绕过验证。现补上与其它端点一致的密钥验证
- **HTTPS 代理关闭全部 TLS 校验（严重）** — `UpstreamClient.createClient()` 对 HTTPS 代理安装 trust-all TrustManager + `hostnameVerifier{true}`，中间人可截获上游 API Key。现移除 trust-all，恢复 OkHttp 系统默认证书校验（证书链+域名匹配）
- **tool_calls 空 content 误判故障（严重功能）** — OpenAI 系模型函数调用常返回 `content:""`+非空 `tool_calls`，旧代码一律抛"blank content"异常错误触发故障转移。现先检查 tool_calls 非空则视为成功，SSE 兼容层输出 tool_calls delta，finish_reason 映射为 tool_calls
- **`/v1/completions` stream=true 静默空内容（严重功能）** — 旧代码把 stream 原样传上游再把 SSE 当 JSON 解析 → 200 空内容。现强制上游非流式，客户端要流式时由网关包装成 OpenAI completions 兼容 SSE（`text_completion.chunk` + `[DONE]`）
- **`/v1/messages` Claude 格式半成品（严重功能）** — 整段重写：system 兼容字符串/数组/null；Claude tools → OpenAI function 完整转换；tool_use/tool_result 消息完整映射；tool_choice（auto/any/tool）适配；响应 tool_calls → tool_use 块 + stop_reason 映射（tool_calls→tool_use, length→max_tokens）；流式包装成 Claude 兼容 SSE（message_start/content_block_*/message_delta/message_stop）
- **访问日志耗时为垃圾数据（中）** — `/v1/completions`、`/v1/embeddings` 用 `now - body["created"]` 算耗时（请求体无 created 字段恒为 0）。改为入口记 `startMs` 真实耗时
- **`/v1/messages` 模型不存在返回 404（一致性）** — 明确返回 404 而非静默换模型

### 🧩 迁移说明
- 朋友补丁标注 `v3.18.23-p1`（11 处，4 个文件），已全部融合进 **v3.18.25**
- 保留我方 v3.18.24 预测式自动切换（prewarmConnection/getSpeedRanking/PredictivePrewarmManager）

### ✅ 双轨版本
- 正式版：`3.18.25`（包名 com.qtwl.gateway）
- 测试版：`3.18.25-11`（包名 com.qtwl.gateway.cs）
- versionCode=214，qitong.jks 签名

### ✅ 验证
- 编译验证：`./gradlew assembleFormalDebug` → `BUILD SUCCESSFUL`

---

## 🔄 v3.18.24（正式发布）

### ✨ 新增
- **🔮 预测式自动切换（思考阶段预热，切换零感知）** — 在 qtai-sj「思考」阶段提前预判下一模型并预热连接：
  - **思考阶段介入** — brain 请求发出时（ThinkingConfigManager 思考引导触发），自动记录当前模型特征（modelId/providerId/requestType）
  - **智能预测** — 基于 ①强制故障池下一个模型 ②测速排行榜下一个 ③兜底 qtai-sj 三级预测策略，选出最可能的下一个目标模型
  - **连接预建** — `prewarmConnection()` 对预测目标模型预发轻量 HEAD 请求，提前完成 TCP + TLS + HTTP/2 三次握手（超时5秒，OkHttp 连接池复用，预热成功后真实请求直接复用连接）
  - **切换零感知** — 故障转移时连接已就绪，不再等待握手，切换到下一个模型毫秒级完成
  - **生命周期管理** — 预热管理器挂在网关前台服务，切换完成自动清理状态，不影响正常路由

### ✅ 双轨版本
- 正式版：`3.18.24`（包名 com.qtwl.gateway）
- 测试版：`3.18.24-10`（包名 com.qtwl.gateway.cs）
- versionCode=213，qitong.jks 签名

### ✅ 验证
- 编译验证：`./gradlew assembleFormalDebug` → `BUILD SUCCESSFUL`
- 编译验证：`./gradlew assembleCsDebug` → `BUILD SUCCESSFUL`

---

## 🔄 v3.18.23（正式发布）

### 🐛 修复
- **强制故障池重启丢失** — 修复根因：`GatewayForegroundService.saveForcedModel()` 在传入空串（清空强制模型）时会连带 `saveForcedPool(emptyList())` 把用户精心设置的多模型强制故障池整个清空。触发场景包括：开启「自动化切换(qtai-sj)」、「取消强制切换/点灯取消」、重启APP后某些流程。现改为**清空强制模型时保留强制池**（池是用户手动多选的故障转移列表，必须持久保留），重启APP后强制故障池不再丢失

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=203, versionName=3.18.23）
- 签名：debug APK 使用 qitong.jks 签名（C=CN, SHA1 67:37:54:...:68:6D），与 release 一致

---

## 🔄 v3.18.22（正式发布）

### ✨ 新增
- **pID自定义ID UI完整实现** — 服务商添加/编辑对话框新增"自定义ID"输入框，支持保存（`saveProviderCustomId`）与回填（`getProviderCustomId`），首页/排行榜/强制池统一使用 `displayId` 显示
- **qtai-sj 转接模型真实统计** — `finalizeRouterMessage` 现在记录 qtai-sj 路由后的真实模型 Token 用量（读取 `activeNodeName` 匹配模型，估算token写入TokenUsage），统计页按模型统计不再漏记转接模型（如外部APP选 qtai-sj 实际转接到 DeepSeek 对应模型）

### 📖 文档
- **DEV_GUIDE.md 升级 v2** — 新增第9节「终端失联紧急处理」：Operit 终端执行依赖 Android 无障碍服务，重启手机后无障碍未启用会导致所有命令被静默取消（显示 "User cancelled"），开启 设置→无障碍→Operit AI 即恢复

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=202, versionName=3.18.22）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致
- 启动稳定性：APP启动后进程存活，无闪退

---

## 🔄 v3.18.21（正式发布）

### 🐛 修复
- **启动闪退 NPE** — 修复 ViewModel `init` 构造期间启动协程访问未初始化 `_quickLiveSessions` 导致的 NPE 闪退。快照刷新协程延迟1秒、自动测速恢复延迟1.5秒启动，避开构造期

### ⚡ 性能优化（解决高版本Android卡顿/掉帧）
- **跑马灯卡顿修复** — 实时会话跑马灯由每800ms全页重组改为3秒低频快照刷新（`quickLiveSessions` StateFlow），消除首页高频重组
- **滚动卡顿修复** — LazyColumn每个item内重复订阅 forcedPool 提升到外层一次，滚动更流畅
- **首页精简** — 测速区域重复显示合并（当前AI助手模型/正在测速合并为单一简洁状态行）

### ✨ 新增
- **pID服务商ID可自定义** — 服务商ID可选自定义显示（SharedPreferences映射，避免数据库迁移），首页/排行榜/强制池统一使用 `displayId`
- **自动测速状态持久化恢复** — 启动APP时若上次自动故障转移/测速开启，自动恢复自动测速

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=200, versionName=3.18.21）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致
- 启动稳定性：APP启动后进程存活，无闪退

---

## 🔄 v3.18.20（正式发布）

### 🎨 UI 重构
- **底部导航精简为4个** — 保留 首页/服务商/模型/聊天，底部菜单更清新简洁
- **右上角三点菜单** — 统计/管理/关于/实例 收纳到右上角 ⋮ 菜单，操作更集中

### 🔧 新增
- **多实例管理** — 支持创建/删除/切换多个网关实例（default/office/home等），各实例独立配置
- **modelMap 别名映射** — 自定义模型ID映射（如 `gpt-4` → `deepseek-chat`），实例级隔离
- **远程日志上报** — 可配置远程日志服务器地址，便于集中收集网关日志

### ⚡ 性能优化
- **修复高版本Android卡顿** — 优化 while 循环导致的高频重组，改用 StateFlow/snapshotFlow 减少不必要重组

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=199, versionName=3.18.20）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.19-1（正式发布）

### 🐛 修复
- **🔁 网关HTTP流式故障转移真正触发** — 修复根因：`pipeStreamResponse` 流式路径读流异常被吞掉当EOF、写流异常只记日志，异常从不向上传播，导致外部APP走网关HTTP请求时，qtai-sj 首个模型一挂故障转移循环收不到异常、永不切换。现加**首块预读**——若上游连接建立后立刻失败/空流，在响应开始前安全抛异常，触发按强制池顺序切换到下一个模型
- **🔆 首页点灯切换生效** — 修复根因：点灯调用 `forceModel` 只保存强制模型key，未把点选的模型提升到强制池第一位（网关按池顺序优先用第一个），也未更新 `activeNodeName/providerId`，导致点灯不切换、灯不亮。现点灯时把该模型提升到池第一位并同步活跃节点，灯立即点亮，网关立即优先使用该模型

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=196, versionName=3.18.19-1）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.19（正式发布）

### ✨ 新增
- **🔆 池灯显示 + 点灯手动切换** — 强制故障池内每个模型旁新增指示灯，灯亮=当前正在使用该模型（绿色可点）。点击灯可**手动切换**到该模型；自动故障切换后灯会自动点亮新模型。2秒轮询 `activeNodeName`+`activeNodeProviderId` 实时同步当前使用模型

### 🔧 优化
- **qtai-sj 强制故障转移真正生效** — 修复根因：qtai-sj 走的是独立"透传分支"，此前只选单个模型直接转发就 `return`，完全绕过强制池故障转移循环。现重构为**按强制池顺序逐个尝试**，出错自动切池内下一个模型，与网关其他路径行为一致
- **顺序=切换优先级** — ▲▼ 调整池内顺序后，故障切换真正按池顺序执行（1号→2号→3号...）
- **通知栏显示服务商ID** — 通知栏标题显示 `P{服务商ID} · 模型名`（如 `P2 · deepseek-v4-flash`），一眼看出当前使用的是哪个服务商的哪个模型
- **内部聊天选 qtai-sj 接入强制池** — 内置聊天选 qtai-sj 时，从"单服务商直连"重构为按强制池顺序构建候选列表，出错自动滚动切换下一个池内模型，与网关故障转移行为完全一致

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=195, versionName=3.18.19）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.18-1（正式发布）

### 🐛 修复
- **🔥 强制故障池对所有请求生效，故障切换真正生效** — 修复根因：强制池此前只在 `qtai-sj` 请求时生效，当被调用APP请求**具体模型ID**时走 `autoFailover`（用户权威模式）分支，完全忽略强制池导致故障不切换。现重构 `attemptModels` 选择逻辑，强制池对所有请求优先生效（请求模型置首，其余按池内顺序作故障切换候选），故障时真正按池顺序自动切换

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=194, versionName=3.18.18-1）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.18（正式发布）

### ✨ 新增
- **↕️ 强制故障池顺序调整** — 首页"强制故障多转移绑定"卡片内每个模型旁新增 ▲▼ 按钮，可调整切换顺序，**序号即故障切换优先级**（1号模型崩溃 → 自动切2号 → 3号...）
- **⚡ 模型自由调度（消除卡顿）** — 池内模型后台自动预热探活（健康缓存过期5分钟自动重新测速），配合强制池路由，故障时毫秒级切换到下一个可用模型，**被调用APP无感知**
- **🔥 立即预热按钮** — 卡片内新增"立即预热池内模型"按钮，可手动触发池内所有模型探活

### 🔧 优化
- **首页删除"首页思考引导"卡片** — 启动服务按钮下方、自动故障转移上方的思考引导提示已移除
- 强制池模型列表改为带序号和▲▼按钮的可排序布局

### 🐛 修复
- **上游空content触发故障转移** — 上游返回200但空body/空choices/空content时，抛出Upstream异常触发故障转移，不再返回500错误

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=193, versionName=3.18.18）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.17（正式发布）

### ✨ 新增
- **🎯 强制故障多转移绑定** — 首页群聊模式下方新增"强制故障多转移绑定"管理卡片，强制选择模型可**多选无限加**组成故障池；默认模型崩溃后，核心路由自动按池内顺序切换到下一个可用模型，不再因单选而中断故障转移
- **📊 排行榜显示优化（测速/显示/删除三者解耦）** — 排行榜无需测速也显示所有已启用模型，新增模型直接上排行；测速只影响排序（已测速的排前、未测速的排后），不决定是否显示
- **🗂️ 强制故障池持久化** — `GatewayForegroundService` 新增 `getForcedPool`/`saveForcedPool`/`addToForcedPool`/`removeFromForcedPool` 方法，池内模型有序存储，单选中自动设为池内第一个

### 🔧 优化
- 排行榜点击行为：从"单选强制切换"改为"**加入/移出强制故障池**"
- 首页排行榜标题更新为"📊 模型排行榜（点击加入/移出强制故障池）"，强制模式指示改为显示"🎯 强制故障池 (N)"

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=190, versionName=3.18.17）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.16（正式发布）

### 🐛 修复
- **💥 前台服务启动崩溃（ClassCastException）** — `GatewayForegroundService.getSavedTraffic()` 加 `try-catch ClassCastException` 兜底，兼容旧版 SharedPreferences 存成 String 类型导致闪退的问题
- **🔌 Ktor CIO 端口占用异常处理** — 启动前 `isPortAvailable()` 提前检测端口可用性，端口占用时自动尝试备选端口（+1起，最多20个），自动持久化备选端口避免下次再冲突，`stop()` 加 try-catch 确保端口完整释放

### ✨ 新增
- **🧠 模型独立记忆开关** — 数据管理页大脑记忆卡片新增"模型独立记忆"开关，开启后各模型记忆互相隔离，`BrainMemoryManager.addMemory()` 自动标注当前模型ID，`getSubconscious()` 只取当前模型相关记忆

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=188, versionName=3.18.16）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.15-1（测试发布）

### 🐛 修复
- **💥 前台服务启动崩溃（ClassCastException）** — `GatewayForegroundService.onCreate()` 中 `getSavedTraffic()` 调用 `sp.getLong()` 时，因旧版数据可能存成了 String 类型，导致 `ClassCastException: String cannot be cast to Long`，APP 启动即闪退。修复方案：`getSavedTraffic()` 加 `try-catch ClassCastException` 兜底，捕获异常后回退到 `sp.getString()` + `toLongOrNull()` 兼容解析

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=186, versionName=3.18.15-1）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.15（正式发布）

### ✨ 新增
- **🏷️ 模型选择器P前缀显示（全端统一）** — 群聊参与模型/总结模型选择、qtai-sj脑子按钮/弹窗、统计页模型选择器/趋势图标题、服务商页名称，全部统一显示 `P${providerId}·${modelId}` 格式
- **🔗 模型选择/去重改用 routeKey** — 群聊参与模型、总结者选择、GroupChatManager 内部匹配全部改用 `routeKey`（`providerId::modelId`）做唯一标识，彻底修复同名模型（如多个服务商均有 deepseek-v4）点击一个全选/错误路由的bug
- **⏱ 测速间隔滑块绑定自启测速** — 修改滑块间隔时，若测速正在运行，自动 `stopPipelineTest()` + `startPipelineTest()` 使新间隔立即生效，不再需要手动开关
- **📊 统计页"所有模型"选项** — 模型选择器新增 `📊 所有模型` 选项，点击清空选择显示全部模型历史趋势

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=185, versionName=3.18.15）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.14（正式发布）

### ✨ 新增
- **🔇 批量测速错误自动关闭开关** — 模型页新增"🔇 错误自动关闭"开关，开启后批量测速中失败的模型会被自动禁用（`isEnabled=false`），避免反复调用无效模型，与"批量测速自动开启"按钮并列使用

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=183, versionName=3.18.14）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.13（正式发布）

### 🐛 修复
- **Android 16前台服务闪退** — `ForegroundServiceDidNotStartInTimeException` 修复：`onCreate()` 最开头立即 `startForeground()` 创建默认通知，避免5秒超时崩溃
- **大脑模型选择跨服务商重名全选** — 大脑存储和比较从 `modelId` 改为 `routeKey`（`providerId::modelId`），跟测速排行一致，同名模型（如多个DeepSeek）不再全选标记

### ✨ 新增
- **备份覆盖更多设置项** — 导出白名单新增15个键（`pipeline_interval_minutes`、`show_home_hint`、`home_hint`、`home_thinking_depth`、`qtai_sj_brain_model`、`traffic_upload_total`、`traffic_download_total`、`proxy_list_json`、`allowed_api_keys`、`proxy_protocol`、`proxy_host`、`proxy_port`、`last_auto_backup_time`、`auto_backup_retention_days`、`initial_setup_done`），恢复逻辑补充布尔/整数类型分支
- **大脑模型选择UI按服务商分组** — DataManagementScreen大脑记忆卡片新增模型选择器，按排行榜风格（服务商分组，`P$providerId · $providerName` 标签）

### 🔧 优化
- **DEV_GUIDE.md 升级 v19** — 新增铁律15~18（签名环境变量/版本号递增/routeKey去重/项目级备份），新增第10节「AI经典踩坑清单」，第7节测试版流程增加①备份项目

### ✨ 新增（v3.18.12 补充）
- **🚀 网关启动自动测速** — `GatewayService.start()` 启动2秒后自动调用 `GatewayScheduler.refreshHealthCache(database)`，自动故障转移开启时触发，无需手动点测速
- **⏰ 网关启动自动调度备份** — 启动后检查 `auto_backup_enabled` 配置，启用时自动调用 `AutoBackupWorker.schedule()` 调度WorkManager定时备份
- **🏠 思考引导和群聊模式移到首页** — 从数据管理页移至首页，首页直接使用思考引导和群聊，操作更便捷
- **🔽 重置按钮移到底部** — DataManagementScreen 重置数据Card移至Column底部，添加服务Card之前，更符合操作流程
- **🔗 导出备份合并到备份&恢复卡片** — 删除独立导出行，整合到备份&恢复卡片内部，界面更简洁

### 🐛 修复（v3.18.12 补充）
- **🧹 qtai-sj无前缀输出人格移除** — 无前缀透传路径不再输出人格设定，纯净模型回复
- **💬 关于我们添加QQ群号** — 关于页面新增"QQ群: 966345026"，方便用户交流

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=182, versionName=3.18.13）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.11（正式发布）

### 🐛 修复
- **服务商页UI添加chatPath** — `AddProviderDialog`和`EditProviderDialog`新增chatPath下拉选择框（ExposedDropdownMenuBox），支持自定义API路径选择（/v1/chat/completions、/v1/messages、/v1/completions等12种预设路径），空值自动转null
- **测速串行延迟** — `refreshHealthCache`从并发`async/awaitAll`改为串行`for`循环，每模型间加500ms延迟，避免并发测速被误判为异常
- **内置聊天不走chatPath** — `sendMessage`调用`UpstreamClient.requestStream`时传入`provider.chatPath`，内置聊天现在也使用自定义API路径
- **chatPath空值保存** — `saveProvider`中`chatPath = form.chatPath`改为`form.chatPath.ifBlank { null }`，空字符串存为null，数据库不存无效值

### ✨ 新增
- **管理页chatPath标签优化** — DataManagementScreen中chatPath标签改为"对话接口路径（留空自动拼接）"，添加URL预览实时显示baseUrl+chatPath组合结果

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=177, versionName=3.18.11）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.9（正式发布）

### ✨ 新增
- **✏️ 手动添加模型** — 模型页新增"手动添加模型"按钮，选择服务商后直接输入模型ID（如 gpt-4o）即可使用，无需等待自动同步。自动同步+手动添加互补，解决部分服务商模型列表不全的问题
- **🔧 自定义API路径实时反映在最终URL** — Base URL输入框下方展示 `baseUrl + chatPath` 组合结果，告别硬编码

### 🔧 优化
- **API地址不再强制自动拼接 `/v1/chat/completions`** — 现在 Base URL 和 Chat API path 各自独立展示，最终URL实际反映 `baseUrl + chatPath` 组合，不再硬编码拼接
  - Ollama 用户：Base URL 填 `http://192.168.1.100:11434`，Chat API path 填 `/api/chat` 或 `/api/generate`
  - Gemini 用户：Base URL 填 `https://generativelanguage.googleapis.com/v1beta/models/gemini-pro:generateContent`，Chat API path 留空
  - 中转/聚合服务：Base URL 填完整上游地址，Chat API path 留空或填自定义路径
- **提示文本更新** — 15种语言的 url_hint 从"自动拼接 /v1/chat/completions"改为"输入完整API地址，自定义路径在下方设置"

### 🐛 修复
- **💥 后端所有硬编码 `/v1/chat/completions` 路径全面修复** — 转发层（GatewayService / GatewayScheduler / ModelSpeedTester / ModelCapabilityManager / GatewayViewModel / GroupChatManager）全部改用 `provider.chatPath`，服务商自定义 `chatPath` 功能真正可用
  - `/v1/completions` 处理器：使用 `provider.chatPath` 拼接上游URL
  - `/v1/messages` 处理器：使用 `provider.chatPath` 拼接上游URL
  - 大脑（qtai-sj）模块转发：使用 `brainProvider.chatPath`
  - 健康检查路径：使用 `provider.chatPath` 探测
  - 测速引擎：`measure()` 新增 `chatPath` 参数，默认回退 `/v1/chat/completions`
  - 能力探测：`probeModel()` 新增 `chatPath` 参数，探测URL使用自定义路径
  - 批量测速：全部传入 `provider.chatPath` 替代硬编码

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=175, versionName=3.18.9）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.8（正式发布）

### 🐛 修复
- **测速倒计时bug** — 倒计时循环中错误检查 `_pipelineRunning.value`（刚设为false），导致立即跳出，30秒就重启。修复后倒计时严格按滑块设定时间（5分钟=300秒）倒数，归零才重启测速
- 滑块时间绑定：5分钟 → 300秒倒计时，10分钟 → 600秒倒计时，以此类推

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=173, versionName=3.18.8）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.7（正式发布）

### ✨ 新增
- **🔀 自定义路由规则引擎** — 支持路径/模型名(*通配符)/API密钥/服务商匹配，支持route转发+block拒绝
  - 规则管理UI：添加/编辑/删除/启用/清空，支持优先级排序
  - 路径匹配：`contains` 匹配请求路径
  - 模型名匹配：`*` 通配符，如 `gpt-*` 匹配所有GPT模型
  - API密钥前缀匹配：`startsWith` 匹配密钥前缀
  - 服务商匹配：精确匹配服务商ID
  - 动作：`route`（转发到指定模型）/ `block`（拒绝请求，返回403）
  - GatewayService集成：proxyRequest中自动匹配规则并执行动作
- **📊 模型延迟历史趋势图** — Canvas折线图展示TTFT/TPS/总耗时历史趋势，三指标切换，模型选择器
- **🔑 按API密钥用量面板** — 统计页新增按API密钥分组的用量统计，显示密钥名称/调用次数/输入输出Tokens/上传下载流量

### 🔧 优化
- 数据库版本升级 v9→v10：新增 `routing_rule` 表
- 新增 `RoutingRuleManager` 单例引擎，带30秒缓存
- GatewayViewModel 新增路由规则CRUD方法
- DataManagementScreen 新增路由规则管理卡片

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=172, versionName=3.18.7）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.7-1（测试发布）

### ✨ 新增
- **📊 模型延迟历史趋势图** — 每次测速自动记录TTFT/TPS/总耗时到数据库，统计页Canvas折线图展示历史趋势
  - 三指标切换：FilterChip 切换 TTFT / TPS / 总耗时
  - 模型选择器：点击"所有模型"按钮可切换查看单个模型的历史趋势，或显示所有模型最新记录
  - 统计摘要：最新值 / 平均值 / 数据点数
  - 自动记录：流水线测速和单模型测速均自动写入数据库，保留7天数据
  - 自动清理：每次写入时自动清理7天前的旧记录
- **数据库版本升级 v7→v8** — 新增 `speed_history` 表（id, model_key, model_name, provider_id, ttft_ms, tps, total_ms, success, measured_at）

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`（versionCode=169, versionName=3.18.7-1）
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.6（正式发布）

### ✨ 新增
- **⏱ 定时测速倒计时显示** — 测速跑完一轮后，首页滑块下方显示 `⏱ 下一轮测速: MM:SS` 倒计时，归零自动重启测速
- **🏆 排行榜三行布局** — 每个测速完成项独立三行显示：
  - 第一行：`#排名 · P服务商ID · 模型名`（带选中标记🎯）
  - 第二行：`服务商名 · modelId`
  - 第三行：测速指标（`✅ TTFT=123ms TPS=45 总耗时=456ms` 或 `❌ 不可用`）

### 🔧 优化
- **手动点击测速重置定时器** — 手动点击测速按钮时，自动重置倒计时，避免等待上一轮剩余时间
- **测速开关绑定更直观** — 开关关闭时倒计时清除，开启时从零开始

### ✅ 验证
- 编译验证：`./gradlew assembleDebug` → `BUILD SUCCESSFUL`
- 安装验证：`pm install -r` → `Success`
- 签名：debug APK 使用 qitong.jks 签名，与 release 一致

---

## 🔄 v3.18.5（正式发布）

> 开发：adybag14-cyber（GitHub PR #3）

### 🐛 修复
- **服务商作用域模型排序选择修复** — 模型排行榜按服务商作用域隔离，避免跨服务商数据混淆，不同服务商下的同名模型作为独立模型处理。
- **同名模型不再串选** — 排行、测速缓存、健康状态、自动故障转移和强制选择统一使用 `providerId::modelId`，不同服务商下的 `Haven` 会作为两个独立模型处理。
- **旧缓存安全迁移** — 旧版只保存 `modelId` 的记录仅在全局唯一时迁移；遇到重名模型不再默认取第一个服务商。
- **首页排行可明确选择** — 每行显示 `#排行ID · P服务商ID · 模型名`，点击排行行时按该行的服务商和模型精确路由。
- **数字指令精确切换** — 按排行编号切换时保存完整服务商路由键，发送到上游的 `model` 字段仍保持真实模型 ID。
- **模型分组不再合并同名服务商** — 模型设置页按服务商数据库 ID 分组，并显示 `P服务商ID · 服务商名`。
- **恢复 Android 备份规则资源** — 恢复 Manifest 引用但上游最新提交中缺失的 `backup_rules.xml`，保证 APK 可正常构建。

### ✅ 验证
- Windows: `testDebugUnitTest`, `assembleDebug`, `lintDebug`
- 13 项 JVM 单元测试通过，其中 4 项覆盖重复模型名、旧缓存歧义和排行顺序。
- 新增 `ModelRouteKey.kt` 用于模型路由键管理。

---

## 🔄 v3.18.4（正式发布）

### ✨ 新增
- **⏱ 自动测速间隔可配置** — 首页测速排行榜新增滑块，5分钟~4小时自由调节，跑完一圈自动停，按设定时间再跑
- **🔔 通知栏正文精简** — 去掉展开通知中代理和流量中间的模型名行，只保留标题中的模型名

### 🐛 修复
- **通知栏正文不显示冗余模型名** — 展开通知不再出现重复的模型名行，更清爽

### 🔧 优化
- **测速不再一直跑** — 测速跑完一圈后自动停止，等待设定间隔时间后再重新跑一轮，手动点击测速也会重置定时器

---

## 🔄 v3.18.3（正式发布）

### 🐛 修复
- **通知栏模型名闪烁彻底修复** — `startForeground()` 改为首次初始化用，后续用 `NotificationManager.notify()` 轻量更新，不再重建通知
- **通知栏流量刷新不闪** — 内容无变化时直接跳过，不触发任何通知操作

### 🛠️ 优化
- **DEV_GUIDE.md 全面升级 v16** — 新增铁律0（开发前必读指南）、铁律8（工具编辑替代Vim）、版本号示例更新到3.18.x、新增备份目录规则、验证清单补充通知栏不闪烁+备份恢复验证、Release上传名带版本号
- **DEV_GUIDE.md 升级 v17** — 新增铁律12：每次发布前同步更新README.md和CHANGELOG.md；正式发布流程③更新README.md ④更新CHANGELOG.md
- **README.md 更新** — 版本号更新到v3.18.3，版本历史表新增v3.18.3和v3.18.2
- **备份目录迁移** — 从 `/sdcard/Download/QiTongGateway/` 迁移到 `/sdcard/Download/Operit/backup/qtkfbf/`，`getBackupDir()` 统一返回新路径
- **备份保留策略优化** — 从保留最近7份改为保留最近5天，`cleanupOldBackups(5)` 按时间戳清理超5天的旧备份

---

## 🔄 v3.18.2（正式发布）

### 🐛 修复
- **管理页重复了两个「隐藏多任务」** — 删除了Git冲突合并导致的重复卡片，仅保留自启管理卡片内的开关
- **同名模型在不同服务商下无法区分** — 聊天选模型时显示 `modelId · 服务商名`，一眼区分
- **Git冲突残留导致编译失败** — 清理了 `build.gradle.kts`、`GatewayService.kt`、`MainScreen.kt`、`MainActivity.kt`、`GatewayViewModel.kt` 共5个文件的冲突标记
- **通知栏闪烁** — `updateNotification()` 内容无变化时跳过重建
- **ViewModel编译错误** — `liveSessions` 的 `set(value)` 语法修正

### ✨ 新增
- **聊天选模型显示服务商名** — 同名模型一眼区分，不会选错

---

## 🔄 v3.18.1（测试版）

### 🐛 修复
- **技能回复暴露指令编码** — 查排行/查状态等回复不再显示【指令:600002】，全部自然语言输出
- **qtai-sj 选模型 Token 统计缺失** — 透传路径缺少 `modelId/providerId` 属性，统计页查不到模型用量
- **模型页按钮挤名字** — 操作按钮改到第二行，第一行只显示模型名+ID
- **技能管理页背景透明** — 全屏覆盖加 surface 背景色

### ✨ 新增
- **👻 隐藏多任务开关** — 管理页自启管理下新增开关，开启后APP不在最近任务显示
- **🔼 服务商长按排序** — 长按弹出上移/下移菜单，顺序写入数据库持久化
- **🗑️ 模型可删除** — 不需要/不可用的模型可直接删除
- **💾 全部设置可备份/恢复** — 备份数据升级到 v4，包含所有 SharedPreferences 配置
- **🏃 不等测速即可用** — 查排行/聊天/群聊选模型不再等测速完成，缓存数据直接可用
- **⏰ 测速开关持久化** — 关闭测速后重启APP不再自动启动

### 🔧 优化
- **模型按服务商排序** — 服务商拖动排序后，模型列表自动跟随
- **聊天选模型按排行排序** — 跑得快的排前面，未测速的排最后
- **群聊选模型按排行排序** — 同上
- **qtai-sj 脑子选择加回 RadioButton** — 当前选中的模型一目了然

---

## 🔄 v3.18.1（正式发布）

### 🙇 致歉
> 非常抱歉！上一个更新版本存在网关崩溃和500错误，影响了部分用户正常使用。本次已彻底修复，并恢复了模型双排布局等全部功能。感谢大家的耐心与包容！

### 🐛 修复
- **网关500错误** — 移除了破坏请求体的tools过滤正则，上游不再报"field Messages invalid"
- **通知栏模型名频繁闪烁** — 4处 `activeNodeName` 赋值均改为仅变化时更新，不再每秒刷新
- **sanitizeRequestBody 函数体被截断** — 已从备份恢复完整参数修正逻辑

### ✨ 新增（v3.18.1 功能补全）
- **模型页双排布局** — ModelCard 分两行显示（名称+ID / 操作按钮），按钮带文字标签
- **服务商按 orderIndex 排序** — 长按可上移/下移调整顺序
- **模型选择器按测速排行排序** — 跑得快的排前面，未测速的排最后
- **删除模型按钮** — 模型卡片支持直接删除模型
- **隐藏多任务开关** — 管理页新增「👻 隐藏多任务」选项
- **备份设置恢复** — 备份版本升级到v4，支持导出/导入全部设置配置
- **测速缓存实时更新** — PipelineSortedModelIds 在测速过程中同步更新，不等测完就能用
- **测速开关持久化** — 关闭测速后重启APP不再自动启动测速
- **查排行无数据友好提示** — 显示缓存数据或引导文案，不再直接报"暂无数据"

---

### 🐛 修复
- **首页测速列表遮挡模型名** — 改为双行布局，模型名独占一行，指标/状态第二行
- **定时备份开关开启后不生效** — 放宽约束(取消网络/电量要求)、KEEP策略防重复、启动时从持久化恢复调度
- **qtai-sj 测速状态异常** — 兼容非SSE完整JSON响应、30秒总超时兜底、TTFT=-1标记失败
- **全部测速完后首页不显示 qtai-sj 可用** — 新增独立 QtaiSjStatus 状态管理 + 状态卡片

### ✨ 新增
- **P1 双行排行卡片** — 排名+模型名独占一行，指标/状态清晰分离
- **P2 测试备份按钮** — 设置页新增「🧪 测试备份（10秒后执行）」按钮
- **P4 qtai-sj 状态卡片** — 首页显示「⏳测速中/✅可用→路由到xxx/❌暂无可用模型」
- **AutoBackupWorker 防重复调度** — 检查已调度状态，避免 REPLACE 重置24小时计时器

### 🔧 优化
- `ModelSpeedTester` 支持非SSE响应解析（兼容非流式API）
- 定时备份约束放宽：不要求网络、不要求电量
- `ExistingPeriodicWorkPolicy.KEEP` 保持已有调度，不重置
- 启动时从持久化恢复定时备份调度

---

## 🔄 v3.17.2（正式发布）

### ✨ 新增
- **📊 统计页「清空流量」按钮** — 点击清除总上传+总下载+持久化流量统计，与「清除数据」（Token用量）并列
- **🧹 `clearTotalTraffic()` 方法** — GatewayForegroundService 新增，同时清除通知栏+总统计+持久化

### 🐛 修复
- **统计页当前模型不刷新** — `activeNodeName` 改为 `LaunchedEffect` 轮询方式（2秒），Compose 实时感知变化
- **版本号统一** — 本地/远程/Release 全部统一为 3.17.2

---

## 🔄 v3.17.1（正式发布）

### 🆕 新增
- **🎯 三层技能路由器** — `SkillRouter.kt`，关键词匹配(Layer 1)→语义匹配(Layer 2)→LLM判断(Layer 3)，自然语言通杀全部技能
- **🔍 搜索技能** — `SearchSkill.kt`，SearXNG集成，智能判断是否需要联网搜索
- **🧑 人格系统升级** — 大五人格维度滑块（开放性/尽责性/外向性/宜人性/神经质/幽默感/共情力），管理页可调
- **💾 备份完善** — WorkManager定时自动备份（`AutoBackupWorker.kt`），应用启动时恢复调度
- **⚠️ 重置确认升级** — 需输入"确认重置"才能清空数据
- **📲 转发处理** — `ReceiveShareActivity.kt`，接收外部ACTION_SEND转发消息
- **🔄 应用启动恢复定时备份** — GatewayApplication.onCreate() 自动恢复WorkManager调度

### 🐛 修复
- **同名模型全选bug** — 排行榜强制选择用 `providerId::modelId` 精确匹配，不再一次选两个同名模型
- **模型分类恢复** — 改回按服务商分组，不是按 modelId 分组
- **统计页不显示模型** — 改用轮询方式同步 `activeNodeName`

### 🎯 三指标测速 + 能力标签 + 搜索 + 备份升级

#### 🆕 新增
- **⚡ 三指标测速** — TTFT（首字延迟）/ TPS（每秒token）/ 总耗时，OkHttp SSE流式精准采集
- **🏷️ 9维能力标签** — 🔧工具调用 👁️视觉 🧠深度思考 🎤语音输入 🔊语音输出 🎬视频 🎨图像生成 📐向量嵌入 ⚡实时对话
- **🔍 同名模型分组** — 按 modelId 分组，展开显示供应商子项，解决同名模型混淆
- **🔖 标签筛选** — FilterChip 过滤，快速找到支持特定能力的模型
- **🔍 SearXNG 搜索** — `/v1/search?q=xxx` 接口，自建搜索引擎零成本无限制
- **💾 备份升级** — GZIP压缩 + SHA256校验 + AES-256-GCM加密，.qtbk格式

#### 🐛 修复
- **ModelsScreen 花括号错乱** — 重构搜索+筛选+分组逻辑，代码结构清晰
- **备份文件过大** — GZIP压缩减少70%体积
- **备份无校验** — SHA256完整性校验，损坏文件拒绝导入

---

## 🔄 v3.14.0（正式发布）

### 🐛 修复

#### 🖼️ 图像生成接口修复
- **404 Not Found** — 请求体中 `model: "qtai-sj"` 未替换为真实模型ID，导致找不到模型
- **新增 `replaceModelInBody()`** — 统一替换请求体中的 model 字段
- **兜底机制** — 找不到匹配模型时用第一个已启用的模型

---

## 🔄 v3.13.0（正式发布）

### 🎯 綦小桐技能管理系统 + 连续对话模式

#### 🆕 新增
- **💬 连续对话模式** — 开启后所有消息自动走綦小桐大脑，无需喊前缀
- **📋 技能管理页面** — 独立全屏页面，内置技能只读展示，自定义技能完全管理
- **🧩 自定义技能** — 手动添加/编辑/删除，支持名称/描述/关键词/提示词
- **📥 Git导入技能** — 从 raw.githubusercontent.com 的 raw 链接导入技能 JSON 数组
- **🤖 綦小桐技能管理卡片** — 数据管理页新增，连续对话开关 + 管理技能按钮

#### 🐛 修复
- **技能管理页面Scaffold嵌套崩溃** — 移出到Box + Column，避免双Scaffold冲突
- **点击管理技能闪退** — `showSkillManagement` 移到 Scaffold 外部，与密钥管理页一致

---

## 🔄 v3.12.0（正式发布）

### 🛡️ 全面升级：崩溃捕获 + 自动更新 + 网关智能检测 + 搜索技能

#### 🆕 新增
- **💥 崩溃日志捕获** — 全局未捕获异常自动保存完整堆栈+设备信息到本地
- **📤 崩溃提交反馈** — 关于页面检测到崩溃日志时显示红色卡片，支持复制日志/提交GitHub Issues/清除
- **🔄 自动更新检查** — 关于页面新增检查更新卡片，自动查询GitHub最新Release并比较版本号
- **🔍 多搜平台集成** — 綦小桐技能池新增搜索技能（000001搜索引擎/000002搜图），调用DuckDuckGo API
- **🧠 网关状态智能检测** — ViewModel初始化时通过`ActivityManager.getRunningServices()`双重确认，进程被杀死后APP不再显示"停止网关"

#### 🐛 修复
- **后台进程被杀死后状态错误** — 显示"停止网关"实际服务已死 → 智能检测修正为false

---

## 🔄 v3.11.1（正式发布）

### 🐛 修复：请求体校验全面增强

| # | 场景 | 修复前 | 修复后 |
|---|------|--------|--------|
| 1 | **缺失 `messages` 字段** | ⏳ 挂起超时 | ✅ 400 标准错误 |
| 2 | **缺失 `model` 字段** | ❌ 500 空body | ✅ 400 标准错误 |
| 3 | **空body `{}`** | ❌ 500 空body | ✅ 400 标准错误 |
| 4 | **`messages` 不是数组** | ❌ 500 空body | ✅ 400 标准错误 |
| 5 | **空 `messages` 数组** | ✅ 已修 | ✅ 继续保留 |

### ✨ 改进
- **全面请求体校验** — 所有错误情况返回标准400 OpenAI JSON错误，绝不挂起
- **CORS 全覆盖** — 所有错误响应也带 `Access-Control-Allow-Origin: *`
- **`reasoning_content` 兼容** — `ignoreUnknownKeys=true` 已支持非标准字段

---

## 🔄 v3.11.0（正式发布）

### 🎯 修复：外部测试 6 个兼容性问题

| # | 问题 | 修复 |
|---|------|------|
| 1 | **CORS 跨域缺失** | 新增 `OPTIONS` 预检路由，所有响应加 `Access-Control-Allow-Origin: *` |
| 2 | **GET /v1/chat/completions 返回500** | 改为返回 400 标准 OpenAI 错误 `{"error":{"message":"...","code":400}}` |
| 3 | **空 messages 数组导致挂起** | 新增空 messages 检测，返回 400 `"messages array is empty"` |
| 4 | **500 错误响应体为空** | 统一使用 `openAIError()` 返回 JSON 格式错误体 |
| 5 | **非标准 stream 格式** | `ignoreUnknownKeys=true` 兼容 `reasoning_content` 等额外字段 |
| 6 | **路径不统一** | 新增 `POST /chat/completions`（不带 v1 前缀）兼容路径 |

### ✨ 其他改进
- **CORS 全覆盖** — `corsResponse()` 在 `proxyRequest` 开头调用，所有路由自动加 CORS 头
- **空 body 保护** — `call.receive<ByteArray>()` 加 try-catch，空 body 不崩溃
- **qtai-sj 全接口适配** — 所有 16 个接口均支持 `model: "qtai-sj"` 自动解析为当前活跃模型
- **群聊不喊前缀** — 开启群聊后直接走群聊引擎，无需喊綦小桐

---

## 🔄 v3.10.0（正式发布）

### 🚀 重大更新：完整 API 接口适配

网关现已完整支持 OpenAI / Claude / Gemini 三大原生格式，总计 **16 个接口**：

| 接口 | 路径 | 说明 |
|------|------|------|
| 模型列表 | GET `/v1/models` | ✅ |
| 对话补全 | POST `/v1/chat/completions` | ✅ |
| 文本补全 | POST `/v1/completions` | ✅ |
| Claude消息 | POST `/v1/messages` | ✅ |
| 嵌入向量 | POST `/v1/embeddings` | ✅ |
| 重排序 | POST `/v1/rerank` | ✅ |
| 内容审核 | POST `/v1/moderations` | ✅ |
| 文本转语音 | POST `/v1/audio/speech` | ✅ |
| 图像生成 | POST `/v1/images/generations` | ✅ |
| 视频生成 | POST `/v1/videos` | ✅ |
| 视频任务 | POST `/v1/video/generations` | ✅ |
| 视频状态 | GET `/v1/video/generations/{task_id}` | ✅ |
| Gemini生成 | POST `/v1beta/models/{model}:generateContent` | ✅ |
| 引擎嵌入 | POST `/v1/engines/{model}/embeddings` | ✅ |
| 实时语音 | WS `/v1/realtime` | ✅ |

### 🔑 新增：API 密钥管理系统
- **管理页新增「密钥管理」入口** — 独立全屏页面
- **添加/删除/编辑密钥** — 每把钥匙可单独控制：
  - 启用/禁用
  - 备注标签
  - 限制可访问的模型列表
  - qtai-sj 独立访问权限开关
- **本地免密钥** — localhost/127.0.0.1/192.168.* 自动放行
- **密钥可备份** — 纳入备份/恢复系统，恢复时自动清空旧密钥导入新密钥

### ✨ 其他新功能
- **启动权限检查** — 打开APP自动检测通知权限、电池优化、唤醒保活
- **自启网关状态恢复** — 进程重建时恢复上次网关运行状态
- **群聊不喊前缀** — 开启群聊后直接走群聊引擎，无需喊綦小桐

### 🐛 修复
- **群聊开关自动回弹** — 不再因无参与者自动关闭
- **后台关屏掉线** — WakeLock + AlarmManager 双保活
- **自启网关状态恢复** — `Application.onCreate()` 阶段同步标记 `isServiceRunning`
- **首页换行符** — `\\n` → `\n`，快速上手说明正常显示
- **人格设定开关** — 实时读取配置，避免 stale 数据
- **WebSocket 闪退** — 修复 `WebSockets` 插件未安装导致的崩溃

### 📋 其他
- 所有接口均支持 `model: "qtai-sj"` 自动解析为当前活跃模型
- 所有接口均经过 API 密钥验证 + 流量统计 + 访问日志
- 多语言适配
- 添加服务商时支持自定义 API 路径（对话接口/模型列表接口）
- DEV_GUIDE.md 新增铁律11（发布不泄漏本地凭证）
- 清理 Git 历史中的敏感文件

## 🔄 v3.9.2（正式发布）

### 🐛 核心修复

#### 🧠 大脑流式修复
- **大脑 stream=true 返回空** — 修复大脑路径 stream=true 时 SSE 流解析失败导致返回空内容的问题
- **SSE 流解析** — 大脑路径新增 `data: {}` 逐行解析，正确提取 `delta.content`
- **usage 统计** — stream 模式下从 SSE chunk 中提取 usage 数据

#### 🔄 qtai-sj 透传优化
- **参数修正** — qtai-sj 透传路径增加 `sanitizeRequestBody()` 参数校验
- **model 替换** — 改用正则只替换第一个 model 字段，避免全局替换损坏 JSON
- **persona 注入** — 透传路径支持可选人格注入，与正常模型路径对齐

#### 📋 其他
- 备份文件清理（`.bak` 文件）

---

## 🔄 v3.9.1（正式发布）

> 开发：Adybag14-赛博（GitHub PR #2）

### 🌐 多语言修复

#### 🔧 修复（由 Adybag14-赛博 开发）
- **英文回退机制修复** — 切换到英文或其他非中文语言后，多个页面、通知、状态消息和内置AI提示仍显示中文的问题已修复
- **UI页面本地化** — 聊天、数据管理、首页、抓包、设置、统计等页面补充英文显示
- **通知与状态跟随语言** — 服务通知、群聊、思考引导、运行时状态和内置默认名称会跟随当前语言
- **非中文语言回退改进** — 缺少专用翻译时回退到英文，不再回退到简体中文
- **用户内容保护** — 保留用户自定义名称和内容，不会误翻译
- **minSdk 24 兼容** — 用 `Calendar` 替代 API 26 的 `LocalDateTime`，兼容 minSdk 24

#### 🧪 测试覆盖
- 新增单元测试：语言回退、双向状态翻译和自定义内容保护
- Android API 35 模拟器验证：英文→简体中文→English 切换通过
- 最终英文界面无可见中文文本节点

#### 📋 其他
- Lint 报告清理：移除 `LocalDateTime` API 26 警告
- 已知：通知/前台服务代码中仍有 5 个 `NewApi` 警告（非本次改动引入）

---

## 🔄 v3.9.0（正式发布）

### 🐛 核心修复

#### 通知栏流量统计
- **`resetNotificationTraffic()` 位置修复** — 从 proxyRequest 中的上传计数后调用改为最开头（所有计数之前），避免刚记的上传被清零
  - v3.9.0-1 修复：当前会话上传永远为 0 的问题
- **流式路径 `totalDownloadBytes` 缺失** — `pipeStreamResponse` 流式路径只更新通知栏下载，忘了同时更新总下载统计
  - v3.9.0-1 修复：总下载统计不增长

#### 模型使用统计
- **透传路径缺 `recordModelUsage()`** — qtai-sj无前缀透传路径转发后没有调用 `recordModelUsage(finalTarget.modelId)`，统计页"按模型统计(Top 10)"漏记
  - v3.9.0-2 修复：转发真实模型不再漏统计

#### 大脑直连
- **自建 OkHttpClient 不走代理** — 大脑(qtai-sj)路径自建了全新的 OkHttpClient（无代理配置），完全绕过 UpstreamClient 代理系统
  - v3.8.9-4 修复：改用 `UpstreamClient.getDirectClient()` 直连

#### 多语言
- **TranslationManager 新增 ~50 个翻译键** — 底部导航标题、首页网关状态/端口/局域网/服务商管理（添加/编辑/搜索）/模型别名编辑等文字全部可翻译
- **测试覆盖** — 已接入底部导航、顶部标题、首页卡片等位置
### 🧠 技能编码参数传递 + 前缀无空格匹配 + 兜底fallback修复

#### 🚀 新增
- **技能编码支持参数传递** — `【指令:200001:1】`格式，大脑可直接传模型编号/名称
- **200001/200002/100001支持参数执行** — 按编号切模型、按名称模糊匹配、单次测速
- **兜底fallback机制** — 大脑未输出编码时走旧式硬指令匹配，不遗漏任何指令

#### 🔧 修复
- **前缀无空格匹配修复** — `"綦小桐你多大了"`不带空格也能触发大脑
- **群聊空参与者自动关闭** — 防止阻塞大脑路径
- **技能执行结果直接拼入回复** — 大脑输出编码后系统执行并返回结果
- **WakeLock保活** — 添加`PARTIAL_WAKE_LOCK`防止后台掉线

#### 🧪 测试版迭代
- v3.8.9-1（code 115）— WakeLock保活 + 群聊修复 + 技能结果拼入
- v3.8.9-2（code 116）— 参数传递 + 兜底fallback
- v3.8.9-3（code 117）— 前缀无空格匹配修复

---

## 🔄 v3.8.8（正式发布）
### 🧠 人格系统注入大脑 + 当前模型同步

#### 🔧 修复
- **人格信息注入大脑Prompt** — 管理页设定的人格信息（名字/年龄/性格/背景）现在会同步给大脑，问"几岁了"大脑能答
- **当前活动模型同步大脑** — 大脑知道当前活动的真实模型名称，问"当前啥模型"能正确回答

#### 📋 其他
- 代码结构完整，花括号平衡 427/427
- 严格按DEV_GUIDE.md对照备份法开发

---

## 🔄 v3.8.7（正式发布 / 最终版）
### 🧠 綦小桐大脑调度系统 — 技能编码版
#### 🌟 核心架构重构
- **大脑调度取代关键词匹配** — 喊綦小桐后直接进大脑理解，大脑从技能池选最合适的技能执行，不再靠"关键词=动作"死匹配
- **52个技能全覆盖** — 测速/模型切换/网关控制/代理/数据/查询/导航/服务商管理/高级功能，整个APP全可控
- **技能编码系统** — 每个技能有唯一6位编码（如600002=查排行），对外完全不可见，大脑内部分配

#### 💡 智能调度逻辑
- 用户自然语言表达 → 大脑理解语义 → 大脑选择编码技能 → 系统执行 → 大脑组织回复
- 同一件事多种说法都能命中（"排行""哪个最快""排名"→600002）
- 新增功能只需往技能池加编码，不用改匹配规则

#### 🔧 最终修复
- **大脑检测后跳过硬匹配** — 有脑子时走if/else分支直接进大脑，不再执行旧式`parseCommand`
- **大脑Prompt注入技能表** — 大脑知道全部52个技能编码，回复时附带【指令:编码】
- **指令执行改用技能编码** — `extractSkillCodes`+`executeByCode`取代`parseCommand`+`execute`

#### 📊 通知栏流量统计升级
- **双轨制显示** — 通知栏同时显示"当前会话流量（可重置）"和"总统计（持久化）"
- **会话超时自动清零** — 所有会话过期时自动清空通知栏流量

#### 💾 全模型统计→数据库
- TokenUsage表新增 `upload_bytes`/`download_bytes` 字段
- 每次请求记录上传/下载字节到Room数据库
- 数据库迁移6→7自动加列，不丢数据

#### 📋 其他改进
- 通知栏和统计页同步显示总流量
- 旧式硬指令匹配保留（无脑子模型时兼容）
- 调试日志增强（技能执行记录）

---

## 🔄 v3.8.6（正式发布）
### 🐛 修复
- **通知栏切换模型不显示** — 透传路径增加 `activeNodeName` 同步和 `resetNotificationTraffic()` 调用，确保通知栏正确显示当前模型名
- **qtai-sj无前缀透传无回应** — 透明透传路径增加 `finalTarget` 三级兜底（排行榜→activeNodeName→任意已启用模型），全部模型不可用时返回503 JSON错误而非静默失败

### ✨ 新功能
- **会话延迟断开（自适应）** — 每个API会话按闲置超时自动清理，超时时间根据最近5次请求平均延迟自适应调节（基数30秒+延迟×2/1000，范围10-120秒），清理协程每10秒扫描过期会话

### 🛠️ 技术改进
- 新增 `sessionLastActive`/`sessionLatencyHistory` 双Map追踪会话活跃时间和历史延迟
- 新增 `getAdaptiveTimeout()` 自适应超时计算函数
- 新增 `cleanupExpiredSessions()` 定期清理协程
- 所有模型不可用时返回503 JSON错误而非静默丢弃

---

## 🔄 v3.8.5（正式发布）
### 🐛 修复
- **群聊选模型弹窗列表跳动** — 弹窗打开时使用 `remember` 快照数据（`viewModel.enabledModels.value` + `pipelineSortedModelIds.toList()`），避免测速排行榜实时刷新导致勾选位置不断跳动

---

## 🔄 v3.8.4（正式发布）
### ✨ 新功能
- **通知栏流量统计策略优化** — 软件重启或切换模型时，通知栏流量清零重新累计（按会话/按模型）；APP内存储统计保持不变（持久化不重置）
- **群聊模式改进** — 选模型方式从手动输入模型ID改为读取测速排行榜弹窗勾选添加，参与模型+总结模型均支持排行榜排序显示
- **清理旧APK文件** — `/sdcard/Download/` 中的38个旧版本APK已清理，仅保留最新版

### 🛠️ 技术改进
- 新增 `totalUploadBytes`/`totalDownloadBytes` 持久化总统计字段，与 `trafficUploadBytes`/`trafficDownloadBytes`（通知栏可重置）分离
- 新增 `resetNotificationTraffic()` 方法，切换模型时自动重置通知栏流量
- 流量统计双轨制：上传/下载均同时计入通知栏 + 总统计

## 🔄 v3.8.0（正式发布）
### 🚀 多模态+思考引导+群聊模式+全模型统计+短ID恢复
- 🆕 **多模态支持（图片→自动切视觉模型）** — 检测请求含 image_url 时，自动切换至支持视觉的模型
- 🆕 **思考引导可配置** — 管理页新增「🧠 思考引导」卡片，开关+深度选择（关闭/轻度/深度），脑子回复前自动注入思考 prompt
- 🆕 **群聊模式（虚拟沙箱+AI互聊+总结）** — 用户选择N个模型+1个总结者，发消息→AI依次发言→总结者输出结论，AI之间用 [@名称] 互相引用
- 🆕 **全模型流量统计统一入口** — `proxyRequest` 开头统一计 `trafficUploadBytes`，去重6处冗余计费
- 🆕 **流量统计持久化** — 每10秒自动保存到 SharedPreferences，重启不再清零
- 🆕 **统计页显示当前活跃模型** — 网关流量卡片新增 🧠 当前模型行
- 🔧 **恢复短ID匹配** — qtai-sj 透传路径支持完整前缀和短ID两种格式
- 🔧 **刀6修复** — 脑子逻辑加 `actualCmd.isNotBlank()` 保护，无前缀不走脑子
- 🔧 **刀4+刀8修复** — 脑子 catch 返回502错误，不再静默空转
- 🔧 **刀9修复** — brainBody 的 `stream` 参数透传，支持流式
### 🚀 qtai-sj无前缀转发修复 + 通知栏模型兼容
- 🆕 **修复qtai-sj无前缀转发模型错误** — 有前缀脑子回复后不再覆盖 activeNodeName，确保无前缀转发走用户选中的真实模型（如deepseek-v4-flash）
- 🆕 **统一ViewModel转发逻辑** — GatewayViewModel中qtai-sj路径均改用 activeNodeName 替代虚拟模型ID，避免查库失败
- 🆕 **lastRealModel备份机制** — 用户切换qtai-sj时自动保存上一个真实模型，防止丢失

## 🔄 v3.7.6（正式发布）
### 🚀 qtai-sj无前缀转发修复 + 超时优化
- 🆕 **修复qtai-sj无前缀不回复** — 选qtai-sj不喊綦小桐时，用 `activeNodeName`（已切换的真实模型）转发上游
- 🆕 **升级MAX_RETRIES 3→5** — 故障转移重试加多，减少500错误
- 🆕 **脑子超时30s/60s** — 大模型推理慢时不会卡死了
- 🔧 **脑子回复后强制return** — 避免脑子回复后继续走透传导致异常
- 🔧 `forced == "qtai-sj"` 时不再查数据库，改用 `activeNodeName` 正确找真实模型

## 🔄 v3.7.5（已废弃）
### 🚀 修复总输入始终为0 + 补全统计覆盖
- 🆕 **硬指令路径补总输入** — `綦小桐 切换xxx` 等工具指令现在正确累加 `trafficUploadBytes`
- 🆕 **硬指令路径补模型名** — 工具指令执行后通知栏显示 `activeNodeName`
- 🔧 **全路径统计审计** — 确认5条路径全部覆盖：硬指令/脑子/首选模型/故障转移/非chat

## 🔄 v3.7.3（正式发布）
### 🔥 qtai-sj统计修复 + 通知栏实时更新
- 🆕 **通知栏同步模型切换** — 【指令:xxx】切换模型时，`activeNodeName` 立即更新，通知栏实时显示当前模型
- 🆕 **qtai-sj Token统计补全** — 脑子模型返回的 `usage` 正确累加 `tokenPromptInput`/`tokenCompletionOutput`
- 🆕 **qtai-sj记忆绑定** — 脑子回复内容同步写入 `BrainMemoryManager`（用户/AI 对话记忆）
- 🔧 修复 v3.6.8 引入的问题：qtai-sj 路径跳过了数据统计和记忆写入

## 🔄 v3.7.2（正式发布）
### 🛡️ 代码审查全面修复 + API密钥验证 + 访问日志
- 🆕 **API密钥验证** — `validateApiKey()` 拦截器，可在管理页开关，白名单列表管理
- 🆕 **访问日志系统** — 环形缓冲区 1000 条，记录 IP/方法/路径/模型/状态/耗时
- 🆕 **`/v1/logs` 端点** — 查看实时访问日志
- 🆕 **健康检查全面完善** — 返回 version/uptime/模型数/日志数/API密钥状态 等详情
- 🎯 **模型切换优先级修复** — 精确匹配→数字→关键词模糊搜索排行榜，不再乱跳到简写
- 📝 **多模态文本提取统一** — `extractTextContent()` 统一处理字符串/数组格式
- 💰 **Token统计透传** — 脑子模型返回真实usage，工具指令估算prompt_tokens
- 🔑 **会话key精准** — 用完整key的hashCode，不再前20位冲突
- 🖼️ **qtai-sj图片请求自动路由** — 检测图片请求自动选🔁视觉模型
- 🚫 **无可用模型时返回503+JSON** — 不再静默500
- 🔧 全局异常处理统一返回JSON错误体

## 🔄 v3.7.1（正式发布）
### 🐛 豆包调试报告6项修复
- 🆕 **SSE格式标准化** — 所有chunk统一加 `data:` 前缀，首个chunk不遗漏
- 🆕 **500错误统一JSON响应体** — `openAIError()` 返回标准JSON格式 `{"error":{"message":"..."}}`
- 🆕 **无关键词500错误兜底** — 故障转移 + 503明确错误体
- 🆕 **多模态消息格式修复** — content为数组时正确解析提取文本
- 🆕 **Token统计正确透传** — 流式/非流式均透传 `completion_tokens`
- 🆕 **健康检查增强** — 返回 version/port/models_count/running 等详细状态
- 🔧 模型切换持久化修复

## 🔄 v3.7.0（正式发布）
### 🧑 人格名称全程脑子处理，自由对话智能体
- 🆕 **自由思考+回复** — 喊"綦小桐"后脑子自己回复，不透传
- 🆕 **自然语言理解** — 支持"你有几块糖"等日常对话
- 🆕 **指令与聊天一体化** — 脑子可同时处理指令（`【指令:xxx】`）和自由聊天
- 🆕 **智能判断** — 脑子自己决定是否需要转发上游模型
- 🔧 temperature 0.01→0.7，max_tokens 200→500
- 🔧 不再输出JSON指令格式，改为自然语言+指令标记

## 🔄 v3.6.9（正式发布）
### 🏗️ 进程树重构——拆分GatewayScheduler调度层
- 🆕 **GatewayScheduler 单例** — 从 GatewayService 拆出独立调度层
- 🆕 **超预索引** — 启动时全量预排序缓存
- 🆕 **staging原子操作** — snapshot→commit→rollback
- 🆕 **降级日志** — 9种原因不静默
- 🆕 **并行热槽组** — async+awaitAll 真并发热探测
- 🔧 路由层不再直接管理模型调度

## 🔄 v3.6.8（正式发布）
### ⚡ qtai-sj透传转发修复
- 🆕 **脑子说chat后直接透传** — 不走复杂路由（模型排序/记忆/人格）
- 🔧 消除卡顿和断连问题
- 🔧 qtai-sj流式输出优化

## 🔄 v3.6.7（正式发布）
### ⚡ SSE流式卡顿修复 + 指定模型切换
- 🆕 **SSE流式一次性输出** — 取消逐字 delay(20)，消除卡顿
- 🆕 **指定模型切换修复** — regex升级支持 `/` 字符
- 🔧 故障转移 MAX_RETRIES 5→3
- 🔧 脑子 max_tokens 200→300
- 🔧 删除文字扫描误设强制模型逻辑

## 🔄 v3.6.6（正式发布）
### 🧠 全智能思考 + 模型能力标记
- 🆕 **模型能力标记注入脑子** — 排行榜显示 🎨图片/🛠️工具/👁️视觉/💬聊天 标记
- 🆕 **根据能力标记推荐** — 脑子只推荐有对应能力的模型（如图片需求→只选🎨）
- 🆕 **文字兜底提取** — 脑子输出自然语言时，自动扫描文字中模型ID/名称并切换
- 🆕 **非chat路径修复** — `/v1/images/generations` 根据model字段找正确服务商
- 🔧 brainPrompt升级为JSON模式+示例，max_tokens提升到200，temperature=0.01
- 🔧 脑子返回文字时自动匹配排行榜模型并强制切换

---

## 🔄 v3.6.5（正式发布）
### 🧠 全智能思考系统
- 🆕 **脑子带排行榜分析** — brainPrompt注入完整排行榜数据
- 🆕 **智能推荐模型** — 脑子根据模型名称分析能力（图片/视频/代码等），自动推荐并切换
- 🆕 **forceModel脑子解析** — 脑子返回的JSON中提取params.modelId自动切换
- 🆕 **全自动判断** — 用户说"找能生成图片的模型"，脑子自己分析排行榜并切换

### 🔧 优化
- 🔧 brainPrompt 升级为完整智能助手，不再仅限于指令判断
- 🔧 排行榜数据实时注入脑子模型，让脑子知道全部模型信息

---

## 🔄 v3.6.4
### 🧠 大脑记忆注入网关
- 🆕 **buildPersonaPrompt输出记忆完整内容** — 不只是标题
- 🆕 **getSubconscious补充短期记忆** — 不足5条时自动补最近记忆
- 🆕 **网关转发注入记忆+人格** — 上游模型知道你在聊什么

---

## 🔄 v3.6.3
### 🔢 排行编号+当前模型显示
- 🆕 **排行带编号** — 綦小桐 排行 返回编号列表
- 🆕 **编号切换** — 回复数字直接切到对应模型
- 🆕 **查询当前模型** — 綦小桐 当前模型
- 🆕 **首页显示AI模型** — 强制选择上方显示当前模型
- 🔔 **通知栏联动** — 切换模型时日志显示

---

## 🔄 v3.6.2
### ✅ 指令系统调试通过
- 🆕 全面测试通过：硬指令、前缀、脑子模型全部正常

---

## 🔄 v3.6.1
### 🧑 人格名称动态绑定
- 🆕 管理页人格名称自动同步到前缀系统
- 🆕 Toast提示替代Snackbar
- 🆕 切换指定模型ID修复

---

## 🔄 v3.6.0
### 🔥 前缀指令系统
- 🆕 必须加綦小桐/qtai-sj/XiaoTong/自定义人格名才响应
- 🆕 不加前缀直接走正常路由
### 🧠 新增：记忆大脑系统
- 🆕 **BrainMemoryManager** — 独立记忆系统，SharedPreferences存储，不升级数据库（v5不变）
- 🆕 **三级记忆架构** — 短期记忆 → 自动升级为长期记忆 → 潜意识影响行为
- 🆕 **情感感知** — 自动检测 happy/sad/angry/surprised/neutral 情感标签
- 🆕 **重要性评分** — 自动计算0-10分，关键词+长度加权
- 🆕 **保存模式** — 频繁/正常/偶尔三种模式控制记忆密度
- 🆕 **记忆管理UI** — 管理页完整卡片：展开列表、搜索、编辑、删除、情感选择、重要性设置

### 🌐 语言切换修复
- 🔧 **AppCompatDelegate** — 改用 `setApplicationLocales()` 替代手动 `updateConfiguration`
- 🔧 **MainActivity** — 继承 `AppCompatActivity`，切换语言后系统自动 recreate
- 🔧 **appcompat:1.7.0** — 新增依赖

### 🔌 模型能力标记
- 🆕 **ModelCapabilityManager** — SharedPreferences 存储模型能力（supportsTools/supportsVision/supportsImageGen）
- 🆕 **probeModel()** — 测速结束后自动发探针检测模型能力
- 🆕 **自动切换** — 发送消息时能力不匹配自动切换到排行榜下一个支持该能力的模型

### 🔧 修复
- 🐛 **语言切换UI不刷新** — StateFlow响应式 + AppCompatDelegate 系统级切换
- 🐛 **备份EPERM权限** — Android 10+ 改用 MediaStore 方式写入
- 🐛 **Factory冲突** — `Icons.Default.Factory` 和 `GatewayViewModel.Factory` 重名修复

### 📦 其他
- 数据库保持 v5 未升级
- 全部新功能通过 SharedPreferences / 内存实现

---

## 🔄 v3.4.1
### ✨ 新增
- 🆕 **手动强制切换模型** — 排行榜上点击任意模型，立即强制切换到该模型
- 🆕 **📡 实时会话跑马灯** — 首页显示网关实时调用流，带时间戳，从右向左滚动
- 🆕 **歌词式会话流** — 请求一来显示「📤 发送」，回复了显示「📥 回复」，实时更新
- 🆕 **用户消息提取** — 跑马灯显示用户发送的原文（不是JSON），普通人也能看懂
- 🆕 **官方QQ群** — 用户交流群：`1007488535`

### 🔧 修复
- 🐛 **模型页测速空白回复** — 解析返回内容确认有回复，空白=失败
- 🐛 **首页自动测速同样问题** — 排行榜正确显示✅/❌
- 🐛 **跑马灯UI缺失** — 恢复滚动动画，每条错落有致

### 🔄 重构
- 🔄 **排行榜可点击** — 点排行项强制切换，再点取消
- 🔄 **实时会话全链路** — 请求→发送→回复，完整生命周期显示

---

## 🔄 v3.4.0
### ✨ 新增
- 🆕 **聊天室输入框上方思考小字** — AI回复时显示"💭 AI 正在思考..."
- 🆕 **消息操作菜单** — 点击消息气泡弹出操作按钮
- 📋 **消息长按复制** — 长按任意消息自动复制到剪贴板
- ✏️ **用户消息编辑重发** — 编辑后保存并自动重新发送
- 🔄 **用户消息重发** — 一键将内容填入输入框重新发送
- 📤 **系统分享** — 通过系统分享菜单分享消息内容
- 🔄 **AI消息重生成** — 删除最后一条AI消息并自动重新发送
- 💡 **消息时间戳显示** — 每条消息底部显示 HH:mm 时间

### 🔧 修复
- 🐛 **自动故障转移初始化联动** — 启动时自动检测故障转移状态并启动测速，不再需要关/开才生效
- 🐛 **聊天室qtai-sj请求失败** — 改为通过本地网关转发，网关自动选最优模型
- 🐛 **AI返回过快卡闪退** — 优化流式消息更新机制，分离编辑模式与消息列表
- 🐛 **空响应/空白内容触发故障转移** — 上游返回空body或空choices时自动切换模型

### 🔄 重构
- 🔄 **qtai-sj → 🔄 自动化切换** — 全项目名称统一替换
- 🔄 **ModelCard 开关绑定** — 自动化切换模型开关直接绑定独立状态
- 🔄 **故障转移与测速联动** — 开启故障转移自动启动测速，关闭自动停止
---
## 🔄 v3.3.6
### 🐛 Bug修复
- 🐛 `markModelSuccess`传真实延迟而非0（正确记录最快模型）
- 🔧 usage正则`[^}]+`→`[^{}]+`避免嵌套花括号截断
- ⚡ traffic统计`var`→`AtomicLong`（多线程并发不丢数）
- 💰 故障转移探活`max_tokens=3`→`1`（节省API配额）
- 🔳 通知栏点击不新开窗口（singleTask）
- 📊 流水线排行榜Activity重建不丢失（包级全局变量）
### ✨ 新增
- ⚡ **綦桐AI测速虚拟模型（qtai-sj）** — 模型页/聊天/网关三端同步显示
- 🏆 **模型页新增「⚡ 最佳模型同步」分组** — qtai-sj独立显示
- 🌐 **网关`/v1/models`返回qtai-sj** — 第三方APP也可选qtai-sj
- 🎯 **qtai-sj独立于autoFailover** — 不管开关状态，永远走排行榜最快模型
- 🤝 **用户模型永远优先**（失败后才按排行切换）
- 📊 **排行榜始终显示**（不管测速中还是停止）
- 💾 **代理测速走代理**（代理开启时自动走代理）

---
## 🔄 v3.3.5
### ⚡ 优化
- ⚡ 流式输出优化（边读边写，消除卡顿）
- 🧠 会话级模型记忆（同一会话优先用上次成功的模型）
- 🎯 请求模型优先（用户选的模型永远放第一位）
- 🔄 通知栏实时显示模型名（标题+正文）
- 🚀 通知栏更新频率 3s→1s

---

## 🔄 v3.3.1
### 🔧 修复
- ❌ 代理开关异常修复（开关交互、状态同步）
- ❌ 测速逻辑优化（先测海外，不通再测国内）
- ❌ 代理节点导入解析全面精简优化
- ❌ 非代理协议无效分支清理

---

## 🔄 v3.3.0
### 🆕 新增
- **🌐 多语言系统** — 支持15种语言（中文/英文/日文/韩文/法文/德文/西班牙文/俄文/葡文/越南文/泰文/阿拉伯文/印地文/印尼文）
- **🔄 语言自动跟随** — 自动检测手机系统语言，开启后无缝切换
- **👆 手动语言切换** — 管理页新增「🌐 语言设置」卡片，可自由选择15种语言
- **🧠 翻译管理器** — 全局翻译引擎 `TranslationManager` + 快捷函数 `tr(key)`
- **🔧 最优模型记忆 + 4xx/5xx故障转移** — 前序更新整合

### ⚡ 优化
- 底部导航、首页、故障转移、管理页等多处文本已接入多语言

---

## 🔄 v3.2.3
### 🆕 新增
- **🧠 最优模型记忆** — 响应最快的模型自动记住（5分钟缓存），下次请求直接走最优模型
- **🔄 4xx/5xx 触发故障转移** — 上游返回 400/500 等错误时自动切换模型
- **⚡ 流式错误也转移** — 流式请求 4xx/5xx 同样触发故障转移

### 🔧 修复
- ❌ 上游报 `400 temperature invalid` 但不切换模型 → ✅ 自动抛异常切下一个模型
- ❌ 故障转移每次从头试 → ✅ 记住最快的模型，直接优先使用
- ❌ 第三方 APP 参数越界导致重试循环 → ✅ 修正后转发 + 出错直接切

---

## 🔄 v3.2.2
### 🆕 新增
- **🛡️ 请求体参数自动修正** — 自动修正 `temperature`（截取到 [0,2)）、`top_p`、`presence_penalty`、`frequency_penalty`、`max_tokens` 等越界参数
- **🧹 API 兼容性增强** — temperature 设为 2.5 等越界值不再报 400，自动修正为安全值

### 🔧 修复
- ❌ 上游 API 报 `Temperature invalid, should be in [0.0, 2.0)` → ✅ 自动截取到 `1.999`
- ❌ 第三方 APP 发送越界参数导致重试循环 → ✅ 修正后再转发

---

## 🔄 v3.2.1
### 🆕 新增
- **🧠 智能故障转移完全体** — 开启自动切换后，后台并发测速所有启用模型（5秒超时），按响应速度排序
- **⚡ 模型健康缓存** — 测速结果缓存60秒，**最快的模型优先使用**，失败的自动标记不可用
- **🔄 逐级切换** — 一个模型失败→标记为不健康→立即尝试下一个最快模型→直到有模型成功返回
- **🔍 后台自动刷新** — 每个请求触发时检查缓存是否过期，过期自动刷新测速数据

### ⚡ 优化
- **🧵 彻底修复阻塞 IO** — 所有 OkHttp 阻塞调用用 `withContext(Dispatchers.IO)` 切到 IO 线程池
- **🚫 去除 runBlocking** — Ktor 路由 handler 直接调用 suspend 函数，不阻塞 CIO 事件循环
- **📦 流式全量读取** — pipeStreamResponse 一次性读完上游响应再写回，避免 IO 线程阻塞写操作

### 🔧 修复
- ❌ OkHttp execute() 阻塞 Ktor CIO 事件循环 → ✅ withContext(Dispatchers.IO) 异步执行
- ❌ pipeStreamResponse 内 input.read() 阻塞写响应 → ✅ 全量读取后一次写入
- ❌ response.body?.bytes() 在 CIO 线程阻塞 → ✅ 全部在 IO 线程执行

---

## 🔄 v3.2.0
### 🆕 新增
- **🏠 根路径响应** — `GET /` 返回 JSON 状态信息，替代 404 空白，APP 不再报错
- **🔄 故障转移全面修复** — HTTP 请求失败时正确抛出异常，触发自动切换模型
- **⚡ 流式请求前置** — HTTP 请求移到 `respondBytesWriter` 外执行，失败才能触发故障转移
- **🔍 开启时自动检测** — 自动故障转移开启后，按服务商+模型启用状态智能选择候选模型

### 🔧 修复
- ❌ `http://localhost:8889/` 返回空白 404 → ✅ 返回 `{"service":"qitong-ai-gateway","version":"3.2.0","status":"running"}`
- ❌ pipeNormalResponse 异常被吞掉（catch 写错误响应不 re-throw）→ ✅ 抛出异常让 proxyRequest 捕获重试
- ❌ pipeStreamResponse HTTP 请求在 respondBytesWriter 内部执行（失败无法触发故障转移）→ ✅ 移到外部执行
- ❌ 故障转移永远不会触发 → ✅ 现在请求失败自动切换下一个模型，最多试5次

---


## 🔄 v3.0.1
### 🔧 修复
- ❌ 通知栏清零导致网关逻辑中断 — 流量满9秒无变化就归零，大模型思考中被打断
- ✅ **动态累计模式** — 像手机流量一样只增不减，永不归零！加 🟢传输中/⚪空闲 指示灯

---

## 🔄 v3.0.0
### 🆕 新增
- **内置网关抓包工具** — 管理页「网关抓包」卡片，实时记录请求/响应日志（含输入输出流量）
- **备份全面覆盖** — 新增 `代理列表` + `网关端口` 的备份与恢复

### 🔧 修复
- ❌ 网关长流式断开（`callTimeout(600s)` 限制）→ ✅ `callTimeout(0)` + `readTimeout(0)` 无上限
- ❌ OkHttp 无连接池 → ✅ `ConnectionPool(5, 30s)` 连接复用加速
- ❌ 抓包清空按钮 → ✅ 真清空（`clearDebugLogs()` 调用 clear）
- ❌ 抓包按钮颜色不变 → ✅ `debugMode` 改为 StateFlow，Compose 响应式变化

---

## 🔄 v2.6.1
### ⚡ 性能优化
- **网关流式转发提速** — 取消每块 `decodeToString`，改用 `ByteArrayOutputStream` 累积原始字节，流结束后只解码一次
- **去冗余 `runBlocking`** — 流式 usage 解析直接调用 suspend DAO，不再额外包一层

### 🗂️ 备份页面重构
- **合并为一个卡片** — 删除重复的「文件备份」「导入备份」独立卡片，整合到「备份 & 恢复」中
- **定时自动备份** — 新增 ⏰ 开关 + 时间设置（小时/分钟），可设置每天指定时间自动备份到 Downloads
- **布局精简** — 一键恢复、立即备份、定时开关都在一个卡片内完成

---

## 🔄 v2.6.0
### 🆕 新增
- **代理服务商单选互斥** — 开启一个代理时，其他代理自动禁用
- **按模型粒度控制代理** — 模型卡片新增 🔄/🔗 按钮，可单独设置每个模型是否走代理
- **UpstreamClient 直连客户端** — 新增 `getDirectClient()` / `getClientForModel(useProxy)`，不走代理的模型请求直连

### 🔧 修复
- ❌ 代理开关未互斥（开启一个后另一个还是开启状态）
- ✅ 开启一个代理时，自动关闭其他所有代理并持久化

### 🗄️ 数据库
- AiModel 新增 `use_proxy` 字段（默认 true）
- 数据库迁移 v4→v5：添加 `use_proxy` 列

---

## 🔄 v2.5.1
### 🆕 新增
- **模型别名输出修复** — 网关`/v1/models`保持`id`为原始`modelId`不变（**防止第三方客户端调API失败**），`display_name`展示别名，`custom_alias`字段单独返回

### 🔧 修复
- ❌ v2.5.0 误将`id`字段改为别名 → 第三方客户端用`id`调接口找不到模型
- ✅ 恢复`id`保留原始modelId，别名仅影响`display_name`和`custom_alias`展示

---

## 🔄 v2.5.0
### 🆕 新增
- **智能测速** — 同时并发测试百度和谷歌：谷歌通=🌍海外，仅百度通=🇨🇳国内，都不通=❌
- **HTTP/HTTPS代理修复** — 改用`java.net.Proxy`完整限定名解决与OkHttp冲突；HTTPS代理添加自签名SSL信任
- **自动备份 & 一键恢复** — 管理页新增卡片：点击「立即备份」导出到Downloads + 点击「一键恢复」扫描备份文件列表点选恢复
- **服务商禁用联动模型** — `getEnabledModels`改为`INNER JOIN providers p`，禁用服务商后模型自动隐藏

### 🔧 修复
- 测速只猜内外不准确（改为国内外同时测）
- 代理列表不能正确应用HTTP/HTTPS代理
- 服务商禁用但模型仍在列表显示

---

## 🔄 v2.4.1
### 🔧 修复
- 内容中疯狂出现 "null" 文字 — 流式响应`jsonPrimitive?.content`对JSON `null`值已过滤
- 聊天UI适配 — MessageBubble双层防御
- 更新日志保存到工作区 CHANGELOG.md

---

## 🔄 v2.4.0
### 🆕 新增
- 网关Token用量记录（非流式+流式自动解析 usage）
- API连接动态提示（输入地址实时显示最终URL）
- 模型别名输出（网关 `/v1/models` 返回 display_name + custom_alias）
### 🔧 修复
- 统计页面没有数据（网关代理未记录TokenUsage）
- 编辑服务商重复supportingText

---

## 🔄 v2.3.0
### 🆕 新增
- 代理订阅导入（一键订阅、Base64解码、批量去重）
- 剪贴板检测导入
- 手动添加VMESS/SS/VLESS/Trojan/Hysteria2
- 统计页网关流量
### 🔧 修复
- 订阅弹窗点击无响应
- 剪贴板导入闪退（String.startsWith冲突）
- 代理列表不可滑动
- 通知栏闲置不归零

---

## 🔄 v2.2.0
### 🆕 新增
- 代理列表可滑动
- 通知栏自动归零
- 代理卡片格式优化

---

## 🔄 v2.1.0
### 🆕 新增
- 手动添加代理支持扩展协议
### 🔧 修复
- 版本号真实更新
- 订阅/剪贴板崩溃

---

## 🔄 v2.0.0
### 🆕 新增
- 通用代理模式（支持/v1/*所有路径）
- 流式输出开关
- 一键订阅导入
- 剪贴板检测导入
- ProxyLinkParser解析器（vmess/ss/vless/trojan/hysteria2/socks5）
- 局域网IP自动获取+复制
### 🔧 修复
- 网关数据憋死（32KB缓冲区+管道直通）
- 所有Media Type支持
- 超时+body限制解除

---

## 🔄 v1.9.0（初始版本）
- 底部导航栏（首页/服务商/模型/聊天/统计/管理/关于）
- 服务商CRUD
- 模型同步+别名编辑
- 内置聊天
- 网关代理（Ktor Server）
- 代理管理（HTTP/HTTPS/SOCKS5）
- Token用量统计（仅内置聊天）
- 数据备份/恢复/重置
