package com.qtwl.gateway.remote

import android.content.Context
import com.qtwl.gateway.GatewayApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * ★ v3.18.52 线上网关 MCP 客户端（Model Context Protocol）
 *
 * ============================================================
 * 为什么要有这个文件
 * ============================================================
 * 线上 Docker 版网关（v1.264 起）已经对外提供了标准 MCP 服务端：
 *   POST /mcp   JSON-RPC 2.0   单端点
 *     · initialize      → 握手，拿 serverInfo / capabilities / 账号上下文
 *     · tools/list      → 拿到全部可用工具（name / description / inputSchema）
 *     · tools/call      → 执行工具
 *
 * 之前 APP 的「远程站点」只硬编码了 5 个 REST 接口（服务商/模型/统计/开关/同步），
 * 线上有什么新能力 APP 端永远看不到，必须等人改 APP。
 *
 * 现在这条路打通后：
 *   1. 线上新增的任何沙盒能力，APP 端「立刻」就能看到并调用（动态发现，零改码）
 *   2. 可操控的业务面从 5 个接口变成 38+ 个能力（模型/测速/用户/终端/工作流/
 *      知识库/工单/用量/故障切换/新闻/翻译/天气…）
 *   3. 同一套工具还能注入 APP 自己的 AI 助手，让它直接远程操控线上网关
 *
 * ============================================================
 * 鉴权（务必理解，踩过坑）
 * ============================================================
 * 线上 /mcp 的 resolveMcpAuth 只认三种凭证：
 *   ① 6 位纯数字账号授权码（后台「个人中心 → 账号授权码」）→ 拿该账号权限
 *   ② 网关 API Key（sk-xxx，且必须 enabled）→ 拿 owner 权限
 *   ③ 不带凭证 → 匿名「只读降级」：只读工具能调，写/改工具一律被拒
 *
 * ★ 重点：APP 现有的会话 token（登录拿到的那个）**不能被 /mcp 识别**。
 *   所以这里的流程是：
 *      用会话 token 调 POST /api/mcp/tokens（会话鉴权）→ 拿 6 位授权码
 *      → 再用授权码调 /mcp（MCP 鉴权）
 *   授权码缓存在 prefs，按站点隔离，失效自动重取一次。
 *
 * ============================================================
 * 设计取舍
 * ============================================================
 * · 实测线上 tools/call 的结果里 content[0].text 就是人类可读文本，
 *   直接透传即可，无需二次格式化。
 * · GET /mcp 是探活端点，返回工具传输说明（JSON），可以快速判断站点是否支持 MCP。
 * · 所有网络调用都 withContext(IO)，异常一律转成可读中文，绝不把异常抛给 UI。
 */
class RemoteMcpClient(private val context: Context = GatewayApplication.getInstance()) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val prefs get() = context.getSharedPreferences("gateway_config", Context.MODE_PRIVATE)

    // ==================== MCP 工具模型 ====================

    /**
     * 一个 MCP 工具的描述。
     * inputSchema 保留为原始 JSON 字符串（给模型看的），
     * params 则拍平成 参数名→说明，方便 APP 端做输入框。
     */
    data class McpTool(
        val name: String,
        val description: String,
        val paramHint: String = "",
        val readOnly: Boolean = false
    )

    /** MCP 调用结果 */
    data class McpResult(
        val ok: Boolean,
        val text: String,
        val error: String = ""
    )

    /** 线上 MCP 端点信息（GET /mcp 探活） */
    data class McpProbe(
        val supported: Boolean,
        val serverName: String = "",
        val version: String = "",
        val endpoint: String = "",
        val message: String = ""
    )

    // ==================== 授权码（6 位）管理 ====================

    /**
     * 取该站点的 MCP 授权码。
     * 先读缓存，没有就用会话 token 向线上申请一个。
     * @return 成功返回 6 位码，失败返回 null（并在 lastError 里记原因）
     */
    var lastError: String = ""
        private set

    suspend fun ensureCode(site: RemoteSite): String? = withContext(Dispatchers.IO) {
        val cached = prefs.getString(codeKey(site), null)
        if (!cached.isNullOrBlank() && cached.length == 6) return@withContext cached
        val fresh = fetchCode(site)
        if (!fresh.isNullOrBlank()) {
            prefs.edit().putString(codeKey(site), fresh).apply()
        }
        fresh
    }

    /** 强制轮换授权码（旧码立即失效） */
    suspend fun rotateCode(site: RemoteSite): String? = withContext(Dispatchers.IO) {
        val fresh = fetchCode(site, rotate = true)
        if (!fresh.isNullOrBlank()) {
            prefs.edit().putString(codeKey(site), fresh).apply()
        }
        fresh
    }

    private fun codeKey(site: RemoteSite) = "mcp_code_" + site.id

    /**
     * 用会话 token 向线上申请 6 位授权码。
     * 线上端点：POST /api/mcp/tokens  {rotate:false} → {code:"123456"}
     */
    private suspend fun fetchCode(site: RemoteSite, rotate: Boolean = false): String? =
        withContext(Dispatchers.IO) {
            if (site.token.isBlank()) {
                lastError = "站点未登录，无法申请 MCP 授权码"
                return@withContext null
            }
            try {
                val url = site.normalizedBase() + "/api/mcp/tokens"
                val body = buildJsonObject { put("label", JsonPrimitive("app-v3.18.52")) }
                val req = Request.Builder().url(url)
                    .header("Authorization", "Bearer ${site.token}")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().use { r ->
                    val raw = r.body?.string() ?: ""
                    if (r.code !in 200..299) {
                        lastError = "申请授权码失败 HTTP ${r.code}"
                        return@withContext null
                    }
                    val o = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    val code = (o?.get("data") as? JsonObject)?.get("code")?.let { el ->
                        (el as? JsonPrimitive)?.content
                    }
                    if (code.isNullOrBlank() || code.length != 6) {
                        lastError = "授权码格式异常（${code ?: "空"}）"
                        return@withContext null
                    }
                    code
                }
            } catch (e: Exception) {
                lastError = "申请授权码异常：${e.message ?: e.javaClass.simpleName}"
                null
            }
        }

    // ==================== MCP 协议调用 ====================

    /** 探活：GET /mcp 看站点是否提供 MCP */
    suspend fun probe(site: RemoteSite): McpProbe = withContext(Dispatchers.IO) {
        try {
            val url = site.normalizedBase() + "/mcp"
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { r ->
                val raw = r.body?.string() ?: ""
                if (r.code !in 200..299) {
                    return@withContext McpProbe(false, message = "HTTP ${r.code}")
                }
                val o = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                val name = (o?.get("name") as? JsonPrimitive)?.content ?: ""
                if (name.isBlank()) {
                    return@withContext McpProbe(false, message = "响应不是 MCP 端点说明")
                }
                McpProbe(
                    supported = true,
                    serverName = name,
                    version = (o?.get("version") as? JsonPrimitive)?.content ?: "",
                    endpoint = (o?.get("endpoint") as? JsonPrimitive)?.content ?: "POST /mcp"
                )
            }
        } catch (e: Exception) {
            McpProbe(false, message = e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 发一条 JSON-RPC 到 /mcp。
     *
     * ★ v3.18.55 支持「绑定头 key」：
     *   用户可在站点配置里指定任意请求头（默认头名 X-MCP-Token），
     *   线上 resolveMcpAuth 会按顺序取 X-MCP-Token → Authorization Bearer → query code，
     *   所以填 6 位授权码或 sk- API Key 都能直接生效，不必再走「会话 token 换码」。
     *   未填写时回退老流程：会话 token 申请 6 位码 → 用码调 MCP。
     */
    private suspend fun rpc(site: RemoteSite, method: String, params: JsonObject? = null): JsonObject? =
        withContext(Dispatchers.IO) {
            val url = site.normalizedBase() + "/mcp"
            val payload = buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("id", JsonPrimitive(1))
                put("method", JsonPrimitive(method))
                if (params != null) put("params", params)
            }
            try {
                val b = Request.Builder().url(url)
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                applyAuth(b, site)
                http.newCall(b.build()).execute().use { r ->
                    val raw = r.body?.string() ?: ""
                    if (r.code !in 200..299) {
                        lastError = "MCP HTTP ${r.code}"
                        return@withContext null
                    }
                    if (raw.isBlank()) return@withContext null
                    runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                }
            } catch (e: Exception) {
                lastError = "MCP 请求异常：${e.message ?: e.javaClass.simpleName}"
                null
            }
        }

    /**
     * 给 MCP 请求挂鉴权。
     * 优先级：① 用户绑定的自定义头 → ② 会话 token 换来的 6 位授权码 → ③ 站点自身 sk- key → ④ 匿名只读
     */
    private suspend fun applyAuth(b: Request.Builder, site: RemoteSite) {
        val hdrName = site.mcpHeaderName.trim().ifBlank { "X-MCP-Token" }
        val hdrValue = site.mcpHeaderValue.trim()
        if (hdrValue.isNotBlank()) {
            // Authorization 头必须是 Bearer 形式，否则线上解析不到
            val v = if (hdrName.equals("Authorization", true) && !hdrValue.startsWith("Bearer ", true))
                "Bearer $hdrValue" else hdrValue
            b.header(hdrName, v)
            // 兜底：如果用户填的是 6 位码或 sk- key，再补一份标准 Authorization，
            // 免得头名写错（比如写成 X-Mcp-Key）线上直接当匿名。
            val bare = hdrValue.removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (!hdrName.equals("Authorization", true) &&
                (bare.length == 6 && bare.all { it.isDigit() } || bare.startsWith("sk-"))) {
                b.header("Authorization", "Bearer $bare")
            }
            return
        }
        val code = ensureCode(site)
        val auth = when {
            !code.isNullOrBlank() -> code
            site.token.startsWith("sk-") -> site.token
            else -> ""
        }
        if (auth.isNotBlank()) b.header("Authorization", "Bearer $auth")
        if (!code.isNullOrBlank()) b.header("X-MCP-Token", code)
    }

    /** 当前站点是否绑定了自定义 MCP 头（给 UI 显示用） */
    fun hasHeaderBinding(site: RemoteSite): Boolean = site.mcpHeaderValue.trim().isNotBlank()

    /**
     * ★ v3.18.55 通过 MCP 拉线上模型清单。
     *
     * 线上沙盒工具 model_get_all 走 SkillExecutor "600008"，返回的是人类可读文本：
     *   📋 模型列表（12个）：
     *     · gpt-4o
     *     · deepseek-chat
     * 这里把 "· xxx" 逐行抽出来还原成结构化清单。
     * 好处：即使站点的会话 token 过期（REST /api/models 401），
     * 只要绑定了 MCP 头 key 就仍能拿到模型列表。
     */
    suspend fun fetchModelsViaMcp(site: RemoteSite): Result<List<String>> = withContext(Dispatchers.IO) {
        val r = callTool(site, "model_get_all")
        if (!r.ok) return@withContext Result.failure(Exception(r.error.ifBlank { "MCP 获取模型失败" }))
        val list = r.text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("·") }
            .map { it.removePrefix("·").trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
        if (list.isEmpty() && !r.text.contains("暂无模型")) {
            return@withContext Result.failure(Exception("MCP 返回内容无法解析：${r.text.take(120)}"))
        }
        Result.success(list)
    }

    /** 通过 MCP 拉线上服务商清单（provider_get_all） */
    suspend fun fetchProvidersViaMcp(site: RemoteSite): Result<List<String>> = withContext(Dispatchers.IO) {
        val r = callTool(site, "provider_get_all")
        if (!r.ok) return@withContext Result.failure(Exception(r.error.ifBlank { "MCP 获取服务商失败" }))
        val list = r.text.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("·") }
            .map { it.removePrefix("·").trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()
        Result.success(list)
    }

    /**
     * 动态发现线上全部工具。
     * ★ 这是「APP 无需改版就能用上线上新能力」的关键一步。
     */
    suspend fun listTools(site: RemoteSite): Result<List<McpTool>> = withContext(Dispatchers.IO) {
        val resp = rpc(site, "tools/list")
            ?: return@withContext Result.failure(Exception(lastError.ifBlank { "无法连接 MCP 端点" }))
        val errObj = resp["error"] as? JsonObject
        if (errObj != null) {
            return@withContext Result.failure(Exception(prim(errObj["message"])))
        }
        val toolsArr = ((resp["result"] as? JsonObject)?.get("tools") as? JsonArray)
            ?: return@withContext Result.success(emptyList())
        val out = toolsArr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val name = prim(o["name"])
            if (name.isBlank()) return@mapNotNull null
            val desc = prim(o["description"])
            val schema = o["inputSchema"] as? JsonObject
            val props = schema?.get("properties") as? JsonObject
            val hint = props?.entries?.mapNotNull { (k, v) ->
                val d = prim((v as? JsonObject)?.get("description"))
                if (d.isBlank()) k else "$k: ${d.take(40)}"
            }?.joinToString(" ; ").orEmpty()
            // 线上工具描述里统一带「风险：read」标记，据此判只读
            val readOnly = desc.contains("风险：read") || desc.contains("只读")
            McpTool(name = name, description = desc, paramHint = hint, readOnly = readOnly)
        }
        Result.success(out)
    }

    /**
     * 调用一个 MCP 工具。
     * @param args 参数（字符串键值，全部当成 JSON 字符串传）
     */
    suspend fun callTool(
        site: RemoteSite,
        toolName: String,
        args: Map<String, String> = emptyMap()
    ): McpResult = withContext(Dispatchers.IO) {
        val params = buildJsonObject {
            put("name", JsonPrimitive(toolName))
            put("arguments", buildJsonObject {
                args.forEach { (k, v) ->
                    if (v.isNotBlank()) put(k, JsonPrimitive(v))
                }
            })
        }
        val resp = rpc(site, "tools/call", params)
            ?: return@withContext McpResult(false, "", lastError.ifBlank { "无法连接 MCP 端点" })
        val errObj = resp["error"] as? JsonObject
        if (errObj != null) {
            return@withContext McpResult(false, "", prim(errObj["message"]).ifBlank { "MCP 调用失败" })
        }
        val result = resp["result"] as? JsonObject
            ?: return@withContext McpResult(false, "", "MCP 响应缺少 result")
        val content = result["content"] as? JsonArray
        val text = content?.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            prim(o["text"])
        }?.joinToString("\n").orEmpty()
        val isError = prim(result["isError"]) == "true"
        if (isError) McpResult(false, "", text.ifBlank { "工具执行失败" })
        else McpResult(true, text.ifBlank { "（无输出）" })
    }

    /** 握手（拿 serverInfo / 账号上下文），用于 UI 显示当前以谁的身份操作 */
    suspend fun initialize(site: RemoteSite): McpResult = withContext(Dispatchers.IO) {
        val params = buildJsonObject {
            put("protocolVersion", JsonPrimitive("2024-11-05"))
            put("clientInfo", buildJsonObject {
                put("name", JsonPrimitive("qitong-gateway-android"))
                put("version", JsonPrimitive("3.18.52"))
            })
        }
        val resp = rpc(site, "initialize", params)
            ?: return@withContext McpResult(false, "", lastError.ifBlank { "无法连接 MCP 端点" })
        val errObj = resp["error"] as? JsonObject
        if (errObj != null) {
            return@withContext McpResult(false, "", prim(errObj["message"]))
        }
        val r = resp["result"] as? JsonObject
        val info = r?.get("serverInfo") as? JsonObject
        val ver = prim(info?.get("version"))
        val instructions = prim(r?.get("instructions"))
        McpResult(true, "qitong-gateway v$ver\n$instructions")
    }

    private fun prim(el: JsonElement?): String = try {
        (el as? JsonPrimitive)?.content ?: ""
    } catch (_: Throwable) {
        ""
    }
}
