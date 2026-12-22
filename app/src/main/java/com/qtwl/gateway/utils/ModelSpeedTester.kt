package com.qtwl.gateway.utils

import android.util.Log
import com.qtwl.gateway.data.model.SpeedMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 模型测速器 —— 多轮采样 + warmup + 真实 token（v3.18.50 重做）
 *
 * ── 设计目标 ───────────────────────────────────────────────────────
 * 旧版每个模型只打一次请求，拿单次数字上排行榜，结果：
 * 排名乱跳、冷启动高估、TPS 只能看个大概。
 *
 * 新版按线上大模型测速站点的通行做法：
 *
 *   1. **warmup 轮**：先发一个 max_tokens=1 的极短请求并丢弃。
 *      目的：把 TCP/TLS 握手、上游模型冷加载的开销甩掉，
 *      不让它混进正式采样。warmup 失败不直接判死，但会记录。
 *   2. **正式采样 R 轮**（默认 3 轮）：每轮都是流式，
 *      记录 TTFT、decode 耗时、token 数。
 *   3. **聚合**：TTFT 取中位数（P50），TPS = 总token / 总decode秒，
 *      总耗时取 P50，jitter = TTFT 极差。
 *   4. **真实 token**：优先用上游 usage.completion_tokens；
 *      流式最后一包才有 usage，所以要累积；读不到才本地估算。
 *
 * ── 为什么 TPS 用「总token / 总decode」而不是「各轮 TPS 求平均」──
 * 各轮 token 数不同，算术平均会让「短轮」权重过高。
 * 用总量除总时长才是真正的加权平均，数学上才正确。
 *
 * ── 为什么 TTFT 取中位数而不是平均值 ────────────────────────────────
 * TTFT 分布长尾很重（偶尔被上游嘻2～5秒），平均值会被单次异常拉爆。
 * P50 才是「大多数情况下你会等多久」的真实答案。
 *
 * ── 线程/资源 ─────────────────────────────────────────────────────
 * 每次 measure() 都是 suspend + Dispatchers.IO，内部串行发请求，
 * 不并发打上游（避免测速本身把服务商打爆导致互相干扰）。
 * 总超时由外层用 timeoutMs 控制，所有轮次共享预算。
 */
class ModelSpeedTester(
    private val client: OkHttpClient = defaultClient()
) {

    /**
     * 测速主入口。
     *
     * @param rounds     正式采样轮数，默认 3；传 1 时退化成旧行为但那只是兼容用途
     * @param warmup     是否做预热轮，默认 true；巡检测速建议保留，手工快速探测可关
     * @param timeoutMs  整个测速（含 warmup）的总预算，默认 45 秒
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
    ): SpeedMetrics = withContext(Dispatchers.IO) {
        val path = chatPath?.let { if (it.startsWith("/")) it else "/$it" } ?: "/v1/chat/completions"
        val url = baseUrl.trimEnd('/') + path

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
            // ── 阶段 1：warmup（失败不致命，只是提醒 + 兼作能力探测）──
            if (warmup) {
                val warm = singleRound(url, modelId, apiKey, WARMUP_PROMPT, maxTokens = warmTokens, includeUsage = true)
                if (warm == null) {
                    // 再试一次，去掉 stream_options —— 区分「上游不支持该参数」与「模型真挂了」
                    val warmCompat = singleRound(url, modelId, apiKey, WARMUP_PROMPT, maxTokens = warmTokens, includeUsage = false)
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
                val r = singleRound(url, modelId, apiKey, prompt, maxTokens = MAX_TOKENS, includeUsage = useStreamOptions)
                if (r == null) {
                    lastError = "第 $i 轮无有效响应"
                    // 若带着 stream_options 失败，就地降级再试一次，避免整轮白跑
                    if (useStreamOptions) {
                        val retry = singleRound(url, modelId, apiKey, prompt, maxTokens = MAX_TOKENS, includeUsage = false)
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
            if (samples.isEmpty()) return@withTimeoutOrNull SpeedMetrics.failure(lastError.ifBlank { "全部轮次无响应" })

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
        url: String,
        modelId: String,
        apiKey: String?,
        prompt: String,
        maxTokens: Int,
        includeUsage: Boolean,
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
                    val err = runCatching { resp.body?.string()?.take(160) }.getOrNull().orEmpty()
                    Log.w(TAG, "HTTP ${resp.code} $err")
                    return null
                }
                val ct = resp.header("Content-Type", "").orEmpty()
                val isSSE = "text/event-stream" in ct

                if (isSSE) {
                    val source = resp.body?.source() ?: return null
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
                    val full = resp.body?.string().orEmpty()
                    val obj = runCatching { JSONObject(full) }.getOrNull() ?: return null
                    val content = obj.optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content", "")
                        .orEmpty()
                    if (content.isEmpty()) {
                        Log.w(TAG, "非流式响应无 content: ${full.take(160)}")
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
            null
        }
    }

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

        /** 默认总预算：3 轮 + warmup，每轮上限约 10s */
        const val DEFAULT_TIMEOUT_MS = 45_000L

        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            // 测速不重定向，避免把时间花在跳转上
            .followRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }
}
