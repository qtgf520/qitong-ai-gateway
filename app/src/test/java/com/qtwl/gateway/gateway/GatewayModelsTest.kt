package com.qtwl.gateway.gateway

import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.RoutingRule
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.service.ApiKeyEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayModelsTest {
    private val first = AiModel(providerId = 1, modelId = "chat:7b", displayName = "First")
    private val second = first.copy(providerId = 2, displayName = "Second")
    private val third = first.copy(providerId = 3, modelId = "other", customAlias = "  My GPT  ")
    private val enabled = listOf(first, second, third)
    private val catalog = GatewayModels(enabled)

    @Test
    fun advertisedNamesAndLegacyIdsResolveToRealProviders() {
        assertEquals(listOf("p1-chat:7b", "p2-chat:7b", "My GPT"), enabled.map { it.publicId })
        for (model in enabled) assertEquals(model, catalog.resolve(model.publicId))
        assertEquals(third, catalog.resolve("p3-other"))
        assertEquals(third, catalog.resolve("other"))
        assertEquals(second, catalog.active(2, "chat:7b"))
        assertNull(catalog.active(0, "chat:7b"))
        assertNull(catalog.resolve("p9-chat:7b"))
    }

    @Test
    fun explicitProviderThenAliasTakePriorityOverLegacyNames() {
        val conflicting = third.copy(customAlias = "p2-chat:7b")
        val collision = GatewayModels(listOf(conflicting, second))
        assertEquals(listOf(second), collision.listedModels())
        assertEquals(second, collision.resolve(conflicting.publicId))
        val alias = third.copy(customAlias = "chat:7b")
        assertEquals(alias, GatewayModels(listOf(first, alias)).resolve("chat:7b"))
    }

    @Test
    fun ruleTargetOverridesAutomaticVisionAndPoolIncludingPreviouslySavedKeys() {
        for (target in listOf("2:chat:7b", second.routeKey)) {
            assertEquals(listOf(second), catalog.chatAttempts(
                first, true, target, listOf(first.routeKey), emptyList(), true, null, third,
            ))
        }
        assertTrue(catalog.chatAttempts(
            first, false, "99::gone", emptyList(), emptyList(), true, null, null,
        ).isEmpty())
    }

    @Test
    fun sessionFallbackKeepsBothProvidersAndHonorsManualOrder() {
        val ranked = listOf(first.routeKey, second.routeKey, third.routeKey)
        assertEquals(listOf(third, second, first), catalog.chatAttempts(
            third, false, null, emptyList(), ranked, true, second.routeKey, null,
        ))
        assertEquals(listOf(second, first, third), catalog.chatAttempts(
            second, false, null, ranked, emptyList(), false, third.routeKey, null,
        ))
        assertEquals(listOf(first, second), catalog.chatAttempts(
            third, true, null, ranked.take(2), ranked, true, null, null,
        ))
        assertEquals(listOf(second), catalog.chatAttempts(
            second, false, null, emptyList(), ranked, false, null, null,
        ))
    }

    @Test
    fun restrictedKeysFilterListingsRulesAndFallbacks() {
        val key = ApiKeyEntry("test", allowedModels = listOf(second.publicId), qtaiSjAccess = false)
        val limited = GatewayModels(enabled, key)
        assertFalse(limited.allowsAuto)
        assertEquals(listOf(second), limited.available)
        assertNull(limited.resolve(first.publicId))
        assertEquals(second, limited.resolve(first.modelId))
        assertTrue(limited.chatAttempts(
            second, false, first.routeKey, emptyList(), emptyList(), true, null, null,
        ).isEmpty())
        assertEquals(listOf(second), limited.chatAttempts(
            second, false, null, listOf(first.routeKey), enabled.map { it.routeKey }, true, third.routeKey, null,
        ))
        assertFalse(GatewayModels(enabled, autoEnabled = false).allowsAuto)
    }

    @Test
    fun rulesMatchPublicAndRawNamesWithOnlyStarAsWildcard() {
        val rule = RoutingRule(
            name = "test", pathPattern = "/v1/chat/completions",
            modelPattern = "model[fast]+*", providerId = 2L, apiKeyPattern = "demo",
        )
        fun matches(provider: Long, raw: String) = RoutingRuleManager.matchSingleRule(
            rule, "/v1/chat/completions", "alias", "demo-key", provider, raw,
        )
        assertTrue(matches(2L, "model[fast]+v1"))
        assertFalse(matches(2L, "modelfast"))
        assertFalse(matches(1L, "model[fast]+v1"))
    }
}
