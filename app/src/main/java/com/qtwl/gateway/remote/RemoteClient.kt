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
    val lastError: String = ""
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
        prefs.edit().putString("remote_sites_json", json.encodeToString(list)).apply()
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

    suspend fun toggleProvider(site: RemoteSite, id: Any, enabled: Boolean): Result<String> =
        postAction(
            site, "/api/providers/$id/toggle",
            buildJsonObject { put("enabled", JsonPrimitive(enabled)) }
        )

    suspend fun toggleModel(site: RemoteSite, providerId: Any, modelId: String, enabled: Boolean): Result<String> =
        postAction(
            site, "/api/models/toggle",
            buildJsonObject {
                put("providerId", JsonPrimitive(providerId.toString()))
                put("modelId", JsonPrimitive(modelId))
                put("enabled", JsonPrimitive(enabled))
            }
        )

    suspend fun syncRemoteModels(site: RemoteSite, providerId: Any): Result<String> =
        postAction(site, "/api/models/sync/$providerId")
}