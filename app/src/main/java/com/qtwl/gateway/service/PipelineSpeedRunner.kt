package com.qtwl.gateway.service

import com.qtwl.gateway.data.db.AppDatabase
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.gateway.GatewayScheduler
import com.qtwl.gateway.utils.ModelSpeedTester
import com.qtwl.gateway.utils.PipelineStatusMark
import com.qtwl.gateway.ui.viewmodel.PipelineTestItem
import com.qtwl.gateway.ui.viewmodel._pipelineStatus
import com.qtwl.gateway.ui.viewmodel._pipelineProgress
import com.qtwl.gateway.ui.viewmodel._pipelineRunning
import com.qtwl.gateway.ui.viewmodel._pipelineCountdown
import com.qtwl.gateway.ui.viewmodel._pipelineRoundTotal
import com.qtwl.gateway.ui.viewmodel._pipelineRoundDone
import com.qtwl.gateway.ui.viewmodel.savePipelineCache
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

    /** 排行榜唯一口径（引擎侧）：实测成功 → 新增未测 → 失败 → 待测，同桶按耗时 */
    private val rankComparator = Comparator<PipelineTestItem> { a, b ->
        val ba = PipelineStatusMark.rankBucket(a.status)
        val bb = PipelineStatusMark.rankBucket(b.status)
        if (ba != bb) ba - bb else {
            val la = if (a.latencyMs <= 0L) Long.MAX_VALUE else a.latencyMs
            val lb = if (b.latencyMs <= 0L) Long.MAX_VALUE else b.latencyMs
            la.compareTo(lb)
        }
    }

    /** 测完一个就发布一次：调度顺序 + 缓存。绝不等到整轮结束。 */
    private fun publishRanking(items: List<PipelineTestItem>) {
        val ranked = items
            .filter { PipelineStatusMark.isUsable(it.status) }
            .sortedWith(rankComparator)
            .map { it.selectionKey }
        // 全部失败时也要给出顺序（否则调度无候选）—— 用完整列表兜底
        GatewayScheduler.pipelineSortedModelKeys =
            ranked.ifEmpty { items.map { it.selectionKey } }
        savePipelineCache(items)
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

                    // ── 本轮顺序：第一轮按插入顺序全测；之后优先补测没有耗时的 ──
                    val sortedList = if (firstRound) enabledList
                    else {
                        val speedMap = _pipelineStatus.value.associate { it.selectionKey to it.latencyMs }
                        enabledList.sortedBy { m ->
                            val lat = speedMap[m.routeKey] ?: 0L
                            if (lat <= 0L) Long.MAX_VALUE else lat
                        }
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
                        var success = false
                        var latency = 0L
                        var ttft = 0L
                        var tps = 0.0
                        var errorMsg = ""
                        try {
                            withContext(Dispatchers.IO) {
                                val resolvedUrl = provider.resolvedBaseUrl.trimEnd('/')
                                val metrics = speedTester.measure(
                                    model.modelId, resolvedUrl, provider.apiKey, provider.chatPath
                                )
                                ttft = metrics.ttftMs
                                latency = metrics.totalMs
                                tps = metrics.tps
                                if (metrics.ttftMs >= 0) success = true else errorMsg = "测速失败"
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

                        // ── 回写结果（成功带 TTFT/TPS/总耗时，UI 直接正则解析）──
                        val rl = _pipelineStatus.value.toMutableList()
                        val idx3 = rl.indexOfFirst { it.selectionKey == model.routeKey }
                        if (idx3 >= 0) {
                            rl[idx3] = if (success) {
                                rl[idx3].copy(
                                    status = PipelineStatusMark.OK +
                                        "TTFT=${ttft}ms TPS=${"%.1f".format(tps)} ${latency}ms",
                                    latencyMs = latency,
                                    isCurrent = false
                                )
                            } else {
                                rl[idx3].copy(
                                    status = PipelineStatusMark.FAIL + errorMsg.ifBlank { "测速失败" },
                                    latencyMs = 0L,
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
