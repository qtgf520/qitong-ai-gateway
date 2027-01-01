package com.qtwl.gateway.remote

import android.content.Context
import com.qtwl.gateway.GatewayApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 线上 Docker 版「登录渠道」
 *
 * 需求：APP 里可以添加一个线上 Docker 版地址（用户自己的域名/服务器），
 *      用账号密码登录，然后直接在 APP 内远程操控那台网关（进设置、改服务商、看用量…）。
 *
 * 实现要点：
 *   · 纯 REST，不依赖 WebView，所以能把远程数据渲染成 APP 原生界面
 *   · token 存 SharedPreferences（多站点各存各的，互不干扰）
 *   · 所有请求走 OkHttp，超时短（12s），失败立刻返回可读错误
 */
@Serializable
data class RemoteSite(
    val id: String = "",
    val name: String = "",
    /** 用户填的地址，例如 https://gw.example.com 或 http://1.2.3.4:18080 */
    val baseUrl: String = "",
    val username: String = "",
    val password: String = "",
    val token: String = "",
    val displayName: String = "",
    val role: String = "",
    val lastLoginAt: Long = 0L,
    val lastError: String = "",
    /**
     * ★ v3.18.55 MCP 自定义鉴权头（用户口中的「绑一个头 key」）。
     * 线上 /mcp 的 resolveMcpAuth 支持三种凭证：6 位账号授权码 / sk- API Key / 匿名只读。
     * 允许用户直接指定头名与头值，例如：
     *   X-MCP-Token: 123456     （线上会优先取这个头里的 6 位码）
     *   Authorization: Bearer sk-xxxx
     * 留空则沿用自动流程（会话 token → 申请 6 位授权码 → 调 /mcp）。
     */
    val mcpHeaderName: String = "",
    val mcpHeaderValue: String = ""
) {
    /** 归一化 baseUrl：去尾部斜杠，缺 scheme 时补 http */
    fun normalizedBase(): String {
        var u = baseUrl.trim().trimEnd('/')
        if (u.isBlank()) return ""
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        return u
    }

    fun isLoggedIn(): Boolean = token.isNotBlank()
}

/** 安全取 JSON 元素的字符串内容（null/类型安全） */
private fun contentOf(el: JsonElement?): String? = try {
    (el as? JsonPrimitive)?.content
} catch (_: Throwable) {
    null
}

/** Docker 版统一响应体 {ok,message,data} 的解析封装 */
private class RemoteResp(val code: Int, val body: String) {
    val obj: JsonObject? by lazy {
        try {
            Json { isLenient = true; ignoreUnknownKeys = true }
                .parseToJsonElement(body).jsonObject
        } catch (_: Throwable) {
            null
        }
    }

    fun message(): String = contentOf(obj?.get("message")) ?: ""

    fun isOk(): Boolean {
        if (code !in 200..299) return false
        val j = obj ?: return true
        val okEl = j["ok"] ?: return true
        val v = contentOf(okEl) ?: return true
        return v == "true"
    }

    fun data(): JsonElement? = obj?.get("data")
}

class RemoteClient(private val context: Context = GatewayApplication.getInstance()) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; encodeDefaults = true }

    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val prefs get() = context.getSharedPreferences("gateway_config", Context.MODE_PRIVATE)

    // ==================== 站点管理 ====================

    fun loadSites(): List<RemoteSite> {
        val s = prefs.getString("remote_sites_json", null) ?: return emptyList()
        return try {
            json.decodeFromString<List<RemoteSite>>(s)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun saveSites(list: List<RemoteSite>) {
        // ★ v3.18.41 兜底：序列化失败绝不能崩（历史 v3.18.40 登录闪退就是这里抛出去的）
        runCatching {
            prefs.edit().putString("remote_sites_json", json.encodeToString(list)).apply()
        }
    }

    fun upsertSite(site: RemoteSite): RemoteSite {
        val list = loadSites().toMutableList()
        val withId = if (site.id.isBlank())
            site.copy(id = "site-" + java.util.UUID.randomUUID().toString().take(8)) else site
        val idx = list.indexOfFirst { it.id == withId.id }
        if (idx >= 0) list[idx] = withId else list.add(withId)
        saveSites(list)
        return withId
    }

    fun deleteSite(id: String) {
        saveSites(loadSites().filterNot { it.id == id })
    }

    fun getSite(id: String): RemoteSite? = loadSites().firstOrNull { it.id == id }

    // ==================== 底层请求 ====================

    private fun call(
        site: RemoteSite,
        path: String,
        method: String = "GET",
        body: JsonObject? = null,
        withAuth: Boolean = true
    ): RemoteResp {
        return try {
            val url = site.normalizedBase() + (if (path.startsWith("/")) path else "/$path")
            val b = Request.Builder().url(url)
            if (withAuth && site.token.isNotBlank()) {
                b.header("Authorization", "Bearer ${site.token}")
            }
            when (method.uppercase()) {
                "POST" -> b.post((body?.toString() ?: "{}").toRequestBody("application/json".toMediaType()))
                "PUT" -> b.put((body?.toString() ?: "{}").toRequestBody("application/json".toMediaType()))
                "DELETE" -> b.delete()
                else -> b.get()
            }
            http.newCall(b.build()).execute().use { r ->
                RemoteResp(r.code, r.body?.string() ?: "")
            }
        } catch (e: Exception) {
            val msg = (e.message ?: e.javaClass.simpleName).replace("\"", "'")
            RemoteResp(-1, "{\"ok\":false,\"message\":\"$msg\"}")
        }
    }

    // ==================== 登录 ====================

    data class LoginOutcome(
        val ok: Boolean,
        val needTotp: Boolean = false,
        val message: String = "",
        val site: RemoteSite? = null
    )

    suspend fun login(site: RemoteSite, totpCode: String = ""): LoginOutcome =
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                put("username", JsonPrimitive(site.username))
                put("password", JsonPrimitive(site.password))
                if (totpCode.isNotBlank()) put("totpCode", JsonPrimitive(totpCode))
            }
            val r = call(site.copy(token = ""), "/api/auth/login", "POST", payload, withAuth = false)
            val j = r.obj
            if (j == null) {
                return@withContext LoginOutcome(
                    false,
                    message = "无法连接：${site.normalizedBase()}（HTTP ${r.code}）"
                )
            }
            val dataObj = j["data"] as? JsonObject
            val needTotp = contentOf(dataObj?.get("needTotp")) == "true"
            if (needTotp) {
                return@withContext LoginOutcome(
                    false, needTotp = true,
                    message = r.message().ifBlank { "请输入两步验证码" }
                )
            }
            val token = contentOf(dataObj?.get("token"))
            if (token.isNullOrBlank()) {
                return@withContext LoginOutcome(
                    false,
                    message = r.message().ifBlank { "登录失败（HTTP ${r.code}）" }
                )
            }
            val user = dataObj?.get("user") as? JsonObject
            val displayName = contentOf(user?.get("displayName")).orEmpty()
                .ifBlank { contentOf(user?.get("username")).orEmpty() }
            val role = contentOf(user?.get("role")).orEmpty()
            val saved = upsertSite(
                site.copy(
                    token = token,
                    displayName = displayName,
                    role = role,
                    lastLoginAt = System.currentTimeMillis(),
                    lastError = ""
                )
            )
            LoginOutcome(true, message = "登录成功", site = saved)
        }

    suspend fun logout(site: RemoteSite) = withContext(Dispatchers.IO) {
        try { call(site, "/api/auth/logout", "POST") } catch (_: Throwable) {}
        upsertSite(site.copy(token = "", lastError = ""))
        Unit
    }

    /** 连通性/健康检查（不登录也能试）；返回 null = 通 */
    suspend fun ping(site: RemoteSite): String? = withContext(Dispatchers.IO) {
        val r = call(site, "/api/status", withAuth = false)
        when {
            r.code == -1 -> "无法连接：${site.normalizedBase()}"
            r.code in 200..299 -> null
            r.code == 401 || r.code == 403 -> null
            else -> "服务返回 HTTP ${r.code}"
        }
    }

    /**
     * ★ v3.18.54 校验会话 token 是否还有效。
     *
     * 为什么需要：线上会话是 **7 天过期**（Database.saveSession），
     * 而 APP 会把 token 一直存在 prefs 里、界面永远显示「已登录」。
     * 过期后「打开管理」把旧 token 注进 localStorage → 页面能加载，
     * 但每个 API 都 401 → 前端跳 /login → 用户看到的就是「获取不到登录态」。
     *
     * @return true=有效；false=已失效（需要重新登录）
     */
    suspend fun isTokenValid(site: RemoteSite): Boolean = withContext(Dispatchers.IO) {
        if (site.token.isBlank()) return@withContext false
        val r = call(site, "/api/auth/me")
        if (r.code == -1) return@withContext false
        // 200 且 ok 才算有效；401/403 视为失效
        r.isOk() && r.code in 200..299
    }

    /**
     * ★ v3.18.54 用已保存的账号密码静默续期 token（失败返回 null）。
     * 用于「打开管理」前发现 token 过期时自动续期，用户无感。
     */
    suspend fun refreshSession(site: RemoteSite, totpCode: String = ""): RemoteSite? = withContext(Dispatchers.IO) {
        if (site.username.isBlank() || site.password.isBlank()) return@withContext null
        val out = login(site, totpCode)
        if (out.ok && out.site != null) {
            val updated = out.site!!.let { s ->
                s.copy(
                    id = site.id,
                    name = site.name.ifBlank { s.name },
                    baseUrl = site.baseUrl,
                    displayName = s.displayName.ifBlank { site.displayName },
                    role = s.role.ifBlank { site.role }
                )
            }
            upsertSite(updated)
            updated
        } else null
    }

    // ==================== 远程数据读取 ====================

    private fun flattenList(el: JsonElement?): List<Map<String, String>> {
        val arr = el as? JsonArray ?: return emptyList()
        return arr.mapNotNull { item ->
            (item as? JsonObject)?.entries?.associate { (k, v) ->
                k to (contentOf(v) ?: v.toString())
            }
        }
    }

    private fun flattenObj(el: JsonElement?): Map<String, String> {
        val o = el as? JsonObject ?: return emptyMap()
        return o.entries.associate { (k, v) -> k to (contentOf(v) ?: v.toString()) }
    }

    suspend fun fetchProviders(site: RemoteSite): Result<List<Map<String, String>>> =
        withContext(Dispatchers.IO) {
            val r = call(site, "/api/providers")
            if (!r.isOk()) return@withContext Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
            Result.success(flattenList(r.data()))
        }

    suspend fun fetchModels(site: RemoteSite): Result<List<Map<String, String>>> =
        withContext(Dispatchers.IO) {
            val r = call(site, "/api/models")
            if (!r.isOk()) return@withContext Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
            Result.success(flattenList(r.data()))
        }

    suspend fun fetchStats(site: RemoteSite): Result<Map<String, String>> =
        withContext(Dispatchers.IO) {
            val r = call(site, "/api/stats")
            if (!r.isOk()) return@withContext Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
            Result.success(flattenObj(r.data()))
        }

    suspend fun postAction(
        site: RemoteSite,
        path: String,
        body: JsonObject = buildJsonObject { }
    ): Result<String> = withContext(Dispatchers.IO) {
        val r = call(site, path, "POST", body)
        if (r.isOk()) Result.success(r.message().ifBlank { "操作成功" })
        else Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
    }

    /**
     * ★ v3.18.41 修正契约：服务商启停没有独立 toggle 端点，
     * 线上真实接口是 POST /api/providers 带完整字段（AdminApi.saveProvider）。
     * 所以这里必须带上原服务商的全部字段，只改 isEnabled，否则会把其他字段写空。
     */
    suspend fun toggleProvider(site: RemoteSite, provider: Map<String, String>): Result<String> =
        withContext(Dispatchers.IO) {
            val id = provider["id"]?.toLongOrNull() ?: 0L
            if (id <= 0) return@withContext Result.failure(Exception("服务商 ID 无效"))
            val curEnabled = provider["isEnabled"]?.toBoolean() ?: true
            val body = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("name", JsonPrimitive(provider["name"] ?: ""))
                put("type", JsonPrimitive(provider["type"] ?: "OpenAI Compatible"))
                put("baseUrl", JsonPrimitive(provider["baseUrl"] ?: ""))
                put("port", JsonPrimitive(provider["port"] ?: ""))
                put("isEnabled", JsonPrimitive(!curEnabled))
                put("orderIndex", JsonPrimitive(provider["orderIndex"]?.toIntOrNull() ?: 0))
                put("chatPath", JsonPrimitive(provider["chatPath"] ?: ""))
                provider["customId"]?.let { put("customId", JsonPrimitive(it)) }
                provider["ownerId"]?.let { put("ownerId", JsonPrimitive(it.toLongOrNull() ?: 0L)) }
            }
            val r = call(site, "/api/providers", "POST", body)
            if (r.isOk()) Result.success(if (curEnabled) "服务商已停用" else "服务商已启用")
            else Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
        }

    /**
     * ★ v3.18.41 修正契约：模型 toggle 用的是**模型数字 id**（不是 providerId+modelId），
     * 线上真实接口 POST /api/models/toggle 只认 body.id。
     */
    suspend fun toggleModel(site: RemoteSite, model: Map<String, String>): Result<String> =
        withContext(Dispatchers.IO) {
            val id = model["id"]?.toLongOrNull() ?: 0L
            if (id <= 0) return@withContext Result.failure(Exception("模型 ID 无效"))
            val curEnabled = model["isEnabled"]?.toBoolean() ?: true
            val body = buildJsonObject {
                put("id", JsonPrimitive(id))
                put("enabled", JsonPrimitive(!curEnabled))
            }
            val r = call(site, "/api/models/toggle", "POST", body)
            if (r.isOk()) Result.success(if (curEnabled) "模型已停用" else "模型已启用")
            else Result.failure(Exception(r.message().ifBlank { "HTTP ${r.code}" }))
        }

    /** 触发远端服务商模型同步（线上真实路径 /api/providers/{id}/sync） */
    suspend fun syncRemoteModels(site: RemoteSite, providerId: Any): Result<String> =
        postAction(site, "/api/providers/$providerId/sync")

    // ==================== 远程运行状态（供通知栏同步） ====================

    /**
     * ★ v3.18.41 拉取线上网关实时状态快照。
     * 对应线上 GET /api/status 的 data 字段。
     * 返回人类可读摘要 + 结构化字段，供 APP 通知栏展示「线上在线/当前模型/版本」。
     */
    data class RemoteStatus(
        val ok: Boolean,
        val online: Boolean = false,
        val version: String = "",
        val running: Boolean = false,
        val uptimeSec: Long = 0,
        val activeModel: String = "",
        val runtimeActive: String = "",
        val runtimeActiveAt: Long = 0,
        val inflightCount: Int = 0,
        val role: String = "",
        val domain: String = "",
        val serverIp: String = "",
        val gatewayPort: String = "",
        val message: String = ""
    ) {
        fun summary(): String = buildString {
            append(if (online) "🟢 在线" else "🔴 离线")
            if (!online) {
                if (message.isNotBlank()) { append(" · "); append(message) }
                return@buildString
            }
            if (version.isNotBlank()) { append(" · v"); append(version) }
            if (!running) append(" · 网关未运行")
            val m = runtimeActive.ifBlank { activeModel }
            if (m.isNotBlank()) { append(" · 模型 "); append(m) }
            if (inflightCount > 0) { append(" · 在途 "); append(inflightCount) }
            if (uptimeSec > 0) {
                append(" · 运行 ")
                val h = uptimeSec / 3600
                val mm = (uptimeSec % 3600) / 60
                if (h > 0) append("${h}h") else append("${mm}m")
            }
        }
    }

    /** 拉取远程状态（可用站点 token；失败不抛异常，返回 ok=false） */
    suspend fun fetchRemoteStatus(site: RemoteSite): RemoteStatus =
        withContext(Dispatchers.IO) {
            val r = call(site, "/api/status")
            val dataEl = r.data()
            val o = dataEl as? JsonObject
            if (r.code == -1) {
                return@withContext RemoteStatus(false, message = "无法连接 ${site.normalizedBase()}")
            }
            if (o == null) {
                return@withContext RemoteStatus(false, message = "HTTP ${r.code}")
            }
            // 兼容两种外壳：data{...}（线上实际）或 顶层{...}
            val root = o
            fun s(k: String): String = contentOf(root[k]) ?: ""
            RemoteStatus(
                ok = true,
                online = true,
                version = s("version"),
                running = s("running") == "true" || runCatching { (root["running"] as? JsonPrimitive)?.content }.getOrNull() == "true",
                uptimeSec = s("uptime").toLongOrNull() ?: 0L,
                activeModel = s("activeModel"),
                runtimeActive = s("runtimeActive"),
                runtimeActiveAt = s("runtimeActiveAt").toLongOrNull() ?: 0L,
                inflightCount = s("inflightCount").toIntOrNull() ?: 0,
                role = s("role"),
                domain = s("serverDomain"),
                serverIp = s("serverIp"),
                gatewayPort = s("gatewayPort")
            )
        }
}