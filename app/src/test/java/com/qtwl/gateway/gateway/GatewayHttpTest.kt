package com.qtwl.gateway.gateway

import android.content.SharedPreferences
import com.qtwl.gateway.GatewayApplication
import com.qtwl.gateway.data.db.AiModelDao
import com.qtwl.gateway.data.db.AppDatabase
import com.qtwl.gateway.data.db.ProviderDao
import com.qtwl.gateway.data.db.RoutingRuleDao
import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.Provider
import com.qtwl.gateway.data.model.RoutingRule
import com.sun.net.httpserver.HttpServer
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/** Real Ktor CIO and OkHttp on loopback. Only Android preferences and Room are mocked. */
class GatewayHttpTest {
    private val path = "/v1/chat/completions"
    private var port = 0
    private var server: EmbeddedServer<*, *>? = null
    private val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
    private val received = LinkedBlockingQueue<Pair<String, JsonObject>>()
    private val truncated = AtomicBoolean()
    private val upstream = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    // The Android application singleton normally comes from Application.onCreate().
    private val instance = GatewayApplication::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val original = instance.get(null)
    private val prefs = Mockito.mock(SharedPreferences::class.java) { call ->
        when (call.method.name) {
            "getBoolean", "getString", "getInt", "getLong" -> call.arguments[1]
            else -> Mockito.RETURNS_DEFAULTS.answer(call)
        }
    }

    @Before
    fun startServers() = runBlocking {
        val app = Mockito.mock(GatewayApplication::class.java)
        Mockito.doReturn(prefs).`when`(app).getSharedPreferences(Mockito.anyString(), Mockito.anyInt())
        val db = Mockito.mock(AppDatabase::class.java)
        val models = Mockito.mock(AiModelDao::class.java)
        val providers = Mockito.mock(ProviderDao::class.java)
        val rules = Mockito.mock(RoutingRuleDao::class.java)
        Mockito.`when`(db.aiModelDao()).thenReturn(models)
        Mockito.`when`(db.providerDao()).thenReturn(providers)
        Mockito.`when`(db.routingRuleDao()).thenReturn(rules)
        Mockito.`when`(models.getEnabledModelsList()).thenReturn(listOf(
            AiModel(providerId = 1, modelId = "demo", displayName = "First"),
            AiModel(providerId = 2, modelId = "demo", displayName = "Second"),
            AiModel(providerId = 2, modelId = "other:7b", displayName = "Other", customAlias = "friendly"),
        ))
        Mockito.`when`(rules.getEnabledRules()).thenReturn(listOf(
            RoutingRule(name = "deny", pathPattern = "/v1/chat/completions", modelPattern = "blocked", action = "block"),
            RoutingRule(name = "pin", pathPattern = "/v1/chat/completions", modelPattern = "reroute", targetModelKey = "2:demo"),
        ))
        upstream.createContext("/") { exchange ->
            exchange.use {
                val obj = Json.parseToJsonElement(it.requestBody.readBytes().decodeToString()).jsonObject
                received.add(it.requestURI.path to obj)
                val streaming = truncated.get() && obj["stream"] == JsonPrimitive(true)
                val payload = when {
                    streaming -> """data: {"choices":[{"delta":{"content":"first part"},"finish_reason":"length"}]}""" + "\n\ndata: [DONE]\n\n"
                    truncated.get() && obj.getValue("messages").jsonArray.size == 2 ->
                        """{"choices":[{"message":{"content":"first part"},"finish_reason":"length"}]}"""
                    else -> """{"choices":[{"message":{"content":"HTTP reply"},"finish_reason":"stop"}]}"""
                }
                val bytes = payload.encodeToByteArray()
                it.responseHeaders.set("Content-Type", if (streaming) "text/event-stream" else "application/json")
                it.sendResponseHeaders(if (it.requestURI.path.startsWith("/p1/")) 503 else 200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        for (id in 1L..2L) {
            val p = Provider(id = id, name = "p$id", type = "OpenAI", baseUrl = "http://127.0.0.1:${upstream.address.port}/p$id",
                supportsSystemRole = id == 2L)
            Mockito.`when`(providers.getProviderById(id)).thenReturn(p)
        }
        instance.set(null, app)
        RoutingRuleManager.invalidateCache()
        upstream.start()
        val gateway = GatewayService(db).createServer("127.0.0.1", 0)
        server = gateway
        gateway.start(wait = false)
        port = gateway.engine.resolvedConnectors().single().port
    }

    @After
    fun stopServers() {
        try {
            server?.stop(0, 2000)
        } finally {
            upstream.stop(0)
            client.connectionPool.evictAll()
            instance.set(null, original)
            RoutingRuleManager.invalidateCache()
        }
    }

    private fun request(path: String, body: String?, expected: Int): String {
        val req = Request.Builder().url("http://127.0.0.1:$port$path")
        if (body != null) req.post(body.toRequestBody("application/json".toMediaType()))
        return client.newCall(req.build()).execute().use {
            val data = it.body!!.string()
            assertEquals(data, expected, it.code)
            data
        }
    }

    private fun chat(id: String, stream: Boolean = false) =
        """{"model":"$id","messages":[{"role":"system","content":"s"},{"role":"user","content":"u"}],"stream":$stream}"""

    @Test
    fun advertisedNamesRouteToTheSelectedProviderOverJsonAndSse() {
        val listing = request("/v1/models", null, 200)
        assertTrue(listing.contains("p2-demo"))
        assertTrue(listing.contains("friendly"))
        assertTrue(request(path, chat("p2-demo"), 200).contains("HTTP reply"))
        val (target, body) = received.remove()
        assertEquals("/p2/v1/chat/completions", target)
        assertEquals(JsonPrimitive("demo"), body["model"])
        assertEquals(2, body.getValue("messages").jsonArray.size)
        val sse = request("/chat/completions", chat("friendly", true), 200)
        assertTrue(sse.contains("HTTP reply") && sse.contains("data: [DONE]"))
        assertEquals(JsonPrimitive("other:7b"), received.remove().second["model"])
    }

    @Test
    fun invalidBlockedAndUnknownRequestsStayLocalAndSavedRulesSelectTheirTarget() {
        request(path, "{", 400)
        request(path, chat("blocked"), 403)
        request(path, chat("missing"), 404)
        assertTrue(received.isEmpty())
        request(path, chat("reroute"), 200)
        assertEquals("/p2/v1/chat/completions", received.remove().first)
    }

    @Test
    fun failureAndForcedRetryUseTheCorrectModelAndSystemRolePolicy() {
        request(path, chat("p1-demo"), 503)
        assertEquals(1, received.remove().second.getValue("messages").jsonArray.size)
        Mockito.doReturn("2::other:7b").`when`(prefs).getString("forced_model", "")
        request(path, chat("p1-demo"), 200)
        assertEquals("/p1/v1/chat/completions", received.remove().first)
        val (retry, retryBody) = received.remove()
        assertEquals("/p2/v1/chat/completions", retry)
        assertEquals(JsonPrimitive("other:7b"), retryBody["model"])
        assertEquals(2, retryBody.getValue("messages").jsonArray.size)
    }

    @Test
    fun embeddingsUseTheSamePublicNameAsChat() {
        request("/v1/embeddings", """{"model":"friendly","input":"ok"}""", 200)
        val (embedPath, embedBody) = received.remove()
        assertEquals("/p2/v1/embeddings", embedPath)
        assertEquals(JsonPrimitive("other:7b"), embedBody["model"])
        assertTrue(received.isEmpty())
    }

    @Test
    fun continuationIsOptInAndRequestsOnlyOneJsonFollowUp() {
        truncated.set(true)
        for (stream in listOf(true, false)) {
            val response = request(path, chat("p2-demo", stream), 200)
            assertTrue(response.contains("first part"))
            assertTrue(response.contains("length"))
            received.remove()
            assertTrue(received.isEmpty())
        }
        Mockito.doReturn(true).`when`(prefs).getBoolean("auto_continue_on_length", false)
        for (stream in listOf(true, false)) {
            val response = request(path, chat("p2-demo", stream), 200)
            assertEquals("first partHTTP reply", parseBrainReply(response.encodeToByteArray()).text)
            if (stream) assertTrue(response.endsWith("data: [DONE]\n\n"))
            received.remove()
            val continuation = received.remove().second
            assertEquals(JsonPrimitive(false), continuation["stream"])
            assertEquals(3, continuation.getValue("messages").jsonArray.size)
            assertTrue(received.isEmpty())
        }
    }
}
