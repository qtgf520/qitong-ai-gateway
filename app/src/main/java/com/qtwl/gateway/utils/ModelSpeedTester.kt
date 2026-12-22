package com.qtwl.gateway.utils

import android.util.Log
import com.qtwl.gateway.data.model.SpeedMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 模型测速器 —— 多轮采样 + warmup + 真实 token（v3.18.51）
 *
 * ── v3.18.51 关键修复：测速必须走和服务商请求相同的网络通道 ────────
 * 旧实现 `OkHttpClient.Builder()...build()` 自建了一个**裸客户端**，
 * 完全绕过 APP 的代理配置（`UpstreamClient.createClient()` 里的
 * java.net.Proxy / Socks5SocketFactory）。后果：
 *   · 用户在「代理设置」里配了 HTTP/SOCKS5 代理，网关正常转发上游没问题，
 *     但测速器连的是直连——需要代理才能访问的模型（OpenAI / Claude 等）
 *     一律超时，于是排行榜**全部显示「错误/失败」**。
 * 现在改为运行时通过 [UpstreamClient.getClientForModel] 按当前模型的
 * `useProxy` 取客户端，与真实转发链路口径完全一致：测速能通 = 转发能通。
 *
 * ── 同时修掉的两个「假失败」 ─────────────────────────────────────
 *  1. SSE 判定只认 `Content-Type: text/event-stream`。但很多代理 / 中转
 *     会把响应头改写成 `text/plain` 或干脆不返回，导致流式被当成非流式解析，
 *     `choices[0].message` 不存在 → 判 null → 整轮失败。现改为「按 body
 *     首行是否 data: 嗅探」，Content-Type 仅作辅助。
 *  2. 错误信息原来只有 `HTTP 404`，用户看不出原因。现在把上游返回体的
 *     error.message 抽出来带上（截断），排查一眼可见。
 *
 * ── 设计目标（v3.18.50 已建立，保留）──────────────────────────────
 *   1. warmup 轮：把 TCP/TLS 握手、上游冷加载开销甩掉，不进正式采样。
 *   2. 正式采样 R 轮（默认 3 轮），每轮流式记录 TTFT / decode / token。
 *   3. 聚合：TTFT 取 P50，TPS = 总token / 总decode秒，jitter = TTFT 极差。
 *   4. 真实 token：优先 usage.completion_tokens，读不到才本地估算。
 *
 * ── 线程/资源 ─────────────────────────────────────────────────────
 * 每次 measure() 都是 suspend + Dispatchers.IO，内部串行发请求，
 * 不并发打上游（避免测速本身把服务商打爆导致互相干扰）。
 */
class ModelSpeedTester {

    /**
     * 测速主入口。
     *
     * @param useProxy       该模型是否走代理（来自 AiModel.useProxy），决定用哪个 OkHttp 客户端。
     *                       漏传默认 true，与 AiModel 默认值保持一致。
     * @param rounds         正式采样轮数，默认 3。
     * @param warmup         是否做预热轮，默认 true。
     * @param timeoutMs      整个测速（含 warmup）的总预算，默认 60 秒。
     *                       原 45s 对 3 轮 + warmup 偏紧，慢模型会被误杀成「超时失败」。
     */
    suspend fun measure(
        modelId: String,
        baseUrl: String,
        apiKey: String?,
        chatPath: String? = null,
        prompt: String = DEFAULT_PROMPT,
        rounds: Int = DEFAULT_ROUNDS,
        warmup: Boolean = true,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        useProxy: Boolean = true,
    ): SpeedMetrics = withContext(Dispatchers.IO) {
        val path = chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
        val url = baseUrl.trimEnd('/') + path
        // ★ 与网关真实转发用同一个客户端（含代理/直连选择），测速结论才有意义
        // ⚠️ 但转发用的 client 是 readTimeout(0)=无限读、callTimeout(0)=无限调用超时，
        //   那是为了支持长流式对话。测速直接用它会有致命副作用：
        //   上游接了连接却一个字节都不吐时，请求会**永久挂住**，
        //   协程 withTimeoutOrNull 也无法中断 OkHttp 的阻塞 execute()，
        //   线程就此泄漏 —— 用户看到的是「一直转圈」，比「失败」更糟。
        //   解法：newBuilder() 派生一个子客户端，只覆盖超时参数。
        //   OkHttp 的 newBuilder 共享 dispatcher / 连接池 / DNS，
        //   代理与 TLS 配置原样继承，不额外开连接池。
        val client = com.qtwl.gateway.network.UpstreamClient.getClientForModel(useProxy)
            .newBuilder()
            .connectTimeout(CONNECT_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        val result = withTimeoutOrNull(timeoutMs) {
            // ── 阶段 0：探测上游是否支持 stream_options ──
            //
            // 不少 OpenAI 兼容上游（one-api / new-api 老版本、部分自建代理）不认
            // `stream_options`，收到就直接 400 `unknown field`，**整轮必挂**。
            // 这里用 warmup 轮顺便当探针：warmup 失败就判定为「stream_options 不受支持」，
            // 后续正式采样降级为不带该字段（代价是拿不到真实 usage，退回本地估算）。
            var useStreamOptions = true

            // ⚠️ warmup 的 max_tokens 不能用 1：很多模型在 max_tokens=1 时会返回空 content
            //   （token 预算被截在特殊 token 上），singleRound 会判成 null，从而被误判为
            //   「上游不支持 stream_options」并错误降级。用 8 足够暖连接又保证有内容回来。
            val warmTokens = WARMUP_MAX_TOKENS
            // 记录「最近一次单轮失败的可读原因」，用于最终 errorMessage
            var lastFail = ""
            val onFail: (String) -> Unit = { if (it.isNotBlank()) lastFail = it }

            // ── 阶段 1：warmup（失败不致命，只是提醒 + 兼作能力探测）──
            if (warmup) {
                val warm = singleRound(
                    client, url, modelId, apiKey, WARMUP_PROMPT,
                    maxTokens = warmTokens, includeUsage = true, onFail = onFail,
                )
                if (warm == null) {
                    // 再试一次，去掉 stream_options —— 区分「上游不支持该参数」与「模型真挂了」
                    val warmCompat = singleRound(
                        client, url, modelId, apiKey, WARMUP_PROMPT,
                        maxTokens = warmTokens, includeUsage = false, onFail = onFail,
                    )
                    if (warmCompat != null) {
                        useStreamOptions = false
                        Log.i(TAG, "上游不支持 stream_options，已降级（token 数改用本地估算）: $modelId")
                    } else {
                        Log.w(TAG, "warmup 失败，继续正式采样: $modelId")
                    }
                }
            }

            // ── 阶段 2：多轮采样 ──
            val samples = ArrayList<Round>(rounds.coerceAtLeast(1))
            var lastError = ""
            for (i in 1..rounds.coerceAtLeast(1)) {
                val r = singleRound(
                    client, url, modelId, apiKey, prompt,
                    maxTokens = MAX_TOKENS, includeUsage = useStreamOptions, onFail = onFail,
                )
                if (r == null) {
                    lastError = "第 $i 轮无有效响应"
                    // 若带着 stream_options 失败，就地降级再试一次，避免整轮白跑
                    if (useStreamOptions) {
                        val retry = singleRound(
                            client, url, modelId, apiKey, prompt,
                            maxTokens = MAX_TOKENS, includeUsage = false, onFail = onFail,
                        )
                        if (retry != null) {
                            useStreamOptions = false
                            Log.i(TAG, "采样轮降级成功（去掉 stream_options）: $modelId")
                            samples += retry
                            continue
                        }
                    }
                    // 单轮失败不立刻判死，给上游一次自愈机会
                    continue
                }
                samples += r
            }
            if (samples.isEmpty()) {
                // ★ v3.18.51：带上真实原因（HTTP 404 · model not found / 连接超时 / 域名解析失败…）
                val reason = lastFail.ifBlank { lastError.ifBlank { "全部轮次无响应" } }
                return@withTimeoutOrNull SpeedMetrics.failure(reason)
            }

            // ── 阶段 3：聚合 ──
            val ttfts = samples.map { it.ttftMs }.sorted()
            val totals = samples.map { it.totalMs }.sorted()
            val p50Ttft = ttfts[ttfts.size / 2]
            val p50Total = totals[totals.size / 2]
            val jitter = (ttfts.last() - ttfts.first()).coerceAtLeast(0L)

            // TPS：总 token / 总 decode 秒（真正的加权平均）
            val totalTokens = samples.sumOf { it.tokens }
            val totalDecodeMs = samples.sumOf { it.decodeMs }.coerceAtLeast(1L)
            val tps = if (totalTokens > 0) totalTokens / (totalDecodeMs / 1000.0) else 0.0

            // token 数是否来自上游真实 usage：全部轮次都拿到才算真实
            val realUsage = samples.all { it.fromUsage }

            SpeedMetrics(
                ttftMs = p50Ttft,
                tps = tps,
                totalMs = p50Total,
                tokenCount = totalTokens,
                measuredAt = System.currentTimeMillis(),
                jitterMs = jitter,
                samples = samples.size,
                score = SpeedMetrics.computeScore(p50Ttft, tps, jitter),
                errorMessage = "",
                tokenSource = if (realUsage) "usage" else "estimate",
            )
        }

        // ── 总超时：已经采到的轮次无法拿出来了，只能报失败并说明原因 ──
        result ?: SpeedMetrics.failure("测速超时（${timeoutMs / 1000}s）").also {
            Log.w(TAG, "测速总超时 $modelId (${timeoutMs}ms)")
        }
    }

    /** 单轮采样结果 */
    private data class Round(
        val ttftMs: Long,
        val totalMs: Long,
        val decodeMs: Long,
        val tokens: Int,
        val fromUsage: Boolean,
    )

    /**
     * 跑一轮流式请求。返回 null 表示这轮不可用（HTTP 错 / 超时 / 无内容）。
     *
     * 兼容两种情况：
     *   · 上游真流式（text/event-stream）→ 逐包计时，TTFT 即首包内容抵达时间
     *   · 上游把 stream 降级成完整 JSON → 退化为「首字≈全文抵达」，
     *     这时 TTFT 会偏大，但至少不会丢掉这次测量；decodeMs 计为 0，不计入 TPS。
     */
    private fun singleRound(
        client: okhttp3.OkHttpClient,
        url: String,
        modelId: String,
        apiKey: String?,
        prompt: String,
        maxTokens: Int,
        includeUsage: Boolean,
        /** 失败原因回调：把「HTTP 404 · model not found」这类可读原因带回上层，
         *  不再让用户只看到笼统的「测速失败」。 */
        onFail: (String) -> Unit = {},
    ): Round? {
        val body = buildPayload(modelId, prompt, maxTokens, includeUsage)
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_TYPE))
            .apply { if (!apiKey.isNullOrBlank()) header("Authorization", "Bearer $apiKey") }
            .build()

        val t0 = System.currentTimeMillis()
        var tFirst: Long? = null
        var tLast: Long = 0L
        // ⚠️ 不能对每个 delta 单独 estimateTokens 再累加：
        //   estimateTokens 内部有 coerceAtLeast(1)，而流式 delta 常常只有 1～2 个字，
        //   逐包估算会把每个包都抬到 ≥1 token，包多的时候 token 数虚高数倍、TPS 跟着虚高。
        //   正确做法是先拼完整文本，最后统一估算一次。
        val textBuf = StringBuilder()
        var usageTokens = -1

        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // 把上游 error.message 抽出来，别再让用户只看到 "HTTP 404"
                    val raw = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                    val detail = extractErrorDetail(raw)
                    Log.w(TAG, "HTTP ${resp.code} $detail")
                    onFail("HTTP ${resp.code}" + if (detail.isNotBlank()) " · $detail" else "")
                    return null
                }
                val ct = resp.header("Content-Type", "").orEmpty()

                // ★ v3.18.51：SSE 不再只信 Content-Type。
                //   很多代理/中转把响应头改写成 text/plain 或干脆不给，
                //   若按 Content-Type 判定就会走非流式解析分支，
                //   而流式响应体里没有 choices[0].message → 被判无 content → 整轮失败。
                //   这里先 peek 一小段 body，只要出现 "data:" 前缀就按 SSE 处理。
                val peekSource = resp.body?.source() ?: return null
                val isSSE = "text/event-stream" in ct || peekLooksLikeSSE(peekSource)
                if (isSSE) {
                    val source = peekSource
                    while (!source.exhausted()) {
                        val line = source.readUtf8Line() ?: continue
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        if (data == "[DONE]") break
                        // 上游在最后一包才带 usage，这里每包都抓一次，取最后一个非空值
                        parseUsageTokens(data)?.let { if (it > 0) usageTokens = it }
                        val delta = parseDelta(data)
                        if (!delta.isNullOrEmpty()) {
                            val now = System.currentTimeMillis()
                            if (tFirst == null) tFirst = now
                            tLast = now
                            textBuf.append(delta)
                        }
                    }
                } else {
                    val full = peekSource.readUtf8().orEmpty()
                    val obj = runCatching { JSONObject(full) }.getOrNull()
                    val content = obj?.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.let { if (it.isNull("content")) "" else it.optString("content", "") }
                        .orEmpty()
                    if (content.isEmpty()) {
                        val detail = extractErrorDetail(full)
                        Log.w(TAG, "非流式响应无 content: $detail")
                        onFail("响应无内容" + if (detail.isNotBlank()) " · $detail" else "")
                        return null
                    }
                    val now = System.currentTimeMillis()
                    tFirst = now
                    tLast = now
                    textBuf.append(content)
                    parseUsageTokens(full)?.let { if (it > 0) usageTokens = it }
                }

                val first = tFirst ?: return null
                if (tLast == 0L) tLast = System.currentTimeMillis()
                val ttft = first - t0
                val total = tLast - t0
                // decode 区间：首包到末包。只有一包（或非流式）时 decode=0，不计 TPS
                val decode = (tLast - first).coerceAtLeast(0L)
                // 优先真实 usage；拿不到才对整段文本估算一次
                val tokens = if (usageTokens > 0) usageTokens else estimateTokens(textBuf.toString())
                Round(
                    ttftMs = ttft.coerceAtLeast(1L),
                    totalMs = total.coerceAtLeast(1L),
                    decodeMs = decode,
                    tokens = tokens,
                    fromUsage = usageTokens > 0,
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "单轮异常: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            // 把网络层异常翻译成人话：SocketTimeout→超时、UnknownHost→域名解析失败、SSL→证书
            onFail(describeException(e))
            null
        }
    }

    /** 把网络异常翻译成用户能看懂的短句（原来只有「测速失败」四个字，无法排查） */
    private fun describeException(e: Exception): String = when (e) {
        is java.net.SocketTimeoutException -> "连接超时"
        is java.net.UnknownHostException -> "域名解析失败（检查 Base URL）"
        is javax.net.ssl.SSLException -> "TLS 握手失败（证书/代理）"
        is java.net.ConnectException -> "连接被拒绝（端口/代理未启动）"
        else -> e.javaClass.simpleName + (e.message?.let { " · " + it.take(60) } ?: "")
    }

    /**
     * 从上游错误体里抽出可读信息。
     *
     * OpenAI 风格：`{"error":{"message":"...","type":"..."}}`
     * 也有部分上游直接给 `{"message":"..."}` 或纯文本。
     * 抽不到就返回去空白后的前 100 字。
     */
    private fun extractErrorDetail(raw: String): String {
        if (raw.isBlank()) return ""
        runCatching {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message", "")
                ?.takeIf { it.isNotBlank() }?.let { return it.take(100) }
            obj.optString("message", "").takeIf { it.isNotBlank() }?.let { return it.take(100) }
        }
        return raw.replace(Regex("\\s+"), " ").trim().take(100)
    }

    /**
     * 嗅探响应体是否其实是 SSE。
     *
     * 只 peek 不消费：用 `buffer` 复制前若干字节判断，不推进原 source 的读位置。
     * 判据：前 512 字节里出现行首 `data:` —— 这是 SSE 的唯一硬特征，
     * 比 Content-Type 可靠得多（代理/中转经常把它改写掉）。
     */
    private fun peekLooksLikeSSE(source: okio.BufferedSource): Boolean = runCatching {
        source.request(512)
        val peek = source.buffer.clone()
        val head = peek.readUtf8(minOf(peek.size, 512L))
        head.lineSequence().any { it.startsWith("data:") } || head.startsWith("data:")
    }.getOrDefault(false)

    /** 从任意 JSON 包里抽 usage.completion_tokens（没有就返回 null） */
    private fun parseUsageTokens(jsonStr: String): Int? = runCatching {
        val obj = JSONObject(jsonStr)
        val usage = obj.optJSONObject("usage") ?: return@runCatching null
        val n = usage.optInt("completion_tokens", 0)
        if (n > 0) n else null
    }.getOrNull()

    /** 抽 delta.content（兼容 reasoning_content 但**不计入** token，避免思考型模型 TPS 虚高） */
    private fun parseDelta(jsonStr: String): String? = runCatching {
        val obj = JSONObject(jsonStr)
        val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return@runCatching null
        val delta = choice.optJSONObject("delta") ?: return@runCatching null
        // ⚠️ 不能用 optString("content", null)：Android org.json 的 optString(name, fallback)
        //   走 JSON.toString(value)，而 JSONObject.NULL.toString() == "null"，
        //   于是 content 为 JSON null 时会返回 4 字符的 "null" 字符串 ——
        //   既污染内容（拼进 TPS 估算）又虚增 token 数。必须先用 isNull 判定。
        if (delta.isNull("content")) return@runCatching null
        delta.optString("content").takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * 本地 token 估算（仅在拿不到 usage 时用）
     * 中文约 0.65 token/字，英文约 0.25 token/字符（即 4 字符 ≈ 1 token）。
     */
    private fun estimateTokens(text: String): Int {
        val chinese = text.count { it in '\u4e00'..'\u9fa5' }
        val other = text.length - chinese
        return (chinese * 0.65 + other / 4.0).toInt().coerceAtLeast(1)
    }

    private fun buildPayload(modelId: String, prompt: String, maxTokens: Int, includeUsage: Boolean): String =
        JSONObject().apply {
            put("model", modelId)
            put("stream", true)
            // 让上游尽量返回真实 usage（OpenAI / 新版 one-api 支持；老上游会 400，故可关）
            if (includeUsage) {
                put("stream_options", JSONObject().apply { put("include_usage", true) })
            }
            put("max_tokens", maxTokens)
            put("temperature", 0.0)
            put("messages", org.json.JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", prompt)
                })
            })
        }.toString()

    companion object {
        private const val TAG = "ModelSpeedTester"

        /** 基准 prompt：长度适中、输出长度稳定 —— 太短测不出 TPS，太长排队时间比重过高 */
        const val DEFAULT_PROMPT = "请用大约 80 个汉字介绍一下你自己，只输出正文，不要任何前缀。"

        /** warmup 用极短 prompt，只为暖连接 */
        private const val WARMUP_PROMPT = "hi"

        /**
         * warmup 的 max_tokens。
         * 不能用 1：多数模型在 max_tokens=1 时只输出特殊/空 token，content 为空，
         * 会被 singleRound 判成失败，从而误判「上游不支持 stream_options」。
         */
        private const val WARMUP_MAX_TOKENS = 8

        /** 正式采样的 max_tokens：给足空间让 decode 阶段能测出来 */
        private const val MAX_TOKENS = 160

        /** 默认采样轮数 */
        const val DEFAULT_ROUNDS = 3

        /**
         * 默认总预算：warmup + 3 轮采样。
         *
         * 原 45s 偏紧：慢模型（首字 2～3s + 生成）3 轮加起来容易撞线，
         * 一旦撞线整次测速被判「超时失败」，用户看到的就是满屏失败。
         * 放到 90s，配合 GatewayForegroundService 的串行测速不至于失控。
         */
        const val DEFAULT_TIMEOUT_MS = 90_000L
        /**
         * ★ v3.18.51：单个 HTTP 请求的硬超时（防止「无限读」把测速挂死）
         *
         * 转发用的 client 是 readTimeout(0)/callTimeout(0)（为支持长流式），
         * 测速若原样复用，遇到「接了连接不吐数据」的上游会永久阻塞，
         * 协程超时也中断不了 OkHttp 的阻塞 IO。这里给每单项设上限：
         *   · CALL_TIMEOUT 必须 > READ_TIMEOUT，否则 callTimeout 会抢在
         *     readTimeout 前把正常的慢流式请求砍掉；
         *   · 三项都取 DEFAULT_TIMEOUT_MS 的一半以下，
         *     保证单个请求失败后还有时间做降级重试，不会整轮超预算。
         */
        private const val CONNECT_TIMEOUT_SEC = 15L
        private const val READ_TIMEOUT_SEC = 30L
        private const val CALL_TIMEOUT_SEC = 40L

        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        // ★ v3.18.51：删除自建 defaultClient()。
        //   客户端统一由 UpstreamClient.getClientForModel(useProxy) 在运行时提供，
        //   保证测速与真实转发走同一条网络路径（含用户配置的代理）。
        //   旧的自建客户端会让「需要代理才能访问」的模型测速全部超时失败。
    }
}
