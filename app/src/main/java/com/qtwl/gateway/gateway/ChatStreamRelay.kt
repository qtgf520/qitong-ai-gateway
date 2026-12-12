package com.qtwl.gateway.gateway

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okio.BufferedSource

internal fun JsonObject.firstChoice(): JsonObject? =
    (get("choices") as? JsonArray)?.firstOrNull() as? JsonObject

internal fun JsonObject.completionText(): String {
    val choice = firstChoice() ?: return ""
    val message = choice["message"] as? JsonObject
    return OpenAiStreamCompat.textContent(message?.get("content") ?: choice["text"])
}

internal fun JsonObject.tokenCount(field: String): Int = (get(field) as? JsonPrimitive)?.intOrNull ?: 0

private fun JsonObject.withChoice(choice: JsonObject) =
    JsonObject(this + ("choices" to JsonArray(listOf(choice))))

private fun JsonObject.withAddedUsage(extra: JsonObject?): JsonObject {
    if (extra == null) return this
    val original = this["usage"] as? JsonObject
    val usage = extra.toMutableMap()
    if (original != null) {
        for (key in listOf("prompt_tokens", "completion_tokens", "total_tokens")) {
            usage[key] = JsonPrimitive(original.tokenCount(key) + extra.tokenCount(key))
        }
    }
    return JsonObject(this + ("usage" to JsonObject(usage)))
}

/** A non-streaming response needs the complete answer, whereas SSE clients already have the prefix. */
internal fun JsonObject.appendCompletion(next: JsonObject): JsonObject {
    val choice = firstChoice() ?: return this
    val message = choice["message"] as? JsonObject ?: return this
    val text = completionText() + next.completionText()
    val updated = JsonObject(choice + mapOf(
        "message" to JsonObject(message + ("content" to JsonPrimitive(text))),
        "finish_reason" to (next.firstChoice()?.get("finish_reason") ?: JsonPrimitive("stop")),
    ))
    return withChoice(updated).withAddedUsage(next["usage"] as? JsonObject)
}

/**
 * Relay complete SSE events, not arbitrary socket chunks. Only retain assistant text if
 * continuation is enabled. Defer the length/usage events until we know the final stop reason.
 */
internal suspend fun relayChatStream(
    source: BufferedSource,
    autoContinue: Boolean,
    emit: suspend (ByteArray) -> Unit,
    continueText: suspend (String) -> JsonObject?,
): JsonObject? {
    val text = if (autoContinue) StringBuilder() else null
    var terminal: JsonObject? = null
    var trailingUsage: JsonObject? = null
    var usage: JsonObject? = null
    var hasData = false
    suspend fun send(frame: JsonObject) = emit("data: $frame\n\n".encodeToByteArray())

    while (true) {
        val lines = mutableListOf<String>()
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (line.isEmpty()) {
                if (lines.isNotEmpty()) break
                continue
            }
            lines.add(line)
        }
        if (lines.isEmpty()) break
        val data = lines.filter { it.startsWith("data:") }.joinToString("\n") { it.substringAfter(':').trim() }
        if (data == "[DONE]") break
        if (data.isNotBlank()) hasData = true
        val frame = if (data.startsWith('{')) {
            try { Json.parseToJsonElement(data) as? JsonObject } catch (_: IllegalArgumentException) { null }
        } else null
        if (frame != null) {
            (frame["usage"] as? JsonObject)?.let { usage = it }
            val choice = frame.firstChoice()
            if (text != null && choice != null) {
                val delta = choice["delta"] as? JsonObject
                text.append(OpenAiStreamCompat.textContent(delta?.get("content")))
                if (choice["finish_reason"] == JsonPrimitive("length") && text.isNotBlank() &&
                    (frame["choices"] as JsonArray).size == 1
                ) {
                    // A final frame can carry both a last text delta and a finish reason.
                    if (!delta.isNullOrEmpty()) {
                        send(frame.withChoice(JsonObject(choice + ("finish_reason" to JsonNull))))
                    }
                    terminal = frame.withChoice(JsonObject(choice + ("delta" to buildJsonObject {})))
                    continue
                }
            }
            if (terminal != null && choice == null && frame["usage"] is JsonObject) {
                trailingUsage = frame
                continue
            }
        }
        emit(lines.joinToString("\n", postfix = "\n\n").encodeToByteArray())
    }

    if (!hasData) emit(OpenAiStreamCompat.emptyStreamErrorFrame())
    if (terminal != null) {
        val next = continueText(text.toString())
        val extra = next?.completionText().orEmpty()
        val choice = requireNotNull(terminal.firstChoice())
        if (extra.isNotBlank()) {
            val delta = buildJsonObject { put("content", extra) }
            send(terminal.withChoice(JsonObject(choice + mapOf("delta" to delta, "finish_reason" to JsonNull))))
            val finish = next?.firstChoice()?.get("finish_reason") ?: JsonPrimitive("stop")
            terminal = terminal.withChoice(JsonObject(choice + ("finish_reason" to finish)))
            val extraUsage = next?.get("usage") as? JsonObject
            if (trailingUsage != null) {
                trailingUsage = trailingUsage.withAddedUsage(extraUsage)
            } else if (terminal["usage"] is JsonObject) {
                terminal = terminal.withAddedUsage(extraUsage)
            }
        }
        send(terminal)
        trailingUsage?.let { send(it) }
        usage = (trailingUsage ?: terminal)["usage"] as? JsonObject ?: usage
    }
    emit(OpenAiStreamCompat.doneFrame())
    return usage
}
