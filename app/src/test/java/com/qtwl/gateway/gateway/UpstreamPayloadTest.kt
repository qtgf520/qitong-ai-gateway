package com.qtwl.gateway.gateway

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamPayloadTest {
    @Test
    fun editsOnlyTopLevelParametersAndEscapesTheActualModel() {
        val original = Json.parseToJsonElement("""
            {
              "tools":[{"model":"keep","temperature":99,"max_tokens":0}],
              "model":"alias","temperature":-0.1,"top_p":1.5e1,
              "presence_penalty":-10,"frequency_penalty":9,"max_tokens":0,
              "stream":true,"messages":[{"role":"user","content":"hello"}]
            }
        """).jsonObject
        val model = "model\"\\$1"
        val sent = Json.parseToJsonElement(original.forUpstream(model).toString()).jsonObject
        assertEquals(JsonPrimitive(model), sent["model"])
        assertEquals(original["tools"], sent["tools"])
        assertEquals(original["messages"], sent["messages"])
        assertEquals(JsonPrimitive(true), sent["stream"])
        assertEquals(JsonPrimitive(0.0), sent["temperature"])
        assertEquals(JsonPrimitive(1.0), sent["top_p"])
        assertEquals(JsonPrimitive(-2.0), sent["presence_penalty"])
        assertEquals(JsonPrimitive(2.0), sent["frequency_penalty"])
        assertEquals(JsonPrimitive(1), sent["max_tokens"])
        assertEquals(JsonPrimitive("alias"), original["model"])
    }

    @Test
    fun failoverReappliesProviderPolicyWithoutFlatteningImagesOrOverwritingTheOriginal() {
        val original = Json.parseToJsonElement("""
            {"model":"qtai-sj","messages":[
              {"role":"system","content":[{"type":"text","text":"one"}]},
              {"role":"system","content":"two"},
              {"role":"user","name":"foo","content":[
                {"type":"image_url","image_url":{"url":"data:image/png;base64,abc"}},
                {"type":"text","text":"hello"}
              ]}
            ]}
        """).jsonObject
        assertTrue(original.hasImage())
        val first = original.forUpstream("first", supportsSystemRole = false)
        val user = first.getValue("messages").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("foo"), user["name"])
        val parts = user.getValue("content").jsonArray
        assertEquals(JsonPrimitive("one\n\ntwo"), parts.first().jsonObject["text"])
        assertEquals(original.getValue("messages").jsonArray.last().jsonObject["content"], parts.drop(1))
        val second = original.forUpstream("second", supportsSystemRole = true)
        assertEquals(original["messages"], second["messages"])
        assertEquals(JsonPrimitive("second"), second["model"])
    }

    @Test
    fun insertsAUserMessageWhenOnlySystemTextIsPresent() {
        val body = Json.parseToJsonElement("""{"messages":[{"role":"system","content":"instructions"}]}""").jsonObject
        val message = body.forUpstream("test", false).getValue("messages").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("user"), message["role"])
        assertEquals(JsonPrimitive("instructions"), message["content"])
    }

    @Test
    fun rejectsMissingOrMalformedChatFieldsBeforeSelectingAProvider() {
        for (body in listOf(
            """{}""", """{"model":null,"messages":[{}]}""", """{"model":{},"messages":[{}]}""",
            """{"model":" ","messages":[{}]}""", """{"model":"a","messages":[]}""",
            """{"model":"a","messages":[42]}""", """{"model":"a","messages":null}""",
        )) {
            assertNotNull(body, Json.parseToJsonElement(body).jsonObject.chatValidationError())
        }
        val valid = """{"model":"a","messages":[{"role":"user","content":"ok"}]}"""
        assertNull(Json.parseToJsonElement(valid).jsonObject.chatValidationError())
    }
}
