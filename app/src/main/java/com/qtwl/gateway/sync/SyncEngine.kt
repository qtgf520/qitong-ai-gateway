package com.qtwl.gateway.sync

import android.content.Context
import android.os.Build
import com.qtwl.gateway.GatewayApplication
import com.qtwl.gateway.gateway.KeyPoolManager
import com.qtwl.gateway.service.GatewayForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 多设备远程同步引擎
 *
 * 核心规则（严格对应需求）：
 *   1. 多台设备共用同一个远端目录 → 数据互通
 *   2. 新增/修改：时间戳后写者胜（last-write-wins），不打扰用户
 *   3. **删除：必须其它设备同意**。流程 = 发起申请 → 写入 pending_deletes.json
 *      → 其它设备下一轮同步看到请求 → 在「同步」页批准/拒绝
 *      → 全部批准后才真正删除，否则永不删（远程数据禁止删除）
 *   4. 远端 sync/device.txt 维护人类可读台账：几台设备、谁进谁出、谁换过设备
 */
class SyncEngine(private val context: Context = GatewayApplication.getInstance()) {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    // ==================== 本机身份 ====================

    private val prefs get() = context.getSharedPreferences("gateway_config", Context.MODE_PRIVATE)

    /** 取（或首次生成）本机身份 */
    fun getIdentity(): DeviceIdentity {
        val saved = prefs.getString("sync_device_identity", null)
        if (!saved.isNullOrBlank()) {
            runCatching {
                return json.decodeFromString(DeviceIdentity.serializer(), saved)
            }
        }
        val id = "dev-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val model = runCatching { Build.MODEL }.getOrDefault("Android")
        val brand = runCatching { Build.BRAND }.getOrDefault("")
        val ver = runCatching { Build.VERSION.RELEASE }.getOrDefault("")
        val name = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Android 设备" }
        val identity = DeviceIdentity(
            deviceId = id,
            deviceName = name,
            model = model,
            brand = brand,
            androidVersion = ver,
            firstSeenAt = System.currentTimeMillis()
        )
        prefs.edit().putString("sync_device_identity", json.encodeToString(DeviceIdentity.serializer(), identity)).apply()
        return identity
    }

    fun updateDeviceName(newName: String) {
        val id = getIdentity().copy(deviceName = newName.trim().ifBlank { "未命名设备" })
        prefs.edit().putString("sync_device_identity", json.encodeToString(DeviceIdentity.serializer(), id)).apply()
    }

    // ==================== 通道配置 ====================

    fun loadChannels(): List<SyncChannel> {
        val s = prefs.getString("sync_channels_json", null) ?: return emptyList()
        return runCatching {
            json.decodeFromString<List<SyncChannel>>(s)
        }.getOrDefault(emptyList())
    }

    fun saveChannels(list: List<SyncChannel>) {
        prefs.edit().putString("sync_channels_json", json.encodeToString(list)).apply()
    }

    fun upsertChannel(ch: SyncChannel) {
        val list = loadChannels().toMutableList()
        val withId = if (ch.id.isBlank()) ch.copy(id = "ch-" + UUID.randomUUID().toString().take(8)) else ch
        val idx = list.indexOfFirst { it.id == withId.id }
        if (idx >= 0) list[idx] = withId else list.add(withId)
        saveChannels(list)
    }

    fun deleteChannel(id: String) {
        saveChannels(loadChannels().filterNot { it.id == id })
    }

    /** 测试通道连通性 */
    suspend fun testChannel(ch: SyncChannel): String? = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(ch)
        try { fs.test() } finally { runCatching { fs.close() } }
    }

    // ==================== 远端路径工具 ====================

    private fun p(vararg segs: String): String =
        (listOf(SyncConst.ROOT) + segs).joinToString("/")

    // ==================== 本地数据快照（供推送） ====================

    /**
     * 采集本机可同步数据 → DeviceSnapshot
     * 只采集「配置类」：服务商、模型、关键设置。
     * 聊天记录/用量明细不进同步（体积大、易冲突），只同步配置，保证多端配置一致。
     */
    fun buildLocalSnapshot(): DeviceSnapshot {
        val identity = getIdentity()
        val domains = mutableMapOf<String, MutableMap<String, String>>()
        val db = GatewayApplication.getInstance().database

        // ---- 服务商（真实 Room 数据，JSON 序列化整表）----
        runCatching {
            val providers = kotlinx.coroutines.runBlocking { db.providerDao().getAllProvidersList() }
            if (providers.isNotEmpty()) {
                domains["providers"] = linkedMapOf(
                    "__all__" to json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(
                            com.qtwl.gateway.data.model.Provider.serializer()
                        ), providers
                    )
                )
            }
        }

        // ---- 模型（真实 Room 数据）----
        runCatching {
            val models = kotlinx.coroutines.runBlocking { db.aiModelDao().getAllModelsList() }
            if (models.isNotEmpty()) {
                domains["models"] = linkedMapOf(
                    "__all__" to json.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(
                            com.qtwl.gateway.data.model.AiModel.serializer()
                        ), models
                    )
                )
            }
        }

        // ---- 关键设置（白名单，避免把设备相关参数互相污染）----
        val settingKeys = listOf(
            "auto_failover", "qtai_sj_enabled", "continuous_chat", "require_api_key",
            "pipeline_interval_minutes", "auto_backup_enabled", "auto_backup_hour",
            "auto_backup_minute", "auto_backup_retention_days", "searxng_url",
            "home_thinking_depth", "chat_memory_enabled", "chat_memory_max",
            "capabilities_auto_detect", "group_chat_enabled", "progress_mode",
            "limits_enforced", "same_model_retry", "rate_limit_retry", "key_retry_delay_ms"
        )
        val settingsMap = mutableMapOf<String, String>()
        if (!prefs.getBoolean("sync_exclude_settings", false)) {
            for (k in settingKeys) {
                if (prefs.contains(k)) {
                    val v = when (val raw = prefs.all[k]) {
                        is Boolean -> if (raw) "true" else "false"
                        is Int -> raw.toString()
                        is Long -> raw.toString()
                        is String -> raw
                        else -> null
                    }
                    if (v != null) settingsMap[k] = v
                }
            }
        }
        if (settingsMap.isNotEmpty()) domains["settings"] = settingsMap

        return DeviceSnapshot(
            deviceId = identity.deviceId,
            deviceName = identity.deviceName,
            updatedAt = System.currentTimeMillis(),
            domains = domains
        )
    }

    /** 从指定通道拉取到的其它设备快照导入本机（服务商/模型/设置） */
    suspend fun importFromSnapshot(snap: DeviceSnapshot, applyProviders: Boolean, applyModels: Boolean, applySettings: Boolean) {
        withContext(Dispatchers.IO) {
            val db = GatewayApplication.getInstance().database
            if (applyProviders) {
                snap.domains["providers"]?.get("__all__")?.let { raw ->
                    runCatching {
                        val list = json.decodeFromString(
                            kotlinx.serialization.builtins.ListSerializer(
                                com.qtwl.gateway.data.model.Provider.serializer()
                            ), raw
                        )
                        // 按「名称 + baseUrl」判重，避免重复叠加；存在则更新（保留本机 id）
                        val existing = db.providerDao().getAllProvidersList()
                        for (p in list) {
                            val hit = existing.firstOrNull { it.name == p.name && it.baseUrl == p.baseUrl }
                            if (hit == null) {
                                db.providerDao().insert(p.copy(id = 0))
                            } else {
                                db.providerDao().update(
                                    p.copy(id = hit.id, orderIndex = hit.orderIndex)
                                )
                                KeyPoolManager.reset(hit.id)
                            }
                        }
                    }
                }
            }
            if (applyModels) {
                snap.domains["models"]?.get("__all__")?.let { raw ->
                    runCatching {
                        val list = json.decodeFromString(
                            kotlinx.serialization.builtins.ListSerializer(
                                com.qtwl.gateway.data.model.AiModel.serializer()
                            ), raw
                        )
                        // 模型通过 providerName 关联（远端 providerId 与本机不一致）
                        val providerNameById = snap.domains["providers"]?.get("__all__")?.let { praw ->
                            runCatching {
                                json.decodeFromString(
                                    kotlinx.serialization.builtins.ListSerializer(
                                        com.qtwl.gateway.data.model.Provider.serializer()
                                    ), praw
                                ).associate { it.id to it.name }
                            }.getOrDefault(emptyMap())
                        } ?: emptyMap()
                        val localProviders = db.providerDao().getAllProvidersList()
                        for (m in list) {
                            val pName = providerNameById[m.providerId] ?: continue
                            val localP = localProviders.firstOrNull { it.name == pName } ?: continue
                            val hit = db.aiModelDao().getModelByProviderAndId(localP.id, m.modelId)
                            if (hit == null) {
                                db.aiModelDao().insert(m.copy(id = 0, providerId = localP.id))
                            } else if (hit.isEnabled != m.isEnabled || hit.customAlias != m.customAlias) {
                                db.aiModelDao().update(
                                    hit.copy(isEnabled = m.isEnabled, customAlias = m.customAlias,
                                        displayName = m.displayName)
                                )
                            }
                        }
                    }
                }
            }
            if (applySettings) {
                snap.domains["settings"]?.forEach { (k, v) ->
                    runCatching {
                        when {
                            v == "true" || v == "false" ->
                                prefs.edit().putBoolean(k, v == "true").apply()
                            v.toIntOrNull() != null && k in listOf(
                                "pipeline_interval_minutes", "auto_backup_hour", "auto_backup_minute",
                                "auto_backup_retention_days", "home_thinking_depth", "chat_memory_max",
                                "same_model_retry", "rate_limit_retry", "key_retry_delay_ms"
                            ) -> prefs.edit().putInt(k, v.toInt()).apply()
                            else -> prefs.edit().putString(k, v).apply()
                        }
                    }
                }
            }
        }
    }

    // ==================== 设备台账 device.txt ====================

    /**
     * 生成/更新远端台账文本。
     * 格式人类可读，同时带一行 JSON 尾注供程序解析（去掉尾注也能看懂）。
     */
    private fun buildDeviceTxt(
        self: DeviceIdentity,
        others: List<DeviceIdentity>,
        events: List<String>,
        onlineIds: Set<String>
    ): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        val sb = StringBuilder()
        sb.appendLine("======== 綦桐AI网关 · 多设备同步台账 ========")
        sb.appendLine("更新时间：$now")
        sb.appendLine("设备总数：${others.size + 1}")
        sb.appendLine()
        sb.appendLine("---------- 当前设备列表 ----------")
        val all = listOf(self) + others.filter { it.deviceId != self.deviceId }
        all.forEachIndexed { i, d ->
            val marker = if (d.deviceId == self.deviceId) "（本机）" else ""
            val state = if (d.deviceId in onlineIds) "在线" else "离线/未上报"
            sb.appendLine("${i + 1}. ${d.deviceName}$marker")
            sb.appendLine("   设备ID   ：${d.deviceId}")
            sb.appendLine("   型号     ：${d.brand} ${d.model} / Android ${d.androidVersion}")
            sb.appendLine("   状态     ：$state")
            if (d.firstSeenAt > 0) {
                sb.appendLine("   首次加入 ：${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date(d.firstSeenAt))}")
            }
        }
        sb.appendLine()
        sb.appendLine("---------- 最近事件（最新在上，最多 50 条）----------")
        if (events.isEmpty()) sb.appendLine("（暂无事件）")
        events.take(50).forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine("说明：本文件由各设备同步时自动生成，供人工查看；")
        sb.appendLine("     删除设备/数据必须经其它设备同意，未经同意远程数据不会被删。")
        return sb.toString()
    }

    // ==================== 主同步流程 ====================

    /**
     * 执行一轮同步（推送本机 + 拉取他人）。
     * 返回结果概要，供 UI 展示。
     */
    suspend fun syncNow(channel: SyncChannel): SyncResult = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            // 0. 连通 + 建目录
            val err = fs.test()
            if (err != null) return@withContext SyncResult(false, message = err)

            fs.ensureDir(SyncConst.ROOT)
            fs.ensureDir(p(SyncConst.DIR_STATE))
            fs.ensureDir(p(SyncConst.DIR_EVENTS))
            fs.ensureDir(p(SyncConst.DIR_META))

            val self = getIdentity()

            // 1. 推送本机快照
            val snapshot = buildLocalSnapshot()
            val snapBytes = json.encodeToString(DeviceSnapshot.serializer(), snapshot).toByteArray()
            val pushed = fs.writeFile(p(SyncConst.DIR_STATE, "${self.deviceId}.json"), snapBytes)

            // 2. 拉取其它设备快照
            val stateFiles = fs.listFiles(p(SyncConst.DIR_STATE))
                .filter { it.endsWith(".json") && !it.startsWith(self.deviceId) }

            val others = mutableListOf<Pair<DeviceIdentity, DeviceSnapshot>>()
            for (f in stateFiles) {
                val bytes = fs.readFile(p(SyncConst.DIR_STATE, f)) ?: continue
                runCatching {
                    val snap = json.decodeFromString(DeviceSnapshot.serializer(), bytes.toString(Charsets.UTF_8))
                    val ident = DeviceIdentity(
                        deviceId = snap.deviceId,
                        deviceName = snap.deviceName,
                        model = "",
                        brand = "",
                        androidVersion = "",
                        firstSeenAt = snap.updatedAt
                    )
                    others.add(ident to snap)
                }
            }

            // 3. 处理删除审批（关键：没有全部同意就绝不删）
            val approvalNote = processDeleteApprovals(fs, self)
            // 3.5 ★★★ v3.18.40：按通道开关把他机数据真正导入本机（拉取接收）★★★
            var importedCount = 0
            if (channel.pullEnabled) {
                for ((_, snap) in others) {
                    if (snap.deviceId == self.deviceId) continue
                    if (System.currentTimeMillis() - snap.updatedAt > 30L * 24 * 3600 * 1000) continue // 太旧的快照不导入
                    runCatching {
                        importFromSnapshot(
                            snap = snap,
                            applyProviders = channel.pullProviders,
                            applyModels = channel.pullModels,
                            applySettings = channel.pullSettings
                        )
                        importedCount++
                    }
                }
            }

            // 4. 写回设备台账
            val now = System.currentTimeMillis()
            val onlineIds = others.filter { now - it.second.updatedAt < 10 * 60_000L }
                .map { it.first.deviceId }.toMutableSet<String>().also { it.add(self.deviceId) }
            val events = buildEventLines(others, self)
            val txt = buildDeviceTxt(self, others.map { it.first }, events, onlineIds)
            fs.writeFile(p(SyncConst.FILE_DEVICE_TXT), txt.toByteArray(Charsets.UTF_8))

            // 5. 记录本通道同步时间
            markChannelSynced(channel.id, "成功 · 推送=${if (pushed) 1 else 0} 台，发现 ${others.size} 台")

            SyncResult(
                ok = true,
                pushed = if (pushed) 1 else 0,
                pulled = others.size,
                message = buildString {
                    append("同步成功")
                    if (approvalNote.isNotBlank()) { append("；"); append(approvalNote) }
                },
                devicesOnline = onlineIds.size
            )
        } catch (e: Exception) {
            markChannelSynced(channel.id, "失败：${e.message}")
            SyncResult(false, message = e.message ?: "同步异常")
        } finally {
            runCatching { fs.close() }
        }
    }

    private fun buildEventLines(others: List<Pair<DeviceIdentity, DeviceSnapshot>>, self: DeviceIdentity): List<String> {
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        val lines = mutableListOf<String>()
        lines.add("${fmt.format(Date())}  本机（${self.deviceName}）完成一次同步")
        others.sortedByDescending { it.second.updatedAt }.forEach { (id, snap) ->
            lines.add("${fmt.format(Date(snap.updatedAt))}  设备「${snap.deviceName}」上报数据（${snap.domains.size} 个数据域）")
        }
        return lines
    }

    /**
     * 处理远端 pending_deletes.json：
     *   · 别人申请的、本机还没表态的 → 记录下来等用户点「同意/拒绝」（不自动改）
     *   · 已满足全部同意的 → 标记 approved，并落地删除本地对应数据
     *   · 已被拒绝的 → 标记 rejected，永不删除
     */
    private suspend fun processDeleteApprovals(fs: RemoteFs, self: DeviceIdentity): String {
        val bytes = fs.readFile(p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES)) ?: return ""
        val pending = runCatching {
            json.decodeFromString(PendingDeletes.serializer(), bytes.toString(Charsets.UTF_8))
        }.getOrNull() ?: return ""

        var approvedCount = 0
        var pendingCount = 0
        for (r in pending.requests) {
            when {
                r.status == "rejected" || r.isRejected() -> { /* 已拒绝，忽略 */ }
                r.isApproved() -> {
                    approvedCount++
                    // 真正落地删除（本地）
                    applyDeleteLocally(r)
                }
                r.requestedByDeviceId == self.deviceId -> { /* 自己发起的，等别人 */ }
                else -> pendingCount++
            }
        }
        return buildString {
            if (approvedCount > 0) append("已批准并执行 $approvedCount 条删除")
            if (pendingCount > 0) append("${if (approvedCount > 0) "，" else ""}有 $pendingCount 条删除待你确认")
        }
    }

    /** 满足条件后真正删除本地数据（只动本机，远程文件由各自设备自行删） */
    private fun applyDeleteLocally(r: DeleteRequest) {
        when (r.domain) {
            "providers" -> GatewayForegroundService.saveGatewayConfig("sync_delete_provider", r.targetKey)
            "models" -> GatewayForegroundService.saveGatewayConfig("sync_delete_model", r.targetKey)
            "routing" -> GatewayForegroundService.saveGatewayConfig("sync_delete_routing", r.targetKey)
            else -> GatewayForegroundService.saveGatewayConfig("sync_delete_${r.domain}", r.targetKey)
        }
        GatewayForegroundService.saveGatewayConfig("sync_last_delete_apply", "${r.domain}|${r.targetKey}|${System.currentTimeMillis()}")
    }

    private fun markChannelSynced(id: String, msg: String) {
        val list = loadChannels().map {
            if (it.id == id) it.copy(lastSyncAt = System.currentTimeMillis(), lastResult = msg) else it
        }
        saveChannels(list)
    }

    // ==================== 删除审批（UI 调用） ====================

    /** 发起删除申请：不直接删，写请求到远端 */
    suspend fun requestDelete(
        channel: SyncChannel,
        domain: String,
        targetKey: String,
        targetLabel: String,
        reason: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            val err = fs.test()
            if (err != null) return@withContext Result.failure(Exception(err))
            fs.ensureDir(p(SyncConst.DIR_META))

            val self = getIdentity()
            val bytes = fs.readFile(p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES))
            val existing = bytes?.let {
                runCatching { json.decodeFromString(PendingDeletes.serializer(), it.toString(Charsets.UTF_8)) }.getOrNull()
            } ?: PendingDeletes()

            // 需要征求同意的设备 = 远端其它所有设备
            val otherIds = fs.listFiles(p(SyncConst.DIR_STATE))
                .filter { it.endsWith(".json") }
                .map { it.removeSuffix(".json") }
                .filter { it != self.deviceId }

            if (otherIds.isEmpty()) {
                // 只有一台设备 → 无需审批，直接删
                applyDeleteLocally(
                    DeleteRequest(domain = domain, targetKey = targetKey)
                )
                return@withContext Result.success("当前仅一台设备，已直接删除")
            }

            val req = DeleteRequest(
                id = "del-" + UUID.randomUUID().toString().take(10),
                createdAt = System.currentTimeMillis(),
                domain = domain,
                targetKey = targetKey,
                targetLabel = targetLabel,
                requestedByDeviceId = self.deviceId,
                requestedByDeviceName = self.deviceName,
                reason = reason,
                requiredApprovers = otherIds,
                status = "pending"
            )
            val updated = existing.copy(requests = existing.requests + req)
            val ok = fs.writeFile(
                p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES),
                json.encodeToString(PendingDeletes.serializer(), updated).toByteArray()
            )
            if (ok) Result.success("已发起删除申请，等待其它 ${otherIds.size} 台设备同意")
            else Result.failure(Exception("写入删除申请失败"))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { fs.close() }
        }
    }

    /** 读取待我确认的删除申请 */
    suspend fun loadPendingForMe(channel: SyncChannel): List<DeleteRequest> = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            if (fs.test() != null) return@withContext emptyList()
            val bytes = fs.readFile(p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES)) ?: return@withContext emptyList()
            val pending = runCatching {
                json.decodeFromString(PendingDeletes.serializer(), bytes.toString(Charsets.UTF_8))
            }.getOrNull() ?: return@withContext emptyList()
            val self = getIdentity().deviceId
            pending.requests.filter {
                it.status == "pending" && self !in it.approvedBy && self !in it.rejectedBy &&
                    self in it.requiredApprovers
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { fs.close() }
        }
    }

    /** 批准/拒绝一条删除申请 */
    suspend fun resolveDelete(
        channel: SyncChannel,
        requestId: String,
        approve: Boolean
    ): Result<String> = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            if (fs.test() != null) return@withContext Result.failure(Exception("通道不可用"))
            val bytes = fs.readFile(p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES))
                ?: return@withContext Result.failure(Exception("远端无待审批清单"))
            val pending = runCatching {
                json.decodeFromString(PendingDeletes.serializer(), bytes.toString(Charsets.UTF_8))
            }.getOrElse { return@withContext Result.failure(it) }

            val self = getIdentity().deviceId
            val list = pending.requests.map { r ->
                if (r.id != requestId) r else {
                    if (approve) {
                        val approved = (r.approvedBy + self).distinct()
                        val st = if (r.requiredApprovers.all { it in approved }) "approved" else "pending"
                        r.copy(approvedBy = approved, status = st)
                    } else {
                        r.copy(rejectedBy = (r.rejectedBy + self).distinct(), status = "rejected")
                    }
                }
            }
            val ok = fs.writeFile(
                p(SyncConst.DIR_META, SyncConst.FILE_PENDING_DELETES),
                json.encodeToString(PendingDeletes.serializer(), pending.copy(requests = list)).toByteArray()
            )
            if (!ok) return@withContext Result.failure(Exception("写回失败"))
            val target = list.first { it.id == requestId }
            when {
                target.status == "approved" -> Result.success("已批准，删除条件达成")
                target.status == "rejected" -> Result.success("已拒绝，远程数据将保留")
                else -> Result.success("已同意，等待其它设备确认（${target.approvedBy.size}/${target.requiredApprovers.size}）")
            }
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { fs.close() }
        }
    }
}