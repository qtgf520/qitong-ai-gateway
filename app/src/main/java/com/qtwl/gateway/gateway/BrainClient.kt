package com.qtwl.gateway.gateway

import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.Provider
import com.qtwl.gateway.network.UpstreamClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class BrainReply(val text: String, val usage: JsonObject?, val byteCount: Int)

/** qtai-sj buffers the reply to process commands, even when the caller requested SSE. */
internal suspend fun requestBrainReply(
    provider: Provider,
    model: AiModel,
    prompt: String,
    message: String,
    stream: Boolean,
    retries: Int,
    rateLimitWaitMs: Long,
): BrainReply {
    val body = buildJsonObject {
        put("messages", buildJsonArray {
            add(buildJsonObject {
                put("role", "system")
                put("content", prompt)
            })
            add(buildJsonObject {
                put("role", "user")
                put("content", message)
            })
        })
        put("max_tokens", 500)
        put("temperature", 0.7)
        put("stream", stream)
    }
    return requestAssistantCompletion(provider, model, body, retries, rateLimitWaitMs)
}

internal suspend fun requestAssistantCompletion(
    provider: Provider,
    model: AiModel,
    body: JsonObject,
    retries: Int,
    rateLimitWaitMs: Long,
): BrainReply = withContext(Dispatchers.IO) {
    val requestBody = body.forUpstream(model.modelId, provider.supportsSystemRole)
        .toString().toRequestBody("application/json".toMediaType())
    val path = provider.chatPath?.takeIf { it.isNotBlank() } ?: "/v1/chat/completions"
    val url = provider.resolvedBaseUrl.trimEnd('/') + "/" + path.trimStart('/')
    KeyPoolManager.executeWithKeyRotation(
        providerId = provider.id,
        rawApiKey = provider.apiKey,
        client = UpstreamClient.getClientForModel(model.useProxy).newBuilder()
            .readTimeout(60, TimeUnit.SECONDS).build(),
        maxSameKeyRetries = retries,
        rateLimitMaxWaitMs = rateLimitWaitMs,
    ) { key ->
        Request.Builder().url(url).post(requestBody)
            .apply { if (key.isNotBlank()) header("Authorization", "Bearer $key") }
            .build()
    }.use { response ->
        if (!response.isSuccessful) throw IOException("Upstream HTTP ${response.code}")
        val bytes = response.body?.bytes() ?: throw IOException("Missing assistant response")
        parseBrainReply(bytes)
    }
}

internal fun parseBrainReply(bytes: ByteArray): BrainReply {
    val body = bytes.decodeToString().trimStart()
    // Some providers ignore stream=true and send a single JSON completion instead.
    val frames = if (body.startsWith('{')) {
        listOf(Json.parseToJsonElement(body).jsonObject)
    } else {
        OpenAiStreamCompat.parseSseFrames(body)
    }
    var usage: JsonObject? = null
    val text = buildString {
        for (frame in frames) {
            if (frame["error"] is JsonObject) throw IOException("Upstream assistant error")
            (frame["usage"] as? JsonObject)?.let { usage = it }
            val choice = (frame["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val message = (choice?.get("delta") ?: choice?.get("message")) as? JsonObject
            append(OpenAiStreamCompat.textContent(message?.get("content") ?: choice?.get("text") ?: frame["content"]))
        }
    }
    if (text.isBlank()) throw IOException("Empty assistant response")
    return BrainReply(text, usage, bytes.size)
}
