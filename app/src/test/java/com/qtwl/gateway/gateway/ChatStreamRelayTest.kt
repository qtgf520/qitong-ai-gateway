package com.qtwl.gateway.gateway

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatStreamRelayTest {
    private val truncated = """
        data: {"id":"a","choices":[{"index":0,"delta":{"content":"first "},"finish_reason":null}]}

        data:{"id":"a","choices":[{"index":0,"delta":{"content":"part"},"finish_reason":"length"}]}

        data: {"id":"a","choices":[],"usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}

        data: [DONE]
    """.trimIndent()

    private val next = Json.parseToJsonElement("""
        {"choices":[{"message":{"content":" and more"},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":6,"completion_tokens":4,"total_tokens":10}}
    """).jsonObject

    private fun relay(
        stream: String,
        enabled: Boolean = true,
        continuation: (String) -> JsonObject? = { error("Unexpected continuation") },
    ): String = runBlocking {
        val output = Buffer()
        relayChatStream(Buffer().writeUtf8(stream), enabled, { output.write(it) }, { continuation(it) })
        output.readUtf8()
    }

    @Test
    fun sendsJustTheSuffixThenUsageAndOneDoneEvenWithTrailingEmptyChoices() {
        val result = relay(truncated.replace("\n", "\r\n")) {
            assertEquals("first part", it)
            next
        }
        assertTrue(result.endsWith("data: [DONE]\n\n"))
        assertEquals(result.indexOf("[DONE]"), result.lastIndexOf("[DONE]"))
        assertFalse(result.contains("length"))
        val reply = parseBrainReply(result.encodeToByteArray())
        assertEquals("first part and more", reply.text)
        assertEquals(JsonPrimitive(15), reply.usage?.get("total_tokens"))
        val finishes = OpenAiStreamCompat.parseSseFrames(result).mapNotNull { it.firstChoice()?.get("finish_reason") }
        assertEquals(JsonPrimitive("stop"), finishes.last())
    }

    @Test
    fun disabledOrUnsuccessfulContinuationPreservesOriginalStopReason() {
        val disabled = relay(truncated, enabled = false)
        val failed = relay(truncated) { null }
        for (result in listOf(disabled, failed)) {
            assertTrue(result.contains("\"finish_reason\":\"length\""))
            assertEquals("first part", parseBrainReply(result.encodeToByteArray()).text)
            assertTrue(result.endsWith("data: [DONE]\n\n"))
        }
    }

    @Test
    fun doneOnlyStreamReportsErrorBeforeTerminatingAndIgnoresTrailingData() {
        val result = relay("data:[DONE]\n\ndata: ignored\n\n")
        assertEquals((OpenAiStreamCompat.emptyStreamErrorFrame() + OpenAiStreamCompat.doneFrame()).decodeToString(), result)
    }

    @Test
    fun preservesMultilineEventsAndAddsMissingDone() {
        val event = ": ping\n\nevent: message\ndata: {\"choices\":\ndata: []}\n\n"
        assertEquals(event + "data: [DONE]\n\n", relay(event))
    }

    @Test
    fun mergesNonStreamingResponseWithoutDroppingMetadata() {
        val original = Json.parseToJsonElement("""
            {"id":"keep","choices":[{"message":{"role":"assistant","content":"one"},"finish_reason":"length"}],
             "usage":{"prompt_tokens":2,"completion_tokens":3,"total_tokens":5}}
        """).jsonObject
        val merged = original.appendCompletion(next)
        assertEquals(original["id"], merged["id"])
        assertEquals("one and more", merged.completionText())
        assertEquals(JsonPrimitive("stop"), merged.firstChoice()?.get("finish_reason"))
        assertEquals(JsonPrimitive(15), merged["usage"]?.jsonObject?.get("total_tokens"))
    }
}
