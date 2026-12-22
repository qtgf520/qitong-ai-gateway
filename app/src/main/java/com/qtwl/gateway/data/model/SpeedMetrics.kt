package com.qtwl.gateway.data.model

import kotlinx.serialization.Serializable

/**
 * 测速结果 —— 多轮采样聚合后的三指标（v3.18.50 重做）
 *
 * ── 为什么重做 ─────────────────────────────────────────────────────
 * 旧实现每个模型只发**一次**请求，拿单次 TTFT/TPS 当成该模型的性能，
 * 直接写进排行榜参与调度。问题很实在：
 *
 *  ① 单次测量噪声极大。同一个模型两次测速 TTFT 能从 300ms 跳到 2s
 *     （上游排队、冷连接、KV cache 命中与否都会影响），
 *     排行榜因此每轮都在抖，用户看到「排名乱跳」。
 *  ② 冷启动没隔离。第一次请求要建 TCP/TLS、上游要加载模型，
 *     这段开销被算进 TTFT，等于系统性高估「慢」。
 *  ③ token 数靠字符数瞎估，TPS 只能算个大概。
 *  ④ 没有稳定性维度。平均 300ms 但偶尔 3s 的模型，
 *     实际体验比稳定 500ms 的差，但旧算法认为前者更好。
 *
 * ── 现在怎么做（对齐线上大模型测速站点的通用做法）────────────────
 *  · **warmup 轮**：先发一个极短请求丢弃，把冷启动开销排除在采样之外。
 *  · **多轮采样 + 取中位数**：默认 3 轮，TTFT 取 P50，抗单次抖动。
 *  · **真实 token 数**：优先读上游 usage.completion_tokens，
 *    读不到才本地估算，并如实标记来源。
 *  · **抖动单独记录**：TTFT 极差（max-min），作为稳定性惩罚项。
 *  · **综合评分 score**：把三个维度合成一个数，排行榜按它排。
 *
 * 字段全部带默认值 —— 旧缓存反序列化不会炸。
 */
@Serializable
data class SpeedMetrics(
    /** 首字延迟 P50（毫秒）；-1 表示测速失败 */
    val ttftMs: Long,
    /** 生成阶段吞吐（tokens/秒，按总 token / 总 decode 时间加权） */
    val tps: Double,
    /** 单次请求端到端耗时 P50（毫秒）；-1 表示测速失败 */
    val totalMs: Long,
    /** 本轮实际生成的 token 总数（多轮累加） */
    val tokenCount: Int,
    val measuredAt: Long,
    /** TTFT 抖动（多轮极差，毫秒）；单轮或全部一致时为 0 */
    val jitterMs: Long = 0L,
    /** 有效采样轮数（不含 warmup、不含失败轮） */
    val samples: Int = 1,
    /** 综合评分，越小越快越稳；失败时为 Double.MAX_VALUE */
    val score: Double = 0.0,
    /** 失败原因（成功时为空串） */
    val errorMessage: String = "",
    /** token 计数来源：usage=上游真实返回 / estimate=本地估算 */
    val tokenSource: String = "estimate",
) {
    /** 是否测速成功（有首字、且至少一轮有效采样） */
    val isSuccess: Boolean get() = ttftMs >= 0 && samples > 0

    companion object {
        val EMPTY = SpeedMetrics(0L, 0.0, 0L, 0, 0L)

        /** 构造失败结果，保留原因便于 UI 与日志区分 */
        fun failure(reason: String) = SpeedMetrics(
            ttftMs = -1,
            tps = 0.0,
            totalMs = -1,
            tokenCount = 0,
            measuredAt = System.currentTimeMillis(),
            samples = 0,
            score = Double.MAX_VALUE,
            errorMessage = reason.ifBlank { "测速失败" },
        )

        /**
         * 综合评分（越小越好）——
         *
         * 权重依据：用户对「多久看到第一个字」最敏感，其次是「字蹦得多快」，
         * 稳定性作为惩罚项而不是主项（否则极快的模型会因一次抖动被埋掉）。
         *
         *   ttft                权重 1.0（基准，毫秒）
         *   生成 1000 tok 耗时  权重 0.008
         *   jitter              权重 0.5
         *
         * 举例（都假设 jitter=0）：
         *   A: ttft=300ms, tps=50 → 300 + (1000/50*1000)*0.008 = 460
         *   B: ttft=800ms, tps=80 → 800 + (1000/80*1000)*0.008 = 900
         *   A 更快，符合直觉（首字快 500ms，吞吐差一点也能接受）。
         */
        fun computeScore(ttftMs: Long, tps: Double, jitterMs: Long): Double {
            if (ttftMs < 0) return Double.MAX_VALUE
            val decode1kMs = if (tps > 0.01) 1000.0 / tps * 1000.0 else 600_000.0
            return ttftMs.toDouble() + decode1kMs * 0.008 + jitterMs.coerceAtLeast(0L) * 0.5
        }
    }
}
