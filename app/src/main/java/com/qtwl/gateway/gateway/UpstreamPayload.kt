package com.qtwl.gateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Only edit top-level request fields. A tool schema may itself contain "model" or "temperature". */
internal fun JsonObject.forUpstream(modelId: String, supportsSystemRole: Boolean = true): JsonObject {
    val fields = toMutableMap()
    fields["model"] = JsonPrimitive(modelId)
    fun clamp(name: String, min: Double, max: Double) {
        val number = fields[name] as? JsonPrimitive ?: return
        if (number.isString) return
        val value = number.doubleOrNull ?: return
        if (value < min || value > max) fields[name] = JsonPrimitive(value.coerceIn(min, max))
    }
    clamp("temperature", 0.0, 1.999)
    clamp("top_p", 0.0, 1.0)
    clamp("presence_penalty", -2.0, 2.0)
    clamp("frequency_penalty", -2.0, 2.0)
    val tokens = fields["max_tokens"] as? JsonPrimitive
    if (tokens != null && !tokens.isString) {
        tokens.longOrNull?.let { fields["max_tokens"] = JsonPrimitive(it.coerceIn(1L, 128_000L)) }
    }
    val messages = fields["messages"] as? JsonArray
    if (!supportsSystemRole && messages != null) fields["messages"] = messages.foldSystemMessages()
    return JsonObject(fields)
}

private fun JsonElement.role(): String? =
    ((this as? JsonObject)?.get("role") as? JsonPrimitive)?.contentOrNull

/** Do not stringify multimodal messages or silently discard unsupported system parts. */
private fun JsonArray.foldSystemMessages(): JsonArray {
    val (system, other) = partition { it.role() == "system" }
    if (system.isEmpty()) return this
    val instructions = system.map { message ->
        when (val content = (message as JsonObject)["content"]) {
            is JsonPrimitive -> content.contentOrNull ?: return this
            is JsonArray -> content.map { part ->
                val text = if (part is JsonObject) part["text"] else part
                (text as? JsonPrimitive)?.contentOrNull ?: return this
            }.joinToString("\n")
            else -> return this
        }
    }.joinToString("\n\n").trim()

    val index = other.indexOfFirst { it.role() == "user" }
    if (index < 0) {
        val user = buildJsonObject {
            put("role", "user")
            put("content", instructions)
        }
        return JsonArray(listOf(user) + other)
    }
    val user = other[index] as JsonObject
    val merged = when (val content = user["content"]) {
        is JsonArray -> {
            val prefix = buildJsonObject {
                put("type", "text")
                put("text", instructions)
            }
            JsonArray(listOf(prefix) + content)
        }
        is JsonPrimitive -> JsonPrimitive(instructions + "\n\n" + content.contentOrNull.orEmpty())
        null -> JsonPrimitive(instructions)
        else -> return this
    }
    return JsonArray(other.toMutableList().apply {
        this[index] = JsonObject(user + ("content" to merged))
    })
}

internal fun JsonObject.chatValidationError(): String? {
    val model = this["model"] as? JsonPrimitive
    if (model == null || !model.isString || model.content.isBlank()) {
        return "Provide a non-empty string for 'model'."
    }
    val messages = this["messages"] as? JsonArray
    if (messages.isNullOrEmpty() || messages.any { it !is JsonObject }) {
        return "'messages' must be a non-empty array of message objects."
    }
    return null
}

internal fun JsonObject.hasImage(): Boolean =
    (get("messages") as? JsonArray)?.any { message ->
        val content = (message as? JsonObject)?.get("content") as? JsonArray
        content?.any { part -> (part as? JsonObject)?.get("type") == JsonPrimitive("image_url") } == true
    } == true
