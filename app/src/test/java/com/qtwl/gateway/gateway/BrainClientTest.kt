package com.qtwl.gateway.gateway

import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.Provider
import com.qtwl.gateway.network.UpstreamClient
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue

class BrainClientTest {
    @Test
    fun proxyAndDirectRequestsSendValidJsonAndReadJsonOrSse() = runBlocking {
        val requests = LinkedBlockingQueue<Pair<String, JsonObject>>()
        val direct = server("direct", """{"choices":[{"message":{"content":"direct reply"}}]}""", requests)
        val proxy = server("proxy", """
            data:{"choices":[{"delta":{"content":"proxied"}}]}

            data: {"choices":[{"delta":{"content":" reply"}}]}

            data: {"choices":[],"usage":{"total_tokens":9}}

            data:[DONE]

        """.trimIndent(), requests)
        val previous = UpstreamClient.getCurrentProxy()
        try {
            val provider = Provider(
                id = 7, name = "test", type = "OpenAI", supportsSystemRole = true,
                baseUrl = "http://127.0.0.1:${direct.address.port}", chatPath = "custom/chat",
            )
            val model = AiModel(providerId = 7, modelId = "test\"\\model", displayName = "demo")
            val prompt = "You are \"helpful\"."
            val message = "你好\nline two\\end"
            UpstreamClient.setProxy(UpstreamClient.ProxyConfig(
                host = "127.0.0.1", port = proxy.address.port, enabled = true,
            ))

            val viaProxy = requestBrainReply(provider, model, prompt, message, true, 1, 0)
            assertEquals("proxied reply", viaProxy.text)
            assertEquals(JsonPrimitive(9), viaProxy.usage?.get("total_tokens"))
            val (route, body) = requests.remove()
            assertEquals("proxy /custom/chat", route)
            assertEquals(JsonPrimitive(model.modelId), body["model"])
            assertEquals(JsonPrimitive(true), body["stream"])
            val messages = body.getValue("messages").jsonArray
            assertEquals(JsonPrimitive(prompt), messages[0].jsonObject["content"])
            assertEquals(JsonPrimitive(message), messages[1].jsonObject["content"])

            // The direct provider ignores stream=true and returns a regular completion.
            val reply = requestBrainReply(provider, model.copy(useProxy = false), prompt, message, true, 1, 0)
            assertEquals("direct reply", reply.text)
            assertEquals("direct /custom/chat", requests.remove().first)

            UpstreamClient.setProxy(null)
            requestBrainReply(provider, model, prompt, message, false, 1, 0)
            val (noProxy, normal) = requests.remove()
            assertEquals("direct /custom/chat", noProxy)
            assertEquals(JsonPrimitive(false), normal["stream"])
        } finally {
            UpstreamClient.setProxy(previous)
            proxy.stop(0)
            direct.stop(0)
        }
    }

    @Test
    fun upstreamErrorsAndEmptyStreamsDoNotBecomeAssistantText() {
        for (payload in listOf(
            "data: [DONE]\n\n",
            """{"choices":[{"message":{"content":null}}]}""",
            "data: {\"error\":{\"message\":\"unavailable\"}}\n\n",
        )) {
            assertThrows(IOException::class.java) { parseBrainReply(payload.encodeToByteArray()) }
        }
    }

    private fun server(
        name: String,
        reply: String,
        requests: LinkedBlockingQueue<Pair<String, JsonObject>>,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            exchange.use {
                val request = it.requestBody.readBytes().decodeToString()
                requests.add("$name ${it.requestURI.path}" to Json.parseToJsonElement(request).jsonObject)
                val bytes = reply.encodeToByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        start()
    }
}
