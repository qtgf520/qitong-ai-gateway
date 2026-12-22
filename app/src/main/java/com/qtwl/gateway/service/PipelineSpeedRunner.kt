package com.qtwl.gateway.service

import com.qtwl.gateway.data.db.AppDatabase
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.utils.ModelSpeedTester
import com.qtwl.gateway.utils.PipelineStatusMark
import com.qtwl.gateway.ui.viewmodel.PipelineTestItem
import com.qtwl.gateway.ui.viewmodel._pipelineStatus
import com.qtwl.gateway.ui.viewmodel._pipelineProgress
import com.qtwl.gateway.ui.viewmodel._pipelineRunning
import com.qtwl.gateway.ui.viewmodel._pipelineCountdown
import com.qtwl.gateway.ui.viewmodel._pipelineRoundTotal
import com.qtwl.gateway.ui.viewmodel._pipelineRoundDone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 后台流水线测速引擎
 *
 * ── v3.18.48 状态机重写（修「启动/停止有bug」）────────────────────────
 * 旧实现有三个真问题：
 *
 *  ① **状态含义混乱**：`_pipelineRunning` 既表示「引擎活着」又表示「正在测某个模型」。
 *     一轮测完进入倒计时期间它被置 false，于是首页按钮从「停止」跳回「启动」；
 *     用户再点「启动」→ startPipelineTest 的幂等守卫看到内部 running=true 直接 return，
 *     **什么都不会发生**，表现就是「点了启动没反应」。
 *  ② **倒计时期间 UI 状态与实际不符**：用户以为已停止，其实引擎还在跑。
 *  ③ **排序把未测模型排到第一**：一轮结束后用 `sortedBy { latencyMs }`，
 *     而未测项的 latencyMs 默认 0 → 未测模型抢占第 1 名写进 pipelineSortedModelKeys，
 *     调度一调就失败。UI 又是另一套 `compareBy { !isDone }`，两处口径不一致。
 *
 * 修法：
 *  · `_pipelineRunning` 只表示「引擎存活（含倒计时等待）」，启动后一直 true，直到 stop。
 *  · 新增 `_pipelineRoundTotal / _pipelineRoundDone` 表示本轮进度，供 UI 显示 `3/12`。
 *  · 排序统一走 `PipelineStatusMark.rankBucket()`：实测成功 → 新增未测 → 失败 → 待测。
 *  · 每测完一个模型就增量发布调度顺序（不等到整轮结束），保证随时可用。
 */
object PipelineSpeedRunner {
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    @Volatile private var running = false

    private val speedTester = ModelSpeedTester()

    /**
     * 排行榜唯一口径（引擎侧）
     *
     * ★ v3.18.50：桶内排序键换成 score。
     *   score = TTFT + 生成1000tok耗时×0.008 + 抖动×0.5（见 SpeedMetrics.computeScore）
     *   这个数才真正代表「用户体感快慢」：首字快、吐字快、不抖。
     *   旧的 latencyMs 只是总耗时，一个首字 3 秒但总耗时 4 秒的模型，
     *   会排在一个首字 200ms 但总耗时 5 秒的模型前面 —— 明显不合理。
     *
     *   score 为 0（未测）时退化为 latencyMs，再退化到 Long.MAX，保证未测项永远排最后。
     */
    private val rankComparator = Comparator<PipelineTestItem> { a, b ->
        val ba = PipelineStatusMark.rankBucket(a.status)
        val bb = PipelineStatusMark.rankBucket(b.status)
        if (ba != bb) ba - bb else {
            val sa = if (a.score > 0.0) a.score else if (a.latencyMs > 0L) a.latencyMs.toDouble() else Double.MAX_VALUE
            val sb = if (b.score > 0.0) b.score else if (b.latencyMs > 0L) b.latencyMs.toDouble() else Double.MAX_VALUE
            sa.compareTo(sb)
        }
    }

    /** 测完一个就发布一次：调度顺序 + 缓存。绝不等到整轮结束。 */
    private fun publishRanking(items: List<PipelineTestItem>) {
        // ★ v3.18.50：统一走 publishRankingToScheduler（全项目唯一排序+写入点），
        //   不再自己排序、不再自己写 GatewayScheduler —— 消除与 ViewModel 的竞态双写。
        com.qtwl.gateway.ui.viewmodel.publishRankingToScheduler(items)
    }

    @Synchronized
    fun start(database: AppDatabase) {
        if (running) return
        running = true
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        job = s.launch {
            _pipelineRunning.value = true
            com.qtwl.gateway.ui.viewmodel._qtaiSjStatus.value =
                com.qtwl.gateway.ui.viewmodel._qtaiSjStatus.value.copy(isTesting = true)
            try {
                var firstRound = true
                while (isActive && running) {
                    // ── 取启用模型列表 ──
                    val enabledList = withContext(Dispatchers.IO) {
                        database.aiModelDao().getEnabledModelsList().filter { it.isEnabled }
                    }
                    if (enabledList.isEmpty()) {
                        running = false
                        break
                    }
                    // ── 合并旧结果：已测的保留（含耗时），新加入的标 NEW（乐观在线）──
                    val oldMap = _pipelineStatus.value.associateBy { it.selectionKey }
                    _pipelineStatus.value = enabledList.map { model ->
                        oldMap[model.routeKey]?.copy(
                            modelName = model.customAlias.ifBlank { model.displayName },
                            providerId = model.providerId,
                        ) ?: PipelineTestItem(
                            modelId = model.modelId,
                            modelName = model.customAlias.ifBlank { model.displayName },
                            providerId = model.providerId,
                            // ★ 用户要求：新增模型默认直接显示为在线（乐观），真正测过才改状态
                            status = PipelineStatusMark.NEW + "在线",
                            latencyMs = 0L,
                        )
                    }
                    _pipelineRoundTotal.value = enabledList.size
                    _pipelineRoundDone.value = 0
                    // 本轮先发布一次（保证刚加的模型立刻能参与调度）
                    publishRanking(_pipelineStatus.value)

                    // ── 本轮顺序 ──
                    // ★ v3.18.50 修正：旧逻辑 `sortedBy { if (lat<=0) Long.MAX else lat }`
                    //   是把「已测快的」排前面、未测的排最后 —— 结果第二轮开始永远在重复测
                    //   已经测过的模型，新加的模型（lat=0）被扔到队尾，可能整轮都轮不上。
                    //   用户加完模型看不到它的数据，体感就是「测速没反应」。
                    //
                    //   正确语义：**未测的优先补测**（它们没有数据，最该先拿到基线），
                    //   已测的按 score 从慢到快排（先复测最差的，帮它自证或降级）。
                    val sortedList = if (firstRound) enabledList
                    else {
                        val itemMap = _pipelineStatus.value.associateBy { it.selectionKey }
                        enabledList.sortedWith(Comparator { m1, m2 ->
                            val i1 = itemMap[m1.routeKey]
                            val i2 = itemMap[m2.routeKey]
                            val untested1 = i1 == null || i1.ttftMs <= 0L
                            val untested2 = i2 == null || i2.ttftMs <= 0L
                            if (untested1 != untested2) {
                                // 未测的排前面
                                if (untested1) -1 else 1
                            } else {
                                // 都未测：按插入顺序（保持稳定）
                                // 都已测：score 大的（更慢）先复测
                                val s1 = i1?.score ?: 0.0
                                val s2 = i2?.score ?: 0.0
                                s2.compareTo(s1)
                            }
                        })
                    }

                    var roundDone = 0
                    for (model in sortedList) {
                        if (!isActive || !running) break
                        val realIdx = _pipelineStatus.value.indexOfFirst { it.selectionKey == model.routeKey }
                        if (realIdx < 0) continue

                        // 标记当前测速项
                        val cur = _pipelineStatus.value.toMutableList()
                        cur[realIdx] = cur[realIdx].copy(
                            status = PipelineStatusMark.TEST + "测速中...",
                            isCurrent = true
                        )
                        for (i in cur.indices) {
                            if (i != realIdx) cur[i] = cur[i].copy(isCurrent = false)
                        }
                        _pipelineStatus.value = cur
                        val total = cur.size.coerceAtLeast(1)
                        _pipelineProgress.value = roundDone.toFloat() / total.toFloat()

                        val provider = withContext(Dispatchers.IO) {
                            database.providerDao().getProviderById(model.providerId)
                        }
                        if (provider == null || !provider.isEnabled) {
                            val sk = _pipelineStatus.value.toMutableList()
                            val idx2 = sk.indexOfFirst { it.selectionKey == model.routeKey }
                            if (idx2 >= 0) {
                                sk[idx2] = sk[idx2].copy(
                                    status = PipelineStatusMark.FAIL + "服务商不可用",
                                    latencyMs = 0L,
                                    isCurrent = false
                                )
                                _pipelineStatus.value = sk
                                publishRanking(sk)
                            }
                            roundDone++
                            _pipelineRoundDone.value = roundDone
                            continue
                        }

                        // ── 三指标测速（串行，避免把上游打爆）──
                        // ★ v3.18.50：走新版多轮采样测速器（warmup + 3 轮 + 真实 token + 抖动）
                        var success = false
                        var latency = 0L
                        var ttft = 0L
                        var tps = 0.0
                        var jitter = 0L
                        var samples = 0
                        var score = 0.0
                        var errorMsg = ""
                        var tokenSource = ""
                        try {
                            withContext(Dispatchers.IO) {
                                val resolvedUrl = provider.resolvedBaseUrl.trimEnd('/')
                                val metrics = speedTester.measure(
                                    modelId = model.modelId,
                                    baseUrl = resolvedUrl,
                                    apiKey = provider.apiKey,
                                    chatPath = provider.chatPath,
                                    // ★ v3.18.51：必须传模型自己的代理策略，
                                    //   否则需要代理才能访问的上游测速全超时（满屏失败）
                                    useProxy = model.useProxy,
                                )
                                ttft = metrics.ttftMs
                                latency = metrics.totalMs
                                tps = metrics.tps
                                jitter = metrics.jitterMs
                                samples = metrics.samples
                                score = metrics.score
                                tokenSource = metrics.tokenSource
                                if (metrics.isSuccess) success = true
                                else errorMsg = metrics.errorMessage.ifBlank { "测速失败" }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            errorMsg = e.message?.take(60) ?: "超时"
                        }

                        // ── 写测速历史（趋势图用）──
                        if (success && latency > 0L) {
                            runCatching {
                                val history = com.qtwl.gateway.data.model.SpeedHistory(
                                    modelKey = model.routeKey,
                                    modelName = model.customAlias.ifBlank { model.displayName },
                                    providerId = model.providerId,
                                    ttftMs = ttft,
                                    tps = tps,
                                    totalMs = latency,
                                    success = true,
                                    measuredAt = System.currentTimeMillis()
                                )
                                withContext(Dispatchers.IO) {
                                    database.speedHistoryDao().insert(history)
                                    val weekAgo = System.currentTimeMillis() - 7 * 24 * 60 * 60 * 1000L
                                    database.speedHistoryDao().deleteOlderThan(weekAgo)
                                }
                            }
                        }

                        // ── 回写结果 ──
                        // ★ v3.18.50：指标写结构化字段；status 只保留人可读的纯文本，
                        //   UI 不再用正则从字符串里刨数字（那种做法一改格式就白屏）。
                        val rl = _pipelineStatus.value.toMutableList()
                        val idx3 = rl.indexOfFirst { it.selectionKey == model.routeKey }
                        if (idx3 >= 0) {
                            rl[idx3] = if (success) {
                                rl[idx3].copy(
                                    status = PipelineStatusMark.OK +
                                        "TTFT=${ttft}ms · ${"%.1f".format(tps)} tok/s · ${latency}ms",
                                    latencyMs = latency,
                                    ttftMs = ttft,
                                    tps = tps,
                                    jitterMs = jitter,
                                    samples = samples,
                                    score = score,
                                    measuredAt = System.currentTimeMillis(),
                                    errorMessage = "",
                                    isCurrent = false
                                )
                            } else {
                                rl[idx3].copy(
                                    status = PipelineStatusMark.FAIL + errorMsg.ifBlank { "测速失败" },
                                    latencyMs = 0L,
                                    ttftMs = 0L,
                                    tps = 0.0,
                                    jitterMs = 0L,
                                    samples = 0,
                                    score = 0.0,
                                    measuredAt = System.currentTimeMillis(),
                                    errorMessage = errorMsg,
                                    isCurrent = false
                                )
                            }
                            _pipelineStatus.value = rl
                            // ★ 每测完一个立即刷新调度顺序（用户要求：完成一个即可用）
                            publishRanking(rl)
                        }
                        roundDone++
                        _pipelineRoundDone.value = roundDone
                        _pipelineProgress.value = roundDone.toFloat() / total.toFloat()
                    }

                    // ── 一轮结束：整理为排行榜顺序 ──
                    // ★ v3.18.50：排序口径统一由 publishRankingToScheduler 决定（按 score），
                    //   这里不再自己 sortedWith(rankComparator)，避免「引擎一套、UI 一套」。
                    //   publishRanking 内部会写缓存，而缓存读回来的就是排序后的顺序，
                    //   所以这里直接用同一个比较器保持一致即可。
                    val sorted = _pipelineStatus.value.sortedWith(rankComparator)
                    _pipelineStatus.value = sorted
                    publishRanking(sorted)
                    _pipelineProgress.value = 1f
                    firstRound = false

                    // ── 倒计时（此期间 _pipelineRunning 保持 true，引擎仍然存活）──
                    val intervalMinutes = GatewayForegroundService.getPipelineInterval()
                    val totalSeconds = (intervalMinutes * 60).coerceAtLeast(10)
                    _pipelineCountdown.value = totalSeconds
                    while (_pipelineCountdown.value > 0 && isActive && running) {
                        delay(1000)
                        _pipelineCountdown.value = _pipelineCountdown.value - 1
                    }
                    _pipelineCountdown.value = 0
                    _pipelineProgress.value = 0f
                }
            } catch (cancelled: CancellationException) {
                // 用户主动停止：静默退出
                throw cancelled
            } catch (e: Exception) {
                GatewayForegroundService.addDebugLog("测速引擎异常: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            } finally {
                running = false
                _pipelineRunning.value = false
                _pipelineCountdown.value = 0
                _pipelineProgress.value = 0f
                _pipelineRoundDone.value = 0
                _pipelineRoundTotal.value = 0
                com.qtwl.gateway.ui.viewmodel._qtaiSjStatus.value =
                    com.qtwl.gateway.ui.viewmodel._qtaiSjStatus.value.copy(isTesting = false)
            }
        }
    }

    /** 停止（用户手动停 / 服务销毁） */
    @Synchronized
    fun stop() {
        running = false
        _pipelineRunning.value = false
        _pipelineCountdown.value = 0
        _pipelineProgress.value = 0f
        _pipelineRoundDone.value = 0
        _pipelineRoundTotal.value = 0
        // 清掉「测速中」标记，避免页面上残留一个转圈的项
        runCatching {
            _pipelineStatus.value = _pipelineStatus.value.map { it.copy(isCurrent = false) }
        }
        job?.cancel()
        job = null
        scope?.cancel()
        scope = null
    }

    fun isRunning(): Boolean = running
}
