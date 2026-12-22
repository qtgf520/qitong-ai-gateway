package com.qtwl.gateway.gateway

import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.ModelRouteKey
import com.qtwl.gateway.data.model.findByRouteKey
import com.qtwl.gateway.data.model.orderedByRouteKeys
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.service.ApiKeyEntry

internal const val AUTO_MODEL = "qtai-sj"

private val AiModel.providerScopedId: String
    get() = "p$providerId-$modelId"

internal val AiModel.publicId: String
    get() = customAlias.trim().ifBlank { providerScopedId }

/** One snapshot per request. The DAO excludes disabled models and disabled providers. */
internal class GatewayModels(
    enabled: List<AiModel>,
    key: ApiKeyEntry? = null,
    autoEnabled: Boolean = true,
) {
    val allowsAuto = autoEnabled && key?.qtaiSjAccess != false
    val available = if (key == null || key.allowedModels.isEmpty()) enabled else {
        val allowed = key.allowedModels.toSet()
        enabled.filter { it.modelId in allowed || it.publicId in allowed || it.routeKey in allowed || it.providerScopedId in allowed }
    }

    /** Never advertise an alias as belonging to a different provider than resolve() would use. */
    fun listedModels(): List<AiModel> {
        val reserved = available.associateBy { it.providerScopedId }
        return available.filter { model ->
            val id = model.publicId
            id != AUTO_MODEL && (reserved[id] == null || reserved[id] == model)
        }.distinctBy { it.publicId }
    }

    /** Public provider ID, then alias, then group name, then legacy raw ID in the same order as /v1/models. */
    fun resolve(requested: String): AiModel? {
        val id = requested.trim()
        if (id.isEmpty() || id == AUTO_MODEL) return null
        if (id.startsWith('p')) {
            val dash = id.indexOf('-')
            if (dash > 1) {
                val providerId = id.substring(1, dash).toLongOrNull()
                val modelId = id.substring(dash + 1)
                available.firstOrNull { it.providerId == providerId && it.modelId == modelId }?.let { return it }
            }
        }
        return available.firstOrNull { it.customAlias.trim() == id }
            // ★ v3.18.48：组名在裸 modelId 之前解析 —— 组是用户显式命名的意图，优先级更高；
            //   否则某个模型的裸 id 恰好等于组名时，组会被悄悄旁路掉。
            ?: groupMembers(id).firstOrNull()
            ?: available.firstOrNull { it.modelId == id }
    }

    /**
     * ★ v3.18.48 新增：解析模型组
     *
     * @return 组成员（已按 available 过滤、并尽量保持测速排行顺序）；
     *         组不存在 / 已禁用 / 组内无任何可用模型时返回空列表。
     *
     * 注意：这里**不做**故障转移策略决策，只回答「这个组名包含哪些可用模型」，
     * 具体怎么挑由 [chatAttempts] 处理，保证单一职责。
     */
    fun groupMembers(name: String): List<AiModel> {
        val group = com.qtwl.gateway.data.model.ModelGroupStore.find(name) ?: return emptyList()
        if (!group.enabled || group.routeKeys.isEmpty()) return emptyList()
        // 组成员必须同时满足：在 available（受 API Key 白名单约束）内
        val byKey = available.associateBy { it.routeKey }
        val ordered = group.routeKeys.mapNotNull { byKey[it] }
        return ordered
    }

    /** 该名字是否是启用中的模型组（供 /v1/models 与错误提示区分 404 原因） */
    fun isGroupName(name: String): Boolean {
        val g = com.qtwl.gateway.data.model.ModelGroupStore.find(name) ?: return false
        return g.enabled
    }

    fun active(providerId: Long, modelId: String): AiModel? =
        available.findByRouteKey(ModelRouteKey.encode(providerId, modelId))

    /** The old rule editor saved "providerId:modelId". Keep any colons in the model ID. */
    private fun ruleModel(target: String): AiModel? {
        val id = target.trim()
        val provider = id.substringBefore(':').toLongOrNull()
        if (provider != null && provider > 0 && ':' in id) {
            val model = id.substringAfter(':').removePrefix(":")
            return available.firstOrNull { it.providerId == provider && it.modelId == model }
        }
        return available.findByRouteKey(id)
    }

    /**
     * A rule pins an exact provider. Otherwise keep the requested model first and retain
     * the user's pool order. Only reorder automatic backups using the last successful route.
     */
    fun chatAttempts(
        requested: AiModel?,
        automatic: Boolean,
        ruleTarget: String?,
        forcedKeys: List<String>,
        rankedKeys: List<String>,
        autoFailover: Boolean,
        lastGoodKey: String?,
        visionModel: AiModel?,
        /** ★ v3.18.48：请求方填的原始 model 值；用于识别「用户点的是模型组」 */
        requestedName: String? = null,
    ): List<AiModel> {
        if (automatic && !allowsAuto) return emptyList()
        if (ruleTarget != null) return listOfNotNull(ruleModel(ruleTarget))

        // ★★ v3.18.48 模型组：范围锁死在组内，绝不外溢 ★★
        //
        // 用户明确要求：用 ai001 时「只跑对应他的模型」。
        // 所以这里一旦命中组名，就必须完全绕开 forced / ranked / 全局故障转移，
        // 只允许组内成员按测速排行先后尝试。组内全挂 → 返回该组（外层会全部失败并报 503），
        // 而不是偷偷切到别的组的模型——那正是用户最讨厌的「串台」。
        val groupName = requestedName?.trim().orEmpty()
        if (groupName.isNotEmpty() && groupName != AUTO_MODEL && !forcedKeys.contains(groupName)) {
            val members = groupMembers(groupName)
            if (members.isNotEmpty()) {
                val ranked = if (rankedKeys.isEmpty()) members
                else {
                    val order = rankedKeys.withIndex().associate { it.value to it.index }
                    members.sortedBy { order[it.routeKey] ?: Int.MAX_VALUE }
                }
                // 组内也尊重 lastGood：上次成功过的排最前，减少首包抖动
                val preferred = ranked.findByRouteKey(lastGoodKey)
                return (listOfNotNull(preferred) + ranked).distinctBy { it.routeKey }
            }
            // 命中了「组名但组内无可用模型」：明确返回空，不落到下面的全局逻辑
            if (isGroupName(groupName)) return emptyList()
        }

        val forced = available.orderedByRouteKeys(forcedKeys)
        if (automatic && forced.isNotEmpty()) return forced
        val primary = visionModel ?: requested ?: if (automatic) available.firstOrNull() else null
        if (primary == null) return emptyList()
        val backups = when {
            forced.isNotEmpty() -> forced
            automatic -> available.orderedByRouteKeys(rankedKeys)
            !autoFailover -> emptyList()
            else -> {
                val ranked = if (rankedKeys.isEmpty()) available else available.orderedByRouteKeys(rankedKeys)
                listOfNotNull(ranked.findByRouteKey(lastGoodKey)) + ranked
            }
        }
        return (listOf(primary) + backups).distinctBy { it.routeKey }
    }
}
