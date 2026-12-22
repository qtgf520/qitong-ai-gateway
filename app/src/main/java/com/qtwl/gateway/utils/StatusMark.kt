package com.qtwl.gateway.utils

/**
 * 流水线测速状态标记（纯文本，不含 emoji）
 *
 * 设计目的：
 * 1. 彻底移除 emoji，同时保留可机读的状态语义
 * 2. UI 层用 [strip] 剥离标记后，配合矢量图标渲染
 * 3. 逻辑层用 [isDone] / [isOk] / [isFail] 判断，避免脆弱的 emoji 字符串比较
 *
 * 用法：
 *   赋值：status = PipelineStatusMark.OK + "TTFT=120ms TPS=45 900ms"
 *   判断：PipelineStatusMark.isOk(item.status)
 *   显示：Text(PipelineStatusMark.strip(item.status))
 */
object PipelineStatusMark {

    /** 测速成功 */
    const val OK = "[OK]"
    /** 测速失败 */
    const val FAIL = "[FAIL]"

    /**
     * 新增未测（v3.18.48）
     *
     * 用户明确要求：模型只要添加了就立刻出现在首页排行，默认直接算「在线」，
     * 只有真正跑过测速才改成实测状态。所以它不是 WAIT（等待中/灰标），
     * 而是「乐观在线」—— 绿标但标注未测，参与调度且排在实测成功之后。
     */
    const val NEW = "[NEW]"


    /** 等待测速 */
    const val WAIT = "[WAIT]"

    /** 正在测速 */
    const val TEST = "[TEST]"

    /** 是否已有结果（成功或失败） */
    fun isDone(status: String): Boolean = status.startsWith(OK) || status.startsWith(FAIL)

    fun isOk(status: String): Boolean = status.startsWith(OK)

    fun isFail(status: String): Boolean = status.startsWith(FAIL)

    fun isWait(status: String): Boolean = status.startsWith(WAIT)
    fun isTesting(status: String): Boolean = status.startsWith(TEST)

    /** 新增未测（乐观在线） */
    fun isNew(status: String): Boolean = status.startsWith(NEW)

    /** 是否可参与调度：实测成功 + 新增未测（用户要求新增模型默认在线） */
    fun isUsable(status: String): Boolean = isOk(status) || isNew(status)


    /** 剥离标记，返回可展示的纯文本 */
    fun strip(status: String): String = when {
        status.startsWith(OK) -> status.removePrefix(OK).trim()
        status.startsWith(NEW) -> status.removePrefix(NEW).trim()
        status.startsWith(FAIL) -> status.removePrefix(FAIL).trim()
        status.startsWith(WAIT) -> status.removePrefix(WAIT).trim()
        status.startsWith(TEST) -> status.removePrefix(TEST).trim()
        else -> status
    }

    /**
     * 排行榜统一分桶（v3.18.48 新增）
     *
     * 背景：以前两处排序各写各的——
     *   · UI 用 `compareBy { !isDone }`（只看是否测过）
     *   · 引擎用 `sortedBy { latencyMs }`（只看延迟）
     * 而「未测速」项的 latencyMs 默认是 0，于是引擎排序会把**没测过的模型排到第 1 名**，
     * 直接写进 GatewayScheduler.pipelineSortedModelKeys 拿去调度 —— 一调就失败。
     * 这就是「排行榜有问题」的真因。
     *
     * 现在统一为四桶：0=测速成功 → 1=新增未测 → 2=测速失败 → 3=其它（等待/测试中）。
     * 同桶内再按 latencyMs 升序。
     *
     * ★ v3.18.50：桶内排序键从 latencyMs 换成 **score**（综合评分），
     *   因为 latencyMs 只是总耗时，看不出「首字快不快、稳不稳」。
     *   调度器要的是"用户体感最快"，score 才是那个数。
     */
    fun rankBucket(status: String): Int = when {
        isOk(status) -> 0
        isNew(status) -> 1
        isFail(status) -> 2
        else -> 3
    }

    /** 排行榜比较器（全项目唯一口径，禁止各处再自己写） */
    fun rankComparator(): Comparator<Pair<String, Long>> =
        compareBy<Pair<String, Long>> { rankBucket(it.first) }.thenBy { it.second }
}

/**
 * 一次性提示消息标记（snackbar / syncResult）
 * 纯文本前缀，便于 UI 判断成功/失败/警告配色，展示时剥离
 */
object MessageMark {
    const val OK = "成功: "
    const val FAIL = "失败: "
    const val WARN = "警告: "

    fun isOk(msg: String): Boolean = msg.startsWith(OK)

    fun isFail(msg: String): Boolean = msg.startsWith(FAIL)

    fun isWarn(msg: String): Boolean = msg.startsWith(WARN)

    /** 剥离标记 */
    fun strip(msg: String): String = when {
        msg.startsWith(OK) -> msg.removePrefix(OK)
        msg.startsWith(FAIL) -> msg.removePrefix(FAIL)
        msg.startsWith(WARN) -> msg.removePrefix(WARN)
        else -> msg
    }
}