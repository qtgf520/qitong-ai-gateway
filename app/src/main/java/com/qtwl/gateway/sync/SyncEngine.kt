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
        val curFp = currentFingerprint()
        val saved = prefs.getString("sync_device_identity", null)
        if (!saved.isNullOrBlank()) {
            runCatching {
                val id = json.decodeFromString(DeviceIdentity.serializer(), saved)
                // ★ v3.18.53 身份撞车自愈：deviceId 被「手机搬家/互传」整包复制到另一台手机时，
                //   两台设备会共用一个 deviceId → 抢写同一份 state/<id>.json，
                //   且 readOthersWithSnapshots 的 !startsWith(self.deviceId) 会把对方快照全部过滤掉
                //   → 现象正是「上传提示成功、但永远拉不到别的设备」。
                if (id.fingerprint.isBlank()) {
                    // 老版本写入的身份没有指纹字段：补上（不换 id，避免打断既有设备）
                    val patched = id.copy(fingerprint = curFp)
                    prefs.edit()
                        .putString("sync_device_identity", json.encodeToString(DeviceIdentity.serializer(), patched))
                        .apply()
                    return patched
                }
                if (id.fingerprint != curFp) {
                    // 指纹不符 = 这台机器不是当初生成该 deviceId 的那台 → 重新发身份
                    // ★ v3.18.54：保留用户改过的设备名与首次加入时间；
                    //   并把旧 id 记入「已退役」集合——否则远端 state/<旧id>.json
                    //   内容里的 deviceId 是旧 id ≠ 新 self，会被当成「另一台设备」
                    //   反复导入本机（子代理 P1-2）。
                    val freshBase = newIdentity(curFp)
                    val fresh = freshBase.copy(
                        deviceName = id.deviceName.ifBlank { freshBase.deviceName },
                        firstSeenAt = if (id.firstSeenAt > 0) id.firstSeenAt else freshBase.firstSeenAt
                    )
                    if (id.deviceId.isNotBlank()) {
                        val retired = prefs.getStringSet("sync_retired_device_ids", emptySet()).orEmpty() + id.deviceId
                        prefs.edit().putStringSet("sync_retired_device_ids", retired).apply()
                    }
                    prefs.edit()
                        .putString("sync_device_identity", json.encodeToString(DeviceIdentity.serializer(), fresh))
                        .apply()
                    return fresh
                }
                return id
            }
        }
        val identity = newIdentity(curFp)
        prefs.edit().putString("sync_device_identity", json.encodeToString(DeviceIdentity.serializer(), identity)).apply()
        return identity
    }

    /** ★ v3.18.54 本机已退役的旧 deviceId（身份自愈时换掉的），读快照时要跳过 */
    private fun retiredIds(): Set<String> =
        prefs.getStringSet("sync_retired_device_ids", emptySet()).orEmpty()

    /**
     * ★ v3.18.53 本机硬件指纹：机型 | ANDROID_ID。
     * ANDROID_ID 在同一设备上对同一签名包名是稳定的，换机必变 → 正好用来发现身份串货。
     * 同时兼容「Android 版本升级/换字体」等不影响识别，机型与 androidId 任一变化才算换机。
     */
    private fun currentFingerprint(): String {
        val model = runCatching { Build.MODEL }.getOrDefault("Android")
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        return "$model|$androidId"
    }

    private fun newIdentity(fp: String): DeviceIdentity {
        val id = "dev-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val model = runCatching { Build.MODEL }.getOrDefault("Android")
        val brand = runCatching { Build.BRAND }.getOrDefault("")
        val ver = runCatching { Build.VERSION.RELEASE }.getOrDefault("")
        val name = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Android 设备" }
        return DeviceIdentity(
            deviceId = id,
            deviceName = name,
            model = model,
            brand = brand,
            androidVersion = ver,
            firstSeenAt = System.currentTimeMillis(),
            fingerprint = fp
        )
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

    /**
     * ★ v3.18.54 导入统计（子代理审计 P0-2：旧实现返回 Unit，
     *   上层只能「快照解码成功就算导入 1 台」，即使 0 条服务商 0 条模型）。
     */
    data class ImportReport(
        var providersIn: Int = 0,
        var providersUp: Int = 0,
        var modelsIn: Int = 0,
        var modelsUp: Int = 0,
        var modelsSkipped: Int = 0,
        var settings: Int = 0,
        val errors: MutableList<String> = mutableListOf()
    ) {
        val total: Int get() = providersIn + providersUp + modelsIn + modelsUp + settings
    }

    /** 从指定通道拉取到的其它设备快照导入本机（服务商/模型/设置） */
    suspend fun importFromSnapshot(
        snap: DeviceSnapshot,
        applyProviders: Boolean,
        applyModels: Boolean,
        applySettings: Boolean
    ): ImportReport {
        val rep = ImportReport()
        withContext(Dispatchers.IO) {
            val db = GatewayApplication.getInstance().database
            if (applyProviders) {
                snap.domains["providers"]?.get("__all__")?.let { raw ->
                    try {
                        val list = json.decodeFromString(
                            kotlinx.serialization.builtins.ListSerializer(
                                com.qtwl.gateway.data.model.Provider.serializer()
                            ), raw
                        )
                        // 按「名称 + baseUrl」判重，避免重复叠加；存在则更新（保留本机 id）
                        // ★ 列表随插入同步追加（否则同快照内重复项判重失效）
                        val existing = db.providerDao().getAllProvidersList().toMutableList()
                        for (p in list) {
                            val hit = existing.firstOrNull { it.name == p.name && it.baseUrl == p.baseUrl }
                            if (hit == null) {
                                db.providerDao().insert(p.copy(id = 0))
                                existing.add(p)
                                rep.providersIn++
                            } else {
                                // ★ 保留本机已配好的 apiKey（旧的整行替换会把本机 key 冲掉）
                                db.providerDao().update(
                                    p.copy(
                                        id = hit.id,
                                        orderIndex = hit.orderIndex,
                                        apiKey = p.apiKey?.takeIf { it.isNotBlank() } ?: hit.apiKey
                                    )
                                )
                                KeyPoolManager.reset(hit.id)
                                rep.providersUp++
                            }
                        }
                    } catch (e: Throwable) {
                        rep.errors.add("服务商导入失败：${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
            if (applyModels) {
                snap.domains["models"]?.get("__all__")?.let { raw ->
                    try {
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
                        var skipNoProviderName = 0
                        for (m in list) {
                            val pName = providerNameById[m.providerId] ?: run { skipNoProviderName++; continue }
                            val localP = localProviders.firstOrNull { it.name == pName } ?: run { skipNoProviderName++; continue }
                            val hit = db.aiModelDao().getModelByProviderAndId(localP.id, m.modelId)
                            if (hit == null) {
                                db.aiModelDao().insert(m.copy(id = 0, providerId = localP.id))
                                rep.modelsIn++
                            } else {
                                db.aiModelDao().update(
                                    hit.copy(
                                        isEnabled = m.isEnabled,
                                        customAlias = m.customAlias,
                                        displayName = m.displayName,
                                        // ★ 顺带对齐这两项（旧实现不同步，多端配置会不一致）
                                        contextWindow = m.contextWindow,
                                        useProxy = m.useProxy
                                    )
                                )
                                rep.modelsUp++
                            }
                        }
                        rep.modelsSkipped += skipNoProviderName
                        if (skipNoProviderName > 0) {
                            rep.errors.add("$skipNoProviderName 个模型找不到对应的本地服务商，已跳过")
                        }
                    } catch (e: Throwable) {
                        rep.errors.add("模型导入失败：${e.message ?: e.javaClass.simpleName}")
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
                        rep.settings++
                    }
                }
            }
        }
        return rep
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
     * ★ v3.18.41 分步结果：让「上传」「拉取」可独立执行并各自报告真实结果
     */
    data class StepResult(
        val ok: Boolean,
        val message: String,
        val count: Int = 0
    )

    /**
     * ★ v3.18.41 只上传：把本机快照 + 台账写到远端。
     * 严格检查每一步返回值 —— 失败必须如实报错，绝不再「假成功」。
     */
    suspend fun pushOnly(channel: SyncChannel): StepResult = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            val err = fs.test()
            if (err != null) return@withContext StepResult(false, "连接失败：$err")

            // 建目录：任何一级失败都直接报错（原实现忽略返回值 → 假成功根因）
            for (d in listOf(SyncConst.ROOT, p(SyncConst.DIR_STATE), p(SyncConst.DIR_EVENTS), p(SyncConst.DIR_META))) {
                if (!fs.ensureDir(d)) {
                    return@withContext StepResult(false, "无法创建远端目录 /$d（请检查路径权限）")
                }
            }

            val self = getIdentity()
            val snapshot = buildLocalSnapshot()
            val snapBytes = json.encodeToString(DeviceSnapshot.serializer(), snapshot).toByteArray()
            if (!fs.writeFile(p(SyncConst.DIR_STATE, "${self.deviceId}.json"), snapBytes)) {
                return@withContext StepResult(false, "快照上传失败（${snapBytes.size} 字节）")
            }

            // 上传成功后重写台账（含远端已有设备）
            val others = readOthersWithSnapshots(fs, self)
            val txt = buildLedgerText(self, others)
            if (!fs.writeFile(p(SyncConst.FILE_DEVICE_TXT), txt.toByteArray(Charsets.UTF_8))) {
                return@withContext StepResult(true, "快照已上传，但台账 device.txt 写入失败")
            }
            markChannelSynced(channel.id, "上传成功 · 远端共 ${others.size + 1} 台")
            StepResult(true, "上传成功：本机快照 ${snapBytes.size} 字节 + device.txt 已写入", 1)
        } catch (e: Exception) {
            markChannelSynced(channel.id, "上传失败：${e.message}")
            StepResult(false, "上传异常：${e.message}")
        } finally {
            runCatching { fs.close() }
        }
    }

    /**
     * ★ v3.18.41 只拉取：读远端他机快照并导入本机 + 处理删除审批 + 重写台账。
     */
    suspend fun pullOnly(channel: SyncChannel): StepResult = withContext(Dispatchers.IO) {
        val fs = RemoteFsFactory.create(channel)
        try {
            val err = fs.test()
            if (err != null) return@withContext StepResult(false, "连接失败：$err")

            val self = getIdentity()
            val rawFiles = fs.listFiles(p(SyncConst.DIR_STATE))
            val listErr = fs.lastListError()
            val rawCount = rawFiles.count { it.endsWith(".json") }
            val others = readOthersWithSnapshots(fs, self)
            if (others.isEmpty()) {
                // ★ v3.18.54：把「列举失败」与「目录真的空」区分开（子代理 P0-1）
                //   旧实现 PROPFIND 401/403/405 时也返回空表 → 界面说「暂无数据」，
                //   用户完全看不出是权限/能力问题。
                val hint = when {
                    listErr != null -> "目录列表读取失败：$listErr"
                    rawCount == 0 -> "目录 /${SyncConst.ROOT}/state 为空（别的设备还没上传过快照）"
                    rawCount == 1 -> "state 目录只有 1 份快照且与本机 deviceId 相同——两台设备可能共用了同一份身份（sync_device_identity 被搬家/互传复制）。请对比本机「设备指纹」是否与他机不同"
                    else -> "state 目录有 ${rawCount} 份快照，但没有 1 份与本机 deviceId 不同（可能是身份串货或快照损坏；请到「本机设备」页核对设备指纹）"
                }
                markChannelSynced(channel.id, "拉取未执行 · $hint")
                return@withContext StepResult(false, hint, 0)
            }

            // 处理删除审批
            val approvalNote = processDeleteApprovals(fs, self)

            // 导入他机数据
            var importedDevices = 0
            var importedRecords = 0
            val failed = mutableListOf<String>()
            val skipped = mutableListOf<String>()
            if (channel.pullEnabled) {
                for ((ident, snap) in others) {
                    // ★ v3.18.54 显式报告「被过期过滤」而不是静默 continue（子代理 P0-3）
                    val ageMs = System.currentTimeMillis() - snap.updatedAt
                    if (snap.updatedAt <= 0L) {
                        skipped.add("${ident.deviceName}：快照缺 updatedAt")
                        continue
                    }
                    if (ageMs > 30L * 24 * 3600 * 1000) {
                        skipped.add("${ident.deviceName}：快照已 ${ageMs / 86400000} 天未更新，已跳过")
                        continue
                    }
                    try {
                        val rep = importFromSnapshot(
                            snap = snap,
                            applyProviders = channel.pullProviders,
                            applyModels = channel.pullModels,
                            applySettings = channel.pullSettings
                        )
                        importedDevices++
                        importedRecords += rep.total
                        if (rep.errors.isNotEmpty()) failed.add("${ident.deviceName}(${rep.errors.first()})")
                    } catch (e: Throwable) {
                        failed.add("${ident.deviceName}(${e.message ?: e.javaClass.simpleName})")
                    }
                }
            }

            // 重写台账（把「拉取」这个事件也记进去）
            runCatching { fs.writeFile(p(SyncConst.FILE_DEVICE_TXT), buildLedgerText(self, others).toByteArray()) }

            val msg = buildString {
                append("拉取完成：发现 ${others.size} 台，写入 $importedRecords 条（服务商/模型/设置）")
                if (skipped.isNotEmpty()) { append("；跳过 ${skipped.size} 台（"); append(skipped.joinToString("；")); append("）") }
                if (failed.isNotEmpty()) { append("；${failed.size} 台有异常（"); append(failed.joinToString("、")); append("）") }
                if (approvalNote.isNotBlank()) { append("；"); append(approvalNote) }
            }
            markChannelSynced(channel.id, msg)
            // ★ 真的写出了东西才算成功；连 1 条都没写入就明确标红（子代理 P0-2）
            val realOk = failed.isEmpty() && importedRecords > 0
            StepResult(realOk, msg, importedRecords)
        } catch (e: Exception) {
            markChannelSynced(channel.id, "拉取失败：${e.message}")
            StepResult(false, "拉取异常：${e.message}")
        } finally {
            runCatching { fs.close() }
        }
    }

    /** 读远端 state 目录下其它设备的快照（复用逻辑）
     * ★ v3.18.53 按「解码后的 deviceId」过滤，不再按文件名 startsWith 过滤：
     *   旧实现里「文件名 == 本机 deviceId」才过滤；一旦身份被复制/换机串了 id，
     *   或对方快照里填的 deviceId 与文件名不一致（历史脏数据），都会被误滤掉。
     *   现在只认内容里的真实 deviceId，且对读出的脏快照给一句可读提示。 */
    private fun readOthersWithSnapshots(fs: RemoteFs, self: DeviceIdentity): List<Pair<DeviceIdentity, DeviceSnapshot>> {
        val stateFiles = runCatching {
            fs.listFiles(p(SyncConst.DIR_STATE)).filter { it.endsWith(".json") }
        }.getOrDefault(emptyList())
        // ★ v3.18.54 跳过本机已退役的旧 id（身份自愈后残留的快照，否则会反复当外机导入）
        val retired = retiredIds()
        val others = mutableListOf<Pair<DeviceIdentity, DeviceSnapshot>>()
        for (f in stateFiles) {
            val bytes = fs.readFile(p(SyncConst.DIR_STATE, f)) ?: continue
            runCatching {
                val snap = json.decodeFromString(DeviceSnapshot.serializer(), bytes.toString(Charsets.UTF_8))
                if (snap.deviceId.isBlank() || snap.deviceId == self.deviceId) return@runCatching
                if (snap.deviceId in retired) return@runCatching
                others.add(
                    DeviceIdentity(
                        deviceId = snap.deviceId,
                        deviceName = snap.deviceName,
                        model = "", brand = "", androidVersion = "",
                        firstSeenAt = snap.updatedAt
                    ) to snap
                )
            }
        }
        return others
    }

    /** 生成台账文本（含在线判定） */
    private fun buildLedgerText(self: DeviceIdentity, others: List<Pair<DeviceIdentity, DeviceSnapshot>>): String {
        val now = System.currentTimeMillis()
        val onlineIds = others.filter { now - it.second.updatedAt < 10 * 60_000L }
            .map { it.first.deviceId }.toMutableSet<String>().also { it.add(self.deviceId) }
        return buildDeviceTxt(self, others.map { it.first }, buildEventLines(others, self), onlineIds)
    }

    /**
     * 执行一轮完整同步（上传 + 拉取）。
     * ★ v3.18.41：严格检查每步返回值，任何失败都如实反映，不再假成功。
     */
    suspend fun syncNow(channel: SyncChannel): SyncResult = withContext(Dispatchers.IO) {
        val push = pushOnly(channel)
        if (!push.ok) {
            return@withContext SyncResult(false, message = push.message)
        }
        val pull = pullOnly(channel)
        SyncResult(
            ok = pull.ok,
            pushed = push.count,
            pulled = pull.count,
            message = if (pull.ok) "${push.message}；${pull.message}"
            else "${push.message}；但${pull.message}"
        )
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