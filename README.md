# 綦桐AI网关 | QiTong AI Gateway

> ⚠️ **重要提醒 / Important Notice**  
> 升级到 v3.18.8 前，请先在网关APP内**备份数据**到 `/storage/emulated/0/Download/QiTongGateway/`。  
> 安装新版本后，从该目录**导入备份**即可恢复全部配置。  
> 建议操作：卸载旧版本 或 清除软件数据 → 安装新版本 → 导入备份。  
> Before upgrading to v3.18.8, please **backup data** in the gateway APP to `/storage/emulated/0/Download/QiTongGateway/`.  
> After installing the new version, import the backup from that directory.  
> Recommended: Uninstall old version OR clear app data → Install new version → Import backup.

> **包名 / Package：** `com.qtwl.gateway`  
> **最新版本 / Latest：** v3.18.53 (versionCode=242)  
> **开源协议 / License：** Apache 2.0  
> **语言 / Languages：** 🌐 15 languages (CN/EN/JP/KR/FR/DE/ES/RU/PT/VN/TH/AR/HI/ID)
> **官方QQ群 / QQ Group：** [1007488535](https://qm.qq.com/q/1007488535) 💬

---

## 🇨🇳 中文

### 📖 简介
綦桐AI网关是一款运行在 **Android 设备**上的本地 AI API 网关应用。它将手机变成一个 **AI 请求转发中心**，统一管理多个 AI 服务商和模型，支持智能故障转移、代理加速、流量统计、密钥管理等功能。

### 🚀 核心功能

| 功能 | 说明 |
|:-----|:------|
| 🔑 **API 密钥管理** | 独立密钥管理页面，本地请求免密钥，每把钥匙可单独控制模型权限和 qtai-sj 访问 |
| 📡 **完整 API 接口适配** | 完整支持 OpenAI / Claude / Gemini 三大原生格式，共 **16 个接口** |
| 🚀 **綦桐AI测速 (qtai-sj)** | 虚拟模型，自动选最快模型，支持大脑+人格+记忆系统 |
| 🧠 **大脑记忆系统** | 短期/长期记忆自动保存，情感标签+重要性评分，人格+记忆注入上游请求 |
| 🧑 **人格系统** | 自定义名字/年龄/性格/语气/背景，大五人格维度滑块 |
| 🎯 **三层技能路由器** | 关键词匹配→语义匹配→LLM判断，自然语言触达全部功能 |
| 🔄 **智能故障转移** | 自动测速所有模型，失败时自动切换到最快可用模型 |
| 🎯 **服务商级模型选择** | 排行显示 `#排行ID · P服务商ID · 模型名`，同名模型按服务商独立测速、选择和路由 |
| 🔌 **多服务商管理** | 支持 OpenAI / DeepSeek / Claude / Ollama / Custom 等 |
| 🌐 **代理加速** | HTTP/HTTPS/SOCKS5，订阅导入，按模型粒度控制 |
| 💬 **内置聊天** | 完整聊天对话管理，流式 SSE 输出，Token 用量统计 |
| 💬 **群聊模式** | 多AI协作，并发讨论+总结者输出结论 |
| 📊 **数据管理** | 一键备份/恢复（含密钥），定时自动备份（WorkManager），GZIP+SHA256+AES-256 |
| 🔍 **抓包调试** | 内置网关抓包工具，实时输入/输出流量监控 |
| 🌐 **多语言** | 支持 **15 种语言**，自动跟随系统或手动切换 |
| 🛡️ **参数修正** | temperature/top_p/penalty 越界自动修正 |
| 🟢 **后台保活** | WakeLock + AlarmManager 双保活，关屏不掉线 |

### 📡 完整 API 接口列表（16 个）

| 接口 | 方法 | 路径 | 格式 |
|------|------|------|------|
| 模型列表 | GET | `/v1/models` | OpenAI / Claude / Gemini |
| 对话补全 | POST | `/v1/chat/completions` | OpenAI |
| 文本补全 | POST | `/v1/completions` | OpenAI |
| Claude消息 | POST | `/v1/messages` | Claude |
| 嵌入向量 | POST | `/v1/embeddings` | OpenAI |
| 引擎嵌入 | POST | `/v1/engines/{model}/embeddings` | Gemini |
| 重排序 | POST | `/v1/rerank` | OpenAI |
| 内容审核 | POST | `/v1/moderations` | OpenAI |
| 文本转语音 | POST | `/v1/audio/speech` | OpenAI |
| 图像生成 | POST | `/v1/images/generations` | OpenAI |
| 视频生成（同步） | POST | `/v1/videos` | OpenAI (form-data) |
| 视频任务（异步） | POST | `/v1/video/generations` | OpenAI |
| 视频状态查询 | GET | `/v1/video/generations/{task_id}` | OpenAI |
| Gemini生成 | POST | `/v1beta/models/{model}:generateContent` | Gemini |
| 实时语音 | WS | `/v1/realtime` | OpenAI |
| 文件列表 | GET | `/v1/files` | ⏳ 未实现 |

> 所有接口均支持 `model: "qtai-sj"` 自动解析为当前活跃模型，支持密钥验证+流量统计+访问日志。

### 🛠️ 技术栈
- **语言：** Kotlin 100%
- **UI：** Jetpack Compose + Material Design 3
- **服务器：** Ktor Server (CIO，支持 WebSocket)
- **HTTP 客户端：** OkHttp
- **数据库：** Room
- **序列化：** Kotlinx Serialization
- **构建：** Gradle + AGP 9.x

### 📦 快速开始
```bash
# 1. 克隆仓库
git clone https://github.com/qtgf520/qitong-ai-gateway.git

# 2. 配置签名 (自行准备 qitong.jks)
#    放入 app/ 目录

# 3. 编译安装
./gradlew assembleDebug
# 或从 Releases 下载 APK 直接安装
```

### 📱 使用流程
1. 打开 APP → **服务商** → 添加 AI 服务商
2. **同步模型列表**
3. 返回 **首页** → 启动网关
4. 第三方 APP 设置 Base URL: `http://手机IP:8889/v1`
5. API Key 随意填写即可转发（或可在管理页配置密钥验证）

---

## 🇬🇧 English

### 📖 Introduction
**QiTong AI Gateway** is a local AI API gateway running on **Android devices**. It turns your phone into an **AI request hub**, managing multiple AI providers and models with intelligent failover, proxy acceleration, traffic statistics, and API key management.

### 🚀 Core Features

| Feature | Description |
|:--------|:------------|
| 🔑 **API Key Management** | Dedicated management page, local requests exempt, per-key model access control |
| 📡 **Full API Support** | Complete OpenAI / Claude / Gemini format support, **16 endpoints** |
| 🚀 **qtai-sj Speed Mode** | Virtual model, auto-picks fastest model, with brain + persona + memory |
| 🧠 **Brain Memory System** | Short/long-term memory, emotion tags, importance scoring |
| 🔄 **Smart Failover** | Auto speed-test all models, switch to fastest on failure |
| 🔌 **Multi-Provider** | OpenAI / DeepSeek / Claude / Ollama / Custom support |
| 🌐 **Proxy Acceleration** | HTTP/HTTPS/SOCKS5, subscription import, per-model proxy control |
| 💬 **Built-in Chat** | Full chat management, SSE streaming, token usage tracking |
| 📊 **Data Management** | One-click backup/restore (incl. API keys), scheduled backups |
| 🔍 **Packet Capture** | Built-in debug tool, real-time traffic monitoring |
| 🌐 **Multi-language UI** | **15 languages** supported, auto-follow system or manual switch |
| 🛡️ **Parameter Fix** | Auto-fix temperature/top_p/penalty out-of-range values |
| 🟢 **Keep-Alive** | WakeLock + AlarmManager, stays online when screen off |

### 📡 API Endpoints (16 total)

| Endpoint | Method | Path | Format |
|:---------|:-------|:-----|:-------|
| List Models | GET | `/v1/models` | OpenAI / Claude / Gemini |
| Chat Completions | POST | `/v1/chat/completions` | OpenAI |
| Text Completions | POST | `/v1/completions` | OpenAI |
| Claude Messages | POST | `/v1/messages` | Claude |
| Embeddings | POST | `/v1/embeddings` | OpenAI |
| Engine Embeddings | POST | `/v1/engines/{model}/embeddings` | Gemini |
| Rerank | POST | `/v1/rerank` | OpenAI |
| Moderations | POST | `/v1/moderations` | OpenAI |
| Text-to-Speech | POST | `/v1/audio/speech` | OpenAI |
| Image Generation | POST | `/v1/images/generations` | OpenAI |
| Video (sync) | POST | `/v1/videos` | OpenAI (form-data) |
| Video Task (async) | POST | `/v1/video/generations` | OpenAI |
| Video Task Status | GET | `/v1/video/generations/{task_id}` | OpenAI |
| Gemini Generate | POST | `/v1beta/models/{model}:generateContent` | Gemini |
| Realtime (WebSocket) | WS | `/v1/realtime` | OpenAI |
| File List | GET | `/v1/files` | ⏳ Not implemented |

> All endpoints support `model: "qtai-sj"` as auto-resolve to the current active model, with API key validation, traffic stats, and access logging.

### 🛠️ Tech Stack
- **Language:** Kotlin 100%
- **UI:** Jetpack Compose + Material Design 3
- **Server:** Ktor Server (CIO, WebSocket support)
- **HTTP Client:** OkHttp
- **Database:** Room
- **Serialization:** Kotlinx Serialization
- **Build:** Gradle + AGP 9.x

### 📦 Quick Start
```bash
# 1. Clone
git clone https://github.com/qtgf520/qitong-ai-gateway.git

# 2. Add your keystore (qitong.jks) to app/

# 3. Build & Install
./gradlew assembleDebug
# Or download APK from Releases
```

### 📱 Usage Guide
1. Open APP → **Providers** tab → Add AI service provider
2. **Sync model list**
3. Go to **Home** → Start Gateway
4. Set Base URL in 3rd-party app: `http://phone-ip:8889/v1`
5. Any API Key works for forwarding (or configure key auth in Settings)

---

## 📋 Version History

See [CHANGELOG.md](CHANGELOG.md) for full changelog.

| Version | Key Features |
|:--------|:-------------|
| **v3.18.52** | 🔌🌐 **线上网关 MCP 全能力直连** — 线上 Docker 版从 v1.264 起就对外提供标准 MCP 服务端（`POST /mcp`，JSON-RPC 2.0），但 APP 端此前只有硬编码的 5 个 REST 接口（服务商/模型/统计/开关/同步），**线上新加的能力 APP 永远看不到、也调不了**。本版把 MCP 协议完整接进 APP：①**新建 `RemoteMcpClient`（338 行）**：探活（`GET /mcp`）、握手（`initialize` 拿线上版本与「当前以谁的身份操作」）、工具发现（`tools/list`）、执行（`tools/call`）。②**授权码自动换取链路**：`/mcp` 的 `resolveMcpAuth` 只认「6 位账号授权码」「sk- API Key」「匿名只读」三种凭证，**不认 APP 现有的会话 token**，所以用会话 token 调 `POST /api/mcp/tokens` 换 6 位码、按站点缓存在 prefs。实测结果：**匿名只给 38 个只读工具，带授权码给 164 个（管理员全权限）**——差距就是这条链路的价值。③**新建 MCP 控制台页 `RemoteMcpScreen`**：连接状态卡（是否支持/线上版本/握手身份）、工具搜索框、只读·可写徽章、点工具弹出参数框（按 inputSchema 自动生成输入框）执行并回显结果。入口在「远程站点」每站的 MCP 按钮。④**给 APP 的 AI 助手加 `remote_mcp` 工具**：刻意做成「一个工具 + 两个动作」（`action=list` 先问清单 / `action=call` 按名调用），而不是把 164 个能力铺进工具表——线上能力会持续增长逐个硬编码永远追不上，且本地小模型上下文 4K~8K 会被撑爆。云端模型（`AgentExecutor.defaultTools`）、本地模型桥（`AgentToolBridge`）、本地 AgentTools（`BUILTIN`）三条链路都已接入。双轨 v3.18.52 / v3.18.52-1（vC=241） |
| **v3.18.51** | 🩺🗂 **测速全失败根因修复 + 错误可读化 + 模型组多选编辑** — ①**测速满屏失败的架构级根因**：`ModelSpeedTester` 原先用 `defaultClient()` 自建裸 OkHttpClient，**完全绕过**了 `UpstreamClient.createClient()` 配置的 `java.net.Proxy` 与 `Socks5SocketFactory`。用户在「代理设置」配了代理后网关转发一切正常，但**测速器走的是直连**——需要代理才能访问的上游（OpenAI/Claude/海外中转）直连必超时，于是排行榜满屏「错误/失败」。修法：测速改为运行时取 `UpstreamClient.getClientForModel(useProxy)`，与真实转发**同一条网络路径**，`AiModel.useProxy` 逐点透传到三个调用点。②**修反向坑**：转发 client 是 readTimeout(0)+callTimeout(0) 无限超时，测速若原样复用遇「接连接不吐数据」会**永久阻塞**且协程超时中断不了 OkHttp 阻塞 IO → 线程泄漏、界面一直转圈。改用 `newBuilder()` 派生只覆盖超时（connect 15s / read 30s / call 40s）；总预算 45s→**90s**。③**错误可读化 + 自动诊断**：新增 `extractErrorDetail` + `describeException` + `singleRound(onFail)`，把真实原因写进 `errorMessage` 并显示在排行榜每行；全失败时弹「🧠 自动诊断」卡片按原因给出处置建议（超时/域名解析/TLS/连接被拒绝/401/404/429 各有对应解法）。④**破假失败**：旧 SSE 判定只认 Content-Type，代理常改写 text/plain 导致流式被当非流式→判无 content→整轮失败。新增 `peekLooksLikeSSE()` 只窥探不消费判 body 首行 `data:`。⑤**模型组多选编辑**：原编辑对话框只列已选成员、提示「请在下方列表勾选」，但对话框是**模态**挡住下面列表——**根本点不到**，等于只能删不能加。改为对话框内自带**全量勾选清单**：勾上入组/取消出组、多选批量添加、已选排最前、搜索（别名/模型名/modelId）、全选仅对当前结果生效。⑥**组功能补齐**：新增**启用/禁用 Switch**（此前停用只能删组）、**⚡测这一组**、**🧹清失效(N)**。双轨 v3.18.51 / v3.18.51-1（vC=240） |
| **v3.18.50** | 🗂⚡ **模型组列表化 + 测速引擎重做 + 组路由三缺陷修复** — ①**模型组从平铺 Chip 改为可展开列表行**：旧版 FilterChip 只看得到组名、看不到成员，点一下直接删除且**无二次确认**，也无法改成员。新增 ModelGroupRow：每行左侧状态点（灰=禁用/绿=可用/红=全失效）+ 组名 + `N 个模型 · M 个已失效` 副标题 + 右侧常驻**编辑**/**删除**按钮 + 展开箭头；点击展开逐条列出组内模型及**实时测速状态**（在线/离线/待测 + TTFT），已删模型标「模型已删除」。编辑态复用对话框、组名锁定不可改（改名会让已接入客户端配置失效），成员可增可减、每行「✕」就地移除。删除加二次确认，明确四条后果（含 N 个模型 / 只删组名不动模型 / 调用返 404 / 不可撤销）。②**测速引擎按线上大模型测速标准重做**：旧版每模型只打**一次**请求、冷启动算进 TTFT、token 靠字符瞎估、无稳定性维度，导致排名乱跳。新实现：warmup 预热轮排除冷启动 → **默认 3 轮采样取 P50 中位数**（抗长尾异常）→ **真实 usage.completion_tokens**（读不到才估算并标来源）→ **TPS 用总 token / 总 decode 秒**加权（非各轮平均）→ **jitter 抖动**单独记录作惩罚项 → **综合 score** `ttft+(1000/tps*1000)*0.008+jitter*0.5`，排行榜按它排。健壮性：老上游不认 stream_options 会 400，现用 warmup 兼作能力探测并**自动降级去掉该字段重试**；warmup max_tokens 1→8（=1 时多数模型吐空 content 会被误判）；修 Android org.json `optString(n,null)` 返回 `"null"` 字符串污染内容；修流式 token 虚高（逐包 coerceAtLeast(1) 累加 → 改拼完整文本后统一估算）。③**组路由核查（四条链路本已通）+ 三处真缺陷修复**：组内成员全失效时原 `visible<=0 → continue` 让组从 /v1/models **静默消失**（用户以为组丢了），改为始终暴露 + 新增 available / available_count 字段 + display_name 加「（无可用成员）」；pruneToValidKeys 原为**全项目 0 调用死代码**，现接入「删模型 / 删服务商连带删模型」两条真删除路径；**剪枝口径**必须用全量模型表而非启用表（否则临时禁用就永久丢组成员），剪到 0 成员的组保留不删。④**排行榜双写竞态**：引擎协程与 ViewModel 协程都写 pipelineSortedModelKeys，谁后写谁生效 → 排名偶尔跳回旧序；新增顶层 @Synchronized publishRankingToScheduler() 作为唯一排序+写入点，两方全部委托。双轨 v3.18.50 / v3.18.50-1（vC=239） |
| **v3.18.49** | 🎛 **修两处 UI 遮挡** — ①「关于」页代理设置按钮被底部悬浮玻璃胶囊挡住：AboutScreen 的 Scaffold 吃掉了父层预留的底部留白，滚到底时按钮正好压在胶囊底下。给其滚动 Column 补 `padding(bottom = 96.dp)`，最后一项可停在胶囊上方。②「添加/编辑服务商」对话框字段太多（名称/类型/URL/端口/路径/API Key/自定义ID/system角色开关），小屏上确认按钮被顶出可视区：正文 Column 加 `verticalScroll(rememberScrollState())`，内容可上下滑动。双轨 v3.18.49 / v3.18.49-1（vC=238） |
| **v3.18.48** | 🎯 **10 条清单集中修复（爆闪终极方案 + 并发组网 + 模型组）** — ①**网页管理爆闪第四代定论**：前三代（Compose 树重建/尺寸抖动/宿主毛玻璃）皆误判，真凶是 `android.app.Dialog` 属 floating window，`FLAG_LAYOUT_NO_LIMITS`+`MATCH_PARENT` 使窗口尺寸由系统反复协商，进度条显隐/软键盘/滚动条任一变化都触发窗口级重测→重绘→爆闪。新建独立 `RemoteWebActivity`（全屏非浮动窗口，原生 LinearLayout+WebView，明确移除 `FLAG_LAYOUT_NO_LIMITS`），`RemoteWebAdminScreen` 退化为 57 行启动器，`LaunchedEffect` 内立即 `onBack()` 回收组合避免双层叠加。②**多 key 并发不再串行**：`UpstreamClient` 的 OkHttp 从未设置 Dispatcher，吃默认 `maxRequestsPerHost=5`，而网关上游多打同一 host，第 6 个请求必然排队（用户感受："接着上一个在工作"）。新增 `MAX_REQUESTS=128`/`MAX_REQUESTS_PER_HOST=64`/`CONNECTION_POOL=64` 的 `tuneDispatcher()`，**同时**作用于 `createClient()`（走代理）与 `createDirectClient()`（直连），否则模型级 `useProxy=false` 仍被卡。③**模型组（组路由）**：新增 `ModelGroup`/`ModelGroupStore`（SharedPreferences 单键 JSON，**刻意不建 Room 表**——version 10→11 迁移失败会触发 `fallbackToDestructiveMigration()` 清库，代价远大于收益）；解析优先级 精确路由键 > `customAlias` > **组名** > 裸 `modelId`（组名排在裸 id 前，因组是用户显式命名意图，否则裸 id 撞车会让组被悄悄旁路）；`chatAttempts` 命中组名时只在组内成员按排序故障转移，组内无可用则 `return emptyList()` **绝不外溢全局池**；`/v1/models` 暴露 `owned_by="group"` 条目。UI：模型页「＋ 多选建组」，勾选多模型→命名（校验空名/重名/与已有模型别名冲突）→调用 `model="ai001"` 即只在该组成员内跑。④**卡片标题用自定义ID**：此前标题写死 `P#{数据库id}`，用户填的 customId 从未被使用；新增 `providerDisplayTitle()`，昵称与状态改 Column 上下布局，6 个操作按钮不再挤压标题；customId 输入框 label 缩短、长说明移入 `supportingText`。⑤**代理设置入口恢复可见**：原为 40dp 半透明 "🔌"、需 3 秒内连点 3 次才触发，改为标准 `OutlinedButton("代理设置")`。⑥`StatusMark.strip()` 补 NEW 前缀剥离（此前 NEW 标记原样显示在 UI）。双轨 v3.18.48 / v3.18.48-1（vC=237） |
| **v3.18.47** | 🔀 **合入上游 6 个提交 + 升版本发布** — 从远端 `main` 快进合并（本地 0 领先、上游 6 提交、零冲突）：①`cb73901` **Android 7 兼容**（进程检查/超时/后台日志改兼容 API 24/25，新增 `utils/ProcessCompat.kt`）、②`e505879` **模型路由一致性**（公开模型名解析 + 路由规则/代理/服务商限制统一生效，新增 `gateway/GatewayModels.kt`、`gateway/UpstreamPayload.kt`）、③`7a2e57d` **流式优化**（事件增量推送，续写完成才发 DONE）、④`c662d8a`/⑤`8491d7a` JVM 测试与依赖目录、⑥`4adcd66` PR#4 合并。合并前三重保护：ls-remote 核实远端 HEAD、确认 4adcd66 包含 v3.18.46 全部新文件（非回退）、打 99MB 工作区快照。拉取走香港服务器 bundle 中转（本地 GnuTLS -110，bundle 100029478 字节 md5 `a4cd14ef…` 两端一致）。APK 501 条目 / 16 native 库 / 证书一致。双轨 v3.18.47 / v3.18.47-33（vC=236） |
| **v3.18.46** | 🔄 **修远程同步全线不可用（FTP/SFTP/WebDAV）+ 长按图标进安全维护页** — FTP 三处致命协议 bug：①`open()` 与 `dataSocket()` 各发一次 PASV（连接被丢弃、命令全错位）、②`cmd()` 多行解析对单行响应永不 break（吞掉下一条响应、协议流彻底乱套）、③`writeFile` 时序反了（150 被吞→卡死）；按 RFC 959 重写（open 只登录、readReply 严格解析、传输现开 PASV、内网 IP 回落对端地址、ISO_8859_1）。SFTP `test()` 不再把「目录没建」误判成连不上（逐级创建）；WebDAV `test()` 改 PROPFIND Depth:0（GET 目录返 405 被误判）。新增长按图标快捷方式：安全维护 / 数据同步 / 退出网关；**安全维护页为独立纯原生 Activity**（不碰 Compose/WebView，主界面崩了也能救）：一键备份（明文/加密）、备份历史、导出日志包（应用信息+崩溃日志+logcat 500 行）、崩溃日志查看/清除、远程同步上传拉取+通道连通性测试、设备信息。双轨 v3.18.46 / v3.18.46-32（vC=235） |
| **v3.18.45** | 🎯 **真凶定位：WebView 被埋在 Compose 毛玻璃子树里致持续闪屏** — `MainScreen` 层级为 `Box(layerBackdrop 毛玻璃) > AnimatedContent(转场) > RemoteSitesScreen(列表) > RemoteWebAdminScreen(WebView)` 外加悬浮玻璃胶囊；`layerBackdrop` 需逐帧采样下层像素做模糊 → 把 WebView 拖进每帧重绘；兄弟节点重组又反复重测布局 → 画面持续抖动。前两版改注入/改进度条无效正因如此。修法：整页搬进**纯原生 `android.app.Dialog`**（顶栏/进度条/WebView 全用原生 View 手搭，Compose 只负责开关窗口）+ Dialog 显示时把 Activity 内容根 View 置 `INVISIBLE` 跳过底层 draw pass。附带修 `webViewRef` 全局变量串台、token 真值校验防 `"null"` 回环。双轨 v3.18.45 / v3.18.45-31（vC=234） |
| **v3.18.44** | 🎯 **彻底修「打开管理后浏览器一直闪」** — 真根因：进度条与 WebView 同列在 `Column` 里、高度随 `progress` 在 4dp↔0dp 抖动，而线上管理页大量轮询（1s/4s/8s 多个 setInterval）让 progress 在 99↔100 反复横跳 → WebView 高度反复重测 → 页面反复 relayout。修法：①进度条改 overlay 恒定 3dp 完全不参与 WebView 测量、②WebView 抽成独立 skippable 子组件（`onProgress` 用 remember 稳定 lambda）、③允许写进度 100 让进度条正常消失。双轨 v3.18.44 / v3.18.44-30（vC=233） |
| **v3.18.43** | 🌐 **修「打开管理」爆闪 + 通知栏对齐 APP 样式** — 爆闪三根因全铲：①`AndroidView` factory 里写 Compose state 致反复重建（改普通 holder 类）、②`onPageFinished` 兜底 reload 无上限（`compareAndSet` 限 1 次）、③`shouldInterceptRequest` 拦截与真实导航互扰（改 `loadDataWithBaseURL` 单次导航）；附带修进度条条件插入改恒定 slot + `DisposableEffect` 释放 WebView。通知栏改 APP 同款：`🟢 线上网关 · 站点 · 模型` 标题 + 📊在途/📈当前模型/🌐地址分节 + 多站点逐行灯标，小图标统一 `ic_menu_share`，内容不变不重建。双轨 v3.18.43 / v3.18.43-29（vC=232） |
| **v3.18.42** | 🌐 **远程站点「打开管理」直进线上后台（免登录）** — 点站点直接 WebView 打开线上完整管理页并注入 `qt_token`/`qt_user`/`qt_role` 免登录；站点可展开/收起显示独立原生面板；通知栏支持按站固定显示。双轨 v3.18.42 / v3.18.42-28（vC=231） |
| **v3.18.41** | 🐛 **修远程登录闪退 + 同步假成功 + 3 个接口契约错** — `RemoteSite` 漏 `@Serializable` 致登录后写盘崩（补注解+全面 runCatching）；`syncNow` 丢弃 `ensureDir`/`writeFile` 的 Boolean 致假成功（拆 pushOnly/pullOnly 逐级校验）；按 Docker 源码纠正服务商/模型开关与同步路由；新增一键登录、通知栏线上状态、上传拉取独立按钮。双轨 v3.18.41 / v3.18.41-27（vC=230） |
| **v3.18.40** | ⚡ **对齐线上稳定性内核 7 项 + 多设备远程同步 + 远程登录操控** — 新增 KeyPoolManager（多 key 轮转 + 429/401/403/402/5xx 分级冷却 + 指数退避）与 ProviderRateLimiter（并发名额 + 60 分钟环形 RPM 窗，`limits_enforced` 默认关）；WebDAV/SFTP/FTP 多设备同步（删除需审批 + 人类可读台账 + 自动实时同步）；测速间隔改 11 档下拉（5~240 分钟）。双轨 v3.18.40 / v3.18.40-26（vC=229） |
| **v3.18.39** | 🐛 **恢复 131 处 emoji + 修底部导航串页 + 测速榜实时同步** — 去 emoji 时被抹成空串的 131 处图标精确找回；底部导航点右半区跳下一格的 `floor(idx+0.5)` 判定改为轻点 `toInt()`；排行榜改用 Room Flow 响应式监听。双轨 v3.18.39 / v3.18.39-25（vC=228） |
| **v3.18.38** | 🔴 **崩溃修复（CME）+ /health 版本号修复** — 修复网关进程反复被杀根因：`cleanupExpiredSessions` 遍历 `mutableMapOf` 会话缓存时被 Ktor 请求线程并发写入抛 `ConcurrentModificationException`（11-27/11-28 各崩一次），现三个会话容器换 `ConcurrentHashMap` + 快照遍历 + runCatching 兜底；`GatewayScheduler.recentlyUsedModelKeys` 补 synchronized、`preheatTime` 补 @Volatile；`/health` 不再硬编码 3.7.4，改读真实 versionName。双轨 v3.18.38 / v3.18.38-24（vC=227） |
| **v3.18.37** | 🔧 **后台测速引擎重构 + 安卓7~最新闪退加固** — 修复「打开 APP 才测速」根因：测速循环从 ViewModel 迁至常驻前台服务（新增 PipelineSpeedRunner 独立引擎），UI 关闭后仍按配置间隔（5分钟~4小时）持续后台循环，首页排行榜/进度/倒计时零改动照常显示；开启 Core Library Desugaring（java.time/stream 兼容 Android 7/API 24-25，修复老系统 NoSuchMethodError 崩溃）。双轨 v3.18.37 / v3.18.37-23（vC=226） |
| **v3.18.36** | 🔧 **崩溃修复 + Toast 置顶 + Android 版本适配** — 修复 ForegroundServiceDidNotStartInTimeException 崩溃（Android 15 前台服务 5 秒超时，startForeground 失败不再误标 initialized + ContextCompat 启动兜底）；Toast 不再被底部玻璃导航盖住（置顶显示）；createNotificationChannel 加 API 26+ 保护适配 Android 6~最新。双轨 v3.18.36 / v3.18.36-22（vC=225） |
| **v3.18.35** | 🟢 **恢复通知栏绿灯 + 上传下载流量指示** — 全量迁移时被覆盖的 🟢绿灯/⚪灰点状态灯、↑上传↓下载箭头、📊当前会话/📈总统计全部找回。双轨 v3.18.35 / v3.18.35-21（vC=224） |
| **v3.18.34** | 🛠️ **批量修复 + Shizuku 保活 + 唤醒开关** — 服务商/模型列表底部留白可拉到底、聊天输入框键盘跟随上移、关于页加「开发UI设计师: 江」、\n乱码修正、Shizuku 永久挂载恢复（全量迁移覆盖丢失已融合回）、新增「唤醒保活」开关（前台服务+唤醒锁+5分钟自唤醒+白名单）。双轨 v3.18.34 / v3.18.34-20（vC=223） |
| **v3.18.33** | 🔄 **修复服务商列表不能滑动** — ProviderCard 整卡 combinedClickable 空 onClick 抢占触摸事件吞掉 LazyColumn 滚动手势；移除手势拦截，改卡片右侧 ▲▼ 点击式排序按钮。双轨 v3.18.33 / v3.18.33-19（vC=222） |
| **v3.18.32** | 🖥️ **UI 全面布局修复 + 系统返回键适配** — 添加服务商 FAB 底部抬升不再被玻璃导航盖住、实例页 FAB+列表留白、密钥页底部留白；二级页返回键回设置页、密钥/技能覆盖层返回关闭。双轨 v3.18.32 / v3.18.32-18（vC=221） |
| **v3.18.31** | 📦 **朋友 3.87.0 全量源码拉齐（含本地模型）+ 咱功能全保留** — jniLibs 15 个 .so（llama.cpp 运行时 + cloudflared 37MB）+ LocalLlmEngine/LocalModelManager 引擎、全量 UI（液态玻璃/HyperOS/双主题）、预测式切换/安全补丁/双轨包名全保留。⚠️ APK 60MB（arm64-only，vC=220） |
| **v3.18.30** | 🌐 **修复设置页英文显示** — 底部导航 nav_settings + clear_brain 翻译 key 缺失导致回退英文，已补齐（15 语言）。双轨 v3.18.30 / v3.18.30-16（vC=219） |
| **v3.18.29** | 🪟 **界面层完整迁移 + 液态玻璃打磨（用户实体验证通过）** — 液态玻璃底部导航（iOS 26 毛玻璃胶囊+弹簧动画）、iOS 式滑动转场、HyperOS 风格设置页、MIUI/Apple 双主题、首页卡片玻璃化打磨（顶部标题区+全部卡片 GlassSurface）。双轨 v3.18.29 / v3.18.29-15（vC=218） |
| **v3.18.28** | 🤖 **全新协同 Agent 引擎（coagent）+ 权限沙盒 + 时间线系统** — AgentRunner 全新 ReAct 执行器（400 参数自愈/真取消）、AgentGuard 三档权限沙盒（危险操作审批卡片）、ShellRunner 多身份 shell、时间线系统（正文/思考/工具卡按序渲染）、思考档位/无限轮数/Shizuku 授权。双轨 v3.18.28 / v3.18.28-14（vC=217） |
| **v3.18.27** | 🎨 **Agent 自动化 UI 完整接入 + 玻璃拟态/双主题组件** — ChatScreen Agent 模式开关条 + 执行轨迹面板（流式实时预览）+ Agent 设置弹窗；GlassEffect 玻璃卡片/发光按钮、ThemeStyle MIUI/Apple 双主题。双轨 v3.18.27 / v3.18.27-13（vC=216） |
| **v3.18.26** | 🤖 **Agent 核心系统迁移 + 输出截断自动续写** — ReAct 循环执行器、内置/网络/技能工具、知识库、SSE 解析、群聊编排；finish_reason=length 自动续写（非流式 JSON 合并 + 流式 SSE 追加）。双轨 v3.18.26 / v3.18.26-12（vC=215） |
| **v3.18.25** | 🔒 **安全补丁迁移（8项）+ 预测式切换融合** — 迁移朋友补丁：①局域网免密钥绕过修复（仅回环免密钥）②`/chat/completions` 补鉴权 ③HTTPS代理移除trust-all恢复证书校验 ④tool_calls空content不再误判故障 ⑤`/v1/completions` stream=true改网关包装SSE ⑥`/v1/messages` Claude格式整段重写（tools/tool_use/tool_result完整转换+Claude SSE包装） ⑦访问日志真实耗时 ⑧模型不存在404；保留 v3.18.24 预测式自动切换 |
| **v3.18.24** | 🔮 **预测式自动切换（思考阶段预热）** — qtai-sj 思考阶段提前预判下一模型并预热连接：基于 ①强制故障池下一个 ②测速榜下一个 ③兜底qtai-sj 三级预测策略，`prewarmConnection()` 预建 TCP/TLS/HTTP/2 连接（超时5s、OkHttp连接池复用），故障切换毫秒级零感知；预热管理器挂网关前台服务，切换完成自动清理 |
| **v3.18.23** | 🐛 **强制故障池重启丢失修复** — 修复 `saveForcedModel("")` 连带清空整个强制池的bug（开启qtai-sj自动化/取消强制切换/重启都会误清），清空强制模型时保留用户多选的故障转移列表，重启不再丢失 |
| **v3.18.22** | 🏷️ **pID自定义ID UI完整实现 + qtai-sj转接模型真实统计** — 服务商添加/编辑对话框新增"自定义ID"输入框（保存/回填）；qtai-sj路由后的真实模型（如DeepSeek）正确写入TokenUsage统计；DEV_GUIDE新增终端失联紧急处理（无障碍服务） |
| **v3.18.21** | ⚡ **性能优化+修复启动闪退** — 修复ViewModel init构造期NPE闪退（协程延迟启动避开构造期）；跑马灯改3秒低频快照消除每800ms全页重组卡顿；LazyColumn滚动更流畅；首页测速区域精简合并；pID服务商ID可自定义；自动测速状态持久化恢复 |
| **v3.18.20** | 🎨 **底部导航精简 + 多实例管理** — 底部精简为4个（首页/服务商/模型/聊天），统计/管理/关于/实例收纳到右上角⋮菜单；新增多实例管理（创建/删除/切换）；modelMap别名映射；远程日志上报；修复高版本Android卡顿（优化while循环高频重组） |
| **v3.18.19-1** | 🔁 **网关流式故障转移真正触发 + 点灯切换生效** — 修复根因：流式路径异常被吞导致外部APP走网关HTTP调qtai-sj永不切换，加首块预读在响应前抛异常触发按池顺序切换；点灯时把模型提升到池第一位并同步活跃节点，灯立即点亮、网关立即优先使用 |
| **v3.18.19** | 🔆 **强制故障转移全链路打通 + 池灯显示** — qtai-sj 透传分支改为按强制池顺序逐个尝试，故障真正切换；池内模型旁新增指示灯（灯亮=当前使用，点灯手动切换，自动切换灯自动点亮）；▲▼顺序即切换优先级真正生效；通知栏标题显示P服务商ID·模型名；内部聊天选qtai-sj也按强制池顺序故障转移 |
| **v3.18.18-1** | 🔥 **强制故障池对所有请求生效，故障切换真正生效** — 修复根因：强制池此前只在qtai-sj请求时生效，具体模型ID请求被忽略。现强制池对所有请求优先生效（请求模型置首，其余按池顺序作故障切换候选） |
| **v3.18.18** | ↕️ **强制故障池顺序调整 + 模型自由调度消除卡顿** — 池内模型旁新增▲▼按钮可调切换顺序（序号=优先级）；池内模型后台预热探活，故障时毫秒级切换下一个可用模型，被调用APP无感知；首页删除思考引导卡片；上游空content触发故障转移 |
| **v3.18.17** | 🎯 **强制故障多转移绑定 + 排行榜显示优化** — 首页群聊模式下方新增"强制故障多转移绑定"管理卡片，强制模型可多选无限加组成故障池，默认崩溃后自动在池内切换可用模型；排行榜无需测速也显示所有已启用模型，测速/显示/删除三者解耦 |
| **v3.18.16** | 🐛 **修复前台服务启动崩溃 + 端口占用异常处理 + 模型独立记忆开关** — 兼容旧版SP存String类型闪退，端口占用自动切换备选端口，各模型记忆互相隔离互不干扰 |
| **v3.18.15-1** | 🐛 **修复前台服务启动崩溃（ClassCastException）** — `getSavedTraffic()` 加 try-catch 兜底，兼容旧版 SharedPreferences 存成 String 类型导致闪退的问题 |
| **v3.18.15** | 🏷️ **全端P前缀显示统一 + routeKey去重 + 测速滑块绑定自启 + 统计页"所有模型"** — 群聊/脑子/统计/服务商全部显示`P${providerId}·${modelId}`，routeKey彻底修复同名模型全选bug，滑块改间隔自动重启测速 |
| **v3.18.14** | 🔇 **批量测速错误自动关闭开关** — 模型页新增错误自动关闭开关，测速失败模型自动禁用，与批量测速按钮并列使用 |
| **v3.18.13** | 🚀 **网关启动自动测速+自动备份+UI优化** — 启动自动调用测速和定时备份，思考引导和群聊移至首页，重置按钮移到底部，导出备份合并到备份&恢复卡片，qtai-sj无前缀输出人格移除，关于页面添加QQ群号，修复Android 16前台服务闪退+大脑模型去重+备份增强 |
| **v3.18.11** | 🐛 **服务商页UI添加chatPath + 测速串行延迟 + 内置聊天修复** — 添加/编辑服务商对话框新增chatPath下拉选择框，chatPath空值自动转null，内置聊天上传provider.chatPath，测速串行+500ms延迟防误判 |
| **v3.18.9** | ✨ **API地址不再强制拼接 + 手动添加模型** — 取消强制拼接/v1/chat/completions，支持Ollama/Gemini/中转服务等非标准路径；模型页新增"手动添加模型"按钮；💥 **后端硬编码路径全面修复** — 所有转发层改用provider.chatPath，自定义路径真正可用 |
| **v3.18.8** | 🐛 **修复测速倒计时bug** — 倒计时现在严格按滑块设定时间（5分钟=300秒）倒数，归零才重启 |
| **v3.18.7** | 🔀 **自定义路由规则引擎** — 支持路径/模型名(*通配符)/API密钥/服务商匹配，支持route转发+block拒绝；📊 **模型延迟历史趋势图** — Canvas折线图展示；🔑 **按API密钥用量面板** — 密钥级用量统计 |
| **v3.18.7-1** | 📊 **模型延迟历史趋势图** — 每次测速自动记录TTFT/TPS/总耗时到数据库，统计页Canvas折线图展示历史趋势，支持三指标切换和模型选择器 |
| **v3.18.6** | ⏱ **定时测速倒计时+排行榜三行布局** — 测速跑完显示倒计时，排行每项独立三行展示指标 |
| **v3.18.5** | 🔧 **服务商数据隔离修复** — 感谢 `adybag14-cyber` 修复模型排行榜按服务商作用域隔离，避免跨服务商数据混淆 |
| **v3.18.4** | ✨ **通知栏正文精简 + 自动测速间隔可调 + 稳定优化** — 去掉正文模型名行、可配置5分钟~4小时测速间隔、跑完一圈停等设定时间再跑 |
| **v3.18.3** | 🐛 **通知栏闪烁彻底修复** — startForeground改notify + 备份目录迁移到qtkfbf + 备份保留5天 + DEV_GUIDE.md v16升级 |
| **v3.18.2** | 🐛 **修复双隐藏多任务+同名模型显示服务商+Git冲突清理+ViewModel编译错误** — 通知栏防闪烁+聊天选模型显示服务商名 |
| **v3.18.1** | 🐛 **首页测速遮挡修复 + 定时备份不生效修复 + qtai-sj 测速异常修复 + qtai-sj 状态卡片** — 双行布局/非SSE兼容/30s超时/约束放宽/KEEP策略/测试按钮 |
| **v3.17.2** | ✨ **统计页清空流量按钮** + 统计页模型修复 + 版本号统一 |
| **v3.17.1** | 🎯 **三层技能路由器** + 搜索技能 + 人格系统大五维度滑块 + 备份完善 + 重置确认 |
| **v3.16.0** | ⚡ **三指标测速** + 9维能力标签 + 同名模型分组 + SearXNG搜索 + 备份GZIP+SHA256+AES |
| **v3.14.0** | 🐛 **图像生成修复** — model字段未替换导致404 + 新增replaceModelInBody + 兜底机制 |
| **v3.13.0** | 🎯 **綦小桐技能管理系统 + 连续对话模式** — 自定义技能/手动添加/Git导入/内置技能只读展示 |
| **v3.12.0** | 🛡️ **崩溃捕获+自动更新+网关智能检测+搜索技能** — 闪退自动保存到GitHub Issues |
| **v3.11.1** | 🐛 **请求体校验全面增强** — 缺失messages/model + 空body + messages非数组 全部返回400 |
| **v3.11.0** | 🎯 **6个兼容性修复** — CORS跨域 + GET 400 + 空messages修复 + 500错误体统一 + 非标准stream兼容 + 不带v1路径 |
| **v3.10.0** | 🚀 **完整API接口适配(16个)** + 🔑 **密钥管理系统** + 备份恢复密钥 + WebSocket实时语音 + 群聊不喊前缀 |
| v3.9.4 | 🐛 群聊开关修复 + 后台保活(WakeLock+Alarm) + 启动权限检查 + 自启状态恢复 |
| v3.9.3 | 🐛 群聊开关修复 + 后台保活 + 启动权限检查 |
| v3.9.2 | 🧠 大脑流式修复 + qtai-sj透传优化 |
| v3.9.1 | 🌐 多语言修复 (Adybag14-赛博 PR #2) |
| v3.9.0 | 🐛 通知栏流量修复 + 模型统计 + 大脑直连 |
| v3.8.9 | 🧠 技能编码参数传递 + 前缀无空格匹配 + 兜底fallback |
| v3.8.4 | 📊 通知栏流量统计策略 + 群聊模式排行榜勾选 |
| v3.7.6 | 🚀 qtai-sj无前缀转发修复 + 超时优化 |
| v3.7.4 | 🚀 修复总输入为0 + 全路径统计覆盖 |
| v3.7.3 | 🔥 qtai-sj统计修复 + 通知栏实时更新 |
| v3.7.2 | 🛡️ API密钥验证+访问日志+健康检查完善 |
| v3.7.1 | 🐛 SSE格式/500错误体/多模态 6项修复 |
| v3.7.0 | 🧑 人格名称全程脑子处理，自由对话智能体 |
| v3.6.9 | 🏗️ 拆分GatewayScheduler调度层 |
| v3.6.8 | ⚡ qtai-sj透传转发修复 |
| v3.6.7 | ⚡ SSE流式卡顿修复+指定模型切换 |
| v3.6.6 | 🧠 模型能力标记+脑子智能推荐 |
| v3.6.5 | 🧠 全智能思考系统：排行榜分析+自动推荐模型 |
| v3.6.4 | 🧠 大脑记忆注入网关 |
| v3.6.3 | 🔢 排行编号+当前模型显示+编号切换 |
| v3.6.2 | ✅ 指令系统+脑子模型全部调试通过 |
| v3.6.1 | 🧑 人格名称动态绑定 |
| v3.6.0 | 🔥 前缀指令修复 |
| v3.5.9 | 🧠 绑定脑子UI修复+前缀指令 |
| v3.5.8 | 🧠 qtai-sj绑定脑子+自然语言理解 |
| v3.5.7 | 🧮 智能排序a→d→b→c |
| v3.5.6 | 🟢 红绿灯测速状态指示灯 |
| v3.5.5 | ⏱ 测速UI重构：双框展示 |
| v3.5.4 | 📊 进度条+状态提示+自动测速 |
| v3.4.1 | 🎯 手动强制切换模型, 📡实时会话跑马灯 |
| v3.4.0 | 🐛 qtai-sj聊天室发消息请求修复 |
| v3.3.6 | 🐛 markModelSuccess传真实延迟 |
| v3.3.0 | 🌐 Multi-language system (15 languages) |
| v3.2.3 | 🧠 Best model memory, 4xx/5xx triggers failover |
| v3.2.2 | 🛡️ Auto-fix temperature/top_p/penalty |
| v3.2.0 | 🔄 Auto failover, model health cache |
| v3.0.0 | OpenAI full compatibility |
| v2.6.0 | Proxy per-model, provider mutual exclusion |
| v2.5.0 | Smart speed test, auto backup |
| v1.9.0 | Initial release |

---

## 📜 License

```
Apache License 2.0

Copyright 2026 綦桐 (qtgf520)

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

> ⚠️ **Note:** The signing certificate `qitong.jks` and API keys are **not** included in this repository. You need to provide your own keystore to build Release APKs.

---

<p align="center">
  <b>綦桐AI网关</b> · <a href="https://github.com/qtgf520/qitong-ai-gateway/releases">Releases</a> · <a href="CHANGELOG.md">Changelog</a><br>
  📬 官方QQ群：<a href="https://qm.qq.com/q/1007488535">1007488535</a> 💬<br>
  © 2026 <a href="https://github.com/qtgf520">綦桐</a> · Apache 2.0
</p>

### 👨‍💻 开发与致谢

**开发：** [綦桐](https://github.com/qtgf520) · [adybag14-cyber](https://github.com/adybag14-cyber) 开发工程师

> ⭐ 推荐大家使用 [adybag14-cyber](https://github.com/adybag14-cyber) 开发的 [Hermes Agent](https://github.com/adybag14-cyber/hermes-agent) — 还在完善中，敬请期待！

---

### 👨‍💻 Developers & Credits

**Developed by:** [QiTong](https://github.com/qtgf520) · [adybag14-cyber](https://github.com/adybag14-cyber) Engineer

> ⭐ Check out [Hermes Agent](https://github.com/adybag14-cyber/hermes-agent) by [adybag14-cyber](https://github.com/adybag14-cyber) — still in development, stay tuned!
