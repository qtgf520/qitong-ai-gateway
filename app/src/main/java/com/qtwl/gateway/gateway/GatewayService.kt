package com.qtwl.gateway.gateway

import com.qtwl.gateway.gateway.GatewayScheduler
import com.qtwl.gateway.gateway.RoutingRuleManager

import com.qtwl.gateway.data.db.AppDatabase
import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.ModelRouteKey
import com.qtwl.gateway.data.model.findByRouteKey
import com.qtwl.gateway.data.model.orderedByRouteKeys
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.data.model.Provider
import com.qtwl.gateway.data.model.TokenUsage
import com.qtwl.gateway.network.UpstreamClient
import com.qtwl.gateway.service.GatewayForegroundService
import com.qtwl.gateway.service.KeyManager
import com.qtwl.gateway.service.ApiKeyEntry
import com.qtwl.gateway.service.LiveSession
import com.qtwl.gateway.service.ThinkingConfigManager
import com.qtwl.gateway.service.GroupChatManager
import com.qtwl.gateway.ui.viewmodel.BrainMemoryManager
import com.qtwl.gateway.ui.viewmodel.ModelCapabilityManager
import io.ktor.server.websocket.*
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.close
import io.ktor.server.application.install
import com.qtwl.gateway.utils.ToolAction
import com.qtwl.gateway.utils.ToolExecutor
import com.qtwl.gateway.utils.SkillRegistry
import com.qtwl.gateway.utils.MessageMark
import com.qtwl.gateway.utils.ModelMaxOutputProber
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receive
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.writeFully
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import com.qtwl.gateway.GatewayApplication
import com.qtwl.gateway.data.db.AutoBackupWorker
import java.util.concurrent.ConcurrentHashMap

/**
 * 本地 AI 网关服务（Ktor Server）
 * 运行在手机本地，转发 AI 请求到上游服务商
 * v2.0 — 通用代理模式：支持任意 POST/GET 路径（图片/视频/音频/聊天），流式管道直通
 * v2.1 — 极限吞吐：超长超时 + 大缓冲区 + 无限制body大小
 */
class GatewayService(private val database: AppDatabase) {

    private var server: EmbeddedServer<*, *>? = null
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    /**
     * 启动网关服务器
     * @param port 监听端口，默认 8889
     */
    fun start(port: Int = 8889) {
        if (server != null) return

        // ★★★ 端口占用提前检测：启动前确认端口可用，避免 BindException 崩溃 ★★★
        if (!isPortAvailable(port)) {
            GatewayForegroundService.addDebugLog(" 端口 $port 已被占用，尝试备选端口...")
            // 检测到端口占用：尝试备选端口（8889+1 起，最多试20个）
            var altPort = port + 1
            var found = -1
            var attempts = 0
            while (attempts < 20) {
                if (isPortAvailable(altPort)) { found = altPort; break }
                altPort++
                attempts++
            }
            if (found > 0) {
                // ★★ 自动切换备选端口并持久化，避免下次再冲突 ★★
                GatewayForegroundService.addDebugLog(" 端口 $port 被占用，已自动切换到备选端口 $found")
                GatewayForegroundService.saveGatewayPort(found)
                startWithPort(found)
            } else {
                GatewayForegroundService.addDebugLog(" 端口 $port 及其备选端口均被占用，请在数据管理页修改网关端口后重试")
                GatewayForegroundService.addDebugLog(" 端口占用：$port 正被其他进程使用，网关未启动")
                return
            }
            return
        }

        startWithPort(port)
    }

    /**
     * 检测指定端口是否可用（未被占用）
     */
    private fun isPortAvailable(port: Int): Boolean {
        return try {
            java.net.ServerSocket().use { ss ->
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(port))
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 使用指定端口实际启动网关服务
     */
    private fun startWithPort(port: Int) {
        // ★★ 记录当前网关实例（预测预热/远程调用用）★★
        GatewayForegroundService.currentGatewayService = this
        // ★★ 启动会话清理协程（闲置超时自动断开）★★
        startSessionCleanup()

        // ★★ 服务启动后自动测速 + 定时备份调度 ★★
        sessionCleanupScope.launch {
            delay(2000) // 等2秒，让服务完全启动
            // 任务1：自动启动测速（如果启用了自动故障转移）
            try {
                if (GatewayForegroundService.getAutoFailover()) {
                    GatewayForegroundService.addDebugLog(" 自动启动流水线测速...")
                    GatewayScheduler.refreshHealthCache(database)
                    GatewayForegroundService.addDebugLog(" 自动测速完成")
                }
            } catch (e: Exception) {
                GatewayForegroundService.addDebugLog(" 自动测速失败: ${e.message}")
            }
            // 任务2：检查并调度定时备份
            try {
                val context = GatewayApplication.getInstance()
                if (GatewayForegroundService.getGatewayConfig("auto_backup_enabled", "false").toBoolean()) {
                    val hour = GatewayForegroundService.getGatewayConfig("auto_backup_hour", "3").toIntOrNull() ?: 3
                    val minute = GatewayForegroundService.getGatewayConfig("auto_backup_minute", "0").toIntOrNull() ?: 0
                    AutoBackupWorker.schedule(context, hour, minute)
                    GatewayForegroundService.addDebugLog(" 定时备份已调度: 每日 $hour:${minute.toString().padStart(2, '0')}")
                }
            } catch (e: Exception) {
                GatewayForegroundService.addDebugLog(" 定时备份调度失败: ${e.message}")
            }
        }

        // ★ 显式绑 0.0.0.0：原来只写 port，某些情况下只监听回环，
        //   手机上别的 App（或同一 Wi-Fi 下的电脑）就连不进来了。
        val embedded = embeddedServer(CIO, host = "0.0.0.0", port = port) {
            // ★★ 安装 WebSocket 支持 ★★★
            install(io.ktor.server.websocket.WebSockets)
            routing {
                // ★★★ CORS 预检请求处理 ★★★
                options("/{path...}") {
                    call.response.headers.append("Access-Control-Allow-Origin", "*")
                    call.response.headers.append("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
                    call.response.headers.append("Access-Control-Allow-Headers", "Content-Type, Authorization, x-api-key, anthropic-version, x-goog-api-key")
                    call.response.headers.append("Access-Control-Max-Age", "86400")
                    call.respondText("", ContentType.Application.Json, HttpStatusCode.OK)
                }

                // ★★★ 搜索接口（SearXNG 集成）★★★
                get("/v1/search") {
                    corsResponse(call)
                    try {
                        val query = call.request.queryParameters["q"] ?: ""
                        val maxResults = call.request.queryParameters["max"]?.toIntOrNull() ?: 8
                        if (query.isBlank()) {
                            call.respondText(openAIError(HttpStatusCode.BadRequest, "Query parameter 'q' is required", "invalid_request_error").second, ContentType.Application.Json, HttpStatusCode.BadRequest)
                            return@get
                        }
                        val searxngUrl = GatewayForegroundService.getGatewayConfig("searxng_url", "")
                        if (searxngUrl.isBlank()) {
                            call.respondText(openAIError(HttpStatusCode.BadRequest, "SearXNG not configured. Set URL in settings.", "invalid_request_error").second, ContentType.Application.Json, HttpStatusCode.BadRequest)
                            return@get
                        }
                        val client = com.qtwl.gateway.search.SearxngClient(searxngUrl)
                        val results = client.search(query, maxResults = maxResults)
                        val response = buildJsonObject {
                            put("object", JsonPrimitive("list"))
                            put("data", JsonArray(results.map { r ->
                                buildJsonObject {
                                    put("title", JsonPrimitive(r.title))
                                    put("url", JsonPrimitive(r.url))
                                    put("snippet", JsonPrimitive(r.snippet))
                                    put("engine", JsonPrimitive(r.engine))
                                    put("score", JsonPrimitive(r.score))
                                }
                            }))
                        }
                        call.respondText(response.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                    } catch (e: Exception) {
                        call.respondText(openAIError(HttpStatusCode.InternalServerError, "Search failed: ${e.message}", "server_error").second, ContentType.Application.Json, HttpStatusCode.InternalServerError)
                    }
                }

                // 健康检查（不需要验证）
                get("/health") {
                    val running = GatewayForegroundService.isServiceRunning
                    val port = GatewayForegroundService.getGatewayPort()
                    val failover = GatewayForegroundService.getAutoFailover()
                    val healthJson = buildJsonObject {
                        put("status", JsonPrimitive("ok"))
                        put("service", JsonPrimitive("qitong-ai-gateway"))
                        // ★ v3.18.38 修复：原为硬编码 "3.7.4"，与真实 APP 版本严重不符，外部客户端读 /health 会误判
                        put("version", JsonPrimitive(appVersionName))
                        put("running", JsonPrimitive(running))
                        put("port", JsonPrimitive(port))
                        put("failover", JsonPrimitive(failover))
                        put("models_count", JsonPrimitive(database.aiModelDao().getEnabledModelsList().size))
                        put("uptime_seconds", JsonPrimitive((System.currentTimeMillis() - startTime) / 1000))
                        put("log_entries", JsonPrimitive(synchronized(accessLog) { accessLog.size }))
                        put("require_api_key", JsonPrimitive(GatewayForegroundService.getRequireApiKey()))
                    }
                    call.respondText(healthJson.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                }

                // 获取模型列表 (OpenAI Compatible)
                get("/v1/models") {
                    corsResponse(call)
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@get
                    }
                    try {
                        val models = database.aiModelDao().getEnabledModelsList()
                        // ★★ v3.18.40 对齐 Docker v1.318.9 第⑤点：对外 id 规则 ★★
                        //   · 有 customAlias → 直接用别名（不加前缀），用户可以填 "我的GPT" 当模型名
                        //   · 无别名 → "p<providerId>-<modelId>"，避免不同服务商同名模型（如 gpt-4o-mini）互相覆盖
                        //   · 同时保留 model_id / raw_model_id，兼容旧客户端
                        //   · 修掉「带 customAlias 的模型重复输出两条」的老问题（之前 id 和 alias 各发一条）
                        val seenIds = LinkedHashSet<String>()
                        val modelList = ArrayList<kotlinx.serialization.json.JsonObject>(models.size)
                        for (model in models) {
                            val alias = model.customAlias.trim()
                            val publicId = if (alias.isNotBlank()) alias else "p${model.providerId}-${model.modelId}"
                            if (!seenIds.add(publicId)) continue
                            val displayName = alias.ifBlank { model.displayName }
                            modelList += buildJsonObject {
                                put("id", JsonPrimitive(publicId))
                                put("object", JsonPrimitive("model"))
                                put("owned_by", JsonPrimitive("custom"))
                                put("model_id", JsonPrimitive(publicId))
                                put("raw_model_id", JsonPrimitive(model.modelId))
                                put("provider_id", JsonPrimitive(model.providerId))
                                put("display_name", JsonPrimitive(displayName))
                                put("custom_alias", JsonPrimitive(alias))
                            }
                        }
                        // ★★ 加入 qtai-sj 虚拟模型（第三方APP也能选）★★
                        val finalList = modelList + buildJsonObject {
                            put("id", JsonPrimitive("qtai-sj"))
                            put("object", JsonPrimitive("model"))
                            put("owned_by", JsonPrimitive("qitong"))
                            put("model_id", JsonPrimitive("qtai-sj"))
                            put("display_name", JsonPrimitive("自动化切换"))
                            put("custom_alias", JsonPrimitive(""))
                        }
                        val response = buildJsonObject {
                            put("object", JsonPrimitive("list"))
                            put("data", JsonArray(finalList))
                        }
                        call.respondText(
                            contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                            text = response.toString()
                        )
                    } catch (e: Exception) {
                        val (status, body) = openAIError(HttpStatusCode.InternalServerError, "Failed to fetch models: ${e.message}", "server_error")
                        call.respondText(contentType = ContentType.Application.Json, status = status, text = body)
                    }
                }

                // ★★★ GET /v1/chat/completions 返回标准错误（浏览器测试用）★★★
                get("/v1/chat/completions") {
                    corsResponse(call)
                    val (s, b) = openAIError(HttpStatusCode.BadRequest, "This endpoint requires a POST request. Use POST with a JSON body containing 'model' and 'messages'.", "invalid_request_error", 400)
                    call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                }

                // ★★★ 兼容不带 /v1 前缀的路径 ★★★
                post("/chat/completions") {
                    corsResponse(call)
                    // ★ 安全修复 v3.18.23-p1：补上鉴权（旧代码此端点漏验证，
                    //   开启密钥验证后局域网设备可去掉 /v1 前缀绕过）
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@post
                    }
                    proxyRequest(call, database)
                }

                // ★★★ 新增接口：文本补全（OpenAI Completions 格式）★★★
                post("/v1/completions") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@post
                    }
                    try {
                        val startMs = System.currentTimeMillis()
                        val rawBytes = call.receive<ByteArray>()
                        GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong())
                        GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body = proxyJson.parseToJsonElement(String(rawBytes, Charsets.UTF_8)).jsonObject
                        var modelId = body["model"]?.jsonPrimitive?.content ?: throw Exception("model is required")
                        // ★★ qtai-sj 支持：自动解析为当前活跃的真实模型 ★★
                        val realModelId = if (modelId == "qtai-sj") {
                            val active = GatewayForegroundService.activeNodeName
                            if (active.isNotBlank()) active else modelId
                        } else modelId
                        modelId = realModelId
                        val prompt = body["prompt"] ?: throw Exception("prompt is required")
                        // ★ Bug 修复 v3.18.23-p1：此端点不支持 SSE 透传，旧代码把 stream=true 原样传给上游，
                        //   再把 SSE 文本当 JSON 解析 → 客户端静默收到空内容。现强制上游非流式，
                        //   由网关把完整结果包装成 SSE 返回给要求流式的客户端。
                        val clientWantsStream = body["stream"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                        val stream = false
                        val promptText = try { prompt.jsonPrimitive.content } catch (_: Exception) { prompt.jsonArray.joinToString("\n") { it.jsonPrimitive.content } }
                        // 转换为 chat 格式后转发
                        val chatBody = buildJsonObject {
                            put("model", JsonPrimitive(modelId))
                            put("messages", JsonArray(listOf(buildJsonObject {
                                put("role", JsonPrimitive("user"))
                                put("content", JsonPrimitive(promptText))
                            })))
                            put("stream", JsonPrimitive(stream))
                            body["max_tokens"]?.let { put("max_tokens", it) }
                            body["temperature"]?.let { put("temperature", it) }
                            body["top_p"]?.let { put("top_p", it) }
                            body["stop"]?.let { put("stop", it) }
                            body["suffix"]?.let { put("suffix", it) }
                            body["n"]?.let { put("n", it) }
                        }
                        // 获取模型对应的服务商，转发
                        val models = database.aiModelDao().getEnabledModelsList()
                        val targetModel = findModelByRequestedId(models, modelId) ?: models.firstOrNull()
                        if (targetModel == null) { call.respondText(openAIError(HttpStatusCode.NotFound, "Model $modelId not found").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val provider = database.providerDao().getProviderById(targetModel.providerId)
                        if (provider == null || !provider.isEnabled) { call.respondText(openAIError(HttpStatusCode.NotFound, "Provider for $modelId not available").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
                        // ★ v3.18.40：先把 model 还原成上游真实 id（别名/p编号反查），
                        //   再按服务商能力处理 system role，最后才做参数清洗。
                        val resolvedForUpstream = resolveModelId(models, modelId)
                        val bodyWithRealModel = if (resolvedForUpstream != null && resolvedForUpstream.first != modelId) {
                            val m = chatBody.toMutableMap().apply { put("model", JsonPrimitive(resolvedForUpstream.first)) }
                            JsonObject(m).toString()
                        } else chatBody.toString()
                        val upstreamBody = sanitizeRequestBody(
                            applySystemRolePolicy(bodyWithRealModel, provider.supportsSystemRole)
                        )
                        val client = UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req = okhttp3.Request.Builder().url("$upstreamUrl" + (provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"))
                            .post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT))
                            .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                            .build()
                        val resp = withContext(Dispatchers.IO) { client.newCall(req).execute() }
                        val respBody = resp.body?.string() ?: "{}"
                        resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong())
                        GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        // 将 chat 响应转回 completions 格式
                        val chatResp = try { proxyJson.parseToJsonElement(respBody).jsonObject } catch (_: Exception) { null }
                        val text = try { chatResp?.get("choices")?.jsonArray?.get(0)?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content ?: "" } catch (_: Exception) { "" }
                        val finishReason = try { chatResp?.get("choices")?.jsonArray?.get(0)?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content ?: "stop" } catch (_: Exception) { "stop" }
                        val completionsResp = buildJsonObject {
                            put("id", JsonPrimitive("cmpl-${UUID.randomUUID().toString().take(8)}"))
                            put("object", JsonPrimitive("text_completion"))
                            put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                            put("model", JsonPrimitive(modelId))
                            put("choices", JsonArray(listOf(buildJsonObject {
                                put("text", JsonPrimitive(text))
                                put("index", JsonPrimitive(0))
                                put("finish_reason", JsonPrimitive(finishReason))
                            })))
                            chatResp?.get("usage")?.let { put("usage", it) }
                        }
                        if (clientWantsStream) {
                            // ★ v3.18.23-p1：客户端要求流式时，包装成 OpenAI completions 兼容 SSE
                            val chunkId = completionsResp["id"]?.jsonPrimitive?.content ?: "cmpl-${UUID.randomUUID().toString().take(8)}"
                            val chunkCreated = completionsResp["created"] ?: JsonPrimitive(System.currentTimeMillis() / 1000)
                            val firstChunk = buildJsonObject {
                                put("id", JsonPrimitive(chunkId))
                                put("object", JsonPrimitive("text_completion.chunk"))
                                put("created", chunkCreated)
                                put("model", JsonPrimitive(modelId))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("text", JsonPrimitive(text))
                                    put("index", JsonPrimitive(0))
                                    put("finish_reason", JsonNull)
                                })))
                            }
                            val stopChunk = buildJsonObject {
                                put("id", JsonPrimitive(chunkId))
                                put("object", JsonPrimitive("text_completion.chunk"))
                                put("created", chunkCreated)
                                put("model", JsonPrimitive(modelId))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("text", JsonPrimitive(""))
                                    put("index", JsonPrimitive(0))
                                    put("finish_reason", JsonPrimitive(finishReason))
                                })))
                            }
                            val sse = buildString {
                                append("data: ").append(firstChunk.toString()).append("\n\n")
                                append("data: ").append(stopChunk.toString()).append("\n\n")
                                append("data: [DONE]\n\n")
                            }
                            call.respondText(sse, ContentType.Text.EventStream.withCharset(Charsets.UTF_8))
                        } else {
                            call.respondText(completionsResp.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                        }
                        logAccess(call, modelId, 200, System.currentTimeMillis() - startMs)
                    } catch (e: Exception) {
                        val (s, b) = openAIError(HttpStatusCode.InternalServerError, e.message ?: "Completions failed", "server_error")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                    }
                }

                // ★★★ 新增接口：Claude 消息格式（POST /v1/messages）★★★
                post("/v1/messages") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@post
                    }
                    try {
                        val rawBytes = call.receive<ByteArray>()
                        GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong())
                        GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body = proxyJson.parseToJsonElement(String(rawBytes, Charsets.UTF_8)).jsonObject
                        var modelId = body["model"]?.jsonPrimitive?.content ?: throw Exception("model is required")
                        // ★★ qtai-sj 支持：自动解析为当前活跃的真实模型 ★★
                        if (modelId == "qtai-sj") {
                            val active = GatewayForegroundService.activeNodeName
                            if (active.isNotBlank()) modelId = active
                        }
                        val claudeMsgs = body["messages"]?.jsonArray ?: throw Exception("messages is required")
                        val startMs = System.currentTimeMillis()
                        // ★ Bug 修复 v3.18.23-p1：本端点不支持 SSE 透传，强制上游非流式，由网关包装 Claude SSE
                        val clientWantsStream = body["stream"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                        val stream = false
                        val maxTokens = body["max_tokens"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1024
                        // ★ Bug 修复 v3.18.23-p1：system 可以是 string 也可以是 content block 数组（Claude Code 发数组），
                        //   旧代码 jsonPrimitive 直接抛异常 → 500
                        val systemText = when (val sys = body["system"]) {
                            null -> ""
                            is kotlinx.serialization.json.JsonNull -> ""
                            is kotlinx.serialization.json.JsonPrimitive -> sys.content
                            is kotlinx.serialization.json.JsonArray -> sys.mapNotNull { pp ->
                                try { (pp as? kotlinx.serialization.json.JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull } catch (_: Exception) { null }
                            }.joinToString("\n")
                            else -> ""
                        }
                        // 转换 Claude 消息为 OpenAI 格式（★ 修复：支持 tool_use / tool_result / image 占位）
                        val openaiMsgs = mutableListOf<JsonObject>()
                        if (systemText.isNotBlank()) {
                            openaiMsgs.add(buildJsonObject { put("role", JsonPrimitive("system")); put("content", JsonPrimitive(systemText)) })
                        }
                        for (msg in claudeMsgs) {
                            val obj = try { msg.jsonObject } catch (_: Exception) { continue }
                            val role = obj["role"]?.jsonPrimitive?.content ?: "user"
                            val content = obj["content"] ?: continue
                            if (content is kotlinx.serialization.json.JsonPrimitive) {
                                openaiMsgs.add(buildJsonObject {
                                    put("role", JsonPrimitive(if (role == "assistant") "assistant" else "user"))
                                    put("content", JsonPrimitive(content.content))
                                })
                                continue
                            }
                            val blocks = try { content.jsonArray } catch (_: Exception) { continue }
                            val textParts = mutableListOf<String>()
                            val pendingCalls = mutableListOf<Triple<String, String, String>>() // (id, name, argumentsJson)
                            val toolResults = mutableListOf<Pair<String, String>>() // (tool_use_id, text)
                            for (part in blocks) {
                                val pblk = try { part.jsonObject } catch (_: Exception) { continue }
                                when (pblk["type"]?.jsonPrimitive?.contentOrNull) {
                                    "text" -> textParts.add(pblk["text"]?.jsonPrimitive?.contentOrNull ?: "")
                                    "image" -> textParts.add("[image omitted]")
                                    "tool_use" -> {
                                        val inputObj = pblk["input"] as? kotlinx.serialization.json.JsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
                                        pendingCalls.add(Triple(
                                            pblk["id"]?.jsonPrimitive?.contentOrNull ?: "",
                                            pblk["name"]?.jsonPrimitive?.contentOrNull ?: "",
                                            inputObj.toString()
                                        ))
                                    }
                                    "tool_result" -> {
                                        val tid = pblk["tool_use_id"]?.jsonPrimitive?.contentOrNull ?: ""
                                        val tcontent = pblk["content"]
                                        val ttext = when (tcontent) {
                                            null -> ""
                                            is kotlinx.serialization.json.JsonPrimitive -> tcontent.content
                                            is kotlinx.serialization.json.JsonArray -> tcontent.mapNotNull { q ->
                                                try { (q as? kotlinx.serialization.json.JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull } catch (_: Exception) { null }
                                            }.joinToString("\n")
                                            else -> ""
                                        }
                                        toolResults.add(tid to ttext)
                                    }
                                }
                            }
                            if (role == "assistant") {
                                if (pendingCalls.isNotEmpty()) {
                                    openaiMsgs.add(buildJsonObject {
                                        put("role", JsonPrimitive("assistant"))
                                        if (textParts.isNotEmpty()) put("content", JsonPrimitive(textParts.joinToString("\n"))) else put("content", JsonNull)
                                        put("tool_calls", JsonArray(pendingCalls.map { tcall ->
                                            buildJsonObject {
                                                put("id", JsonPrimitive(tcall.first))
                                                put("type", JsonPrimitive("function"))
                                                put("function", buildJsonObject {
                                                    put("name", JsonPrimitive(tcall.second))
                                                    put("arguments", JsonPrimitive(tcall.third))
                                                })
                                            }
                                        }))
                                    })
                                } else if (textParts.isNotEmpty()) {
                                    openaiMsgs.add(buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(textParts.joinToString("\n"))) })
                                }
                            } else {
                                for (tres in toolResults) {
                                    openaiMsgs.add(buildJsonObject {
                                        put("role", JsonPrimitive("tool"))
                                        put("tool_call_id", JsonPrimitive(tres.first))
                                        put("content", JsonPrimitive(tres.second))
                                    })
                                }
                                val pureText = textParts.filter { it.isNotBlank() }.joinToString("\n")
                                if (pureText.isNotBlank()) {
                                    openaiMsgs.add(buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive(pureText)) })
                                }
                            }
                        }
                        // tools：Claude {name, description, input_schema} → OpenAI {type:"function", function:{...}}
                        val openaiTools = (body["tools"] as? kotlinx.serialization.json.JsonArray)?.map { t ->
                            val tobj = t as? kotlinx.serialization.json.JsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
                            buildJsonObject {
                                put("type", JsonPrimitive("function"))
                                put("function", buildJsonObject {
                                    put("name", JsonPrimitive(tobj["name"]?.jsonPrimitive?.contentOrNull ?: ""))
                                    tobj["description"]?.let { put("description", it) }
                                    tobj["input_schema"]?.let { put("parameters", it) }
                                })
                            }
                        }
                        val openaiToolChoice: kotlinx.serialization.json.JsonElement? = when (val chc = body["tool_choice"]) {
                            is kotlinx.serialization.json.JsonObject -> when (chc["type"]?.jsonPrimitive?.contentOrNull) {
                                "any" -> JsonPrimitive("required")
                                "auto" -> JsonPrimitive("auto")
                                "tool" -> chc["name"]?.jsonPrimitive?.contentOrNull?.let { nm ->
                                    buildJsonObject { put("type", JsonPrimitive("function")); put("function", buildJsonObject { put("name", JsonPrimitive(nm)) }) }
                                }
                                else -> null
                            }
                            else -> null
                        }
                        // 构造 OpenAI chat 请求（stream 恒为 false，见上）
                        val chatBody = buildJsonObject {
                            put("model", JsonPrimitive(modelId))
                            put("messages", JsonArray(openaiMsgs))
                            put("max_tokens", JsonPrimitive(maxTokens))
                            put("stream", JsonPrimitive(false))
                            body["temperature"]?.let { put("temperature", it) }
                            body["top_p"]?.let { put("top_p", it) }
                            body["stop_sequences"]?.let { put("stop", it) }
                            if (!openaiTools.isNullOrEmpty()) put("tools", JsonArray(openaiTools))
                            openaiToolChoice?.let { put("tool_choice", it) }
                        }
                        // 查找模型并转发
                        val models = database.aiModelDao().getEnabledModelsList()
                        val targetModel = findModelByRequestedId(models, modelId) ?: models.firstOrNull()
                        if (targetModel == null) { call.respondText(openAIError(HttpStatusCode.NotFound, "Model $modelId not found").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val provider = database.providerDao().getProviderById(targetModel.providerId)
                        if (provider == null || !provider.isEnabled) { call.respondText(openAIError(HttpStatusCode.NotFound, "Provider for $modelId not available").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
                        // ★ v3.18.40：先把 model 还原成上游真实 id（别名/p编号反查），
                        //   再按服务商能力处理 system role，最后才做参数清洗。
                        val resolvedForUpstream = resolveModelId(models, modelId)
                        val bodyWithRealModel = if (resolvedForUpstream != null && resolvedForUpstream.first != modelId) {
                            val m = chatBody.toMutableMap().apply { put("model", JsonPrimitive(resolvedForUpstream.first)) }
                            JsonObject(m).toString()
                        } else chatBody.toString()
                        val upstreamBody = sanitizeRequestBody(
                            applySystemRolePolicy(bodyWithRealModel, provider.supportsSystemRole)
                        )
                        val client = UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req = okhttp3.Request.Builder().url("$upstreamUrl" + (provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"))
                            .post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT))
                            .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                            .build()
                        val resp = withContext(Dispatchers.IO) { client.newCall(req).execute() }
                        val respBody = resp.body?.string() ?: "{}"
                        resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong())
                        GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        // 将 OpenAI chat 响应转换为 Claude 格式
                        // ★ Bug 修复 v3.18.23-p1：tool_calls → tool_use 块、finish_reason → stop_reason 完整映射
                        val chatResp = try { proxyJson.parseToJsonElement(respBody).jsonObject } catch (_: Exception) { null }
                        val firstMsg = try { chatResp?.get("choices")?.jsonArray?.get(0)?.jsonObject?.get("message")?.jsonObject } catch (_: Exception) { null }
                        val contentText = try { firstMsg?.get("content")?.jsonPrimitive?.content ?: "" } catch (_: Exception) { "" }
                        val respToolCalls = try { firstMsg?.get("tool_calls")?.jsonArray ?: kotlinx.serialization.json.JsonArray(emptyList()) } catch (_: Exception) { kotlinx.serialization.json.JsonArray(emptyList()) }
                        val rawFinish = try { chatResp?.get("choices")?.jsonArray?.get(0)?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content ?: "stop" } catch (_: Exception) { "stop" }
                        val stopReason = when (rawFinish) {
                            "tool_calls", "function_call" -> "tool_use"
                            "length" -> "max_tokens"
                            "stop" -> "end_turn"
                            else -> rawFinish
                        }
                        val promptTokens = try { chatResp?.get("usage")?.jsonObject?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0 } catch (_: Exception) { 0 }
                        val completionTokens = try { chatResp?.get("usage")?.jsonObject?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0 } catch (_: Exception) { 0 }
                        val contentBlocks = mutableListOf<JsonObject>()
                        if (contentText.isNotBlank()) {
                            contentBlocks.add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive(contentText)) })
                        }
                        for (tc in respToolCalls) {
                            val tco = try { tc.jsonObject } catch (_: Exception) { continue }
                            val fnObj = tco["function"] as? kotlinx.serialization.json.JsonObject
                            val inputJson = try { proxyJson.parseToJsonElement(fnObj?.get("arguments")?.jsonPrimitive?.content ?: "{}") } catch (_: Exception) { kotlinx.serialization.json.JsonObject(emptyMap()) }
                            contentBlocks.add(buildJsonObject {
                                put("type", JsonPrimitive("tool_use"))
                                put("id", JsonPrimitive(tco["id"]?.jsonPrimitive?.contentOrNull ?: "toolu_${UUID.randomUUID().toString().take(8)}"))
                                put("name", JsonPrimitive(fnObj?.get("name")?.jsonPrimitive?.contentOrNull ?: ""))
                                put("input", inputJson)
                            })
                        }
                        if (contentBlocks.isEmpty()) {
                            contentBlocks.add(buildJsonObject { put("type", JsonPrimitive("text")); put("text", JsonPrimitive("")) })
                        }
                        val claudeResp = buildJsonObject {
                            put("id", JsonPrimitive("msg_${UUID.randomUUID().toString().take(8)}"))
                            put("type", JsonPrimitive("message"))
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonArray(contentBlocks))
                            put("model", JsonPrimitive(modelId))
                            put("stop_reason", JsonPrimitive(stopReason))
                            put("usage", buildJsonObject {
                                put("input_tokens", JsonPrimitive(promptTokens))
                                put("output_tokens", JsonPrimitive(completionTokens))
                            })
                        }
                        if (clientWantsStream) {
                            // ★ v3.18.23-p1：包装成 Claude 兼容 SSE（message_start / content_block_* / message_delta / message_stop）
                            val msgId = claudeResp["id"]?.jsonPrimitive?.content ?: "msg_${UUID.randomUUID().toString().take(8)}"
                            val sse = buildString {
                                append("event: message_start\ndata: ")
                                append(buildJsonObject {
                                    put("type", JsonPrimitive("message_start"))
                                    put("message", buildJsonObject {
                                        put("id", JsonPrimitive(msgId)); put("type", JsonPrimitive("message")); put("role", JsonPrimitive("assistant"))
                                        put("content", JsonArray(emptyList()))
                                        put("model", JsonPrimitive(modelId))
                                        put("usage", buildJsonObject { put("input_tokens", JsonPrimitive(promptTokens)); put("output_tokens", JsonPrimitive(0)) })
                                    })
                                }.toString()).append("\n\n")
                                var blockIdx = 0
                                for (blk in contentBlocks) {
                                    val btype = blk["type"]?.jsonPrimitive?.content
                                    append("event: content_block_start\ndata: ")
                                    append(buildJsonObject {
                                        put("type", JsonPrimitive("content_block_start"))
                                        put("index", JsonPrimitive(blockIdx))
                                        put("content_block", if (btype == "tool_use") buildJsonObject {
                                            put("type", JsonPrimitive("tool_use"))
                                            blk["id"]?.let { put("id", it) }
                                            blk["name"]?.let { put("name", it) }
                                            put("input", kotlinx.serialization.json.JsonObject(emptyMap()))
                                        } else buildJsonObject {
                                            put("type", JsonPrimitive("text")); put("text", JsonPrimitive(""))
                                        })
                                    }.toString()).append("\n\n")
                                    append("event: content_block_delta\ndata: ")
                                    append(buildJsonObject {
                                        put("type", JsonPrimitive("content_block_delta"))
                                        put("index", JsonPrimitive(blockIdx))
                                        put("delta", if (btype == "tool_use") buildJsonObject {
                                            put("type", JsonPrimitive("input_json_delta"))
                                            put("partial_json", JsonPrimitive((blk["input"] ?: kotlinx.serialization.json.JsonObject(emptyMap())).toString()))
                                        } else buildJsonObject {
                                            put("type", JsonPrimitive("text_delta"))
                                            put("text", JsonPrimitive(blk["text"]?.jsonPrimitive?.content ?: ""))
                                        })
                                    }.toString()).append("\n\n")
                                    append("event: content_block_stop\ndata: ")
                                    append(buildJsonObject {
                                        put("type", JsonPrimitive("content_block_stop")); put("index", JsonPrimitive(blockIdx))
                                    }.toString()).append("\n\n")
                                    blockIdx++
                                }
                                append("event: message_delta\ndata: ")
                                append(buildJsonObject {
                                    put("type", JsonPrimitive("message_delta"))
                                    put("delta", buildJsonObject { put("stop_reason", JsonPrimitive(stopReason)); put("stop_sequence", JsonNull) })
                                    put("usage", buildJsonObject { put("output_tokens", JsonPrimitive(completionTokens)) })
                                }.toString()).append("\n\n")
                                append("event: message_stop\ndata: ")
                                append(buildJsonObject { put("type", JsonPrimitive("message_stop")) }.toString()).append("\n\n")
                            }
                            call.respondText(sse, ContentType.Text.EventStream.withCharset(Charsets.UTF_8))
                        } else {
                            call.respondText(claudeResp.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8))
                        }
                        logAccess(call, modelId, 200, System.currentTimeMillis() - startMs)
                    } catch (e: Exception) {
                        val (s, b) = openAIError(HttpStatusCode.InternalServerError, e.message ?: "Messages failed", "server_error")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                    }
                }

                // ★★★ 新增接口：嵌入向量（POST /v1/embeddings）★★★
                post("/v1/embeddings") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@post
                    }
                    try {
                        val startMs = System.currentTimeMillis()
                        val rawBytes = call.receive<ByteArray>()
                        GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong())
                        GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body = proxyJson.parseToJsonElement(String(rawBytes, Charsets.UTF_8)).jsonObject
                        var modelId = body["model"]?.jsonPrimitive?.content ?: throw Exception("model is required")
                        // ★★ qtai-sj 支持：自动解析为当前活跃的真实模型 ★★
                        if (modelId == "qtai-sj") {
                            val active = GatewayForegroundService.activeNodeName
                            if (active.isNotBlank()) modelId = active
                        }
                        val input = body["input"] ?: throw Exception("input is required")
                        // 查找模型和提供商
                        val models = database.aiModelDao().getEnabledModelsList()
                        val targetModel = findModelByRequestedId(models, modelId) ?: models.firstOrNull()
                        if (targetModel == null) { call.respondText(openAIError(HttpStatusCode.NotFound, "Model $modelId not found").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val provider = database.providerDao().getProviderById(targetModel.providerId)
                        if (provider == null || !provider.isEnabled) { call.respondText(openAIError(HttpStatusCode.NotFound, "Provider for $modelId not available").second, ContentType.Application.Json, status = HttpStatusCode.NotFound); return@post }
                        val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
                        // 保留原始 body 但确保 model 正确
                        val upstreamBody = sanitizeRequestBody(rawBytes.decodeToString())
                        val client = UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req = okhttp3.Request.Builder().url("$upstreamUrl/v1/embeddings")
                            .post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT))
                            .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                            .build()
                        val resp = withContext(Dispatchers.IO) { client.newCall(req).execute() }
                        val respBody = resp.body?.string() ?: "{}"
                        resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong())
                        GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody, ContentType.Application.Json.withCharset(Charsets.UTF_8), status = HttpStatusCode.fromValue(resp.code.takeIf { it > 0 } ?: 200))
                        logAccess(call, modelId, resp.code, System.currentTimeMillis() - startMs) //  修复 v3.18.23-p1：真实耗时（旧代码用 body["created"] 计算是垃圾数据）
                    } catch (e: Exception) {
                        val (s, b) = openAIError(HttpStatusCode.InternalServerError, e.message ?: "Embeddings failed", "server_error")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                    }
                }

                // ★★★ 新增接口：重排序（POST /v1/rerank）★★★
                post("/v1/rerank") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body=proxyJson.parseToJsonElement(String(rawBytes,Charsets.UTF_8)).jsonObject; var modelId=body["model"]?.jsonPrimitive?.content?:throw Exception("model required")
                        if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=sanitizeRequestBody(rawBytes.decodeToString())
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/rerank").post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT)).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val rStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-rStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Rerank failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：内容审核（POST /v1/moderations）★★★
                post("/v1/moderations") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body=proxyJson.parseToJsonElement(String(rawBytes,Charsets.UTF_8)).jsonObject; var modelId=body["model"]?.jsonPrimitive?.content?:""
                        if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList()
                        val targetModel=if(modelId.isNotBlank())models.find{it.modelId==modelId}else{null}
                        val effectiveModel=targetModel?:models.firstOrNull()
                        if(effectiveModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"No available model").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(effectiveModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=sanitizeRequestBody(rawBytes.decodeToString())
                        val client=UpstreamClient.getClientForModel(effectiveModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/moderations").post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT)).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val mStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-mStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Moderations failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：文本转语音（POST /v1/audio/speech）★★★
                post("/v1/audio/speech") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body=proxyJson.parseToJsonElement(String(rawBytes,Charsets.UTF_8)).jsonObject; var modelId=body["model"]?.jsonPrimitive?.content?:throw Exception("model required")
                        if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=rawBytes // 保持二进制
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val contentType=call.request.headers["Content-Type"]?: "application/json"
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/audio/speech").post(upstreamBody.toRequestBody(contentType.toMediaType())).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val startMs=System.currentTimeMillis()
                        val computedLatency=startMs
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBytes=resp.body?.bytes()?:ByteArray(0); resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBytes.size.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBytes.size.toLong())
                        val respContentType=resp.header("Content-Type")?:"audio/mpeg"
                        call.respondBytesWriter(contentType=ContentType.parse(respContentType)){writeFully(respBytes)}
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-startMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"TTS failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：图像生成（POST /v1/images/generations）★★★
                post("/v1/images/generations") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        var bodyStr=String(rawBytes,Charsets.UTF_8)
                        val body=proxyJson.parseToJsonElement(bodyStr).jsonObject
                        var modelId=body["model"]?.jsonPrimitive?.content?:"dall-e-3"
                        if (modelId=="qtai-sj"){
                            val active=GatewayForegroundService.activeNodeName
                            if(active.isNotBlank()) modelId=active
                        }
                        val models=database.aiModelDao().getEnabledModelsList()
                        var targetModel=models.find{it.modelId==modelId}
                        if(targetModel==null){
                            // 兜底：用第一个已启用的模型
                            targetModel=models.firstOrNull()
                        }
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"No available model for image generation").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for ${targetModel.modelId} not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        // 替换body中的model为真实模型ID
                        bodyStr=replaceModelInBody(bodyStr, targetModel.modelId)
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/')
                        val upstreamBody=sanitizeRequestBody(bodyStr)
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/images/generations").post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT)).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val imgStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,targetModel.modelId,resp.code,System.currentTimeMillis()-imgStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Image generation failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：视频生成-同步（POST /v1/videos）★★★
                post("/v1/videos") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body=proxyJson.parseToJsonElement(String(rawBytes,Charsets.UTF_8)).jsonObject; var modelId=body["model"]?.jsonPrimitive?.content?:"sora"
                        if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=rawBytes
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val contentType=call.request.headers["Content-Type"]?:"application/json"
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/videos").post(upstreamBody.toRequestBody(contentType.toMediaType())).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val vStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-vStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Video sync failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：视频生成-异步任务（POST /v1/video/generations）★★★
                post("/v1/video/generations") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val body=proxyJson.parseToJsonElement(String(rawBytes,Charsets.UTF_8)).jsonObject; var modelId=body["model"]?.jsonPrimitive?.content?:"sora"
                        if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=sanitizeRequestBody(rawBytes.decodeToString())
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/video/generations").post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT)).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val vTaskStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-vTaskStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Video task failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ 新增接口：获取视频任务状态（GET /v1/video/generations/{task_id}）★★★
                get("/v1/video/generations/{task_id}") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@get }
                    try { val taskId=call.parameters["task_id"]?:""
                        val body=proxyJson.parseToJsonElement("{}").jsonObject; var modelId="sora"
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"No available model").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@get}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"No available provider").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@get}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/')
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/video/generations/$taskId").get().apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val vGetStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-vGetStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Video task status failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ Gemini 格式：POST /v1beta/models/{model}:generateContent ★★★
                post("/v1beta/models/{model}:generateContent") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val geminiModel=call.parameters["model"]?:""
                        var modelId=geminiModel; if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=rawBytes
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val contentType=call.request.headers["Content-Type"]?:"application/json"
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1beta/models/$geminiModel:generateContent").post(upstreamBody.toRequestBody(contentType.toMediaType())).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val gStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-gStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Gemini generate failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ Gemini 引擎嵌入：POST /v1/engines/{model}/embeddings ★★★
                post("/v1/engines/{model}/embeddings") {
                    if (!validateApiKey(call)) { val (s,b)=openAIError(HttpStatusCode.Unauthorized,"Invalid or missing API key","invalid_api_key"); call.respondText(contentType=ContentType.Application.Json,status=s,text=b); return@post }
                    try { val rawBytes=call.receive<ByteArray>(); GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong()); GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())
                        val engineModel=call.parameters["model"]?:""
                        var modelId=engineModel; if (modelId=="qtai-sj"){val active=GatewayForegroundService.activeNodeName;if(active.isNotBlank())modelId=active}
                        val models=database.aiModelDao().getEnabledModelsList(); val targetModel=models.find{it.modelId==modelId}?:models.firstOrNull()
                        if(targetModel==null){call.respondText(openAIError(HttpStatusCode.NotFound,"Model $modelId not found").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val provider=database.providerDao().getProviderById(targetModel.providerId)
                        if(provider==null||!provider.isEnabled){call.respondText(openAIError(HttpStatusCode.NotFound,"Provider for $modelId not available").second,ContentType.Application.Json,status=HttpStatusCode.NotFound);return@post}
                        val upstreamUrl=provider.resolvedBaseUrl.trimEnd('/'); val upstreamBody=sanitizeRequestBody(rawBytes.decodeToString())
                        val client=UpstreamClient.getClientForModel(targetModel.useProxy)
                        val req=okhttp3.Request.Builder().url("$upstreamUrl/v1/engines/$engineModel/embeddings").post(upstreamBody.toByteArray(Charsets.UTF_8).toRequestBody(DEFAULT_CT)).apply{if(!provider.apiKey.isNullOrBlank())header("Authorization","Bearer ${provider.apiKey}")}.build()
                        val eStartMs=System.currentTimeMillis()
                        val resp=withContext(Dispatchers.IO){client.newCall(req).execute()}; val respBody=resp.body?.string()?:"{}"; resp.close()
                        GatewayForegroundService.totalDownloadBytes.addAndGet(respBody.length.toLong()); GatewayForegroundService.trafficDownloadBytes.addAndGet(respBody.length.toLong())
                        call.respondText(respBody,ContentType.Application.Json.withCharset(Charsets.UTF_8),status=HttpStatusCode.fromValue(resp.code.takeIf{it>0}?:200))
                        logAccess(call,modelId,resp.code,System.currentTimeMillis()-eStartMs)
                    }catch(e:Exception){val(s,b)=openAIError(HttpStatusCode.InternalServerError,e.message?:"Engine embeddings failed","server_error");call.respondText(contentType=ContentType.Application.Json,status=s,text=b)}
                }

                // ★★★ WebSocket 实时语音（/v1/realtime）★★★
                webSocket("/v1/realtime") {
                    val model = call.parameters["model"] ?: "gpt-4o-realtime"
                    GatewayForegroundService.addDebugLog(" WebSocket connected: model=$model")
                    try {
                        for (frame in incoming) {
                            when (frame) {
                                is Frame.Text -> {
                                    val text = frame.readText()
                                    GatewayForegroundService.addDebugLog(" WS received: ${text.take(100)}")
                                    // 回显确认
                                    send(Frame.Text("{\"type\":\"response.audio.done\",\"model\":\"$model\"}"))
                                }
                                is Frame.Close -> {
                                    GatewayForegroundService.addDebugLog(" WebSocket closed")
                                    close()
                                }
                                else -> {}
                            }
                        }
                    } catch (_: Exception) { }
                }

                // ★★★ 未实现接口（POST /v1/files + GET /v1/files）★★★
                get("/v1/files") {
                    val (s, b) = openAIError(HttpStatusCode.NotImplemented, "This endpoint is not implemented.", "not_implemented")
                    call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                }

                // === 通用代理转发：拦截所有 /v1/* 请求 ===
                // ★★ 去掉了 runBlocking！Ktor 路由 handler 本身就在协程中
                post("/v1/{path...}") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@post
                    }
                    try {
                        proxyRequest(call, database)
                    } catch (e: Exception) {
                        val (s, b) = openAIError(HttpStatusCode.InternalServerError, "Internal error: ${e.message}", "server_error")
                        try { call.respondText(contentType = ContentType.Application.Json, status = s, text = b) } catch (_: Exception) {}
                    }
                }
                get("/v1/{path...}") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@get
                    }
                    try {
                        proxyRequest(call, database)
                    } catch (e: Exception) {
                        val (s, b) = openAIError(HttpStatusCode.InternalServerError, "Internal error: ${e.message}", "server_error")
                        try { call.respondText(contentType = ContentType.Application.Json, status = s, text = b) } catch (_: Exception) {}
                    }
                }
                // 访问日志（需要API密钥验证）
                get("/v1/logs") {
                    if (!validateApiKey(call)) {
                        val (s, b) = openAIError(HttpStatusCode.Unauthorized, "Invalid or missing API key", "invalid_api_key")
                        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                        return@get
                    }
                    val logs = synchronized(accessLog) { accessLog.toList() }
                    val logJson = proxyJson.encodeToString(buildJsonObject {
                        put("total", JsonPrimitive(logs.size))
                    })
                    call.respondText(logJson, ContentType.Application.Json.withCharset(Charsets.UTF_8))
                }
            }
        }
        server = embedded.start(wait = false)
    }

    fun stop() {
        try {
            server?.stop(1000, 2000)
        } catch (_: Exception) { }
        server = null
    }

    val isRunning: Boolean get() = server != null

    // ==================== 预测式自动切换（预热连接 + 测速排行）====================
    /** 预热连接：为指定模型预建 TCP/TLS/HTTP/2 连接 */
    suspend fun prewarmConnection(modelId: String, timeoutMs: Long = 5000) {
        try {
            val models = database.aiModelDao().getEnabledModelsList()
            val targetModel = findModelByRequestedId(models, modelId) ?: return
            val provider = database.providerDao().getProviderById(targetModel.providerId) ?: return
            if (!provider.isEnabled) return
            val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
            val client = UpstreamClient.getClientForModel(targetModel.useProxy)
            val req = okhttp3.Request.Builder()
                .url("$upstreamUrl" + (provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"))
                .head()
                .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                .build()
            val call = client.newCall(req)
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (GatewayForegroundService.getDebugMode()) {
                        GatewayForegroundService.addDebugLog("🔮 预热失败 $modelId: ${e.message}")
                    }
                }
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.close()
                    if (GatewayForegroundService.getDebugMode()) {
                        GatewayForegroundService.addDebugLog("🔮 预热成功 $modelId (HTTP ${response.code})")
                    }
                }
            })
            kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
                kotlinx.coroutines.delay(timeoutMs)
            }
        } catch (_: Exception) {
            // 预热失败不抛出，静默忽略
        }
    }
    /** 测速排行榜（供预测预热使用） */
    data class SpeedRankEntry(
        val modelId: String,
        val latencyMs: Long
    )
    fun getSpeedRanking(): List<SpeedRankEntry> {
        return GatewayScheduler.pipelineSortedModelKeys.mapNotNull { key ->
            val health = GatewayScheduler.healthCache[key]
            if (health != null && health.isHealthy && health.latencyMs != Long.MAX_VALUE) {
                SpeedRankEntry(health.modelId, health.latencyMs)
            } else null
        }.sortedBy { it.latencyMs }
    }
}

// ================== 通用代理转发核心 ==================

/** 智能故障转移：模型健康状态缓存 */

// ★ API密钥验证 + 访问日志（顶层，供proxyRequest使用）
private val startTime = System.currentTimeMillis()

/**
 * ★ v3.18.38 新增：真实 APP 版本号（versionName）。
 * 原因：/health 之前硬编码 "3.7.4"，与 APP 实际版本严重不符，外部客户端据此判断版本会误判。
 * 实现：懒加载读 PackageManager，读取失败（极少数异常场景）降级为 "unknown"，绝不抛异常。
 */
private val appVersionName: String by lazy {
    try {
        val ctx = GatewayApplication.getInstance()
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
    } catch (_: Throwable) {
        "unknown"
    }
}

private val accessLog = mutableListOf<Map<String, Any>>()
private const val logMaxSize = 1000

private fun validateApiKey(call: ApplicationCall): Boolean {
    val requireKey = GatewayForegroundService.getRequireApiKey()
    if (!requireKey) return true
    // ★★ 本地请求免密钥 ★★
    val remoteIp = call.request.local.remoteHost ?: ""
    if (KeyManager.isLocalRequest(remoteIp)) return true
    val authHeader = call.request.headers["Authorization"]
    if (authHeader.isNullOrBlank()) return false
    val apiKey = authHeader.removePrefix("Bearer ").trim()
    // 验证密钥是否存在且启用
    val entry = KeyManager.validateKey(apiKey)
    if (entry != null) {
        // ★ 将密钥信息存入call属性，用于后续用量统计
        call.attributes.put(API_KEY_ENTRY_KEY, entry)
    }
    return entry != null
}

private fun logAccess(call: ApplicationCall, modelId: String, statusCode: Int, durationMs: Long) {
    // ★ v3.18.40 通道动态：记录该模型最近一次被调用（纯观测，零副作用）
    try {
        val pid = GatewayForegroundService.activeNodeProviderId
        val realId = if (modelId == "qtai-sj") GatewayForegroundService.activeNodeName else modelId
        if (realId.isNotBlank()) GatewayForegroundService.markModelUsed(pid, realId)
    } catch (_: Throwable) { }
    val entry = mapOf<String, Any>(
        "time" to System.currentTimeMillis(),
        "ip" to (call.request.local.remoteHost ?: ""),
        "method" to (call.request.httpMethod.value ?: ""),
        "path" to (call.parameters.getAll("path")?.joinToString("/") ?: ""),
        "model" to modelId,
        "status" to statusCode,
        "duration_ms" to durationMs
    )
    synchronized(accessLog) {
        accessLog.add(entry)
        if (accessLog.size > logMaxSize) accessLog.removeAt(0)
    }
    // ★★ 记录会话延迟（自适应超时用）★★
    if (durationMs > 0 && modelId != "unknown") {
        val sessionKey = "ip:${call.request.local.remoteHost ?: ""}"
        if (sessionKey.isNotBlank()) {
            recordSessionLatency(sessionKey, durationMs)
        }
    }
}

private val proxyJson = Json { ignoreUnknownKeys = true; prettyPrint = false }
private val DEFAULT_CT = "application/json".toMediaType()

/**
 * ★★★ v3.18.40 模型 ID 反查（向后兼容层）★★★
 *
 * 背景：/v1/models 现在对外输出
 *   · 有别名 → 别名本身（如「我的GPT」）
 *   · 无别名 → "p<providerId>-<modelId>"
 * 但上游 API 只认原始 modelId，且老客户端仍可能用原始 modelId 请求。
 *
 * 所以这里做三路匹配（顺序即优先级）：
 *   1. "p3-gpt-4o"  → 解析出 providerId=3, modelId=gpt-4o
 *   2. customAlias == 传入值（别名命中）
 *   3. modelId == 传入值（老客户端直接用原始 id）
 *
 * 命中后返回 (真实 modelId, 服务商ID?)，未命中返回 null。
 */
private fun resolveModelId(list: List<com.qtwl.gateway.data.model.AiModel>, requested: String): Pair<String, Long>? {
    val id = requested.trim()
    if (id.isEmpty()) return null
    // ① p<num>-<modelId>
    if (id.startsWith("p")) {
        val dash = id.indexOf('-')
        if (dash > 1) {
            val pid = id.substring(1, dash).toLongOrNull()
            val mid = id.substring(dash + 1)
            if (pid != null && mid.isNotBlank()) {
                val hit = list.firstOrNull { it.providerId == pid && it.modelId == mid }
                if (hit != null) return hit.modelId to hit.providerId
            }
        }
    }
    // ② 别名命中（别名优先于原始 id，因为用户可能故意把别名设成另一个模型的 id）
    list.firstOrNull { it.customAlias.isNotBlank() && it.customAlias.trim() == id }
        ?.let { return it.modelId to it.providerId }
    // ③ 原始 modelId 命中
    list.firstOrNull { it.modelId == id }?.let { return it.modelId to it.providerId }
    return null
}

/** 按请求 id 找模型对象（含别名/前缀反查），找不到返回 null */
private fun findModelByRequestedId(
    list: List<com.qtwl.gateway.data.model.AiModel>,
    requested: String
): com.qtwl.gateway.data.model.AiModel? {
    val r = resolveModelId(list, requested) ?: return null
    return list.firstOrNull { it.modelId == r.first && it.providerId == r.second }
}

/**
 * ★★★ v3.18.40 对齐 Docker v1.318.9 第⑦点：supportsSystemRole 真生效 ★★★
 *
 * 背景：Provider.supportsSystemRole 这个字段一直存在，但全项目从来没读过 ——
 *      典型「假开关」：UI 上勾不勾都一个样。
 *
 * 现在真正生效：
 *   · supportsSystemRole = true  → 请求体原样发出（system 消息保留在 messages[0]）
 *   · supportsSystemRole = false → 把 messages 里所有 role=system 的内容
 *     合并进「第一条 user 消息」的最前面，并删掉 system 项。
 *     这是给那些不接受 system role 的上游（部分国产/自建推理服务）兜底，
 *     否则它们会直接 400。
 *
 * 注意：只动 messages，其余字段（temperature/tools/...）完全不碰。
 */
private fun applySystemRolePolicy(bodyJson: String, supportsSystemRole: Boolean): String {
    if (supportsSystemRole) return bodyJson
    return try {
        val root = proxyJson.parseToJsonElement(bodyJson).jsonObject
        val msgsEl = root["messages"] ?: return bodyJson
        val msgs = msgsEl as? JsonArray ?: return bodyJson
        val systems = msgs.filter {
            (it as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNullCompat() == "system"
        }
        if (systems.isEmpty()) return bodyJson
        // 提取 system 文本
        val systemText = systems.joinToString("\n\n") { s ->
            val c = (s as? JsonObject)?.get("content")
            when {
                c == null -> ""
                c is JsonPrimitive -> c.contentOrNullCompat().orEmpty()
                c is JsonArray -> c.joinToString("\n") {
                    (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNullCompat()
                        ?: it.jsonPrimitive.contentOrNullCompat().orEmpty()
                }
                else -> c.toString()
            }
        }.trim()
        if (systemText.isBlank()) return bodyJson

        val rest = msgs.filterNot {
            (it as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNullCompat() == "system"
        }.toMutableList()

        // 把 system 内容注入第一条 user；若第一条不是 user，就在最前面插一条
        val firstUserIdx = rest.indexOfFirst {
            (it as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNullCompat() == "user"
        }
        if (firstUserIdx >= 0) {
            val u = rest[firstUserIdx] as JsonObject
            val oldContent = u["content"]
            val mergedContent: JsonElement = when {
                oldContent == null -> JsonPrimitive(systemText)
                oldContent is JsonPrimitive -> JsonPrimitive(systemText + "\n\n" + (oldContent.contentOrNullCompat() ?: ""))
                else -> JsonPrimitive(systemText + "\n\n" + oldContent.toString())
            }
            rest[firstUserIdx] = JsonObject(u.toMutableMap().apply { put("content", mergedContent) })
        } else {
            rest.add(
                0,
                buildJsonObject {
                    put("role", JsonPrimitive("user"))
                    put("content", JsonPrimitive(systemText))
                }
            )
        }

        val newRoot = JsonObject(root.toMutableMap().apply { put("messages", JsonArray(rest)) })
        newRoot.toString()
    } catch (_: Throwable) {
        // 解析失败就原样返回，绝不让兜底逻辑把正常请求弄坏
        bodyJson
    }
}

/** JsonPrimitive 安全取字符串（顶层工具，不做扩展避免嵌套接收者问题） */
private fun JsonPrimitive.contentOrNullCompat(): String? =
    try { content } catch (_: Throwable) { null }

/**  修正请求体中的参数，确保符合 OpenAI 标准和各模型限制 */
private const val MAX_RETRIES = 3
/**  修正请求体中的参数，确保符合 OpenAI 标准和各模型限制 */
private fun sanitizeRequestBody(bodyStr: String): String {
    try {
        val json = proxyJson.parseToJsonElement(bodyStr).jsonObject
        val sb = StringBuilder(bodyStr)

        sb.replace(Regex(""""temperature"\s*:\s*([\d.]+)""")) { match ->
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null) { val clamped = value.coerceIn(0.0, 1.999); if (clamped != value) "\"temperature\":$clamped" else match.value } else match.value
        }
        sb.replace(Regex(""""top_p"\s*:\s*([\d.]+)""")) { match ->
            val value = match.groupValues[1].toDoubleOrNull()
            if (value != null) { val clamped = value.coerceIn(0.0, 1.0); if (clamped != value) "\"top_p\":$clamped" else match.value } else match.value
        }
        sb.replace(Regex(""""(presence_penalty|frequency_penalty)"\s*:\s*([-\d.]+)""")) { match ->
            val value = match.groupValues[2].toDoubleOrNull()
            if (value != null) { val clamped = value.coerceIn(-2.0, 2.0); if (clamped != value) "\"${match.groupValues[1]}\":$clamped" else match.value } else match.value
        }
        sb.replace(Regex(""""max_tokens"\s*:\s*(\d+)""")) { match ->
            val value = match.groupValues[1].toIntOrNull()
            if (value != null) { val clamped = value.coerceIn(1, 128000); if (clamped != value) "\"max_tokens\":$clamped" else match.value } else match.value
        }
        return sb.toString()
    } catch (_: Exception) { return bodyStr }
}

/** 替换请求体中的model字段（用于qtai-sj解析后的真实模型ID替换） */
private fun replaceModelInBody(bodyStr: String, newModelId: String): String {
    return try {
        Regex(""""model"\s*:\s*"[^"]*"""").replace(bodyStr) { "\"model\":\"$newModelId\"" }
    } catch (_: Exception) { bodyStr }
}

private suspend fun executeWithRetry(client: okhttp3.OkHttpClient, request: okhttp3.Request, retries: Int = MAX_RETRIES): okhttp3.Response {
    var lastError: Exception? = null
    for (attempt in 1..retries) {
        try {
            // ★★ OkHttp execute() 是阻塞的，用 IO 调度器避免卡死 Ktor
            val response = withContext(Dispatchers.IO) { client.newCall(request).execute() }
            if (response.isSuccessful || attempt == retries) {
                return response
            }
            response.close()
            if (attempt < retries) {
                val waitMs = (attempt * 1000L).coerceAtMost(5000L)
                delay(waitMs)
            }
        } catch (e: SocketTimeoutException) {
            lastError = e
            if (attempt < retries) { delay((attempt * 1000L).coerceAtMost(5000L)) }
        } catch (e: ConnectException) {
            lastError = e
            if (attempt < retries) { delay((attempt * 1500L).coerceAtMost(5000L)) }
        } catch (e: Exception) {
            lastError = e
            if (attempt < retries) { delay(1000) }
        }
    }
    throw lastError ?: Exception("Request failed after $retries retries")
}

/** OpenAI 标准错误响应 */
private fun corsResponse(call: ApplicationCall) {
    call.response.headers.append("Access-Control-Allow-Origin", "*")
    call.response.headers.append("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS")
    call.response.headers.append("Access-Control-Allow-Headers", "Content-Type, Authorization, x-api-key, anthropic-version, x-goog-api-key")
}

private fun openAIError(status: HttpStatusCode, message: String, type: String = "invalid_request_error", code: Int? = null): Pair<HttpStatusCode, String> {
    val errorJson = buildJsonObject {
        put("error", buildJsonObject {
            put("message", JsonPrimitive(message))
            put("type", JsonPrimitive(type))
            put("param", JsonNull)
            put("code", if (code != null) JsonPrimitive(code) else JsonNull)
        })
    }
    return status to errorJson.toString()
}

/**
 * 从消息content中提取纯文本（支持字符串和多模态数组）
 */
private fun extractTextContent(content: kotlinx.serialization.json.JsonElement?): String {
    if (content == null) return ""
    return try {
        content.jsonPrimitive.content
    } catch (_: Exception) {
        try {
            val array = content.jsonArray
            array.joinToString("\n") { part ->
                try {
                    val obj = part.jsonObject
                    if (obj["type"]?.jsonPrimitive?.content == "text") {
                        obj["text"]?.jsonPrimitive?.content ?: ""
                    } else ""
                } catch (_: Exception) { "" }
            }.trim()
        } catch (_: Exception) { "" }
    }
}

/** 生成 OpenAI 标准 chat.completion 响应（用于回退/测试） */
private fun makeChatCompletionResponse(modelId: String, content: String, stream: Boolean = false): String {
    val id = "chatcmpl-${UUID.randomUUID().toString().take(8)}"
    val created = System.currentTimeMillis() / 1000
    if (stream) {
        return buildJsonObject {
            put("id", JsonPrimitive(id))
            put("object", JsonPrimitive("chat.completion.chunk"))
            put("created", JsonPrimitive(created))
            put("model", JsonPrimitive(modelId))
            put("choices", JsonArray(listOf(buildJsonObject {
                put("index", JsonPrimitive(0))
                put("delta", buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonPrimitive(content))
                })
                put("finish_reason", JsonPrimitive("stop"))
            })))
        }.toString()
    }
    return buildJsonObject {
        put("id", JsonPrimitive(id))
        put("object", JsonPrimitive("chat.completion"))
        put("created", JsonPrimitive(created))
        put("model", JsonPrimitive(modelId))
        put("choices", JsonArray(listOf(buildJsonObject {
            put("index", JsonPrimitive(0))
            put("message", buildJsonObject {
                put("role", JsonPrimitive("assistant"))
                put("content", JsonPrimitive(content))
            })
            put("finish_reason", JsonPrimitive("stop"))
        })))
        put("usage", buildJsonObject {
            put("prompt_tokens", JsonPrimitive(0))
            put("completion_tokens", JsonPrimitive(content.length))
            put("total_tokens", JsonPrimitive(content.length))
        })
    }.toString()
}

// Attribute keys 用于在 call 中传递 modelId / providerId
private val MODEL_ID_KEY = AttributeKey<String>("proxyModelId")
private val PROVIDER_ID_KEY = AttributeKey<Long>("proxyProviderId")
private val API_KEY_ENTRY_KEY = AttributeKey<ApiKeyEntry>("apiKeyEntry")
private val ROUTING_MODIFIED_BODY_KEY = AttributeKey<String>("routingModifiedBody")

private val ApplicationCall.proxyModelId: String? get() = attributes.getOrNull(MODEL_ID_KEY)
private val ApplicationCall.proxyProviderId: Long? get() = attributes.getOrNull(PROVIDER_ID_KEY)
private val ApplicationCall.apiKeyEntry: ApiKeyEntry? get() = attributes.getOrNull(API_KEY_ENTRY_KEY)

/**  获取API密钥标签（用于用量统计） */
private val ApplicationCall.apiKeyLabel: String get() = apiKeyEntry?.label ?: ""

/**  会话记忆：源IP  最后成功使用的模型ID（并发安全：Ktor 多线程 + 清理协程同时访问） */
private val sessionModelCache = ConcurrentHashMap<String, String>()

/**  记录会话成功使用的模型 */
private fun recordSessionModel(call: ApplicationCall, modelId: String) {
    val sessionKey = getSessionKey(call)
    if (sessionKey.isNotBlank()) {
        sessionModelCache[sessionKey] = modelId
    }
}

/**  会话标识（优先用 API Key，其次用客户端IP） */
private fun getSessionKey(call: ApplicationCall): String {
        val auth = call.request.headers["Authorization"]
        if (!auth.isNullOrBlank()) {
            val key = auth.removePrefix("Bearer ").trim()
            return "auth:${key.hashCode()}"
        }
        val ip = call.request.local.remoteHost
        if (ip.isNotBlank()) return "ip:$ip"
        return "unknown:${UUID.randomUUID().toString().take(8)}"
    }

// ═══════════════════════════════════════════
// ★★ 会话延迟断开（闲置超时+自适应）★★
// ═══════════════════════════════════════════

/** 会话最后活跃时间戳（并发安全：Ktor 请求线程写 + 清理协程遍历） */
private val sessionLastActive = ConcurrentHashMap<String, Long>()

/** 会话历史延迟（毫秒），用于自适应计算超时（并发安全：value 为可变 List，读写须 synchronized(list)） */
private val sessionLatencyHistory = ConcurrentHashMap<String, MutableList<Long>>()

/** 默认闲置超时基数（秒） */
private const val SESSION_IDLE_BASE_SECONDS = 30

/** 最大闲置超时（秒） */
private const val SESSION_IDLE_MAX_SECONDS = 120

/** 最小闲置超时（秒） */
private const val SESSION_IDLE_MIN_SECONDS = 10

/** 更新会话活跃时间 */
private fun updateSessionActivity(sessionKey: String) {
    sessionLastActive[sessionKey] = System.currentTimeMillis()
}

/** 记录会话延迟，用于自适应调节超时 */
private fun recordSessionLatency(sessionKey: String, latencyMs: Long) {
    // ★ 修复：value 是可变 list，必须对 list 本身加锁，否则并发 add/removeAt 会 CME/越界
    //   getOrPut 在 ConcurrentHashMap 上可能并发各造一个 list 导致丢一次采样，用 computeIfAbsent 原子化
    val history = sessionLatencyHistory.computeIfAbsent(sessionKey) { mutableListOf() }
    synchronized(history) {
        history.add(latencyMs)
        // 只保留最近5次
        if (history.size > 5) history.removeAt(0)
    }
}

/** 根据历史延迟计算自适应超时（秒） */
private fun getAdaptiveTimeout(sessionKey: String): Int {
    val history = sessionLatencyHistory[sessionKey]
    if (history.isNullOrEmpty()) return SESSION_IDLE_BASE_SECONDS
    // 取平均延迟（复制一份快照再算，避免遍历时被其他线程改动）
    val snapshot = synchronized(history) { history.toList() }
    if (snapshot.isEmpty()) return SESSION_IDLE_BASE_SECONDS
    val avgLatency = snapshot.average().toLong()
    // 超时 = 基数 + 平均延迟*2（转换为秒），确保延迟高的会话有更长超时
    val adaptive = SESSION_IDLE_BASE_SECONDS + (avgLatency * 2 / 1000).toInt()
    return adaptive.coerceIn(SESSION_IDLE_MIN_SECONDS, SESSION_IDLE_MAX_SECONDS)
}

/** 清理过期会话缓存（由协程定期调用）
 *  ★ v3.18.38 修复：原实现对 LinkedHashMap 遍历 + remove 无同步，被 Ktor 请求线程并发写入时
 *  抛 ConcurrentModificationException，未捕获导致网关进程 FATAL 崩溃（11-27/11-28 各一次）。
 *  现改为 ConcurrentHashMap + 快照遍历 + runCatching 兜底，单次清理失败绝不影响进程存活。 */
private fun cleanupExpiredSessions() {
    runCatching {
        val now = System.currentTimeMillis()
        val expiredKeys = mutableListOf<String>()
        // 快照遍历：ConcurrentHashMap 迭代本身弱一致，但先 toList 可完全规避并发异常
        val snapshot = sessionLastActive.entries.map { it.key to it.value }
        snapshot.forEach { (key, lastActive) ->
            val timeoutMs = getAdaptiveTimeout(key) * 1000L
            if (now - lastActive > timeoutMs) {
                expiredKeys.add(key)
            }
        }
        expiredKeys.forEach { key ->
            sessionModelCache.remove(key)
            sessionLastActive.remove(key)
            sessionLatencyHistory.remove(key)
        }
        if (expiredKeys.isNotEmpty()) {
            GatewayForegroundService.addDebugLog(" 清理 ${expiredKeys.size} 个过期会话")
        }
    }.onFailure { e ->
        // 兜底：清理动作本身异常不得让进程崩溃
        GatewayForegroundService.addDebugLog(" 会话清理异常（已忽略）: ${e.javaClass.simpleName}")
    }
}

/** 启动会话清理协程 */
private val sessionCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
private fun startSessionCleanup() {
    sessionCleanupScope.launch {
        while (true) {
            delay(10000) // 每10秒检查一次
            cleanupExpiredSessions()
        }
    }
}

// 在 GatewayService 的 start 中调用
// startSessionCleanup() 已在 start() 中调用

/**
 * 通用代理转发：读取请求体 → 查找模型(如果是chat请求) → 转发到上游 → 管道式流回客户端
 * 支持图片/视频/音频等任意 Content-Type，数据不落盘，直接 pipe
 * ★ v3.1.0 新增自动故障转移：请求失败时自动切换到其他可用模型
 * ★ v3.3.2 新增会话记忆：同一会话失败的模型自动跳过，走上次成功的模型
 */
private suspend fun proxyRequest(call: ApplicationCall, database: AppDatabase) {
    // ★★ 所有响应加 CORS 头 ★★
    corsResponse(call)

    // ★ 请求开始 → 清零上一轮会话流量（在计数之前，避免清零本轮） ★
    GatewayForegroundService.resetNotificationTraffic()

    // 1. 读取原始请求体（二进制，兼容所有 Content-Type）
    val startMs = System.currentTimeMillis()
    val rawBytes = try { call.receive<ByteArray>() } catch (_: Exception) { ByteArray(0) }
    val requestBodyStr = String(rawBytes, Charsets.UTF_8)

    // ★★★ 全面请求体校验：给所有错误情况返回标准400，绝不挂起 ★★★
    if (requestBodyStr.isNotBlank()) {
        try {
            val j = proxyJson.parseToJsonElement(requestBodyStr).jsonObject

            // 1️⃣ 检查空body {}：没有任何字段
            if (j.isEmpty()) {
                val (s, b) = openAIError(HttpStatusCode.BadRequest, "Request body is empty. Provide at least 'model' and 'messages'.", "invalid_request_error", 400)
                call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                return
            }

            // 2️⃣ 检查 model 字段缺失
            if (!j.containsKey("model")) {
                val (s, b) = openAIError(HttpStatusCode.BadRequest, "Missing required field 'model'. Provide a model ID (e.g. 'gpt-4').", "invalid_request_error", 400)
                call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                return
            }

            // 3️⃣ 检查 chat 请求必须有 messages 字段（有model但无messages = 非法请求）
            if (!j.containsKey("messages")) {
                val (s, b) = openAIError(HttpStatusCode.BadRequest, "Missing required field 'messages'. Provide a non-empty array of message objects.", "invalid_request_error", 400)
                call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                return
            }

            // 3️⃣ 如果包含 messages 字段，检查它的类型和内容
            if (j.containsKey("messages")) {
                val msgs = j["messages"]
                if (msgs !is JsonArray) {
                    val (s, b) = openAIError(HttpStatusCode.BadRequest, "'messages' must be a non-empty array of message objects.", "invalid_request_error", 400)
                    call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                    return
                }
                if (msgs.isEmpty()) {
                    val (s, b) = openAIError(HttpStatusCode.BadRequest, "messages array is empty. Provide at least one message.", "invalid_request_error", 400)
                    call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
                    return
                }
            }
        } catch (_: Exception) { }
    } else {
        // 4️⃣ 空body（无任何内容）
        val (s, b) = openAIError(HttpStatusCode.BadRequest, "Request body is empty. Send a valid JSON with 'model' and 'messages'.", "invalid_request_error", 400)
        call.respondText(contentType = ContentType.Application.Json, status = s, text = b)
        return
    }

    // ★★★ 全模型统计：所有请求都计上传流量（通知栏+总统计）★★★
    GatewayForegroundService.trafficUploadBytes.addAndGet(rawBytes.size.toLong())
    GatewayForegroundService.totalUploadBytes.addAndGet(rawBytes.size.toLong())

    val path = call.parameters.getAll("path")?.joinToString("/") ?: ""

    // ★★ 如果 path 为空但 body 是 JSON 且有 model 字段 → 自动转成 /v1/chat/completions
    val effectivePath = if (path.isBlank()) {
        if (requestBodyStr.isNotBlank()) {
            try {
                val j = proxyJson.parseToJsonElement(requestBodyStr).jsonObject
                if (j.containsKey("model") || j.containsKey("messages")) "chat/completions" else path
            } catch (_: Exception) { path }
        } else path
    } else path

    if (GatewayForegroundService.getDebugMode()) {
        GatewayForegroundService.addDebugLog(" ${call.request.httpMethod.value} /$effectivePath (${rawBytes.size}B)")
        com.qtwl.gateway.capture.PacketCapture.begin()
        com.qtwl.gateway.capture.PacketCapture.captureIn(
            sourceIp = call.request.local.remoteHost ?: "",
            method = call.request.httpMethod.value ?: "",
            path = "/$effectivePath",
            headers = call.request.headers.entries()
                .filter { it.key in listOf("Authorization", "Content-Type", "User-Agent") }
                .joinToString("; ") { "${it.key}: ${it.value.take(40)}" },
            body = requestBodyStr,
            bodySize = rawBytes.size
        )
    }

    val isChat = effectivePath == "chat/completions" || effectivePath == "completions"

    // ★★ 更新会话活跃时间（闲置超时用）★★
    if (isChat) {
        val sessionKey = getSessionKey(call)
        updateSessionActivity(sessionKey)
    }

    // ★★★ 自定义路由规则引擎：匹配规则并执行动作 ★★★
    if (isChat && requestBodyStr.isNotBlank()) {
        try {
            val routingJson = proxyJson.parseToJsonElement(requestBodyStr).jsonObject
            val requestModelId = routingJson["model"]?.jsonPrimitive?.content ?: ""
            val authHeader = call.request.headers["Authorization"] ?: ""
            val requestApiKey = authHeader.removePrefix("Bearer ").trim()
            // 获取请求模型对应的服务商ID
            val requestProviderId = if (requestModelId.isNotBlank()) {
                database.aiModelDao().getEnabledModelsList().find { it.modelId == requestModelId }?.providerId ?: 0L
            } else 0L
            val matchedRule = RoutingRuleManager.matchRule(
                database = database,
                path = effectivePath,
                modelId = requestModelId,
                apiKey = requestApiKey,
                providerId = requestProviderId
            )
            if (matchedRule != null) {
                GatewayForegroundService.addDebugLog(" 路由规则匹配: ${matchedRule.name} [${matchedRule.action}]")
                when (matchedRule.action) {
                    "block" -> {
                        val blockMsg = matchedRule.blockMessage.ifBlank { "Request blocked by routing rule: ${matchedRule.name}" }
                        val blockResp = buildJsonObject {
                            put("error", buildJsonObject {
                                put("message", JsonPrimitive(blockMsg))
                                put("type", JsonPrimitive("routing_rule_blocked"))
                                put("rule", JsonPrimitive(matchedRule.name))
                            })
                        }
                        call.respondText(
                            contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8),
                            status = HttpStatusCode.Forbidden,
                            text = blockResp.toString()
                        )
                        logAccess(call, requestModelId, 403, System.currentTimeMillis() - startMs)
                        return
                    }
                    "route" -> {
                        if (matchedRule.targetModelKey.isNotBlank()) {
                            // 解析目标模型 routeKey
                            val targetModelKey = matchedRule.targetModelKey
                            val targetModel = database.aiModelDao().getEnabledModelsList().findByRouteKey(targetModelKey)
                            if (targetModel != null) {
                                // 替换请求体中的model字段
                                val modifiedBody = requestBodyStr.replace(
                                    Regex(""""model"\s*:\s*"[^"]*""""),
                                    "\"model\":\"${targetModel.modelId}\""
                                )
                                // 更新rawBytes和requestBodyStr
                                val modifiedBytes = modifiedBody.toByteArray(Charsets.UTF_8)
                                GatewayForegroundService.addDebugLog(" 路由规则: $requestModelId  ${targetModel.modelId} (规则: ${matchedRule.name})")
                                // 使用修改后的请求体继续处理
                                // 注意：这里需要修改requestBodyStr变量，但它是val，所以需要用其他方式
                                // 方案：将修改后的body存入call属性，后续从属性读取
                                call.attributes.put(ROUTING_MODIFIED_BODY_KEY, modifiedBody)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) { }
    }

    // ★★ 工具指令检测：在转发前先解析并执行操作指令 ★★
    if (isChat && requestBodyStr.isNotBlank()) {
        val requestJson = try { proxyJson.parseToJsonElement(requestBodyStr).jsonObject } catch (_: Exception) { null }
        var modelId = requestJson?.get("model")?.jsonPrimitive?.content
        val stream = requestJson?.get("stream")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false

        if (modelId == "qtai-sj" || GatewayForegroundService.isContinuousChat()) {
            // 连续对话模式：所有消息走綦小桐大脑
            // 从 messages 中提取用户最后一句指令
            var userMsg = try {
                val msgs = requestJson?.get("messages")?.jsonArray
                if (msgs != null && msgs.isNotEmpty()) {
                    val lastUserMsg = msgs.lastOrNull {
                        it?.jsonObject?.get("role")?.jsonPrimitive?.content == "user"
                    }?.jsonObject
                    extractTextContent(lastUserMsg?.get("content"))
                } else ""
            } catch (_: Exception) { "" }

            if (userMsg.isNotBlank()) {
                // ★★★ 群聊模式：不喊前缀也能用，直接走群聊引擎 ★★★
                if (GroupChatManager.isEnabled()) {
                    GatewayScheduler.recordModelUsage("qtai-sj")
                    val groupChatResult = GroupChatManager.executeGroupChat(database, userMsg)
                    val groupStream = requestJson?.get("stream")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
                    if (groupStream) {
                        val chunkId = "chatcmpl-group-${UUID.randomUUID().toString().take(8)}"
                        val created = System.currentTimeMillis() / 1000
                        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                            val roleChunk = proxyJson.encodeToString(buildJsonObject {
                                put("id", JsonPrimitive(chunkId))
                                put("object", JsonPrimitive("chat.completion.chunk"))
                                put("created", JsonPrimitive(created))
                                put("model", JsonPrimitive("qtai-sj"))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("index", JsonPrimitive(0))
                                    put("delta", buildJsonObject { put("role", JsonPrimitive("assistant")) })
                                    put("finish_reason", JsonNull)
                                })))
                            })
                            writeFully(("data: $roleChunk\n\n").toByteArray())
                            val contentChunk = proxyJson.encodeToString(buildJsonObject {
                                put("id", JsonPrimitive(chunkId))
                                put("object", JsonPrimitive("chat.completion.chunk"))
                                put("created", JsonPrimitive(created))
                                put("model", JsonPrimitive("qtai-sj"))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("index", JsonPrimitive(0))
                                    put("delta", buildJsonObject { put("content", JsonPrimitive(groupChatResult)) })
                                    put("finish_reason", JsonNull)
                                })))
                            })
                            writeFully(("data: $contentChunk\n\n").toByteArray())
                            val stopChunk = proxyJson.encodeToString(buildJsonObject {
                                put("id", JsonPrimitive(chunkId))
                                put("object", JsonPrimitive("chat.completion.chunk"))
                                put("created", JsonPrimitive(created))
                                put("model", JsonPrimitive("qtai-sj"))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("index", JsonPrimitive(0))
                                    put("delta", buildJsonObject {})
                                    put("finish_reason", JsonPrimitive("stop"))
                                })))
                            })
                            writeFully(("data: $stopChunk\n\n").toByteArray())
                            writeFully("data: [DONE]\n\n".toByteArray())
                        }
                    } else {
                        val groupResp = buildJsonObject {
                            put("id", JsonPrimitive("chatcmpl-group-${UUID.randomUUID().toString().take(8)}"))
                            put("object", JsonPrimitive("chat.completion"))
                            put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                            put("model", JsonPrimitive("qtai-sj"))
                            put("choices", JsonArray(listOf(buildJsonObject {
                                put("index", JsonPrimitive(0))
                                put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(groupChatResult)) })
                                put("finish_reason", JsonPrimitive("stop"))
                            })))
                            put("usage", buildJsonObject {
                                put("prompt_tokens", JsonPrimitive(userMsg.length / 4))
                                put("completion_tokens", JsonPrimitive(groupChatResult.length / 4))
                                put("total_tokens", JsonPrimitive((userMsg.length + groupChatResult.length) / 4))
                            })
                        }
                        call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = groupResp.toString())
                    }
                    logAccess(call, "qtai-sj", 200, System.currentTimeMillis() - startMs)
                    return
                }

                // ★★ 必须前缀才解析指令：固定前缀(綦小桐/qtai-sj/XiaoTong) + 自定义人格名称 ★★
                val customName = GatewayForegroundService.getQtaiSjName()
                val namePattern = if (customName.isNotBlank()) "綦小桐|qtai-sj|xiaotong|${Regex.escape(customName)}" else "綦小桐|qtai-sj|xiaotong"
                val prefixMatch = Regex("^($namePattern)[\\s,，:：]*(.+)$", RegexOption.IGNORE_CASE).find(userMsg.trim())
                val actualCmd = prefixMatch?.groupValues?.get(2)?.trim() ?: ""

                if (actualCmd.isNotBlank()) {
                    // ★★★ v3.8.7：大脑调度版 — 有脑子直接跳过硬匹配 ★★★
                    val brainModelIdForCmd = GatewayForegroundService.getQtaiSjBrain()
                    val brainModelForCmd = if (brainModelIdForCmd.isNotBlank()) database.aiModelDao().getEnabledModelsList().findByRouteKey(brainModelIdForCmd)?.takeIf { it.isEnabled } else null
                    val brainProviderForCmd = if (brainModelForCmd != null) database.providerDao().getProviderById(brainModelForCmd.providerId) else null
                    if (brainModelForCmd != null && brainProviderForCmd != null && brainProviderForCmd.isEnabled) {
                        // ★ 有脑子 → 替换userMsg，直接进大脑理解，跳过旧式硬匹配 ★
                        userMsg = actualCmd
                        GatewayForegroundService.addDebugLog(" 大脑调度: $actualCmd")
                    } else {
                        // ★ 没有脑子 → 旧式硬指令匹配（兼容） ★
                        val actions = ToolExecutor.parseCommand(actualCmd)
                        if (actions.isNotEmpty()) {
                        // ★★★ qtai-sj工具指令统计：模型名（不覆盖通知栏真实模型名）★★★
                        GatewayScheduler.recordModelUsage("qtai-sj")
                        val results = actions.map { action ->
                            ToolExecutor.execute(action, null)
                        }.joinToString("\n")

                        // ★★ 流式返回（模拟SSE）★★
                        if (stream) {
                            val chunkId = "chatcmpl-tool-${UUID.randomUUID().toString().take(8)}"
                            val created = System.currentTimeMillis() / 1000
                            call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                                val roleChunk = proxyJson.encodeToString(buildJsonObject {
                                    put("id", JsonPrimitive(chunkId))
                                    put("object", JsonPrimitive("chat.completion.chunk"))
                                    put("created", JsonPrimitive(created))
                                    put("model", JsonPrimitive("qtai-sj"))
                                    put("choices", JsonArray(listOf(buildJsonObject {
                                        put("index", JsonPrimitive(0))
                                        put("delta", buildJsonObject { put("role", JsonPrimitive("assistant")) })
                                        put("finish_reason", JsonNull)
                                    })))
                                })
                                writeFully(("data: $roleChunk\n\n").toByteArray())
                                // ★★ 一次性输出全部结果，不再逐字delay ★★
                                val contentChunk = proxyJson.encodeToString(buildJsonObject {
                                    put("id", JsonPrimitive(chunkId))
                                    put("object", JsonPrimitive("chat.completion.chunk"))
                                    put("created", JsonPrimitive(created))
                                    put("model", JsonPrimitive("qtai-sj"))
                                    put("choices", JsonArray(listOf(buildJsonObject {
                                        put("index", JsonPrimitive(0))
                                        put("delta", buildJsonObject { put("content", JsonPrimitive(results)) })
                                        put("finish_reason", JsonNull)
                                    })))
                                })
                                writeFully(("data: $contentChunk\n\n").toByteArray())
                                val stopChunk = proxyJson.encodeToString(buildJsonObject {
                                    put("id", JsonPrimitive(chunkId))
                                    put("object", JsonPrimitive("chat.completion.chunk"))
                                    put("created", JsonPrimitive(created))
                                    put("model", JsonPrimitive("qtai-sj"))
                                    put("choices", JsonArray(listOf(buildJsonObject {
                                        put("index", JsonPrimitive(0))
                                        put("delta", buildJsonObject {})
                                        put("finish_reason", JsonPrimitive("stop"))
                                    })))
                                })
                                writeFully(("data: $stopChunk\n\n").toByteArray())
                                writeFully("data: [DONE]\n\n".toByteArray())
                            }
                        } else {
                            val toolResponse = buildJsonObject {
                                put("id", JsonPrimitive("chatcmpl-tool-${UUID.randomUUID().toString().take(8)}"))
                                put("object", JsonPrimitive("chat.completion"))
                                put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                                put("model", JsonPrimitive("qtai-sj"))
                                put("choices", JsonArray(listOf(buildJsonObject {
                                    put("index", JsonPrimitive(0))
                                    put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(results)) })
                                    put("finish_reason", JsonPrimitive("stop"))
                                })))
                                put("usage", buildJsonObject {
                                    put("prompt_tokens", JsonPrimitive(userMsg.length / 4))
                                    put("completion_tokens", JsonPrimitive(results.length / 4))
                                    put("total_tokens", JsonPrimitive((userMsg.length + results.length) / 4))
                                })
                            }
                            call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = toolResponse.toString())
                        }
                        logAccess(call, "qtai-sj", 200, System.currentTimeMillis() - startMs)
                        return
                        }
                    }

                    // ★★ 硬指令未命中 → 用脑子模型理解自然语言 ★★
val brainModelId = GatewayForegroundService.getQtaiSjBrain()
if (brainModelId.isNotBlank()) {
    val brainModel = database.aiModelDao().getEnabledModelsList().findByRouteKey(brainModelId)?.takeIf { it.isEnabled }
    val brainProvider = if (brainModel != null) database.providerDao().getProviderById(brainModel.providerId) else null

    if (brainModel != null && brainProvider != null && brainProvider.isEnabled) {
        // ★★★ 群聊模式：如果开启则走群聊引擎 ★★★
        if (GroupChatManager.isEnabled()) {
            GatewayScheduler.recordModelUsage(brainModelId)
            val groupChatResult = GroupChatManager.executeGroupChat(database, userMsg)
            val stream = requestJson?.get("stream")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false
            if (stream) {
                val chunkId = "chatcmpl-group-${UUID.randomUUID().toString().take(8)}"
                val created = System.currentTimeMillis() / 1000
                call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                    val roleChunk = proxyJson.encodeToString(buildJsonObject {
                        put("id", JsonPrimitive(chunkId))
                        put("object", JsonPrimitive("chat.completion.chunk"))
                        put("created", JsonPrimitive(created))
                        put("model", JsonPrimitive("qtai-sj"))
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("index", JsonPrimitive(0))
                            put("delta", buildJsonObject { put("role", JsonPrimitive("assistant")) })
                            put("finish_reason", JsonNull)
                        })))
                    })
                    writeFully(("data: $roleChunk\n\n").toByteArray())
                    val contentChunk = proxyJson.encodeToString(buildJsonObject {
                        put("id", JsonPrimitive(chunkId))
                        put("object", JsonPrimitive("chat.completion.chunk"))
                        put("created", JsonPrimitive(created))
                        put("model", JsonPrimitive("qtai-sj"))
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("index", JsonPrimitive(0))
                            put("delta", buildJsonObject { put("content", JsonPrimitive(groupChatResult)) })
                            put("finish_reason", JsonNull)
                        })))
                    })
                    writeFully(("data: $contentChunk\n\n").toByteArray())
                    val stopChunk = proxyJson.encodeToString(buildJsonObject {
                        put("id", JsonPrimitive(chunkId))
                        put("object", JsonPrimitive("chat.completion.chunk"))
                        put("created", JsonPrimitive(created))
                        put("model", JsonPrimitive("qtai-sj"))
                        put("choices", JsonArray(listOf(buildJsonObject {
                            put("index", JsonPrimitive(0))
                            put("delta", buildJsonObject {})
                            put("finish_reason", JsonPrimitive("stop"))
                        })))
                    })
                    writeFully(("data: $stopChunk\n\n").toByteArray())
                    writeFully("data: [DONE]\n\n".toByteArray())
                }
            } else {
                val resp = buildJsonObject {
                    put("id", JsonPrimitive("chatcmpl-group-${UUID.randomUUID().toString().take(8)}"))
                    put("object", JsonPrimitive("chat.completion"))
                    put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                    put("model", JsonPrimitive("qtai-sj"))
                    put("choices", JsonArray(listOf(buildJsonObject {
                        put("index", JsonPrimitive(0))
                        put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(groupChatResult)) })
                        put("finish_reason", JsonPrimitive("stop"))
                    })))
                    put("usage", buildJsonObject {
                        put("prompt_tokens", JsonPrimitive(userMsg.length / 4))
                        put("completion_tokens", JsonPrimitive(groupChatResult.length / 4))
                        put("total_tokens", JsonPrimitive((userMsg.length + groupChatResult.length) / 4))
                    })
                }
                call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = resp.toString())
            }
            logAccess(call, "qtai-sj", 200, System.currentTimeMillis() - startMs)
            return
        }
// ★★★ qtai-sj统计：记录使用（不覆盖activeNodeName，保持用户选的真实模型）★★★
            GatewayScheduler.recordModelUsage(brainModelId)
        // ★ 用脑子模型分析用户意图（带排行榜+模型能力标记）★★
        val rankingInfo = if (GatewayScheduler.pipelineSortedModelKeys.isNotEmpty()) {
            "当前测速排行（按速度排序）：\n" + GatewayScheduler.pipelineSortedModelKeys.mapIndexed { i, id ->
                val m = database.aiModelDao().getEnabledModelsList().findByRouteKey(id)
                val displayName = m?.customAlias?.takeIf { it.isNotBlank() } ?: m?.displayName ?: ModelRouteKey.display(id)
                val caps = if (m != null) ModelCapabilityManager.getCapabilities(m.modelId) else Triple(false, false, false)
                val tags = buildString {
                    if (caps.first) append("[工具]")
                    if (caps.second) append("[视觉]")
                    if (caps.third) append("[图像]")
                    if (isEmpty()) append("[文本]")
                }
                "  #${i + 1} · ${ModelRouteKey.display(id)} · $displayName $tags"
            }.joinToString("\n")
        } else {
            val allEnabled = database.aiModelDao().getEnabledModelsList()
            if (allEnabled.isEmpty()) "暂无可用模型，请先添加服务商"
            else "当前可用模型（未测速）：\n" + allEnabled.mapIndexed { i, m ->
                val caps = ModelCapabilityManager.getCapabilities(m.modelId)
                val tags = buildString {
                    if (caps.first) append("[工具]")
                    if (caps.second) append("[视觉]")
                    if (caps.third) append("[图像]")
                    if (isEmpty()) append("[文本]")
                }
                "  ${i+1}. ${m.modelId} (${m.displayName}) $tags"
            }.joinToString("\n")
        }
                            val brainPrompt = """你叫${customName.ifBlank { "綦小桐" }}，是綦桐AI网关的智能助手。你拥有完整的思考能力和网关控制能力。

${BrainMemoryManager.buildPersonaPrompt()}

你可以做以下事情：
1. **智能聊天** — 像真人一样自由对话，理解用户的意图
2. **控制网关** — 切换模型、查状态、测速、开关故障转移等
3. **推荐模型** — 根据用户需求推荐最合适的模型

当前可用模型排行：
$rankingInfo

当前活动模型：${GatewayForegroundService.activeNodeName.ifBlank { "无" }}

能力标记：[图像]图片生成 [工具]工具调用 [视觉]视觉识别 [文本]纯文本聊天

${SkillRegistry.buildSkillPrompt()}

注意：
- 你使用自然语言理解用户的意图，然后从技能池中选择最合适的技能来执行
- 用户永远不需要知道编码数字，完全由你决定
- 同一件事用户有多种说法，你都能理解并命中对应编码
- 在回复末尾加上【指令:编码】来执行技能（这只是你内部调用的标记，用户看不到！）
- 你的回复直接就是给用户的自然语言回答，不要暴露任何编码、指令标记
- 如果用户只是聊天/问问题，不需要执行任何技能，直接回复即可
- 如果用户明确要求操作（如切换模型、查状态等），先理解语义，再调用对应编码
- 例如：用户说"查排行" 你回复"当前排行是这样的：1.xxx 2.xxx" 同时末尾加【指令:600002】

记住：你是${customName.ifBlank { "綦小桐" }}，要有自己的思考和个性，像真人一样回复用户。"""+ ThinkingConfigManager.buildThinkingPrompt()
                            // ★★ 思考阶段：预测预热下一模型连接（切换零感知）★★
                            try {
                                val curGw = GatewayForegroundService.currentGatewayService
                                if (curGw != null) {
                                    GatewayForegroundService.notifyThinkingStarted(curGw, brainModel.modelId, brainProvider.id, "brain")
                                }
                            } catch (_: Exception) { }
                            val brainBody = """"{"model":"${brainModel.modelId}","messages":[{"role":"system","content":${proxyJson.encodeToString(JsonPrimitive(brainPrompt))}},{"role":"user","content":${proxyJson.encodeToString(JsonPrimitive(userMsg))}}],"max_tokens":500,"stream":${stream},"temperature":0.7}"""

                            try {
                                val brainClient = UpstreamClient.getDirectClient()
                                val brainReq = okhttp3.Request.Builder()
                                    .url("${brainProvider.resolvedBaseUrl.trimEnd('/')}" + (brainProvider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"))
                                    .post(brainBody.toByteArray().toRequestBody(DEFAULT_CT))
                                    .apply { if (!brainProvider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${brainProvider.apiKey}") }
                                    .build()
                                 val brainResp = withContext(Dispatchers.IO) { brainClient.newCall(brainReq).execute() }

                                 // ★★★ 修复大脑流式：stream=true时正确读取SSE流 ★★★
                                var brainBodyStr = ""
                                var brainJson: kotlinx.serialization.json.JsonObject? = null
                                var brainContent = if (stream) {
                                    val bodyBytes = brainResp.body?.bytes() ?: byteArrayOf()
                                    brainResp.close()
                                    val sseText = bodyBytes.decodeToString()
                                    brainBodyStr = sseText
                                    val contentBuilder = StringBuilder()
                                    for (line in sseText.lines()) {
                                        if (line.startsWith("data: ") && line != "data: [DONE]") {
                                            val jsonStr = line.removePrefix("data: ")
                                            try {
                                                val chunk = proxyJson.parseToJsonElement(jsonStr).jsonObject
                                                val choices = chunk["choices"]?.jsonArray
                                                val first = choices?.firstOrNull()?.jsonObject
                                                val delta = first?.get("delta")?.jsonObject
                                                val content = delta?.get("content")?.jsonPrimitive?.content
                                                if (content != null) contentBuilder.append(content)
                                                // 尝试提取最后一个chunk中的usage
                                                val usage = chunk["usage"]?.jsonObject
                                                if (usage != null) brainJson = chunk
                                            } catch (_: Exception) {}
                                        }
                                    }
                                    contentBuilder.toString()
                                } else {
                                    val bodyStr = brainResp.body?.string() ?: "{}"
                                    brainResp.close()
                                    brainBodyStr = bodyStr
                                    brainJson = try { proxyJson.parseToJsonElement(bodyStr).jsonObject } catch (_: Exception) { null }
                                    brainJson?.get("choices")?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content ?: ""
                                }

// ★★★ qtai-sj脑子路径统计：解析usage+下载流量+记忆 ★★★
val brainUsage = brainJson?.get("usage")?.jsonObject
val promptTokens = brainUsage?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0
val completionTokens = brainUsage?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0
if (promptTokens > 0) GatewayForegroundService.tokenPromptInput += promptTokens
if (completionTokens > 0) GatewayForegroundService.tokenCompletionOutput += completionTokens
val brainRespBytes = brainBodyStr.toByteArray(Charsets.UTF_8)
GatewayForegroundService.trafficDownloadBytes.addAndGet(brainRespBytes.size.toLong())
GatewayForegroundService.totalDownloadBytes.addAndGet(brainRespBytes.size.toLong())
GatewayForegroundService.addLiveSession(LiveSession(
    modelName = brainModelId,
    requestPreview = userMsg.take(30),
    status = MessageMark.WARN + "回复",
    responsePreview = brainContent.take(30),
    timestamp = System.currentTimeMillis()
))
// 同步写BrainMemoryManager记忆
if (BrainMemoryManager.getConfig().enabled && userMsg.isNotBlank() && brainContent.isNotBlank()) {
    BrainMemoryManager.addMemory(content = "用户: $userMsg", title = userMsg.take(40))
    BrainMemoryManager.addMemory(content = "AI: $brainContent", title = brainContent.take(40))
}

// ★★ 解析脑子回复中是否有技能编码并执行（支持带参数）★★
val skillCodeParams = ToolExecutor.extractSkillCodesWithParams(brainContent)
if (skillCodeParams.isNotEmpty()) {
    // ★ 先剥离大脑回复中的【指令:xxx】标记（只对用户说自然语言）
    val cleanBrain = brainContent.replace(Regex("【指令:\\d{6}(?::[^】]+)?】"), "").trim()

    val skillResults = StringBuilder()
    skillCodeParams.forEach { (code, param) ->
        val skill = SkillRegistry.getSkillByCode(code)
        val result = ToolExecutor.executeByCode(code, param, null)
        GatewayForegroundService.addDebugLog(" 执行技能 ${skill?.name ?: code}: param=$param  $result")
        if (result.isNotBlank()) {
            skillResults.append("\n").append(result)
        }
    }
    GatewayForegroundService.addDebugLog(" 技能执行完成: ${skillCodeParams.size}个")
    // ★ 用自然语言结果替换，不暴露任何编码！
    brainContent = if (skillResults.isNotBlank()) {
        // 如果大脑已经有自然语言回复了，把结果附加在后面
        // 如果大脑只是输出编码没说话，结果就是回复
        "$cleanBrain\n\n$skillResults"
    } else {
        cleanBrain
    }
} else if (actualCmd.isNotBlank()) {
    // ★ 大脑没输出编码 → 兜底：用actualCmd走旧式硬指令匹配（兼容）
    val fallbackActions = ToolExecutor.parseCommand(actualCmd)
    if (fallbackActions.isNotEmpty()) {
        GatewayForegroundService.addDebugLog(" 大脑未输出技能编码，fallback硬指令: $actualCmd")
        val fallbackResults = fallbackActions.map { action ->
            ToolExecutor.execute(action, null)
        }.joinToString("\n")
        brainContent += "\n\n$fallbackResults"
    }
}

// ★ 解析脑子返回的响应（直接输出脑子回复，不透传） ★
if (brainContent.isNotBlank()) {
    if (stream) {
                                        val chunkId = "chatcmpl-brain-${UUID.randomUUID().toString().take(8)}"
                                        val created = System.currentTimeMillis() / 1000
                                        call.respondBytesWriter(contentType = ContentType.Text.EventStream) {
                                            val roleChunk = proxyJson.encodeToString(buildJsonObject {
                                                put("id", JsonPrimitive(chunkId))
                                                put("object", JsonPrimitive("chat.completion.chunk"))
                                                put("created", JsonPrimitive(created))
                                                put("model", JsonPrimitive("qtai-sj"))
                                                put("choices", JsonArray(listOf(buildJsonObject {
                                                    put("index", JsonPrimitive(0))
                                                    put("delta", buildJsonObject { put("role", JsonPrimitive("assistant")) })
                                                    put("finish_reason", JsonNull)
                                                })))
                                            })
                                            writeFully(("data: $roleChunk\n\n").toByteArray())
                                            val contentChunk = proxyJson.encodeToString(buildJsonObject {
                                                put("id", JsonPrimitive(chunkId))
                                                put("object", JsonPrimitive("chat.completion.chunk"))
                                                put("created", JsonPrimitive(created))
                                                put("model", JsonPrimitive("qtai-sj"))
                                                put("choices", JsonArray(listOf(buildJsonObject {
                                                    put("index", JsonPrimitive(0))
                                                    put("delta", buildJsonObject { put("content", JsonPrimitive(brainContent)) })
                                                    put("finish_reason", JsonNull)
                                                })))
                                            })
                                            writeFully(("data: $contentChunk\n\n").toByteArray())
                                            val stopChunk = proxyJson.encodeToString(buildJsonObject {
                                                put("id", JsonPrimitive(chunkId))
                                                put("object", JsonPrimitive("chat.completion.chunk"))
                                                put("created", JsonPrimitive(created))
                                                put("model", JsonPrimitive("qtai-sj"))
                                                put("choices", JsonArray(listOf(buildJsonObject {
                                                    put("index", JsonPrimitive(0))
                                                    put("delta", buildJsonObject {})
                                                    put("finish_reason", JsonPrimitive("stop"))
                                                })))
                                            })
                                            writeFully(("data: $stopChunk\n\n").toByteArray())
                                            writeFully("data: [DONE]\n\n".toByteArray())
                                        }
                                    } else {
                                        val brainUsage = brainJson?.get("usage")?.jsonObject
                                        val promptTokens = brainUsage?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: (brainPrompt.length / 4)
                                        val completionTokens = brainUsage?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: (brainContent.length / 4)
                                        val totalTokens = brainUsage?.get("total_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: (promptTokens + completionTokens)
                                        val resp = buildJsonObject {
                                            put("id", JsonPrimitive("chatcmpl-brain-${UUID.randomUUID().toString().take(8)}"))
                                            put("object", JsonPrimitive("chat.completion"))
                                            put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                                            put("model", JsonPrimitive("qtai-sj"))
                                            put("choices", JsonArray(listOf(buildJsonObject {
                                                put("index", JsonPrimitive(0))
                                                put("message", buildJsonObject { put("role", JsonPrimitive("assistant")); put("content", JsonPrimitive(brainContent)) })
                                                put("finish_reason", JsonPrimitive("stop"))
                                            })))
                                            put("usage", buildJsonObject {
                                                put("prompt_tokens", JsonPrimitive(promptTokens))
                                                put("completion_tokens", JsonPrimitive(completionTokens))
                                                put("total_tokens", JsonPrimitive(totalTokens))
                                            })
                                        }
                                        call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = resp.toString())
                                    }
                                    return
                                }
                            } catch (_: Exception) {
 // 【刀4+刀8】脑子失败，返回502而不是静默空转
 val errorResp = buildJsonObject {
  put("error", buildJsonObject {
   put("message", JsonPrimitive("脑子模型请求失败，请检查服务商配置或稍后重试"))
   put("type", JsonPrimitive("brain_error"))
  })
 }
 call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = errorResp.toString())
 logAccess(call, "qtai-sj", 502, System.currentTimeMillis() - startMs)
}
                        }
                    }
                }
            }
        }

        // ★★ qtai-sj没有前缀或脑子说chat → 走正常转发：按强制池顺序故障转移 ★★
        if (modelId == "qtai-sj") {
            val allEnabledModels = database.aiModelDao().getEnabledModelsList().filter { it.isEnabled }
            val forced = GatewayForegroundService.getForcedModel()
            // ★ 如果强制模型是qtai-sj（虚拟模型），用上一次切换的模型或排行榜
            val effectiveForced = if (forced == "qtai-sj") GatewayForegroundService.activeNodeName.ifBlank { null } else forced.ifBlank { null }
            // ★ 检测是否有多模态图片内容
            val hasImage = requestJson?.get("messages")?.jsonArray?.any { msg ->
                try {
                    val content = msg?.jsonObject?.get("content")
                    content is JsonArray && content.any { part ->
                        part?.jsonObject?.get("type")?.jsonPrimitive?.content == "image_url"
                    }
                } catch (_: Exception) { false }
            } ?: false

            // ★★★ 构建故障转移候选列表：优先整个强制池（按顺序），池空则用当前模型+排行榜 ★★★
            val forcedPoolKeys: List<String> = if (!effectiveForced.isNullOrBlank()) {
                GatewayForegroundService.getForcedPool().ifEmpty { listOfNotNull(effectiveForced) }
            } else emptyList()
            val attemptModels: List<AiModel> = if (forcedPoolKeys.isNotEmpty()) {
                forcedPoolKeys.mapNotNull { allEnabledModels.findByRouteKey(it) }.ifEmpty {
                    // 池内模型都失效，回退到当前模型 + 排行榜
                    listOfNotNull(
                        if (!effectiveForced.isNullOrBlank()) allEnabledModels.findByRouteKey(effectiveForced!!) else allEnabledModels.firstOrNull()
                    ) + GatewayScheduler.pipelineSortedModelKeys.mapNotNull { allEnabledModels.findByRouteKey(it) }
                }
            } else {
                // 多模态优先视觉模型
                val vision = if (hasImage) {
                    allEnabledModels.firstOrNull { ModelCapabilityManager.getCapabilities(it.modelId).second }
                } else null
                listOfNotNull(
                    vision ?: allEnabledModels.findByRouteKey(GatewayForegroundService.activeNodeName) ?: allEnabledModels.firstOrNull()
                ) + GatewayScheduler.pipelineSortedModelKeys.mapNotNull { allEnabledModels.findByRouteKey(it) }.filter { it.routeKey != (vision ?: allEnabledModels.findByRouteKey(GatewayForegroundService.activeNodeName))?.routeKey }
            }

            // ★★★ 故障转移循环：按池顺序逐个尝试，成功即返回 ★★★
            var lastErr: String? = null
            for ((idx, targetModel) in attemptModels.distinctBy { it.routeKey }.withIndex()) {
                val provider = database.providerDao().getProviderById(targetModel.providerId)
                if (provider == null || !provider.isEnabled) continue
                try {
                    // ★★ 通知栏同步模型名（仅当变化时更新，避免通知栏闪烁）★★
                    if (GatewayForegroundService.activeNodeName != targetModel.modelId) {
                        GatewayForegroundService.activeNodeName = targetModel.modelId
                        GatewayForegroundService.activeNodeProviderId = targetModel.providerId
                    }
                    // ★★ 设置 modelId/providerId 属性，确保 token 统计能正确记录 ★★
                    call.attributes.put(MODEL_ID_KEY, targetModel.modelId)
                    call.attributes.put(PROVIDER_ID_KEY, targetModel.providerId)
                    // ★★ 透传：修正参数 + 替换model字段（不注入人格，透传就是透传）★★
                    val modifiedBody = sanitizeRequestBody(requestBodyStr).replaceFirst(Regex("\"model\"\\s*:\\s*\"[^\"]+\""), "\"model\":\"${targetModel.modelId}\"")
                    val modifiedBytes = modifiedBody.toByteArray()
                    val useProxy = targetModel.useProxy

                    if (stream) {
                        pipeStreamResponse(call, provider, modifiedBytes, "/v1/$effectivePath", targetModel.modelId, targetModel.providerId, database, useProxy)
                    } else {
                        pipeNormalResponse(call, provider, modifiedBytes, "/v1/$effectivePath", database, useProxy)
                    }
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, true)
                    GatewayScheduler.recordModelUsage(targetModel.modelId, targetModel.providerId)
                    GatewayForegroundService.addDebugLog(if (idx == 0) " qtai-sj透传  ${targetModel.modelId}" else " qtai-sj故障转移#${idx}  ${targetModel.modelId}")
                    return
                } catch (e: Exception) {
                    lastErr = "${targetModel.modelId}: ${e.message}"
                    GatewayScheduler.recordModelResult(targetModel.modelId, targetModel.providerId, false)
                    synchronized(GatewayScheduler.healthCache) { GatewayScheduler.healthCache[targetModel.routeKey] = GatewayScheduler.ModelHealth(targetModel.modelId, targetModel.providerId, Long.MAX_VALUE, System.currentTimeMillis(), false) }
                    if (GatewayForegroundService.getDebugMode()) GatewayForegroundService.addDebugLog(" qtai-sj ${targetModel.modelId}: ${e.message?.take(60)}")
                }
            }

            // ★★★ 所有模型都不可用，返回错误而非静默 ★★★
            val noModelResp = buildJsonObject {
                put("error", buildJsonObject {
                    put("message", JsonPrimitive("qtai-sj无前缀转发失败：${if (lastErr != null) "最后错误 $lastErr" else "没有可用的已启用模型"}"))
                    put("type", JsonPrimitive("no_available_model"))
                })
            }
            call.respondText(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), text = noModelResp.toString())
            logAccess(call, "qtai-sj", 503, System.currentTimeMillis() - startMs)
            return
        }
    }

    if (isChat && requestBodyStr.isNotBlank()) {
        val requestJson = try { proxyJson.parseToJsonElement(requestBodyStr).jsonObject } catch (_: Exception) { null }
        var modelId = requestJson?.get("model")?.jsonPrimitive?.content
        val stream = requestJson?.get("stream")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false

        if (modelId != null) {
            // ★★ 多模态支持：检测图片并自动切换视觉模型 ★★
            val hasImage = requestJson?.get("messages")?.jsonArray?.any { msg ->
                try {
                    val content = msg?.jsonObject?.get("content")
                    content is kotlinx.serialization.json.JsonArray && content.any { part ->
                        part?.jsonObject?.get("type")?.jsonPrimitive?.content == "image_url"
                    }
                } catch (_: Exception) { false }
            } ?: false
            // ★ 如果请求含图片但目标模型不支持视觉 → 就地切换为视觉模型 ★
            val effectiveModelId = if (hasImage && modelId != "qtai-sj") {
                val allModels = database.aiModelDao().getEnabledModelsList().filter { it.isEnabled }
                val visionModel = allModels.firstOrNull { ModelCapabilityManager.getCapabilities(it.modelId).second }
                    ?: allModels.firstNotNullOfOrNull { m ->
                        GatewayScheduler.pipelineSortedModelKeys.firstNotNullOfOrNull { id ->
                            allModels.findByRouteKey(id)?.takeIf { ModelCapabilityManager.getCapabilities(it.modelId).second }
                        }
                    }
                if (visionModel != null && modelId != visionModel.modelId) {
                    // 记录切换日志，继续用原始modelId发起请求（用户选的）
                    // 但在转发时会自动替换model字段
                    // ★★ 通知栏同步模型名（仅当变化时更新，避免通知栏闪烁）★★
                    if (GatewayForegroundService.activeNodeName != visionModel.modelId) {
                        GatewayForegroundService.activeNodeName = visionModel.modelId
                        GatewayForegroundService.activeNodeProviderId = visionModel.providerId
                    }
                    GatewayForegroundService.addDebugLog(" 图片检测自动切视觉: $modelId  ${visionModel.modelId}")
                    visionModel.modelId
                } else modelId
            } else modelId
            modelId = effectiveModelId
            // ★ 如果model被覆盖（多模态切换），同步修改请求体中的model字段 ★
            val finalRequestBodyStr = if (modelId != (requestJson?.get("model")?.jsonPrimitive?.content ?: "")) {
                requestBodyStr.replace(Regex("\"model\":\".*?\""), "\"model\":\"${modelId}\"")
            } else requestBodyStr
            val finalRawBytes = finalRequestBodyStr.toByteArray()
            val autoFailover = GatewayForegroundService.getAutoFailover()

            // 已移除 refreshHealthCache — 每次请求都触发健康检查会导致模型一直在跑
            val allEnabled = database.aiModelDao().getEnabledModelsList().filter { it.isEnabled }
 val attemptModels: List<AiModel> = if (allEnabled.isNotEmpty()) {
                    // ★★ 先构建强制故障池（人工多选，顺序=切换优先级）★★
                    val forcedModelId = GatewayForegroundService.getForcedModel()
                    val forcedPool: List<AiModel> = if (forcedModelId.isNotBlank()) {
                        val pool = GatewayForegroundService.getForcedPool().ifEmpty { listOf(forcedModelId) }
                        pool.mapNotNull { allEnabled.findByRouteKey(it) }
                    } else emptyList()

                    if (modelId == "qtai-sj") {
                        // ★★ 自动化切换 (qtai-sj) ★★
                        val qtaiSjEnabled = GatewayForegroundService.getQtaiSjEnabled()
                        if (!qtaiSjEnabled) {
                            // qtai-sj 已禁用，返回空列表
                            emptyList()
                        } else if (forcedPool.isNotEmpty()) {
                            // ★★★ 强制故障多转移：用整个池（人工多选），第一个优先，崩溃后自动切池内下一个可用 ★★★
                            forcedPool
                        } else if (GatewayScheduler.pipelineSortedModelKeys.isEmpty()) {
                            // 无测速数据时，智能排序
                            GatewayScheduler.smartSort(allEnabled).ifEmpty { allEnabled }
                        } else {
                            // ★★ 使用智能排序 ★★
                            GatewayScheduler.smartSort(allEnabled).ifEmpty { allEnabled }
                        }
                    } else if (forcedPool.isNotEmpty()) {
                        // ★★ 具体模型ID + 已配置强制池：请求模型置首，其余按池顺序作故障切换候选 ★★
                        val primary = allEnabled.find { it.modelId == modelId }
                        (listOfNotNull(primary) + forcedPool.filter { it.routeKey != primary?.routeKey }).distinctBy { it.routeKey }
                    } else if (autoFailover) {
                    // ★★ 其他模型 + 故障转移开启：用户权威模式
                    val primary = allEnabled.find { it.modelId == modelId }
                    val sessionKey = getSessionKey(call)
                    val lastGoodModel = sessionModelCache[sessionKey]

                    val pipelineSorted = if (GatewayScheduler.pipelineSortedModelKeys.isNotEmpty()) {
                        allEnabled.orderedByRouteKeys(GatewayScheduler.pipelineSortedModelKeys)
                    } else {
                        allEnabled
                    }
                    val ordered = (listOfNotNull(primary) + pipelineSorted.filter { it.routeKey != primary?.routeKey }).distinctBy { it.routeKey }

                    if (lastGoodModel != null && lastGoodModel != modelId && ordered.count { it.modelId == lastGoodModel } == 1) {
                        val rest = ordered.filter { it.modelId != lastGoodModel }
                        listOfNotNull(primary) + listOfNotNull(ordered.filter { it.modelId == lastGoodModel }.singleOrNull()) + rest.filter { it.modelId != modelId }
                    } else {
                        ordered
                    }
                } else {
                    listOfNotNull(allEnabled.find { it.modelId == modelId })
                }
            } else {
                emptyList()
            }

            var lastError: String? = null
            var failCount = 0

            // ★★ 请求一来就创建实时会话（歌词式）★★
            val rawModelName = requestJson?.get("model")?.jsonPrimitive?.content ?: "unknown"
            // 提取用户消息（普通人能看懂）
            val userMsg = try {
                val msgs = requestJson?.get("messages")?.jsonArray
                if (msgs != null && msgs.isNotEmpty()) {
                    val lastUser = msgs.lastOrNull {
                        it?.jsonObject?.get("role")?.jsonPrimitive?.content == "user"
                    }
                    lastUser?.jsonObject?.get("content")?.jsonPrimitive?.content?.take(40) ?: ""
                } else ""
            } catch (_: Exception) { "" }
            val displayPreview = if (userMsg.isNotBlank()) userMsg else requestBodyStr.take(30).replace("\n", " ").trim()
            val session = LiveSession(
                modelName = rawModelName,
                requestPreview = displayPreview,
                status = MessageMark.WARN + "发送",
                responsePreview = ""
            )
            GatewayForegroundService.addLiveSession(session)

            // ★★ 只试第一个模型，不通才走排行榜后续 ★★
            if (attemptModels.isNotEmpty()) {
            val primaryModel = attemptModels.first()
            val provider = database.providerDao().getProviderById(primaryModel.providerId)
            if (provider != null && provider.isEnabled) {
                try {
                    call.attributes.put(MODEL_ID_KEY, primaryModel.modelId)
                    call.attributes.put(PROVIDER_ID_KEY, primaryModel.providerId)
                    // ★★ 通知栏同步模型名（仅当变化时更新，避免通知栏闪烁）★★
                    if (GatewayForegroundService.activeNodeName != primaryModel.modelId) {
                        GatewayForegroundService.activeNodeName = primaryModel.modelId
                        GatewayForegroundService.activeNodeProviderId = primaryModel.providerId
                    }
                    GatewayScheduler.recordModelUsage(primaryModel.modelId, primaryModel.providerId)
                    val useProxy = primaryModel.useProxy

                    val sanitizedBody = sanitizeRequestBody(finalRequestBodyStr)
                    // ★★ 无前缀模式：不注入人格/记忆/技能，纯透传 ★★
                    val bodyWithPersona = sanitizedBody
                    // ★★ qtai-sj 替换模型ID ★★
                    val modifiedBody = if (modelId == "qtai-sj" || (autoFailover && primaryModel.modelId != modelId)) {
                        bodyWithPersona.replaceFirst(Regex("\"model\"\\s*:\\s*\"[^\"]+\""), "\"model\":\"${primaryModel.modelId}\"")
                    } else bodyWithPersona
                    val modifiedBytes = modifiedBody.toByteArray()

                    if (stream) {
                        pipeStreamResponse(call, provider, modifiedBytes, "/v1/$effectivePath", primaryModel.modelId, primaryModel.providerId, database, useProxy)
                    } else {
                        pipeNormalResponse(call, provider, modifiedBytes, "/v1/$effectivePath", database, useProxy)
                    }

                    recordSessionModel(call, primaryModel.modelId)
                    GatewayScheduler.recordModelResult(primaryModel.modelId, primaryModel.providerId, true)
                    GatewayForegroundService.updateLiveSession(session.id, " 回复", " 成功")
                    return
                } catch (e: Exception) {
                    failCount++
                    lastError = "${primaryModel.modelId}: ${e.message}"
                    synchronized(GatewayScheduler.healthCache) { GatewayScheduler.healthCache[primaryModel.routeKey] = GatewayScheduler.ModelHealth(primaryModel.modelId, primaryModel.providerId, Long.MAX_VALUE, System.currentTimeMillis(), false) }
                    if (GatewayForegroundService.getDebugMode()) GatewayForegroundService.addDebugLog(" ${primaryModel.modelId}: ${e.message?.take(60)}")
                    // 主模型失败，继续尝试后续模型
                }
            }

            // ★★ 主模型失败后，快速遍历后续模型（不预检测，直接转发）★★
            for ((idx, matchedModel) in attemptModels.withIndex()) {
                if (idx == 0) continue // 跳过已经试过的主模型
                if (GatewayForegroundService.getDebugMode()) {
                    GatewayForegroundService.addDebugLog(" 故障转移 #${idx}  ${matchedModel.modelId}")
                }

                if (!matchedModel.isEnabled) continue
                val provider2 = database.providerDao().getProviderById(matchedModel.providerId)
                if (provider2 == null || !provider2.isEnabled) continue

                // ★★ 故障转移：不预检测，直接转发（信任已有测速+健康缓存）★★
                try {
                    call.attributes.put(MODEL_ID_KEY, matchedModel.modelId)
                    call.attributes.put(PROVIDER_ID_KEY, matchedModel.providerId)
                    // ★★ 通知栏同步模型名（仅当变化时更新，避免通知栏闪烁）★★
                    if (GatewayForegroundService.activeNodeName != matchedModel.modelId) {
                        GatewayForegroundService.activeNodeName = matchedModel.modelId
                        GatewayForegroundService.activeNodeProviderId = matchedModel.providerId
                    }
                    GatewayScheduler.recordModelUsage(matchedModel.modelId, matchedModel.providerId)
                    val useProxy = matchedModel.useProxy

                    val sanitizedBody2 = sanitizeRequestBody(requestBodyStr)
                    // ★★ 无前缀模式（故障转移时同样不注入人格/记忆）- 纯透传 ★★
                    val bodyWithPersona2 = sanitizedBody2
                    val modifiedBody2 = if (modelId == "qtai-sj" || (autoFailover && matchedModel.modelId != modelId)) {
                        bodyWithPersona2.replaceFirst(Regex("\"model\"\\s*:\\s*\"[^\"]+\""), "\"model\":\"${matchedModel.modelId}\"")
                    } else bodyWithPersona2
                    val modifiedBytes2 = modifiedBody2.toByteArray()

                    if (stream) {
                        pipeStreamResponse(call, provider2, modifiedBytes2, "/v1/$effectivePath", matchedModel.modelId, matchedModel.providerId, database, useProxy)
                    } else {
                        pipeNormalResponse(call, provider2, modifiedBytes2, "/v1/$effectivePath", database, useProxy)
                    }

                    // ★★ 记录会话成功模型
                    recordSessionModel(call, matchedModel.modelId)
                    GatewayScheduler.recordModelResult(matchedModel.modelId, matchedModel.providerId, true)

                    // ★★ 更新会话状态为 📥 回复 ★★
                    GatewayForegroundService.updateLiveSession(session.id, " 回复", " 成功")
                    return
                } catch (e: Exception) {
                    failCount++
                    lastError = "${matchedModel.modelId}: ${e.message}"
                    synchronized(GatewayScheduler.healthCache) { GatewayScheduler.healthCache[matchedModel.routeKey] = GatewayScheduler.ModelHealth(matchedModel.modelId, matchedModel.providerId, Long.MAX_VALUE, System.currentTimeMillis(), false) }
                    GatewayScheduler.recordModelResult(matchedModel.modelId, matchedModel.providerId, false)
                    if (GatewayForegroundService.getDebugMode()) GatewayForegroundService.addDebugLog(" ${matchedModel.modelId}: ${e.message?.take(60)}")
                }
            } //  结束故障转移循环 
            } //  结束 attemptModels 非空判断 
            val errMsg = when {
                modelId == "qtai-sj" && !GatewayForegroundService.getQtaiSjEnabled() -> "自动化切换已禁用，请在模型页面开启"
                modelId == "qtai-sj" && GatewayScheduler.pipelineSortedModelKeys.isEmpty() && allEnabled.isEmpty() -> "暂无可用模型，请先添加服务商并同步模型"
                autoFailover -> "All ${failCount} models failed. Last: $lastError"
                else -> "Model '$modelId' error: $lastError"
            }
            val (status, body) = openAIError(HttpStatusCode.ServiceUnavailable, errMsg, "upstream_error")
            call.respondText(contentType = ContentType.Application.Json, status = status, text = body)
            return
        }
    }

    // 3. 非 chat 请求 → 通用转发（也要根据请求体model找对应服务商）
    val reqModelId = try {
        val j = proxyJson.parseToJsonElement(requestBodyStr).jsonObject
        j["model"]?.jsonPrimitive?.content
    } catch (_: Exception) { null }

    // ★★ 根据模型ID找对应服务商 ★★
    val nonChatProvider = if (!reqModelId.isNullOrBlank()) {
        val matchedModel = database.aiModelDao().getEnabledModelsList().find { it.modelId == reqModelId && it.isEnabled }
        if (matchedModel != null) {
            database.providerDao().getProviderById(matchedModel.providerId)
        } else null
    } else null

    val defaultProvider = nonChatProvider ?: database.providerDao().getAllProvidersList().firstOrNull { it.isEnabled }
    if (defaultProvider == null) {
        val (status, body) = openAIError(HttpStatusCode.BadRequest, "No enabled provider available for model '$reqModelId'.", "provider_error")
        call.respondText(contentType = ContentType.Application.Json, status = status, text = body)
        return
    }
    pipeNormalResponse(call, defaultProvider, rawBytes, "/v1/$effectivePath", database)
}

/**
 * 非流式转发：读取完整上游响应 → 回写客户端
 * ★★ 如果上游返回 4xx/5xx（非成功），抛异常触发故障转移
 */
private suspend fun pipeNormalResponse(
    call: ApplicationCall,
    provider: Provider,
    rawBody: ByteArray,
    path: String,
    database: AppDatabase,
    useProxy: Boolean = true
) {
    try {
        val resolvedUrl = provider.resolvedBaseUrl.trimEnd('/')
        // ★★ 使用服务商自定义 chatPath（如果设置了）★★
        val upstreamPath = if (path.contains("chat/completions") || path.contains("completions")) {
            provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: path
        } else path
        val url = resolvedUrl + upstreamPath
        val pipeStartTime = System.currentTimeMillis()

        val reqBody = rawBody.toRequestBody(DEFAULT_CT)
        // ★★★ v3.18.40 每次尝试用不同的 key 构建请求（多 key 轮转；单 key 时行为与旧版完全一致）★★★
        val requestOfKey: (String) -> okhttp3.Request = { key ->
            okhttp3.Request.Builder()
                .url(url)
                .post(reqBody)
                .apply {
                    if (key.isNotBlank()) header("Authorization", "Bearer $key")
                }
                .build()
        }
        // ★★ 出站抓包
        if (GatewayForegroundService.getDebugMode()) {
            com.qtwl.gateway.capture.PacketCapture.captureOut(
                targetUrl = url,
                modelId = call.proxyModelId ?: "unknown",
                headers = "Authorization: ***",
                body = rawBody.decodeToString().take(1000),
                bodySize = rawBody.size
            )
        }

        val httpClient = if (useProxy) UpstreamClient.getOkHttpClient() else UpstreamClient.getDirectClient()
        // ★★★ v3.18.40 服务商级限流排队（总开关默认关闭 → 直接放行，零开销）★★★
        val limitReject = ProviderRateLimiter.acquireProviderAwait(provider.id)
        if (limitReject != null) {
            throw Exception(limitReject)
        }
        var respBytes: ByteArray = byteArrayOf()
        var contentType: String = "application/json"
        var statusCode: HttpStatusCode = HttpStatusCode.OK
        var respCode: Int = 200
        var finishReason: String? = null
        withContext(Dispatchers.IO) {
            // ★★★ v3.18.40 多 key 轮转 + 同 key 指数退避（单 key 时等价于旧行为）★★★
            val response = KeyPoolManager.executeWithKeyRotation(
                providerId = provider.id,
                rawApiKey = provider.apiKey,
                client = httpClient,
                maxSameKeyRetries = GatewayForegroundService.getSameModelRetry(),
                rateLimitMaxWaitMs = GatewayForegroundService.getRateLimitRetryDelayMs(),
                build = requestOfKey
            )
            response.use { resp ->
                respBytes = resp.body?.bytes() ?: byteArrayOf()
                GatewayForegroundService.trafficDownloadBytes.addAndGet(respBytes.size.toLong())
                GatewayForegroundService.totalDownloadBytes.addAndGet(respBytes.size.toLong())
                contentType = resp.header("Content-Type") ?: "application/json"
                statusCode = HttpStatusCode.fromValue(resp.code)
                respCode = resp.code

                // ★★ 关键修复：上游返回 4xx/5xx，抛出异常触发故障转移！
                if (!resp.isSuccessful) {
                    val errBody = respBytes.decodeToString().take(200)
                    throw Exception("Upstream ${resp.code}: $errBody")
                }
                // ★★ 新：上游返回200但内容为空，也触发故障转移
                if (respBytes.isEmpty()) {
                    throw Exception("Upstream ${resp.code}: empty response body")
                }
                // ★★ 新：chat/completions 返回内容空白（choices为空或无content），也触发故障转移
                if (path.contains("chat/completions") || path.contains("completions")) {
                    try {
                        val respStr = respBytes.decodeToString()
                        val respJson = proxyJson.parseToJsonElement(respStr).jsonObject
                        val choices = respJson["choices"]?.jsonArray
                        if (choices == null || choices.isEmpty()) {
                            throw Exception("Upstream ${resp.code}: empty choices in response")
                        }
                        val firstChoice = choices[0]?.jsonObject
                        val msg = firstChoice?.get("message")?.jsonObject
                        val toolCalls = msg?.get("tool_calls") as? kotlinx.serialization.json.JsonArray
                        val hasToolCalls = toolCalls != null && toolCalls.isNotEmpty()
                        val content = try {
                            when (val c = msg?.get("content")) {
                                null -> null
                                is kotlinx.serialization.json.JsonPrimitive -> c.content.takeIf { it != "null" }
                                is kotlinx.serialization.json.JsonArray -> c.mapNotNull { p ->
                                    try { (p as? kotlinx.serialization.json.JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull } catch (_: Exception) { null }
                                }.joinToString("\n").ifBlank { null }
                                else -> null
                            }
                        } catch (_: Exception) { null }
                        if (!hasToolCalls && content.isNullOrBlank()) {
                            throw Exception("Upstream ${resp.code}: blank content in response")
                        }
                        // ★★ 检测 finish_reason=length ★★
                        finishReason = firstChoice?.get("finish_reason")?.jsonPrimitive?.content
                    } catch (e: Exception) {
                        if (e.message?.startsWith("Upstream") == true) throw e
                    }
                }
            }
        }

        // ★★ 自动检测输出截断并继续请求（在发送响应之前处理）★★
        if ((path.contains("chat/completions") || path.contains("completions")) && finishReason == "length") {
            GatewayForegroundService.addDebugLog(" 检测到输出截断(finish_reason=length)，自动继续请求...")
            val originalBodyStr = rawBody.decodeToString()
            val bodyJson = proxyJson.parseToJsonElement(originalBodyStr).jsonObject
            val previousContent = extractContentFromResponse(proxyJson.parseToJsonElement(respBytes.decodeToString()).jsonObject)
            val usage = proxyJson.parseToJsonElement(respBytes.decodeToString()).jsonObject["usage"]?.jsonObject
            val completionTokensSoFar = usage?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0

            if (previousContent.isNotBlank()) {
                // 在新 IO 上下文中执行继续请求
                val mergedResponse = withContext(Dispatchers.IO) {
                    performAutoContinue(
                        call = call,
                        provider = provider,
                        originalBody = rawBody,
                        bodyJson = bodyJson,
                        previousContent = previousContent,
                        completionTokensSoFar = completionTokensSoFar,
                        path = path,
                        database = database,
                        useProxy = useProxy
                    )
                }
                if (mergedResponse != null) {
                    call.respondBytesWriter(contentType = ContentType.Application.Json.withCharset(Charsets.UTF_8), status = statusCode) {
                        writeFully(mergedResponse)
                        flush()
                    }
                } else {
                    // 继续请求失败，返回原始响应
                    call.respondBytesWriter(contentType = ContentType.parse(contentType), status = statusCode) {
                        writeFully(respBytes)
                        flush()
                    }
                }
            } else {
                call.respondBytesWriter(contentType = ContentType.parse(contentType), status = statusCode) {
                    writeFully(respBytes)
                    flush()
                }
            }
        } else {
            // 正常响应，无截断
            call.respondBytesWriter(contentType = ContentType.parse(contentType), status = statusCode) {
                writeFully(respBytes)
                flush()
            }
        }

        // ★★ 记入最优模型（用真实请求耗时作为延迟参考）
        GatewayScheduler.markModelSuccess(call.proxyModelId ?: "unknown", call.proxyProviderId ?: 0L, System.currentTimeMillis() - pipeStartTime)

        if (GatewayForegroundService.getDebugMode()) {
            val modelPreview = if (path.contains("chat/completions")) {
                try { "model=${proxyJson.parseToJsonElement(respBytes.decodeToString()).jsonObject["model"]?.jsonPrimitive?.content}" } catch (_: Exception) { "" }
            } else ""
            GatewayForegroundService.addDebugLog(" $respCode /v1/$path (${respBytes.size}B) $modelPreview")
            // ★★ 响应抓包
            val tokens = try {
                val usage = proxyJson.parseToJsonElement(respBytes.decodeToString()).jsonObject["usage"]?.jsonObject
                Pair(usage?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
                     usage?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
            } catch (_: Exception) { Pair(0, 0) }
            com.qtwl.gateway.capture.PacketCapture.captureResp(
                httpStatus = respCode,
                elapsedMs = System.currentTimeMillis() - pipeStartTime,
                headers = "Content-Type: application/json",
                body = respBytes.decodeToString().take(1000),
                bodySize = respBytes.size,
                modelId = call.proxyModelId ?: "",
                promptTokens = tokens.first,
                completionTokens = tokens.second,
                isStream = false
            )
        }
    } catch (e: Exception) {
        if (GatewayForegroundService.getDebugMode()) GatewayForegroundService.addDebugLog(" ERR /v1/$path: ${e.message?.take(80)}")
        throw e
    } finally {
        // ★★★ v3.18.40 释放服务商并发名额（限流总开关关闭时为空操作）★★★
        ProviderRateLimiter.releaseProvider(provider.id)
    }
}

/**
 * 流式管道直通：上游响应正文逐块转发给客户端
 * ★★ 核心修复：边读边写，不再全量缓冲，消除卡顿！
 * 读流在 IO 线程，写响应在 CIO 线程，互不阻塞
 */
private suspend fun pipeStreamResponse(
    call: ApplicationCall,
    provider: Provider,
    rawBody: ByteArray,
    path: String,
    modelId: String,
    providerId: Long,
    database: AppDatabase,
    useProxy: Boolean = true
) {
    val pipeStartTime = System.currentTimeMillis()
    // 1. 在 IO 线程执行 HTTP 请求，获取响应流
    val resolvedUrl = provider.resolvedBaseUrl.trimEnd('/')
    // ★★ 使用服务商自定义 chatPath（如果设置了）★★
    val upstreamPath = if (path.contains("chat/completions") || path.contains("completions")) {
        provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: path
    } else path
    val url = resolvedUrl + upstreamPath
    val httpClient = if (useProxy) UpstreamClient.getOkHttpClient() else UpstreamClient.getDirectClient()

    // 在 IO 线程发起请求，拿到 response 对象（不读 body）
    val response = withContext(Dispatchers.IO) {
        try {
            val reqBody = rawBody.toRequestBody(DEFAULT_CT)
            // ★★★ v3.18.40 多 key 轮转（单 key 时等价于旧行为）★★★
            KeyPoolManager.executeWithKeyRotation(
                providerId = provider.id,
                rawApiKey = provider.apiKey,
                client = httpClient,
                maxSameKeyRetries = GatewayForegroundService.getSameModelRetry(),
                rateLimitMaxWaitMs = GatewayForegroundService.getRateLimitRetryDelayMs(),
                build = { key ->
                    okhttp3.Request.Builder()
                        .url(url).post(reqBody)
                        .apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }
                        .build()
                }
            )
        } catch (e: Exception) {
            if (GatewayForegroundService.getDebugMode()) GatewayForegroundService.addDebugLog(" STREAM HTTP ERR: ${e.message?.take(80)}")
            throw e
        }
    }

    if (!response.isSuccessful) {
        val errBody = withContext(Dispatchers.IO) { response.body?.bytes()?.decodeToString()?.take(200) ?: "Unknown" }
        response.close()
        throw Exception("Upstream stream ${response.code}: $errBody")
    }

    val ct = response.header("Content-Type") ?: "text/event-stream"
    val respStatus = HttpStatusCode.fromValue(response.code)

    // Some OpenAI-compatible upstreams ignore stream=true and return a normal
    // JSON chat.completion.  Passing that body through with application/json
    // leaves SSE-only clients (including Hermes Agent) waiting with no text.
    if (path.contains("chat/completions") && !OpenAiStreamCompat.isEventStream(ct)) {
        val responseBytes = withContext(Dispatchers.IO) {
            response.use { it.body?.bytes() ?: byteArrayOf() }
        }
        if (responseBytes.isEmpty()) {
            throw Exception("Upstream stream ${response.code}: empty response body")
        }
        val sseBytes = try {
            OpenAiStreamCompat.chatCompletionJsonToSse(responseBytes.toString(Charsets.UTF_8))
        } catch (error: Exception) {
            throw Exception("Upstream stream ${response.code}: ${error.message}", error)
        }
        GatewayForegroundService.trafficDownloadBytes.addAndGet(sseBytes.size.toLong())
        GatewayForegroundService.totalDownloadBytes.addAndGet(sseBytes.size.toLong())
        call.respondBytesWriter(contentType = ContentType.Text.EventStream, status = respStatus) {
            writeFully(sseBytes)
            flush()
        }
        GatewayScheduler.markModelSuccess(modelId, providerId, System.currentTimeMillis() - pipeStartTime)
        return
    }

    val bodyStream = response.body?.byteStream() ?: run {
        response.close()
        throw Exception("Upstream stream ${response.code}: empty response body")
    }

    // ★★ 流式预读首块：若上游连接建立后立刻失败/空流，在响应开始前抛出异常，触发故障转移 ★★
    val firstBuffer = ByteArray(4096)
    var firstRead: Int
    try {
        firstRead = withContext(Dispatchers.IO) { bodyStream.read(firstBuffer) }
    } catch (e: Exception) {
        response.close()
        throw Exception("Upstream stream ${response.code}: ${e.message}", e)
    }
    if (firstRead == -1 || firstRead == 0) {
        response.close()
        throw Exception("Upstream stream ${response.code}: upstream closed/empty stream on first read")
    }

    // 2. 在 CIO 线程上启动流式写，从 IO 流读取并逐块转发
    call.respondBytesWriter(contentType = ContentType.parse(ct), status = respStatus) {
        val buffer = ByteArray(4096)  // 4KB 小缓冲区，延迟最低
        val accumulatedBytes = java.io.ByteArrayOutputStream(32768)
        var bytesRead: Int

        try {
            // 先写预读的首块，再继续读剩余流
            writeFully(firstBuffer, 0, firstRead)
            flush()
            GatewayForegroundService.trafficDownloadBytes.addAndGet(firstRead.toLong())
            GatewayForegroundService.totalDownloadBytes.addAndGet(firstRead.toLong())
            if (path.contains("chat/completions")) {
                accumulatedBytes.write(firstBuffer, 0, firstRead)
            }
            while (true) {
                bytesRead = withContext(Dispatchers.IO) {
                    try { bodyStream.read(buffer) } catch (_: Exception) { -1 }
                }
                if (bytesRead == -1) break

                writeFully(buffer, 0, bytesRead)
                flush()
                GatewayForegroundService.trafficDownloadBytes.addAndGet(bytesRead.toLong())
                GatewayForegroundService.totalDownloadBytes.addAndGet(bytesRead.toLong())
                if (path.contains("chat/completions")) {
                    accumulatedBytes.write(buffer, 0, bytesRead)
                }
            }

                        if (path.contains("chat/completions")) {
                val fullStream = accumulatedBytes.toString(Charsets.UTF_8.name())
                if (!OpenAiStreamCompat.hasDataFrame(fullStream)) {
                    val errorFrame = OpenAiStreamCompat.emptyStreamErrorFrame()
                    writeFully(errorFrame)
                    GatewayForegroundService.trafficDownloadBytes.addAndGet(errorFrame.size.toLong())
                    GatewayForegroundService.totalDownloadBytes.addAndGet(errorFrame.size.toLong())
                }
                // ★★ 注意：DONE 帧延后到 usage 解析+续写之后统一补写，这里先不写 ★★
            }

            var ctok = 0
            // 流结束后解析 usage
            if (path.contains("chat/completions")) {
                withContext(Dispatchers.IO) {
                    try {
                        val fullStr = accumulatedBytes.toString(Charsets.UTF_8.name())
                        val usageMatch = Regex(""""usage"\s*:\s*\{[^{}]+\}""").find(fullStr)
                        if (usageMatch != null) {
                            val usageStr = usageMatch.value
                            val pt = Regex(""""prompt_tokens"\s*:\s*(\d+)""").find(usageStr)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                            ctok = Regex(""""completion_tokens"\s*:\s*(\d+)""").find(usageStr)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                            val tt = Regex(""""total_tokens"\s*:\s*(\d+)""").find(usageStr)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
                            if (tt > 0) database.tokenUsageDao().insert(TokenUsage(providerId = providerId, modelId = modelId, promptTokens = pt, completionTokens = ctok, totalTokens = tt, apiKeyLabel = call.apiKeyLabel))
                        }

                        // ★★ 流式响应结束后检测 finish_reason=length，在同一响应流内追加续写内容 ★★
                        val sseFrames = OpenAiStreamCompat.parseSseFrames(fullStr)
                        val lastChoice = sseFrames.lastOrNull { it.containsKey("choices") }
                            ?.get("choices")?.jsonArray?.lastOrNull()?.jsonObject
                        val finishReason = lastChoice?.get("finish_reason")?.jsonPrimitive?.content
                        if (finishReason == "length" && ctok > 0 && GatewayForegroundService.getAutoContinueOnLength()) {
                            GatewayForegroundService.addDebugLog(" 流式检测到输出截断(finish_reason=length)，自动续写...")
                            val fullContent = sseFrames.mapNotNull { frame ->
                                frame["choices"]?.jsonArray?.mapNotNull { choice ->
                                    choice?.jsonObject?.get("delta")?.jsonObject
                                        ?.get("content")?.jsonPrimitive?.contentOrNull
                                }
                            }.flatten().joinToString("")

                            if (fullContent.isNotBlank()) {
                                val bodyJson2 = proxyJson.parseToJsonElement(rawBody.decodeToString()).jsonObject
                                val contResp = performAutoContinue(
                                    call = call,
                                    provider = provider,
                                    originalBody = rawBody,
                                    bodyJson = bodyJson2,
                                    previousContent = fullContent,
                                    completionTokensSoFar = ctok,
                                    path = path,
                                    database = database,
                                    useProxy = useProxy
                                )
                                if (contResp != null) {
                                    try {
                                        val contJson = proxyJson.parseToJsonElement(contResp.decodeToString()).jsonObject
                                        val contText = extractContentFromResponse(contJson)
                                        val contFinish = contJson["choices"]?.jsonArray
                                            ?.firstOrNull()?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content ?: "stop"
                                        if (contText.isNotBlank()) {
                                            // 把续写内容作为新的 SSE 帧追加到已打开的响应流中（在 DONE 之前）
                                            val chunkId = contJson["id"]?.jsonPrimitive?.contentOrNull ?: "chatcmpl-cont"
                                            val created = contJson["created"]?.jsonPrimitive?.contentOrNull
                                                ?: (System.currentTimeMillis() / 1000).toString()
                                            val contChunk = proxyJson.encodeToString(buildJsonObject {
                                                put("id", JsonPrimitive(chunkId))
                                                put("object", JsonPrimitive("chat.completion.chunk"))
                                                put("created", JsonPrimitive(created))
                                                put("model", JsonPrimitive(contJson["model"]?.jsonPrimitive?.contentOrNull ?: modelId))
                                                put("choices", JsonArray(listOf(buildJsonObject {
                                                    put("index", JsonPrimitive(0))
                                                    put("delta", buildJsonObject { put("content", JsonPrimitive(contText)) })
                                                    put("finish_reason", JsonNull)
                                                })))
                                            })
                                            writeFully(("data: $contChunk\n\n").toByteArray())
                                            val stopChunk = proxyJson.encodeToString(buildJsonObject {
                                                put("id", JsonPrimitive(chunkId))
                                                put("object", JsonPrimitive("chat.completion.chunk"))
                                                put("created", JsonPrimitive(created))
                                                put("model", JsonPrimitive(contJson["model"]?.jsonPrimitive?.contentOrNull ?: modelId))
                                                put("choices", JsonArray(listOf(buildJsonObject {
                                                    put("index", JsonPrimitive(0))
                                                    put("delta", buildJsonObject {})
                                                    put("finish_reason", JsonPrimitive(contFinish))
                                                })))
                                            })
                                            writeFully(("data: $stopChunk\n\n").toByteArray())
                                            flush()
                                            GatewayForegroundService.addDebugLog(" 流式续写完成，追加 ${contText.length} 字符")
                                        }
                                    } catch (ce: Exception) {
                                        GatewayForegroundService.addDebugLog(" 流式续写失败: ${ce.message}")
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) { }
                }
            }

            // ★★ 统一补写 DONE 帧（放在最后，确保续写内容在 DONE 之前）★★
            if (path.contains("chat/completions")) {
                val fullStream = accumulatedBytes.toString(Charsets.UTF_8.name())
                if (!OpenAiStreamCompat.hasDoneFrame(fullStream)) {
                    val doneFrame = OpenAiStreamCompat.doneFrame()
                    writeFully(doneFrame)
                    GatewayForegroundService.trafficDownloadBytes.addAndGet(doneFrame.size.toLong())
                    GatewayForegroundService.totalDownloadBytes.addAndGet(doneFrame.size.toLong())
                }
                flush()
            }
        } catch (e: Exception) {
            if (GatewayForegroundService.getDebugMode()) {
                GatewayForegroundService.addDebugLog(" STREAM WRITE ERR: ${e.message?.take(80)}")
                com.qtwl.gateway.capture.PacketCapture.captureResp(
                    httpStatus = response.code,
                    elapsedMs = System.currentTimeMillis() - pipeStartTime,
                    headers = "Content-Type: ${ct}",
                    body = "Stream error: ${e.message?.take(200) ?: "unknown"}",
                    bodySize = 0,
                    modelId = modelId,
                    isStream = true
                )
            }
        } finally {
            // ★★ 流式响应抓包
            if (GatewayForegroundService.getDebugMode()) {
                val totalBytes = GatewayForegroundService.trafficDownloadBytes.get()
                com.qtwl.gateway.capture.PacketCapture.captureResp(
                    httpStatus = response.code,
                    elapsedMs = System.currentTimeMillis() - pipeStartTime,
                    headers = "Content-Type: $ct",
                    body = "[Stream: 流式响应内容，未记录]",
                    bodySize = 0,
                    modelId = modelId,
                    isStream = true
                )
            }
            withContext(Dispatchers.IO) { try { bodyStream.close(); response.close() } catch (_: Exception) { } }
        }
    }
}

/**
 * ★★ 执行自动继续请求并返回合并后的响应体 ★★
 *
 * @return 合并后的完整响应 JSON bytes，失败返回 null
 */
private suspend fun performAutoContinue(
    call: ApplicationCall,
    provider: Provider,
    originalBody: ByteArray,
    bodyJson: JsonObject,
    previousContent: String,
    completionTokensSoFar: Int,
    path: String,
    database: AppDatabase,
    useProxy: Boolean = true
): ByteArray? {
    try {
        val messages = bodyJson["messages"]?.jsonArray ?: return null

        // ★★ 将上一轮助手回复追加到 messages 中 ★★
        val updatedMessages = messages.toMutableList()
        updatedMessages.add(buildJsonObject {
            put("role", JsonPrimitive("assistant"))
            put("content", JsonPrimitive(previousContent))
        })

        // ★★ 构建新的请求体 ★★
        val newBody = buildJsonObject {
            put("model", bodyJson["model"] ?: JsonPrimitive(""))
            put("messages", JsonArray(updatedMessages))
            bodyJson["temperature"]?.let { put("temperature", it) }
            bodyJson["top_p"]?.let { put("top_p", it) }
            bodyJson["stream"]?.let { put("stream", it) }
            // ★★ v3.19.0：续写时使用探测到的模型最大输出值，让续写轮次尽可能拿满上限 ★★
            val modelIdStr = bodyJson["model"]?.jsonPrimitive?.content ?: ""
            val probedMax = if (modelIdStr.isNotBlank()) ModelMaxOutputProber.getCached(modelIdStr) else null
            val originalMaxTokens = bodyJson["max_tokens"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1024
            val continuedMaxTokens = when {
                probedMax != null && probedMax > originalMaxTokens -> probedMax.coerceAtMost(32768)
                else -> (originalMaxTokens * 1.5).toInt().coerceAtMost(16384)
            }
            put("max_tokens", JsonPrimitive(continuedMaxTokens))
            bodyJson["stop"]?.let { put("stop", it) }
        }

        val newBodyBytes = newBody.toString().toByteArray(Charsets.UTF_8)

        val resolvedUrl = provider.resolvedBaseUrl.trimEnd('/')
        val upstreamPath = if (path.contains("chat/completions") || path.contains("completions")) {
            provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: path
        } else path
        val url = resolvedUrl + upstreamPath
        val httpClient = if (useProxy) UpstreamClient.getOkHttpClient() else UpstreamClient.getDirectClient()
        val result: ByteArray? = withContext(Dispatchers.IO) {
            // ★★★ v3.18.40 续写请求同样走多 key 轮转（单 key 时等价于旧行为）★★★
            val response = KeyPoolManager.executeWithKeyRotation(
                providerId = provider.id,
                rawApiKey = provider.apiKey,
                client = httpClient,
                maxSameKeyRetries = GatewayForegroundService.getSameModelRetry(),
                rateLimitMaxWaitMs = GatewayForegroundService.getRateLimitRetryDelayMs(),
                build = { key ->
                    okhttp3.Request.Builder()
                        .url(url)
                        .post(newBodyBytes.toRequestBody(DEFAULT_CT))
                        .apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }
                        .build()
                }
            )
            response.use { resp ->
                val respBytes = resp.body?.bytes() ?: byteArrayOf()
                GatewayForegroundService.trafficDownloadBytes.addAndGet(respBytes.size.toLong())
                GatewayForegroundService.totalDownloadBytes.addAndGet(respBytes.size.toLong())

                if (!resp.isSuccessful || respBytes.isEmpty()) {
                    GatewayForegroundService.addDebugLog(" 自动继续请求失败: ${resp.code}")
                    return@use
                }

                try {
                    val respStr = respBytes.decodeToString()
                    val respJson = proxyJson.parseToJsonElement(respStr).jsonObject
                    val continueContent = extractContentFromResponse(respJson)

                    if (continueContent.isNotBlank()) {
                        val mergedContent = previousContent + continueContent
                        val mergedFinishReason = respJson["choices"]?.jsonArray
                            ?.firstOrNull()?.jsonObject?.get("finish_reason")?.jsonPrimitive?.content ?: "stop"

                        val originalUsage = bodyJson["usage"]?.jsonObject
                        val continueUsage = respJson["usage"]?.jsonObject
                        val mergedResponse = buildJsonObject {
                            put("id", JsonPrimitive("chatcmpl-${UUID.randomUUID().toString().take(8)}"))
                            put("object", JsonPrimitive("chat.completion"))
                            put("created", JsonPrimitive(System.currentTimeMillis() / 1000))
                            put("model", JsonPrimitive(bodyJson["model"]?.jsonPrimitive?.content ?: "unknown"))
                            put("choices", JsonArray(listOf(buildJsonObject {
                                put("index", JsonPrimitive(0))
                                put("message", buildJsonObject {
                                    put("role", JsonPrimitive("assistant"))
                                    put("content", JsonPrimitive(mergedContent))
                                })
                                put("finish_reason", JsonPrimitive(mergedFinishReason))
                            })))
                            if (originalUsage != null || continueUsage != null) {
                                put("usage", buildJsonObject {
                                    put("prompt_tokens", JsonPrimitive(
                                        (originalUsage?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0) +
                                                (continueUsage?.get("prompt_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
                                    ))
                                    put("completion_tokens", JsonPrimitive(
                                        completionTokensSoFar +
                                                (continueUsage?.get("completion_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
                                    ))
                                    put("total_tokens", JsonPrimitive(
                                        (originalUsage?.get("total_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0) +
                                                (continueUsage?.get("total_tokens")?.jsonPrimitive?.content?.toIntOrNull() ?: 0)
                                    ))
                                })
                            }
                        }

                        GatewayForegroundService.addDebugLog(" 自动继续请求完成，追加了 ${continueContent.length} 字符")
                        return@withContext mergedResponse.toString().toByteArray(Charsets.UTF_8)
                    }
                } catch (e: Exception) {
                    GatewayForegroundService.addDebugLog(" 解析继续响应失败: ${e.message}")
                }
            }
            null
        }
        return result
    } catch (e: Exception) {
        GatewayForegroundService.addDebugLog(" 自动继续请求异常: ${e.message}")
    }
    return null
}

/**
 * 从响应中提取文本内容
 */
private fun extractContentFromResponse(respJson: JsonObject?): String {
    if (respJson == null) return ""
    return try {
        val choices = respJson["choices"]?.jsonArray
        if (choices != null && choices.isNotEmpty()) {
            val firstChoice = choices[0]?.jsonObject
            val msg = firstChoice?.get("message")?.jsonObject
            val content = msg?.get("content")
            when (content) {
                is JsonPrimitive -> content.content
                is JsonArray -> content.mapNotNull { part ->
                    try { (part as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull } catch (_: Exception) { null }
                }.joinToString("\n")
                else -> ""
            }
        } else ""
    } catch (_: Exception) { "" }
}
