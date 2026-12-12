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

    /** Public provider ID, then alias, then legacy raw ID in the same order as /v1/models. */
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
            ?: available.firstOrNull { it.modelId == id }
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
    ): List<AiModel> {
        if (automatic && !allowsAuto) return emptyList()
        if (ruleTarget != null) return listOfNotNull(ruleModel(ruleTarget))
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
