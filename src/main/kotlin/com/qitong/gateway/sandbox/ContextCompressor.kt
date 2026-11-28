package com.qitong.gateway.sandbox

/**
 * v1.272 上下文预算压缩引擎（参考 AstrBot Auto Context Compression 思想）
 *
 * 背景问题：
 *  - v1.271 及之前：QQ/微信多轮历史只按「条数」裁剪（HISTORY_MAX=10），不看 token 数量。
 *    用户发长文（代码/日志/大段资料）时，10 条历史可能就有几万 token，直接撑爆上游模型的上下文窗口，
 *    导致上游返回 400 context_length_exceeded，表现是「机器人突然不回了 / 回个空」。
 *  - 微信侧更严重：history 甚至没有任何上限裁剪（内存泄漏 + 上下文无限膨胀）。
 *
 * 本引擎做法（省 token，不调模型做摘要）：
 *  - 按估算 token 预算裁剪：超出预算时，把最旧的一半消息「本地结构化压缩」成一段摘要，
 *    放到历史最前面（以 system 角色注入），其余保留最近部分。
 *  - 摘要只做本地文本拼接（不额外调用大模型），零额外成本。
 *  - 压缩后的摘要可持久化（由调用方决定是否写 memory_summaries 表），保证跨重启不丢关键信息。
 *
 * token 估算策略（保守，宁可多估）：
 *  - 中文/全角字符：约 1 字符 = 1 token
 *  - 英文/数字/半角：约 4 字符 = 1 token
 *  - 这样对中文场景略高估，触发压缩更早，更安全。
 */
object ContextCompressor {

    /** 默认 token 预算（历史部分，不含 system prompt）。6000 对绝大多数模型安全，可按模型上限调 */
    const val DEFAULT_TOKEN_BUDGET = 6000

    /** 单条消息压缩摘要最多保留的字符数（防止摘要本身太长） */
    private const val SUMMARY_ITEM_MAX_CHARS = 120

    /** 压缩后保留的最近消息条数（Pair 数量，即一问一答视为 2） */
    private const val KEEP_RECENT = 6

    /**
     * 估算一段文本的 token 数（保守估算）。
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (ch.code > 0x2E80) cjk++ else other++
        }
        // 中文 1 字≈1 token；其余 ≈ 4 字符 1 token
        return cjk + (other + 3) / 4
    }

    /** 估算一组 (role, content) 历史的 token 总数 */
    fun estimateHistoryTokens(hist: List<Pair<String, String>>): Int {
        var sum = 0
        for ((role, content) in hist) {
            sum += estimateTokens(content) + 4 // role 与分隔的固定开销
        }
        return sum
    }

    /**
     * 判断是否需要压缩。
     */
    fun needsCompress(hist: List<Pair<String, String>>, budget: Int = DEFAULT_TOKEN_BUDGET): Boolean {
        return estimateHistoryTokens(hist) > budget
    }

    /**
     * 执行压缩：原地修改 hist。
     *
     * 逻辑：
     *  1. 若 token 未超预算 → 不做任何事，返回 null。
     *  2. 若超预算 → 保留最近 KEEP_RECENT 条，把更早的消息压成一段摘要文本，
     *     以 ("system", "【早前对话摘要】...") 形式插回 hist 开头。
     *  3. 返回压缩摘要文本（供调用方持久化到 memory_summaries），无压缩返回 null。
     *
     * 注意：本方法不调模型，纯本地拼接，零额外成本。
     */
    fun compress(hist: MutableList<Pair<String, String>>, budget: Int = DEFAULT_TOKEN_BUDGET): String? {
        if (!needsCompress(hist, budget) || hist.size <= KEEP_RECENT) return null

        val splitAt = hist.size - KEEP_RECENT
        val older = hist.subList(0, splitAt)
        if (older.isEmpty()) return null

        // 本地结构化拼接摘要：user 说过的要点 + assistant 答过的要点
        // ★ 防层层嵌套：旧摘要（system 角色、以【早前对话摘要】开头）直接原样继承，不再被重新压缩
        val sb = StringBuilder()
        for ((role, content) in older) {
            val flat = content.replace(Regex("\\s+"), " ").trim()
            if (flat.isEmpty()) continue
            val short = if (flat.length > SUMMARY_ITEM_MAX_CHARS) flat.take(SUMMARY_ITEM_MAX_CHARS) + "…" else flat
            when (role) {
                "user" -> sb.append("· 用户说：").append(short).append("\n")
                "assistant" -> sb.append("· 你回答：").append(short).append("\n")
                "system" -> {
                    // 旧摘要原样继承（去掉摘要头，避免嵌套），只保留正文要点
                    if (flat.contains("早前对话摘要")) {
                        val body = flat.substringAfter("】", flat)
                        sb.append(body.trim()).append("\n")
                    } else {
                        sb.append("· ").append(short).append("\n")
                    }
                }
                else -> sb.append("· ").append(short).append("\n")
            }
        }
        if (sb.isEmpty()) return null

        val summaryText = sb.toString().trim()

        // 重建 hist：摘要(system) + 最近 KEEP_RECENT 条
        val recent = ArrayList(hist.subList(splitAt, hist.size))
        hist.clear()
        hist.add("system" to "【早前对话摘要（为了节省上下文，早期内容已折叠为要点，共 ${older.size} 条）】\n$summaryText")
        hist.addAll(recent)

        return summaryText
    }

    /**
     * 便捷：结合条数上限 + token 预算一起裁剪。
     *  - 先按 token 预算压缩（生成摘要）
     *  - 再按条数上限硬裁（防止极端情况）
     *
     * @return 压缩产生的摘要文本（可能为 null）
     */
    fun trimAndCompress(
        hist: MutableList<Pair<String, String>>,
        maxPairs: Int,
        budget: Int = DEFAULT_TOKEN_BUDGET
    ): String? {
        val summary = compress(hist, budget)
        // 条数硬上限（保留摘要 + 最近 maxPairs 条）
        if (hist.size > maxPairs + 1) {
            val keepFrom = hist.size - maxPairs
            val sliced = ArrayList(hist.subList(keepFrom, hist.size))
            // 保留开头可能是摘要
            val head = hist.firstOrNull()
            hist.clear()
            if (head != null && head.first == "system") hist.add(head)
            hist.addAll(sliced)
        }
        return summary
    }
}
