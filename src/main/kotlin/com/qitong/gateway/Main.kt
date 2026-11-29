package com.qitong.gateway

import com.qitong.gateway.auth.AuthManager
import com.qitong.gateway.auth.authUser
import com.qitong.gateway.auth.requireAuth
import com.qitong.gateway.db.Database
import com.qitong.gateway.http.AdminApi
import com.qitong.gateway.http.GatewayProxy
import com.qitong.gateway.http.GatewayScheduler
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.http.content.staticResources
import io.ktor.server.http.content.staticFiles
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** 登录失败计数（按IP，暴力破解告警用） */
private val loginFailCount = java.util.concurrent.ConcurrentHashMap<String, Int>()

/**
 * 全局测速任务（测速页离开后仍在后台跑，回来看结果）
 * 状态保存在内存，前端轮询 /api/speedtest/progress
 */
object SpeedTaskRunner {
    data class TaskState(
        var running: Boolean = false,
        var total: Int = 0,
        var current: Int = 0,
        var currentKey: String = "",
        var currentName: String = "",
        var done: Int = 0,
        var passed: Int = 0,
        var failed: Int = 0,
        var results: MutableList<Map<String, Any?>> = mutableListOf(),
        var startedAt: Long = 0,
        var finishedAt: Long = 0,
        var error: String = ""
    )
    @Volatile var state = TaskState()
    private val lock = Any()

    fun snapshot(): Map<String, Any?> = synchronized(lock) {
        val s = state
        mapOf(
            "running" to s.running,
            "total" to s.total,
            "current" to s.current,
            "currentKey" to s.currentKey,
            "currentName" to s.currentName,
            "done" to s.done,
            "passed" to s.passed,
            "failed" to s.failed,
            "results" to s.results.toList(),
            "startedAt" to s.startedAt,
            "finishedAt" to s.finishedAt,
            "progress" to (if (s.total > 0) (s.done * 100 / s.total) else 0),
            "error" to s.error
        )
    }

    fun start(total: Int) = synchronized(lock) {
        state = TaskState(running = true, total = total, startedAt = System.currentTimeMillis())
    }

    fun markCurrent(idx: Int, key: String, name: String) = synchronized(lock) {
        state.current = idx; state.currentKey = key; state.currentName = name
    }

    fun addResult(r: Map<String, Any?>) = synchronized(lock) {
        state.results.add(r); state.done = state.results.size
        if ((r["isHealthy"] as? Boolean) == true) state.passed++ else state.failed++
    }

    fun finish() = synchronized(lock) {
        state.running = false; state.finishedAt = System.currentTimeMillis()
    }
    fun fail(msg: String) = synchronized(lock) {
        state.running = false; state.error = msg; state.finishedAt = System.currentTimeMillis()
    }

    // ★ v1.268 停止测速：置取消标记，测速循环检测到即 break（已跑完的结果保留）
    @Volatile var cancelRequested: Boolean = false
        private set
    fun requestStop(): Boolean = synchronized(lock) {
        if (!state.running) return false
        cancelRequested = true
        true
    }
    /** 测速循环每次迭代检查；true=应停止 */
    fun shouldStop(): Boolean = cancelRequested
    fun consumeCancelFlag() { cancelRequested = false }
}

/**
 * 綦桐AI网关 · Docker 服务器版 v1.228
 * Web后台(18080) + 网关API(18889)
 */
fun main(args: Array<String>) {
    val webPort = System.getenv("WEB_PORT")?.toIntOrNull() ?: 18080
    val gatewayPort = System.getenv("GATEWAY_PORT")?.toIntOrNull() ?: 18889
    val dbPath = System.getenv("DB_PATH") ?: "/data/qitong/gateway.db"

    File(dbPath).parentFile?.mkdirs()

    println("""
        ╔══════════════════════════════════════════╗
        ║   綦桐AI网关 · Docker Server v1.228   ║
        ╠══════════════════════════════════════════╣
        ║  Web后台 : :$webPort  |  网关API : :$gatewayPort  ║
        ║  数据库  : $dbPath
        ╚══════════════════════════════════════════╝
    """.trimIndent())

    val database = Database(dbPath)
    // ★ v1.232 P0-B Agent 运行持久化：挂载落盘 + 启动时把上次崩溃残留的 running 标记为 interrupted
    runCatching {
        com.qitong.gateway.http.AgentRunTracker.attach(database)
        database.markRunsInterrupted()
        println("[Gateway] v1.232 Agent 运行持久化已挂载（上次 running 已标记 interrupted）")
    }.onFailure { e -> System.err.println("[Gateway] Agent 运行持久化挂载失败: ${e.message}") }
    // ★ v1.178 统一消息管道 + 平台适配器：初始化注册（三渠道共用一套管道编排）
    runCatching {
        com.qitong.gateway.pipeline.PipelineSetup.install(database)
        println("[Gateway] v1.218 统一消息管道已就绪（白名单→限流→Agent→回复，事件总线已挂载）")
    }.onFailure { e -> System.err.println("[Gateway] v1.218 管道初始化失败: ${e.message}") }
    // ★ v1.218 插件系统初始化（目录扫描 + manifest 加载）
    runCatching {
        println("[Gateway] ${com.qitong.gateway.plugin.PluginManager.init()}")
    }.onFailure { e -> System.err.println("[Gateway] 插件系统初始化失败: ${e.message}") }
    // ★ v1.218 Telegram 平台适配器启动（多平台架构第一站；无配置则不启动）
    runCatching {
        com.qitong.gateway.tg.TgBotManager.startAll(database, 18889)
    }.onFailure { e -> System.err.println("[Gateway] Telegram 适配器启动失败: ${e.message}") }

    // ★ v1.248 渠道定时推送（cron）
    runCatching { com.qitong.gateway.platform.ChannelScheduler.start(database) }
        .onFailure { e -> System.err.println("[Gateway] 渠道定时推送启动失败: ${e.message}") }

    // ★ v85 播种更新历史（首次启动写入，前端/QQ/微信/qtai-sj 可查）
    runCatching { database.migrateMultimodal() }
    // ★ v1.126 启动时恢复自动测速（config 持久化，重启后协程要跟着起来）
    runCatching {
        val autoOn = database.getConfig("auto_speedtest", "false").toBoolean()
        if (autoOn) {
            val interval = database.getConfig("speed_interval_min", "240").toIntOrNull() ?: 240
            com.qitong.gateway.http.GatewayProxy.setAutoSpeedTest(true, interval, database)
            println("[Gateway] 自动测速已恢复（每 ${interval} 分钟）")
        }
    }
    runCatching { database.seedUpdateLogsIfEmpty() }
    // ★ v1.166 免费用户额度补全（老库 plan='free' 且 quota_limit=0 的用户补 10 万，与新注册逻辑对齐）
    runCatching {
        val fixed = database.fixFreeUserQuotas()
        if (fixed > 0) println("[Gateway] 已补全 $fixed 个免费用户额度（10万 token）")
    }
    // ★ v1.104 SSH 配置持久化：启动时绑定 DB（加载已保存的 SSH 连接，重启不丢）
    runCatching { com.qitong.gateway.http.TerminalManager.bindSshDb(database) }
    // ★ v1.174 Linux 终端系统：确保 qtai-sj 专属永久终端存在（不可删除，Agent 可操作）
    runCatching { com.qitong.gateway.http.LinuxSystemManager.ensureQtaiTerminal() }

    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    // ★ v1.275 启动即用 speed_history 预热 healthCache（零网络零token），消除重启后 30s 测速空白
    try { GatewayScheduler.warmupFromHistory(database) } catch (e: Exception) { println("warmup err: " + e.message) }
    if (database.getConfig("auto_failover", "true").toBoolean()) {
        scope.launch {
            // ★ v1.262 延迟 30s 再测速：等服务完全就绪、避开启动瞬间业务高峰，防测速抢占上游配额
            kotlinx.coroutines.delay(30000)
            try {
                println("⚡ 启动自动测速...")
                GatewayScheduler.refreshHealthCache(database)
                GatewayScheduler.buildPipelineSortedModels(database)
                println("✅ 自动测速完成")
            } catch (e: Exception) {
                println("⚠️ 自动测速失败: ${e.message}")
            }
        }
    }

    // QQ 开放平台机器人：启动所有已启用的 Bot 长连接
    com.qitong.gateway.qq.QqBotManager.startAll(scope, database, gatewayPort)

    // ★ v69 微信 ilink 机器人：启动所有已启用的微信 Bot 长轮询
    com.qitong.gateway.weixin.WeixinBotManager.startAll(database, gatewayPort)


    val gatewayServer = embeddedServer(Netty, port = gatewayPort) { moduleGateway(database) }
    val webServer = embeddedServer(Netty, port = webPort) { moduleWeb(database) }

    Runtime.getRuntime().addShutdownHook(Thread {
        println("🛑 正在关闭...")
        gatewayServer.stop(500, 2000)
        webServer.stop(500, 2000)
        database.close()
    })

    try {
        gatewayServer.start(wait = false)
        webServer.start(wait = false)
        println("🚀 启动完成！后台: :$webPort  网关: :$gatewayPort")
        Thread.currentThread().join()
    } catch (e: Exception) {
        println("❌ 启动失败: ${e.message}")
        e.printStackTrace()
    }
}

fun Application.moduleGateway(database: Database) {
    val proxy = GatewayProxy(database)

    install(CORS) {
        anyHost()
        allowHeader("Content-Type")
        allowHeader("Authorization")
        allowHeader("x-api-key")
        allowHeader("anthropic-version")
        allowHeader("x-goog-api-key")
        allowMethod(io.ktor.http.HttpMethod.Options)
        allowMethod(io.ktor.http.HttpMethod.Get)
        allowMethod(io.ktor.http.HttpMethod.Post)
        allowMethod(io.ktor.http.HttpMethod.Put)
        allowMethod(io.ktor.http.HttpMethod.Delete)
    }
    install(DefaultHeaders)

    routing {
        get("/health") {
            val models = database.getEnabledModels()
            val healthJson = buildJsonObject {
                put("status", JsonPrimitive("ok"))
                put("service", JsonPrimitive("qitong-ai-gateway-docker"))
                put("version", JsonPrimitive("1.276"))
                put("running", JsonPrimitive(true))
                put("port", JsonPrimitive(System.getenv("GATEWAY_PORT")?.toIntOrNull() ?: 18889))
                put("failover", JsonPrimitive(database.getConfig("auto_failover", "true").toBoolean()))
                put("models_count", JsonPrimitive(models.size))
                put("uptime_seconds", JsonPrimitive((System.currentTimeMillis() - GatewayProxy.startTime) / 1000))
                put("require_api_key", JsonPrimitive(database.getConfig("require_api_key", "true").toBoolean()))
            }
            call.respondText(healthJson.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
        }

        options("/{path...}") {
            call.respondText("", ContentType.Application.Json, HttpStatusCode.OK)
        }

        get("/v1/models") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            // ★ v1.105 按 API Key 属主隔离模型列表（管理员=全部；普通用户=公用+自己的+被授权的）
            // ★ v1.174 本地免鉴权请求也读 Authorization 头里的 API Key：有 key 则按 key 属主过滤隐藏模型（内网/回环也可验证）
            var ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            if (ownerId == 0L) {
                val auth = call.request.headers["Authorization"]
                if (auth != null && auth.startsWith("Bearer ")) {
                    val keyTry = runCatching { database.validateApiKey(auth.removePrefix("Bearer ").trim()) }.getOrNull()
                    if (keyTry != null) ownerId = keyTry.ownerId
                }
            }
            val ownerUser = if (ownerId > 0) database.getUserById(ownerId) else null
            val allModels = database.getEnabledModels()
            // ★ v1.174 隐藏的模型跟停用同理：对 API Key 属主彻底过滤（隐藏了就不出现在 /v1/models）
            val hiddenIds = database.getHiddenModelIds(ownerId)
            val models = (if (ownerId > 0 && ownerUser?.role != "admin")
                allModels.filter { m -> m.isPublic || m.ownerId == ownerId || m.authorizedUsers.contains(ownerId) }
            else allModels).filter { !hiddenIds.contains(it.id) }
            // ★ v1.107 按测速健康排序：能用的在前（健康+延迟低优先），并附健康状态
            val sortedModels = com.qitong.gateway.http.GatewayScheduler.getSortedModels(models)
            val modelList = sortedModels.map { m ->
                // ★ v1.106 对外展示带服务商 P 标识：让对接方知道模型挂在后台哪个服务商下
                val provider = database.getProviderById(m.providerId)
                val pLabel = if (provider != null && provider.customId.isNotBlank()) provider.customId
                    else "P${m.providerId}"
                val pName = provider?.name ?: ""
                val health = com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)
                buildJsonObject {
                    put("id", JsonPrimitive(m.modelId))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("custom"))
                    put("model_id", JsonPrimitive(m.modelId))
                    // 显示名带上 P 标识（如 P1 · gpt-4o 或 自定义别名）
                    put("display_name", JsonPrimitive("$pLabel · ${if (m.customAlias.isNotBlank()) m.customAlias else m.displayName}"))
                    put("provider_id", JsonPrimitive(m.providerId))
                    put("provider_label", JsonPrimitive(pLabel))   // ★ v1.106 P几标识
                    put("provider_name", JsonPrimitive(pName))     // ★ v1.106 服务商名
                    put("healthy", JsonPrimitive(health?.isHealthy ?: true))  // ★ v1.107 健康状态
                }
            }
            val finalList = modelList + buildJsonObject {
                put("id", JsonPrimitive("qtai-sj"))
                put("object", JsonPrimitive("model"))
                put("owned_by", JsonPrimitive("qitong"))
                put("model_id", JsonPrimitive("qtai-sj"))
                put("display_name", JsonPrimitive("🔄 自动化切换"))
            }
            // ★ v1.170 模型自定义显示名（对外别名）：在真实模型后追加别名条目，外部 APP 拉列表看到的就是自定义名
            //   id=别名（外部请求时直接用这个名）、display_name=自定义显示名；用别名请求时网关自动反查映射到真实模型
            //   归属隔离：全局映射(owner_id=0)人人可见；普通用户还能看到自己的私有映射；管理员能看到全部
            val mappingsForList = runCatching {
                if (ownerId > 0 && ownerUser?.role != "admin") database.getModelMappings(ownerId)
                else database.getModelMappings()
            }.getOrDefault(emptyList())
            val aliasEntries = mappingsForList.filter { (it["enabled"] as? Boolean) == true }.map { mp ->
                val alias = mp["alias"] as? String ?: ""
                val tgts = (mp["targets"] as? String ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }
                val firstTarget = tgts.firstOrNull() ?: ""
                // 目标真实模型信息（健康状态跟随真实模型）
                val tModel = sortedModels.firstOrNull { sm ->
                    firstTarget == sm.modelId || firstTarget == "${sm.providerId}::${sm.modelId}"
                }
                val tHealth = if (tModel != null) com.qitong.gateway.http.GatewayScheduler.healthOf(tModel.providerId, tModel.modelId)?.isHealthy else null
                buildJsonObject {
                    put("id", JsonPrimitive(alias))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("qitong-alias"))
                    put("model_id", JsonPrimitive(firstTarget))
                    put("display_name", JsonPrimitive(alias))
                    put("alias_of", JsonPrimitive(firstTarget))
                    put("healthy", JsonPrimitive(tHealth ?: true))
                }
            }
            // ★ v1.172 模型配置的 customAlias（单独模型的别名）也直接作为对外别名生效——与 model_mappings 同样逻辑，
            //   唯一区别是 customAlias 是挂在模型自身上的，改配置实时生效（findModelByAlias 实时查库）
            val customAliasEntries = sortedModels.filter { it.customAlias.isNotBlank() }.map { m ->
                val tHealth = com.qitong.gateway.http.GatewayScheduler.healthOf(m.providerId, m.modelId)?.isHealthy
                buildJsonObject {
                    put("id", JsonPrimitive(m.customAlias))
                    put("object", JsonPrimitive("model"))
                    put("owned_by", JsonPrimitive("qitong-alias"))
                    put("model_id", JsonPrimitive(m.modelId))
                    put("display_name", JsonPrimitive(m.customAlias))
                    put("alias_of", JsonPrimitive(m.modelId))
                    put("healthy", JsonPrimitive(tHealth ?: true))
                }
            }
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("list"))
                    put("data", JsonArray(finalList + aliasEntries + customAliasEntries))
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        // ★ v1.170 OpenAI 兼容余额查询：GET /v1/dashboard/billing/credit_grants
        //   按 API Key 属主隔离：普通用户只看自己的余额/累计充值/配额用量；管理员看全局可加 /v1/dashboard/billing/usage
        get("/v1/dashboard/billing/credit_grants") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val ownerId = runCatching { call.attributes[com.qitong.gateway.http.GatewayProxy.ApiKeyOwnerKey] as Long }.getOrDefault(0L)
            val ownerUser = if (ownerId > 0) database.getUserById(ownerId) else null
            // 归属：有 Key 属主 → 查该用户；无属主（本地/免key）→ 只返回空壳不泄露
            val targetUser = ownerUser
            // 金额统一取 2 位小数（余额精准，避免浮点长尾）
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            if (targetUser == null) {
                val empty = buildJsonObject {
                    put("object", JsonPrimitive("credit_grants"))
                    put("total_granted", JsonPrimitive(0.0))
                    put("total_used", JsonPrimitive(0.0))
                    put("total_available", JsonPrimitive(0.0))
                    put("grants", JsonArray(emptyList()))
                }
                call.respondText(empty.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                return@get
            }
            val balance = database.getUserBalance(targetUser.id)
            val totalRecharge = targetUser.totalRecharge
            val quotaUsed = targetUser.quotaUsed.coerceAtLeast(0L)
            val quotaLimit = targetUser.quotaLimit
            val grants = listOf(
                buildJsonObject {
                    put("object", JsonPrimitive("grant"))
                    put("id", JsonPrimitive("balance"))
                    put("grant_amount", JsonPrimitive(r2(balance)))
                    put("used_amount", JsonPrimitive(r2((totalRecharge - balance).coerceAtLeast(0.0))))
                    put("effective_at", JsonPrimitive(targetUser.createdAt))
                    put("expires_at", JsonPrimitive(0))
                }
            )
            call.respondText(
                buildJsonObject {
                    put("object", JsonPrimitive("credit_grants"))
                    put("total_granted", JsonPrimitive(r2(totalRecharge)))
                    put("total_used", JsonPrimitive(r2((totalRecharge - balance).coerceAtLeast(0.0))))
                    put("total_available", JsonPrimitive(r2(balance)))
                    put("quota_used_tokens", JsonPrimitive(quotaUsed))
                    put("quota_limit_tokens", JsonPrimitive(quotaLimit))
                    put("username", JsonPrimitive(targetUser.username))
                    put("grants", JsonArray(grants))
                }.toString(),
                ContentType.Application.Json.withCharset(Charsets.UTF_8)
            )
        }

        get("/v1/chat/completions") {
            cors(call)
            call.respondText(
                openAIErrorRaw(400, "This endpoint requires a POST request.", "invalid_request_error"),
                ContentType.Application.Json, HttpStatusCode.BadRequest
            )
        }

        post("/chat/completions") {
            cors(call)
            proxy.proxyRequest(call, "/v1/chat/completions", call.remoteIp())
        }

        listOf(
            "/v1/chat/completions",
            "/v1/completions",
            "/v1/messages",
            "/v1/embeddings",
            "/v1/rerank",
            "/v1/moderations",
            "/v1/audio/speech",
            "/v1/images/generations",
            "/v1/videos",
            "/v1/video/generations",
            "/v1beta/models/{model}:generateContent",
            "/v1/engines/{model}/embeddings"
        ).forEach { path ->
            post(path) {
                cors(call)
                if (!proxy.validateApiKey(call, call.remoteIp())) {
                    call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                    return@post
                }
                proxy.proxyRequest(call, path, call.remoteIp())
            }
        }

        get("/v1/video/generations/{task_id}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            proxy.proxyRequest(call, "/v1/video/generations", call.remoteIp())
        }

        get("/v1/files") {
            call.respondText(
                openAIErrorRaw(501, "This endpoint is not implemented.", "not_implemented"),
                ContentType.Application.Json, HttpStatusCode.NotImplemented
            )
        }

        post("/v1/{path...}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@post
            }
            val path = "/v1/" + (call.parameters.getAll("path")?.joinToString("/") ?: "")
            proxy.proxyRequest(call, path, call.remoteIp())
        }

        get("/v1/{path...}") {
            cors(call)
            if (!proxy.validateApiKey(call, call.remoteIp())) {
                call.respondText(openAIErrorRaw(401, "Invalid or missing API key", "invalid_api_key"), ContentType.Application.Json, HttpStatusCode.Unauthorized)
                return@get
            }
            val path = "/v1/" + (call.parameters.getAll("path")?.joinToString("/") ?: "")
            proxy.proxyRequest(call, path, call.remoteIp())
        }

        // ★ v1.264 MCP 服务端（网关端口 18889 版）：让 MCP 客户端直连网关端口即可远控全站能力
        post("/mcp") {
            // ★ v1.264 用 receive<ByteArray>() 读原始字节（避开 ContentNegotiation 的 String 反序列化问题）
            val bodyFinal = runCatching {
                String(call.receive<ByteArray>(), Charsets.UTF_8)
            }.getOrElse { runCatching { call.receiveText() }.getOrElse { "" } }
            var userId = 0L
            var isAdmin = false
            runCatching {
                val auth = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
                if (auth.startsWith("sk-")) {
                    val entry = database.getApiKeys().firstOrNull { it.key == auth && it.enabled }
                    if (entry != null) {
                        val ownerId = entry.ownerId
                        userId = if (ownerId > 0) ownerId else database.getUserByUsername("admin")?.id ?: 0L
                        isAdmin = database.getUserById(userId)?.role == "admin"
                    }
                }
            }
            if (userId == 0L) {
                // ★ v1.264 修复：认证失败直接返回 JSON-RPC 错误（原把错误串当 body 传 handle 掩盖真因）
                call.respondText(
                    """{"jsonrpc":"2.0","id":null,"error":{"code":-32001,"message":"未认证：Authorization 头需携带网关 API Key（Bearer sk-xxx）"}}""",
                    ContentType.Application.Json, HttpStatusCode.Unauthorized
                )
                return@post
            }
            val resp = com.qitong.gateway.http.McpServer.handle(database, bodyFinal, userId, isAdmin)
            if (resp.isBlank()) { call.respondText("", ContentType.Application.Json, HttpStatusCode.NoContent); return@post }
            call.respondText(resp, ContentType.Application.Json)
        }
        get("/mcp") {
            call.respondText(
                """{"name":"qitong-gateway-mcp","version":"1.264","transport":"http-jsonrpc","endpoint":"POST /mcp","auth":"Authorization: Bearer <网关API Key>","tools":"POST {jsonrpc:2.0,method:tools/list}"}""",
                ContentType.Application.Json
            )
        }
    }
}

fun Application.moduleWeb(database: Database) {
    install(ContentNegotiation) { json() }
    install(CallLogging)
    install(DefaultHeaders)

    routing {
        // 静态资源（layui）— 目录结构 static/assets/layui，天然匹配 /assets/layui 前缀
        staticResources("/assets", "static/assets")

        get("/") {
            call.response.headers.append("Cache-Control", "no-store, no-cache, must-revalidate")
            call.response.headers.append("Pragma", "no-cache")
            // ★ v1.166 官网首页：未登录显示官网；已登录直接进控制台
            val token = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim()
            val logged = !token.isNullOrBlank() && AuthManager.getUserByToken(database, token) != null
            if (logged) call.respondText(WebUi.adminHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
            else call.respondText(WebUi.landingHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
        }
        get("/login") { call.response.headers.append("Cache-Control", "no-store"); call.respondText(WebUi.loginHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
        get("/admin") { call.response.headers.append("Cache-Control", "no-store"); call.respondText(WebUi.adminHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8)) }
        get("/app") { call.response.headers.append("Cache-Control", "no-store"); call.respondText(WebUi.adminHtml(), ContentType.Text.Html.withCharset(Charsets.UTF_8)) }

        // 认证
        post("/api/auth/register") {
            val body = call.receive<JsonObject>()
            val uname = body["username"]?.jsonPrimitive?.content ?: ""
            val result = AuthManager.register(
                database,
                uname,
                body["password"]?.jsonPrimitive?.content ?: "",
                body["displayName"]?.jsonPrimitive?.content ?: "",
                body["inviteCode"]?.jsonPrimitive?.content ?: ""
            )
            if (result.isSuccess) {
                // 新用户注册通知管理员（钉钉/邮箱）- 异步线程
                Thread {
                    try { kotlinx.coroutines.runBlocking { com.qitong.gateway.notify.NotificationManager.notify(
                        database, "🆕 新用户注册",
                        "新用户注册: $uname\n时间: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(java.util.Date())}"
                    ) } } catch (_: Exception) {}
                }.start()
                AdminApi.ok(call, "注册成功")
            }
            else AdminApi.fail(call, result.exceptionOrNull()?.message ?: "注册失败", 400)
        }
        post("/api/auth/login") {
            val body = call.receive<JsonObject>()
            val result = AuthManager.loginWithTotp(
                database,
                body["username"]?.jsonPrimitive?.content ?: "",
                body["password"]?.jsonPrimitive?.content ?: "",
                body["totpCode"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            )
            if (result.needTotp) {
                // ★ v1.166 2FA：密码正确但需动态码，前端弹验证码输入
                AdminApi.ok(call, mapOf("needTotp" to true), "请输入两步验证码")
            } else if (result.token != null) {
                val user = AuthManager.getUserByToken(database, result.token)
                val loginIp = call.request.local.remoteHost
                if (user != null) {
                    database.addOpLog(user.id, user.username, "登录", "后台登录成功", loginIp)
                    database.addLoginLog(user.id, user.username, true, loginIp, "登录成功")
                }
                AdminApi.ok(call, mapOf(
                    "token" to result.token,
                    "user" to (user?.let { mapOf("id" to it.id, "username" to it.username, "role" to it.role, "displayName" to it.displayName, "totpEnabled" to (it.totpSecret.isNotBlank())) })
                ), "登录成功")
            } else {
                // 记录失败登录日志（宝塔风格：失败 + IP + 原因）
                val failIp = call.request.local.remoteHost
                val failUser = body["username"]?.jsonPrimitive?.content ?: ""
                // 尝试匹配用户名对应的用户ID
                val failUserId = database.getUserByUsername(failUser)?.id ?: 0L
                database.addLoginLog(failUserId, failUser, false, failIp, "密码错误或用户不存在")
                database.addOpLog(failUserId, failUser, "登录失败", "密码错误或用户不存在", failIp)
                // ★ P1 暴力破解告警：同 IP 5 次失败触发钉钉/邮箱
                val failCount = loginFailCount.computeIfAbsent(failIp) { 0 }.let { c ->
                    loginFailCount[failIp] = c + 1; c + 1
                }
                if (failCount == 5) {
                    Thread {
                        try { kotlinx.coroutines.runBlocking {
                            com.qitong.gateway.notify.NotificationManager.notify(
                                database, "🚨 疑似暴力破解",
                                "IP ${failIp} 连续 5 次登录失败，请检查是否有人尝试破解后台"
                            )
                        } } catch (_: Exception) {}
                    }.start()
                } else if (failCount > 20) {
                    loginFailCount.remove(failIp)  // 计数重置，避免无限告警
                }
                AdminApi.fail(call, result.error ?: "登录失败", 401)
            }
        }
        post("/api/auth/logout") {
            val token = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim()
            AuthManager.logout(database, token ?: "")
            AdminApi.ok(call, null, "已退出")
        }
        // ★ v1.166 两步验证：生成密钥（返回 otpauth URI 供扫码）/ 绑定（校验验证码后生效）/ 解绑
        get("/api/auth/totp/generate") {
            val user = call.requireAuth(database) ?: return@get
            val secret = com.qitong.gateway.auth.Totp.generateSecret()
            // 先临时保存，绑定成功才正式生效（未绑定直接用这密钥）
            AdminApi.ok(call, mapOf(
                "secret" to secret,
                "otpauth" to com.qitong.gateway.auth.Totp.otpauthUri(secret, user.username)
            ), "请用身份验证器扫码，并输入6位动态码完成绑定")
        }
        post("/api/auth/totp/bind") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val secret = body["secret"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥缺失", 400); return@post }
            val code = body["code"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "验证码缺失", 400); return@post }
            if (!com.qitong.gateway.auth.Totp.verify(secret, code)) { AdminApi.fail(call, "验证码错误，请重试", 400); return@post }
            database.setTotpSecret(user.id, secret)
            database.addOpLog(user.id, user.username, "安全", "开启两步验证(2FA)", call.request.local.remoteHost)
            AdminApi.ok(call, null, "两步验证已开启，下次登录需输入动态码")
        }
        post("/api/auth/totp/disable") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val code = body["code"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "验证码缺失", 400); return@post }
            if (user.totpSecret.isBlank()) { AdminApi.fail(call, "未开启两步验证", 400); return@post }
            if (!com.qitong.gateway.auth.Totp.verify(user.totpSecret, code)) { AdminApi.fail(call, "验证码错误", 400); return@post }
            database.setTotpSecret(user.id, "")
            database.addOpLog(user.id, user.username, "安全", "关闭两步验证(2FA)", call.request.local.remoteHost)
            AdminApi.ok(call, null, "两步验证已关闭")
        }
        get("/api/auth/me") {
            val user = call.authUser(database)
            if (user == null) AdminApi.fail(call, "未登录", 401)
            else AdminApi.ok(call, user, "ok")
        }
        post("/api/auth/change-password") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val oldPwd = body["oldPassword"]?.jsonPrimitive?.content ?: ""
            val newPwd = body["newPassword"]?.jsonPrimitive?.content ?: ""
            val result = AuthManager.changePassword(database, user, oldPwd, newPwd)
            if (result.isSuccess) AdminApi.ok(call, null, "密码修改成功，请重新登录")
            else AdminApi.fail(call, result.exceptionOrNull()?.message ?: "修改失败", 400)
        }

        // 服务商
        get("/api/providers") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleProviders(database, u)) }
        post("/api/providers") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = AdminApi.saveProvider(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该服务商", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/providers/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteProvider(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该服务商", 403)
        }
        // ★ v1.241 服务商连通性探测：GET {base}/models，校验地址+Key 是否可用（不用真跑对话，秒回）
        post("/api/providers/{id}/probe") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val pv = database.getProviderById(id)
            if (pv == null) { AdminApi.fail(call, "服务商不存在", 404); return@post }
            var base = pv.baseUrl.trim().trimEnd('/')
            val cp = (pv.chatPath ?: "").trim()
            val probeUrl = when {
                cp.contains("/chat/completions") -> base + cp.substringBefore("/chat/completions") + "/models"
                cp.isNotBlank() && cp.startsWith("/") -> base + cp.replace(Regex("/chat.*$"), "/models")
                else -> base + "/v1/models"
            }
            val t0 = System.currentTimeMillis()
            val result = runCatching {
                val rb = okhttp3.Request.Builder().url(probeUrl).get()
                    .addHeader("Accept", "application/json")
                pv.apiKey?.takeIf { it.isNotBlank() }?.let { rb.addHeader("Authorization", "Bearer $it") }
                com.qitong.gateway.network.WebToolClient.http.newBuilder()
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS).build()
                    .newCall(rb.build()).execute().use { resp ->
                        val code = resp.code
                        val body = resp.body?.string() ?: ""
                        var cnt = 0
                        runCatching {
                            val o = org.json.JSONObject(body)
                            cnt = o.optJSONArray("data")?.length() ?: o.optJSONArray("models")?.length() ?: 0
                        }
                        Triple(code, cnt, body.take(120))
                    }
            }
            val ms = System.currentTimeMillis() - t0
            result.onSuccess { (code, cnt, body) ->
                if (code in 200..299) AdminApi.ok(call, mapOf("url" to probeUrl, "code" to code, "models" to cnt, "ms" to ms),
                    "✅ 连通正常（HTTP $code，可用模型 $cnt 个，${ms}ms）")
                else AdminApi.fail(call, "❌ 连通失败 HTTP $code（${ms}ms）：$body")
            }.onFailure { e ->
                AdminApi.fail(call, "❌ 请求失败（${ms}ms）：${e.message ?: e::class.simpleName}")
            }
        }

        post("/api/providers/{id}/sync") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(id)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.P_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限同步该服务商", 403); return@post
            }
            val result = AdminApi.syncProviderModels(database, id)
            if (result.error == null) AdminApi.ok(call, mapOf("synced" to result.count), "同步成功 ${result.count} 个模型")
            else AdminApi.fail(call, "同步失败：${result.error}", 400)
        }
        // ★ v1.173 密码验证提取服务商完整 Key（私有=属主本人；系统=有权限管理员，验证各自登录密码）
        post("/api/providers/{id}/reveal") {
            val id = call.parameters["id"]?.toLongOrNull() ?: run { AdminApi.fail(call, "服务商ID无效", 400); return@post }
            val u = call.requireAuth(database) ?: return@post
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val password = body["password"]?.jsonPrimitive?.content ?: ""
            val (ok, result) = AdminApi.revealProviderKey(database, u, id, password)
            if (!ok) { AdminApi.fail(call, result ?: "验证失败", 403); return@post }
            AdminApi.ok(call, mapOf("apiKey" to (result ?: "")), "验证通过，已提取完整Key")
        }

        // 模型
        get("/api/models") {
            val u = call.requireAuth(database) ?: return@get
            val includeHidden = call.request.queryParameters["includeHidden"] == "1"
            AdminApi.ok(call, AdminApi.getVisibleModels(database, u, includeHidden))
        }
        post("/api/models") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = AdminApi.saveModel(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该模型", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/models/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteModel(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该模型", 403)
        }
        // 模型启用/停用
        post("/api/models/toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "模型ID无效", 400); return@post }
            val model = database.getModelById(id) ?: run { AdminApi.fail(call, "模型不存在", 404); return@post }
            if (!AdminApi.canManageResource(u, AdminApi.Perm.M_MANAGE, model.ownerId)) { AdminApi.fail(call, "无权限操作该模型", 403); return@post }
            val newEnabled = body["enabled"]?.let {
                when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> !model.isEnabled }
            } ?: !model.isEnabled
            database.updateModel(model.copy(isEnabled = newEnabled))
            AdminApi.ok(call, mapOf("id" to id, "enabled" to newEnabled), if (newEnabled) "模型已启用" else "模型已停用")
        }
        // ★ v1.173 模型按用户隐藏/显示（纯按当前用户隔离，非全局；管理员/代理/普通用户各自生效）
        post("/api/models/hide") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "模型ID无效", 400); return@post }
            val model = database.getModelById(id)
            if (model == null) { AdminApi.fail(call, "模型不存在", 404); return@post }
            // ★ v1.173 布尔/字符串双兼容解析（JsonPrimitive 布尔与字符串 content 均为 true/false，直接按 content 判断）
            val hidden = body["hidden"]?.let {
                when {
                    it is JsonPrimitive -> it.content == "true" || it.content == "1"
                    else -> true
                }
            } ?: true
            if (hidden) database.hideModel(u.id, id) else database.unhideModel(u.id, id)
            AdminApi.ok(call, mapOf("id" to id, "hidden" to hidden), if (hidden) "已隐藏该模型（仅你自己看不到）" else "已恢复显示")
        }
        // 批量测速（原APP方式：逐个串行，通过自动启用，失败可选自动关闭）
        post("/api/speedtest/batch") {
            val u = call.requireAuth(database) ?: return@post
            // 系统级测速需权限：admin 或 system.speedtest
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "无权限执行全局测速", 403); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val autoClose = body["autoClose"]?.let {
                when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> false }
            } ?: false
            val results = AdminApi.batchSpeedTest(database, autoClose)
            AdminApi.ok(call, results, "批量测速完成")
        }
        post("/api/models/sync/{providerId}") {
            val pid = call.parameters["providerId"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val provider = database.getProviderById(pid)
            if (provider == null || (!AdminApi.canManageResource(u, AdminApi.Perm.M_MANAGE, provider.ownerId))) {
                AdminApi.fail(call, "无权限同步该模型", 403); return@post
            }
            val result = AdminApi.syncProviderModels(database, pid)
            if (result.error == null) AdminApi.ok(call, mapOf("synced" to result.count), "同步成功 ${result.count} 个模型")
            else AdminApi.fail(call, "同步失败：${result.error}", 400)
        }

        // 测速
        post("/api/speedtest") {
            val u = call.requireAuth(database) ?: return@post
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "无权限执行全局测速", 403); return@post }
            AdminApi.ok(call, AdminApi.speedTest(database), "测速完成")
        }
        // 待测速模型列表（测速页默认渲染当前用户可见的已启用模型为"待测速"）
        get("/api/speedtest/models") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, AdminApi.getSpeedTestModels(database, u), "ok")
        }
        // 单模型测速（前端逐个调用，测一个显示一个，对齐原APP缓冲流式刷新）
        post("/api/speedtest/one") {
            val u = call.requireAuth(database) ?: return@post
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: -1
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: ""
            // 权限：管理员可测全部；普通用户只能测自己可见的模型（公用+自己的）
            val model = database.getModelByKey(providerId, modelId)
            if (model == null) { AdminApi.fail(call, "模型不存在", 404); return@post }
            val visible = if (u.role == "admin") true else (model.isPublic || model.ownerId == u.id)
            if (!visible) { AdminApi.fail(call, "无权限测速该模型", 403); return@post }
            AdminApi.ok(call, AdminApi.speedTestOneModel(database, providerId, modelId), "ok")
        }
        // 启动后台批量测速（离开页面也在跑，回来看进度/结果；★v1.230 支持两个自动启停开关）
        post("/api/speedtest/start") {
            val u = call.requireAuth(database) ?: return@post
            if (SpeedTaskRunner.state.running) { AdminApi.ok(call, SpeedTaskRunner.snapshot(), "测速已在运行中"); return@post }
            val models = AdminApi.getSpeedTestModels(database, u)
            if (models.isEmpty()) { AdminApi.fail(call, "暂无待测速的模型", 400); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            // ★ v1.231 统一用 content 判断：JSON 布尔 true 的 content="true"、字符串 "true" 也是 "true"、数字 1 是 "1"
            fun boolOf(k: String, def: Boolean): Boolean = body[k]?.let {
                when {
                    it is JsonPrimitive -> it.content == "true" || it.content == "1"
                    else -> def
                }
            } ?: def
            val autoClose = boolOf("autoClose", false)
            val autoEnable = boolOf("autoEnable", true)
            SpeedTaskRunner.start(models.size)
            SpeedTaskRunner.consumeCancelFlag()  // ★ v1.268 新一轮开始先清取消标记
            // 后台协程逐个测速（不阻塞请求，前端轮询进度）
            kotlinx.coroutines.GlobalScope.launch {
                try {
                    for ((i, m) in models.withIndex()) {
                        // ★ v1.268 用户点「停止测速」→ 立即中断（已跑完的结果保留）
                        if (SpeedTaskRunner.shouldStop()) { println("[SpeedTest] 用户手动停止，已测 ${SpeedTaskRunner.state.done}/${SpeedTaskRunner.state.total}"); break }
                        SpeedTaskRunner.markCurrent(i, "${m["providerId"]}::${m["modelId"]}", (m["displayName"] as? String) ?: "")
                        val providerId = (m["providerId"] as? Number)?.toLong() ?: -1
                        val modelId = m["modelId"] as? String ?: ""
                        val r = AdminApi.speedTestOneModel(database, providerId, modelId, autoClose, autoEnable)
                        SpeedTaskRunner.addResult(r)
                        kotlinx.coroutines.delay(150) // 轻微间隔，避免上游风暴
                    }
                    // ★ v1.266 测速完成全量同步：重建首页排行/故障转移候选池（原缺这步 → 测速结果不生效）
                    runCatching {
                        GatewayScheduler.buildPipelineSortedModels(database)
                        println("[SpeedTest] 测速完成，已同步首页排行/故障转移候选池（${models.size} 个模型）")
                    }
                    SpeedTaskRunner.finish()
                } catch (e: Exception) {
                    SpeedTaskRunner.fail("测速异常: ${e.message}")
                }
            }
            AdminApi.ok(call, SpeedTaskRunner.snapshot(), "后台测速已启动")
        }
        // 轮询测速进度（离开页面后回来也能看到结果）
        get("/api/speedtest/progress") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, SpeedTaskRunner.snapshot(), "ok")
        }
        // ★ v1.268 停止测速（已跑完的结果保留，测速循环检测标记后 break）
        post("/api/speedtest/stop") {
            val u = call.requireAuth(database) ?: return@post
            val accepted = SpeedTaskRunner.requestStop()
            if (accepted) AdminApi.ok(call, SpeedTaskRunner.snapshot(), "已发送停止信号，当前模型测完即停")
            else AdminApi.ok(call, SpeedTaskRunner.snapshot(), "当前没有运行中的测速任务")
        }
        // 健康缓存（模型页每行显示测过状态）
        get("/api/speedtest/health") {
            val u = call.requireAuth(database) ?: return@get
            val cache = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
            AdminApi.ok(call, cache, "ok")
        }
        // ★ v1.255 测速排行（查询接口）
        get("/api/speedtest/rank") {
            val u = call.requireAuth(database) ?: return@get
            val health = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
                .associateBy { "${it["providerId"]}::${it["modelId"]}" }
            val rows = database.getEnabledModels().filter { u.role == "admin" || it.isPublic || it.ownerId == u.id }
                .map { m ->
                    val key = "${m.providerId}::${m.modelId}"
                    val h = health[key]
                    mapOf<String, Any?>(
                        "modelKey" to key, "providerId" to m.providerId, "modelId" to m.modelId,
                        "displayName" to m.displayName.ifBlank { m.modelId },
                        "isHealthy" to (h?.get("isHealthy") as? Boolean ?: true),
                        "ttftMs" to ((h?.get("ttftMs") as? Number)?.toLong() ?: -1L),
                        "tps" to ((h?.get("tps") as? Number)?.toDouble() ?: 0.0),
                        "totalMs" to ((h?.get("totalMs") as? Number)?.toLong() ?: -1L),
                        "lastCheckTime" to ((h?.get("lastCheckTime") as? Number)?.toLong() ?: 0L),
                        // ★ v1.275 补齐通道字段（与 /api/speedtest/models 对齐，供外部与调试消费）
                        "channelMask" to ((h?.get("channelMask") as? Number)?.toInt() ?: 0),
                        "channelCount" to ((h?.get("channelCount") as? Number)?.toInt() ?: 0),
                        "measured" to (h != null)
                    )
                }.sortedWith(compareByDescending<Map<String, Any?>> { it["isHealthy"] == true }
                    .thenByDescending { (it["tps"] as? Double) ?: 0.0 }
                    .thenBy { if ((it["ttftMs"] as? Long ?: -1L) < 0) Long.MAX_VALUE else (it["ttftMs"] as Long) })
            AdminApi.ok(call, mapOf("models" to rows, "best" to com.qitong.gateway.http.GatewayScheduler.bestSnapshot(), "count" to rows.size), "ok")
        }
        // ★ v1.255 故障切换状态
        get("/api/failover/status") {
            val u = call.requireAuth(database) ?: return@get
            val active = if (u.role == "admin") database.getConfig("active_model_key", "")
                else database.getUserConfig(u.id, "active_model_key", "")
            val pool = (if (u.role == "admin") database.getConfig("forced_pool_keys", "")
                else database.getUserConfig(u.id, "forced_pool_keys", "")).split(",").filter { it.isNotBlank() }
            val health = com.qitong.gateway.http.GatewayScheduler.healthCacheSnapshot()
            val healthy = health.filter { it["isHealthy"] == true }.sortedBy { (it["ttftMs"] as? Number)?.toLong() ?: Long.MAX_VALUE }
            val failing = health.filter { it["isHealthy"] != true }
            AdminApi.ok(call, mapOf(
                "autoFailover" to database.getConfig("auto_failover", "true").toBoolean(),
                "activeModelKey" to active,
                "forcedPool" to pool,
                "best" to com.qitong.gateway.http.GatewayScheduler.bestSnapshot(),
                "healthyCount" to healthy.size,
                "failingCount" to failing.size,
                "healthyCandidates" to healthy.take(10),
                "failingModels" to failing.take(10),
                "enabledModels" to database.getEnabledModels().size
            ), "ok")
        }
        // ★ v1.255 故障切换开关
        post("/api/failover/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val en = body["enabled"]?.let { it is JsonPrimitive && (it.content == "true" || it.content == "1") } ?: true
            database.setConfig("auto_failover", en.toString())
            database.addOpLog(u.id, u.username, "故障切换", "自动故障转移 ${if (en) "开启" else "关闭"}", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("autoFailover" to en), if (en) "自动故障转移已开启" else "自动故障转移已关闭")
        }
        // ★ v1.255 手动切换活跃模型
        post("/api/failover/switch") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val key = body["modelKey"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (key.isBlank()) { AdminApi.fail(call, "modelKey 不能为空", 400); return@post }
            val pid = key.substringBefore("::").toLongOrNull()
            val mid = key.substringAfter("::", "")
            val model = if (pid != null && mid.isNotBlank()) database.getModelByKey(pid, mid) else null
            if (model == null || !model.isEnabled) { AdminApi.fail(call, "模型不存在或未启用：$key", 400); return@post }
            if (u.role == "admin") database.setConfig("active_model_key", key) else database.setUserConfig(u.id, "active_model_key", key)
            database.addOpLog(u.id, u.username, "故障切换", "活跃模型手动切换为 $key", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("activeModelKey" to key), "已切换到 ${model.displayName.ifBlank { model.modelId }}")
        }
        // 传输明细（每次调用一条：上传/下载/token，对齐原APP TokenUsage；admin=全部，普通用户=自己）
        get("/api/usage/recent") {
            val u = call.requireAuth(database) ?: return@get
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 200
            AdminApi.ok(call, AdminApi.getUsageRecent(database, u, limit), "ok")
        }
        // 清理用量：普通用户清自己的；管理员清全部（用户独立管理）
        post("/api/usage/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role == "admin") database.clearTokenUsage()
            else database.clearTokenUsageByUser(u.id)
            AdminApi.ok(call, null, "用量已清理")
        }
        // ★ v1.107 按 API Key label 删除用量（普通用户只能删自己的；管理员可删任意）
        post("/api/usage/clear-key") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val label = body["label"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥标识无效", 400); return@post }
            val n = if (u.role == "admin") database.deleteTokenUsageByApiKey(label)
                else database.deleteTokenUsageByApiKey(label, u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已删除 $n 条记录")
        }
        // 删除单条用量记录：普通用户只能删自己的；管理员可删任何
        post("/api/usage/delete") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "记录ID无效", 400); return@post }
            val ok = if (u.role == "admin") database.deleteTokenUsage(id)
                else database.deleteTokenUsage(id, u.id)
            if (ok) AdminApi.ok(call, null, "记录已删除")
            else AdminApi.fail(call, "删除失败（只能删自己的记录）", 403)
        }
        // 按模型清理用量：普通用户删自己该模型；管理员删任意
        post("/api/usage/clear-model") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "模型Key无效", 400); return@post }
            val n = if (u.role == "admin") database.deleteTokenUsageByModel(modelKey)
                else database.deleteTokenUsageByModel(modelKey, u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已清理 $n 条记录")
        }

        // 配置
        get("/api/config") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getAllConfig(database)) }
        // ★ v85 更新历史（前端/QQ/微信/qtai-sj 都能查更新了啥）
        get("/api/update-logs") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getUpdateLogs(50), "ok")
        }
        post("/api/config") {
            val u = call.requireAuth(database) ?: return@post
            // 修改系统配置需权限：admin 或 system.config
            if (!AdminApi.hasPerm(u, AdminApi.Perm.SYS_CONFIG)) { AdminApi.fail(call, "无权限修改系统配置", 403); return@post }
            val body = call.receive<JsonObject>()
            AdminApi.setConfigs(database, body)
            AdminApi.ok(call, null, "已保存")
        }
        // ★ v93 响应缓存统计/清理（后台设置页 + 沙盒 cache_stats 共用）
        get("/api/config/cache-stats") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val (total, hits) = database.getResponseCacheStats()
            AdminApi.ok(call, mapOf("total" to total, "hits" to hits), "ok")
        }
        post("/api/config/cache-clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearResponseCache()
            AdminApi.ok(call, null, "缓存已清空")
        }

        // 统计（admin=全量，普通用户=自己）
        get("/api/stats") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", AdminApi.getStats(database, u))
            }, 200)
        }
                // ★ v1.166 套餐统计报表（管理员）：各套餐用户分布 + 续费收入 + 到期预警
        get("/api/admin/plan-stats") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val users = database.getUsers()
            val now = System.currentTimeMillis()
            val names = mapOf("free" to "免费版", "quota" to "额度版", "subscription" to "订阅版", "agent" to "代理版", "business" to "商业版")
            val dist = LinkedHashMap<String, Int>()
            var activePaid = 0; var expired = 0; var expiringSoon = 0
            for (usr in users) {
                dist[usr.plan] = (dist[usr.plan] ?: 0) + 1
                if (usr.plan != "free") {
                    if (usr.planExpireAt == 0L || usr.planExpireAt > now) activePaid++
                    else expired++
                    if (usr.planExpireAt > now && usr.planExpireAt - now < 7L*24*3600*1000) expiringSoon++
                }
            }
            val planRows = dist.map { (pl, cnt) -> mapOf("plan" to pl, "name" to (names[pl] ?: pl), "count" to cnt) }
            AdminApi.ok(call, mapOf(
                "totalUsers" to users.size,
                "distribution" to planRows,
                "activePaid" to activePaid,
                "expired" to expired,
                "expiringSoon" to expiringSoon,
                "totalRecharge" to users.sumOf { it.totalRecharge },
                "totalBalance" to users.sumOf { it.balance }
            ), "ok")
        }
        // ★ v1.126 全部模型价格表（前端「模型价格表」菜单；★v1.166 管理员可增删改自定义价格）
        get("/api/prices") {
            val u = call.requireAuth(database) ?: return@get
            val isAdmin = u.role == "admin"
            // 合并：内置表 + 数据库自定义表（自定义覆盖同名校内置）
            val builtin = com.qitong.gateway.http.PricingTable.table()
            val custom = database.getAllModelPrices()
            val merged = builtin.toMutableMap()
            custom.forEach { c ->
                val mid = (c["modelId"] as? String) ?: return@forEach
                merged[mid] = mapOf(
                    "input" to (c["inputPrice"] ?: 0.0),
                    "output" to (c["outputPrice"] ?: 0.0),
                    "default" to false,
                    "custom" to true
                )
            }
            AdminApi.ok(call, mapOf(
                "defaultPrice" to com.qitong.gateway.http.PricingTable.DEFAULT_PRICE,
                "outputMultiplier" to com.qitong.gateway.http.PricingTable.OUTPUT_MULTIPLIER,
                "table" to merged,
                "customList" to custom,   // 自定义价格明细（管理员增删改用）
                "isAdmin" to isAdmin
            ), "ok")
        }
        // ★ v1.166 管理员保存/新增模型价格
        post("/api/prices") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@post }
            val body = call.receive<JsonObject>()
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "模型ID不能为空", 400); return@post }
            val inputPrice = body["inputPrice"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val outputPrice = body["outputPrice"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: (inputPrice * com.qitong.gateway.http.PricingTable.OUTPUT_MULTIPLIER)
            if (inputPrice < 0 || outputPrice < 0) { AdminApi.fail(call, "价格不能为负数", 400); return@post }
            database.saveModelPrice(modelId.trim(), inputPrice, outputPrice)
            database.addOpLog(u.id, u.username, "价格表", "保存模型价格 $modelId：¥$inputPrice/$outputPrice", call.request.local.remoteHost)
            AdminApi.ok(call, null, "价格已保存（$modelId：输入¥$inputPrice / 输出¥$outputPrice）")
        }
        // ★ v1.166 管理员删除模型价格
        delete("/api/prices/{modelId}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@delete }
            val modelId = call.parameters["modelId"] ?: return@delete
            val ok = database.deleteModelPrice(modelId)
            if (ok) { database.addOpLog(u.id, u.username, "价格表", "删除模型价格 $modelId", call.request.local.remoteHost); AdminApi.ok(call, null, "已删除 $modelId 自定义价格") }
            else AdminApi.fail(call, "该模型没有自定义价格", 404)
        }
        // ★ v1.166 管理员清空全部自定义价格
        post("/api/prices/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可维护价格表", 403); return@post }
            val n = database.clearAllModelPrices()
            database.addOpLog(u.id, u.username, "价格表", "清空全部自定义价格 $n 条", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条自定义价格")
        }
        // ★ v1.166 模型映射（外部请求名 -> 内部模型有序列表，按序故障转移）
        // ★ v1.170 显示名需求：普通用户也能管理自己的别名映射（管理员=全局全部；用户=全局+自己的）
        get("/api/model-mappings") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.170 管理员看全部；普通用户只看全局+自己的（不含他人私有别名）
            val ownerId = if (u.role == "admin") 0L else u.id
            AdminApi.ok(call, database.getModelMappings(ownerId), "ok")
        }
        post("/api/model-mappings") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val alias = body["alias"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "映射名不能为空", 400); return@post }
            val targets = body["targets"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "目标模型不能为空", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            // ★ v1.170 归属：管理员(或显式全局)→ownerId=0 全局共享；普通用户→自己的 owner_id
            val ownerId = if (u.role == "admin" && (body["isGlobal"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != false)) 0L else u.id
            // 撞名检查：别名已被他人占用 → 拒绝（不给提示信息以免泄露他人别名存在）
            database.saveModelMapping(alias, targets, enabled, ownerId)
            database.addOpLog(u.id, u.username, "模型映射", "保存 $alias -> $targets", call.request.local.remoteHost)
            AdminApi.ok(call, null, "映射 $alias 已保存")
        }
        delete("/api/model-mappings/{alias}") {
            val u = call.requireAuth(database) ?: return@delete
            val alias = call.parameters["alias"] ?: return@delete
            // ★ v1.170 归属保护：管理员可删任意；普通用户只能删自己的
            val ownerId = if (u.role == "admin") 0L else u.id
            if (database.deleteModelMapping(alias, ownerId)) { database.addOpLog(u.id, u.username, "模型映射", "删除 $alias", call.request.local.remoteHost); AdminApi.ok(call, null, "已删除映射 $alias") }
            else AdminApi.fail(call, "映射不存在或无权限", 404)
        }
        post("/api/model-mappings/clear") {
            val u = call.requireAuth(database) ?: return@post
            // ★ v1.170 管理员清全部；普通用户只清自己的
            val n = if (u.role == "admin") database.clearModelMappings() else database.clearModelMappings(u.id)
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条映射")
        }
        // ★ v1.166 表达式计费规则（条件：模型/角色/时段 → 覆盖价或倍率）
        get("/api/pricing-rules") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getPricingRules(), "ok")
        }
        post("/api/pricing-rules") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "规则名不能为空", 400); return@post }
            val modelPattern = body["modelPattern"]?.jsonPrimitive?.content?.trim() ?: ""
            val role = body["role"]?.jsonPrimitive?.content?.trim() ?: ""
            val timeRange = body["timeRange"]?.jsonPrimitive?.content?.trim() ?: ""
            val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: -1.0
            val multiplier = body["multiplier"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 1.0
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.savePricingRule(id, name, modelPattern, role, timeRange, price, multiplier, enabled)
            database.addOpLog(u.id, u.username, "计费规则", "保存 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, "计费规则 $name 已保存")
        }
        delete("/api/pricing-rules/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deletePricingRule(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/pricing-rules/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val n = database.clearPricingRules()
            AdminApi.ok(call, mapOf("deleted" to n), "已清空 $n 条规则")
        }
        // ★ v1.166 渠道分组（用户选组不选具体模型；模型可归组）
        get("/api/channel-groups") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "groups" to database.getChannelGroups(),
                "models" to database.getModels().map { m -> mapOf("id" to m.id, "modelId" to m.modelId, "channelGroup" to m.channelGroup) }
            ), "ok")
        }
        post("/api/channel-groups") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: run { AdminApi.fail(call, "组名不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content?.trim() ?: ""
            database.saveChannelGroup(name, description)
            AdminApi.ok(call, null, "渠道分组 $name 已保存")
        }
        delete("/api/channel-groups/{name}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val name = call.parameters["name"] ?: return@delete
            database.deleteChannelGroup(name)
            AdminApi.ok(call, null, "已删除分组 $name")
        }
        // 给模型设置渠道分组
        post("/api/models/{id}/group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val body = call.receive<JsonObject>()
            val group = body["group"]?.jsonPrimitive?.content?.trim() ?: ""
            val m = database.getModelById(id) ?: run { AdminApi.fail(call, "模型不存在", 404); return@post }
            database.updateModel(m.copy(channelGroup = group))
            AdminApi.ok(call, null, "模型 ${m.modelId} 已归入分组「$group」")
        }
        // ★ v1.126 系统监控（实时快照：CPU/内存/磁盘/网络/负载）
        get("/api/monitor") {
            call.requireAuth(database) ?: return@get
            AdminApi.ok(call, com.qitong.gateway.monitor.SystemMonitor.snapshot(), "ok")
        }
        // ★ v1.124 备份中心：列表 / 执行备份 / 恢复
        get("/api/backups") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("list" to com.qitong.gateway.monitor.BackupManager.listBackups()), "ok")
        }
        post("/api/backups") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            runCatching {
                val path = com.qitong.gateway.monitor.BackupManager.backup(database.jdbcUrl())
                AdminApi.ok(call, mapOf("path" to path), "备份完成")
            }.getOrElse { e -> AdminApi.fail(call, "备份失败：${e.message}", 500) }
        }
        post("/api/backups/restore") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content ?: ""
            if (name.isBlank()) { AdminApi.fail(call, "备份名不能为空", 400); return@post }
            val ok = runCatching { com.qitong.gateway.monitor.BackupManager.restore(name, database.dbPath()) }.getOrDefault(false)
            if (ok) AdminApi.ok(call, null, "已恢复，重启容器生效")
            else AdminApi.fail(call, "恢复失败（备份文件不存在）", 400)
        }

        // 密钥
        get("/api/keys") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleApiKeys(database, u)) }
        post("/api/keys") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            if (AdminApi.addApiKey(database, body, u)) AdminApi.ok(call, null, "添加成功")
            else AdminApi.fail(call, "密钥已存在或无效", 400)
        }
        delete("/api/keys/{key}") {
            val key = call.parameters["key"] ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteApiKey(database, key, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该密钥", 403)
        }

        // 路由规则
        get("/api/rules") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, AdminApi.getVisibleRules(database, u)) }
        post("/api/rules") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = AdminApi.saveRule(database, body, u)
            if (id < 0) AdminApi.fail(call, "无权限管理该规则", 403)
            else AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/rules/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (AdminApi.deleteRule(database, id, u)) AdminApi.ok(call, null, "已删除")
            else AdminApi.fail(call, "无权限删除该规则", 403)
        }

        // ============ ★ v1.193 微信公众号（webhook 回调模式，仅管理员管理） ============
        fun requireAdminMp(u: com.qitong.gateway.model.User): Boolean = u.role == "admin"

        // ★ 公众号 webhook 接收：GET=URL验证，POST=消息
        get("/mp/webhook/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val bot = database.getMpBotById(id) ?: return@get
            val token = (bot["token"] as? String) ?: ""
            val signature = call.request.queryParameters["signature"] ?: ""
            val timestamp = call.request.queryParameters["timestamp"] ?: ""
            val nonce = call.request.queryParameters["nonce"] ?: ""
            val echostr = call.request.queryParameters["echostr"] ?: ""
            if (token.isBlank()) { call.respondText("fail"); return@get }
            val echo = com.qitong.gateway.mpx.MpBotManager.handleVerify(token, signature, timestamp, nonce, echostr)
            call.respondText(if (echo.isBlank()) "signature error" else echo)
        }
        post("/mp/webhook/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val bot = database.getMpBotById(id) ?: run { call.respondText(""); return@post }
            // 微信服务器带 query 参数过来（安全模式还带 encrypt_type/msg_signature），body 是 XML
            val xmlText = call.receiveText()
            val isEncrypted = call.request.queryParameters["encrypt_type"] == "aes"
            val reply = com.qitong.gateway.mpx.MpBotManager.handleMessage(
                database, bot, xmlText, isEncrypted,
                call.request.queryParameters["msg_signature"],
                call.request.queryParameters["timestamp"] ?: "",
                call.request.queryParameters["nonce"] ?: ""
            )
            call.respondText(reply, ContentType.Text.Xml.withCharset(Charsets.UTF_8))
        }

        // 公众号列表
        get("/api/mp/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            AdminApi.ok(call, database.getMpBots(), "ok")
        }
        // 保存公众号（新增/编辑）
        post("/api/mp/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            // 编辑时不留空覆盖：token/secret 未填则保留原值
            val old = if (id > 0) database.getMpBotById(id) else null
            val appid = body["appid"]?.jsonPrimitive?.content?.trim().orEmpty()
            var appSecret = body["appSecret"]?.jsonPrimitive?.content?.trim().orEmpty()
            var token = body["token"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (appSecret.isEmpty() && old != null) appSecret = (old["appSecret"] as? String).orEmpty()
            if (token.isEmpty() && old != null) token = (old["token"] as? String).orEmpty()
            if (appid.isEmpty() || (token.isEmpty() && appSecret.isEmpty())) {
                AdminApi.fail(call, "AppID 不能为空，且 Token/AppSecret 至少填一个", 400)
                return@post
            }
            val encodingAesKey = body["encodingAesKey"]?.jsonPrimitive?.content?.trim().orEmpty()
            val encryptMode = body["encryptMode"]?.jsonPrimitive?.content ?: "plain"
            val botId = database.saveMpBot(mapOf(
                "id" to id,
                "name" to (body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { appid }),
                "appid" to appid,
                "appSecret" to appSecret,
                "token" to token,
                "encodingAesKey" to encodingAesKey,
                "encryptMode" to encryptMode,
                "enabled" to (body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "aiModel" to (body["aiModel"]?.jsonPrimitive?.content?.trim()?.ifBlank { "qtai-sj" } ?: "qtai-sj"),
                "systemPrompt" to (body["systemPrompt"]?.jsonPrimitive?.content ?: ""),
                "welcome" to (body["welcome"]?.jsonPrimitive?.content ?: ""),
                "aiEnabled" to (body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "keywordEnabled" to (body["keywordEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true),
                "defaultReply" to (body["defaultReply"]?.jsonPrimitive?.content ?: ""),
                "bindAccountId" to (body["bindAccountId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L)
            ))
            database.addOpLog(u.id, u.username, "公众号", "保存公众号 ${appid}（id=$botId）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to botId), "公众号已保存")
        }
        // 删除公众号
        delete("/api/mp/bots/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMpBot(id)
            database.addOpLog(u.id, u.username, "公众号", "删除公众号 id=$id", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已删除")
        }
        // 公众号关键词规则列表
        get("/api/mp/keywords") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            if (botId <= 0) { AdminApi.fail(call, "缺少 botId", 400); return@get }
            AdminApi.ok(call, database.getMpKeywords(botId), "ok")
        }
        // 保存关键词规则
        post("/api/mp/keywords") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val kid = database.saveMpKeyword(mapOf(
                "id" to id,
                "botId" to (body["botId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L),
                "trigger" to (body["trigger"]?.jsonPrimitive?.content ?: ""),
                "matchType" to (body["matchType"]?.jsonPrimitive?.content ?: "contains"),
                "action" to (body["action"]?.jsonPrimitive?.content ?: "reply"),
                "content" to (body["content"]?.jsonPrimitive?.content ?: ""),
                "enabled" to (body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true)
            ))
            AdminApi.ok(call, mapOf("id" to kid), "关键词已保存")
        }
        // 删除关键词
        delete("/api/mp/keywords/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMpKeyword(id)
            AdminApi.ok(call, null, "已删除")
        }
        // 公众号粉丝列表
        get("/api/mp/fans") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            if (botId <= 0) { AdminApi.fail(call, "缺少 botId", 400); return@get }
            AdminApi.ok(call, database.getMpFans(botId), "ok")
        }
        // 公众号日志
        get("/api/mp/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminMp(u)) { AdminApi.fail(call, "仅管理员可管理公众号", 403); return@get }
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getMpLogs(botId, 50), "ok")
        }

        // ============ ★ v1.194 知识库（RAG：多库/文档上传分块/检索） ============
        // 知识库列表（管理员全部；普通用户=全局+自己的+公开）
        get("/api/kb/bases") {
            val u = call.requireAuth(database) ?: return@get
            val isAdmin = u.role == "admin"
            AdminApi.ok(call, database.getKbBases(if (isAdmin) 0L else u.id), "ok")
        }
        // 新建知识库
        post("/api/kb/bases") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "知识库名称不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content ?: ""
            val isPublic = body["isPublic"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            val id = database.createKbBase(name, description, if (u.role == "admin") 0L else u.id, isPublic)
            database.addOpLog(u.id, u.username, "知识库", "创建知识库 $name", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to id), "知识库「$name」已创建")
        }
        // 更新知识库
        post("/api/kb/bases/{id}") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            // 权限：管理员或 owner
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "名称不能为空", 400); return@post }
            val description = body["description"]?.jsonPrimitive?.content ?: ""
            val isPublic = body["isPublic"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            database.updateKbBase(id, name, description, isPublic)
            AdminApi.ok(call, null, "已更新")
        }
        // 删除知识库
        delete("/api/kb/bases/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@delete }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@delete }
            database.deleteKbBase(id)
            database.addOpLog(u.id, u.username, "知识库", "删除知识库 ${kb["name"]}", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已删除")
        }
        // 知识库文档列表
        get("/api/kb/docs") {
            val u = call.requireAuth(database) ?: return@get
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@get }
            AdminApi.ok(call, database.getKbDocs(kbId), "ok")
        }
        // 上传文档到知识库（文本内容直接入库分块；接收 JSON {kbId, title, content}）
        post("/api/kb/docs") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val title = body["title"]?.jsonPrimitive?.content?.trim().orEmpty()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            if (content.isBlank()) { AdminApi.fail(call, "文档内容不能为空", 400); return@post }
            val docName = title.ifBlank { "文档${System.currentTimeMillis() % 100000}" }
            val docId = database.addKbDoc(kbId, docName, "$docName.txt", content.length.toLong())
            val chunks = com.qitong.gateway.kb.KBEngine.chunkText(content)
            database.addKbChunks(kbId, docId, chunks)
            database.clearKbVectors(kbId)
            database.addOpLog(u.id, u.username, "知识库", "上传文档 $docName（${chunks.size} 分块）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("docId" to docId, "chunks" to chunks.size), "已上传并分块 ${chunks.size} 段")
        }
        // ★ v1.246 上传文件到知识库（JSON + Base64，支持 PDF/DOCX/TXT/MD；前端选文件自动转 Base64）
        post("/api/kb/upload") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            val fileName = (body["filename"]?.jsonPrimitive?.content ?: "").trim().ifBlank { "文档.txt" }
            val b64 = body["contentBase64"]?.jsonPrimitive?.content ?: ""
            if (b64.isBlank()) { AdminApi.fail(call, "文件内容为空", 400); return@post }
            if (b64.length > 40_000_000) { AdminApi.fail(call, "文件过大（上限约 25MB）", 413); return@post }
            val bytes = runCatching { java.util.Base64.getDecoder().decode(b64.replace(Regex("\\s"), "")) }
                .getOrElse { AdminApi.fail(call, "文件编码无效", 400); return@post }
            if (bytes.size > 25 * 1024 * 1024) { AdminApi.fail(call, "文件过大（上限 25MB）", 413); return@post }
            val text = runCatching { com.qitong.gateway.kb.DocumentParser.parse(fileName, bytes) }
                .getOrElse { e -> AdminApi.fail(call, e.message ?: "解析失败", 400); return@post }
            if (text.isBlank()) { AdminApi.fail(call, "文件解析后没有文字内容", 400); return@post }
            val docName = (body["title"]?.jsonPrimitive?.content ?: "").trim().ifBlank { fileName.substringBeforeLast('.') }
            val docId = database.addKbDoc(kbId, docName, fileName, text.length.toLong())
            val chunks = com.qitong.gateway.kb.KBEngine.chunkText(text)
            database.addKbChunks(kbId, docId, chunks)
            database.clearKbVectors(kbId)
            database.addOpLog(u.id, u.username, "知识库", "上传文件 $fileName（${chunks.size} 分块）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("docId" to docId, "chunks" to chunks.size, "chars" to text.length, "title" to docName), "已解析 $fileName，分块 ${chunks.size} 段")
        }
        // 删除文档
        delete("/api/kb/docs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val docId = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            database.deleteKbDoc(docId, kbId)
            database.clearKbVectors(kbId)
            AdminApi.ok(call, null, "文档已删除")
        }
        // 清空知识库文档
        post("/api/kb/bases/{id}/clear") {
            val u = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val kb = database.getKbBaseById(id) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@post }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearKbDocs(id)
            database.clearKbVectors(id)
            AdminApi.ok(call, null, "知识库已清空")
        }
        // ★ v1.249 知识库语义检索配置（embedding 模型 + 重建向量）
        get("/api/kb/embedding") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val cfg = database.getConfig("kb_embedding_model", "")
            val model = com.qitong.gateway.kb.KBEngine.resolveEmbeddingModel(database)
            val models = runCatching { database.getModels().filter { it.isEnabled } }.getOrDefault(emptyList())
            AdminApi.ok(call, mapOf(
                "configured" to cfg,
                "activeModel" to (model?.modelId ?: ""),
                "activeName" to (model?.displayName ?: ""),
                "models" to models.map { mapOf("modelId" to it.modelId, "displayName" to it.displayName) }
            ), "ok")
        }
        post("/api/kb/embedding") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val model = body["model"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.setConfig("kb_embedding_model", model)
            val active = com.qitong.gateway.kb.KBEngine.resolveEmbeddingModel(database)
            AdminApi.ok(call, mapOf("activeModel" to (active?.modelId ?: "")), if (model.isBlank()) "已改为自动识别（当前：${active?.modelId ?: "无可用模型"}）" else "已指定 embedding 模型：$model")
        }
        post("/api/kb/reindex") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val kbId = body["kbId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            if (kbId <= 0) { AdminApi.fail(call, "缺少 kbId", 400); return@post }
            val (n, msg) = com.qitong.gateway.kb.KBEngine.reindex(database, kbId)
            AdminApi.ok(call, mapOf("count" to n), msg)
        }

        // ===== ★ v1.247 消息渠道：飞书 / 钉钉 / Slack / Discord / 自定义 Webhook =====
        get("/api/channels") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, database.getChannels(), "ok")
        }
        post("/api/channels") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "渠道名称不能为空", 400); return@post }
            val type = (body["type"]?.jsonPrimitive?.content ?: "custom").trim().lowercase()
            val allowed = setOf("feishu", "lark", "dingtalk", "slack", "discord", "custom")
            if (type !in allowed) { AdminApi.fail(call, "不支持的渠道类型：$type", 400); return@post }
            val webhookUrl = body["webhookUrl"]?.jsonPrimitive?.content?.trim().orEmpty()
            val secret = body["secret"]?.jsonPrimitive?.content?.trim().orEmpty()
            val aiEnabled = body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                ?: body["aiEnabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val newId = database.saveChannel(id, name, type, webhookUrl, secret, aiEnabled)
            database.addOpLog(u.id, u.username, "消息渠道", "${if (id > 0) "更新" else "创建"}渠道 $name（$type）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to newId), if (id > 0) "渠道已更新" else "渠道已创建")
        }
        delete("/api/channels/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteChannel(id)
            AdminApi.ok(call, null, "渠道已删除")
        }
        post("/api/channels/{id}/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val text = "🔔 綦桐AI网关测试消息（渠道「${ch["name"]}」已连通）"
            val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
            database.addChannelLog(id, "out", text, ok, detail)
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "测试消息已发送：$detail" else "发送失败：$detail")
        }
        post("/api/channels/{id}/send") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val body = call.receive<JsonObject>()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            if (text.isBlank()) { AdminApi.fail(call, "消息内容不能为空", 400); return@post }
            val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
            database.addChannelLog(id, "out", text, ok, detail)
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "已发送" else "发送失败：$detail")
        }
        // ★ v1.248 渠道定时推送（cron 5 字段）
        get("/api/channels/{id}/schedules") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val list = database.getChannelSchedules(id).map { m ->
                HashMap(m).apply { put("nextRun", com.qitong.gateway.platform.ChannelScheduler.nextRunOf(database, m["id"] as Long, m["cron"] as? String ?: "") ?: 0L) }
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/channels/{id}/schedules") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val channelId = call.parameters["id"]?.toLongOrNull() ?: return@post
            if (database.getChannelById(channelId) == null) { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "定时推送" }
            val cron = body["cron"]?.jsonPrimitive?.content?.trim().orEmpty()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val aiPrompt = body["aiPrompt"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (cron.isBlank() || com.qitong.gateway.sandbox.CronExpression.parse(cron) == null) {
                AdminApi.fail(call, "cron 格式不对，示例：0 8 * * *（每天 8:00）", 400); return@post
            }
            if (content.isBlank() && aiPrompt.isBlank()) { AdminApi.fail(call, "推送内容或 AI 提示词至少要填一个", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
                ?: body["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val targetType = (body["targetType"]?.jsonPrimitive?.content ?: "channel").trim().lowercase()
            val targetId = body["targetId"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (targetType != "channel" && targetId.isBlank()) { AdminApi.fail(call, "QQ群/微信推送要填目标 ID", 400); return@post }
            val newId = database.saveChannelSchedule(id, channelId, name, cron, content, aiPrompt, targetType, targetId, enabled)
            database.addOpLog(u.id, u.username, "消息渠道", "保存定时推送 $name（$cron）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("id" to newId), "定时推送已保存")
        }
        delete("/api/schedules/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteChannelSchedule(id)
            AdminApi.ok(call, null, "定时推送已删除")
        }
        post("/api/schedules/{id}/run") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val sch = database.getChannelSchedules().firstOrNull { (it["id"] as Long) == id }
                ?: run { AdminApi.fail(call, "计划不存在", 404); return@post }
            val targetType = (sch["targetType"] as? String ?: "channel").lowercase()
            val targetId = (sch["targetId"] as? String).orEmpty()
            val ch = if (targetType == "channel") database.getChannelById(targetId.toLongOrNull() ?: (sch["channelId"] as Long)) else null
            if (targetType == "channel" && ch == null) { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val aiPrompt = (sch["aiPrompt"] as? String).orEmpty().trim()
            val text = if (aiPrompt.isNotBlank()) com.qitong.gateway.platform.ChannelManager.generate(database, aiPrompt)
                else com.qitong.gateway.platform.ChannelScheduler.render((sch["content"] as? String).orEmpty(), ch ?: mapOf("name" to targetId), sch)
            val (ok, detail) = when (targetType) {
                "qq_group" -> {
                    val r = com.qitong.gateway.qq.QqBotManager.sendActiveGreetToGroup(targetId, text)
                    r to (if (r) "QQ群 $targetId 已发送" else "QQ群发送失败（群 openid 不对或 QQ 机器人未启用/离线）")
                }
                "weixin" -> {
                    val r = com.qitong.gateway.weixin.WeixinBotManager.sendActiveGreet(targetId, text)
                    r to (if (r) "微信 $targetId 已发送" else "微信发送失败（openid 不对或微信机器人离线）")
                }
                else -> com.qitong.gateway.platform.ChannelManager.send(ch!!, text)
            }
            if (ch != null) database.addChannelLog(ch["id"] as Long, "sched", text, ok, detail)
            if (ok) database.markChannelScheduleRun(id, System.currentTimeMillis())
            AdminApi.ok(call, mapOf("ok" to ok, "detail" to detail), if (ok) "已立即推送：$detail" else "推送失败：$detail")
        }
        get("/api/channels/{id}/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val limit = call.queryParameters["limit"]?.toIntOrNull() ?: 50
            AdminApi.ok(call, database.getChannelLogs(id, limit), "ok")
        }
        post("/api/channels/broadcast") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            if (text.isBlank()) { AdminApi.fail(call, "消息内容不能为空", 400); return@post }
            val ids = body["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.toLongOrNull() } ?: emptyList()
            val targets = database.getChannels().filter { ids.isEmpty() || (it["id"] as Long) in ids }
            if (targets.isEmpty()) { AdminApi.fail(call, "没有可发送的渠道", 400); return@post }
            val results = targets.map { ch ->
                val (ok, detail) = com.qitong.gateway.platform.ChannelManager.send(ch, text)
                database.addChannelLog(ch["id"] as Long, "out", text, ok, detail)
                mapOf("id" to ch["id"], "name" to ch["name"], "ok" to ok, "detail" to detail)
            }
            val okCount = results.count { it["ok"] == true }
            AdminApi.ok(call, results, "群发完成：成功 $okCount / ${results.size}")
        }
        // 入站回调（无需登录，靠 token 鉴权；飞书 URL 校验 challenge 也走这里）
        get("/api/channels/{id}/inbound") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@get }
            val token = call.queryParameters["token"] ?: ""
            val secret = (ch["secret"] as? String).orEmpty()
            if (secret.isNotBlank() && token != secret) { AdminApi.fail(call, "token 校验失败", 403); return@get }
            val challenge = call.queryParameters["challenge"] ?: ""
            if (challenge.isNotBlank()) { call.respondText(org.json.JSONObject().put("challenge", challenge).toString(), contentType = io.ktor.http.ContentType.Application.Json); return@get }
            AdminApi.ok(call, mapOf("channel" to ch["name"], "type" to ch["type"]), "入站地址正常，请用 POST 发送消息")
        }
        post("/api/channels/{id}/inbound") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val ch = database.getChannelById(id) ?: run { AdminApi.fail(call, "渠道不存在", 404); return@post }
            val token = call.queryParameters["token"] ?: (call.request.headers["X-Channel-Token"] ?: "")
            val secret = (ch["secret"] as? String).orEmpty()
            if (secret.isNotBlank() && token != secret) { AdminApi.fail(call, "token 校验失败", 403); return@post }
            val raw = call.receiveText()
            val challenge = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("challenge")?.jsonPrimitive?.contentOrNull
            if (!challenge.isNullOrBlank()) { call.respondText(org.json.JSONObject().put("challenge", challenge).toString(), contentType = io.ktor.http.ContentType.Application.Json); return@post }
            val type = (ch["type"] as? String ?: "custom")
            val text = com.qitong.gateway.platform.ChannelManager.extractText(raw, type)
            if (text.isBlank()) { AdminApi.ok(call, null, "空消息已忽略"); return@post }
            val user = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("user")?.jsonPrimitive?.contentOrNull
                ?: "channel-user"
            val group = runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.jsonObject?.get("group")?.jsonPrimitive?.contentOrNull ?: ""
            val aiEnabled = (ch["aiEnabled"] as? Boolean) ?: true
            val reply = if (aiEnabled) com.qitong.gateway.platform.ChannelManager.reply(database, type, text, user, group)
                else (runCatching { com.qitong.gateway.plugin.PluginManager.onMessage(text, "channel:$type", user, group, user) }.getOrNull() ?: "")
            database.addChannelLog(id, "in", text, true, "user=$user")
            if (reply.isNotBlank() && (ch["webhookUrl"] as? String ?: "").isNotBlank()) {
                val (ok, detail) = runCatching { com.qitong.gateway.platform.ChannelManager.send(ch, reply) }.getOrElse { false to (it.message ?: "发送失败") }
                database.addChannelLog(id, "out", reply, ok, detail)
            }
            AdminApi.ok(call, mapOf("reply" to reply), "已处理")
        }
        // 知识库检索测试（管理页/调试用）
        get("/api/kb/search") {
            val u = call.requireAuth(database) ?: return@get
            val kbId = call.queryParameters["kbId"]?.toLongOrNull() ?: 0L
            val query = call.queryParameters["query"] ?: ""
            if (kbId <= 0 || query.isBlank()) { AdminApi.fail(call, "需要 kbId + query", 400); return@get }
            val kb = database.getKbBaseById(kbId) ?: run { AdminApi.fail(call, "知识库不存在", 404); return@get }
            if (u.role != "admin" && (kb["ownerId"] as? Long) != u.id && (kb["isPublic"] as? Boolean) != true) { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.kb.KBEngine.search(database, kbId, query, 5), "ok")
        }

        // ★ v1.195 多子 Agent 任务管理（管理员看全部；普通用户看自己的）
        get("/api/subagent/tasks") {
            val u = call.requireAuth(database) ?: return@get
            val status = call.queryParameters["status"]?.takeIf { it.isNotBlank() }
            AdminApi.ok(call, database.getSubagentTasks(if (u.role == "admin") 0L else u.id, status, 30), "ok")
        }
        delete("/api/subagent/tasks/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val task = database.getSubagentTaskById(id) ?: run { AdminApi.fail(call, "任务不存在", 404); return@delete }
            if (u.role != "admin" && (task["parentUserId"] as? Long) != u.id) { AdminApi.fail(call, "无权限", 403); return@delete }
            database.deleteSubagentTask(id)
            AdminApi.ok(call, null, "已删除")
        }

        // ============ QQ 开放平台机器人（仅管理员） ============
        fun requireAdminQQ(u: com.qitong.gateway.model.User): Boolean = u.role == "admin"

        get("/api/qq/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@get }
            val list = database.getQqBots().map { row ->
                val id = row["id"] as Long
                val st = com.qitong.gateway.qq.QqBotManager.statusOf(id)
                row + mapOf(
                    "online" to (st.status == com.qitong.gateway.qq.QqBotStatus.ONLINE),
                    "status" to st.status.name,
                    "lastError" to st.lastError,
                    "messagesHandled" to st.messagesHandled,
                    "readyAt" to st.readyAt
                )
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/qq/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            val body = call.receive<JsonObject>()
            val appid = body["appid"]?.jsonPrimitive?.content?.trim().orEmpty()
            var token = body["token"]?.jsonPrimitive?.content?.trim().orEmpty()
            var appSecret = body["appSecret"]?.jsonPrimitive?.content?.trim().orEmpty()
            val useSandbox = body["useSandbox"]?.jsonPrimitive?.content?.toBoolean() ?: false
            if (appid.isBlank()) { AdminApi.fail(call, "AppID 不能为空", 400); return@post }
            // 编辑已有机器人时，Token/AppSecret 留空则沿用原值
            val existing = database.getQqBotByAppid(appid)
            if (token.isBlank()) token = (existing?.get("token") as? String).orEmpty()
            if (appSecret.isBlank()) appSecret = (existing?.get("appSecret") as? String).orEmpty()
            if (token.isBlank() && appSecret.isBlank()) { AdminApi.fail(call, "AppID、Token/AppSecret 不能同时为空", 400); return@post }
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            val aiModel = body["aiModel"]?.jsonPrimitive?.content?.trim()?.ifBlank { "qtai-sj" } ?: "qtai-sj"
            val systemPrompt = body["systemPrompt"]?.jsonPrimitive?.content ?: ""
            val welcome = body["welcome"]?.jsonPrimitive?.content ?: ""
            val id = database.upsertQqBot(appid, token, appSecret, useSandbox, name, enabled, aiModel, systemPrompt, welcome)
            // 保存后立即按启用状态拉起/停止
            val fresh = database.getQqBotById(id)
            if (fresh != null) {
                if (enabled) {
                    com.qitong.gateway.qq.QqBotManager.startBot(com.qitong.gateway.qq.QqBot(
                        id = id, appid = appid, token = token, appSecret = appSecret, useSandbox = useSandbox,
                        name = name, enabled = true, aiModel = aiModel, systemPrompt = systemPrompt, welcome = welcome
                    ))
                } else {
                    com.qitong.gateway.qq.QqBotManager.stopBot(id)
                }
            }
            AdminApi.ok(call, mapOf("id" to id), "保存成功")
        }
        delete("/api/qq/bots/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@delete }
            com.qitong.gateway.qq.QqBotManager.stopBot(id)
            database.deleteQqBot(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/qq/bots/{id}/toggle") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            val row = database.getQqBotById(id) ?: run { AdminApi.fail(call, "机器人不存在", 404); return@post }
            val nowOn = !(row["enabled"] as Boolean)
            database.setQqBotEnabled(id, nowOn)
            if (nowOn) com.qitong.gateway.qq.QqBotManager.restartBot(id)
            else com.qitong.gateway.qq.QqBotManager.stopBot(id)
            AdminApi.ok(call, mapOf("enabled" to nowOn), if (nowOn) "已启用" else "已停用")
        }
        post("/api/qq/bots/{id}/restart") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可管理QQ机器人", 403); return@post }
            com.qitong.gateway.qq.QqBotManager.restartBot(id)
            AdminApi.ok(call, null, "已重启")
        }
        get("/api/qq/groups") {
            val u = call.requireAuth(database) ?: return@get
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可查看群配置", 403); return@get }
            AdminApi.ok(call, database.getQqGroups(), "ok")
        }
        post("/api/qq/groups/update") {
            val u = call.requireAuth(database) ?: return@post
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员可修改群配置", 403); return@post }
            val body = call.receive<JsonObject>()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (groupOpenid.isBlank()) { AdminApi.fail(call, "groupOpenid 不能为空", 400); return@post }
            val aiEnabled = body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val welcomeEnabled = body["welcomeEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val greeting = body["greeting"]?.jsonPrimitive?.content
            val adminMute = body["adminMute"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val adminKick = body["adminKick"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val adminManage = body["adminManage"]?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            val groupName = body["groupName"]?.jsonPrimitive?.content
            val groupPrompt = body["groupPrompt"]?.jsonPrimitive?.content
            database.updateQqGroup(groupOpenid, aiEnabled, welcomeEnabled, greeting, adminMute, adminKick, adminManage, groupName, groupPrompt)
            AdminApi.ok(call, null, "群配置已保存")
        }
        // 删除群配置（含该群下用户记录）
        delete("/api/qq/groups/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (!requireAdminQQ(u)) { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqGroup(openid)
            AdminApi.ok(call, null, "群已删除")
        }
        // 删除单个用户
        delete("/api/qq/users/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqUser(openid)
            AdminApi.ok(call, null, "用户已删除")
        }
        // 按群设置用户权限（群隔离）
        post("/api/qq/users/perm-group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val flags = body["flags"]?.jsonPrimitive?.content ?: ""
            database.setQqUserPermByGroup(openid, groupOpenid, level, flags)
            AdminApi.ok(call, null, "权限已保存")
        }
        // ============ ★ v1.166 微信用户管理（对齐 QQ 全套接口） ============
        // 微信用户列表（含 openid/备注/绑定账号/权限/创建时间）
        get("/api/weixin/users") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getWeixinUsers(), "ok")
        }
        // 微信用户权限设置（level: 0禁止 1查询 2操作 3管理 4全部）
        post("/api/weixin/users/perm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            database.setWeixinUserPerm(openid, level)
            AdminApi.ok(call, null, "权限已保存")
        }
        // 更新微信用户（备注/权限）
        post("/api/weixin/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            val displayName = body["displayName"]?.jsonPrimitive?.content?.trim()
            val permLevel = body["permLevel"]?.jsonPrimitive?.content?.toIntOrNull()
            val permFlags = body["permFlags"]?.jsonPrimitive?.content
            database.updateWeixinUser(openid, displayName, permLevel, permFlags)
            AdminApi.ok(call, null, "用户已更新")
        }
        // 删除微信用户（解绑）
        delete("/api/weixin/users/{openid}") {
            val openid = call.parameters["openid"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteWeixinUser(openid)
            AdminApi.ok(call, null, "用户已删除")
        }
        // ★ v1.166 微信用户记忆明细（对齐 QQ memory/detail；支持 botId 区分多 bot）
        get("/api/weixin/users/memory/detail") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getWxBrainMemoryItems(openid, limit = 100, botId = botId), "ok")
        }
        // ★ v1.166 删除微信用户单条记忆
        delete("/api/weixin/users/memory/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteWxBrainMemoryById(id)
            AdminApi.ok(call, null, "该条记忆已删除")
        }
        // ============ 微信 ilink 机器人（v69，对齐 QQ 管理） ============
        get("/api/weixin/bots") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val list = database.getWeixinBots().map { b ->
                val st = com.qitong.gateway.weixin.WeixinBotManager.statusOf(b.id)
                mapOf(
                    "id" to b.id, "name" to b.name, "enabled" to b.enabled,
                    "aiModel" to b.aiModel, "ilinkBotId" to b.ilinkBotId,
                    "systemPrompt" to (b.systemPrompt ?: ""),
                    "hasToken" to b.botToken.isNotBlank(),
                    "online" to (st.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE),
                    "status" to st.status.name, "lastError" to st.lastError,
                    "messagesHandled" to st.messagesHandled
                )
            }
            AdminApi.ok(call, list, "ok")
        }
        get("/api/weixin/qrcode") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            try {
                val (qrcode, url) = com.qitong.gateway.weixin.WeixinBotManager.getQrCode()
                AdminApi.ok(call, mapOf("qrcode" to qrcode, "qrcodeUrl" to url), "二维码已生成（5分钟内有效）")
            } catch (e: Exception) {
                AdminApi.fail(call, "二维码获取失败：${e.message}", 500)
            }
        }
        // ★ v69b 扫码确认闭环：轮询直到微信 bot 扫码 confirmed，自动保存并启动
        post("/api/weixin/qrcode/confirm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val qrcode = body["qrcode"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (qrcode.isBlank()) { AdminApi.fail(call, "缺少 qrcode 参数", 400); return@post }
            // 长轮询最多 5 分钟：用协程跑避免阻塞请求线程（简化：直接同步最多 35s 轮询几轮，前端定时刷新）
            AdminApi.ok(call, mapOf("result" to com.qitong.gateway.weixin.WeixinBotManager.confirmQrLogin(qrcode)), "ok")
        }
        post("/api/weixin/bots") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
            // ★ v70 编辑保存不覆盖 token：botToken 为空且已存在 → 保留原 token（防止编辑后机器人死）
            val old = if (id > 0) database.getWeixinBotById(id) else null
            val newToken = body["botToken"]?.jsonPrimitive?.content ?: ""
            val botToken = if (newToken.isBlank() && old != null) old.botToken else newToken
            val bot = com.qitong.gateway.weixin.WeixinBot(
                id = id,
                name = body["name"]?.jsonPrimitive?.content ?: "微信机器人",
                botToken = botToken,
                ilinkBotId = body["ilinkBotId"]?.jsonPrimitive?.content ?: old?.ilinkBotId ?: "",
                enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: (old?.enabled ?: true),
                aiModel = body["aiModel"]?.jsonPrimitive?.content ?: "qtai-sj",
                systemPrompt = body["systemPrompt"]?.jsonPrimitive?.content ?: ""
            )
            database.saveWeixinBot(bot)
            // ★ v70 保存后取真实 id（不能用 name 匹配——重名会取错）
            val saved = if (id > 0) {
                database.getWeixinBotById(id)
            } else {
                database.getWeixinBots().lastOrNull { it.ilinkBotId == bot.ilinkBotId && it.name == bot.name }
            } ?: bot
            if (saved.enabled && saved.botToken.isNotBlank()) com.qitong.gateway.weixin.WeixinBotManager.startBot(saved)
            else com.qitong.gateway.weixin.WeixinBotManager.stopBot(saved.id)
            AdminApi.ok(call, mapOf("id" to saved.id, "token" to saved.botToken.isNotBlank()), "微信机器人已保存")
        }
        delete("/api/weixin/bots/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            com.qitong.gateway.weixin.WeixinBotManager.stopBot(id)
            database.deleteWeixinBot(id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/weixin/bots/{id}/restart") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            com.qitong.gateway.weixin.WeixinBotManager.restartBot(id)
            AdminApi.ok(call, null, "已重连")
        }
        // ★ v69e 启停切换
        post("/api/weixin/bots/{id}/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val bot = database.getWeixinBotById(id) ?: run { AdminApi.fail(call, "机器人不存在", 404); return@post }
            val nowOn = !bot.enabled
            database.saveWeixinBot(bot.copy(enabled = nowOn))
            if (nowOn) com.qitong.gateway.weixin.WeixinBotManager.startBot(bot.copy(enabled = true))
            else com.qitong.gateway.weixin.WeixinBotManager.stopBot(id)
            AdminApi.ok(call, mapOf("enabled" to nowOn), if (nowOn) "已启用" else "已停用")
        }
        get("/api/weixin/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getWeixinLogs(limit = 200), "ok")
        }
        // ★ v72 微信动态概览（对齐 QQ overview）
        get("/api/weixin/overview") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val bots = database.getWeixinBots()
            val totalMsgs = com.qitong.gateway.weixin.WeixinBotManager.allStatus().values.sumOf { it.messagesHandled }
            val onlineCount = com.qitong.gateway.weixin.WeixinBotManager.allStatus().values.count { it.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE }
            // ★ v87 实时动态：最近微信日志（消息/状态/命令）供动态预览流展示
            val recent = database.getWeixinLogs(20).map { l ->
                val lt = l["type"] as? String ?: "info"
                mapOf(
                    "type" to if (lt == "bot_status") "status" else if (lt == "think") "think" else lt,
                    "content" to ((l["content"] as? String) ?: ""),
                    "createdAt" to ((l["created_at"] as? Number)?.toLong() ?: 0L)
                )
            }
            AdminApi.ok(call, mapOf(
                "bots" to bots.map { b ->
                    val st = com.qitong.gateway.weixin.WeixinBotManager.statusOf(b.id)
                    mapOf("id" to b.id, "name" to b.name, "online" to (st.status == com.qitong.gateway.weixin.WeixinBotStatus.ONLINE),
                        "status" to st.status.name, "lastError" to st.lastError, "messagesHandled" to st.messagesHandled)
                },
                "overview" to mapOf("totalMessages" to totalMsgs, "onlineBots" to onlineCount, "totalBots" to bots.size),
                "recent" to recent
            ), "ok")
        }
        // ★ v72 微信日志单条删除
        delete("/api/weixin/logs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteWeixinLog(id)
            AdminApi.ok(call, null, "日志已删除")
        }
        // ★ v72 微信日志清空
        post("/api/weixin/logs/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearWeixinLogs()
            AdminApi.ok(call, null, "日志已清空")
        }

        // ===== ★ v1.218 平台设置（QQ/微信/公众号 三渠道 AI开关/消息记录/主动问候/欢迎语/模型/人设） =====
        get("/api/platform/settings") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val channel = call.request.queryParameters["channel"] ?: ""
            if (channel !in listOf("qq", "weixin", "mp")) { AdminApi.fail(call, "channel 必须是 qq/weixin/mp", 400); return@get }
            AdminApi.ok(call, database.getPlatformSettings(channel), "ok")
        }
        post("/api/platform/settings") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val channel = body["channel"]?.jsonPrimitive?.content ?: ""
            if (channel !in listOf("qq", "weixin", "mp")) { AdminApi.fail(call, "channel 必须是 qq/weixin/mp", 400); return@post }
            val updates = mutableMapOf<String, Any?>()
            body["aiEnabled"]?.jsonPrimitive?.content?.let { updates["aiEnabled"] = it.toBoolean() }
            body["msgRecord"]?.jsonPrimitive?.content?.let { updates["msgRecord"] = it.toBoolean() }
            body["proactiveEnabled"]?.jsonPrimitive?.content?.let { updates["proactiveEnabled"] = it.toBoolean() }
            body["groupJoin"]?.jsonPrimitive?.content?.let { updates["groupJoin"] = it.toBoolean() }
            body["groupJoinProb"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["groupJoinProb"] = it }
            body["atReply"]?.jsonPrimitive?.content?.let { updates["atReply"] = it.toBoolean() }
            body["wakePrefix"]?.jsonPrimitive?.content?.let { updates["wakePrefix"] = it }
            body["ignoreAtAll"]?.jsonPrimitive?.content?.let { updates["ignoreAtAll"] = it.toBoolean() }
            body["ignoreSelf"]?.jsonPrimitive?.content?.let { updates["ignoreSelf"] = it.toBoolean() }
            body["c2cAuto"]?.jsonPrimitive?.content?.let { updates["c2cAuto"] = it.toBoolean() }
            body["noPermReply"]?.jsonPrimitive?.content?.let { updates["noPermReply"] = it.toBoolean() }
            body["quoteReply"]?.jsonPrimitive?.content?.let { updates["quoteReply"] = it.toBoolean() }
            body["blacklist"]?.jsonPrimitive?.content?.let { updates["blacklist"] = it }
            body["whitelist"]?.jsonPrimitive?.content?.let { updates["whitelist"] = it }
            body["joinCooldownSec"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["joinCooldownSec"] = it }
            body["replyFreqLimit"]?.jsonPrimitive?.content?.toIntOrNull()?.let { updates["replyFreqLimit"] = it }
            body["atAsker"]?.jsonPrimitive?.content?.let { updates["atAsker"] = it.toBoolean() }
            body["welcome"]?.jsonPrimitive?.content?.let { updates["welcome"] = it }
            body["aiModel"]?.jsonPrimitive?.content?.let { updates["aiModel"] = it }
            body["systemPrompt"]?.jsonPrimitive?.content?.let { updates["systemPrompt"] = it }
            database.setPlatformSettings(channel, updates)
            AdminApi.ok(call, database.getPlatformSettings(channel), "设置已保存")
        }

        // ===== ★ v1.218 统一消息记录中心（QQ/微信/公众号 三渠道收发记录查询/清空） =====
        get("/api/platform/messages") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val channel = call.request.queryParameters["channel"] ?: ""
            val direction = call.request.queryParameters["direction"] ?: ""
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            AdminApi.ok(call, database.getPlatformMessages(channel, direction, limit), "ok")
        }
        post("/api/platform/messages/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrNull()
            val channel = body?.get("channel")?.jsonPrimitive?.content ?: ""
            val n = database.clearPlatformMessages(channel)
            AdminApi.ok(call, null, "已清空 $n 条消息记录")
        }

        // ===== ★ v1.218 插件系统（目录扫描/热重载/on_message/市场预留） =====
        get("/api/plugins") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("plugins" to com.qitong.gateway.plugin.PluginManager.list().map { p ->
                mapOf("id" to p.id, "name" to p.name, "version" to p.version, "desc" to p.desc,
                    "author" to p.author, "enabled" to p.enabled, "triggers" to p.triggers,
                    "commands" to p.commands, "match" to p.match, "cooldown" to p.cooldown, "priority" to p.priority,
                    "action" to p.action, "content" to p.content,
                    "tool" to p.tool, "toolName" to p.toolName, "toolDesc" to p.toolDesc)
            }), "ok")
        }
        // ★ v1.239 插件调试：直接模拟一条消息走插件匹配，返回命中结果（不真的发消息）
        post("/api/plugins/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val text = body["text"]?.jsonPrimitive?.content ?: ""
            val channel = body["channel"]?.jsonPrimitive?.content ?: "qq"
            val r = com.qitong.gateway.plugin.PluginManager.onMessage(text, channel, "test_user", "test_group", "测试同学")
            AdminApi.ok(call, mapOf("hit" to (r != null), "reply" to (r ?: "")), if (r == null) "没有插件命中（会继续走 AI）" else "命中插件")
        }

        // ★ v1.240 市场列表（结构化，供后台卡片式市场渲染）
        get("/api/plugins/market/list") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val url = call.request.queryParameters["url"]?.takeIf { it.isNotBlank() }
                ?: "https://cdn.jsdelivr.net/gh/qtgf520/Docker-qitong-ai-gateway@master/market/plugins.json"
            AdminApi.ok(call, mapOf("url" to url, "plugins" to com.qitong.gateway.plugin.PluginManager.marketList(url)), "ok")
        }

        // ★ v1.250 插件工具化：给模型/外部 Agent 用的工具清单与调用
        get("/api/plugins/tools") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.plugin.PluginManager.toolSpecs().map { Json.parseToJsonElement(it.toString()) }, "ok")
        }
        post("/api/plugins/invoke") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (name.isBlank()) { AdminApi.fail(call, "缺少工具名", 400); return@post }
            val argsObj = body["args"]?.jsonObject
            val args = argsObj?.keys?.associateWith { argsObj[it]?.jsonPrimitive?.contentOrNull ?: "" } ?: emptyMap()
            val r = com.qitong.gateway.plugin.PluginManager.invokeTool(name, args, "admin", u.id.toString())
                ?: run { AdminApi.fail(call, "工具不存在或未开启 tool：$name", 404); return@post }
            AdminApi.ok(call, mapOf("result" to r), "ok")
        }
        post("/api/plugins/reload") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            AdminApi.ok(call, null, com.qitong.gateway.plugin.PluginManager.reload())
        }
        post("/api/plugins/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            val ok = com.qitong.gateway.plugin.PluginManager.setEnabled(id, enabled)
            if (ok) AdminApi.ok(call, null, "插件 ${if (enabled) "已启用" else "已停用"}")
            else AdminApi.fail(call, "插件不存在", 404)
        }
        post("/api/plugins/remove") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content ?: ""
            val ok = com.qitong.gateway.plugin.PluginManager.remove(id)
            if (ok) AdminApi.ok(call, null, "插件已卸载")
            else AdminApi.fail(call, "插件不存在", 404)
        }
        post("/api/plugins/install") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            val msg = com.qitong.gateway.plugin.PluginManager.installFromUrl(url)
            if (msg.startsWith("✅")) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg)
        }

        post("/api/plugins/market") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            val install = body["install"]?.jsonPrimitive?.content?.toBoolean() == true
            AdminApi.ok(call, null, com.qitong.gateway.plugin.PluginManager.marketPull(url, install))
        }

        // ===== ★ v1.218 Telegram 平台适配器（多平台架构第一站） =====
        get("/api/tg/status") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, mapOf("status" to com.qitong.gateway.tg.TgBotManager.status()), "ok")
        }
        post("/api/tg/bot") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val token = body["botToken"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (token.isBlank()) { AdminApi.fail(call, "botToken 必填（Telegram @BotFather 创建）", 400); return@post }
            val cur = database.getConfig("tg_bots", "").split(",").filter { it.isNotBlank() }.toMutableList()
            if (cur.contains(token)) AdminApi.ok(call, null, "Telegram bot 已存在")
            else {
                cur.add(token)
                database.setConfig("tg_bots", cur.joinToString(","))
                val b = com.qitong.gateway.tg.TgBotManager.TgBot(System.currentTimeMillis() % 100000, "tg-" + token.takeLast(8), token, true)
                com.qitong.gateway.tg.TgBotManager.startBot(b)
                AdminApi.ok(call, null, "Telegram bot 已保存并启动（长轮询收消息→网关 AI 回复）")
            }
        }

        // QQ 动态概览（流动面板数据源）
        get("/api/qq/overview") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val bots = database.getQqBots().map { b ->
                val st = com.qitong.gateway.qq.QqBotManager.statusOf(b["id"] as Long)
                mapOf("id" to b["id"], "name" to b["name"], "appid" to b["appid"],
                    "aiModel" to (b["aiModel"] ?: "qtai-sj"),
                    "systemPrompt" to (b["systemPrompt"] ?: ""),
                    "welcome" to (b["welcome"] ?: ""),
                    "online" to (st.status == com.qitong.gateway.qq.QqBotStatus.ONLINE),
                    "messagesHandled" to st.messagesHandled, "lastError" to st.lastError)
            }
            val ov = database.qqOverview()
            val recent = database.getQqLogs(limit = 30)
            AdminApi.ok(call, mapOf("overview" to ov, "bots" to bots, "recent" to recent), "ok")
        }
        // ===== 沙盒 Linux 终端（临时会话，仅管理员） =====
        get("/api/terminal/sessions") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            // ★ v79 沙盒用户隔离：管理员看全部
            val list = com.qitong.gateway.http.TerminalManager.list().map { s ->
                mapOf("id" to s.id, "label" to s.label, "createdAt" to s.createdAt, "lastActiveAt" to s.lastActiveAt, "commands" to s.commands, "output" to s.output.toString(), "ttlMinutes" to s.ttlMinutes, "ownerUserId" to s.ownerUserId)
            }
            AdminApi.ok(call, list, "ok")
        }
        post("/api/terminal/create") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val label = body["label"]?.jsonPrimitive?.content?.trim().orEmpty()
            val ttl = body["ttlMinutes"]?.jsonPrimitive?.content?.toIntOrNull() ?: 30
            // ★ v79 沙盒用户隔离：创建时记录归属人
            val s = com.qitong.gateway.http.TerminalManager.create(label, ttl, u.id)
            val ttlTxt = if (ttl == 0) "永久" else "${ttl} 分钟"
            val msg = if (ttl == 0) "终端已创建（永久会话，不会自动清理）" else "终端已创建（$ttlTxt 无操作自动清理）"
            AdminApi.ok(call, mapOf("id" to s.id, "label" to s.label, "ttlMinutes" to s.ttlMinutes, "ownerUserId" to s.ownerUserId), msg)
        }
        // 调整终端会话时长（0=永久；>0=分钟）
        post("/api/terminal/set-ttl") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            val ttl = body["ttlMinutes"]?.jsonPrimitive?.content?.toIntOrNull() ?: 30
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            // ★ v79 归属校验
            if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
            if (com.qitong.gateway.http.TerminalManager.setTtl(id, ttl)) {
                AdminApi.ok(call, mapOf("ttlMinutes" to ttl), if (ttl == 0) "已设为永久会话（不会自动清理）" else "已设为 $ttl 分钟无操作自动清理")
            } else AdminApi.fail(call, "会话不存在", 404)
        }
        // ★ v1.174 Linux 系统安装状态（面板轮询进度）
        get("/api/linux/distros") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, com.qitong.gateway.http.LinuxSystemManager.allInstallStates(), "ok")
        }
        post("/api/linux/install") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可安装系统", 403); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val (okd, msg) = com.qitong.gateway.http.LinuxSystemManager.install(distroId)
            if (okd) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 400)
        }
        post("/api/linux/remove") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可卸载系统", 403); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            val (okd, msg) = com.qitong.gateway.http.LinuxSystemManager.remove(distroId)
            if (okd) AdminApi.ok(call, null, msg) else AdminApi.fail(call, msg, 400)
        }
        // Linux 会话管理（创建/列表/执行/删除/设置永久；按用户隔离）
        get("/api/linux/sessions") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, com.qitong.gateway.http.LinuxSystemManager.linuxSessionsJson(if (u.role == "admin") 0L else u.id), "ok")
        }
        post("/api/linux/create") {
            val u = call.requireAuth(database) ?: return@post
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val distroId = body["distroId"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (distroId.isBlank()) { AdminApi.fail(call, "请选择系统（如 alpine/debian）", 400); return@post }
            val label = body["label"]?.jsonPrimitive?.content?.trim().orEmpty()
            val s = com.qitong.gateway.http.LinuxSystemManager.create(distroId, label, if (u.role == "admin") 0L else u.id)
            AdminApi.ok(call, mapOf("id" to s.id, "label" to s.label, "distroId" to s.distroId), "Linux 终端已创建")
        }
        post("/api/linux/exec") {
            val u = call.requireAuth(database) ?: return@post
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (!com.qitong.gateway.http.LinuxSystemManager.canAccess(id, if (u.role == "admin") 0L else u.id)) { AdminApi.fail(call, "无权操作该 Linux 终端", 403); return@post }
            val (okd, out) = com.qitong.gateway.http.LinuxSystemManager.execLinux(id, cmd)
            if (okd) AdminApi.ok(call, mapOf("output" to out, "id" to id), "ok") else AdminApi.fail(call, out, 400)
        }
        post("/api/linux/delete") {
            val u = call.requireAuth(database) ?: return@post
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (!com.qitong.gateway.http.LinuxSystemManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作", 403); return@post }
            val s = com.qitong.gateway.http.LinuxSystemManager.getSession(id)
            if (s != null && s.permanent) { AdminApi.fail(call, "该终端为永久终端，不可删除", 400); return@post }
            com.qitong.gateway.http.LinuxSystemManager.removeSession(id)
            AdminApi.ok(call, null, "已删除 Linux 终端")
        }
        post("/api/linux/set-permanent") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = runCatching { call.receive<JsonObject>() }.getOrElse { buildJsonObject { } }
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            val permanent = body["permanent"]?.let {
                when { it is JsonPrimitive -> it.content == "true" || it.content == "1"; else -> false }
            } ?: false
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            if (com.qitong.gateway.http.LinuxSystemManager.setPermanent(id, permanent)) {
                AdminApi.ok(call, mapOf("permanent" to permanent), if (permanent) "已设为永久终端（不自动清理、不可删除）" else "已取消永久（超时自动清理）")
            } else AdminApi.fail(call, "操作失败（永久终端不可取消或会话不存在）", 400)
        }
        // ★ v1.174 Agent 实时运行状态（沙盒可视化；管理员=全部，普通用户=自己的）
        // ★ v1.232 P0-B：?include=interrupted 时合并库里上次中断记录
        get("/api/agent/runs") {
            val u = call.requireAuth(database) ?: return@get
            val includeInterrupted = call.request.queryParameters["include"] == "interrupted"
            AdminApi.ok(call, com.qitong.gateway.http.AgentRunTracker.snapshot(if (u.role == "admin") 0L else u.id, includeInterrupted), "ok")
        }
        // AI 智能操作终端：自然语言 -> 大模型生成命令 -> 执行
        post("/api/terminal/ai-exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val req = body["req"]?.jsonPrimitive?.content?.trim().orEmpty()
            val id = body["id"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (req.isBlank()) { AdminApi.fail(call, "请描述你的需求", 400); return@post }
            // ★ v79 沙盒用户隔离：创建/复用时带归属
            val sessionId = if (id.isNotBlank() && com.qitong.gateway.http.TerminalManager.get(id) != null &&
                com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) id
                else com.qitong.gateway.http.TerminalManager.create("AI终端-" + u.username, 30, u.id).id
            // 2) 大模型把自然语言转成 Linux 命令（网关本机 /v1/chat/completions）
            val cmd = com.qitong.gateway.http.AiTermHelper.genCommand(req)
            if (cmd.isBlank()) { AdminApi.fail(call, "AI 无法生成命令，换个说法试试", 400); return@post }
            // 3) 危险拦截
            val dangerous = listOf("rm -rf /", "mkfs", "dd if=", "shutdown", "reboot", ":(){", "format", "fdisk")
            if (dangerous.any { cmd.contains(it) }) { AdminApi.fail(call, "⛔ 生成命令涉及危险操作已拦截", 400); return@post }
            // 4) 执行
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(sessionId, cmd)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "AI终端", "需求:$req -> 命令:$cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("cmd" to cmd, "sessionId" to sessionId, "output" to out), "ok")
        }
        post("/api/terminal/exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            if (id.isBlank()) { AdminApi.fail(call, "会话ID无效", 400); return@post }
            // ★ v79 归属校验
            if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(id, cmd)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端执行", "会话$id 执行: $cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        post("/api/terminal/close") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content.orEmpty()
            // ★ v79 归属校验
            val closed = if (id.isBlank()) { com.qitong.gateway.http.TerminalManager.closeAll(); true }
                else if (!com.qitong.gateway.http.TerminalManager.canAccess(id, u.id)) { AdminApi.fail(call, "无权操作该终端", 403); return@post }
                else com.qitong.gateway.http.TerminalManager.close(id)
            AdminApi.ok(call, null, if (closed) "终端已关闭" else "会话不存在")
        }
        // ===== ★ v1.104 终端文件管理（真实服务器目录，即容器挂载卷） =====
        get("/api/terminal/files") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val path = call.request.queryParameters["path"] ?: "/data/qitong"
            AdminApi.ok(call, mapOf("path" to path, "output" to com.qitong.gateway.http.TerminalManager.listDir(path).second), "ok")
        }
        post("/api/terminal/file/read") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.readFile(path)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("path" to path, "content" to out), "ok")
        }
        post("/api/terminal/file/write") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.writeFile(path, content)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "写入 $path", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("path" to path), out)
        }
        post("/api/terminal/file/glob") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val path = body["path"]?.jsonPrimitive?.content ?: "/data/qitong"
            val kw = body["keyword"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.globFiles(path, kw)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        // ★ v1.104 文件重命名/删除（文件管理器增强）
        post("/api/terminal/file/rename") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            val newName = body["newName"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank() || newName.isBlank()) { AdminApi.fail(call, "路径/新名称不能为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.renameFile(path, newName)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "重命名 $path → $newName", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), out)
        }
        post("/api/terminal/file/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val path = body["path"]?.jsonPrimitive?.content.orEmpty()
            if (path.isBlank()) { AdminApi.fail(call, "路径为空", 400); return@post }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.deleteFile(path)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "终端文件", "删除 $path", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), out)
        }
        // ===== ★ v1.104 SSH 远程终端（本地沙盒 + 远程SSH 多后端） =====
        get("/api/terminal/ssh/list") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.http.TerminalManager.listSshConfigs(), "ok")
        }
        post("/api/terminal/ssh/save") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val cfg = com.qitong.gateway.http.TerminalManager.SshConfig(
                name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty(),
                host = body["host"]?.jsonPrimitive?.content?.trim().orEmpty(),
                port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 22,
                username = body["username"]?.jsonPrimitive?.content?.trim().orEmpty(),
                password = body["password"]?.jsonPrimitive?.content ?: ""
            )
            if (!com.qitong.gateway.http.TerminalManager.saveSshConfig(cfg)) { AdminApi.fail(call, "名称/主机/用户名不能为空", 400); return@post }
            database.addOpLog(u.id, u.username, "SSH配置", "保存 ${cfg.name} -> ${cfg.host}", call.request.local.remoteHost)
            AdminApi.ok(call, null, "SSH 配置已保存")
        }
        post("/api/terminal/ssh/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            AdminApi.ok(call, null, if (com.qitong.gateway.http.TerminalManager.deleteSshConfig(name)) "已删除" else "配置不存在")
        }
        post("/api/terminal/ssh/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.sshTest(name)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        post("/api/terminal/ssh/exec") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content.orEmpty()
            val cmd = body["cmd"]?.jsonPrimitive?.content.orEmpty()
            val workdir = body["workdir"]?.jsonPrimitive?.content.orEmpty()
            val (ok, out) = com.qitong.gateway.http.TerminalManager.sshExec(name, cmd, workdir)
            if (!ok) { AdminApi.fail(call, out, 400); return@post }
            database.addOpLog(u.id, u.username, "SSH执行", "$name: $cmd", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("output" to out), "ok")
        }
        // ===== 技能库（独立管理界面：触发器 -> 动作） =====
        get("/api/skills") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getSkills(if (u.role == "admin") 0 else u.id), "ok")
        }
        post("/api/skills") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && !AdminApi.hasPerm(u, AdminApi.Perm.SYS_SPEED)) { AdminApi.fail(call, "仅管理员可管理技能", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val trigger = body["trigger"]?.jsonPrimitive?.content?.trim().orEmpty()
            val matchType = body["matchType"]?.jsonPrimitive?.content ?: "exact"
            val action = body["action"]?.jsonPrimitive?.content ?: "skill"
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            // v48：技能启停切换时只传 id+enabled（name/trigger 可为空）
            if (id == null && name.isBlank() && trigger.isBlank()) { AdminApi.fail(call, "名称或触发词不能为空", 400); return@post }
            val sid = database.saveSkill(id, name, trigger, matchType, action, content, enabled, if (u.role == "admin") 0 else u.id)
            AdminApi.ok(call, mapOf("id" to sid), "技能已保存")
        }
        delete("/api/skills/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteSkill(id)
            AdminApi.ok(call, null, "技能已删除")
        }
        // 测试技能执行
        post("/api/skills/run") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val skillId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "技能ID无效", 400); return@post }
            val skill = database.getSkills(0).firstOrNull { it["id"] as Long == skillId }
                ?: run { AdminApi.fail(call, "技能不存在", 404); return@post }
            val result = com.qitong.gateway.http.WorkflowEngine.runStep(database, skill["action"] as? String ?: "reply", skill["content"] as? String ?: "")
            AdminApi.ok(call, mapOf("result" to result), "ok")
        }

        // ★ v1.264 MCP 服务端：把网关全站能力以标准 MCP 协议暴露，供 Claude Desktop/Cursor/其他 Agent 远程调用
        //   端点：POST /mcp（JSON-RPC 2.0）；鉴权：Authorization: Bearer <网关API Key> 或管理员会话
        post("/mcp") {
            // ★ v1.264 用 receive<ByteArray>() 读原始字节（moduleWeb 装了 ContentNegotiation，receiveText 读不到 body）
            val body = runCatching { String(call.receive<ByteArray>(), Charsets.UTF_8) }.getOrElse { "" }
            // 鉴权：先尝试 API Key（sk-xxx），再尝试会话 Cookie/Header
            var userId = 0L
            var isAdmin = false
            runCatching {
                val auth = call.request.headers["Authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
                if (auth.startsWith("sk-")) {
                    val entry = database.getApiKeys().firstOrNull { it.key == auth && it.enabled }
                    if (entry != null) {
                        val ownerId = entry.ownerId
                        userId = if (ownerId > 0) ownerId else database.getUserByUsername("admin")?.id ?: 0L
                        isAdmin = database.getUserById(userId)?.role == "admin"
                    }
                }
            }
            if (userId == 0L) {
                val u = call.requireAuth(database)
                if (u != null) { userId = u.id; isAdmin = u.role == "admin" }
            }
            if (userId == 0L) {
                // ★ v1.264 修复：认证失败直接返回 JSON-RPC 错误（原代码把错误串当 body 传给 handle，导致报 missing method 掩盖真因）
                call.respondText(
                    """{"jsonrpc":"2.0","id":null,"error":{"code":-32001,"message":"未认证：请在 Authorization 头携带网关 API Key（Bearer sk-xxx）"}}""",
                    ContentType.Application.Json, HttpStatusCode.Unauthorized
                )
                return@post
            }
            val resp = com.qitong.gateway.http.McpServer.handle(database, body, userId, isAdmin)
            // 通知类请求无需响应体（返回 204）
            if (resp.isBlank()) { call.respondText("", ContentType.Application.Json, HttpStatusCode.NoContent); return@post }
            call.respondText(resp, ContentType.Application.Json)
        }
        // GET /mcp 用于探活/说明（部分客户端会先 GET）
        get("/mcp") {
            call.respondText(
                """{"name":"qitong-gateway-mcp","version":"1.264","transport":"http-jsonrpc","endpoint":"POST /mcp","note":"需携带 Authorization: Bearer <网关API Key>"}""",
                ContentType.Application.Json
            )
        }

        // ===== MCP 服务器管理（独立界面：对接外部 MCP，编辑/删除/启停） =====
        get("/api/mcp") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getMcpConfigs(), "ok")
        }
        post("/api/mcp") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val serverType = body["serverType"]?.jsonPrimitive?.content ?: "http"
            val url = body["url"]?.jsonPrimitive?.content?.trim().orEmpty()
            val authToken = body["authToken"]?.jsonPrimitive?.content.orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (name.isBlank() || url.isBlank()) { AdminApi.fail(call, "名称和URL必填", 400); return@post }
            val mid = database.saveMcpConfig(id, name, serverType, url, authToken, enabled)
            AdminApi.ok(call, mapOf("id" to mid), "MCP已保存")
        }
        delete("/api/mcp/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteMcpConfig(id)
            AdminApi.ok(call, null, "MCP已删除")
        }
        // 测试 MCP 连接
        post("/api/mcp/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val url = body["url"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (url.isBlank()) { AdminApi.fail(call, "URL必填", 400); return@post }
            val ok = try {
                val req = okhttp3.Request.Builder().url(url).get().build()
                okhttp3.OkHttpClient.Builder().connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS).readTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { it.isSuccessful }
            } catch (e: Exception) { false }
            AdminApi.ok(call, mapOf("ok" to ok), if (ok) "MCP 连接正常" else "MCP 连接失败")
        }
        // ★ v48 MCP 工具列表：握手后列出该服务器可调用的所有工具（对齐 Kai 展开）
        get("/api/mcp/{id}/tools") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val cfg = database.getMcpConfigs().firstOrNull { (it["id"] as? Number)?.toLong() == id }
                ?: run { AdminApi.fail(call, "MCP不存在", 404); return@get }
            val server = com.qitong.gateway.sandbox.McpClient.McpServer(
                id,
                (cfg["name"] as? String ?: ""),
                (cfg["serverType"] as? String ?: "http"),
                (cfg["url"] as? String ?: ""),
                (cfg["authToken"] as? String ?: "")
            )
            // ★ v79 结构化返回（含入参 schema / 连接状态），前端渲染成展开面板
            val r = com.qitong.gateway.sandbox.McpClient.listToolsJson(server)
            val toolsJson: String = r.optJSONArray("tools")?.toString() ?: "[]"
            val okFlag: Boolean = r.optBoolean("ok")
            val errMsg: String = r.optString("error")
            AdminApi.ok(call, mapOf("tools" to toolsJson, "ok" to okFlag, "error" to errMsg), "ok")
        }

        // ===== 工作流（可做任何事的自动化：触发条件 -> 动作序列；qtai-sj 可创建/修改/执行） =====
        get("/api/workflows") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getWorkflows(if (u.role == "admin") 0 else u.id), "ok")
        }
        post("/api/workflows") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val description = body["description"]?.jsonPrimitive?.content.orEmpty()
            val triggerType = body["triggerType"]?.jsonPrimitive?.content ?: "manual"
            val triggerText = body["triggerText"]?.jsonPrimitive?.content.orEmpty()
            val steps = body["steps"]?.jsonPrimitive?.content ?: "[]"
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (name.isBlank()) { AdminApi.fail(call, "工作流名称必填", 400); return@post }
            val wid = database.saveWorkflow(id, name, description, triggerType, triggerText, steps, enabled, if (u.role == "admin") 0 else u.id)
            AdminApi.ok(call, mapOf("id" to wid), "工作流已保存")
        }
        delete("/api/workflows/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteWorkflow(id)
            AdminApi.ok(call, null, "工作流已删除")
        }
        // 执行工作流（逐步执行 steps JSON 数组）
        post("/api/workflows/run") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val wid = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "工作流ID无效", 400); return@post }
            val wf = database.getWorkflows(0).firstOrNull { it["id"] as Long == wid }
                ?: run { AdminApi.fail(call, "工作流不存在", 404); return@post }
            val stepsJson = try { org.json.JSONArray(wf["steps"] as? String ?: "[]") } catch (e: Exception) { org.json.JSONArray() }
            val results = mutableListOf<Map<String, Any?>>()
            for (i in 0 until stepsJson.length()) {
                val step = stepsJson.optJSONObject(i) ?: continue
                val stepType = step.optString("type", "reply")
                val stepContent = step.optString("content", "")
                val out = com.qitong.gateway.http.WorkflowEngine.runStep(database, stepType, stepContent)
                results.add(mapOf("index" to i, "type" to stepType, "output" to out))
            }
            database.addOpLog(u.id, u.username, "工作流", "执行 ${wf["name"]}：${results.size}步", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("results" to results), "工作流执行完成")
        }

        // ===== 群级自动化（单群独立：自定义提醒/自动化任务） =====
        get("/api/qq/automation") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["group"]
            AdminApi.ok(call, database.getGroupAutomation(groupOpenid), "ok")
        }
        post("/api/qq/automation") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val type = body["type"]?.jsonPrimitive?.content ?: "reminder"
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            val cron = body["cron"]?.jsonPrimitive?.content.orEmpty()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            if (groupOpenid.isBlank() || name.isBlank()) { AdminApi.fail(call, "群和名称必填", 400); return@post }
            val aid = database.saveGroupAutomation(id, groupOpenid, name, type, content, cron, enabled)
            AdminApi.ok(call, mapOf("id" to aid), "群自动化已保存")
        }
        delete("/api/qq/automation/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteGroupAutomation(id)
            AdminApi.ok(call, null, "已删除")
        }

        // QQ 插件指令
        get("/api/qq/commands") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqCommands(), "ok")
        }
        post("/api/qq/commands") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull()
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val trigger = body["trigger"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (trigger.isBlank()) { AdminApi.fail(call, "触发词不能为空", 400); return@post }
            val cid = database.upsertQqCommand(
                id, name, trigger,
                body["matchType"]?.jsonPrimitive?.content ?: "exact",
                body["action"]?.jsonPrimitive?.content ?: "reply",
                body["content"]?.jsonPrimitive?.content ?: "",
                body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true,
                body["cooldown"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5,
                body["priority"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            )
            AdminApi.ok(call, mapOf("id" to cid), "已保存")
        }
        delete("/api/qq/commands/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqCommand(id)
            AdminApi.ok(call, null, "已删除")
        }
        // ===== QQ 插件包（上传 zip 安装，含名字/描述/菜单） =====
        get("/api/qq/plugins") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqPlugins(), "ok")
        }
        post("/api/qq/plugins/upload") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val pluginName = body["name"]?.jsonPrimitive?.content?.trim().orEmpty()
            val description = body["description"]?.jsonPrimitive?.content.orEmpty()
            val version = body["version"]?.jsonPrimitive?.content.orEmpty().ifBlank { "1.0.0" }
            val menu = body["menu"]?.jsonPrimitive?.content.orEmpty()
            val author = body["author"]?.jsonPrimitive?.content.orEmpty()
            val b64 = body["data"]?.jsonPrimitive?.content.orEmpty()
            if (pluginName.isBlank()) { AdminApi.fail(call, "插件名不能为空", 400); return@post }
            if (b64.length < 4) { AdminApi.fail(call, "压缩包内容为空", 400); return@post }
            // 解压到插件目录
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${pluginName.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            pluginDir.mkdirs()
            try {
                val clean = b64.replace(Regex("^data:.*;base64,"), "")
                val bytes = java.util.Base64.getDecoder().decode(clean)
                val zipFile = java.io.File(pluginDir, "plugin.zip")
                zipFile.writeBytes(bytes)
                // 解压 zip
                java.util.zip.ZipFile(zipFile).use { zf ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val e = entries.nextElement()
                        val outFile = java.io.File(pluginDir, e.name)
                        if (e.isDirectory) { outFile.mkdirs(); continue }
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(e).use { input -> outFile.outputStream().use { output -> input.copyTo(output) } }
                    }
                }
                zipFile.delete()
            } catch (e: Exception) {
                AdminApi.fail(call, "解压失败: ${e.message}", 400); return@post
            }
            database.upsertQqPlugin(pluginName, description, version, menu, author)
            database.addOpLog(u.id, u.username, "QQ插件", "安装插件 $pluginName v$version", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("name" to pluginName), "插件「$pluginName」安装成功")
        }
        delete("/api/qq/plugins/{name}") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            database.deleteQqPlugin(name)
            // 删除插件目录
            runCatching {
                val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
                java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}").deleteRecursively()
            }
            AdminApi.ok(call, null, "插件已删除")
        }
        // 插件启停切换
        post("/api/qq/plugins/{name}/toggle") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.setQqPluginEnabled(name, enabled)
            database.addOpLog(u.id, u.username, "QQ插件", if (enabled) "启用插件 $name" else "停用插件 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, if (enabled) "插件已启用" else "插件已停用")
        }
        // 插件配置更新（标题/描述/版本/菜单/作者）
        post("/api/qq/plugins/{name}/config") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            database.updateQqPluginConfig(name,
                body["description"]?.jsonPrimitive?.content,
                body["version"]?.jsonPrimitive?.content,
                body["menu"]?.jsonPrimitive?.content,
                body["author"]?.jsonPrimitive?.content)
            database.addOpLog(u.id, u.username, "QQ插件", "更新插件配置 $name", call.request.local.remoteHost)
            AdminApi.ok(call, null, "插件配置已保存")
        }
        // 插件文件列表（游戏/菜单 txt 文件）
        get("/api/qq/plugins/{name}/files") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            if (!pluginDir.isDirectory) { AdminApi.fail(call, "插件目录不存在", 404); return@get }
            val files = pluginDir.walkTopDown().filter { it.isFile && it.extension in setOf("txt", "json", "md") }
                .map { it.relativeTo(pluginDir).path }
                .toList().sorted()
            AdminApi.ok(call, files, "ok")
        }
        // 读取插件文件内容
        get("/api/qq/plugins/{name}/file") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val rel = call.queryParameters["path"].orEmpty()
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            val f = java.io.File(pluginDir, rel)
            if (!f.isFile || !f.canonicalPath.startsWith(pluginDir.canonicalPath)) { AdminApi.fail(call, "文件不存在", 404); return@get }
            val content = runCatching { f.readText(Charsets.UTF_8) }
                .getOrElse { runCatching { f.readText(java.nio.charset.Charset.forName("GBK")) }.getOrDefault("") }
            AdminApi.ok(call, mapOf("path" to rel, "content" to content), "ok")
        }
        // 保存插件文件内容
        post("/api/qq/plugins/{name}/file") {
            val name = call.parameters["name"].orEmpty()
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val rel = body["path"]?.jsonPrimitive?.content.orEmpty()
            val content = body["content"]?.jsonPrimitive?.content.orEmpty()
            val dataDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong")
            val pluginDir = java.io.File(dataDir, "plugins/${name.replace(Regex("[^a-zA-Z0-9_\\u4e00-\\u9fa5]"), "_")}")
            val f = java.io.File(pluginDir, rel)
            if (!f.canonicalPath.startsWith(pluginDir.canonicalPath)) { AdminApi.fail(call, "非法路径", 400); return@post }
            f.parentFile?.mkdirs()
            f.writeText(content, Charsets.UTF_8)
            database.addOpLog(u.id, u.username, "QQ插件", "修改插件文件 $name/$rel", call.request.local.remoteHost)
            AdminApi.ok(call, null, "文件已保存")
        }
        // QQ 用户（独立隔离）
        get("/api/qq/users") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            AdminApi.ok(call, database.getQqUsers(), "ok")
        }
        // QQ 用户权限设置（level: 0禁止 1查询 2操作 3管理 4全部；flags细分）
        post("/api/qq/users/perm") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val level = body["level"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val flags = body["flags"]?.jsonPrimitive?.content ?: ""
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.setQqUserPerm(openid, level.coerceIn(0, 4), flags)
            database.addOpLog(u.id, u.username, "QQ用户权限", "设置 $openid 权限=$level flags=$flags", call.request.local.remoteHost)
            AdminApi.ok(call, null, "权限已保存")
        }
        post("/api/qq/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.updateQqUser(openid,
                body["displayName"]?.jsonPrimitive?.content,
                body["persona"]?.jsonPrimitive?.content,
                body["aiEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull())
            AdminApi.ok(call, null, "用户已更新")
        }
        // QQ 运行日志
        get("/api/qq/logs") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val type = call.queryParameters["type"]
            AdminApi.ok(call, database.getQqLogs(limit = 300, type = type), "ok")
        }
        delete("/api/qq/logs/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteQqLog(id)
            AdminApi.ok(call, null, "日志已删除")
        }
        post("/api/qq/logs/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            database.clearQqLogs()
            AdminApi.ok(call, null, "日志已清空")
        }
        // ★ 按群清理聊天记录（群聊天记录单独管理）
        post("/api/qq/logs/clear-group") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content.orEmpty()
            if (groupOpenid.isBlank()) { AdminApi.fail(call, "群不能为空", 400); return@post }
            database.clearQqLogsByGroup(groupOpenid)
            AdminApi.ok(call, null, "该群聊天记录已清空")
        }
        // ★ 用户记忆管理：查某用户记忆明细（带 id）/ 删除单条 / 清空
        get("/api/qq/users/memory/detail") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            AdminApi.ok(call, database.getQqBrainMemoryItems(openid, limit = 100), "ok")
        }
        delete("/api/qq/users/memory/{id}") {
            val u = call.requireAuth(database) ?: return@delete
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@delete }
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            database.deleteQqBrainMemoryById(id)
            AdminApi.ok(call, null, "该条记忆已删除")
        }
        // QQ 积分排行/调整（按群隔离）
        get("/api/qq/points") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["group"].orEmpty()
            AdminApi.ok(call, database.getAllQqPoints(groupOpenid), "ok")
        }
        post("/api/qq/points/adjust") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val delta = body["delta"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content ?: ""
            if (openid.isBlank()) { AdminApi.fail(call, "openid 不能为空", 400); return@post }
            database.adjustQqPoints(openid, delta, groupOpenid)
            AdminApi.ok(call, null, "已调整 $delta 积分")
        }
        // QQ 用户长期记忆
        get("/api/qq/users/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            AdminApi.ok(call, database.getQqBrainMemories(openid, limit = 50), "ok")
        }
        post("/api/qq/users/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.clearQqBrainMemories(openid)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.119 微信用户长期记忆（管理员管理；★v1.166 支持 botId 区分多微信 bot）
        get("/api/weixin/users/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val openid = call.queryParameters["openid"].orEmpty()
            val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
            AdminApi.ok(call, database.getWxBrainMemoryItems(openid, limit = 100, botId = botId), "ok")
        }
        post("/api/weixin/users/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val openid = body["openid"]?.jsonPrimitive?.content?.trim().orEmpty()
            val botId = body["botId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            database.clearWxBrainMemories(openid, botId)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.119 群级公共记忆（管理员管理）
        get("/api/groups/memory") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@get }
            val groupOpenid = call.queryParameters["groupOpenid"].orEmpty()
            AdminApi.ok(call, database.getGroupBrainMemories(groupOpenid, limit = 50), "ok")
        }
        post("/api/groups/memory/clear") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val body = call.receive<JsonObject>()
            val groupOpenid = body["groupOpenid"]?.jsonPrimitive?.content?.trim().orEmpty()
            database.clearGroupBrainMemories(groupOpenid)
            AdminApi.ok(call, null, "群记忆已清空")
        }

        // 用户（admin=全部；代理=自己的下级用户；普通用户无权限）
        get("/api/users") {
            val u = call.requireAuth(database) ?: return@get
            // 代理自动拥有管理自己下级的权限（即使未显式配置 users.manage）
            val isAgentOrAdmin = u.role == "admin" || u.role == "agent"
            if (!isAgentOrAdmin && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) AdminApi.fail(call, "无权限", 403)
            else {
                // 代理：只看自己的下级；管理员：看全部
                val users = if (u.role == "admin") AdminApi.getUsers(database)
                    else if (u.role == "agent") AdminApi.getUsersByInviter(database, u.id)
                    else emptyList()
                AdminApi.ok(call, users, "ok")
            }
        }
        // 编辑用户（昵称/角色/额度/绑定模型/权限/重置密码；管理员=全部，代理=自己的下级）
        post("/api/users/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            val user = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            // 代理只能管理自己的下级
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            // 代理不能把下级改成代理/管理员（权限隔离）
            val newRole = body["role"]?.jsonPrimitive?.content ?: user.role
            if (u.role != "admin" && (newRole == "admin" || newRole == "agent")) { AdminApi.fail(call, "无权变更角色", 403); return@post }
            val updated = user.copy(
                displayName = body["displayName"]?.jsonPrimitive?.content ?: user.displayName,
                role = body["role"]?.jsonPrimitive?.content ?: user.role,
                quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.quotaLimit,
                quotaUsed = body["quotaUsed"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.quotaUsed,
                plan = body["plan"]?.jsonPrimitive?.content ?: user.plan,
                planExpireAt = body["planExpireAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: user.planExpireAt,
                // ★ v1.192 佣金比例（0~1，管理员可改代理/用户的返佣/分成比例；默认0.1=10%）
                commissionRate = body["commissionRate"]?.jsonPrimitive?.content?.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: user.commissionRate,
                bindModels = body["bindModels"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { user.bindModels }
                } ?: user.bindModels,
                permissions = body["permissions"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { user.permissions }
                } ?: user.permissions
            )
            database.updateUser(updated)
            // 可选重置密码
            body["newPassword"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { np ->
                if (np.length >= 6) {
                    database.updateUserPassword(userId, org.mindrot.jbcrypt.BCrypt.hashpw(np, org.mindrot.jbcrypt.BCrypt.gensalt()))
                }
            }
            AdminApi.ok(call, null, "用户已更新")
        }
        // 删除用户（管理员=全部；代理=自己的下级）
        post("/api/users/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            if (userId == u.id) { AdminApi.fail(call, "不能删除自己", 400); return@post }
            // 代理只能删自己的下级
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            database.deleteUser(userId)
            AdminApi.ok(call, null, "用户已删除")
        }
        // 管理员直接创建用户（可指定角色/初始余额/额度）
        post("/api/users/create") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可直接开通账号", 403); return@post }
            val body = call.receive<JsonObject>()
            val uname = body["username"]?.jsonPrimitive?.content?.trim().orEmpty()
            val pwd = body["password"]?.jsonPrimitive?.content?.orEmpty() ?: ""
            val displayName = body["displayName"]?.jsonPrimitive?.content?.trim().orEmpty()
            val role = body["role"]?.jsonPrimitive?.content ?: "user"
            val quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val balance = body["balance"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            if (uname.length < 3) { AdminApi.fail(call, "用户名至少3个字符", 400); return@post }
            if (pwd.length < 6) { AdminApi.fail(call, "密码至少6个字符", 400); return@post }
            if (database.getUserByUsername(uname) != null) { AdminApi.fail(call, "用户名已存在", 400); return@post }
            val reg = AuthManager.register(database, uname, pwd, displayName, "")
            if (reg.isFailure) { AdminApi.fail(call, reg.exceptionOrNull()?.message ?: "创建失败", 400); return@post }
            val newUser = database.getUserByUsername(uname)
            if (newUser != null) {
                database.updateUser(newUser.copy(role = role, quotaLimit = quotaLimit))
                if (balance > 0) database.rechargeBalance(newUser.id, balance)
                database.addOpLog(u.id, u.username, "开通账号", "为 $uname 开通账号（角色=$role，余额¥$balance）", call.request.local.remoteHost)
            }
            AdminApi.ok(call, null, "账号已创建")
        }
        // 用户充值（admin / 代理自己的下级）
        post("/api/users/recharge") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            // 代理只能给自己的下级充值
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "金额无效", 400); return@post }
            if (amount <= 0) { AdminApi.fail(call, "金额必须大于0", 400); return@post }
            if (database.rechargeBalance(userId, amount)) {
                val bal = database.getUserBalance(userId)
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "用户充值", "给 ${target?.username ?: "用户$userId"} 充值 ¥$amount（当前余额 ¥$bal）", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to bal), "充值成功，当前余额 ¥$bal")
            } else AdminApi.fail(call, "充值失败", 400)
        }
        // 管理员手动扣款（admin / 代理自己的下级）
        post("/api/users/deduct") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            // 代理只能给自己的下级扣款
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "金额无效", 400); return@post }
            if (amount <= 0) { AdminApi.fail(call, "金额必须大于0", 400); return@post }
            if (database.deductBalanceAdmin(userId, amount)) {
                val bal = database.getUserBalance(userId)
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "用户扣款", "给 ${target?.username ?: "用户$userId"} 扣款 ¥$amount（当前余额 ¥$bal）", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to bal), "已扣款 ¥$amount，当前余额 ¥$bal")
            } else AdminApi.fail(call, "扣款失败", 400)
        }
        // ★ v1.107 管理员直接设置余额（精确值）
        post("/api/users/set-balance") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val newBalance = body["balance"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "余额无效", 400); return@post }
            if (database.setUserBalance(userId, newBalance)) {
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "调整余额", "将 ${target?.username ?: "用户$userId"} 余额调整为 ¥$newBalance", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("balance" to newBalance), "余额已调整为 ¥$newBalance")
            } else AdminApi.fail(call, "调整失败", 400)
        }
        // ★ v1.107 管理员直接设置累计充值
        post("/api/users/set-total-recharge") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val newTotal = body["totalRecharge"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: run { AdminApi.fail(call, "累计充值无效", 400); return@post }
            if (database.setUserTotalRecharge(userId, newTotal)) {
                val target = database.getUserById(userId)
                database.addOpLog(u.id, u.username, "调整累计充值", "将 ${target?.username ?: "用户$userId"} 累计充值调整为 ¥$newTotal", call.request.local.remoteHost)
                AdminApi.ok(call, mapOf("totalRecharge" to newTotal), "累计充值已调整为 ¥$newTotal")
            } else AdminApi.fail(call, "调整失败", 400)
        }
        // ★ v1.136 管理员设置用户套餐（plan + 到期时间；代理需为下级）
        post("/api/users/set-plan") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "用户ID无效", 400); return@post }
            if (u.role != "admin" && !database.isSubordinate(u.id, userId)) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val target = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            val newPlan = body["plan"]?.jsonPrimitive?.content ?: target.plan
            val validPlans = listOf("free", "quota", "subscription", "agent", "business")
            if (newPlan !in validPlans) { AdminApi.fail(call, "无效套餐：$newPlan（可选 ${validPlans.joinToString("/")}）", 400); return@post }
            val expireAt = body["planExpireAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: target.planExpireAt
            // ★ v1.166 套餐权益自动填充：未显式传额度时，按套餐档位套用默认权益（额度 + 限速）
            val planDefaults = mapOf(
                "free" to Triple(100000L, "30", "3000"),        // 免费版：10万 token 额度，QPS 30，每日 3000 次
                "quota" to Triple(10000000L, "120", "20000"),   // 额度版：1000万 token，QPS 120，每日 2 万次
                "subscription" to Triple(50000000L, "300", "100000"), // 订阅版：5000万 token，QPS 300，每日 10 万次
                "agent" to Triple(20000000L, "200", "50000"),   // 代理版：2000万 token，QPS 200，每日 5 万次
                "business" to Triple(0L, "0", "0")              // 商业版：不限额度，不限速
            )
            val dflt = planDefaults[newPlan] ?: Triple(0L, "60", "10000")
            val newQuota = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: dflt.first
            database.updateUser(target.copy(plan = newPlan, planExpireAt = expireAt, quotaLimit = newQuota))
            // 应用限速权益（QPS / 每日次数；0 表示不限）
            val qps = dflt.second; val daily = dflt.third
            if (body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() == null) {
                runCatching {
                    database.setUserConfig(userId, "rate_qps", qps)
                    database.setUserConfig(userId, "rate_daily", daily)
                }
            }
            database.addOpLog(u.id, u.username, "设置套餐", "将 ${target.username} 套餐设为 $newPlan（到期 $expireAt，额度 $newQuota，QPS $qps，日限 $daily）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("plan" to newPlan, "planExpireAt" to expireAt, "quotaLimit" to newQuota, "rateQps" to qps, "rateDaily" to daily), "套餐已设为 $newPlan")
        }
        // ★ v1.166 套餐月费表（元/月）：免费版 0，其余按档收费
        // 订阅续费：从用户余额扣月费，延长套餐到期时间（months 个月）
        post("/api/users/subscribe") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin" && u.role != "agent" && !AdminApi.hasPerm(u, AdminApi.Perm.U_MANAGE)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val userId = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: u.id
            if (u.role != "admin" && !database.isSubordinate(u.id, userId) && userId != u.id) { AdminApi.fail(call, "只能管理自己的下级用户", 403); return@post }
            val target = database.getUserById(userId) ?: run { AdminApi.fail(call, "用户不存在", 404); return@post }
            val plan = body["plan"]?.jsonPrimitive?.content ?: target.plan
            val months = body["months"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            if (months !in 1..36) { AdminApi.fail(call, "续费月数无效（1-36）", 400); return@post }
            // ★ v1.166 从 plan_defs 读取套餐定义（支持管理员自定义套餐）
            val planDef = database.getPlanDef(plan) ?: run { AdminApi.fail(call, "无效套餐：$plan", 400); return@post }
            if (planDef["enabled"] != true) { AdminApi.fail(call, "套餐已下架：$plan", 400); return@post }
            val monthPrice = (planDef["price"] as? Number)?.toDouble() ?: 0.0
            val total = monthPrice * months
            val selfPay = (userId == u.id)
            // 扣费：为自己续费扣自己余额；管理员为他人开通可走免扣（管理操作）
            if (selfPay && total > 0) {
                if (!database.deductBalance(userId, total, "订阅续费·$plan ${months}个月")) { AdminApi.fail(call, "余额不足（需 ¥$total），请先充值", 400); return@post }
            }
            // 延长到期时间：从当前到期时间（或现在）起顺延 months 个月（按 30 天/月）
            val base = if (target.planExpireAt > System.currentTimeMillis()) target.planExpireAt else System.currentTimeMillis()
            val newExpire = base + months * 30L * 24 * 3600 * 1000
            // ★ v1.166 续费后套用套餐权益（额度 + 限速）
            val q = (planDef["quotaLimit"] as? Number)?.toLong() ?: target.quotaLimit
            val rq = (planDef["rateQps"] as? Number)?.toInt() ?: 60
            val rd = (planDef["rateDaily"] as? Number)?.toInt() ?: 10000
            database.updateUser(target.copy(plan = plan, planExpireAt = newExpire, quotaLimit = q))
            runCatching { database.setUserConfig(userId, "rate_qps", rq.toString()); database.setUserConfig(userId, "rate_daily", rd.toString()) }
            database.addOpLog(u.id, u.username, "订阅续费", "${target.username} 套餐 $plan 续费 ${months} 个月（¥$total，到期 $newExpire）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("plan" to plan, "planExpireAt" to newExpire, "paid" to total, "months" to months), "续费成功：$plan ${months} 个月")
        }

        // ★ v1.166 套餐定义列表（用户可看已上架的；管理员可看全部）——供订阅预览
        get("/api/plans") {
            val u = call.requireAuth(database) ?: return@get
            val onlyEnabled = u.role != "admin"
            AdminApi.ok(call, database.getPlanDefs(onlyEnabled), "ok")
        }
        // ★ v1.166 管理员新增/编辑套餐定义
        post("/api/admin/plan/save") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank() || !code.matches(Regex("[a-zA-Z0-9_]{2,32}"))) { AdminApi.fail(call, "套餐标识无效（字母数字下划线 2-32 位）", 400); return@post }
            val name = body["name"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { code }
            val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val months = body["months"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val quotaLimit = body["quotaLimit"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val rateQps = body["rateQps"]?.jsonPrimitive?.content?.toIntOrNull() ?: 60
            val rateDaily = body["rateDaily"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10000
            val intro = body["intro"]?.jsonPrimitive?.content?.trim().orEmpty()
            val sort = body["sort"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBoolean() ?: true
            database.upsertPlanDef(code, name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, enabled)
            database.addOpLog(u.id, u.username, "保存套餐", "套餐 $code（$name）价¥$price 额度$quotaLimit", call.request.local.remoteHost)
            AdminApi.ok(call, null, "套餐已保存")
        }
        // ★ v1.166 管理员删除套餐（内置不可删）
        post("/api/admin/plan/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank()) { AdminApi.fail(call, "标识无效", 400); return@post }
            if (database.deletePlanDef(code)) {
                database.addOpLog(u.id, u.username, "删除套餐", "套餐 $code", call.request.local.remoteHost)
                AdminApi.ok(call, null, "套餐已删除")
            } else AdminApi.fail(call, "内置套餐不可删除", 400)
        }
        // 我的分销信息（邀请码/邀请人数/累计佣金）——空码自动生成并持久化
        get("/api/me/distribution") {
            val u = call.requireAuth(database) ?: return@get
            val inviteCount = database.getInvitedCount(u.id)
            val inviteCode = database.ensureInviteCode(u.id)
            AdminApi.ok(call, mapOf(
                "inviteCode" to inviteCode,
                "inviteCount" to inviteCount,
                "commissionRate" to (u.commissionRate * 100),
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                // ★ v1.192 累计佣金（充值返佣 + 消费返佣 + 模型归属分成）
                "totalCommission" to database.getTotalCommission(u.id)
            ), "ok")
        }
        // ★ v1.166 佣金提现申请（从余额扣减，记流水；最低 10 元）
        post("/api/me/withdraw") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            if (amount < 10.0) { AdminApi.fail(call, "提现金额不能低于 ¥10", 400); return@post }
            val acct = body["account"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (acct.isBlank()) { AdminApi.fail(call, "请填写收款账号", 400); return@post }
            if (!database.deductBalance(u.id, amount, "佣金提现到 $acct")) { AdminApi.fail(call, "余额不足（当前 ¥${u.balance}）", 400); return@post }
            database.addOpLog(u.id, u.username, "提现申请", "提现 ¥$amount 到 $acct", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("amount" to amount, "balance" to database.getUserBalance(u.id)), "提现申请已提交，管理员审核后到账")
        }
        // ★ v1.166 管理员生成充值卡密
        post("/api/admin/gen-cards") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val amount = body["amount"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
            val count = body["count"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            val batch = body["batch"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "B" + System.currentTimeMillis() }
            if (amount <= 0) { AdminApi.fail(call, "金额无效", 400); return@post }
            val codes = database.genRechargeCards(amount, count, batch, u.id)
            database.addOpLog(u.id, u.username, "生成卡密", "生成 ${codes.size} 张 ¥$amount 卡密（批次 $batch）", call.request.local.remoteHost)
            AdminApi.ok(call, mapOf("batch" to batch, "count" to codes.size, "codes" to codes), "已生成 ${codes.size} 张卡密")
        }
        // ★ v1.166 卡密列表（管理员）
        get("/api/admin/cards") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            val batch = call.request.queryParameters["batch"] ?: ""
            AdminApi.ok(call, database.getRechargeCards(batch), "ok")
        }
        // ★ v1.166 兑换卡密（用户）
        post("/api/me/redeem") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val code = body["code"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (code.isBlank()) { AdminApi.fail(call, "请输入卡密", 400); return@post }
            val amt = database.redeemRechargeCard(code, u.id)
            if (amt == null) AdminApi.fail(call, "卡密无效或已被使用", 400)
            else AdminApi.ok(call, mapOf("amount" to amt, "balance" to database.getUserBalance(u.id)), "兑换成功，已充值 ¥$amt")
        }
        // 当前用户余额查询
        get("/api/me/balance") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                "quotaLimit" to u.quotaLimit,
                "quotaUsed" to u.quotaUsed,
                "plan" to u.plan,
                "planExpireAt" to u.planExpireAt
            ), "ok")
        }
        // 当前用户余额账单（充值/扣费/返佣流水）
        get("/api/me/balance-logs") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getBalanceLogs(u.id), "ok")
        }
        // 个人中心：我的资料（邮箱/昵称/通知开关）
        get("/api/me/profile") {
            val u = call.requireAuth(database) ?: return@get
            val inviteCode = database.ensureInviteCode(u.id)  // 空码自动生成持久化
            AdminApi.ok(call, mapOf(
                "id" to u.id,
                "username" to u.username,
                "displayName" to u.displayName,
                "role" to u.role,
                "email" to u.email,
                "notifyEnabled" to u.notifyEnabled,
                "balance" to u.balance,
                "totalRecharge" to u.totalRecharge,
                // ★ v1.192 累计佣金（充值/消费返佣 + 模型归属分成）
                "totalCommission" to database.getTotalCommission(u.id),
                "inviteCode" to inviteCode,
                "createdAt" to u.createdAt,
                "commissionRate" to u.commissionRate,
                // ★ v1.166 个人中心套餐卡片字段
                "plan" to u.plan,
                "planExpireAt" to u.planExpireAt,
                "quotaLimit" to (if (u.plan==="free" && u.quotaLimit<=0) (database.getPlanDef("free")?.get("quotaLimit") as? Number)?.toLong() ?: 100000L else u.quotaLimit),
                "quotaUsed" to u.quotaUsed,
                // ★ v1.166 返回套餐定义（名称/介绍/价格），免费版补齐默认额度供前端显示
                "planName" to (database.getPlanDef(u.plan)?.get("name") as? String ?: u.plan),
                "planIntro" to (database.getPlanDef(u.plan)?.get("intro") as? String ?: ""),
                "planPrice" to ((database.getPlanDef(u.plan)?.get("price") as? Number)?.toDouble() ?: 0.0),
                "totpEnabled" to (u.totpSecret.isNotBlank())
            ), "ok")
        }
        // 个人中心：更新邮箱/昵称/通知开关
        post("/api/me/profile") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val email = body["email"]?.jsonPrimitive?.content ?: u.email
            val displayName = body["displayName"]?.jsonPrimitive?.content ?: u.displayName
            val notifyEnabled = body["notifyEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: u.notifyEnabled
            // 简单邮箱校验
            if (email.isNotBlank() && !email.contains("@")) { AdminApi.fail(call, "邮箱格式不正确", 400); return@post }
            database.updateUserEmail(u.id, email.trim(), notifyEnabled)
            database.updateUserDisplayName(u.id, displayName.trim())
            database.addOpLog(u.id, u.username, "更新个人中心", "邮箱/昵称", call.request.local.remoteHost)
            AdminApi.ok(call, null, "个人资料已更新")
        }
        // ★ v52 生成 QQ 绑定码（网页端生成，群里发「绑定码 xxxx」绑定，无需私聊）
        post("/api/me/bind-code") {
            val u = call.requireAuth(database) ?: return@post
            // 6 位随机码 + 5 分钟过期
            val code = (100000 + (Math.random() * 900000).toInt()).toString()
            val expireAt = System.currentTimeMillis() + 5 * 60 * 1000L
            database.setConfig("qq_bind_code_$code", "${u.id}|$expireAt")
            AdminApi.ok(call, mapOf("code" to code, "expireSeconds" to 300), "绑定码已生成（5分钟内有效，群里发「绑定码 $code」完成绑定）")
        }
        // 限流配置：读取（QPS/每日配额，0=不限）
        get("/api/me/rate") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, mapOf(
                "qps" to database.getUserConfig(u.id, "rate_qps", "60"),
                "daily" to database.getUserConfig(u.id, "rate_daily", "10000")
            ), "ok")
        }
        // 限流配置：保存
        post("/api/me/rate") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val qps = body["qps"]?.jsonPrimitive?.content?.toIntOrNull() ?: 60
            val daily = body["daily"]?.jsonPrimitive?.content?.toIntOrNull() ?: 10000
            if (qps < 0 || daily < 0) { AdminApi.fail(call, "限流值不能为负数", 400); return@post }
            database.setUserConfig(u.id, "rate_qps", qps.toString())
            database.setUserConfig(u.id, "rate_daily", daily.toString())
            AdminApi.ok(call, null, "限流配置已保存（0=不限流）")
        }
        // 人格配置：读取/保存
        get("/api/persona") {
            val user = call.requireAuth(database) ?: return@get
            val persona = database.getPersona(user.id)
            if (persona != null) AdminApi.ok(call, persona, "ok")
            else AdminApi.ok(call, mapOf<String, Any?>(), "暂无配置")
        }
        post("/api/persona") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val p = com.qitong.gateway.model.Persona(
                userId = user.id,
                name = body["name"]?.jsonPrimitive?.content ?: "",
                age = body["age"]?.jsonPrimitive?.content ?: "",
                personality = body["personality"]?.jsonPrimitive?.content ?: "",
                tone = body["tone"]?.jsonPrimitive?.content ?: "",
                background = body["background"]?.jsonPrimitive?.content ?: "",
                openness = body["openness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                conscientiousness = body["conscientiousness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                extraversion = body["extraversion"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                agreeableness = body["agreeableness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                neuroticism = body["neuroticism"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                memoryEnabled = body["memoryEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            )
            database.savePersona(p)
            AdminApi.ok(call, null, "人格配置已保存")
        }
        // ===== 数据备份/恢复（APP↔线上互传） =====
        // 导出：服务商/模型/配置/密钥/规则/人格/记忆/自定义技能
        get("/api/backup/export") {
            val user = call.requireAuth(database) ?: return@get
            val isAdmin = user.role == "admin"
            val data = buildJsonObject {
                put("version", JsonPrimitive("1.276"))
                put("exportedAt", JsonPrimitive(System.currentTimeMillis()))
                put("username", JsonPrimitive(user.username))
                // 服务商（admin全量，用户自己的+公用）
                put("providers", JsonArray(
                    (if (isAdmin) database.getProviders() else database.getVisibleProviders(user.id).filter { it.isPublic || it.ownerId == user.id })
                        .map { p ->
                            buildJsonObject {
                                put("name", JsonPrimitive(p.name)); put("type", JsonPrimitive(p.type))
                                put("baseUrl", JsonPrimitive(p.baseUrl)); put("port", JsonPrimitive(p.port))
                                put("apiKey", JsonPrimitive(p.apiKey ?: "")); put("isEnabled", JsonPrimitive(p.isEnabled))
                                put("chatPath", JsonPrimitive(p.chatPath ?: "")); put("customId", JsonPrimitive(p.customId))
                                put("isPublic", JsonPrimitive(p.isPublic)); put("ownerId", JsonPrimitive(p.ownerId))
                            }
                        }
                ))
                // 模型（admin全量，用户自己的）
                put("models", JsonArray(
                    (if (isAdmin) database.getModels() else database.getModels().filter { it.isPublic || it.ownerId == user.id })
                        .map { m ->
                            buildJsonObject {
                                put("providerId", JsonPrimitive(m.providerId)); put("modelId", JsonPrimitive(m.modelId))
                                put("displayName", JsonPrimitive(m.displayName)); put("isEnabled", JsonPrimitive(m.isEnabled))
                                put("customAlias", JsonPrimitive(m.customAlias)); put("isPublic", JsonPrimitive(m.isPublic))
                                put("price", JsonPrimitive(m.price)); put("ownerId", JsonPrimitive(m.ownerId))
                            }
                        }
                ))
                // 人格 + 记忆
                if (!isAdmin) {
                    database.getPersona(user.id)?.let { p ->
                        put("persona", buildJsonObject {
                            put("name", JsonPrimitive(p.name)); put("age", JsonPrimitive(p.age))
                            put("personality", JsonPrimitive(p.personality)); put("tone", JsonPrimitive(p.tone))
                            put("background", JsonPrimitive(p.background))
                            put("openness", JsonPrimitive(p.openness)); put("conscientiousness", JsonPrimitive(p.conscientiousness))
                            put("extraversion", JsonPrimitive(p.extraversion)); put("agreeableness", JsonPrimitive(p.agreeableness))
                            put("neuroticism", JsonPrimitive(p.neuroticism)); put("memoryEnabled", JsonPrimitive(p.memoryEnabled))
                        })
                    }
                    put("memories", JsonArray(database.getMemories(user.id, 500).map { m ->
                        buildJsonObject {
                            put("title", JsonPrimitive(m["title"] as? String ?: ""))
                            put("content", JsonPrimitive(m["content"] as? String ?: ""))
                            put("type", JsonPrimitive(m["type"] as? String ?: "short"))
                            put("emotion", JsonPrimitive(m["emotion"] as? String ?: "neutral"))
                            put("importance", JsonPrimitive(m["importance"] as? Int ?: 5))
                        }
                    }))
                }
                // 自定义技能（按用户隔离）
                put("customSkills", JsonArray(database.getUserConfig(user.id, "custom_skills", "[]").let { s ->
                    try { kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s) } catch (_: Exception) { JsonArray(emptyList()) }
                }))
                // ★ 系统级全量备份（仅管理员）：QQ机器人/群配置/用户/系统配置/API密钥
                if (isAdmin) {
                    put("qqBots", JsonArray(database.getQqBots().map { b ->
                        buildJsonObject {
                            put("appid", JsonPrimitive(b["appid"] as? String ?: ""))
                            put("name", JsonPrimitive(b["name"] as? String ?: ""))
                            put("appSecret", JsonPrimitive(b["appSecret"] as? String ?: ""))
                            put("useSandbox", JsonPrimitive((b["useSandbox"] as? Boolean) ?: false))
                            put("enabled", JsonPrimitive((b["enabled"] as? Boolean) ?: true))
                            put("aiModel", JsonPrimitive(b["aiModel"] as? String ?: "qtai-sj"))
                            put("systemPrompt", JsonPrimitive(b["systemPrompt"] as? String ?: ""))
                            put("welcome", JsonPrimitive(b["welcome"] as? String ?: ""))
                        }
                    }))
                    put("qqGroups", JsonArray(database.getQqGroups().map { g ->
                        buildJsonObject {
                            put("groupOpenid", JsonPrimitive(g["groupOpenid"] as? String ?: ""))
                            put("aiEnabled", JsonPrimitive(g["aiEnabled"] as? Boolean ?: true))
                            put("welcomeEnabled", JsonPrimitive(g["welcomeEnabled"] as? Boolean ?: true))
                            put("greeting", JsonPrimitive(g["greeting"] as? String ?: ""))
                            put("groupName", JsonPrimitive(g["groupName"] as? String ?: ""))
                            put("groupPrompt", JsonPrimitive(g["groupPrompt"] as? String ?: ""))
                            put("adminMute", JsonPrimitive(g["adminMute"] as? Boolean ?: true))
                            put("adminKick", JsonPrimitive(g["adminKick"] as? Boolean ?: true))
                            put("adminManage", JsonPrimitive(g["adminManage"] as? Boolean ?: true))
                        }
                    }))
                    put("qqUsers", JsonArray(database.getQqUsers().map { u ->
                        buildJsonObject {
                            put("openid", JsonPrimitive(u["openid"] as? String ?: ""))
                            put("displayName", JsonPrimitive(u["displayName"] as? String ?: ""))
                            put("permLevel", JsonPrimitive(u["permLevel"] as? Int ?: 1))
                            put("aiEnabled", JsonPrimitive(u["aiEnabled"] as? Boolean ?: true))
                            put("persona", JsonPrimitive(u["persona"] as? String ?: ""))
                        }
                    }))
                    put("systemConfig", JsonArray(database.getAllConfigs().map { c ->
                        buildJsonObject {
                            put("key", JsonPrimitive(c["key"] as? String ?: ""))
                            put("value", JsonPrimitive(c["value"] as? String ?: ""))
                        }
                    }))
                    put("apiKeys", JsonArray(database.getApiKeys().map { k ->
                        buildJsonObject {
                            put("key", JsonPrimitive(k.key))
                            put("label", JsonPrimitive(k.label))
                            put("enabled", JsonPrimitive(k.enabled))
                        }
                    }))
                }
            }
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", data)
            }, 200)
        }
        // 导入
        post("/api/backup/import") {
            val user = call.requireAuth(database) ?: return@post
            val isAdmin = user.role == "admin"
            val rawBody = call.receive<JsonObject>()
            // 兼容导出文件整体结构 {code,msg,data:{...}} 与直接 {providers,...}
            val body = rawBody["data"]?.let { if (it is JsonObject) it else rawBody } ?: rawBody
            var imported = 0
            // 导入服务商（已存在同名则跳过）
            body["providers"]?.jsonArray?.forEach { item ->
                val obj = item.jsonObject
                val pName = obj["name"]?.jsonPrimitive?.content ?: return@forEach
                if (database.getProviders().any { it.name == pName }) return@forEach
                val p = com.qitong.gateway.model.Provider(
                    name = pName,
                    type = obj["type"]?.jsonPrimitive?.content ?: "OpenAI Compatible",
                    baseUrl = obj["baseUrl"]?.jsonPrimitive?.content ?: "",
                    port = obj["port"]?.jsonPrimitive?.content ?: "",
                    apiKey = obj["apiKey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    chatPath = obj["chatPath"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    customId = obj["customId"]?.jsonPrimitive?.content ?: "",
                    isPublic = if (isAdmin) (obj["isPublic"]?.jsonPrimitive?.content == "true") else false,
                    ownerId = if (isAdmin) (obj["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) else user.id
                )
                database.addProvider(p); imported++
            }
            // 导入模型（admin全量，用户自己的）
            body["models"]?.jsonArray?.forEach { item ->
                val obj = item.jsonObject
                val providerId = obj["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@forEach
                val modelId = obj["modelId"]?.jsonPrimitive?.content ?: return@forEach
                val display = obj["displayName"]?.jsonPrimitive?.content ?: modelId
                if (database.getModelByKey(providerId, modelId) == null) {
                    database.addModel(com.qitong.gateway.model.AiModel(
                        providerId = providerId, modelId = modelId, displayName = display,
                        isEnabled = obj["isEnabled"]?.jsonPrimitive?.content != "false",
                        customAlias = obj["customAlias"]?.jsonPrimitive?.content ?: "",
                        isPublic = if (isAdmin) (obj["isPublic"]?.jsonPrimitive?.content == "true") else false,
                        price = obj["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0,
                        ownerId = if (isAdmin) (obj["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L) else user.id
                    )); imported++
                }
            }
            // 导入人格
            if (!isAdmin) {
                body["persona"]?.jsonObject?.let { p ->
                    database.savePersona(com.qitong.gateway.model.Persona(
                        userId = user.id,
                        name = p["name"]?.jsonPrimitive?.content ?: "",
                        age = p["age"]?.jsonPrimitive?.content ?: "",
                        personality = p["personality"]?.jsonPrimitive?.content ?: "",
                        tone = p["tone"]?.jsonPrimitive?.content ?: "",
                        background = p["background"]?.jsonPrimitive?.content ?: "",
                        openness = p["openness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        conscientiousness = p["conscientiousness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        extraversion = p["extraversion"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        agreeableness = p["agreeableness"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        neuroticism = p["neuroticism"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.5,
                        memoryEnabled = p["memoryEnabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
                    )); imported++
                }
                // 导入记忆
                body["memories"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    database.addMemory(
                        user.id,
                        obj["title"]?.jsonPrimitive?.content ?: "",
                        obj["content"]?.jsonPrimitive?.content ?: "",
                        obj["type"]?.jsonPrimitive?.content ?: "short",
                        obj["emotion"]?.jsonPrimitive?.content ?: "neutral",
                        obj["importance"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5,
                        "import", "", ""
                    ); imported++
                }
            }
            // 导入自定义技能（按用户隔离）
            body["customSkills"]?.let { cs ->
                if (cs is JsonArray || cs is JsonObject) {
                    database.setUserConfig(user.id, "custom_skills", cs.toString())
                    imported++
                }
            }
            // ★ 系统级导入（仅管理员）：QQ机器人/群配置/系统配置/API密钥
            if (isAdmin) {
                body["qqBots"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val appid = obj["appid"]?.jsonPrimitive?.content ?: return@forEach
                    database.upsertQqBot(
                        appid,
                        obj["name"]?.jsonPrimitive?.content ?: "",
                        obj["appSecret"]?.jsonPrimitive?.content ?: "",
                        obj["useSandbox"]?.jsonPrimitive?.content == "true",
                        obj["name"]?.jsonPrimitive?.content ?: appid,
                        obj["enabled"]?.jsonPrimitive?.content != "false",
                        obj["aiModel"]?.jsonPrimitive?.content ?: "qtai-sj",
                        obj["systemPrompt"]?.jsonPrimitive?.content ?: "",
                        obj["welcome"]?.jsonPrimitive?.content ?: ""
                    ); imported++
                }
                body["qqGroups"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val gOpenid = obj["groupOpenid"]?.jsonPrimitive?.content ?: return@forEach
                    database.updateQqGroup(
                        gOpenid,
                        obj["aiEnabled"]?.jsonPrimitive?.content != "false",
                        obj["welcomeEnabled"]?.jsonPrimitive?.content != "false",
                        obj["greeting"]?.jsonPrimitive?.content ?: "",
                        obj["adminMute"]?.jsonPrimitive?.content != "false",
                        obj["adminKick"]?.jsonPrimitive?.content != "false",
                        obj["adminManage"]?.jsonPrimitive?.content != "false",
                        obj["groupName"]?.jsonPrimitive?.content ?: "",
                        obj["groupPrompt"]?.jsonPrimitive?.content ?: ""
                    ); imported++
                }
                body["systemConfig"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val k = obj["key"]?.jsonPrimitive?.content ?: return@forEach
                    val v = obj["value"]?.jsonPrimitive?.content ?: ""
                    database.setConfig(k, v); imported++
                }
                body["apiKeys"]?.jsonArray?.forEach { item ->
                    val obj = item.jsonObject
                    val k = obj["key"]?.jsonPrimitive?.content ?: return@forEach
                    database.addApiKey(com.qitong.gateway.model.ApiKeyEntry(
                        key = k,
                        label = obj["label"]?.jsonPrimitive?.content ?: "导入",
                        enabled = obj["enabled"]?.jsonPrimitive?.content != "false"
                    )); imported++
                }
            }
            AdminApi.ok(call, mapOf("imported" to imported), "导入成功 $imported 项")
        }
        // ===== 自定义技能（按用户隔离，无需系统配置权限） =====
        get("/api/skills") {
            val user = call.requireAuth(database) ?: return@get
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            AdminApi.ok(call, arr.toList(), "ok")
        }
        post("/api/skills") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val name = body["name"]?.jsonPrimitive?.content?.trim() ?: ""
            val desc = body["description"]?.jsonPrimitive?.content?.trim() ?: ""
            if (name.isBlank() || desc.isBlank()) { AdminApi.fail(call, "请填写技能名称和描述", 400); return@post }
            val triggers = body["triggers"]?.jsonArray?.map { it.jsonPrimitive.content.trim() }?.filter { it.isNotBlank() } ?: emptyList()
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            val list = arr.toMutableList()
            list.add(buildJsonObject {
                put("name", JsonPrimitive(name)); put("description", JsonPrimitive(desc))
                put("triggers", JsonArray(triggers.map { JsonPrimitive(it) }))
            })
            database.setUserConfig(user.id, "custom_skills", JsonArray(list).toString())
            AdminApi.ok(call, mapOf("count" to list.size), "技能已添加")
        }
        delete("/api/skills/{idx}") {
            val user = call.requireAuth(database) ?: return@delete
            val idx = call.parameters["idx"]?.toIntOrNull() ?: -1
            val s = database.getUserConfig(user.id, "custom_skills", "[]")
            val arr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s)
            } catch (_: Exception) { JsonArray(emptyList()) }
            if (idx >= 0 && idx < arr.size) {
                val newList = arr.toMutableList().apply { removeAt(idx) }
                database.setUserConfig(user.id, "custom_skills", JsonArray(newList).toString())
                AdminApi.ok(call, mapOf("count" to newList.size), "技能已删除")
            } else AdminApi.fail(call, "技能索引无效", 400)
        }
        // 从 URL/Git raw 导入技能（支持 JSON 数组或对象格式）
        post("/api/skills/import") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val url = body["url"]?.jsonPrimitive?.content ?: ""
            if (url.isBlank()) { AdminApi.fail(call, "请输入技能URL", 400); return@post }
            // 请求远程技能文件
            var imported = 0
            try {
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val req = okhttp3.Request.Builder().url(url).header("User-Agent", "qitong-gateway").build()
                val resp = client.newCall(req).execute()
                val text = resp.body?.string() ?: ""
                resp.close()
                if (text.isBlank()) { AdminApi.fail(call, "远程内容为空", 400); return@post }
                // 解析 JSON（数组或对象）
                val parsed = try { kotlinx.serialization.json.Json.parseToJsonElement(text) } catch (_: Exception) { null }
                val items = when (parsed) {
                    is JsonArray -> parsed.toList()
                    is JsonObject -> listOf(parsed)
                    else -> emptyList()
                }
                if (items.isEmpty()) { AdminApi.fail(call, "无法解析技能格式（应为JSON数组）", 400); return@post }
                val s = database.getUserConfig(user.id, "custom_skills", "[]")
                val arr = try { kotlinx.serialization.json.Json.decodeFromString<JsonArray>(s) } catch (_: Exception) { JsonArray(emptyList()) }
                val list = arr.toMutableList()
                items.forEach { item ->
                    if (item is JsonObject) {
                        val name = item["name"]?.jsonPrimitive?.content ?: item["title"]?.jsonPrimitive?.content ?: ""
                        val desc = item["description"]?.jsonPrimitive?.content ?: item["desc"]?.jsonPrimitive?.content ?: ""
                        if (name.isNotBlank() && desc.isNotBlank() && !list.any { it is JsonObject && it["name"]?.jsonPrimitive?.content == name }) {
                            val trigs = mutableListOf<String>()
                            item["triggers"]?.let { t ->
                                if (t is JsonArray) t.forEach { trigs.add(it.jsonPrimitive.content) }
                                else if (t is JsonPrimitive) trigs.add(t.content)
                            }
                            list.add(buildJsonObject {
                                put("name", JsonPrimitive(name)); put("description", JsonPrimitive(desc))
                                put("triggers", JsonArray(trigs.map { JsonPrimitive(it) }))
                            })
                            imported++
                        }
                    }
                }
                if (imported > 0) {
                    database.setUserConfig(user.id, "custom_skills", JsonArray(list).toString())
                    AdminApi.ok(call, mapOf("imported" to imported, "count" to list.size), "成功导入 $imported 个技能")
                } else {
                    AdminApi.ok(call, mapOf("imported" to 0, "count" to list.size), "没有新技能可导入（可能已存在）")
                }
            } catch (e: Exception) {
                AdminApi.fail(call, "导入失败: ${e.message}", 400)
            }
        }
        // ===== 大脑记忆（按用户隔离） =====
        get("/api/memory") {
            val u = call.requireAuth(database) ?: return@get
            // ★ v1.166 记忆隔离升级：管理员默认只显示自己的账号记忆（对齐「页面数据一律只显示当前登录用户自己的」）
            //   管理员传 all=1 看全部来源；传 uid= 查指定账号记忆；传 openid=（可选 botId=）查指定 QQ/微信用户记忆
            if (u.role == "admin") {
                val all = call.queryParameters["all"] == "1"
                val uid = call.queryParameters["uid"]?.toLongOrNull() ?: 0L
                val openid = call.queryParameters["openid"].orEmpty()
                val botId = call.queryParameters["botId"]?.toLongOrNull() ?: 0L
                val data = when {
                    uid > 0 -> database.getAllMemories(500, userId = uid)
                    openid.isNotBlank() -> database.getAllMemories(500, openid = openid, botId = botId)
                    all -> database.getAllMemories(500)
                    else -> database.getAllMemories(500, userId = u.id)  // 默认：管理员自己的账号记忆
                }
                AdminApi.ok(call, data, "ok")
            } else {
                AdminApi.ok(call, database.getMemories(u.id), "ok")
            }
        }
        post("/api/memory") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val type = body["type"]?.jsonPrimitive?.content ?: "short"
            val emotion = body["emotion"]?.jsonPrimitive?.content ?: "neutral"
            val importance = body["importance"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5
            val tags = body["tags"]?.jsonPrimitive?.content ?: ""
            val modelId = body["modelId"]?.jsonPrimitive?.content ?: ""
            val id = database.addMemory(user.id, title, content, type, emotion, importance, "manual", tags, modelId)
            AdminApi.ok(call, mapOf("id" to id), "记忆已保存")
        }
        delete("/api/memory/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            val user = call.requireAuth(database) ?: return@delete
            database.deleteMemory(id, user.id)
            AdminApi.ok(call, null, "已删除")
        }
        post("/api/memory/clear") {
            val user = call.requireAuth(database) ?: return@post
            database.clearMemories(user.id)
            AdminApi.ok(call, null, "记忆已清空")
        }
        // ★ v1.166 批量删除记忆（管理员可删任意来源含QQ/微信/群；普通用户只能删自己的）
        post("/api/memory/batch-delete") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val ids = body["ids"]?.jsonPrimitive?.content?.let { s ->
                runCatching { kotlinx.serialization.json.Json.decodeFromString<List<Long>>(s) }.getOrElse { emptyList() }
            } ?: emptyList()
            if (ids.isEmpty()) { AdminApi.fail(call, "请选择要删除的记忆", 400); return@post }
            var deleted = 0
            for (id in ids) {
                if (user.role == "admin") {
                    // 管理员：删除任意来源记忆
                    val ok = database.deleteMemoryAny(id)
                    if (ok) deleted++
                } else {
                    // 普通用户：只能删自己的账号记忆（来源 tags 为空=账号记忆）
                    database.deleteMemory(id, user.id)
                    deleted++
                }
            }
            AdminApi.ok(call, mapOf("deleted" to deleted), "已删除 $deleted 条记忆")
        }
        // ★ v1.166 管理员清空全部记忆（含QQ/微信/群来源）
        post("/api/memory/clear-all") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "仅管理员", 403); return@post }
            val n = database.clearAllMemories()
            AdminApi.ok(call, mapOf("deleted" to n), "已清空全部 $n 条记忆")
        }
                // ===== qtai-sj 大脑绑定（按用户） =====
        get("/api/qtai/brain") {
            val user = call.requireAuth(database) ?: return@get
            val brain = database.getUserConfig(user.id, "qtai_brain", "")
            AdminApi.ok(call, mapOf("brain" to brain), "ok")
        }
        post("/api/qtai/brain") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val brain = body["brain"]?.jsonPrimitive?.content ?: ""
            database.setUserConfig(user.id, "qtai_brain", brain)
            AdminApi.ok(call, null, if (brain.isBlank()) "已解除大脑绑定" else "大脑已绑定: $brain")
        }
        // ===== 记忆配置（对齐原APP MemoryConfig：模型独立记忆开关） =====
        get("/api/memory/config") {
            val user = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getMemoryConfig(user.id), "ok")
        }
        post("/api/memory/config") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val config = mutableMapOf<String, Any?>()
            body["enabled"]?.let { config["enabled"] = it.jsonPrimitive.content == "true" }
            body["saveMode"]?.let { config["saveMode"] = it.jsonPrimitive.content }
            body["empathyLevel"]?.let { config["empathyLevel"] = it.jsonPrimitive.content.toIntOrNull() ?: 8 }
            body["thinkingDepth"]?.let { config["thinkingDepth"] = it.jsonPrimitive.content.toIntOrNull() ?: 3 }
            body["catchphrases"]?.let { config["catchphrases"] = it.jsonPrimitive.content }
            body["forbiddenWords"]?.let { config["forbiddenWords"] = it.jsonPrimitive.content }
            body["expertise"]?.let { config["expertise"] = it.jsonPrimitive.content }
            body["communicationStyle"]?.let { config["communicationStyle"] = it.jsonPrimitive.content }
            body["modelIndependent"]?.let { config["modelIndependent"] = it.jsonPrimitive.content == "true" }
            database.saveMemoryConfig(user.id, config)
            AdminApi.ok(call, null, "记忆配置已保存")
        }
        // ===== 公告（首页顶部，任意用户可见） =====
        get("/api/announcements") {
            call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getAnnouncements(), "ok")
        }
        // ===== 公告管理（仅管理员） =====
        post("/api/announcements") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val isPinned = body["isPinned"]?.jsonPrimitive?.content == "true"
            if (title.isBlank() || content.isBlank()) { AdminApi.fail(call, "标题和内容不能为空", 400); return@post }
            database.addAnnouncement(title, content, user.id, isPinned)
            database.addOpLog(user.id, user.username, "新增公告", title, call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已发布")
        }
        post("/api/announcements/update") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            val isPinned = body["isPinned"]?.jsonPrimitive?.content == "true"
            database.updateAnnouncement(id, title, content, isPinned)
            database.addOpLog(user.id, user.username, "更新公告", title, call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已更新")
        }
        post("/api/announcements/delete") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: return@post
            database.deleteAnnouncement(id)
            database.addOpLog(user.id, user.username, "删除公告", "id=$id", call.request.local.remoteHost)
            AdminApi.ok(call, null, "公告已删除")
        }
        // ===== 工单（用户提交，管理员可查看/反馈） =====
        get("/api/tickets") {
            val user = call.requireAuth(database) ?: return@get
            val isAdmin = user.role == "admin"
            val tickets = database.getTickets(if (isAdmin) null else user.id, isAdmin)
            // 补充用户昵称
            AdminApi.ok(call, tickets, "ok")
        }
        post("/api/tickets") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val title = body["title"]?.jsonPrimitive?.content ?: ""
            if (title.isBlank()) { AdminApi.fail(call, "请填写标题", 400); return@post }
            val id = database.addTicket(user.id, title)
            database.addOpLog(user.id, user.username, "提交工单", title, call.request.local.remoteHost)
            // 新工单通知管理员
            Thread {
                try { kotlinx.coroutines.runBlocking { com.qitong.gateway.notify.NotificationManager.notify(
                    database, "🎫 新工单",
                    "用户 ${user.username} 提交工单: $title"
                ) } } catch (_: Exception) {}
            }.start()
            AdminApi.ok(call, mapOf("id" to id), "工单已提交")
        }
        get("/api/tickets/{id}/messages") {
            val user = call.requireAuth(database) ?: return@get
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限查看该工单", 403); return@get }
            AdminApi.ok(call, database.getTicketMessages(id), "ok")
        }
        post("/api/tickets/{id}/messages") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val content = body["content"]?.jsonPrimitive?.content ?: ""
            if (content.isBlank()) { AdminApi.fail(call, "消息不能为空", 400); return@post }
            database.addTicketMessage(id, user.id, if (isAdmin) "admin" else "user", content)
            AdminApi.ok(call, null, "已回复")
        }
        post("/api/tickets/{id}/status") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin) { AdminApi.fail(call, "仅管理员可变更状态", 403); return@post }
            val body = call.receive<JsonObject>()
            val status = body["status"]?.jsonPrimitive?.content ?: "open"
            database.updateTicketStatus(id, status)
            AdminApi.ok(call, null, "状态已更新为 $status")
        }
        post("/api/tickets/{id}/delete") {
            val user = call.requireAuth(database) ?: return@post
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val isAdmin = user.role == "admin"
            if (!isAdmin && !database.isTicketOwner(id, user.id)) { AdminApi.fail(call, "无权限", 403); return@post }
            database.deleteTicket(id)
            AdminApi.ok(call, null, "工单已删除")
        }
        // ===== 操作日志（管理员=全部；普通用户=自己的，独立可见） =====
        get("/api/logs") {
            val user = call.requireAuth(database) ?: return@get
            // 普通用户只看自己的操作日志，管理员看全部
            val logs = if (user.role == "admin") database.getOpLogs()
                else database.getOpLogs(user.id)
            AdminApi.ok(call, logs, "ok")
        }
        // 登录日志（宝塔风格：登录IP/成功失败/时间；管理员=全部，普通用户=自己的）
        get("/api/logs/login") {
            val user = call.requireAuth(database) ?: return@get
            val logs = if (user.role == "admin") database.getLoginLogs()
                else database.getLoginLogs(user.id)
            AdminApi.ok(call, logs, "ok")
        }
        post("/api/logs/clear") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearOpLogs()
            AdminApi.ok(call, null, "日志已清空")
        }
        post("/api/logs/login/clear") {
            val user = call.requireAuth(database) ?: return@post
            if (user.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            database.clearLoginLogs()
            AdminApi.ok(call, null, "登录日志已清空")
        }
        // ===== 通知设置（钉钉Webhook + 邮箱SMTP，仅管理员） =====
        get("/api/notify/config") {
            val u = call.requireAuth(database) ?: return@get
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@get }
            AdminApi.ok(call, com.qitong.gateway.notify.NotificationManager.getConfig(database), "ok")
        }
        post("/api/notify/config") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val cfg = mutableMapOf<String, String>()
            body["dingtalk_webhook"]?.let { cfg["dingtalk_webhook"] = it.jsonPrimitive.content }
            body["email_smtp_host"]?.let { cfg["email_smtp_host"] = it.jsonPrimitive.content }
            body["email_smtp_port"]?.let { cfg["email_smtp_port"] = it.jsonPrimitive.content }
            body["email_username"]?.let { cfg["email_username"] = it.jsonPrimitive.content }
            body["email_password"]?.let { cfg["email_password"] = it.jsonPrimitive.content }
            body["email_to"]?.let { cfg["email_to"] = it.jsonPrimitive.content }
            body["email_tls"]?.let { cfg["email_tls"] = it.jsonPrimitive.content }
            body["enable_dingtalk"]?.let { cfg["enable_dingtalk"] = it.jsonPrimitive.content }
            body["enable_email"]?.let { cfg["enable_email"] = it.jsonPrimitive.content }
            com.qitong.gateway.notify.NotificationManager.saveConfig(database, cfg)
            database.addOpLog(u.id, u.username, "更新通知配置", "钉钉/邮箱", call.request.local.remoteHost)
            AdminApi.ok(call, null, "通知配置已保存")
        }
        post("/api/notify/test") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "无权限", 403); return@post }
            val body = call.receive<JsonObject>()
            val msg = body["message"]?.jsonPrimitive?.content ?: "【綦桐AI网关】测试通知，配置成功！"
            com.qitong.gateway.notify.NotificationManager.notify(database, "綦桐AI网关通知", msg)
            AdminApi.ok(call, null, "通知已发送（钉钉/邮箱）")
        }
        // ===== qtai-sj MCP 控制接口（对齐APP远程控制） =====
        // action: status(状态) / setbrain(设大脑) / setactive(设活跃模型) / speedtest(测速) / toggle(启停) / forced(强制池)
        post("/api/qtai/mcp") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val action = body["action"]?.jsonPrimitive?.content ?: "status"
            when (action) {
                "status" -> {
                    val brain = database.getUserConfig(user.id, "qtai_brain", "")
                    val active = database.getConfig("active_model_key", "").substringAfter("::", "")
                    AdminApi.ok(call, mapOf(
                        "running" to GatewayProxy.running,
                        "brain" to brain,
                        "activeModel" to active,
                        "autoFailover" to database.getConfig("auto_failover", "true"),
                        "balance" to user.balance
                    ), "ok")
                }
                "setbrain" -> {
                    val brain = body["brain"]?.jsonPrimitive?.content ?: ""
                    database.setUserConfig(user.id, "qtai_brain", brain)
                    AdminApi.ok(call, mapOf("brain" to brain), "大脑已绑定")
                }
                "setactive" -> {
                    val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
                    if (modelKey.isNotBlank()) {
                        database.setConfig("active_model_key", modelKey)
                        AdminApi.ok(call, mapOf("activeModel" to modelKey.substringAfter("::", modelKey)), "活跃模型已设置")
                    } else AdminApi.fail(call, "modelKey不能为空", 400)
                }
                "speedtest" -> {
                    val results = GatewayScheduler.refreshHealthCache(database, force = true)
                    GatewayScheduler.buildPipelineSortedModels(database)
                    val ok = results.count { it.isHealthy }
                    AdminApi.ok(call, mapOf("total" to results.size, "ok" to ok), "测速完成")
                }
                "toggle" -> {
                    GatewayProxy.running = !GatewayProxy.running
                    AdminApi.ok(call, mapOf("running" to GatewayProxy.running), if (GatewayProxy.running) "网关已启动" else "网关已停止")
                }
                "forced" -> {
                    val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
                    val current = database.getUserConfig(user.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }.toMutableList()
                    if (modelKey.isNotBlank()) {
                        // 点灯=强制切换：无论是否已在池中，都移到首位
                        current.remove(modelKey)
                        current.add(0, modelKey)
                        database.setUserConfig(user.id, "forced_pool_keys", current.joinToString(","))
                        database.setUserConfig(user.id, "active_model_key", modelKey)
                        AdminApi.ok(call, mapOf("forcedPool" to current), "已强制切换到 $modelKey")
                    } else {
                        database.setUserConfig(user.id, "forced_pool_keys", "")
                        AdminApi.ok(call, mapOf("forcedPool" to emptyList<String>()), "强制池已清空")
                    }
                }
                else -> AdminApi.fail(call, "未知操作", 400)
            }
        }
        // ===== 语言设置（按用户） =====
        get("/api/me/language") {
            val user = call.requireAuth(database) ?: return@get
            val lang = database.getUserConfig(user.id, "language", "zh")
            AdminApi.ok(call, mapOf("language" to lang), "ok")
        }
        post("/api/me/language") {
            val user = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val lang = body["language"]?.jsonPrimitive?.content ?: "zh"
            database.setUserConfig(user.id, "language", lang)
            AdminApi.ok(call, null, "语言已切换")
        }
        // 密钥编辑（启用/停用/放模型）
        post("/api/keys/update") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val key = body["key"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "密钥无效", 400); return@post }
            val entry = database.getApiKeys().find { it.key == key } ?: run { AdminApi.fail(call, "密钥不存在", 404); return@post }
            if (!AdminApi.canManageResource(u, AdminApi.Perm.K_MANAGE, entry.ownerId)) { AdminApi.fail(call, "无权限编辑该密钥", 403); return@post }
            val updated = entry.copy(
                label = body["label"]?.jsonPrimitive?.content ?: entry.label,
                enabled = body["enabled"]?.let {
                    when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> entry.enabled }
                } ?: entry.enabled,
                allowedModels = body["allowedModels"]?.let {
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { entry.allowedModels }
                } ?: entry.allowedModels,
                qtaiSjAccess = body["qtaiSjAccess"]?.let {
                    when { it is JsonPrimitive && it.isString -> it.content == "true" || it.content == "1"; else -> entry.qtaiSjAccess }
                } ?: entry.qtaiSjAccess
            )
            database.updateApiKey(updated)
            AdminApi.ok(call, null, "密钥已更新")
        }

        // 聊天（按用户隔离）
        get("/api/conversations") { val u = call.requireAuth(database) ?: return@get; AdminApi.ok(call, if (u.role == "admin") AdminApi.getConversations(database) else AdminApi.getConversationsForUser(database, u.id)) }
        post("/api/conversations") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            AdminApi.ok(call, mapOf("id" to AdminApi.createConversation(database, body["title"]?.jsonPrimitive?.content ?: "新对话", u.id)), "创建成功")
        }
        get("/api/conversations/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@get
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, AdminApi.getConversation(database, id))
        }
        delete("/api/conversations/{id}") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@delete
            if (call.requireAuth(database) == null) return@delete
            AdminApi.deleteConversation(database, id)
            AdminApi.ok(call, null, "已删除")
        }
        // 重命名会话（自定义标题）
        post("/api/conversations/{id}/rename") {
            val id = call.parameters["id"]?.toLongOrNull() ?: return@post
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val title = body["title"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (title.isBlank()) { AdminApi.fail(call, "标题不能为空", 400); return@post }
            AdminApi.renameConversation(database, id, title.take(40))
            database.addOpLog(u.id, u.username, "重命名会话", "会话$id → $title", call.request.local.remoteHost)
            AdminApi.ok(call, null, "标题已更新")
        }
        // ★ v86 编辑历史消息（树形分支：改了某条历史消息后，其后消息删除，重新生成）
        post("/api/conversations/{id}/messages/{mid}/edit") {
            val u = call.requireAuth(database) ?: return@post
            val convId = call.parameters["id"]?.toLongOrNull() ?: return@post
            val mid = call.parameters["mid"]?.toLongOrNull() ?: return@post
            val body = call.receive<JsonObject>()
            val newContent = body["content"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (newContent.isBlank()) { AdminApi.fail(call, "内容不能为空", 400); return@post }
            // 校验消息属于该会话
            val msgs = database.getMessagesByConversation(convId)
            val target = msgs.firstOrNull { it.id == mid } ?: run { AdminApi.fail(call, "消息不存在", 404); return@post }
            if (target.role != "user") { AdminApi.fail(call, "仅用户消息可编辑", 400); return@post }
            // 改内容 + 截断其后（形成新分支）
            database.updateChatMessageContent(mid, newContent)
            database.truncateMessagesAfter(convId, mid)
            database.addOpLog(u.id, u.username, "编辑消息", "会话$convId 消息$mid 已编辑", call.request.local.remoteHost)
            AdminApi.ok(call, null, "已编辑，可继续发送重新生成")
        }
        // ★ v86 上下文压缩（Context Compact：保留最近 N 条，更早折叠成摘要）
        post("/api/conversations/{id}/compact") {
            val u = call.requireAuth(database) ?: return@post
            val convId = call.parameters["id"]?.toLongOrNull() ?: return@post
            val body = call.receive<JsonObject>()
            val keepLast = body["keepLast"]?.jsonPrimitive?.content?.toIntOrNull() ?: 12
            val ok = database.compactContext(convId, keepLast.coerceIn(4, 50))
            if (ok) {
                database.addOpLog(u.id, u.username, "压缩上下文", "会话$convId 保留最近 ${keepLast}条", call.request.local.remoteHost)
                AdminApi.ok(call, null, "上下文已压缩")
            } else {
                AdminApi.ok(call, null, "对话不够长，无需压缩")
            }
        }
        post("/api/chat") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            AdminApi.ok(call, AdminApi.chat(database, body, u), "完成")
        }
        // ★ v1.128b 内置聊天 SSE 流式代理：后台登录鉴权 → 回环转发网关(127.0.0.1:18889) → SSE 字节透传
        // 解决 v1.127 前端用 qt_token 直调 /v1/chat/completions 因网关只认 sk- API Key 而 401 的问题
        // 回环请求(127.0.0.1)命中 isLocalRequest 放行免 key，天然安全
        post("/api/chat/stream") {
            val u = call.requireAuth(database) ?: return@post
            if (u.id <= 0) { AdminApi.fail(call, "未登录", 401); return@post }
            val rawBody = call.receiveText()
            runCatching {
                val gatewayPort = database.getConfig("gateway_port", "18889")
                val upstreamUrl = "http://127.0.0.1:$gatewayPort/v1/chat/completions"
                val client = com.qitong.gateway.network.UpstreamClient.getClient(useProxy = false, stream = true)
                val req = okhttp3.Request.Builder()
                    .url(upstreamUrl)
                    .post(rawBody.toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()))
                    .header("Accept", "text/event-stream")
                    .build()
                val resp = client.newCall(req).execute()
                if (!resp.isSuccessful) {
                    val code = resp.code
                    resp.close()
                    AdminApi.fail(call, "网关转发失败 HTTP $code", 502)
                    return@post
                }
                val source = resp.body?.source()
                if (source == null) { resp.close(); AdminApi.fail(call, "网关无响应", 502); return@post }
                // 流式 SSE 透传
                call.response.headers.append("Content-Type", "text/event-stream; charset=utf-8")
                call.response.headers.append("Cache-Control", "no-cache")
                call.response.headers.append("Connection", "keep-alive")
                try {
                    call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                        val buf = ByteArray(8192)
                        var n: Int
                        source.timeout().timeout(300, java.util.concurrent.TimeUnit.SECONDS)
                        while (true) {
                            n = runCatching { source.read(buf) }.getOrNull() ?: -1
                            if (n < 0) break
                            if (n > 0) { runCatching { writeFully(buf, 0, n); flush() } }
                        }
                    }
                } finally {
                    resp.close()
                }
            }.onFailure { e ->
                AdminApi.fail(call, "流式转发失败: ${e.message}", 500)
            }
        }
        // 上传图片/文件（base64），返回可访问 URL
        post("/api/upload") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val filename = body["filename"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "file" }
            val b64 = body["data"]?.jsonPrimitive?.content.orEmpty()
            val mime = body["mime"]?.jsonPrimitive?.content.orEmpty()
            if (b64.length < 4) { AdminApi.fail(call, "内容为空", 400); return@post }
            val uploadDir = java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong", "uploads")
            uploadDir.mkdirs()
            val safeName = filename.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val out = java.io.File(uploadDir, "${System.currentTimeMillis()}_$safeName")
            runCatching {
                val clean = b64.replace(Regex("^data:.*;base64,"), "")
                val bytes = java.util.Base64.getDecoder().decode(clean)
                out.writeBytes(bytes)
            }.onFailure { AdminApi.fail(call, "上传失败: ${it.message}", 500); return@post }
            AdminApi.ok(call, mapOf("url" to "/uploads/${out.name}", "name" to safeName, "size" to out.length(), "mime" to mime), "上传成功")
        }
        // 静态访问上传的文件
        staticFiles("/uploads", java.io.File(System.getenv("DATA_DIR") ?: "/data/qitong", "uploads"))

        // 状态
        get("/api/status") {
            val viewer = call.authUser(database)   // 当前登录用户（可能为null=本地/未登录）
            val viewerId = viewer?.id ?: 0L
            val isAdmin = viewer?.role == "admin"
            AdminApi.respondJson(call, buildJsonObject {
                put("code", JsonPrimitive(0)); put("msg", JsonPrimitive("ok"))
                put("data", buildJsonObject {
                    put("status", JsonPrimitive("ok"))
                    put("version", JsonPrimitive("1.276"))
                    put("isAdmin", JsonPrimitive(isAdmin))  // ★ v1.166 前端据此隐藏普通用户的启停按钮
                    // running：管理员=全局网关状态；普通用户=自己的API开关(api_enabled)
                    val userRunning = if (isAdmin) GatewayProxy.running
                    else if (viewerId > 0) database.getUserConfig(viewerId, "api_enabled", "true").toBoolean()
                    else GatewayProxy.running
                    put("running", JsonPrimitive(userRunning))
                    put("uptime", JsonPrimitive((System.currentTimeMillis() - GatewayProxy.startTime) / 1000))
                    put("balance", JsonPrimitive(viewer?.balance ?: 0.0))
                    put("role", JsonPrimitive(viewer?.role ?: ""))
                    put("requireApiKey", JsonPrimitive(database.getConfig("require_api_key", "true").toBoolean()))
                    put("autoFailover", JsonPrimitive(database.getConfig("auto_failover", "true").toBoolean()))
                    // 网关地址（★ v1.187 节点域名优先：首页隐藏 IP，默认显示节点域名）
                    put("gatewayPort", JsonPrimitive(database.getConfig("gateway_port", "18889")))
                    put("serverIp", JsonPrimitive(serverIp()))
                    put("localAddr", JsonPrimitive("http://" + serverIp() + ":" + database.getConfig("gateway_port", "18889") + "/v1"))
                    // 当前访问域名（匹配反代域名，如 ai.jili5.cn；无域名则为空）
                    val reqHost = call.request.headers["Host"] ?: ""
                    val domain = reqHost.substringBefore(":").trim().takeIf { it.isNotBlank() && !it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && it != "localhost" } ?: ""
                    put("serverDomain", JsonPrimitive(domain))
                    put("domainAddr", JsonPrimitive(if (domain.isNotBlank()) "https://$domain/v1" else ""))
                    // ★ v1.187 节点域名列表（首页接入实例用：默认节点优先，多个可复制）
                    val nodes = database.getEnabledNodeDomains()
                    put("nodes", JsonArray(nodes.map { n ->
                        buildJsonObject {
                            put("id", JsonPrimitive(n["id"] as? Long ?: 0))
                            put("domain", JsonPrimitive(n["domain"] as? String ?: ""))
                            put("port", JsonPrimitive(n["port"] as? Int ?: 80))
                            put("country", JsonPrimitive(n["country"] as? String ?: ""))
                            put("note", JsonPrimitive(n["note"] as? String ?: ""))
                            put("isDefault", JsonPrimitive((n["isDefault"] as? Boolean) == true))
                        }
                    }))
                    // 默认节点（无时为空）
                    val defaultNode = database.getDefaultNodeDomain()
                    put("defaultNode", JsonPrimitive(defaultNode?.get("domain") as? String ?: ""))
                    // 强制故障池：管理员=全局池；用户=自己的池
                    val forcedPoolStr = if (isAdmin) {
                        database.getConfig("forced_pool_keys", "")
                    } else if (viewerId > 0) {
                        database.getUserConfig(viewerId, "forced_pool_keys", "")
                    } else {
                        database.getConfig("forced_pool_keys", "")
                    }
                    // 活跃模型：用户=自己的（点灯后）；管理员=全局
                    val activeStr = if (isAdmin) {
                        database.getConfig("active_model_key", "").substringAfter("::", "")
                    } else if (viewerId > 0) {
                        val userActive = database.getUserConfig(viewerId, "active_model_key", "")
                        if (userActive.isNotBlank()) userActive.substringAfter("::", userActive)
                        else database.getConfig("active_model_key", "").substringAfter("::", "")
                    } else {
                        database.getConfig("active_model_key", "").substringAfter("::", "")
                    }
                    put("activeModel", JsonPrimitive(activeStr))
                    // 当前真实活跃（含强制池首位）
                    val forcedActive = forcedPoolStr.split(",").filter { it.isNotBlank() }.firstOrNull()
                    put("forcedActive", JsonPrimitive(forcedActive?.substringAfter("::", forcedActive) ?: ""))
                    // 最近一次实际成功命中的模型（自动故障转移后灯跟随它）
                    put("runtimeActive", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedKey.substringAfter("::", "")))
                    put("runtimeActiveKey", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedKey))
                    put("runtimeActiveAt", JsonPrimitive(com.qitong.gateway.http.GatewayProxy.lastServedAt))
                    put("forcedPool", JsonArray(forcedPoolStr.split(",").filter { it.isNotBlank() }.map { JsonPrimitive(it) }))
                    // ★ v1.174 Agent 实时运行状态（沙盒可视化；管理员看全部，普通用户看自己的）
                    put("agentRuns", JsonArray(
                        com.qitong.gateway.http.AgentRunTracker.snapshot(if (isAdmin) 0L else viewerId).map { row ->
                            buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                        }
                    ))
                    // ★ v1.174 Linux 系统状态（安装清单 + 会话数）
                    put("linux", buildJsonObject {
                        put("distros", JsonArray(
                            com.qitong.gateway.http.LinuxSystemManager.allInstallStates().map { row ->
                                buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                            }
                        ))
                        put("sessions", JsonArray(
                            com.qitong.gateway.http.LinuxSystemManager.linuxSessionsJson(if (isAdmin) 0L else viewerId).map { row ->
                                buildJsonObject { row.forEach { (k, v) -> put(k, AdminApi.encodeElementPublic(v)) } }
                            }
                        ))
                    })
                    // ★ v1.172 预测式预热状态（思考阶段已预建连接的目标 + 命中统计；故障转移用连接池，本身无需感知）
                    put("prewarm", buildJsonObject {
                        val pw = com.qitong.gateway.http.PredictivePrewarm.snapshot()
                        put("active", JsonPrimitive(pw["active"] as? Boolean ?: false))
                        put("prewarmedKey", JsonPrimitive(pw["prewarmedKey"] as? String ?: ""))
                        put("prewarmCount", JsonPrimitive(pw["prewarmCount"] as? Int ?: 0))
                        put("prewarmHitCount", JsonPrimitive(pw["prewarmHitCount"] as? Int ?: 0))
                    })
                    // 自动测速：管理员=全局；用户=自己的
                    val autoSpeedStr = if (isAdmin) {
                        database.getConfig("auto_speedtest", "false")
                    } else if (viewerId > 0) {
                        database.getUserConfig(viewerId, "auto_speedtest", "false")
                    } else {
                        "false"
                    }
                    put("autoSpeedTest", JsonPrimitive(autoSpeedStr.toBoolean()))
                    put("speedIntervalMin", JsonPrimitive(
                        if (isAdmin) database.getConfig("speed_interval_min", "240")
                        else if (viewerId > 0) database.getUserConfig(viewerId, "speed_interval_min", "240")
                        else "240"
                    ))
                    // 排行榜数据源：用户只看 公用+自己的模型；管理员看全部（★ v1.174 隐藏的模型跟停用同理彻底过滤）
                    val allModels = database.getModels()
                    val hiddenIds = database.getHiddenModelIds(viewerId)
                    val visibleModels = (if (isAdmin) allModels
                    else if (viewerId > 0) allModels.filter { m -> m.isPublic || m.ownerId == viewerId }
                    else allModels.filter { it.isPublic }).filter { !hiddenIds.contains(it.id) }
                    val enabledModels = visibleModels.filter { it.isEnabled }
                    // 可见模型 key 集合（过滤全局健康缓存）
                    val visibleKeys = visibleModels.map { GatewayScheduler.routeKey(it.providerId, it.modelId) }.toSet()
                    val pipSorted = GatewayScheduler.buildPipelineSortedModels(database).filter { it in visibleKeys }
                    val sortedAll = pipSorted + enabledModels
                        .filter { GatewayScheduler.routeKey(it.providerId, it.modelId) !in pipSorted }
                        .map { GatewayScheduler.routeKey(it.providerId, it.modelId) }
                    put("pipelineSorted", JsonArray(sortedAll.map { JsonPrimitive(it) }))
                    put("healthCache", JsonArray(synchronized(GatewayScheduler.healthCache) {
                        GatewayScheduler.healthCache.entries.filter { (k, _) -> k in sortedAll }.map { (k, v) ->
                            buildJsonObject {
                                put("key", JsonPrimitive(k))
                                put("modelId", JsonPrimitive(v.modelId))
                                put("providerId", JsonPrimitive(v.providerId))
                                put("latencyMs", JsonPrimitive(if (v.isHealthy) v.totalMs else -1))
                                put("ttftMs", JsonPrimitive(v.ttftMs))
                                put("tps", JsonPrimitive(v.tps))
                                put("totalMs", JsonPrimitive(v.totalMs))
                                put("isHealthy", JsonPrimitive(v.isHealthy))
                                put("successCount", JsonPrimitive(v.successCount))
                                put("channelCount", JsonPrimitive(v.channelCount))
                                put("channelMask", JsonPrimitive(v.channelMask))
                                // ★ v1.276 失败原因（首页排行榜失败时显示地域限制/鉴权失败/超时等具体原因）
                                put("failReason", JsonPrimitive(v.failReason))
                            }
                        }
                    }))
                    // ★ v1.166 系统动态持久化：首页⚡系统动态历史记录（最近10条，刷新页面不丢）
                    put("gatewayLogs", JsonArray(database.getGatewayLogs(10).map { log ->
                        buildJsonObject {
                            put("id", JsonPrimitive(log["id"] as? Long ?: 0L))
                            put("type", JsonPrimitive(log["type"] as? String ?: "info"))
                            put("content", JsonPrimitive(log["content"] as? String ?: ""))
                            put("createdAt", JsonPrimitive(log["createdAt"] as? Long ?: 0L))
                        }
                    }))
                })
            }, 200)
        }

        // ★ v1.187 节点域名管理（自定义接入域名：添加/编辑/删除/停用/设为默认/自动获取当前访问域名）
        get("/api/nodes") {
            val u = call.requireAuth(database) ?: return@get
            AdminApi.ok(call, database.getNodeDomains(), "ok")
        }
        post("/api/nodes/add") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receive<JsonObject>()
            val domain = body["domain"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "域名不能为空", 400); return@post }
            val port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80
            val country = body["country"]?.jsonPrimitive?.content ?: ""
            val note = body["note"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.let { it.jsonPrimitive?.content?.toBooleanStrictOrNull() } ?: true
            val id = database.addNodeDomain(domain, port, country, note, enabled)
            if (id <= 0) { AdminApi.fail(call, "添加失败（域名可能已存在或为空）", 400); return@post }
            database.addOpLog(u.id, u.username, "节点域名", "添加节点 $domain", call.request.local.remoteHost)
            database.addGatewayLog("node", "🌐 新增节点域名：$domain")
            AdminApi.ok(call, mapOf("id" to id), "节点域名已添加")
        }
        post("/api/nodes/update") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            val domain = body["domain"]?.jsonPrimitive?.content ?: run { AdminApi.fail(call, "域名不能为空", 400); return@post }
            val port = body["port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80
            val country = body["country"]?.jsonPrimitive?.content ?: ""
            val note = body["note"]?.jsonPrimitive?.content ?: ""
            val enabled = body["enabled"]?.let { it.jsonPrimitive?.content?.toBooleanStrictOrNull() } ?: true
            database.updateNodeDomain(id, domain, port, country, note, enabled)
            database.addOpLog(u.id, u.username, "节点域名", "编辑节点 $domain", call.request.local.remoteHost)
            AdminApi.ok(call, null, "节点域名已更新")
        }
        post("/api/nodes/delete") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            database.deleteNodeDomain(id)
            database.addGatewayLog("node", "🗑 删除节点域名（ID=$id）")
            AdminApi.ok(call, null, "节点域名已删除")
        }
        post("/api/nodes/toggle") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true
            database.setNodeDomainEnabled(id, enabled)
            AdminApi.ok(call, null, if (enabled) "节点已启用" else "节点已停用")
        }
        post("/api/nodes/default") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            val body = call.receive<JsonObject>()
            val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: run { AdminApi.fail(call, "ID无效", 400); return@post }
            database.setNodeDomainDefault(id)
            AdminApi.ok(call, null, "已设为默认节点")
        }
        post("/api/nodes/auto-detect") {
            val u = call.requireAuth(database) ?: return@post
            if (u.role != "admin") { AdminApi.fail(call, "仅管理员可管理节点域名", 403); return@post }
            // 自动获取当前访问域名并加入节点（首次安装引导用）
            val reqHost = call.request.headers["Host"] ?: ""
            val autoDomain = reqHost.substringBefore(":").trim()
                .takeIf { it.isNotBlank() && !it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) && it != "localhost" }
            if (autoDomain == null) { AdminApi.fail(call, "当前访问不是域名（IP/本地访问无法自动获取），请手动填写", 400); return@post }
            val id = database.addNodeDomain(autoDomain, 80, "", "自动获取", true)
            if (id <= 0) { AdminApi.fail(call, "该域名已存在", 400); return@post }
            database.addOpLog(u.id, u.username, "节点域名", "自动获取域名 $autoDomain", call.request.local.remoteHost)
            database.addGatewayLog("node", "🌐 自动获取节点域名：$autoDomain")
            AdminApi.ok(call, mapOf("id" to id, "domain" to autoDomain), "已自动获取域名并添加")
        }

        // 网关启停控制：★ v1.166 仅管理员可操作全局开关；普通用户无权限（403），用户级 API 开关走独立接口
        post("/api/gateway/toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val action = body["action"]?.jsonPrimitive?.content ?: "toggle"
            if (u.role != "admin") {
                AdminApi.fail(call, "仅管理员可控制网关启停", 403); return@post
            }
            val newState = GatewayProxy.toggleGateway(action, database)
            AdminApi.ok(call, mapOf("running" to newState), if (newState) "网关已启动" else "网关已停止")
        }
        // ★ v1.166 用户级 API 开关（普通用户只控制自己密钥的转发，不碰全局网关）
        post("/api/gateway/user-toggle") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val action = body["action"]?.jsonPrimitive?.content ?: "toggle"
            val newState = database.getUserConfig(u.id, "api_enabled", "true") == "false"
            database.setUserConfig(u.id, "api_enabled", newState.toString())
            AdminApi.ok(call, mapOf("running" to newState), if (newState) "API 已启用" else "API 已暂停")
        }

        // 设置活跃模型（qtai-sj 解析目标）
        post("/api/gateway/active-model") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val key = body["modelKey"]?.jsonPrimitive?.content ?: ""
            if (key.isNotBlank()) {
                database.setConfig("active_model_key", key)
                database.addOpLog(u.id, u.username, "切换模型", "设置活跃模型: ${key.substringAfter("::", key)}", call.request.local.remoteHost)
            }
            AdminApi.ok(call, null, "已设置活跃模型")
        }

        // 强制故障池 + 点灯强制切换：管理员=全局池；用户=自己的池（按key属主隔离）
        post("/api/gateway/forced-pool") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val action = body["action"]?.jsonPrimitive?.content ?: "add"
            val modelKey = body["modelKey"]?.jsonPrimitive?.content ?: ""
            val isAdmin = u.role == "admin"
            // 非管理员走用户级隔离（用户自己的池 + 活跃模型互不串）
            if (!isAdmin) {
                val proxy = GatewayProxy(database)
                when (action) {
                    "add" -> {
                        proxy.userForceModel(u.id, modelKey) // 点灯=强制切到该模型（置首位+活跃）
                        val pool = database.getUserConfig(u.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }
                        AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to modelKey.substringAfter("::", modelKey)), "已强制切换到 $modelKey")
                    }
                    "remove" -> {
                        proxy.userUnforceModel(u.id, modelKey)
                        val pool = database.getUserConfig(u.id, "forced_pool_keys", "").split(",").filter { it.isNotBlank() }
                        AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to database.getUserConfig(u.id, "active_model_key", "").substringAfter("::", "")), "已移出强制池")
                    }
                    "move" -> {
                        val dir = body["dir"]?.jsonPrimitive?.content ?: "down"
                        val pool = proxy.moveForcedModel(u.id, modelKey, dir) // 调池内顺序（up=往前/down=往后，序号=切换优先）
                        AdminApi.ok(call, mapOf("forcedPool" to pool, "activeModel" to database.getUserConfig(u.id, "active_model_key", "").substringAfter("::", "")), "顺序已调整")
                    }
                    "clear" -> {
                        database.setUserConfig(u.id, "forced_pool_keys", "")
                        database.setUserConfig(u.id, "active_model_key", "")
                        AdminApi.ok(call, mapOf("forcedPool" to emptyList<String>(), "activeModel" to ""), "已清空，恢复自动选择")
                    }
                    else -> AdminApi.fail(call, "未知操作", 400)
                }
                return@post
            }
            // 管理员：全局池（不改用户级）
            val key = "forced_pool_keys"
            val current = database.getConfig(key, "").split(",").filter { it.isNotBlank() }.toMutableList()
            when (action) {
                "add" -> {
                    // 点灯=强制切换：无论是否已在池中，都移到首位（对齐原APP点灯语义）
                    if (modelKey.isNotBlank()) {
                        current.remove(modelKey)
                        current.add(0, modelKey)
                        database.setConfig("active_model_key", modelKey)
                    }
                }
                "remove" -> current.remove(modelKey)
                "move" -> {
                    // ★ v1.166 调池内顺序（序号=切换优先）：up=往前移一位 / down=往后移一位
                    val dir = body["dir"]?.jsonPrimitive?.content ?: "down"
                    val idx = current.indexOf(modelKey)
                    val target = if (dir == "up") idx - 1 else idx + 1
                    if (idx >= 0 && target >= 0 && target < current.size) {
                        val item = current.removeAt(idx)
                        current.add(target, item)
                    }
                }
                "clear" -> current.clear()
            }
            database.setConfig(key, current.joinToString(","))
            AdminApi.ok(call, mapOf("forcedPool" to current, "activeModel" to database.getConfig("active_model_key", "").substringAfter("::", "")), "已更新强制故障池")
        }

        // 自动测速开关 + 间隔：管理员=全局；用户=自己的
        post("/api/gateway/auto-speedtest") {
            val u = call.requireAuth(database) ?: return@post
            val body = call.receive<JsonObject>()
            val enabled = body["enabled"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            val interval = body["intervalMin"]?.jsonPrimitive?.content?.toIntOrNull() ?: 240
            val isAdmin = u.role == "admin"
            if (isAdmin) {
                database.setConfig("auto_speedtest", enabled.toString())
                database.setConfig("speed_interval_min", interval.toString())
                GatewayProxy.setAutoSpeedTest(enabled, interval, database)
                AdminApi.ok(call, null, if (enabled) "全局自动测速已开启（每 ${interval} 分钟）" else "全局自动测速已停止")
            } else {
                database.setUserConfig(u.id, "auto_speedtest", enabled.toString())
                database.setUserConfig(u.id, "speed_interval_min", interval.toString())
                AdminApi.ok(call, null, if (enabled) "我的自动测速已开启（每 ${interval} 分钟）" else "我的自动测速已停止")
            }
        }
    }
}

fun io.ktor.server.application.ApplicationCall.remoteIp(): String {
    return request.headers["X-Forwarded-For"]?.substringBefore(",")?.trim()
        ?: request.headers["X-Real-IP"]
        ?: request.local.remoteHost
        ?: ""
}

/** 获取服务器公网/本机IP（用于首页展示 IP:端口） */
fun serverIp(): String {
    // 1. 尝试环境变量（部署时注入）
    System.getenv("SERVER_IP")?.let { if (it.isNotBlank()) return it }
    // 2. 尝试从网络接口获取本机IP
    try {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val intf = interfaces.nextElement()
            val addrs = intf.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    val ip = addr.hostAddress ?: continue
                    if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                }
            }
        }
    } catch (_: Exception) {}
    // 3. 兜底
    return "127.0.0.1"
}

fun cors(call: io.ktor.server.application.ApplicationCall) {
    call.response.headers.append("Access-Control-Allow-Origin", "*")
    call.response.headers.append("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
    call.response.headers.append("Access-Control-Allow-Headers", "Content-Type, Authorization, x-api-key, anthropic-version, x-goog-api-key")
}

fun openAIErrorRaw(status: Int, message: String, type: String = "invalid_request_error", code: Int? = null): String {
    return buildJsonObject {
        put("error", buildJsonObject {
            put("message", JsonPrimitive(message))
            put("type", JsonPrimitive(type))
            put("param", JsonNull)
            put("code", if (code != null) JsonPrimitive(code) else JsonNull)
        })
    }.toString()
}