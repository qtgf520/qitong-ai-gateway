package com.qtwl.gateway.data.model

import android.content.SharedPreferences
import com.qtwl.gateway.GatewayApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 自定义模型组（v3.18.48）
 *
 * ── 需求 ────────────────────────────────────────────────────────────
 * 用户原文：「组，多选可以，通过比如自定义 ai001，那用他时只跑对应他的模型」
 * 语义：
 *   · 用户在「模型管理」里把若干模型多选成一个组，给组起个名字（如 `ai001`）；
 *   · 调用时 `"model": "ai001"` → 只在这组成员里做故障转移，绝不外溢到别的模型；
 *   · `/v1/models` 要把组名当模型暴露出去，客户端才能选到；
 *   · 组内顺序仍然尊重测速排行（快的先跑），但**范围锁死在组内**。
 *
 * ── 为什么存 SharedPreferences 而不是新建 Room 实体 ────────────────────
 * 备选方案 A：新增 Room 表 + 升 version 10→11 + 写 Migration。
 *   · 优点：结构化、可查询、可 join。
 *   · 缺点：一次手写迁移就多一个「老用户升级时数据库炸掉」的风险点；
 *           `fallbackToDestructiveMigration()` 在 migrate 失败时会**清库**，
 *           用户的模型/密钥/历史全部丢失 —— 代价远高于收益。
 * 备选方案 B（采用）：SharedPreferences 存一段 JSON。
 *   · 优点：零迁移风险、改配置即时生效、进程重启不丢、读写量极小（几十条）。
 *   · 缺点：无法 SQL 查询 —— 但组数据本来就只有几十条，全量读内存即可。
 *   · 与既有 `provider_custom_id_*` 的做法保持一致（同类配置同类存法）。
 *
 * ── 组名与现有 ID 的优先级（必须明确，否则会互相遮蔽）───────────────
 *  1. 精确路由键 `p<providerId>-<modelId>`（最具体）
 *  2. 模型 `customAlias`
 *  3. **模型组名**（本文件）
 *  4. 裸 `modelId`（最宽泛）
 *  组名排在裸 modelId 之前，避免组名与某个模型的裸 id 撞车时被模型抢先匹配。
 */
@Serializable
data class ModelGroup(
    /** 组名，即调用时填的 model 值，例如 ai001 */
    val name: String = "",
    /** 组成员（路由键 p<pid>-<mid>，与 GatewayScheduler.pipelineSortedModelKeys 同格式） */
    val routeKeys: List<String> = emptyList(),
    /** 是否启用；禁用后调用该组直接 404，但配置保留 */
    val enabled: Boolean = true
)

/**
 * 模型组存储（SharedPreferences 单键 JSON）
 *
 * 线程安全：所有读写都走 [lock] 同步；读有内存缓存，写覆盖缓存，
 * 因此高频调用（每个请求一次 resolve）不会反复反序列化。
 */
object ModelGroupStore {

    private const val PREF_NAME = "model_groups"
    private const val KEY_GROUPS = "groups_json"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val lock = Any()

    @Volatile
    private var cache: List<ModelGroup>? = null

    private fun prefs(): SharedPreferences =
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)

    /** 读取全部组（含禁用），带内存缓存 */
    fun all(): List<ModelGroup> {
        cache?.let { return it }
        synchronized(lock) {
            cache?.let { return it }
            val raw = runCatching { prefs().getString(KEY_GROUPS, "") }.getOrNull().orEmpty()
            val parsed = if (raw.isBlank()) emptyList() else runCatching {
                json.decodeFromString<List<ModelGroup>>(raw)
            }.getOrDefault(emptyList())
            cache = parsed
            return parsed
        }
    }

    /** 仅启用的组 */
    fun enabledGroups(): List<ModelGroup> = all().filter { it.enabled && it.name.isNotBlank() }

    /** 按名字找组（大小写不敏感，去空白） */
    fun find(name: String): ModelGroup? {
        val key = name.trim()
        if (key.isEmpty()) return null
        return all().firstOrNull { it.name.equals(key, ignoreCase = true) }
    }

    /** 组名是否被占用（用于 UI 校验，excludeName 供编辑时排除自身） */
    fun nameTaken(name: String, excludeName: String? = null): Boolean {
        val key = name.trim()
        if (key.isEmpty()) return false
        return all().any {
            it.name.equals(key, ignoreCase = true) && !it.name.equals(excludeName.orEmpty(), ignoreCase = true)
        }
    }

    /** 覆盖写入整个列表 */
    fun replaceAll(groups: List<ModelGroup>) {
        val cleaned = groups
            .filter { it.name.trim().isNotBlank() }
            .map { it.copy(name = it.name.trim(), routeKeys = it.routeKeys.distinct()) }
            .distinctBy { it.name.lowercase() }
        synchronized(lock) {
            cache = cleaned
            runCatching {
                prefs().edit().putString(KEY_GROUPS, json.encodeToString(cleaned)).apply()
            }
        }
    }

    /** 新增或更新（按名字匹配） */
    fun upsert(group: ModelGroup) {
        val name = group.name.trim()
        if (name.isBlank()) return
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.name.equals(name, ignoreCase = true) }
        if (idx >= 0) list[idx] = group.copy(name = name) else list.add(group.copy(name = name))
        replaceAll(list)
    }

    /** 删除 */
    fun remove(name: String) {
        replaceAll(all().filterNot { it.name.equals(name.trim(), ignoreCase = true) })
    }

    /**
     * 模型被**真正删除**后，把组成员里指向已不存在模型的 routeKey 剪掉，保持组数据不脏。
     *
     * ★ v3.18.50：本方法此前是全项目 0 调用的死代码，现由
     *   `GatewayViewModel.pruneModelGroups()` 在「删除模型 / 删除服务商连带删模型」后调用。
     *
     * 传入的 [validKeys] 必须是**全量模型表**的 routeKey 集合（`getAllModelsOnce`），
     * 不能用「已启用模型表」：用户临时禁用一个模型或停用一个服务商，并不代表要把它
     * 从组里永久剔除，用启用表剪枝会造成不可逆的数据丢失。
     *
     * 剪到 0 成员的组**保留不删** —— 由 UI 标红、/v1/models 标 `available=false` 提示，
     * 用户补一个成员即可恢复，避免「组凭空消失」的困惑。
     */
    fun pruneToValidKeys(validKeys: Set<String>) {
        val list = all()
        if (list.isEmpty()) return
        val pruned = list.map { g -> g.copy(routeKeys = g.routeKeys.filter { it in validKeys }) }
        if (pruned != list) replaceAll(pruned)
    }

    /** 清缓存（外部改了 prefs 时用；正常写入会自动更新缓存） */
    fun invalidate() {
        synchronized(lock) { cache = null }
    }
}