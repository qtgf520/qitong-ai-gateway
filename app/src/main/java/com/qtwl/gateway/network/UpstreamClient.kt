package com.qtwl.gateway.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ConnectionPool
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.concurrent.TimeUnit

/**
 * 上游 API 客户端 —— 支持 HTTP / SOCKS5 代理及账号密码认证
 *
 * 支持的代理配置：
 * - HTTP 无认证：java.net.Proxy(Type.HTTP, InetSocketAddress)
 * - HTTP 有认证：java.net.Proxy + okhttp3.Authenticator (Proxy-Authorization Basic)
 * - SOCKS5 无认证：Socks5SocketFactory（空用户名密码）
 * - SOCKS5 有认证：Socks5SocketFactory（RFC 1929 用户名/密码认证）
 */
object UpstreamClient {

    /** 全局并发上限：不再被 OkHttp 默认的「同 host 5 并发」卡住 */
    private const val MAX_REQUESTS = 128

    /** 同一 host（同一服务商域名）允许的并发；多 key 并行靠它 */
    private const val MAX_REQUESTS_PER_HOST = 64

    /** 连接池大小，与 per-host 并发匹配，避免复用不上反复握手 */
    private const val CONNECTION_POOL = 64

    @Volatile
    private var currentConfig: ProxyConfig? = null

    @Volatile
    private var client = createClient()

    /**
     * 当前生效的代理配置（精简版，供 UpstreamClient 内部使用）
     */
    data class ProxyConfig(
        val type: String = "HTTP",
        val host: String = "",
        val port: Int = 0,
        val username: String = "",
        val password: String = "",
        val enabled: Boolean = false
    ) {
        val isValid: Boolean get() = enabled && host.isNotBlank() && port > 0
    }

    /**
     * ★ v3.18.48 并发上限（修「多 key 调用互相阻塞」）
     *
     * OkHttp 默认 maxRequests=64 / **maxRequestsPerHost=5**，而网关所有上游请求
     * 往往打在同一个 host（同一服务商、同一域名）。一旦并发超过 5，第 6 个请求
     * 会进队列**等前一个跑完**——用户看到的就是「新提交要等上一个工作结束」。
     *
     * 这里把 per-host 提到 64，并把连接池扩到 64，配合 KeyPoolManager 的
     * per-request key 轮转，多 key 才能真正并行。
     * 注意：不设成 Integer.MAX_VALUE，保留上限避免上游 429 风暴时把内存打爆。
     */
    private fun tuneDispatcher(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val dispatcher = okhttp3.Dispatcher()
        dispatcher.maxRequests = MAX_REQUESTS
        dispatcher.maxRequestsPerHost = MAX_REQUESTS_PER_HOST
        return builder.dispatcher(dispatcher)
    }

    private fun createClient(): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)      // 0 = 无上限，流式响应不中断
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .callTimeout(0, TimeUnit.SECONDS)       // 0 = 无总超时，长流式不断连
            .connectionPool(ConnectionPool(CONNECTION_POOL, 30, TimeUnit.SECONDS)) // 空闲30秒回收
        tuneDispatcher(builder)

        val config = currentConfig
        if (config != null && config.isValid) {
            when (config.type.uppercase()) {
                "HTTP", "HTTPS" -> {
                    // 使用完整限定名避免与 okhttp3.Proxy 冲突
                    val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress(config.host, config.port))
                    builder.proxy(proxy)

                    // ★ v3.18.54 回环直连兜底：
                    //   proxy() 是「写死的代理」，所有请求都会被扔进代理——包括发往
                    //   127.0.0.1 的本地模型请求。而代理**访问不到手机回环地址**，
                    //   于是「本地模型在网关转发必失败 / 别的 APP 用它必失败」。
                    //   ProxySelector 优先于 proxy()：NO_PROXY 时 OkHttp 直连。
                    builder.proxySelector(object : java.net.ProxySelector() {
                        override fun select(uri: java.net.URI?): MutableList<java.net.Proxy> {
                            val host = uri?.host?.lowercase().orEmpty()
                            val loopback = host == "localhost" || host == "::1" ||
                                host == "0.0.0.0" || host.startsWith("127.") || host == "[::1]"
                            return if (loopback) mutableListOf(java.net.Proxy.NO_PROXY)
                            else mutableListOf(proxy)
                        }
                        override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {}
                    })

                    // 如果设置了用户名密码，配置 Proxy-Authorization (407 认证)
                    if (config.username.isNotBlank()) {
                        builder.proxyAuthenticator { _, response ->
                            if (response.code == 407) {
                                val credential = okhttp3.Credentials.basic(config.username, config.password)
                                response.request.newBuilder()
                                    .header("Proxy-Authorization", credential)
                                    .build()
                            } else {
                                null
                            }
                        }
                    }

                    // ★ 安全修复 v3.18.23-p1：移除 trust-all TrustManager + hostnameVerifier{true}。
                    // 旧实现使 HTTPS 代理下所有上游证书校验被跳过，中间人可截获上游 API Key。
                    // 现恢复 OkHttp 系统默认校验（证书链 + 域名匹配）。
                    // 说明：java.net.Proxy 本身不支持"到代理的 TLS"，原 trust-all 也并未实现
                    // 真正的 HTTPS 代理，仅是关闭了校验；如需抓包调试请使用系统级代理工具。
                }
                "SOCKS5", "SOCKS" -> {
                    // 使用自定义 Socks5SocketFactory（支持 RFC 1929 认证）
                    val socketFactory = Socks5SocketFactory(
                        proxyHost = config.host,
                        proxyPort = config.port,
                        username = config.username,
                        password = config.password
                    )
                    builder.socketFactory(socketFactory)
                }
            }
        }

        return builder.build()
    }

    /**
     * 设置代理配置（null 表示不使用代理）
     */
    fun setProxy(config: ProxyConfig?) {
        currentConfig = config
        client = createClient()
    }

    /**
     * 获取当前 OkHttpClient 实例（供 GatewayService 通用代理使用）
     */
    fun getOkHttpClient(): OkHttpClient = client

    /**
     * 获取直连 OkHttpClient（不走代理，供按模型粒度控制代理使用）
     */
    private var directClient: OkHttpClient = createDirectClient()

    private fun createDirectClient(): OkHttpClient {
        return tuneDispatcher(
            OkHttpClient.Builder()
                .connectTimeout(60, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .callTimeout(0, TimeUnit.SECONDS)
                .connectionPool(ConnectionPool(CONNECTION_POOL, 30, TimeUnit.SECONDS))
        ).build()
    }

    /**
     * 获取直连客户端（无代理）
     */
    fun getDirectClient(): OkHttpClient = directClient

    /**
     * 根据模型是否走代理，返回对应的客户端
     * @param useProxy true=走代理（使用配置了代理的client），false=直连
     */
    fun getClientForModel(useProxy: Boolean): OkHttpClient {
        return if (useProxy) client else directClient
    }

    /**
     * ★ v3.18.54 按「目标 URL」选客户端：本机回环地址强制直连。
     *
     * 为什么必须这样：
     *   AiModel.useProxy 默认 true（海外模型要走代理），用户把本地模型
     *   （127.0.0.1:18xxx）注册进模型列表后，useProxy 也是 true →
     *   请求会先被扔进 HTTP/SOCKS5 代理，而代理**根本访问不到手机回环地址**，
     *   于是「本地模型在网关里转发必失败 / 别的 APP 用它必失败」。
     *
     * 约定：只要上游 host 是 localhost / 127.* / ::1 / 0.0.0.0，就忽略 useProxy 直连。
     */
    fun getClientForUrl(url: String, useProxy: Boolean): OkHttpClient {
        if (isLoopbackUrl(url)) return directClient
        return if (useProxy) client else directClient
    }

    /** 判断 URL 是否指向本机回环（本地模型 / 本机服务不走代理） */
    fun isLoopbackUrl(url: String): Boolean {
        val host = try {
            java.net.URI(url).host?.lowercase().orEmpty()
        } catch (_: Throwable) { "" }
        if (host.isBlank()) {
            // URI 解析失败时退回字符串判断，避免漏掉
            return url.contains("://127.") || url.contains("://localhost") || url.contains("://[::1]")
        }
        return host == "localhost" || host == "::1" || host == "0.0.0.0" ||
            host.startsWith("127.") || host == "[::1]"
    }

    /**
     * 获取当前代理配置
     */
    fun getCurrentProxy(): ProxyConfig? = currentConfig

    private val jsonMediaType = "application/json".toMediaType()

    /**
     * 同步请求上游 API（非流式）
     */
    fun request(
        baseUrl: String,
        apiKey: String?,
        requestBody: String,
        path: String = "/v1/chat/completions"
    ): Response {
        val url = baseUrl.trimEnd('/') + path
        val builder = Request.Builder()
            .url(url)
            .post(requestBody.toRequestBody(jsonMediaType))

        if (!apiKey.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        builder.header("Content-Type", "application/json")

        return client.newCall(builder.build()).execute()
    }

    /**
     * 流式 SSE 请求上游 API
     */
    fun requestStream(
        baseUrl: String,
        apiKey: String?,
        requestBody: String,
        path: String = "/v1/chat/completions",
        listener: EventSourceListener
    ): EventSource {
        val url = baseUrl.trimEnd('/') + path
        val builder = Request.Builder()
            .url(url)
            .post(requestBody.toRequestBody(jsonMediaType))

        if (!apiKey.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        builder.header("Content-Type", "application/json")
        builder.header("Accept", "text/event-stream")

        val factory = EventSources.createFactory(client)
        return factory.newEventSource(builder.build(), listener)
    }

    /**
     * 获取模型列表
     */
    fun fetchModels(
        baseUrl: String,
        apiKey: String?,
        apiPath: String = "/v1/models"
    ): Response {
        val url = baseUrl.trimEnd('/') + apiPath
        val builder = Request.Builder().url(url).get()
        if (!apiKey.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $apiKey")
        }
        return client.newCall(builder.build()).execute()
    }
}