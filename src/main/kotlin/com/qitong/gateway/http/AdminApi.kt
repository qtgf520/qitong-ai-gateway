package com.qitong.gateway.http

import com.qitong.gateway.auth.AuthManager
import com.qitong.gateway.db.Database
import com.qitong.gateway.model.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respondText
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Web 后台管理 API —— 服务商/模型/测速/密钥/路由规则/用户/统计
 * 所有接口需登录鉴权（Authorization: Bearer <token> 或 Cookie qt_session）
 */
object AdminApi {

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val strictJson = Json { ignoreUnknownKeys = true }

    // ============ 通用响应 ============

    suspend fun ok(call: ApplicationCall, data: Any? = null, msg: String = "ok") {
        respondJson(call, buildJsonObject {
            put("code", JsonPrimitive(0))
            put("msg", JsonPrimitive(msg))
            if (data != null) put("data", encodeElement(data))
        }, 200)
    }

    suspend fun fail(call: ApplicationCall, msg: String, status: Int = 400, code: Int = -1) {
        respondJson(call, buildJsonObject {
            put("code", JsonPrimitive(code))
            put("msg", JsonPrimitive(msg))
        }, status)
    }

    suspend fun respondJson(call: ApplicationCall, body: JsonObject, status: Int) {
        try {
            call.respondText(body.toString(), ContentType.Application.Json.withCharset(Charsets.UTF_8), HttpStatusCode.fromValue(status))
        } catch (_: Exception) {}
    }

    /** ★ v1.174 暴露供 Main 复用（递归序列化 Map<String,Any?> 等） */
    fun encodeElementPublic(data: Any?): JsonElement = encodeElement(data)

    private fun encodeElement(data: Any?): JsonElement = when (data) {
        null -> JsonNull
        is JsonElement -> data
        is String -> JsonPrimitive(data)
        is Int -> JsonPrimitive(data)
        is Long -> JsonPrimitive(data)
        is Boolean -> JsonPrimitive(data)
        is Double -> JsonPrimitive(data)
        is Float -> JsonPrimitive(data)
        is List<*> -> JsonArray(data.map { encodeElement(it) })
        is Map<*, *> -> buildJsonObject {
            data.forEach { (k, v) -> put(k?.toString() ?: "", encodeElement(v)) }
        }
        is Provider -> encodeElement(providerToMap(data))
        is AiModel -> encodeElement(modelToMap(data))
        is ApiKeyEntry -> encodeElement(apiKeyToMap(data))
        is RoutingRule -> encodeElement(ruleToMap(data))
        is User -> encodeElement(mapOf(
            "id" to data.id,
            "username" to data.username,
            "role" to data.role,
            "displayName" to data.displayName,
            "createdAt" to data.createdAt,
            "lastLoginAt" to data.lastLoginAt,
            "quotaLimit" to data.quotaLimit,
            "quotaUsed" to data.quotaUsed,
            "bindModels" to data.bindModels
        ))
        is Persona -> encodeElement(mapOf(
            "id" to data.id,
            "userId" to data.userId,
            "name" to data.name,
            "age" to data.age,
            "personality" to data.personality,
            "tone" to data.tone,
            "background" to data.background,
            "openness" to data.openness,
            "conscientiousness" to data.conscientiousness,
            "extraversion" to data.extraversion,
            "agreeableness" to data.agreeableness,
            "neuroticism" to data.neuroticism,
            "memoryEnabled" to data.memoryEnabled,
            "updatedAt" to data.updatedAt
        ))
        is Conversation -> encodeElement(mapOf(
            "id" to data.id,
            "title" to data.title,
            "createdAt" to data.createdAt,
            "updatedAt" to data.updatedAt
        ))
        is ChatMessage -> encodeElement(mapOf(
            "id" to data.id,
            "conversationId" to data.conversationId,
            "role" to data.role,
            "content" to data.content,
            "modelId" to data.modelId,
            "createdAt" to data.createdAt
        ))
        is TokenUsage -> encodeElement(mapOf(
            "id" to data.id,
            "modelKey" to data.modelKey,
            "modelName" to data.modelName,
            "providerId" to data.providerId,
            "promptTokens" to data.promptTokens,
            "completionTokens" to data.completionTokens,
            "totalTokens" to data.totalTokens,
            "uploadBytes" to data.uploadBytes,
            "downloadBytes" to data.downloadBytes,
            "apiKeyLabel" to data.apiKeyLabel,
            "createdAt" to data.createdAt
        ))
        else -> JsonPrimitive(data.toString())
    }
private fun providerToMap(p: Provider) = mapOf(
        "id" to p.id, "name" to p.name, "type" to p.type, "baseUrl" to p.baseUrl,
        "port" to p.port, "apiKey" to (p.apiKey ?: ""), "isEnabled" to p.isEnabled,
        "orderIndex" to p.orderIndex, "chatPath" to (p.chatPath ?: ""),
        "supportsSystemRole" to p.supportsSystemRole, "customId" to p.customId,
        "ownerId" to p.ownerId, "isPublic" to p.isPublic
    )

    private fun modelToMap(m: AiModel) = mapOf(
        "id" to m.id, "providerId" to m.providerId, "modelId" to m.modelId,
        "displayName" to m.displayName, "isDefault" to m.isDefault,
        "syncStatus" to m.syncStatus, "isEnabled" to m.isEnabled,
        "customAlias" to m.customAlias, "useProxy" to m.useProxy,
        "contextWindow" to m.contextWindow, "ownerId" to m.ownerId,
        "isPublic" to m.isPublic, "price" to m.price,
        "authorizedUsers" to m.authorizedUsers
    )

    private fun apiKeyToMap(k: ApiKeyEntry) = mapOf(
        "key" to k.key, "label" to k.label, "enabled" to k.enabled,
        "allowedModels" to k.allowedModels, "qtaiSjAccess" to k.qtaiSjAccess,
        "createdAt" to k.createdAt, "ownerId" to k.ownerId
    )

    private fun ruleToMap(r: RoutingRule) = mapOf(
        "id" to r.id, "name" to r.name, "enabled" to r.enabled,
        "priority" to r.priority,
        "pathPattern" to r.pathPattern, "modelPattern" to r.modelPattern,
        "apiKeyPattern" to r.apiKeyPattern, "providerId" to r.providerId,
        "targetModelKey" to r.targetModelKey, "action" to r.action,
        "blockMessage" to r.blockMessage, "createdAt" to r.createdAt,
        "ownerId" to r.ownerId
    )

    // ============ 权限引擎（多租户 + 细粒度权限位） ============

    /** 全部系统级权限位 */
    object Perm {
        const val P_MANAGE = "provider.manage"   // 管理服务商（含系统级）
        const val M_MANAGE = "model.manage"      // 管理模型（含系统级）
        const val SYS_CONFIG = "system.config"   // 修改网关设置
        const val K_MANAGE = "keys.manage"       // 管理API密钥（含系统级）
        const val R_MANAGE = "rules.manage"      // 管理路由规则（含系统级）
        const val U_MANAGE = "users.manage"      // 用户管理
        const val SYS_SPEED = "system.speedtest" // 全局测速（含强制池）
        const val DATA_EXPORT = "data.export"    // 数据导出
    }

    /** 判断用户是否拥有某系统级权限（admin 天然拥有全部） */
    fun hasPerm(user: User, perm: String): Boolean =
        user.role == "admin" || user.permissions.contains(perm)

    /** 判断用户能否管理该资源（owner=0 表示系统资源） */
    fun canManageResource(user: User, perm: String, ownerId: Long): Boolean {
        if (user.role == "admin") return true
        return if (ownerId == 0L) hasPerm(user, perm)
        else ownerId == user.id
    }

    /** 解析 JSON 数组字段（如 bindModels/permissions） */
    private fun parseStringList(element: JsonElement?): List<String> = try {
        strictJson.decodeFromString<List<String>>(element.toString())
    } catch (_: Exception) { emptyList() }

    // ============ 服务商 CRUD（多租户） ============

    /** 获取可见服务商：admin=全部；普通用户=系统+公用+自己私有（key 一律脱敏，除非是自己的） */
    /** ★ v1.173 Key 掩码：保留前6后4便于识别，中间 ****（管理员也不例外，一律脱敏） */
    private fun maskApiKey(key: String?): String {
        val k = key ?: ""
        return if (k.length <= 10) "****" else k.take(6) + "****" + k.takeLast(4)
    }

    fun getVisibleProviders(database: Database, user: User): List<Map<String, Any?>> {
        // admin=全部；普通用户=系统+公用+自己私有（★ v1.173 key 一律脱敏，不再直接明文展示，管理员也不例外）
        val rows = if (user.role == "admin") database.getProviders()
            else database.getVisibleProviders(user.id)
                .filter { it.isPublic || it.ownerId == user.id || it.ownerId == 0L && hasPerm(user, Perm.P_MANAGE) }
        return rows.map { p ->
            providerToMap(p).toMutableMap().apply {
                // ★ v1.173 安全脱敏：任何人（含管理员）都看不到完整 key，只能看到掩码
                this["apiKey"] = maskApiKey(p.apiKey)
                // canReveal：当前用户能否凭密码提取完整 key（私有=属主本人；系统=有管理权限者）
                this["canReveal"] = (p.ownerId > 0 && p.ownerId == user.id) || (p.ownerId == 0L && hasPerm(user, Perm.P_MANAGE))
                val owner = if (p.ownerId > 0) database.getUserById(p.ownerId) else null
                this["ownerName"] = owner?.username ?: (if (p.ownerId == 0L) "系统" else "未知")
            }
        }
    }

    /** ★ v1.173 密码验证提取服务商完整 Key：私有=属主本人验自己密码；系统=有管理权限者验自己密码 */
    fun revealProviderKey(database: Database, user: User, providerId: Long, password: String): Pair<Boolean, String?> {
        val p = database.getProviderById(providerId) ?: return false to "服务商不存在"
        if (password.isBlank()) return false to "请输入登录密码"
        val checker = when {
            // 私有服务商：只有添加者（属主）本人能提取，验证属主密码（其他人即使管理员也不行）
            p.ownerId > 0 -> if (p.ownerId == user.id) user else return false to "仅该服务商添加者本人可提取完整Key"
            // 系统服务商：需要有管理权限，验证当前登录者自己的密码（防止管理员之间互窥）
            else -> if (hasPerm(user, Perm.P_MANAGE)) user else return false to "无权限提取该系统服务商Key"
        }
        if (!org.mindrot.jbcrypt.BCrypt.checkpw(password, checker.passwordHash)) return false to "登录密码错误"
        return true to (p.apiKey ?: "")
    }

    fun saveProvider(database: Database, body: JsonObject, user: User): Long {
        val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        // owner 判定：新建设为当前用户私有（除非用户拥有 provider.manage 且显式声明 ownerId=0 才建系统资源）
        val ownerId = if (id > 0) {
            database.getProviderById(id)?.ownerId ?: user.id
        } else if (hasPerm(user, Perm.P_MANAGE) && body["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() == 0L) {
            0L
        } else {
            user.id
        }
        // 权限校验：非 admin 只能管理自己 owner 的资源；系统资源需权限位
        if (!canManageResource(user, Perm.P_MANAGE, ownerId)) return -1
        // key 保持：编辑时若前端提交空或 **** 则保留原key（防止覆盖）
        val existing = if (id > 0) database.getProviderById(id) else null
        var apiKey = body["apiKey"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        // ★ v1.173 掩码（含 ****）视为未修改，保留原 key
        if (apiKey == null || apiKey.contains("****")) apiKey = existing?.apiKey
        val p = Provider(
            id = id,
            name = body["name"]?.jsonPrimitive?.content ?: "",
            type = body["type"]?.jsonPrimitive?.content ?: "OpenAI Compatible",
            baseUrl = body["baseUrl"]?.jsonPrimitive?.content ?: "",
            port = body["port"]?.jsonPrimitive?.content ?: "",
            apiKey = apiKey,
            isEnabled = body["isEnabled"]?.let { parseBool(it) } ?: true,
            orderIndex = body["orderIndex"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            chatPath = body["chatPath"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            supportsSystemRole = body["supportsSystemRole"]?.let { parseBool(it) } ?: false,
            customId = body["customId"]?.jsonPrimitive?.content ?: "",
            ownerId = ownerId,
            isPublic = body["isPublic"]?.let { parseBool(it) } ?: false
        )
        return if (id > 0) {
            database.updateProvider(p); id
        } else {
            database.addProvider(p)
        }
    }

    fun deleteProvider(database: Database, id: Long, user: User): Boolean {
        val existing = database.getProviderById(id) ?: return false
        if (!canManageResource(user, Perm.P_MANAGE, existing.ownerId)) return false
        database.deleteModelsByProvider(id)
        database.deleteProvider(id)
        return true
    }

    private fun parseBool(e: JsonElement): Boolean = when {
        e is JsonPrimitive && e.isString -> e.content == "true" || e.content == "1"
        e is JsonPrimitive -> e.content.toBooleanStrictOrNull() ?: (e.content == "1")
        else -> false
    }

    // ============ 模型 CRUD（多租户） ============

    /** 获取可见模型：admin=全部；普通用户=系统公用+公用+自己私有（含属主用户名）；末尾附 qtai-sj 自动化切换
     *  ★ v1.173 按当前用户隐藏：隐藏的模型默认过滤掉，includeHidden=true 时返回并带 hidden 标记（非全局，各用户独立） */
    fun getVisibleModels(database: Database, user: User, includeHidden: Boolean = false): List<Map<String, Any?>> {
        val qtaiVirtual = mutableMapOf<String, Any>(
            "id" to -1L, "modelId" to "qtai-sj", "displayName" to "🔄 自动化切换",
            "providerId" to 0L, "isPublic" to true, "isEnabled" to true, "isDefault" to false,
            "ownerId" to 0L, "ownerName" to "系统", "price" to 0.0, "contextWindow" to 0,
            "customAlias" to "", "virtual" to true
        )
        val hiddenIds = database.getHiddenModelIds(user.id)
        if (user.role == "admin") {
            val list = database.getModels()
                .filter { includeHidden || !hiddenIds.contains(it.id) }
                .map { m ->
                modelToMap(m).toMutableMap().apply {
                    // ★ v1.173 当前用户隐藏标记
                    this["hidden"] = hiddenIds.contains(m.id)
                    val owner = if (m.ownerId > 0) database.getUserById(m.ownerId) else null
                    this["ownerName"] = owner?.username ?: (if (m.ownerId == 0L) "系统" else "未知")
                    // ★ v1.106 服务商 P 标识（对外对接看得到挂在哪个服务商）
                    val prov = database.getProviderById(m.providerId)
                    this["providerLabel"] = if (prov != null && prov.customId.isNotBlank()) prov.customId else "P${m.providerId}"
                }
            }.toMutableList()
            list.add(qtaiVirtual)
            return list
        }
        val providerIds = database.getVisibleProviders(user.id)
            .filter { it.isPublic || it.ownerId == user.id || it.ownerId == 0L && hasPerm(user, Perm.P_MANAGE) }
            .map { it.id }
        val list = database.getVisibleModels(user.id)
            .filter { m ->
                (includeHidden || !hiddenIds.contains(m.id)) &&
                (m.ownerId == user.id || m.isPublic || (m.ownerId == 0L && m.isPublic) ||
                m.providerId in providerIds || m.authorizedUsers.contains(user.id))   // ★ v1.105 授权用户可见
            }
            .map { m ->
                modelToMap(m).toMutableMap().apply {
                    // ★ v1.173 当前用户隐藏标记
                    this["hidden"] = hiddenIds.contains(m.id)
                    val owner = if (m.ownerId > 0) database.getUserById(m.ownerId) else null
                    this["ownerName"] = owner?.username ?: (if (m.ownerId == 0L) "系统" else "未知")
                    // ★ v1.105 授权用户显示为可读用户名列表
                    this["authorizedNames"] = m.authorizedUsers.mapNotNull { uid -> database.getUserById(uid)?.username }.joinToString(",")
                    // ★ v1.106 服务商 P 标识（对外对接看得到挂在哪个服务商）
                    val prov = database.getProviderById(m.providerId)
                    this["providerLabel"] = if (prov != null && prov.customId.isNotBlank()) prov.customId else "P${m.providerId}"
                }
            }.toMutableList()
        list.add(qtaiVirtual)
        return list
    }

    fun saveModel(database: Database, body: JsonObject, user: User): Long {
        val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        // owner 判定：新建模型归属=其服务商归属（模型从属于服务商）
        val ownerId = if (id > 0) {
            database.getModelById(id)?.ownerId ?: user.id
        } else {
            val providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
            database.getProviderById(providerId)?.ownerId ?: run {
                if (hasPerm(user, Perm.M_MANAGE) && body["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() == 0L) 0L else user.id
            }
        }
        if (!canManageResource(user, Perm.M_MANAGE, ownerId)) return -1
        // 价格：默认0=按价格表；自定义值>0
        val price = body["price"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: 0.0
        val m = AiModel(
            id = id,
            providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0,
            modelId = body["modelId"]?.jsonPrimitive?.content ?: "",
            displayName = body["displayName"]?.jsonPrimitive?.content ?: "",
            isDefault = body["isDefault"]?.let { parseBool(it) } ?: false,
            syncStatus = body["syncStatus"]?.jsonPrimitive?.content ?: "Pending",
            isEnabled = body["isEnabled"]?.let { parseBool(it) } ?: true,
            customAlias = body["customAlias"]?.jsonPrimitive?.content ?: "",
            useProxy = body["useProxy"]?.let { parseBool(it) } ?: true,
            contextWindow = body["contextWindow"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4096,
            ownerId = ownerId,
            isPublic = body["isPublic"]?.let { parseBool(it) } ?: false,
            price = price,
            // ★ v1.105 授权用户列表（JSON数组，解析user ID列表）
            authorizedUsers = runCatching {
                body["authorizedUsers"]?.jsonPrimitive?.content?.let { s ->
                    kotlinx.serialization.json.Json.decodeFromString<List<Long>>(s)
                } ?: emptyList()
            }.getOrElse { emptyList() },
            supportsVision = body["supportsVision"]?.let { parseBool(it) } ?: false,
            supportsAudio = body["supportsAudio"]?.let { parseBool(it) } ?: false,
            supportsVideo = body["supportsVideo"]?.let { parseBool(it) } ?: false
        )
        return if (id > 0) {
            database.updateModel(m); id
        } else {
            database.addModel(m)
        }
    }

    fun deleteModel(database: Database, id: Long, user: User): Boolean {
        val existing = database.getModelById(id) ?: return false
        if (!canManageResource(user, Perm.M_MANAGE, existing.ownerId)) return false
        database.deleteModel(id)
        return true
    }

    /** 切换模型启停（对齐原APP toggleModel） */
    fun toggleModel(database: Database, id: Long, user: User): Boolean? {
        val model = database.getModelById(id) ?: return null
        if (!canManageResource(user, Perm.M_MANAGE, model.ownerId)) return false
        database.updateModel(model.copy(isEnabled = !model.isEnabled))
        return model.isEnabled
    }

    /** 同步结果（count=新增数，error=失败原因，null 表示成功） */
    data class SyncResult(val count: Int, val error: String? = null)

    /**
     * 同步服务商模型列表（调上游 /v1/models）
     * ★ v1.166 修复「服务商无法获取模型」：直连优先+代理兜底双通道；区分 HTTP 状态码/网络异常/解析失败；
     *   兼容 OpenAI data[] 与 Ollama models[] 两种返回格式；返回具体错误原因
     */
    suspend fun syncProviderModels(database: Database, providerId: Long): SyncResult {
        val provider = database.getProviderById(providerId) ?: return SyncResult(0, "服务商不存在")
        val url = (provider.resolvedBaseUrl.trimEnd('/')) + "/v1/models"

        // 双通道：直连优先（聊天转发大多数走直连），失败再走代理兜底，保证同步与转发通道一致
        val clients = listOf(
            "直连" to com.qitong.gateway.network.UpstreamClient.getClient(false),
            "代理" to com.qitong.gateway.network.UpstreamClient.getClient(true)
        )

        var lastErr = "网络连接失败"
        for ((label, client) in clients) {
            val request = okhttp3.Request.Builder().url(url).get()
                .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                .addHeader("Accept", "application/json")
                .build()
            val response = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { client.newCall(request).execute() }.getOrNull()
            }
            if (response == null) {
                lastErr = "${label}通道请求失败（网络不通或超时）"
                continue
            }
            val code = response.code
            val bodyStr = runCatching { response.body?.string() }.getOrNull() ?: ""
            response.close()
            if (!response.isSuccessful) {
                lastErr = "${label}通道 HTTP $code：${httpStatusHint(code)}"
                // 401/403 明确鉴权失败，换通道也一样，直接返回
                if (code == 401 || code == 403) return SyncResult(0, lastErr)
                continue
            }
            if (bodyStr.isBlank()) { lastErr = "${label}通道返回空响应"; continue }

            // 解析：优先 OpenAI data[]，兼容 Ollama models[]
            return try {
                val root = strictJson.parseToJsonElement(bodyStr).jsonObject
                val data = root["data"]?.jsonArray ?: root["models"]?.jsonArray
                if (data == null) {
                    SyncResult(0, "返回格式无法识别（期望 OpenAI data[] 或 Ollama models[]），响应前200字符：${bodyStr.take(200)}")
                } else {
                    var count = 0
                    for (item in data) {
                        val obj = item.jsonObject
                        val modelId = obj["id"]?.jsonPrimitive?.content ?: obj["name"]?.jsonPrimitive?.content ?: continue
                        val display = obj["display_name"]?.jsonPrimitive?.content ?: obj["name"]?.jsonPrimitive?.content ?: modelId
                        if (database.getModelByKey(providerId, modelId) == null) {
                            // ★ v1.271 根因修复：上游 /v1/models 返回里提取真实 context_window，
                            //   不再用 AiModel 默认值 4096（旧版 668 个模型全被 4096 占位值污染，
                            //   导致长对话被硬截断、模型不断丢上文）。
                            //   兼容 OpenAI 的 context_length / max_context_length / max_tokens 三种字段名。
                            val ctxRaw = obj["context_window"]?.jsonPrimitive?.content
                                ?: obj["context_length"]?.jsonPrimitive?.content
                                ?: obj["max_context_length"]?.jsonPrimitive?.content
                                ?: obj["max_tokens"]?.jsonPrimitive?.content
                            val ctx = ctxRaw?.toIntOrNull()?.takeIf { it > 0 } ?: 4096
                            database.addModel(AiModel(
                                providerId = providerId, modelId = modelId,
                                displayName = display, syncStatus = "Synced",
                                contextWindow = ctx
                            ))
                            count++
                        }
                    }
                    SyncResult(count)
                }
            } catch (e: Exception) {
                SyncResult(0, "解析响应失败：${e.message?.take(100)}")
            }
        }
        return SyncResult(0, lastErr)
    }

    private fun httpStatusHint(code: Int): String = when (code) {
        401 -> "API Key 无效或未提供，请检查服务商秘钥"
        403 -> "无权限访问该服务商模型列表"
        404 -> "该服务商不支持 /v1/models 接口"
        429 -> "请求过于频繁（限流），请稍后再试"
        in 500..599 -> "服务商服务器错误"
        else -> "未知错误"
    }

    /** 批量测速（三指标：TTFT/TPS/总耗时，串行测试全部启用模型） */
    suspend fun speedTest(database: Database): List<Map<String, Any?>> {
        val results = GatewayScheduler.refreshHealthCache(database, force = true)
        GatewayScheduler.buildPipelineSortedModels(database)
        return results.map {
            mapOf(
                "modelId" to it.modelId,
                "providerId" to it.providerId,
                "ttftMs" to it.ttftMs,
                "tps" to it.tps,
                "totalMs" to it.totalMs,
                "latencyMs" to (if (it.isHealthy) it.totalMs else -1),
                "isHealthy" to it.isHealthy,
                "successCount" to it.successCount
            )
        }
    }

    /**
     * 单模型测速（对齐原APP：测一个测一个，前端逐个调用逐个显示）
     * 测完立即写入 healthCache + 更新排行榜
     */
    suspend fun speedTestOneModel(database: Database, providerId: Long, modelId: String,
                                  autoClose: Boolean = false, autoEnable: Boolean = true): Map<String, Any?> {
        val model = database.getModelByKey(providerId, modelId)
            ?: return mapOf("modelId" to modelId, "providerId" to providerId,
                "isHealthy" to false, "ttftMs" to -1L, "tps" to 0.0, "totalMs" to -1L,
                "displayName" to modelId, "msg" to "模型不存在")
        val provider = database.getProviderById(providerId)
            ?: return mapOf("modelId" to modelId, "providerId" to providerId,
                "isHealthy" to false, "ttftMs" to -1L, "tps" to 0.0, "totalMs" to -1L,
                "displayName" to model.displayName, "msg" to "服务商不存在")
        // ★ v1.269 多通道测速：文本必测；支持图片/语音/视频的模型额外测对应通道
        //   只要任一通道通 = 模型可用（避免「文本偶发失败但图片正常」被误判死）
        var textHealth = GatewayScheduler.ModelHealth(model.modelId, model.providerId, Long.MAX_VALUE, -1, 0.0, -1, 0, System.currentTimeMillis(), false)
        var visionOk = false; var audioOk = false; var videoOk = false
        val channelResults = mutableMapOf<String, Boolean>()
        if (provider.isEnabled) {
            // 文本通道（重试 1 次）
            for (attempt in 1..2) {
                val hr = GatewayScheduler.measureModel(model, provider)
                if (hr.isHealthy) { textHealth = hr; break }
                textHealth = hr
                if (attempt < 2) kotlinx.coroutines.delay(400)
            }
            channelResults["text"] = textHealth.isHealthy
            // ★ 多模态通道补测（仅当模型声明支持时）：用最小图片/音频/视频探针验证通道是否真通
            //   ★ v1.273 文本通了也照测，保证测速页/首页能显示真实测通的模态图标
            if (model.supportsVision) {
                visionOk = runCatching { GatewayScheduler.probeModality(model, provider, "vision") }.getOrDefault(false)
                channelResults["vision"] = visionOk
            }
            if (model.supportsAudio) {
                audioOk = runCatching { GatewayScheduler.probeModality(model, provider, "audio") }.getOrDefault(false)
                channelResults["audio"] = audioOk
            }
            if (model.supportsVideo) {
                videoOk = runCatching { GatewayScheduler.probeModality(model, provider, "video") }.getOrDefault(false)
                channelResults["video"] = videoOk
            }
        }
        // ★ v1.270 通道汇总修正：通道数 = 真实通过的通道个数（文本失败不再硬算 1 通道）
        //   文本通道也算一个通道；任一通道通 = 模型可用
        val anyChannelOk = textHealth.isHealthy || visionOk || audioOk || videoOk
        val channelCount = (if (textHealth.isHealthy) 1 else 0) + (if (visionOk) 1 else 0) + (if (audioOk) 1 else 0) + (if (videoOk) 1 else 0)
        // ★ v1.273 通道位掩码（前端渲染真实测通的模态图标）
        var channelMask = 0
        if (textHealth.isHealthy) channelMask = channelMask or GatewayScheduler.ChBit.TEXT
        if (visionOk) channelMask = channelMask or GatewayScheduler.ChBit.VISION
        if (audioOk) channelMask = channelMask or GatewayScheduler.ChBit.AUDIO
        if (videoOk) channelMask = channelMask or GatewayScheduler.ChBit.VIDEO
        println("[SpeedTest] ${providerId}::$modelId 通道结果 text=${textHealth.isHealthy} vision=$visionOk audio=$audioOk video=$videoOk → 可用=$anyChannelOk($channelCount 通道 mask=$channelMask)")
        // 健康缓存以「任一通道通」为准（这样故障转移/排行榜能反映真实可用性）
        val h = textHealth.copy(isHealthy = anyChannelOk, channelCount = channelCount, channelMask = channelMask)
        synchronized(GatewayScheduler.healthCache) {
            GatewayScheduler.healthCache[GatewayScheduler.routeKey(model.providerId, model.modelId)] = h
        }
        // 测速历史落库（含通道明细）
        runCatching {
            database.addSpeedHistory(com.qitong.gateway.model.SpeedHistory(
                modelKey = GatewayScheduler.routeKey(model.providerId, model.modelId),
                modelName = model.modelId,
                providerId = model.providerId,
                ttftMs = textHealth.ttftMs.toInt(),
                tps = textHealth.tps,
                totalMs = textHealth.totalMs.toInt(),
                success = anyChannelOk,
                measuredAt = System.currentTimeMillis()
            ))
        }
        // ★ v1.269 自动启停（基于通道判定）：
        //   autoEnable：任一通道通 且 当前停用 → 自动启用（这是你要的"通道满足条件自动启用"）
        //   autoClose ：全通道都不通 且 连续 2 次 → 才自动停用（防误杀）
        var finalEnabled = model.isEnabled
        if (anyChannelOk && !model.isEnabled && autoEnable) {
            database.updateModel(model.copy(isEnabled = true)); finalEnabled = true
            runCatching { database.setConfig("model_fail_streak_$providerId::$modelId", "0") }
            println("[SpeedTest] ${providerId}::$modelId 通道可用($channelCount 通道) → 自动启用")
        } else if (!anyChannelOk && model.isEnabled && autoClose) {
            val streakKey = "model_fail_streak_$providerId::$modelId"
            val streak = (database.getConfig(streakKey, "0").toIntOrNull() ?: 0) + 1
            if (streak >= 2) {
                database.updateModel(model.copy(isEnabled = false)); finalEnabled = false
                runCatching { database.setConfig(streakKey, "0") }
                println("[SpeedTest] ${providerId}::$modelId 全通道不可用×${streak} → 自动停用")
            } else {
                runCatching { database.setConfig(streakKey, streak.toString()) }
                println("[SpeedTest] ${providerId}::$modelId 全通道不可用第${streak}次（未达2次不停用）")
            }
        } else if (anyChannelOk) {
            runCatching { database.setConfig("model_fail_streak_$providerId::$modelId", "0") }
        }
        return mapOf(
            "id" to model.id,
            "modelId" to model.modelId,
            "providerId" to model.providerId,
            "displayName" to model.displayName,
            "ttftMs" to textHealth.ttftMs,
            "tps" to textHealth.tps,
            "totalMs" to textHealth.totalMs,
            "latencyMs" to (if (h.isHealthy) textHealth.totalMs else -1),
            "isHealthy" to anyChannelOk,
            "channelCount" to channelCount,
            "channelMask" to channelMask,
            "channelDetail" to channelResults,
            "enabled" to finalEnabled,
            "failReason" to textHealth.failReason,
            "msg" to (if (anyChannelOk) "测速通过（${channelCount} 通道）"
                else if (textHealth.failReason.isNotEmpty()) "不可用：${textHealth.failReason}"
                else "全部通道不可用")
        )
    }

    /** 待测速模型列表（全部模型：启用+停用都测，admin=全部；普通用户=公用+自己的；★v1.231 停用模型也进测速队列，方便 autoEnable 可用自动启用；★v1.231 带上次测速结果（healthCache），前端直接渲染保留上次状况） */
    fun getSpeedTestModels(database: Database, user: com.qitong.gateway.model.User?): List<Map<String, Any?>> {
        val all = database.getModels()
        val visible = if (user?.role == "admin") all
        else if (user != null) all.filter { m -> m.isPublic || m.ownerId == user.id }
        else all.filter { it.isPublic }
        return visible.map { m ->
            val p = database.getProviderById(m.providerId)
            val key = GatewayScheduler.routeKey(m.providerId, m.modelId)
            val h = GatewayScheduler.healthCache[key]
            // ★ v1.274 内存无记录（如刚重启）时回落最近一次落库的测速历史，保证测速页不因重启丢失实测通道
            val lastHist = if (h == null) runCatching { database.getSpeedHistoryByModel(key, 1).firstOrNull() }.getOrNull() else null
            mapOf(
                "id" to m.id,
                "modelId" to m.modelId,
                "providerId" to m.providerId,
                "displayName" to m.displayName.ifBlank { m.modelId },
                "providerName" to (p?.name ?: "P${m.providerId}"),
                "enabled" to m.isEnabled,
                "customAlias" to m.customAlias,
                // ★ v1.262 模态能力（测速排行展示：文本/图片/语音/视频，任一满足即可测速）
                "supportsVision" to m.supportsVision,
                "supportsAudio" to m.supportsAudio,
                "supportsVideo" to m.supportsVideo,
                // 上次测速结果：★v1.275 内存无记录（刚重启）时全部字段回落落库历史，避免"有通道图标却显示未测速"的自相矛盾
                "lastHealthy" to (h?.isHealthy ?: (lastHist?.success ?: false)),
                "lastTtftMs" to (h?.ttftMs ?: (lastHist?.ttftMs?.toLong() ?: -1L)),
                "lastTps" to (h?.tps ?: (lastHist?.tps ?: 0.0)),
                "lastTotalMs" to (h?.totalMs ?: (lastHist?.totalMs?.toLong() ?: -1L)),
                "lastCheckTime" to (h?.lastCheckTime ?: (lastHist?.measuredAt ?: 0L)),
                // ★ v1.270 上次测速真实通过的通道数（healthCache.channelCount，实测写入；0=未测或全失败）
                "lastChannelCount" to (h?.channelCount ?: (lastHist?.let { cnt -> var c = 0; var m = cnt.channelMask; while (m > 0) { c += m and 1; m = m shr 1 }; c } ?: 0)),
                // ★ v1.273 上次测速真实通过的通道位掩码（1=文本 2=图片 4=语音 8=视频），前端据此类目精确打勾
                "lastChannelMask" to (h?.channelMask ?: (lastHist?.channelMask ?: 0)),
                // ★ v1.276 上次测速失败原因（地域限制/鉴权失败/超时…），刷新后仍能看到人话原因
                "lastFailReason" to (h?.failReason ?: "")
            )
        }
    }

    /** 传输明细（对齐原APP TokenUsage：每一次调用一条，含上传/下载字节与 token；admin=全部，普通用户=自己） */
    fun getUsageRecent(database: Database, user: com.qitong.gateway.model.User?, limit: Int = 200): List<Map<String, Any?>> {
        val list = if (user?.role == "admin") database.getTokenUsageRecent(limit)
        else if (user != null) database.getTokenUsageRecentByUser(user.id, limit)
        else database.getTokenUsageRecent(limit)
        return list.map { t ->
            mapOf(
                "id" to t.id,
                "modelKey" to t.modelKey,
                "modelName" to t.modelName,
                "providerId" to t.providerId,
                "promptTokens" to t.promptTokens,
                "completionTokens" to t.completionTokens,
                "totalTokens" to t.totalTokens,
                "uploadBytes" to t.uploadBytes,
                "downloadBytes" to t.downloadBytes,
                "apiKeyLabel" to t.apiKeyLabel,
                "userId" to t.userId,
                "cost" to t.cost,
                "createdAt" to t.createdAt
            )
        }
    }

    /**
     * 批量测速（对齐原APP batchTestAllModels）：
     * 逐个串行测试全部模型，通过的自动启用(isEnabled=true)，失败的可选自动关闭(isEnabled=false)
     * 三指标：TTFT/TPS/总耗时
     */
    suspend fun batchSpeedTest(database: Database, autoClose: Boolean): List<Map<String, Any?>> {
        val allModels = database.getModels()
        val results = mutableListOf<Map<String, Any?>>()
        for (model in allModels) {
            val provider = database.getProviderById(model.providerId)
            var h: GatewayScheduler.ModelHealth? = null
            if (provider != null && provider.isEnabled) {
                h = GatewayScheduler.measureModel(model, provider)
            } else {
                h = GatewayScheduler.ModelHealth(model.modelId, model.providerId, Long.MAX_VALUE, -1, 0.0, -1, 0, System.currentTimeMillis(), false)
            }
            val ok = h.isHealthy
            // 通过→自动启用；失败→可选自动关闭
            if (ok && !model.isEnabled) {
                database.updateModel(model.copy(isEnabled = true))
            } else if (!ok && autoClose && model.isEnabled) {
                database.updateModel(model.copy(isEnabled = false))
            }
            results.add(mapOf(
                "id" to model.id,
                "modelId" to model.modelId,
                "providerId" to model.providerId,
                "displayName" to model.displayName,
                "ttftMs" to h.ttftMs,
                "tps" to h.tps,
                "totalMs" to h.totalMs,
                "latencyMs" to (if (ok) h.totalMs else -1),
                "isHealthy" to ok,
                // ★ v1.276 携带失败原因（地域限制/鉴权失败/超时/连接失败…），前端显示人话原因而非笼统"失败"
                "failReason" to h.failReason,
                "enabled" to (if (ok) true else if (autoClose) false else model.isEnabled)
            ))
        }
        // 刷新健康缓存和排行榜
        GatewayScheduler.refreshHealthCache(database, force = true)
        GatewayScheduler.buildPipelineSortedModels(database)
        return results
    }

    // ============ 配置 ============

    fun getAllConfig(database: Database): Map<String, String> = database.getAllConfig()

    fun setConfig(database: Database, key: String, value: String) {
        database.setConfig(key, value)
    }

    fun setConfigs(database: Database, body: JsonObject) {
        body.forEach { (k, v) ->
            database.setConfig(k, when {
                v is JsonPrimitive && v.isString -> v.content
                else -> v.toString()
            })
        }
    }

    // ============ 统计 ============

    fun getStats(database: Database, user: com.qitong.gateway.model.User? = null): JsonObject = buildJsonObject {
        val usageSummary = if (user != null && user.role != "admin") database.getTokenUsageByUser(user.id)
            else database.getTokenUsageSummary()
        val providers = if (user != null && user.role != "admin") database.getVisibleProviders(user.id) else database.getProviders()
        val models = if (user != null && user.role != "admin") database.getVisibleModels(user.id) else database.getModels()

        put("providers", JsonPrimitive(providers.size))
        put("models", JsonPrimitive(models.size))
        put("enabledModels", JsonPrimitive(models.count { it.isEnabled }))
        put("conversations", JsonPrimitive(database.getConversations().size))
        put("usage", JsonArray(usageSummary.map { row ->
            buildJsonObject {
                row.forEach { (k, v) -> put(k, encodeElement(v)) }
            }
        }))
        put("totalCost", JsonPrimitive(usageSummary.sumOf { (it["cost"] as? Number)?.toDouble() ?: 0.0 }))
        put("totalUpload", JsonPrimitive(GatewayProxy.totalUploadBytes))
        put("totalDownload", JsonPrimitive(GatewayProxy.totalDownloadBytes))
        put("uptime", JsonPrimitive((System.currentTimeMillis() - GatewayProxy.startTime) / 1000))
        // ★ v1.267 首页排行榜改下发「全量已启用模型」（健康在前/未测其次/失败在后），让用户看到哪些能用哪些不能用
        put("pipelineSorted", JsonArray(GatewayScheduler.buildFullRankList(database).map { JsonPrimitive(it) }))
        // ★ v1.111 性能监控（对齐运行时监控）：JVM 内存/线程/GC/总请求量/响应缓存命中
        runCatching {
            val rt = Runtime.getRuntime()
            val totalMem = rt.totalMemory()
            val freeMem = rt.freeMemory()
            val usedMem = totalMem - freeMem
            val maxMem = rt.maxMemory()
            val memBean = java.lang.management.ManagementFactory.getMemoryMXBean()
            val heap = memBean.heapMemoryUsage
            val threads = java.lang.management.ManagementFactory.getThreadMXBean().threadCount
            val gcCount = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount }
            val cacheStats = database.getResponseCacheStats()
            put("perf", buildJsonObject {
                put("memUsedMB", JsonPrimitive(usedMem / 1024 / 1024))
                put("memTotalMB", JsonPrimitive(totalMem / 1024 / 1024))
                put("memMaxMB", JsonPrimitive(maxMem / 1024 / 1024))
                put("heapUsedMB", JsonPrimitive(heap.used / 1024 / 1024))
                put("threads", JsonPrimitive(threads))
                put("gcCount", JsonPrimitive(gcCount))
                put("reqUploadMB", JsonPrimitive(GatewayProxy.totalUploadBytes / 1024 / 1024))
                put("reqDownloadMB", JsonPrimitive(GatewayProxy.totalDownloadBytes / 1024 / 1024))
                put("cacheTotal", JsonPrimitive(cacheStats.first))
                put("cacheHits", JsonPrimitive(cacheStats.second))
            })
        }
        // 按 API Key 分组的用量（对齐原APP apiKeyUsageRows；admin=全部，普通用户=自己）
        val apiKeyUsage = if (user != null && user.role != "admin") database.getTokenUsageByApiKeyForUser(user.id)
            else database.getTokenUsageByApiKey()
        put("apiKeyUsage", JsonArray(apiKeyUsage.map { row ->
            buildJsonObject {
                row.forEach { (k, v) -> put(k, encodeElement(v)) }
            }
        }))
    }

    // ============ 密钥（多租户） ============

    fun getVisibleApiKeys(database: Database, user: User): List<Map<String, Any?>> {
        if (user.role == "admin") {
            return database.getApiKeys().map { k ->
                apiKeyToMap(k).toMutableMap().apply {
                    // 显示属主用户名
                    val owner = if (k.ownerId > 0) database.getUserById(k.ownerId) else null
                    this["ownerName"] = owner?.username ?: (if (k.ownerId == 0L) "系统" else "未知")
                }
            }
        }
        return database.getApiKeysByOwner(user.id).map { k ->
            apiKeyToMap(k).toMutableMap().apply {
                this["ownerName"] = user.username
            }
        }
    }

    fun addApiKey(database: Database, body: JsonObject, user: User): Boolean {
        val key = body["key"]?.jsonPrimitive?.content ?: return false
        // 系统密钥需 keys.manage 权限；否则归属当前用户
        val ownerId = if (hasPerm(user, Perm.K_MANAGE) && body["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() == 0L) 0L else user.id
        val e = ApiKeyEntry(
            key = key,
            label = body["label"]?.jsonPrimitive?.content ?: "",
            enabled = body["enabled"]?.let { parseBool(it) } ?: true,
            allowedModels = body["allowedModels"]?.let {
                try { strictJson.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { emptyList() }
            } ?: emptyList(),
            qtaiSjAccess = body["qtaiSjAccess"]?.let { parseBool(it) } ?: true,
            ownerId = ownerId
        )
        return database.addApiKey(e)
    }

    fun deleteApiKey(database: Database, key: String, user: User): Boolean {
        val existing = database.getApiKeys().firstOrNull { it.key == key } ?: return false
        if (!canManageResource(user, Perm.K_MANAGE, existing.ownerId)) return false
        database.deleteApiKey(key)
        return true
    }

    fun updateApiKey(database: Database, body: JsonObject, user: User): Boolean {
        val key = body["key"]?.jsonPrimitive?.content ?: return false
        val existing = database.getApiKeys().firstOrNull { it.key == key } ?: return false
        if (!canManageResource(user, Perm.K_MANAGE, existing.ownerId)) return false
        val e = ApiKeyEntry(
            key = key,
            label = body["label"]?.jsonPrimitive?.content ?: existing.label,
            enabled = body["enabled"]?.let { parseBool(it) } ?: existing.enabled,
            allowedModels = body["allowedModels"]?.let {
                try { strictJson.decodeFromString<List<String>>(it.toString()) } catch (_: Exception) { existing.allowedModels }
            } ?: existing.allowedModels,
            qtaiSjAccess = body["qtaiSjAccess"]?.let { parseBool(it) } ?: existing.qtaiSjAccess,
            ownerId = existing.ownerId
        )
        return database.updateApiKey(e)
    }

    // ============ 路由规则（多租户） ============

    fun getVisibleRules(database: Database, user: User): List<Map<String, Any?>> {
        if (user.role == "admin") return database.getRoutingRules().map { ruleToMap(it) }
        return database.getVisibleRoutingRules(user.id).map { ruleToMap(it) }
    }

    fun saveRule(database: Database, body: JsonObject, user: User): Long {
        val id = body["id"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        val ownerId = if (id > 0) {
            database.getRoutingRules().firstOrNull { it.id == id }?.ownerId ?: user.id
        } else if (hasPerm(user, Perm.R_MANAGE) && body["ownerId"]?.jsonPrimitive?.content?.toLongOrNull() == 0L) {
            0L
        } else {
            user.id
        }
        if (!canManageResource(user, Perm.R_MANAGE, ownerId)) return -1
        val r = RoutingRule(
            id = id,
            name = body["name"]?.jsonPrimitive?.content ?: "新规则",
            enabled = body["enabled"]?.let { parseBool(it) } ?: true,
            priority = body["priority"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0,
            pathPattern = body["pathPattern"]?.jsonPrimitive?.content ?: "",
            modelPattern = body["modelPattern"]?.jsonPrimitive?.content ?: "",
            apiKeyPattern = body["apiKeyPattern"]?.jsonPrimitive?.content ?: "",
            providerId = body["providerId"]?.jsonPrimitive?.content?.toLongOrNull(),
            targetModelKey = body["targetModelKey"]?.jsonPrimitive?.content ?: "",
            action = body["action"]?.jsonPrimitive?.content ?: "route",
            blockMessage = body["blockMessage"]?.jsonPrimitive?.content ?: "",
            ownerId = ownerId
        )
        return if (id > 0) {
            // 更新逻辑：删除重建
            database.deleteRoutingRule(id)
            database.addRoutingRule(r.copy(id = 0))
        } else {
            database.addRoutingRule(r)
        }
    }

    fun deleteRule(database: Database, id: Long, user: User): Boolean {
        val existing = database.getRoutingRules().firstOrNull { it.id == id } ?: return false
        if (!canManageResource(user, Perm.R_MANAGE, existing.ownerId)) return false
        database.deleteRoutingRule(id)
        return true
    }

    // ============ 用户管理 ============

    fun getUsers(database: Database): List<Map<String, Any?>> = database.getUsers().map {
        mapOf(
            "id" to it.id, "username" to it.username, "role" to it.role,
            "displayName" to it.displayName, "createdAt" to it.createdAt, "lastLoginAt" to it.lastLoginAt,
            "quotaLimit" to it.quotaLimit, "quotaUsed" to it.quotaUsed, "plan" to it.plan, "planExpireAt" to it.planExpireAt, "bindModels" to it.bindModels,
            "permissions" to it.permissions, "balance" to it.balance, "totalRecharge" to it.totalRecharge,
            "inviteCode" to it.inviteCode, "inviterId" to it.inviterId, "commissionRate" to it.commissionRate,
            "email" to it.email, "notifyEnabled" to it.notifyEnabled
        )
    }

    /** 代理的下级用户列表（自己开的号/邀请的号） */
    fun getUsersByInviter(database: Database, inviterId: Long): List<Map<String, Any?>> = database.getUsersByInviter(inviterId).map {
        mapOf(
            "id" to it.id, "username" to it.username, "role" to it.role,
            "displayName" to it.displayName, "createdAt" to it.createdAt, "lastLoginAt" to it.lastLoginAt,
            "quotaLimit" to it.quotaLimit, "quotaUsed" to it.quotaUsed, "plan" to it.plan, "planExpireAt" to it.planExpireAt, "bindModels" to it.bindModels,
            "permissions" to it.permissions, "balance" to it.balance, "totalRecharge" to it.totalRecharge,
            "inviteCode" to it.inviteCode, "inviterId" to it.inviterId, "commissionRate" to it.commissionRate,
            "email" to it.email, "notifyEnabled" to it.notifyEnabled
        )
    }

    // ============ 聊天 ============

    fun getConversations(database: Database): List<Map<String, Any?>> = database.getConversations().map {
        mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt, "updatedAt" to it.updatedAt)
    }

    /** 按用户获取会话（多租户隔离） */
    fun getConversationsForUser(database: Database, userId: Long): List<Map<String, Any?>> = database.getConversationsByUser(userId).map {
        mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt, "updatedAt" to it.updatedAt)
    }

    fun createConversation(database: Database, title: String = "新对话", userId: Long? = null): Long = database.addConversation(title, userId)

    fun getConversation(database: Database, id: Long): Map<String, Any?> = mapOf(
        "conversation" to (database.getConversationById(id)?.let {
            mapOf("id" to it.id, "title" to it.title, "createdAt" to it.createdAt, "updatedAt" to it.updatedAt)
        }),
        "messages" to database.getMessagesByConversation(id).map {
            mapOf(
                "id" to it.id, "conversationId" to it.conversationId, "role" to it.role,
                "content" to it.content, "modelId" to it.modelId, "createdAt" to it.createdAt,
                "parentId" to it.parentId,
                "content_blocks" to (if (it.role == "assistant") com.qitong.gateway.chat.StructuredBlocks.parseToBlockMaps(it.content) else null)
            )
        }
    )

    fun deleteConversation(database: Database, id: Long) {
        database.deleteConversation(id)
    }

    fun renameConversation(database: Database, id: Long, title: String) {
        database.updateConversationTitle(id, title)
    }

    /** 内置聊天：调用网关转发并保存消息（按用户隔离 + 人格注入） */
    suspend fun chat(database: Database, body: JsonObject, user: User?): Map<String, Any?> {
        val userId = user?.id ?: 0
        // conversationId<=0 时新建会话（避免外键约束失败）
        val rawConvId = body["conversationId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        val conversationId = if (rawConvId > 0 && database.getConversationById(rawConvId) != null) rawConvId
            else database.addConversation("新对话", userId)
        val userContent = body["content"]?.jsonPrimitive?.content ?: ""
        val modelId = body["model"]?.jsonPrimitive?.content ?: ""
        val stream = body["stream"]?.let { parseBool(it) } ?: false
        // ★ v1.184 管道预检：限流 Stage 真正接管内置聊天（登录用户按配额检查；管理员不限）
        if (userId > 0) {
            val gateBlocked = com.qitong.gateway.pipeline.PipelineGate.precheck(
                "chat", userId, "user$userId", (user?.role == "admin" || user?.role == "agent"), userContent, database
            )
            if (gateBlocked != null) {
                return mapOf("conversationId" to conversationId, "reply" to gateBlocked, "error" to gateBlocked)
            }
        }
        // ★ v1.178 统一消息管道：内置聊天渠道消息进入事件（事件总线已挂载，订阅者可监听/统计）
        if (userId > 0) {
            runCatching {
                com.qitong.gateway.pipeline.GatewayEventBus.publish(
                    com.qitong.gateway.pipeline.GatewayEventBus.Events.MESSAGE_RECEIVED,
                    mapOf("ctx" to com.qitong.gateway.pipeline.MsgContext(
                        channel = "chat", userId = userId, userOpenid = "user$userId",
                        text = userContent.take(200), isAdmin = (user?.role == "admin" || user?.role == "agent"),
                        convKey = "chat:$conversationId"
                    ))
                )
            }
        }
        // ★ v86 树形分支：regenFrom=重生成基点消息ID（截断其后并重新生成）；parentId=父消息ID
        val regenFrom = body["regenFrom"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        val parentId = body["parentId"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0
        if (regenFrom > 0) {
            // 重生成：删除基点之后所有消息（形成新分叉）
            database.truncateMessagesAfter(conversationId, regenFrom)
        }

        // 自动生成标题：新建会话且标题仍是"新对话"时，用用户首条消息前 18 字作标题
        if (rawConvId <= 0 && userContent.isNotBlank()) {
            val title = userContent.trim().replace(Regex("\\s+"), " ").take(18)
            database.updateConversationTitle(conversationId, title)
        }

        // 保存用户消息（v86：带父消息ID 支持树形分叉）
        database.addMessage(ChatMessage(conversationId = conversationId, role = "user", content = userContent, modelId = modelId, parentId = parentId))

        // 人格注入 + 远程控制（喊人格名直接触发）
        val persona = if (userId > 0) database.getPersona(userId) else null
        val personaName = persona?.name?.trim() ?: ""
        // 远程控制：消息以人格名开头（如 "綦小桐，你好"）→ 强制使用大脑绑定模型
        var effectiveModel = modelId.ifBlank { "qtai-sj" }
        if (personaName.isNotBlank() && userContent.startsWith(personaName)) {
            effectiveModel = "qtai-sj"  // 强制走大脑
        }

        // 构造 OpenAI 请求体（注入用户人格）
        val messages = database.getMessagesByConversation(conversationId).map {
            buildJsonObject {
                put("role", JsonPrimitive(it.role))
                put("content", JsonPrimitive(it.content))
            }
        }.toMutableList()
        // ★ v1.175 修复「内置聊天不会调用工具」：注入沙盒 SYSTEM_PROMPT（含全部工具知识库，linux_run 等在此）——
        //   此前内置聊天只在 QQ/微信注入沙盒提示词，AdminApi.chat 漏了，导致内置聊天模型看不到任何工具、从不输出调用标签
        messages.add(0, buildJsonObject {
            put("role", JsonPrimitive("system"))
            put("content", JsonPrimitive(com.qitong.gateway.sandbox.SandboxEngine.SYSTEM_PROMPT))
        })
        if (persona != null && (persona.name.isNotBlank() || persona.background.isNotBlank())) {
            val sb = StringBuilder()
            if (persona.name.isNotBlank()) sb.append("你的名字是${persona.name}。")
            if (persona.age.isNotBlank()) sb.append("年龄${persona.age}。")
            if (persona.personality.isNotBlank()) sb.append("性格：${persona.personality}。")
            if (persona.tone.isNotBlank()) sb.append("语气风格：${persona.tone}。")
            if (persona.background.isNotBlank()) sb.append("背景：${persona.background}")
            val sysMsg = buildJsonObject {
                put("role", JsonPrimitive("system"))
                put("content", JsonPrimitive(sb.toString()))
            }
            messages.add(0, sysMsg)
        }
        // 注入大脑记忆（★ 默认启用：未建人格也注入，qtai-sj 同样有记忆）
        val memoryEnabled = persona?.memoryEnabled ?: true  // 默认开启
        if (userId > 0 && memoryEnabled) {
            val memCfg = database.getMemoryConfig(userId)
            val memEnabled = memCfg["enabled"] as? Boolean ?: true
            val modelIndependent = memCfg["modelIndependent"] as? Boolean ?: false
            if (memEnabled) {
                val allMems = database.getMemories(userId, 30)
                val filtered = if (modelIndependent && effectiveModel.isNotBlank() && effectiveModel != "qtai-sj") {
                    allMems.filter { m -> (m["modelId"] as? String ?: "").isBlank() || (m["modelId"] as? String ?: "") == effectiveModel }
                } else allMems
                if (filtered.isNotEmpty()) {
                    // ★ v1.166 注入带来源标记（对齐大脑模块建议1）：【历史记忆·日期】让模型分清历史与当下
                    val msb = StringBuilder("\n\n## 🧠 用户历史记忆（共${filtered.size}条，按用户独立存储）\n")
                    msb.append("以下是该用户过去与你的对话记忆（带日期的历史记录，注意区分「之前说过」和「现在在说」），回复时自然运用：\n")
                    filtered.take(15).forEach { m ->
                        val title = m["title"] as? String ?: ""
                        val content = m["content"] as? String ?: ""
                        val ts = m["timestamp"] as? Long ?: 0L
                        val dateStr = if (ts > 0) {
                            val sdf = java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                            sdf.format(java.util.Date(ts))
                        } else ""
                        val srcTag = if (dateStr.isNotBlank()) "【历史记忆·$dateStr】" else "【历史记忆】"
                        if (content.isNotBlank()) msb.append("  • $srcTag${if (title.isNotBlank()) "$title：" else ""}$content\n")
                    }
                    messages.add(buildJsonObject {
                        put("role", JsonPrimitive("system"))
                        put("content", JsonPrimitive(msb.toString()))
                    })
                }
                // ★ v1.166 注入滚动摘要（对齐大脑模块建议3：结构化摘要替代原文堆叠，token 降一个数量级）
                runCatching {
                    val summaries = database.getMemorySummaries(userId, 3)
                    if (summaries.isNotEmpty()) {
                        val ssb = StringBuilder("\n\n## 📝 历史对话摘要（近期话题总结）\n")
                        summaries.forEach { s ->
                            val c = s["content"] as? String ?: ""
                            if (c.isNotBlank()) ssb.append("  • $c\n")
                        }
                        messages.add(buildJsonObject {
                            put("role", JsonPrimitive("system"))
                            put("content", JsonPrimitive(ssb.toString()))
                        })
                    }
                }
                // ★ v1.166 记忆淘汰：每轮检查，importance 优先保留（防止 25 轮填满后高分被砍）
                runCatching { database.trimMemories(userId, 50) }
            }
        }
        // ★ v1.232 P0-A 记忆自动检索：知识库 BM25 命中【相关记忆】注入（已有则跳过、异常吞掉、不影响回复）
        runCatching {
            val memSec = com.qitong.gateway.kb.MemoryRetriever.retrieve(database, userId, userContent)
            if (memSec.isNotBlank() && messages.none { it is JsonObject && (it["role"]?.jsonPrimitive?.content ?: "") == "system" && (it["content"]?.jsonPrimitive?.content ?: "").contains("【相关记忆】") }) {
                messages.add(buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put("content", JsonPrimitive(memSec))
                })
            }
        }
        // 注入技能池提示（让大脑能用技能）★ 默认注入（即使未建人格）
        val skillPrompt = SkillRegistry.buildSkillPrompt()
        if (memoryEnabled) {
            messages.add(buildJsonObject {
                put("role", JsonPrimitive("system"))
                put("content", JsonPrimitive(skillPrompt))
            })
        }
        // 注入用户自定义技能（按用户隔离，用户自己添加的技能，直接按描述执行）
        if (userId > 0) {
            val customRaw = database.getUserConfig(userId, "custom_skills", "[]")
            val customArr = try {
                kotlinx.serialization.json.Json.decodeFromString<JsonArray>(customRaw)
            } catch (_: Exception) { JsonArray(emptyList()) }
            if (customArr.isNotEmpty()) {
                val csb = StringBuilder("\n\n## 🧰 用户自定义技能（共${customArr.size}个）\n")
                csb.append("以下是用户自己定义的技能，当用户的消息命中触发词或描述意图时，请直接按执行描述完成操作：\n")
                customArr.forEach { item ->
                    val obj = item.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.content ?: ""
                    val desc = obj["description"]?.jsonPrimitive?.content ?: ""
                    val trigs = obj["triggers"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().joinToString("、")
                    if (name.isNotBlank()) csb.append("  • 技能【$name】" + (if (trigs.isNotBlank()) " （触发词：$trigs）" else "") + "\n")
                    if (desc.isNotBlank()) csb.append("    执行：$desc\n")
                }
                messages.add(buildJsonObject {
                    put("role", JsonPrimitive("system"))
                    put("content", JsonPrimitive(csb.toString()))
                })
            }
        }
        // ★ v1.177 主动回忆：用户消息提到「上次/之前/说好」等回顾词 → 自动检索高价值记忆注入本次上下文，让模型自然接话
        if (userId > 0 && memoryEnabled) {
            runCatching {
                val recall = database.recallMemories(userId, userContent, 3)
                if (recall.isNotBlank()) {
                    messages.add(buildJsonObject {
                        put("role", JsonPrimitive("system"))
                        put("content", JsonPrimitive("以下是用户过往向你透露/约定的信息，若与本轮话题相关，自然地接话；不相关则忽略：\n$recall"))
                    })
                }
            }
        }
        // ★ v1.194 知识库 RAG 自动检索：用户提问时按当前消息检索知识库（公开库+用户自己的库），命中则注入上下文
        runCatching {
            val kbBases = database.getKbBases(if (user?.role == "admin") 0L else userId)
                .filter { (it["docCount"] as? Number)?.toInt() ?: 0 > 0 }
            if (kbBases.isNotEmpty() && userContent.trim().length >= 2) {
                val kbIds = kbBases.mapNotNull { (it["id"] as? Number)?.toLong() }
                val results = database.searchKbAcross(kbIds, userContent, 3)
                if (results.isNotEmpty()) {
                    val kbPrompt = StringBuilder("\n\n## 📚 知识库检索结果（基于你的文档资料，回答时优先参考）\n")
                    results.take(6).forEachIndexed { i, r ->
                        val content = (r["content"] as? String ?: "").trim()
                        if (content.isNotBlank()) {
                            kbPrompt.append("[${i + 1}·${r["kbName"]}·${r["docTitle"]}] ").append(content.take(400)).append("\n")
                        }
                    }
                    messages.add(buildJsonObject {
                        put("role", JsonPrimitive("system"))
                        put("content", JsonPrimitive(kbPrompt.toString()))
                    })
                }
            }
        }
        val requestBody = buildJsonObject {
            put("model", JsonPrimitive(effectiveModel))
            put("messages", JsonArray(messages))
            put("stream", JsonPrimitive(stream))
            put("max_tokens", JsonPrimitive(4096))
        }
        val skillResults = mutableListOf<Map<String, String>>()

        // 调用上游（可见模型 = 公用 + 自己的；大脑绑定优先）
        val proxy = GatewayProxy(database)
        val allModels = database.getEnabledModels()
        val visibleModels = if (user?.role == "admin") allModels
            else if (userId > 0) allModels.filter { it.isPublic || it.ownerId == userId }
            else allModels.filter { it.isPublic }
        // ★ v1.166 大脑绑定（qtai-sj 专用配置）最高优先：用户绑定了大脑模型 → 无论是否喊人格名都优先用大脑模型
        // 对齐原APP：qtai-sj 专用配置（qtai_brain）决定 qtai-sj 用哪个模型，其次强制池，再活跃，最后智能路由
        // ★ v1.166 记录是否 qtai-sj：决定 buildAttemptModels 是否整体走强制池（具体模型不接管）
        val isQtaiSj = effectiveModel == "qtai-sj"
        val brainKey = if (userId > 0) database.getUserConfig(userId, "qtai_brain", "") else ""
        val attemptModels = if (brainKey.isNotBlank()) {
            // 直接解析大脑绑定模型
            val brainModels = visibleModels.filter { "${it.providerId}::${it.modelId}" == brainKey || it.modelId == brainKey }
            if (brainModels.isNotEmpty()) brainModels else proxy.buildAttemptModels(visibleModels, effectiveModel, null, userId, "", isQtaiSj)
        } else {
            // ★ v97 智能路由：传入用户消息按复杂度自动选模型（简单走轻快、复杂走强模型）
            proxy.buildAttemptModels(visibleModels, proxy.resolveModelId(effectiveModel, visibleModels, userId, userContent), null, userId, "", isQtaiSj)
        }
        if (attemptModels.isEmpty()) return mapOf("conversationId" to conversationId, "error" to "No available model", "reply" to "没有可用模型，请先测速或添加服务商")

        var lastResult: String? = null
        var lastReasoning: String? = null
        for (targetModel in attemptModels) {
            val provider = database.getProviderById(targetModel.providerId) ?: continue
            if (!provider.isEnabled) continue
            try {
                val upstreamUrl = provider.resolvedBaseUrl.trimEnd('/')
                val chatPath = provider.chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
                val finalBody = proxy.sanitizeRequestBody(requestBody.toString())
                    .replace("\"model\":\"qtai-sj\"", "\"model\":\"${targetModel.modelId}\"")
                val client = com.qitong.gateway.network.UpstreamClient.getClient(targetModel.useProxy)
                val req = okhttp3.Request.Builder()
                    .url("$upstreamUrl$chatPath")
                    .post(finalBody.toByteArray(Charsets.UTF_8).toRequestBody(JSON_CT))
                    .apply { if (!provider.apiKey.isNullOrBlank()) header("Authorization", "Bearer ${provider.apiKey}") }
                    .build()
                val resp = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { client.newCall(req).execute() }.getOrNull()
                } ?: continue
                if (resp.isSuccessful) {
                    val respBody = resp.body?.string() ?: "{}"
                    resp.close()
                    val msgObj = try {
                        strictJson.parseToJsonElement(respBody).jsonObject["choices"]?.jsonArray?.get(0)?.jsonObject
                            ?.get("message")?.jsonObject
                    } catch (_: Exception) { null }
                    val content = msgObj?.get("content")?.jsonPrimitive?.content
                    val answer = content ?: runCatching {
                        strictJson.parseToJsonElement(respBody).jsonObject["choices"]?.jsonArray?.get(0)?.jsonObject
                            ?.get("text")?.jsonPrimitive?.content
                    }.getOrNull() ?: "(空响应)"
                    // 抓取思考链（DeepSeek/Qwen 等返回 reasoning_content / reasoning / think）
                    val reasoning = msgObj?.get("reasoning_content")?.jsonPrimitive?.content
                        ?: msgObj?.get("reasoning")?.jsonPrimitive?.content
                        ?: msgObj?.get("think")?.jsonPrimitive?.content
                        ?: msgObj?.get("thinking")?.jsonPrimitive?.content
                    if (!reasoning.isNullOrBlank()) lastReasoning = reasoning
                    lastResult = answer
                    database.addMessage(ChatMessage(
                        conversationId = conversationId, role = "assistant", content = answer, modelId = targetModel.modelId
                    ))
                    GatewayScheduler.markModelSuccess(targetModel.modelId, targetModel.providerId, 0)
                    break
                } else {
                    resp.close()
                }
            } catch (_: Exception) {
                GatewayScheduler.markModelFailed(targetModel.modelId, targetModel.providerId)
            }
        }

        // 技能指令执行：从回复中提取【指令:编码】并执行
        if (lastResult != null) {
            val instructions = SkillRegistry.extractInstructions(lastResult!!)
            for ((code, param) in instructions) {
                val skill = SkillRegistry.getSkillByCode(code)
                if (skill != null) {
                    try {
                        val result = SkillExecutor.execute(database, code, param, userId)
                        skillResults.add(mapOf("code" to code, "name" to skill.name, "result" to result))
                    } catch (_: Exception) {
                        skillResults.add(mapOf("code" to code, "name" to skill.name, "result" to "技能执行失败"))
                    }
                }
            }
        }

        // ★ v48 内置聊天沙盒（★ v1.166 所有模型都启用：不配 QQ 机器人也能用全部工具，对齐微信 sandboxOn=true）
        if (lastResult != null) {
            val isAdmin = (user?.role == "admin" || user?.role == "agent")
            // ★ v96 自定义技能自动触发（对齐 QQ/微信）：skills 表技能命中触发词直接执行
            val customSkills = try { database.getSkills(userId) } catch (e: Exception) { emptyList() }
            val hitSkill = customSkills.filter { (it["enabled"] as? Boolean) == true }.firstOrNull { s ->
                val trig = (s["trigger"] as? String)?.trim() ?: ""
                val mt = (s["matchType"] as? String) ?: "contains"
                trig.isNotBlank() && when (mt) {
                    "contains" -> userContent.contains(trig, true)
                    "regex" -> runCatching { Regex(trig, RegexOption.IGNORE_CASE).containsMatchIn(userContent) }.getOrDefault(false)
                    else -> userContent.equals(trig, true)
                }
            }
            if (hitSkill != null) {
                val content = (hitSkill["content"] as? String) ?: ""
                val action = (hitSkill["action"] as? String) ?: "reply"
                val result = when (action) {
                    "skill" -> {
                        if (content.matches(Regex("\\d{6}"))) {
                            kotlinx.coroutines.runBlocking { SkillExecutor.execute(database, content, "", userId) }
                        } else {
                            com.qitong.gateway.sandbox.SandboxEngine.execute(content, emptyMap(), true, userId, database)
                        }
                    }
                    "reply" -> content
                    else -> com.qitong.gateway.http.WorkflowEngine.runStep(database, action, content)
                }
                skillResults.add(mapOf("code" to (hitSkill["name"] as? String ?: "skill"), "name" to (hitSkill["name"] as? String ?: ""), "result" to (result ?: "")))
                lastResult = "🧠 技能「${hitSkill["name"]}」已执行：\n" + (result ?: "✅ 技能执行完成")
            }
            // ★ v1.166 Agent 连贯循环：解析工具调用→执行→结果回填→再调模型继续（最多 8 轮，沙盒不会半路死掉）
            var agentLoop = 0
            // ★ v1.174 Agent 运行可视化：内置聊天渠道登记运行
            val agentRunId = com.qitong.gateway.http.AgentRunTracker.start("chat", "user$userId", user?.username ?: "user$userId", body["content"]?.jsonPrimitive?.content ?: "")
            com.qitong.gateway.http.AgentRunTracker.update(agentRunId, action = "收到消息，开始处理…")
            // ★ v1.169 修复「工具重复执行」：已执行调用签名集合——模型照抄上一轮调用标签/复述描述时
            //   parseCalls 按签名过滤已执行过的调用，同一工具不会被二次执行
            val executedSigs = mutableSetOf<String>()
            // ★ v1.232 P0-C 工具预算：本次运行累计实际执行工具数 + 跨轮被跳过数
            var runToolCount = 0
            var skippedCount = 0
            while (agentLoop < AgentLimits.MAX_ROUNDS_CHAT) {
                agentLoop++
                com.qitong.gateway.http.AgentRunTracker.update(agentRunId, round = agentLoop, action = "第 $agentLoop 轮 · 等模型回复中…")
                var calls = com.qitong.gateway.sandbox.SandboxEngine.parseCalls(lastResult!!, executedSigs)
                // ★ v1.232 P0-C 单轮工具预算：最多执行 MAX_TOOLS_PER_ROUND 个，超出的跳过
                if (calls.size > AgentLimits.MAX_TOOLS_PER_ROUND) {
                    val skipped = calls.size - AgentLimits.MAX_TOOLS_PER_ROUND
                    skippedCount += skipped
                    System.err.println("[Chat] 单轮工具预算用尽，跳过 $skipped 个调用")
                    calls = calls.take(AgentLimits.MAX_TOOLS_PER_ROUND)
                }
                if (calls.isEmpty()) break
                val sb = StringBuilder()
                for ((fn, args) in calls) {
                    com.qitong.gateway.http.AgentRunTracker.toolCall(agentRunId, fn, args.toString())
                    val r = com.qitong.gateway.sandbox.SandboxEngine.execute(fn, args, isAdmin, userId, database)
                    com.qitong.gateway.http.AgentRunTracker.toolResult(agentRunId, fn, r)
                    // ★ v1.169 登记已执行签名，防模型下一轮照抄标签/复述描述导致同一工具执行两遍
                    executedSigs.add(com.qitong.gateway.sandbox.SandboxEngine.callSignature(fn, args))
                    sb.append("【$fn 执行结果】\n$r\n")
                    runToolCount++ // ★ v1.232 P0-C 累计实际执行工具数
                    skillResults.add(mapOf("code" to fn, "name" to fn, "result" to r))
                    database.addOpLog(userId, user?.username ?: "user$userId", "沙盒调用", "[$fn] $args -> ${r.take(80)}", "")
                }
                // ★ v1.232 P0-C 总预算耗尽：本轮执行完强制收敛
                if (runToolCount >= AgentLimits.MAX_TOOLS_PER_RUN) {
                    System.err.println("[Chat] 工具总预算耗尽(${AgentLimits.MAX_TOOLS_PER_RUN})，已收敛")
                    break
                }
                val toolResult = sb.toString().trim()
                // ★ v1.169 回填前清洗已执行过的调用标签：防止调用标签在 lastResult 里累积，
                //   模型下一轮照抄旧标签 → 即便有 executedSigs 兜底，也尽量从源头不给模型照抄的机会
                lastResult = com.qitong.gateway.sandbox.SandboxEngine.cleanCallTags(lastResult ?: "") + "\n\n" + toolResult
                // 再调一次模型：基于工具结果继续（若还有工具调用则下轮循环执行，否则出最终答复）
                val continueResp = runCatching {
                    val continueBody = buildJsonObject {
                        put("model", JsonPrimitive(effectiveModel))
                        put("messages", JsonArray(messages + buildJsonObject {
                            put("role", JsonPrimitive("assistant"))
                            put("content", JsonPrimitive(lastResult.orEmpty()))
                        } + buildJsonObject {
                            put("role", JsonPrimitive("user"))
                            put("content", JsonPrimitive("【工具执行结果（内部参考，用户已实时看到）】\n$toolResult\n\n请基于以上真实结果继续决策：\n- 如果任务已完成 → 给你完整的最终答复（大白话，该长则长，不要复述工具原始输出，用你的话总结/解读/补充）\n- 如果还需更多操作 → 继续输出 [[沙盒:函数名(参数=值)]] 调用标签\n- 除继续调用外不要输出任何函数调用语法，只输出对用户说的话"))
                        }))
                        put("stream", JsonPrimitive(false))
                        put("max_tokens", JsonPrimitive(4096))
                    }
                    val bodyStr = kotlinx.serialization.json.Json.encodeToString(continueBody)
                    val req = okhttp3.Request.Builder()
                        .url("http://127.0.0.1:18889/v1/chat/completions")
                        .addHeader("Content-Type", "application/json")
                        .post(bodyStr.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    val resp = okhttp3.OkHttpClient().newCall(req).execute()
                    resp.use { r ->
                        if (r.isSuccessful) {
                            org.json.JSONObject(r.body?.string().orEmpty())
                                .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                                ?.optString("content")?.trim().orEmpty()
                        } else ""
                    }
                }.getOrNull() ?: ""
                if (continueResp.isBlank()) break
                lastResult = continueResp
            }
        }

        val finalReply = lastResult ?: "所有上游模型均不可用，请检查服务商配置"
        // ★ v1.178 统一消息管道：内置聊天渠道回复完成事件（订阅者可监听/统计/联动）
        runCatching {
            com.qitong.gateway.pipeline.GatewayEventBus.publish(
                com.qitong.gateway.pipeline.GatewayEventBus.Events.MESSAGE_REPLIED,
                mapOf(
                    "ctx" to com.qitong.gateway.pipeline.MsgContext(
                        channel = "chat", userId = userId, userOpenid = "user$userId",
                        text = userContent.take(200), isAdmin = (user?.role == "admin" || user?.role == "agent"),
                        convKey = "chat:$conversationId"
                    ),
                    "reply" to finalReply.take(300), "rounds" to 0, "toolCalls" to emptyList<String>()
                )
            )
        }
        return mapOf(
            "conversationId" to conversationId,
            "reply" to finalReply,
            "reasoning" to (lastReasoning ?: ""),
            "skills" to skillResults,
            "content_blocks" to com.qitong.gateway.chat.StructuredBlocks.parseToBlockMaps(finalReply)
        ).also {
            // ★ 操作日志全记录：每次 AI 对话都记录（管理员可查）
            if (userId > 0) {
                val u = database.getUserById(userId)
                database.addOpLog(
                    userId, u?.username ?: "user$userId",
                    "AI对话", "模型[$effectiveModel] 提问:${userContent.take(50)} → 回复:${(lastResult ?: "").take(30)}",
                    ""
                )
                // ★ 记忆自动保存：把用户对话存为短期记忆（供后续对话参考，默认启用）
                if (memoryEnabled && userContent.isNotBlank()) {
                    // ★ v1.166 importance 用弱规则计算（关键词命中 +1，基线 5，上限 9）
                    val imp = database.calcImportance(userContent, 5)
                    // ★ v1.177 记忆智能化：识别个人信息（名字/爱好/职业等）→ 存为高价值长期记忆，与普通寒暄分开
                    val infoType = database.classifyPersonalInfo(userContent)
                    val isPersonal = infoType != null
                    database.addMemory(
                        userId,
                        if (isPersonal) "个人信息·${infoType}" else "对话记录",
                        userContent.trim().take(200),
                        if (isPersonal) "long" else "short",
                        "neutral",
                        if (isPersonal) imp.coerceAtLeast(7) else imp,  // 个人信息 importance>=7 长期保留
                        "auto", "chat", effectiveModel
                    )
                    // ★ v1.166 滚动摘要：每 5 条新记忆自动压一条结构化摘要（token 降一个数量级，对齐大脑模块建议3）
                    runCatching {
                        val totalCount = database.getMemoriesCount(userId)
                        if (totalCount > 0 && totalCount % 5 == 0) {
                            // 取最近 5 条原文压成一句话摘要（不用 getMemories 避免触发 accessCount）
                            val recent = database.getMemoriesForSummary(userId, 5)
                            val summaryText = recent.joinToString("；") { it.take(40) }
                            if (summaryText.isNotBlank()) {
                                database.addMemorySummary(userId, "近期话题：$summaryText", "auto")
                            }
                        }
                    }
                }
            }
        }
    }

    private val JSON_CT = "application/json".toMediaType()
}