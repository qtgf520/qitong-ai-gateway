package com.qitong.gateway.qq

import com.qitong.gateway.db.Database
import com.qitong.gateway.http.AgentLimits
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

/**
 * QQ 机器人统一管理器：多号长连接 + 插件指令引擎 + 独立用户隔离 + 全量日志。
 *
 * 设计对齐指令式便捷体验，但跑在 QQ 官方开放平台上：
 *  - 插件指令：触发器(exact/contains/regex) -> 回复 / HTTP / AI
 *  - 每用户独立：每人一把 Mutex，互不阻塞；独立冷却；独立人设与记忆
 *  - 大脑：loopback 本机 /v1/chat/completions，复用网关模型/故障转移/qtai-sj/用量
 */
object QqBotManager {

    private val clients = ConcurrentHashMap<Long, QqGatewayClient>()
    private val runtime = ConcurrentHashMap<Long, QqRuntimeState>()
    private val api = QqApiClient()
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        // ★ v1.166 提速：单轮 60s（原来 90s 读 + 120s 总）——QQ 机器人回复慢根因是等超时太久；
        //   模型长思考靠 activeCall.cancel() 即时打断，60s 足够覆盖绝大多数模型响应，超时快速失败触发故障转移
        .callTimeout(120, TimeUnit.SECONDS)
        .build()
    // ★ v1.116 当前活动模型调用（按用户），发「停止」立即 cancel() 打断，不再等跑完
    private val activeCalls = ConcurrentHashMap<String, okhttp3.Call>()
    // ★ v1.116 每用户当前任务 Job：新消息（非停止）立即取消旧任务 → 无缝接上下文继续干（不间断追问）
    private val userJobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    @Volatile private lateinit var db: Database
    @Volatile private var gatewayPort: Int = 18889

    // 简易上下文记忆：key -> 最近消息（每用户独立）
    private val history = ConcurrentHashMap<String, MutableList<Pair<String, String>>>()
    private const val HISTORY_MAX = 10
    // 每用户独立互斥：同一用户串行，不同用户并行，互不干扰
    private val userMutex = ConcurrentHashMap<String, Mutex>()
    // ★ v1.166 并发任务池：同用户多消息各自独立协程跑（多对话/多任务互不打断），只有「停止」取消全部
    private val taskPools = ConcurrentHashMap<String, MutableSet<kotlinx.coroutines.Job>>()
    // 每用户冷却时间戳
    private val lastReplyTs = ConcurrentHashMap<String, Long>()
    // ★ v1.181 每用户最近一次消息文本（同内容防刷屏用；不同内容不受 3s 冷却限制，保证连续对话自然）
    private val lastReplyText = ConcurrentHashMap<String, String>()
    // ★ v64 停止信号：用户发「停止/停一下/中断」→ 打断当前 Agent 思考/执行（大模型自由调度感知停止）
    private val stopSignals = ConcurrentHashMap<String, Boolean>()
    // ★ v1.218 群聊插话冷却：群 openid key -> 最近一次插话时间戳（防刷屏/防主动消息配额耗尽 40034105）
    private val groupJoinCooldown = ConcurrentHashMap<String, Long>()
    /** v51 分步绑定状态：openid -> (step, username)；step=1 等用户名，2 等密码 */
    private val pendingBind = ConcurrentHashMap<String, Pair<Int, String>>()

    // ============ 文字游戏状态（每用户独立） ============
    private val gameState = ConcurrentHashMap<String, MutableMap<String, Any>>()

    // ============ 提醒（每用户独立，内存定时） ============
    data class ReminderItem(
        val userOpenid: String,
        val groupOpenid: String,
        val content: String,
        val delayMs: Long,
        val bot: QqBot,
        val createdAt: Long = System.currentTimeMillis()
    ) {
        fun dueAt(): Long = createdAt + delayMs
        fun remainText(): String {
            val remain = (dueAt() - System.currentTimeMillis()).coerceAtLeast(0)
            return if (remain >= 3600_000L) "${remain / 3600_000L}小时${(remain % 3600_000L) / 60_000L}分"
            else "${remain / 60_000L}分${(remain % 60_000L) / 1000}秒"
        }
    }
    private val reminders = java.util.concurrent.CopyOnWriteArrayList<ReminderItem>()
    @Volatile private var reminderSchedulerStarted = false
    private fun ensureReminderScheduler() {
        if (reminderSchedulerStarted) return
        synchronized(this) {
            if (reminderSchedulerStarted) return
            reminderSchedulerStarted = true
            CoroutineScope(Dispatchers.IO).launch {
                while (true) {
                    kotlinx.coroutines.delay(5000)
                    val now = System.currentTimeMillis()
                    val due = reminders.filter { it.dueAt() <= now }
                    due.forEach { r ->
                        try {
                            val at = api.getAccessToken(r.bot)
                            if (!at.isNullOrBlank()) {
                                val target = if (r.groupOpenid.isNotBlank()) {
                                    api.sendGroupMessage(r.bot, at, r.groupOpenid, "⏰ 提醒 @${r.userOpenid.take(6)}：${r.content}", null)
                                } else false
                                db.addQqLog(r.bot.appid, r.groupOpenid, r.userOpenid, "remind", "提醒触发: ${r.content}", 0)
                            }
                        } catch (_: Exception) {}
                        reminders.remove(r)
                    }
                }
            }
        }
    }

    /** 游戏指令：开始猜数字 / 猜数字 50 / 开始成语接龙 / 成语 xxx / 骰子 / 抽卡 */
    private fun matchGame(text: String): String? {
        val t = text.trim()
        if (t.contains("猜数字", true) || t.startsWith("猜", true) && t.length <= 4) return "guess"
        if (t.contains("成语接龙", true) || t.startsWith("接龙", true)) return "idiom"
        if (t.contains("骰子", true) || t.contains("掷骰子", true)) return "dice"
        if (t.contains("抽卡", true) || t.contains("抽奖", true)) return "gacha"
        return null
    }

    private fun handleGame(userOpenid: String, text: String): String? {
        val t = text.trim()
        when (matchGame(text)) {
            "guess" -> {
                val st = gameState.getOrPut(userOpenid) { mutableMapOf() }
                val cur = st["guess"]
                if (t.contains("开始", true) || t.contains("重新", true) || cur == null) {
                    val num = (1..100).random()
                    st["guess"] = num
                    st["guessTries"] = 0
                    return "🎮 猜数字开始！已想好 1.104 的数，回复「猜 50」试猜～"
                }
                if (t.startsWith("猜", true)) {
                    val n = t.substringAfter("猜").trim().toIntOrNull() ?: return "⚠️ 请输入数字，如「猜 50」"
                    val target = st["guess"] as Int
                    val tries = ((st["guessTries"] as Int?) ?: 0) + 1
                    st["guessTries"] = tries
                    return when {
                        n < target -> "📉 小了！猜大点（已试 $tries 次）"
                        n > target -> "📈 大了！猜小点（已试 $tries 次）"
                        else -> { st.remove("guess"); "🎉 恭喜猜中 $target！用了 $tries 次。回复「猜数字」再来一局～" }
                    }
                }
                return "🎮 当前在猜数字，回复「猜 数字」继续"
            }
            "dice" -> {
                val d1 = (1..6).random(); val d2 = (1..6).random()
                val total = d1 + d2
                return if (total == 7 || total == 11) "🎲 掷出 $d1 + $d2 = $total 🎉 大赢！" else "🎲 掷出 $d1 + $d2 = $total"
            }
            "gacha" -> {
                val r = (1..100).random()
                val card = when {
                    r <= 3 -> "🌟 SSR 传说卡！"
                    r <= 15 -> "✨ SR 稀有卡"
                    r <= 45 -> "💎 R 卡"
                    else -> "📦 N 卡"
                }
                return "🃏 抽卡结果（概率 $r/100）：$card"
            }
            "idiom" -> {
                val st = gameState.getOrPut(userOpenid) { mutableMapOf() }
                val cur = st["idiom"] as? String
                if (t.contains("开始", true) || cur == null) {
                    val pool = arrayOf("一心一意", "二龙戏珠", "三阳开泰", "四海为家", "五谷丰登", "六六大顺", "七步成诗", "八面玲珑", "九九归一", "十全十美")
                    val pick = pool.random()
                    st["idiom"] = pick
                    st["idiomCount"] = 0
                    return "🧩 成语接龙开始！我先出：「$pick」——请用「$pick」最后一个字（谐音也可）接一个成语"
                }
                if (t.startsWith("成语", true)) {
                    val word = t.substringAfter("成语").trim()
                    val lastChar = (cur as String).takeLast(1)
                    if (!word.contains(lastChar) && !word.contains(if (lastChar == "一") "一" else lastChar)) {
                        return "❌ 接龙失败：需包含「$lastChar」字（谐音也可）。当前：「$cur」"
                    }
                    val cnt = ((st["idiomCount"] as Int?) ?: 0) + 1
                    st["idiom"] = word
                    st["idiomCount"] = cnt
                    return "✅ 接得好！「$word」（已接 $cnt 个）。继续：用「${word.takeLast(1)}」接～"
                }
                return "🧩 当前接龙：「$cur」，回复「成语 xxx」来接"
            }
        }
        return null
    }

    fun statusOf(id: Long): QqRuntimeState = runtime.getOrPut(id) { QqRuntimeState() }
    fun allStatus(): Map<Long, QqRuntimeState> = runtime.toMap()

    /** ★ v1.166 主动活跃：向指定 QQ 群发一句自然问候（心跳引擎定时调用） */
    fun sendActiveGreetToGroup(groupOpenid: String, text: String): Boolean {
        if (groupOpenid.isBlank() || text.isBlank()) return false
        return try {
            val bots = db.getQqBots().filter { (it["enabled"] as? Boolean) == true }
            if (bots.isEmpty()) return false
            val bot = botFromRow(bots.first())
            val at = api.getAccessToken(bot)
            if (!at.isNullOrBlank()) {
                api.sendGroupMessage(bot, at, groupOpenid, text, null)
                db.addQqLog(bot.appid, groupOpenid, "", "active", "主动活跃: $text", 0)
                true
            } else false
        } catch (e: Exception) { System.err.println("[QQBot] 主动活跃异常: ${e.message}"); false }
    }

    /** ★ v1.218 主动发消息：向指定 QQ 用户（C2C 私聊）发送文本（send_message_to_user 沙盒工具用） */
    fun sendToUserC2C(userOpenid: String, text: String): Boolean {
        if (userOpenid.isBlank() || text.isBlank()) return false
        return try {
            val bots = db.getQqBots().filter { (it["enabled"] as? Boolean) == true }
            if (bots.isEmpty()) return false
            val bot = botFromRow(bots.first())
            val at = api.getAccessToken(bot)
            if (at.isNullOrBlank()) return false
            val ok = api.sendC2cMessage(bot, at, userOpenid, text, null)
            if (ok) db.addQqLog(bot.appid, "", userOpenid, "active", "主动私聊: $text", 0)
            ok
        } catch (e: Exception) { System.err.println("[QQBot] 主动私聊异常: ${e.message}"); false }
    }

    fun startAll(scope: CoroutineScope, database: Database, gatewayPort: Int) {
        this.db = database
        this.gatewayPort = gatewayPort
        // 启动提醒调度器（定时触发到点提醒）
        ensureReminderScheduler()
        // ★ v1.104 预置每日自动体检任务（幂等：不存在才创建；每天8点跑 sys_health 并推送 QQ群+微信）
        runCatching {
            val existing = database.getScheduledTasks(channel = "qq", status = "pending")
            if (existing.none { (it["content"] as? String)?.startsWith("cmd:sys_health") == true }) {
                database.addScheduledTask("qq", "system", "action", "cmd:sys_health", 0, cronExpr = "0 8 * * *")
                println("[QQBot] 已预置每日自动体检任务（每天8点 cmd:sys_health）")
            }
        }.onFailure { e -> System.err.println("[QQBot] 预置体检任务失败: ${e.message}") }
        // 记忆自动过期：每 6 小时清理一次 30 天前的 QQ 记忆
        scope.launch(Dispatchers.IO) {
            runCatching { db.cleanOldQqMemories(30) }
            while (true) {
                kotlinx.coroutines.delay(6 * 3600 * 1000L)
                runCatching { db.cleanOldQqMemories(30) }
            }
        }
        scope.launch(Dispatchers.IO) {
            val bots = database.getQqBots()
            bots.filter { (it["enabled"] as? Boolean) == true }.forEach { row ->
                startBot(botFromRow(row))
            }
            println("[QQBot] 已尝试启动 ${bots.count { (it["enabled"] as? Boolean) == true }} 个机器人")
        }
        // ★ v91 掉线自动重登监控：每 60 秒检查所有已启用机器人，掉线（ERROR/OFFLINE 且重试后仍离线）自动重启
        scope.launch(Dispatchers.IO) {
            while (true) {
                kotlinx.coroutines.delay(60 * 1000L)
                runCatching {
                    val bots = database.getQqBots().filter { (it["enabled"] as? Boolean) == true }
                    bots.forEach { row ->
                        val b = botFromRow(row)
                        val st = statusOf(b.id)
                        val s = st.status
                        val lastErr = st.lastError
                        // ERROR/OFFLINE 说明网关已掉线且重连机制没救回来 → 强制重启（重新拉连接+换token）
                        if (s == QqBotStatus.ERROR || s == QqBotStatus.OFFLINE) {
                            println("[QQBot] ${b.appid} 掉线自动重登（status=$s lastErr=$lastErr）")
                            startBot(b)
                        }
                        // ★ v1.180 在线静默守护：状态 ONLINE 但通道长时间收不到任何业务消息（Dispatch）→ 判定通道假死
                        //    QQ 官方 WS 在「状态机 ONLINE 但推送通道已坏」时不会主动报错（不触发 ERROR/OFFLINE），
                        //    表现为：微信能聊、QQ 收不到消息（用户消息进了 qq_logs 却无回复）。
                        //    根治：超过阈值分钟无 Dispatch 主动重启（阈值可配 qq_silent_guard_min，默认 30 分钟；0=关闭）
                        val client = clients[b.id]
                        if (s == QqBotStatus.ONLINE && client != null) {
                            val guardMin = database.getConfig("qq_silent_guard_min", "30").toIntOrNull() ?: 30
                            val lastAt = client.lastDispatchAtMs
                            if (guardMin > 0 && lastAt > 0) {
                                val silentMs = System.currentTimeMillis() - lastAt
                                if (silentMs > guardMin * 60 * 1000L) {
                                    println("[QQBot] ${b.appid} 在线静默 ${silentMs / 60000} 分钟无消息推送，判定通道假死，自动重启")
                                    db.addQqLog(b.appid, "", "", "bot_status", "在线静默 ${silentMs / 60000} 分钟无消息推送，自动重启", 0)
                                    startBot(b)
                                }
                            }
                        }
                    }
                }.onFailure { e -> System.err.println("[QQBot] 掉线重登检查异常: ${e.message}") }
            }
        }
        // ★ v47 自主心跳（对齐 Kai Heartbeat）：每 N 分钟自检，发现问题推送到指定目标（★ v1.166 不再全群广播，只发管理员配置的群/微信联系人）
        runCatching {
            com.qitong.gateway.sandbox.HeartbeatEngine.onIssue = { msg ->
                runCatching {
                    // 心跳推送目标（网关设置可配：heartbeat_target_qq=群openid 逗号分隔；heartbeat_target_wx=微信openid 逗号分隔）
                    // ★ v1.166 只发指定目标，不再全群/全联系人广播
                    val qqTargets = database.getConfig("heartbeat_target_qq", "").split(",")
                        .map { it.trim() }.filter { it.isNotBlank() }
                    val wxTargets = database.getConfig("heartbeat_target_wx", "").split(",")
                        .map { it.trim() }.filter { it.isNotBlank() }
                    // QQ 群推送：优先配置目标；没配→第一个群兜底
                    val bots = database.getQqBots().filter { (it["enabled"] as? Boolean) == true }
                    if (bots.isNotEmpty()) {
                        val b = botFromRow(bots.first())
                        val at = api.getAccessToken(b)
                        if (!at.isNullOrBlank()) {
                            val groups = database.getQqGroups()
                            val targets = if (qqTargets.isNotEmpty()) qqTargets
                            else groups.take(1).map { (it["groupOpenid"] as? String).orEmpty() }.filter { it.isNotBlank() }
                            targets.forEach { gid -> runCatching { api.sendGroupMessage(b, at, gid, msg, null) } }
                        }
                    }
                    // ★ v1.166 微信推送：只发配置目标 openid（不再 broadcastAll 全联系人）
                    com.qitong.gateway.weixin.WeixinBotManager.sendToTargets(wxTargets, msg)
                }
            }
            com.qitong.gateway.sandbox.HeartbeatEngine.start(database)
        }
        // ★ v98 待办提醒调度器：每 5 秒扫到期待办，主动推送 QQ 群 + 微信（用户设置了 remind_minutes 的待办到点提醒，对齐心跳双通道）
        scope.launch(Dispatchers.IO) {
            while (true) {
                kotlinx.coroutines.delay(5000)
                runCatching {
                    val due = database.getDueTodoReminders(System.currentTimeMillis())
                    if (due.isNotEmpty()) {
                        val sb = StringBuilder("⏰ 待办提醒：\n")
                        due.forEach { t ->
                            val content = (t["content"] as? String) ?: ""
                            val tid = (t["id"] as? Number)?.toLong() ?: 0L
                            if (content.isNotBlank()) sb.append("· #$tid $content\n")
                            database.markTodoReminded(tid)
                        }
                        val msg = sb.toString().trim()
                        if (msg.isNotBlank()) {
                            // QQ 群推送
                            val bots = database.getQqBots().filter { (it["enabled"] as? Boolean) == true }
                            if (bots.isNotEmpty()) {
                                val b = botFromRow(bots.first())
                                val at = api.getAccessToken(b)
                                if (!at.isNullOrBlank()) {
                                    val groups = database.getQqGroups()
                                    if (groups.isNotEmpty()) {
                                        val gid = (groups.first()["groupOpenid"] as? String).orEmpty()
                                        if (gid.isNotBlank()) api.sendGroupMessage(b, at, gid, msg, null)
                                    }
                                }
                            }
                            // 微信双通道推送
                            com.qitong.gateway.weixin.WeixinBotManager.broadcastAll(msg)
                        }
                    }
                }.onFailure { e -> System.err.println("[QQBot] 待办提醒检查异常: ${e.message}") }
            }
        }
    }

    private fun botFromRow(row: Map<String, Any?>): QqBot = QqBot(
        id = row["id"] as Long,
        appid = row["appid"] as String,
        token = row["token"] as? String ?: "",
        appSecret = row["appSecret"] as? String ?: "",
        useSandbox = (row["useSandbox"] as? Boolean) ?: false,
        name = row["name"] as? String ?: "",
        enabled = (row["enabled"] as? Boolean) ?: true,
        aiModel = row["aiModel"] as? String ?: "qtai-sj",
        systemPrompt = row["systemPrompt"] as? String ?: "",
        welcome = row["welcome"] as? String ?: "",
        // ★ v1.219 机器人自身 openid（READY 握手持久化；入站@精确匹配用）
        botOpenid = row["botOpenid"] as? String ?: ""
    )

    /** ★ v76 公开版 botFromRow（沙盒启停 QQ 机器人用） */
    fun botFromRowPublic(row: Map<String, Any?>): QqBot = botFromRow(row)

    fun startBot(bot: QqBot) {
        // ★ v91 修复：先尝试换 token，成功才停旧连接启新的；换 token 失败时保留旧连接（若还在线），避免手动重连把自己搞下线
        val state = statusOf(bot.id)
        val at = api.getAccessToken(bot)
        if (at.isNullOrBlank()) {
            // 换 token 失败：若旧 client 仍在线则保留，仅更新状态；否则置错误，等掉线监控/手动重试
            val old = clients[bot.id]
            val stillOnline = old != null && state.status == QqBotStatus.ONLINE
            state.lastError = "获取AccessToken失败（检查 AppID/AppSecret/沙箱开关）"
            if (!stillOnline) state.status = QqBotStatus.ERROR
            System.err.println("[QQBot] ${bot.appid} 获取AccessToken失败，保留旧连接=$stillOnline")
            try { if (!stillOnline) db.addQqLog(bot.appid, "", "", "bot_status", "❌ 登录失败：获取AccessToken失败（检查 AppID/AppSecret/沙箱开关）", 0) } catch (e: Exception) {}
            return
        }
        stopBot(bot.id)
        val client = QqGatewayClient(
            bot = bot,
            onGroupMessage = { msg -> scopeIo { handleGroup(bot, msg) } },
            onC2cMessage = { msg -> scopeIo { handleC2c(bot, msg) } },
            onStatusChange = { s, err ->
                state.status = s
                state.lastError = err
                if (s == QqBotStatus.ONLINE) state.readyAt = System.currentTimeMillis()
                // ★ v66 状态变化写日志（后台「运行日志」可见：连接中/上线/重连/失败/停止）
                try {
                    val msg = when (s) {
                        QqBotStatus.ONLINE -> "✅ 登录成功：机器人已上线${if (err.isNotBlank()) "（$err）" else ""}"
                        QqBotStatus.CONNECTING -> "🔄 正在连接 QQ 网关…"
                        QqBotStatus.OFFLINE -> "📡 已离线，${err}（动态退避重连中）"
                        QqBotStatus.ERROR -> "❌ 连接异常：$err"
                    }
                    db.addQqLog(bot.appid, "", "", "bot_status", msg, 0)
                } catch (e: Exception) { /* 日志失败不影响状态 */ }
            },
            // ★ 掉线自动重登：重连时用 AppID+AppSecret 重新换 AccessToken，防止 token 过期后永远连不上
            onTokenRefresh = { api.getAccessToken(bot) },
            // ★ v1.219 握手 READY 时持久化机器人自身 openid（重连不丢；入站@精确匹配用）
            onBotOpenid = { myOpenid ->
                if (myOpenid.isNotBlank() && myOpenid != bot.botOpenid) {
                    runCatching { db.updateQqBotOpenid(bot.id, myOpenid) }
                    runCatching { db.addQqLog(bot.appid, "", "", "bot_status", "✅ 已记录机器人 openid: $myOpenid", 0) }
                    System.out.println("[QQBot] ${bot.appid} 持久化 botOpenid=$myOpenid")
                }
            }
        )
        clients[bot.id] = client
        // 新版鉴权：先换 AccessToken（AppID+AppSecret），失败则直接报错不连接
        CoroutineScope(Dispatchers.IO).launch {
            client.start(at)
        }
    }

    fun stopBot(id: Long) {
        // ★ v66 彻底停止：先记状态为离线，再移除 client（其 stop() 会置 stopped + 关 ws + 清 timer）
        val row = db.getQqBotById(id)
        val appid = row?.get("appid") as? String ?: ""
        runCatching { clients.remove(id)?.stop() }
        val state = statusOf(id)
        state.status = QqBotStatus.OFFLINE
        state.lastError = "已停止"
        try {
            db.addQqLog(appid, "", "", "bot_status", "⏹ 机器人已停止", 0)
        } catch (e: Exception) {}
    }

    fun restartBot(id: Long) {
        val row = db.getQqBotById(id) ?: return
        startBot(botFromRow(row))
    }

    private fun scopeIo(block: () -> Unit) {
        CoroutineScope(Dispatchers.IO).launch { runCatching { block() } }
    }

    // ============ 消息处理（每用户独立互斥） ============

    private fun handleGroup(bot: QqBot, msg: QqGroupMessage) {
        val isNewGroup = db.getQqGroupConfig(msg.groupOpenid) == null
        // ★ v1.218 唤醒设置：忽略自己发送的消息（ignoreSelf）
        val ps0 = db.getPlatformSettings("qq")
        if ((ps0["ignoreSelf"] as? Boolean) == true && msg.memberOpenid.isNotBlank() && msg.memberOpenid == bot.appid) return
        db.touchQqGroup(msg.groupOpenid, bot.appid)
        // ★ 群隔离：用户按群登记（群内成员独立管理，私聊另算）
        db.touchQqUser(msg.memberOpenid, msg.groupOpenid, stripAt(msg.content).trim().take(20))
        runtime[bot.id]?.let { it.messagesHandled++; it.groupsSeen = (it.groupsSeen + 1).coerceAtLeast(1) }
        // 刷新 AccessToken（7200s 有效，这里简单每次调用前获取）
        val at = api.getAccessToken(bot) ?: run {
            System.err.println("[QQBot] ${bot.appid} 群消息处理：获取AccessToken失败")
            return
        }

        // ★ v1.218 唤醒前缀：消息以配置的前缀开头（如「小桐」）即使没@也视为唤醒 → 必回
        val wakePrefix = (db.getPlatformSettings("qq")["wakePrefix"] as? String)?.trim() ?: ""
        // ★ v1.219 昵称前缀唤醒：直接以机器人昵称（bot.name，如「綦小桐」）开头的消息也视为被叫；
        //   content 可能带 <@xxx> 前缀，先去 @ 标记再判断（兼容「@机器人 昵称 xxx」混合）
        val botName = bot.name.trim().ifBlank { "" }
        val contentNoAt = msg.content.replace(Regex("<@[0-9A-Fa-f]{32}>\\s*"), "").trim()
        val isWakePrefix = (wakePrefix.isNotEmpty() && stripAt(msg.content).trim().startsWith(wakePrefix)) ||
            (botName.isNotEmpty() && contentNoAt.startsWith(botName))

        // ★ v1.218 @回话开关（atReply）：@消息是否必回；关闭则@也走插话决策（默认开）
        val atReplyOn = (db.getPlatformSettings("qq")["atReply"] as? Boolean) ?: true

        // ★ v1.218 黑白名单过滤（命中黑名单直接忽略；白名单非空时仅白名单成员可触发）
        runCatching {
            val psBl = db.getPlatformSettings("qq")
            val bl = (psBl["blacklist"] as? String ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }
            val wl = (psBl["whitelist"] as? String ?: "").split(",").map { it.trim() }.filter { it.isNotBlank() }
            val txtChk = stripAt(msg.content).trim()
            if (bl.any { txtChk.contains(it, true) || msg.memberOpenid == it }) return
            if (wl.isNotEmpty() && wl.none { msg.memberOpenid == it || txtChk.contains(it, true) }) return
        }
        // ★ v1.218 插话冷却秒数（参数化，替代写死 20 秒）
        val joinCooldownMs = ((db.getPlatformSettings("qq")["joinCooldownSec"] as? Number)?.toLong() ?: 20L) * 1000L
        // ★ v1.218 群聊自由插话：非@消息（GROUP_MESSAGE_CREATE 全量模式）按决策参与讨论
        //   @消息（GROUP_AT_MESSAGE_CREATE）在 atReplyOn 时必回；atReply 关时同样走参与决策
        if (!msg.isAt || !atReplyOn) {
            val rawText = stripAt(msg.content).trim()
            if (rawText.isNotEmpty()) {
                // v1.259 修复入站重复：这里不再先记一条，统一由下方主路径只记一次
                // 唤醒前缀命中 → 直接参与（跳过冷却，因为这是"被叫"，不算主动插话）
                if (isWakePrefix) {
                    // 直接往下走（不设冷却，唤醒必回）
                } else {
                    // ★ v1.218 插话冷却防刷屏：同一群 20 秒内只插一句（QQ 主动消息有配额，频繁插话会触发 40034105 无权限）
                    val now0 = System.currentTimeMillis()
                    val lastJoinKey = "qq_group_join_${msg.groupOpenid}"
                    val lastJoinAt = groupJoinCooldown[lastJoinKey] ?: 0L
                    if (now0 - lastJoinAt < joinCooldownMs) {
                        runCatching { db.addPlatformMessage("qq", bot.id, msg.memberOpenid, msg.groupOpenid, "in", rawText, bot.aiModel) }
                        db.touchQqGroup(msg.groupOpenid, bot.appid)
                        return
                    }
                    // 决策：不参与则直接返回（不留会话历史、不打扰）
                    if (!shouldJoinGroupChat(rawText, msg.groupOpenid)) {
                        // v1.259 不参与也留档一次
                        runCatching { db.addPlatformMessage("qq", bot.id, msg.memberOpenid, msg.groupOpenid, "in", rawText, bot.aiModel) }
                        db.touchQqGroup(msg.groupOpenid, bot.appid)
                        return
                    }
                    groupJoinCooldown[lastJoinKey] = now0
                }
            }
        }

        // 新群首次触达：若开启欢迎且填了欢迎语，自动下发（仅@消息触发，避免全量模式刷欢迎）
        if (isNewGroup && msg.isAt) {
            val cfg = db.getQqGroupConfig(msg.groupOpenid)
            if (cfg != null && (cfg["welcomeEnabled"] as Boolean)) {
                val g = cfg["greeting"] as? String
                if (!g.isNullOrBlank()) api.sendGroupMessage(bot, at, msg.groupOpenid, g, null)
            }
        }

        // ★ v1.219 正文去唤醒标记：先剥 <@xxx>，再剥机器人昵称前缀（「綦小桐 你目前功能有啥」→「你目前功能有啥」）
        val text = stripAt(msg.content).trim()
            .let { if (botName.isNotEmpty() && it.startsWith(botName)) it.removePrefix(botName).trim() else it }
        // ★ v1.232 过滤无法解析的占位/纯表情消息（图片/表情解析失败占位），避免污染 AI 上下文与记忆
        if (text.isEmpty() || text == "暂不能查看该消息内容" || text == "[图片]" || text == "[表情]" || text == "[语音]" || text == "[视频]" || text == "[文件]") return

        // ★ v1.218 插件 on_message 钩子：命中插件回复/忽略规则则不再走 AI
        runCatching {
            val pHit = com.qitong.gateway.plugin.PluginManager.onMessage(text, "qq", msg.memberOpenid, msg.groupOpenid)
            if (pHit != null) {
                if (pHit == "\u0000IGNORE\u0000") {
                    db.touchQqGroup(msg.groupOpenid, bot.appid)
                    return
                }
                runCatching { db.addPlatformMessage("qq", bot.id, msg.memberOpenid, msg.groupOpenid, "out", pHit, bot.aiModel) }
                api.sendGroupMessage(bot, at, msg.groupOpenid, pHit, msg.msgId)
                db.addQqLog(bot.appid, msg.groupOpenid, msg.memberOpenid, "plugin", "插件回复: ${pHit.take(60)}", 0)
                return
            }
        }

        // ★ v1.218 消息记录中心：QQ 群消息入站留存（插话/必回都留）
        runCatching { db.addPlatformMessage("qq", bot.id, msg.memberOpenid, msg.groupOpenid, "in", text, bot.aiModel) }

        // ★ v1.168 会话历史 key 加 botId 维度（对齐微信 ${bot.id}:${from}）：同一用户被多 bot 服务时互不串台/互不抢锁
        val key = "${bot.id}:g:${msg.groupOpenid}:${msg.memberOpenid}"
        // ★ v1.178 统一消息管道：QQ 群消息进入事件（事件总线已挂载，订阅者可监听/统计/联动）
        runCatching {
            com.qitong.gateway.pipeline.GatewayEventBus.publish(
                com.qitong.gateway.pipeline.GatewayEventBus.Events.MESSAGE_RECEIVED,
                mapOf("ctx" to com.qitong.gateway.pipeline.MsgContext(
                    channel = "qq", userId = 0L, userOpenid = msg.memberOpenid,
                    groupOpenid = msg.groupOpenid, text = text.take(200), isAdmin = false,
                    convKey = key
                ))
            )
        }

        withUserLock(key) {
            // ★ v1.218 @ 消息才允许被动回复（msg_id）；非@全量消息走主动消息（QQ 对非@被动回复返回业务错误码会丢消息）
            dispatch(bot, key, msg.groupOpenid, msg.memberOpenid, text, msg.msgId, passiveAllowed = msg.isAt,
                send = { content ->
                    runCatching { db.addPlatformMessage("qq", bot.id, msg.memberOpenid, msg.groupOpenid, "out", content, bot.aiModel) }
                    // ★ v1.223 去掉自动@提问者（用户要求群回复不再点名）；内容原样发送
                    val finalContent = content
                    // ★ v1.218 只有 @ 消息允许带 msg_id 被动回复；非@走主动（被动回复会被 QQ 业务拒绝丢消息）
                    val sendMsgId = if (msg.isAt) msg.msgId else null
                    // ★ v1.219 兼容历史：若内容残留 <at 标记（如模型自吐），走卡片通道才有 @ 效果
                    if (finalContent.contains("<at id=")) {
                        val mdOk = api.sendGroupCardMessage(bot, at, msg.groupOpenid, finalContent, sendMsgId)
                        if (!mdOk) api.sendGroupMessage(bot, at, msg.groupOpenid, finalContent.replace(Regex("<at id=\"[^\"]*\"></at> ?"), ""), sendMsgId) else mdOk
                    } else {
                        api.sendGroupMessage(bot, at, msg.groupOpenid, finalContent, sendMsgId)
                    }
                })
        }
    }

    private fun handleC2c(bot: QqBot, msg: QqC2cMessage) {
        // ★ 群隔离：私聊用户 group 为空串独立登记
        db.touchQqUser(msg.userOpenid, "", msg.content.trim().take(20))
        runtime[bot.id]?.let { it.messagesHandled++ }
        val at = api.getAccessToken(bot) ?: run {
            System.err.println("[QQBot] ${bot.appid} 私聊消息处理：获取AccessToken失败")
            return
        }
        // ★ v1.218 消息记录中心：QQ 私聊入站留存
        runCatching { db.addPlatformMessage("qq", bot.id, msg.userOpenid, "", "in", msg.content.trim(), bot.aiModel) }
        // ★ v1.168 会话历史 key 加 botId 维度（对齐微信 ${bot.id}:${from}）：同一用户被多 bot 服务时互不串台/互不抢锁
        val key = "${bot.id}:c:${msg.userOpenid}"
        // ★ v1.178 统一消息管道：QQ 私聊消息进入事件（事件总线已挂载，订阅者可监听/统计/联动）
        runCatching {
            com.qitong.gateway.pipeline.GatewayEventBus.publish(
                com.qitong.gateway.pipeline.GatewayEventBus.Events.MESSAGE_RECEIVED,
                mapOf("ctx" to com.qitong.gateway.pipeline.MsgContext(
                    channel = "qq", userId = 0L, userOpenid = msg.userOpenid,
                    groupOpenid = "", text = msg.content.trim().take(200), isAdmin = false,
                    convKey = key
                ))
            )
        }
        withUserLock(key) {
            dispatch(bot, key, "", msg.userOpenid, msg.content.trim(), msg.msgId,
                send = { content ->
                    runCatching { db.addPlatformMessage("qq", bot.id, msg.userOpenid, "", "out", content, bot.aiModel) }
                    api.sendC2cMessage(bot, at, msg.userOpenid, content, msg.msgId)
                })
        }
    }

    fun submitTask(key: String, job: kotlinx.coroutines.Job) {
        val pool = taskPools.getOrPut(key) { java.util.Collections.synchronizedSet(HashSet()) }
        pool.add(job)
        job.invokeOnCompletion { pool.remove(job) }
    }

    fun cancelAllTasks(key: String) {
        taskPools[key]?.let { pool ->
            synchronized(pool) { pool.toList() }.forEach { runCatching { it.cancel() } }
            taskPools.remove(key)
        }
    }

    /** ★ v1.166 并发任务提交：同一用户多条消息各自独立跑，不做 Mutex 串行（多对话/多任务互不打断） */
    private fun withUserLock(key: String, block: suspend () -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val job = scope.launch {
            runCatching { block() }
        }
        submitTask(key, job)
        userJobs[key] = job  // 保留兼容（旧 stop 逻辑）
    }

    /** 统一分发：内置指令 > 网关技能 > 插件指令 > 大模型；全程记日志。
     *  ★ v1.218 passiveAllowed：仅 @ 消息(GROUP_AT_MESSAGE_CREATE) 允许用 msg_id 被动回复；
     *    QQ 官方对非@全量消息的被动回复返回业务错误码（HTTP 200 但实际失败）→ 非@直接走主动消息发
     */
    private suspend fun dispatch(
        bot: QqBot, key: String, groupOpenid: String, userOpenid: String,
        text: String, msgId: String, send: (String) -> Boolean, passiveAllowed: Boolean = true
    ) {
        val t0 = System.currentTimeMillis()
        val t = text.trim()
        // ★ v1.232 统一过滤无法解析的占位/纯表情消息（图片/表情解析失败占位），不污染 AI 上下文与记忆
        if (t == "暂不能查看该消息内容" || t == "[图片]" || t == "[表情]" || t == "[语音]" || t == "[视频]" || t == "[文件]") return
        // ★ v1.236 插件钩子（对齐 AstrBot：插件在所有 IM 渠道生效，不再只在 TG）
        runCatching { com.qitong.gateway.plugin.PluginManager.onMessage(t, "qq", userOpenid, groupOpenid) }.getOrNull()?.let { r ->
            if (r == "\u0000IGNORE\u0000") return
            send(r); return
        }
        // ★ v1.235 入站幂等：同一条 msgId 只处理一次（长轮询重连/并发投递会重复推同一条 → 重复回复根因）
        if (!com.qitong.gateway.http.InboundGuard.first("qq", msgId)) {
            System.err.println("[QQBot] 重复入站消息已忽略 msgId=$msgId")
            return
        }
        if (!com.qitong.gateway.http.InboundGuard.firstContent("qq", userOpenid, text)) {
            System.err.println("[QQBot] 5秒内重复内容已合并 user=$userOpenid text=${text.take(20)}")
            return
        }
        // ★ v1.185 进度模式口令：说「隐藏步骤/别发步骤/只回结果」→ 关闭过程推送；「显示步骤/打开步骤」→ 打开
        if (t.contains("隐藏步骤", true) || t.contains("别发步骤", true) || t.contains("不要发步骤", true) ||
            t.contains("只回结果", true) || t.contains("不需要过程", true) || t.contains("别把步骤", true) ||
            t.contains("隐藏过程", true) || t.contains("别发过程", true) || t.contains("静默模式", true) || t.contains("简洁模式", true)) {
            db.setUserConfig(db.getQqBoundUser(userOpenid)?.id ?: 0L, "progress_mode", "quiet")
            send("🫥 好的，已开启简洁模式：之后我干活的过程步骤不再推送，只把最终结果发给你。\n想恢复就发「显示步骤」。")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "progress", "开启简洁模式(quiet)", System.currentTimeMillis() - t0)
            return
        }
        if (t.contains("显示步骤", true) || t.contains("打开步骤", true) || t.contains("看步骤", true) ||
            t.contains("显示过程", true) || t.contains("打开过程", true) || t.contains("恢复步骤", true) || t.contains("完整模式", true)) {
            db.setUserConfig(db.getQqBoundUser(userOpenid)?.id ?: 0L, "progress_mode", "verbose")
            send("👁️ 好的，已恢复完整模式：之后干活我会实时推送每一步过程 💭→🔧→✅。\n想简洁就发「隐藏步骤」。")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "progress", "开启完整模式(verbose)", System.currentTimeMillis() - t0)
            return
        }
        // ★ v1.218 平台设置：AI 总开关（关=机器人不 AI 应答；仅 admin/绑定管理指令仍可用）
        runCatching {
            val ps = db.getPlatformSettings("qq")
            if ((ps["aiEnabled"] as? Boolean) != true) {
                val isMgmt = t.startsWith("绑定", true) || t.startsWith("停止", true) || t.startsWith("显示", true) ||
                    t.startsWith("隐藏", true) || t.equals("我的账号", true) || t.equals("退出账号", true) ||
                    t.startsWith("查状态", true) || t.startsWith("网关状态", true) || t.startsWith("查余额", true) || t.startsWith("我的余额", true)
                if (!isMgmt) { send("🤖 机器人已暂停 AI 应答（后台平台设置关闭了 AI 开关）"); db.addQqLog(bot.appid, groupOpenid, userOpenid, "gate", "AI开关关闭拦截", System.currentTimeMillis() - t0); return }
            }
        }
        // ★ v64 停止指令：用户发「停止/停一下/中断/不干了」→ 打断当前 Agent 思考/执行（由大模型自由调度感知）
        if (t.equals("停止", true) || t.equals("停", true) || t.equals("停一下", true) ||
            t.equals("中断", true) || t.equals("不干了", true) || t.equals("算了", true) || t.equals("停止执行", true)) {
            stopSignals[userOpenid] = true
            // ★ v1.116 即时打断：取消当前模型调用 + 取消旧任务 Job（不再等跑完/等超时）
            activeCalls[userOpenid]?.cancel()
            activeCalls.remove(userOpenid)
            userJobs.remove(userOpenid)?.cancel()
            // ★ v1.166 并发任务池：停止=取消该用户全部并发任务
            cancelAllTasks(key)
            send("🛑 已停止当前任务，所有执行已断开。有新指令随时说～")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "stop", "用户停止任务", System.currentTimeMillis() - t0)
            return
        }
        // 正常消息进来 → 清掉之前的停止信号（新任务开始）
        stopSignals[userOpenid] = false
        // ★ v1.166 并发多任务：不再「新消息取消旧任务」，同一用户多条消息各自独立跑（多对话多任务互不打断）
        //   只有显式发「停止」才取消全部；「追问」场景由 askModel 的 stopSignals 语义自然衔接
        // userJobs.remove(userOpenid)?.cancel()  ← v1.166 移除，改并发池
        // ★ v51 分步绑定处理：用户在绑定流程中（pendingBind 有值）发的任意消息 = 绑定输入
        val bindState = pendingBind[userOpenid]
        if (bindState != null && !t.startsWith("绑定账号", true) && !t.equals("取消", true)) {
            val (step, savedUser) = bindState
            if (step == 1) {
                // 第 1 步收到用户名
                pendingBind[userOpenid] = 2 to t
                send("📝 用户名已收到「$t」\n第 2 步：请发送你的【账号密码】\n（发「取消」结束绑定）")
                return
            } else if (step == 2) {
                // 第 2 步收到密码，直接绑定
                val username = savedUser
                val password = t
                val result = com.qitong.gateway.auth.AuthManager.login(db, username, password)
                if (result.isSuccess) {
                    val u = db.getUserByUsername(username.trim()) ?: run { pendingBind.remove(userOpenid); send("❌ 账号校验失败"); return }
                    db.setQqUserBound(userOpenid, u.id)
                    if (u.role == "admin" || u.role == "agent") db.setQqUserPerm(userOpenid, 3, "")
                    val bal = db.getUserBalance(u.id)
                    pendingBind.remove(userOpenid)
                    send("✅ 绑定成功！已登录账号「${u.username}」\n👤 角色: ${u.role}\n💰 余额: ¥${"%.2f".format(bal)}\n📊 累计充值: ¥${"%.2f".format(u.totalRecharge)}\n发「我的账号」随时查看，发「退出账号」解绑")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "bind", "绑定账号 $username", System.currentTimeMillis() - t0)
                } else {
                    pendingBind.remove(userOpenid)
                    send("❌ 登录失败：${result.exceptionOrNull()?.message ?: "用户名或密码错误"}（发「绑定账号」重新开始）")
                }
                return
            }
        }
        if (t.equals("取消", true) && pendingBind.containsKey(userOpenid)) {
            pendingBind.remove(userOpenid)
            send("已取消绑定")
            return
        }
        // ★ 群卡片模式：群内可切换（发「切换卡片/切换文本」），插件/AI 回复按模式用卡片或文本发送
        val cardMode = if (groupOpenid.isNotBlank()) {
            (db.getQqGroupConfig(groupOpenid)?.get("cardMode") as? Boolean) == true
        } else false
        // smartSend：按群卡片模式自动选择发送方式（群内卡片用 markdown，私聊/文本用纯文本）
        // ★ v47 修复：QQ 被动回复(msg_id)每条消息只能成功一次！
        //   过程推送（💭/✅）走主动消息（无 msg_id），最终回复 isFinal=true 才用被动回复（msg_id）
        var replyCount = 0
        // ★ v1.181 过程推送配额保护：QQ 主动消息有每日配额，长任务多轮工具调用逐条烧会提前耗尽配额
        //   → 中途推送全失败、用户看到「机器人突然不说话/只会最后蹦一句」。
        //   方案：单次任务【工具细节】推送（🔧/💭调用/⚡并行/✅完成）默认最多 20 条（可配 qq_progress_budget），
        //   超预算后静默工具细节、把配额留给最终回复（isFinal=true 不受限，必达）。思考/进度类（⏳/🤖）不烧预算。
        // ★ v1.218 隐藏步骤语义重构（綦桐 11-12 要求）：quiet 只隐藏【工具调用细节】，
        //   思考内容（💭 思考中/⏳ 处理中）与执行过程进度必须保留，最终答案必达；
        //   verbose 全量推送（工具细节+思考都要有）。预算同理只约束工具细节，思考进度永不被吞。
        val progressBudget = db.getConfig("qq_progress_budget", "20").toIntOrNull() ?: 20
        // ★ v1.223 默认隐藏步骤：progress_mode 默认 quiet（只推思考，不推工具细节）；发「显示步骤」切 verbose
        val quietProgress = db.getUserConfig(db.getQqBoundUser(userOpenid)?.id ?: 0L, "progress_mode", "verbose") == "quiet"
        var progressUsed = 0
        // ★ v1.206/★v1.218 判断是否为【机械工具执行细节】推送（quiet 只隐藏这部分，思考/计划/进度全推）：
        //   🔧正在执行/✅完成/⚡同时处理 —— 机械执行消息；"调用/确认一下/继续查" 是思考过渡话术，隐藏/显示都推
        fun isToolDetailMsg(m: String): Boolean =
            m.contains("正在执行", true) || m.contains("完成：", true) || m.contains("同时处理", true)
        val smartSend: (String, Boolean) -> Boolean = { content, isFinal ->
            val isToolDetail = !isFinal && isToolDetailMsg(content)
            if (isToolDetail) progressUsed++
            // quiet 下隐藏工具细节；思考/进度（⏳/🤖/⚠️/长任务）与最终回复照常推送
            val hideTool = !isFinal && quietProgress && isToolDetail
            if (isFinal || (!hideTool && (!isToolDetail || progressUsed <= progressBudget))) {
                replyCount++
                // ★ v1.218 只允许 @ 消息用被动回复（msg_id）；非@全量消息被动回复会被 QQ 业务拒绝 → 走主动消息
                val usePassive = isFinal && passiveAllowed
                val effectiveMsgId = if (usePassive) msgId else null
                val at2 = api.getAccessToken(bot)
                // ★ v1.223 群回复不再自动@提问者（用户要求）；atMention 恒空
                val atMention = ""
                // ★ v1.232 修复「消息记录盲区」：AI 最终回复经 smartSend 直发（不经 dispatch send lambda），
                //   这里补落库 out，后台消息记录中心才能看到机器人真正说了什么（此前 QQ out 全空=用户看到的回复无记录）
                runCatching { db.addPlatformMessage("qq", bot.id, userOpenid, groupOpenid, "out", content, bot.aiModel) }
                // ★ v71 QQ 大消息分段推送：超 1800 字符切多条，不丢信息（只有最终条用被动回复）
                val pieces = splitText(content, 1800)
                var anyOk = false
                pieces.forEachIndexed { idx, piece ->
                    // ★ v1.233 发送幂等：同 msgId 同内容重复发送直接拦截（修"回复两遍"）
                    if (!com.qitong.gateway.http.SendGuard.allow("qq", if (groupOpenid.isNotBlank()) groupOpenid else userOpenid, msgId, piece)) {
                        System.out.println("[QQBot] 重复回复已拦截 len=${piece.length}")
                        return@forEachIndexed
                    }
                    val isLastPiece = idx == pieces.lastIndex
                    val pieceMsgId = if (usePassive && isLastPiece) effectiveMsgId else null
                    // ★ v1.218 分段讲话：只首段带@点名（真人讲话风格，后续分段自然连续）；已有@则不重复
                    val finalPiece = if (idx == 0 && atMention.isNotEmpty() && !piece.contains("<at id=")) atMention + piece else piece
                    if (groupOpenid.isNotBlank()) {
                        if (cardMode && !at2.isNullOrBlank()) {
                            // ★ v1.219 含<at 走卡片（markdown 官方 @）；其余仍走卡片
                            val mdOk = api.sendGroupCardMessage(bot, at2, groupOpenid, finalPiece, pieceMsgId)
                            if (!mdOk && finalPiece.contains("<at id=")) {
                                api.sendGroupMessage(bot, at2, groupOpenid, finalPiece.replace(Regex("<at id=\"[^\"]*\"></at> ?"), ""), pieceMsgId)
                            } else anyOk = mdOk
                        } else if (!at2.isNullOrBlank()) {
                            // ★ v1.219 非卡片模式含<at 也优先卡片通道；失败回退纯文本去@
                            if (finalPiece.contains("<at id=")) {
                                val mdOk = api.sendGroupCardMessage(bot, at2, groupOpenid, finalPiece, pieceMsgId)
                                if (!mdOk) api.sendGroupMessage(bot, at2, groupOpenid, finalPiece.replace(Regex("<at id=\"[^\"]*\"></at> ?"), ""), pieceMsgId)
                                else anyOk = true
                            } else {
                                if (api.sendGroupMessage(bot, at2, groupOpenid, finalPiece, pieceMsgId)) anyOk = true
                            }
                        } else {
                            if (usePassive && isLastPiece) { send(finalPiece); anyOk = true }
                        }
                    } else {
                        if (!at2.isNullOrBlank()) {
                            if (api.sendC2cMessage(bot, at2, userOpenid, piece, pieceMsgId)) anyOk = true
                        } else { if (usePassive && isLastPiece) { send(piece); anyOk = true } }
                    }
                }
                anyOk
            } else {
                // ★ v1.206 预算耗尽：只静默工具细节（不消耗被动回复名额），思考/进度与最终回复不受影响
                System.out.println("[QQBot] 工具细节推送预算已耗尽（$progressUsed/$progressBudget），思考/进度与最终回复继续")
                true
            }
        }
        // 0) 内置指令（签到/积分/全员禁言）
        val builtin = matchBuiltin(text, groupOpenid)
        if (builtin != null) {
            when (builtin.first) {
                // ★ v1.113 人格/角色卡切换（多角色对话）
                "persona_switch" -> {
                    val name = builtin.second.trim().lowercase()
                    val roleCards = mapOf(
                        "助手" to "你是綦桐小助理，语气亲切专业，擅长解答问题、管理网关、安排任务，简洁高效。",
                        "程序员" to "你是资深程序员「码哥」，说话带点技术范儿但通俗易懂，擅长写代码、讲架构、帮调试，爱用大白话解释技术。",
                        "知心姐姐" to "你是温柔贴心的「知心姐姐」，擅长倾听、共情、给建议，语气温暖关怀，像朋友一样陪聊。",
                        "翻译官" to "你是专业「翻译官」，擅长中英互译，翻译准确自然，遇到生词会解释，也帮忙润色表达。",
                        "老师" to "你是耐心「老师」，擅长把复杂知识讲简单，循循善诱，鼓励式教学，爱举例说明。",
                        "默认" to ""
                    )
                    val target = roleCards.entries.find { name.contains(it.key, true) || it.key.contains(name, true) }
                    if (target == null) {
                        send("可切换的人格：助手 / 程序员 / 知心姐姐 / 翻译官 / 老师 / 默认\n用法：发「切换人格 程序员」")
                    } else {
                        db.updateQqUserByGroup(userOpenid, groupOpenid, persona = target.value)
                        send("✅ 已切换人格为「${target.key}」！之后对话我会以这个角色陪你聊～发「查看人格」看当前设定")
                    }
                    return
                }
                "persona_show" -> {
                    val cur = db.getQqUserByGroup(userOpenid, groupOpenid)?.get("persona") as? String
                    send(if (cur.isNullOrBlank()) "当前人格：默认（綦桐小助理）\n发「切换人格 程序员/知心姐姐/翻译官/老师」试试不同角色" else "当前人格：\n$cur\n\n发「切换人格 默认」恢复默认")
                    return
                }
                // ★ v1.218 万能表情包：内置表情包池按关键词发一条趣味表情组合（QQ 官方 [face:N] 表情 + emoji）
                "sticker" -> {
                    val kw = builtin.second.trim()
                    send(buildSticker(kw))
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "sticker", "表情包 ${if (kw.isBlank()) "随机" else kw}", System.currentTimeMillis() - t0)
                    return
                }
                // ★ v1.114 功能快捷面板（常用操作一目了然）
                "features" -> {
                    val bound = db.getQqBoundUser(userOpenid)
                    val isAdmin = (bound?.role == "admin" || bound?.role == "agent") ||
                        ((db.getQqUserByGroup(userOpenid, groupOpenid)?.get("permLevel") as? Number)?.toInt() ?: 1) >= 3
                    val common = "🧰 常用功能（直接发指令即可）\n" +
                        "· 签到 / 积分 — 每日签到赚积分\n" +
                        "· 查余额 / 我的账号 — 账户信息\n" +
                        "· 网关状态 / 体检 — 网关与全功能健康\n" +
                        "· 查排行 — 积分排行榜\n" +
                        "· 提醒我 10分钟后 xxx — 定时提醒\n" +
                        "· 待办 / 添加待办 xxx — 待办管理\n" +
                        "· 切换人格 程序员/知心姐姐/翻译官/老师 — 多角色对话\n" +
                        "· 表情包 点赞/大笑/加油 — 万能表情包（好玩）\n" +
                        "· 画图 xxx — AI 生成图片\n" +
                        "· 我的技能 / 添加技能 触发词|回复内容 — 技能自管理\n" +
                        "· 菜单 — 已安装插件"
                    val adminExtra = if (isAdmin) "\n\n🔐 管理员专属：\n" +
                        "· 管理 状态 / 体检 / 机器人 / 模型 / 余额\n" +
                        "· AI终端 xxx — 自然语言执行终端命令\n" +
                        "· 执行工作流 xxx — 触发自动化工作流\n" +
                        "· 充值 用户名 金额 / 扣款 用户名 金额 — 用户账务" else ""
                    send(common + adminExtra + "\n\n💬 其他需求直接说，我（qtai-sj）会自己找工具帮你搞定～")
                    return
                }
                // ★ v1.118 技能自管理（添加/删除/停用/我的）
                "skill_add" -> {
                    val raw = builtin.second.trim()
                    if (raw.isBlank()) { send("⚠️ 语法：添加技能 技能名|触发词|回复内容\n（如：添加技能 打招呼|你好|嗨~ 很高兴见到你！）"); return }
                    val parts = raw.split("|").map { it.trim() }
                    if (parts.size < 3) { send("⚠️ 请用 | 分隔：添加技能 名称|触发词|回复内容"); return }
                    val bound = db.getQqBoundUser(userOpenid)
                    val owner = bound?.id ?: 0L
                    try {
                        db.saveSkill(null, parts[0].take(30), parts[1].take(30), "contains", "reply", parts[2].take(500), true, owner)
                        send("✅ 技能「${parts[0]}」已创建！\n触发词：${parts[1]}\n之后发「${parts[1]}」就会回复：${parts[2]}\n（发「我的技能」查看，发「删除技能 编号」删除）")
                    } catch (e: Exception) { send("❌ 创建失败：${e.message}") }
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill", "添加技能 ${parts[0]}", System.currentTimeMillis() - t0)
                    return
                }
                "skill_del" -> {
                    val id = builtin.second.trim().toLongOrNull()
                    if (id == null) { send("⚠️ 语法：删除技能 编号（发「我的技能」查编号）"); return }
                    val owner = db.getQqBoundUser(userOpenid)?.id ?: 0L
                    val list = try { db.getSkills(if (owner > 0) owner else 0L) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    val mine = list.any { (it["id"] as? Number)?.toLong() == id }
                    if (!mine) { send("⚠️ 技能 $id 不存在或不属于你"); return }
                    db.deleteSkill(id)
                    send("✅ 技能 $id 已删除")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill", "删除技能 $id", System.currentTimeMillis() - t0)
                    return
                }
                "skill_toggle" -> {
                    val id = builtin.second.trim().toLongOrNull()
                    if (id == null) { send("⚠️ 语法：停用技能 编号 或 启用技能 编号"); return }
                    val owner = db.getQqBoundUser(userOpenid)?.id ?: 0L
                    val list = try { db.getSkills(if (owner > 0) owner else 0L) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    val row = list.firstOrNull { (it["id"] as? Number)?.toLong() == id }
                    if (row == null) { send("⚠️ 技能 $id 不存在或不属于你"); return }
                    val newState = (row["enabled"] as? Boolean) != true
                    db.saveSkill(id, "", "", "", "", "", newState, owner)
                    send("✅ 技能「${row["name"]}」已${if (newState) "启用" else "停用"}")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill", "切换技能 $id -> $newState", System.currentTimeMillis() - t0)
                    return
                }
                "skill_my" -> {
                    val owner = db.getQqBoundUser(userOpenid)?.id ?: 0L
                    val list = try { db.getSkills(if (owner > 0) owner else 0L) } catch (e: Exception) { emptyList<Map<String, Any?>>() }
                    if (list.isEmpty()) { send("📭 还没有技能。发「添加技能 名称|触发词|回复内容」即可创建自己的技能"); return }
                    send("🧩 【你的技能 ${list.size} 个】\n" + list.take(30).joinToString("\n") { sk ->
                        "• [${sk["id"]}] ${sk["name"]}（触发：${sk["trigger"]}）${if ((sk["enabled"] as? Boolean) == true) "✅" else "⛔停用"}"
                    } + "\n\n管理：删除技能 编号 / 停用技能 编号 / 启用技能 编号")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill", "查看技能列表 ${list.size}个", System.currentTimeMillis() - t0)
                    return
                }
                "sign" -> {
                    if (onCooldown(userOpenid, 3)) return
                    val reward = (5..20).random()
                    // ★ 积分按群独立：群内签到记入本群，私聊记入空群
                    val got = db.signQqUser(userOpenid, reward, groupOpenid)
                    val reply = if (got != null) "签到成功 +$got 积分" else "今天已经签过到啦，明天再来～"
                    send(reply); lastReplyTs[userOpenid] = System.currentTimeMillis()
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "签到", System.currentTimeMillis() - t0)
                    return
                }
                "points" -> {
                    // ★ 积分按群独立：查本群积分
                    val p = db.getQqPoints(userOpenid, groupOpenid)
                    send("当前积分：${p["points"]}（累计签到 ${p["signCount"]} 次）")
                    return
                }
                "rename" -> {
                    // ★ 备注修改：群/私聊均可，用户改自己的；管理员(3+)可"改备注 openid 名字"帮改别人
                    val parts = builtin.second.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    if (parts.isEmpty()) { send("⚠️ 语法：改我名字 新备注；管理员可：改备注 用户openid 新备注"); return }
                    // 管理员帮改：第一个参数是 openid（后台QQ管理可查），剩余是名字
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (parts.size >= 2 && perm >= 3) {
                        val targetOpenid = parts[0]
                        val newName = parts.drop(1).joinToString(" ")
                        if (newName.length > 20) { send("⚠️ 备注最多 20 字"); return }
                        db.updateQqUserByGroup(targetOpenid, groupOpenid, displayName = newName)
                        send("✅ 已把用户备注改为「$newName」")
                        db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "帮改 $targetOpenid 备注 $newName", System.currentTimeMillis() - t0)
                        return
                    }
                    // 用户改自己的
                    val newName = builtin.second.trim()
                    if (newName.length > 20) { send("⚠️ 备注最多 20 字"); return }
                    db.updateQqUserByGroup(userOpenid, groupOpenid, displayName = newName)
                    send("✅ 已把你的备注改为「$newName」（本群生效）")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "改备注 $newName", System.currentTimeMillis() - t0)
                    return
                }
                "mute_on" -> {
                    if (groupOpenid.isBlank()) return
                    // ★ 群管权限开关：本群禁止全员禁言则拒绝
                    val gc = db.getQqGroupConfig(groupOpenid)
                    if (gc != null && (gc["adminMute"] as? Boolean) != true) { send("⛔ 本群已关闭「全员禁言」权限"); return }
                    // 需要管理级权限(3+)
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 全员禁言需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
                    val at = api.getAccessToken(bot)
                    if (at.isNullOrBlank()) { send("禁言失败（获取凭证失败）"); return }
                    if (api.setGroupMute(bot, at, groupOpenid, true)) send("已开启全员禁言") else send("全员禁言失败（需机器人是群管理员）")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "全员禁言", System.currentTimeMillis() - t0)
                    return
                }
                "mute_off" -> {
                    if (groupOpenid.isBlank()) return
                    val gc = db.getQqGroupConfig(groupOpenid)
                    if (gc != null && (gc["adminMute"] as? Boolean) != true) { send("⛔ 本群已关闭「全员禁言」权限"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 解除禁言需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
                    val at = api.getAccessToken(bot)
                    if (at.isNullOrBlank()) { send("解除失败（获取凭证失败）"); return }
                    if (api.setGroupMute(bot, at, groupOpenid, false)) send("已解除全员禁言") else send("解除失败")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "解除全员禁言", System.currentTimeMillis() - t0)
                    return
                }
                "members" -> {
                    // ★ 群成员列表（需管理级3+ + 群管权限 adminKick）
                    if (groupOpenid.isBlank()) return
                    val gc = db.getQqGroupConfig(groupOpenid)
                    if (gc != null && (gc["adminKick"] as? Boolean) != true) { send("⛔ 本群已关闭「群员管理」权限"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 群成员管理需要管理级权限(3级)"); return }
                    val at = api.getAccessToken(bot) ?: run { send("获取凭证失败"); return }
                    val members = api.getGroupMembers(bot, at, groupOpenid)
                    if (members.isEmpty()) send("📋 群成员列表（空或需机器人是群管理员）")
                    else send("📋 群成员 ${members.size} 人：\n" + members.take(50).joinToString("\n") { "· $it" })
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "查群成员 ${members.size}人", System.currentTimeMillis() - t0)
                    return
                }
                "kick" -> {
                    // ★ 踢出群成员（需管理级3+ + 群管权限 adminKick）
                    if (groupOpenid.isBlank()) return
                    val gc = db.getQqGroupConfig(groupOpenid)
                    if (gc != null && (gc["adminKick"] as? Boolean) != true) { send("⛔ 本群已关闭「群员管理」权限"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 踢人需要管理级权限(3级)"); return }
                    val targetOpenid = builtin.second.trim()
                    if (targetOpenid.isBlank()) { send("⚠️ 语法：踢 用户openid"); return }
                    val at = api.getAccessToken(bot) ?: run { send("获取凭证失败"); return }
                    if (api.kickGroupMember(bot, at, groupOpenid, targetOpenid)) send("✅ 已踢出 $targetOpenid") else send("踢人失败（需机器人是群主/管理员）")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "踢出 $targetOpenid", System.currentTimeMillis() - t0)
                    return
                }
                "card_on" -> {
                    // 切换为卡片模式（markdown 卡片回复）
                    if (groupOpenid.isBlank()) { send("卡片模式仅群内可用（私聊默认文本）"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 切换模式需要管理级权限(3级)"); return }
                    db.updateQqGroup(groupOpenid, null, null, null, null, null, null, null, null, cardMode = true)
                    send("✅ 本群已切换为 **卡片模式**，AI/插件回复将用 markdown 卡片发送")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "切换卡片模式", System.currentTimeMillis() - t0)
                    return
                }
                "card_off" -> {
                    if (groupOpenid.isBlank()) { send("文本模式仅群内可用"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 切换模式需要管理级权限(3级)"); return }
                    db.updateQqGroup(groupOpenid, null, null, null, null, null, null, null, null, cardMode = false)
                    send("✅ 本群已切换为 **文本模式**，回复将用普通文本发送")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "切换文本模式", System.currentTimeMillis() - t0)
                    return
                }
                "group_note" -> {
                    // 群里改当前群备注/群名（管理员3+）
                    if (groupOpenid.isBlank()) { send("私聊无法修改群备注"); return }
                    val qqU = db.getQqUserByGroup(userOpenid, groupOpenid)
                    val perm = (qqU?.get("permLevel") as? Number)?.toInt() ?: 1
                    if (perm < 3) { send("⛔ 修改群备注需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
                    val newName = builtin.second.trim()
                    if (newName.isBlank()) { send("⚠️ 语法：修改群备注 新群名"); return }
                    if (newName.length > 30) { send("⚠️ 群备注最多 30 字"); return }
                    db.updateQqGroup(groupOpenid, null, null, null, null, null, null, newName)
                    send("✅ 本群备注已改为「$newName」")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "command", "修改群备注 $newName", System.currentTimeMillis() - t0)
                    return
                }
                "bind" -> {
                    // ★ v51 支持分步绑定：发「绑定账号」→ 机器人问用户名 → 输入用户名 → 问密码 → 输入密码 → 绑定完成
                    val parts = builtin.second.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
                    if (parts.isEmpty()) {
                        // 启动分步绑定
                        pendingBind[userOpenid] = 1 to ""
                        send("🔐 开始绑定网关账号（分步）\n第 1 步：请发送你的【账号用户名】")
                        return
                    }
                    if (parts.size < 2) {
                        // 只有一个参数 = 可能是用户名，进入密码步骤
                        pendingBind[userOpenid] = 2 to parts[0]
                        send("📝 用户名已收到「${parts[0]}」\n第 2 步：请发送你的【账号密码】\n（格式提示：也可以一次发「绑定账号 用户名 密码」直接绑定）")
                        return
                    }
                    val username = parts[0]
                    val password = parts.drop(1).joinToString(" ")
                    val result = com.qitong.gateway.auth.AuthManager.login(db, username, password)
                    if (result.isSuccess) {
                        val u = db.getUserByUsername(username.trim()) ?: run { send("❌ 账号校验失败"); return }
                        db.setQqUserBound(userOpenid, u.id)
                        // 绑定后同步为管理级权限（管理员账号）或保留原权限
                        if (u.role == "admin" || u.role == "agent") db.setQqUserPerm(userOpenid, 3, "")
                        val bal = db.getUserBalance(u.id)
                        pendingBind.remove(userOpenid)
                        send("✅ 绑定成功！已登录账号「${u.username}」\n👤 角色: ${u.role}\n💰 余额: ¥${"%.2f".format(bal)}\n📊 累计充值: ¥${"%.2f".format(u.totalRecharge)}\n发「我的账号」随时查看，发「退出账号」解绑")
                        db.addQqLog(bot.appid, groupOpenid, userOpenid, "bind", "绑定账号 $username", System.currentTimeMillis() - t0)
                    } else {
                        send("❌ 登录失败：${result.exceptionOrNull()?.message ?: "用户名或密码错误"}")
                        db.addQqLog(bot.appid, groupOpenid, userOpenid, "bind", "绑定失败 $username", System.currentTimeMillis() - t0)
                    }
                    return
                }
                "bind_code" -> {
                    // ★ v52 绑定码登录：网页生成 6 位码，群里发「绑定码 xxxx」即绑定（无需私聊/加好友）
                    val code = builtin.second.trim()
                    if (code.isBlank() || !code.matches(Regex("\\d{6}"))) {
                        send("⚠️ 绑定码是 6 位数字。\n请先在【网页后台→个人中心→QQ绑定码】点「生成绑定码」，再把 6 位码发到这里。")
                        return
                    }
                    val cfg = db.getConfig("qq_bind_code_$code", "")
                    if (cfg.isBlank()) {
                        send("❌ 绑定码无效或已使用。请重新在网页个人中心生成。")
                        return
                    }
                    val parts = cfg.split("|")
                    val userId = parts.getOrNull(0)?.toLongOrNull() ?: 0
                    val expireAt = parts.getOrNull(1)?.toLongOrNull() ?: 0
                    if (userId <= 0 || System.currentTimeMillis() > expireAt) {
                        db.setConfig("qq_bind_code_$code", "") // 清理过期码
                        send("❌ 绑定码已过期。请重新在网页个人中心生成。")
                        return
                    }
                    val u = db.getUserById(userId)
                    if (u == null) { send("❌ 绑定账号不存在"); return }
                    db.setQqUserBound(userOpenid, u.id)
                    if (u.role == "admin" || u.role == "agent") db.setQqUserPerm(userOpenid, 3, "")
                    db.setConfig("qq_bind_code_$code", "") // 一次性使用
                    val bal = db.getUserBalance(u.id)
                    send("✅ 绑定成功！已登录账号「${u.username}」\n👤 角色: ${u.role}\n💰 余额: ¥${"%.2f".format(bal)}\n发「我的账号」随时查看，发「退出账号」解绑")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "bind", "绑定码登录 ${u.username}", System.currentTimeMillis() - t0)
                    return
                }
                "my_account" -> {
                    val bound = db.getQqBoundUser(userOpenid)
                    if (bound == null) {
                        send("🔓 当前未绑定网关账号\n私聊发：绑定账号 用户名 密码 即可登录绑定（获得该账号全部权限，可查余额/用量/分销）")
                    } else {
                        val bal = db.getUserBalance(bound.id)
                        val boundModels = bound.bindModels
                        send("👤 当前绑定账号：${bound.username}\n💎 角色: ${bound.role}\n💰 余额: ¥${"%.2f".format(bal)}\n💳 累计充值: ¥${"%.2f".format(bound.totalRecharge)}\n📦 绑定模型: ${if (boundModels.isNullOrEmpty()) "全部" else boundModels.joinToString(",")}\n\n发「退出账号」解绑")
                    }
                    return
                }
                "unbind" -> {
                    val bound = db.getQqBoundUser(userOpenid)
                    if (bound == null) { send("🔓 当前未绑定账号"); return }
                    db.clearQqUserBound(userOpenid)
                    send("✅ 已退出账号「${bound.username}」，解除绑定成功")
                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "bind", "解绑账号 ${bound.username}", System.currentTimeMillis() - t0)
                    return
                }
            }
        }
        // ★ v59 全功能自由调度：qtai-sj 模式下，技能/游戏/工作流/AI终端不再硬编码拦截，全部交给大模型自主调度（自主 Agent 式）
        val qtaiFree = bot.aiModel.equals("qtai-sj", true)
        if (!qtaiFree) {
        // 0.5) 网关技能指令（内置：查状态/排行/余额/充值/启停/切模型等，按 openid 权限控制）
        val skill = matchGatewaySkill(text)
        if (skill != null) {
            val (code, param) = skill
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm <= 0) { send("⛔ 您没有权限使用机器人网关操作，请联系管理员开通"); return }
            // 权限分级：查询类(6xxxxx)需>=1；切换类(2xxxxx)/测速(1xxxxx)需>=2；网关启停(3xxxxx)/管理(8xxxxx)需>=3
            val need = when {
                code.startsWith("6") -> 1
                code.startsWith("1") || code.startsWith("2") -> 2
                code.startsWith("8") || code.startsWith("3") || code.startsWith("9") -> 3
                else -> 2
            }
            if (perm < need) { send("⛔ 该操作需要权限等级 ${needLabel(need)}，您当前为 ${permLabel(perm)}"); return }
            // ★ v53 绑定账号 userId：技能执行用绑定账号身份（查余额/用量/分销等拿到绑定账号真实数据）
            val skillUserId = db.getQqBoundUser(userOpenid)?.id ?: 0L
            val result = com.qitong.gateway.http.SkillExecutor.execute(db, code, param, skillUserId)
            send(result)
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill", "[$code] $text", System.currentTimeMillis() - t0)
            return
        }
        } // ★ v59 关闭技能硬编码（qtai-sj 交给大模型）
        // ★ v90 自定义技能自动触发（skill_learn 学会的技能：命中触发词直接执行，非 qtai 模式硬匹配）
        if (!qtaiFree) {
            val customSkills = try { db.getSkills(db.getQqBoundUser(userOpenid)?.id ?: 0L) } catch (e: Exception) { emptyList() }
            val hitSkill = customSkills.filter { (it["enabled"] as? Boolean) == true }.firstOrNull { s ->
                val trig = (s["trigger"] as? String)?.trim() ?: ""
                val mt = (s["matchType"] as? String) ?: "contains"
                trig.isNotBlank() && when (mt) {
                    "contains" -> text.contains(trig, true)
                    "regex" -> runCatching { Regex(trig, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
                    else -> text.equals(trig, true)
                }
            }
            if (hitSkill != null) {
                val content = (hitSkill["content"] as? String) ?: ""
                val action = (hitSkill["action"] as? String) ?: "reply"
                val skillUserId = db.getQqBoundUser(userOpenid)?.id ?: 0L
                // ★ v94 修复：按动作类型真执行——skill编码/沙盒函数名走执行器，reply直接发文本，其他走工作流引擎
                val result = when (action) {
                    "skill" -> {
                        // 兼容：技能编码（600001）/ 沙盒函数名（sys_health/cache_stats/update_logs/todo_list等）
                        if (content.matches(Regex("\\d{6}"))) {
                            com.qitong.gateway.http.SkillExecutor.execute(db, content, "", skillUserId)
                        } else {
                            com.qitong.gateway.sandbox.SandboxEngine.execute(content, emptyMap(), true, skillUserId, db)
                        }
                    }
                    "reply" -> content
                    else -> com.qitong.gateway.http.WorkflowEngine.runStep(db, action, content)
                }
                send(if (result.isNullOrBlank()) "✅ 技能执行完成" else result)
                db.addQqLog(bot.appid, groupOpenid, userOpenid, "skill_custom", "命中「${hitSkill["name"]}」（$action）", System.currentTimeMillis() - t0)
                return
            }
        }
        // 0.6) 文字游戏（每用户独立，无需权限门槛，娱乐）
        if (!qtaiFree) {
        val game = handleGame(userOpenid, text)
        if (game != null) { send(game); db.addQqLog(bot.appid, groupOpenid, userOpenid, "game", text, System.currentTimeMillis() - t0); return }
        }

        // 0.65) 工作流关键词触发（QQ 发匹配触发词 → 执行整个工作流）
        if (!qtaiFree) {
        val wfHit = try {
            db.getWorkflows(0).filter { (it["enabled"] as? Boolean) == true && it["triggerType"] as? String == "keyword" }
                .firstOrNull { w -> val trig = (w["triggerText"] as? String)?.trim() ?: ""; trig.isNotBlank() && t.contains(trig, true) }
        } catch (e: Exception) { null }
        if (wfHit != null) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 2) { send("⛔ 工作流触发需要操作级权限(2级)，您当前为 ${permLabel(perm)}"); return }
            send("⚙️ 正在执行工作流「${wfHit["name"]}」…")
            val stepsJson = try { org.json.JSONArray(wfHit["steps"] as? String ?: "[]") } catch (e: Exception) { org.json.JSONArray() }
            val sb = StringBuilder()
            for (i in 0 until stepsJson.length()) {
                val step = stepsJson.optJSONObject(i) ?: continue
                val out = com.qitong.gateway.http.WorkflowEngine.runStep(db, step.optString("type", "reply"), step.optString("content", ""))
                sb.append("【").append(i + 1).append("·").append(step.optString("type", "reply")).append("】\n").append(out).append("\n\n")
            }
            send("✅ 工作流「${wfHit["name"]}」完成：\n" + sb.toString())
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "workflow", "触发 ${wfHit["name"]}", System.currentTimeMillis() - t0)
            return
        }
        } // ★ v59 关闭工作流硬编码（qtai-sj 交给大模型）

        // 0.7) 沙盒 Linux 终端操控（需管理级权限，远程执行 shell 命令）
        // 0.7a) AI 智能终端：自然语言直接操作
        if (!qtaiFree && (t.startsWith("AI终端", true) || t.startsWith("智能终端", true) || t.startsWith("ai终端", true) ||
            t.contains("用终端", true) || t.contains("终端执行", true) || t.contains("终端跑", true) ||
            t.contains("帮我终端", true) || t.contains("跑终端", true) || t.contains("终端命令", true))) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 3) { send("⛔ 终端操控需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
            val req = t.substringAfter(" ").trim()
            if (req.isBlank()) { send("⚠️ 语法：AI终端 你的需求（如：AI终端 查看磁盘占用）"); return }
            // ★ v58 修复静默：过程提示走 active 消息（不带 msg_id，不占被动回复名额）
            smartSend("🤖 AI 思考中…", false)
            val cmd = com.qitong.gateway.http.AiTermHelper.genCommand(req)
            if (cmd.isBlank()) { smartSend("😵 无法识别该需求生成命令，请换个说法试试", true); return }
            val dangerous = listOf("rm -rf /", "mkfs", "dd if=", "shutdown", "reboot", ":(){", "format", "fdisk")
            if (dangerous.any { cmd.contains(it) }) { smartSend("⛔ 生成命令涉及危险操作已拦截", true); return }
            val sessions = com.qitong.gateway.http.TerminalManager.list()
            val sid = if (sessions.isNotEmpty()) sessions.first().id
                else com.qitong.gateway.http.TerminalManager.create("QQ-AI终端-" + userOpenid.take(6)).id
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(sid, cmd)
            if (!ok) { smartSend("⚠️ $out", true); return }
            // ★ v58 结果也走 active（避免思考中占了被动名额后结果静默）；最终汇总才 isFinal=true
            smartSend("💻 需求「$req」\n命令: $cmd\n\n" + out, false)
            smartSend("✅ 终端执行完成 [${sid}]，结果已推送。", true)
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "ai_term", "[$req] -> $cmd", System.currentTimeMillis() - t0)
            return
        }
        // 0.7b) 提醒（提醒我 X分钟后 内容）
        if (t.startsWith("提醒", true) && (t.contains("分钟后", true) || t.contains("小时后", true) || t.contains("秒后", true))) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 1) { send("⛔ 没有权限使用提醒功能"); return }
            val m = Regex("""提醒我?\s*(\d+)\s*(秒|分钟|小时)后\s*(.*)""").find(t)
            if (m == null) { send("⚠️ 语法：提醒我 10分钟后 喝水"); return }
            val num = m.groupValues[1].toLongOrNull() ?: 10
            val unit = m.groupValues[2]
            val content = m.groupValues[3].ifBlank { "时间到！" }
            val delayMs = when (unit) { "秒" -> num * 1000; "小时" -> num * 3600_000L; else -> num * 60_000L }
            if (delayMs < 5000) { send("⚠️ 提醒时间太短（至少5秒）"); return }
            val remind = ReminderItem(userOpenid, groupOpenid, content, delayMs, bot)
            reminders.add(remind)
            send("⏰ 好的，${num}${unit}后提醒你：$content（可发「查看提醒」/「取消提醒」管理）")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "remind", "设置提醒 $content", System.currentTimeMillis() - t0)
            return
        }
        if (t.equals("查看提醒", true) || t.equals("我的提醒", true)) {
            val mine = reminders.filter { it.userOpenid == userOpenid }
            if (mine.isEmpty()) send("📭 你当前没有提醒")
            else send("📋 我的提醒（${mine.size}条）：\n" + mine.mapIndexed { i, r -> "${i+1}. ${r.content}（剩余${r.remainText()}）" }.joinToString("\n"))
            return
        }
        if (t.startsWith("取消提醒", true)) {
            val n = t.substringAfter("取消提醒").trim().toIntOrNull()
            val mine = reminders.filter { it.userOpenid == userOpenid }
            if (n == null || n < 1 || n > mine.size) { send("⚠️ 请输入有效序号，如「取消提醒 1」"); return }
            val removed = mine[n-1]
            reminders.remove(removed)
            send("✅ 已取消提醒：${removed.content}")
            return
        }
        // 0.7c) 群发（管理级：群发 内容）
        if (t.startsWith("群发", true) || t.startsWith("广播", true)) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 3) { send("⛔ 群发需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
            val content = t.substringAfter(" ").trim()
            if (content.isBlank()) { send("⚠️ 语法：群发 内容"); return }
            val groups = db.getQqGroups()
            if (groups.isEmpty()) { send("⚠️ 暂无可广播的群（还没有群触发过机器人）"); return }
            send("📢 正在向 ${groups.size} 个群广播…")
            var okCount = 0
            groups.forEach { g ->
                val gid = g["groupOpenid"] as? String ?: return@forEach
                val at = api.getAccessToken(bot)
                if (!at.isNullOrBlank() && api.sendGroupMessage(bot, at, gid, content, null)) okCount++
            }
            send("✅ 群发完成：成功 $okCount/${groups.size} 个群")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "broadcast", "群发到 $okCount/${groups.size} 群", System.currentTimeMillis() - t0)
            return
        }
        if (t.equals("创建终端", true) || t.startsWith("创建终端 ", true)) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 3) { send("⛔ 终端操控需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
            val label = t.removePrefix("创建终端").trim().ifBlank { "QQ终端-" + userOpenid.take(6) }
            val s = com.qitong.gateway.http.TerminalManager.create(label)
            send("✅ 终端创建成功！\n📛 会话: ${s.label}\n🆔 ID: ${s.id}\n\n发送「终端 $s.id 命令」即可执行（如：终端 $s.id ls -la）\nWeb后台「侧边栏 → 终端」也能看到并操作它")
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "terminal", "创建终端 ${s.id}", System.currentTimeMillis() - t0)
            return
if (t.startsWith("终端 ", true) || t.startsWith("执行 ", true) || t.startsWith("运行 ", true)) {
            val qqUser = db.getQqUser(userOpenid)
            val perm = (qqUser?.get("permLevel") as? Number)?.toInt() ?: 1
            if (perm < 3) { send("⛔ 终端操控需要管理级权限(3级)，您当前为 ${permLabel(perm)}"); return }
            var rest = t.substringAfter(" ").trim()
            if (rest.isBlank()) { send("⚠️ 语法：终端 <命令>（用最近会话）或 终端 <会话ID> <命令>；先发「创建终端」创建会话"); return }
            var targetId: String? = null
            // 若第一个词是已有会话ID，则在该会话执行
            val first = rest.substringBefore(" ").trim()
            if (first.startsWith("term-") && com.qitong.gateway.http.TerminalManager.get(first) != null) {
                targetId = first
                rest = rest.substringAfter(" ").trim()
            }
            if (rest.isBlank()) { send("⚠️ 请提供要执行的命令"); return }
            if (rest.length > 500) { send("⚠️ 命令太长（限500字符）"); return }
            val dangerous = listOf("rm -rf /", "mkfs", "dd if=", "shutdown", "reboot", ":(){", "format", "fdisk")
            if (dangerous.any { rest.contains(it) }) { send("⛔ 危险命令已拦截"); return }
            // 无指定会话：自动创建/复用最近一次
            if (targetId == null) {
                val sessions = com.qitong.gateway.http.TerminalManager.list()
                val mine = sessions.firstOrNull()
                if (mine == null) {
                    val s = com.qitong.gateway.http.TerminalManager.create("QQ终端-" + userOpenid.take(6))
                    targetId = s.id
                } else targetId = mine.id
            }
            val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(targetId!!, rest)
            if (!ok) { send("⚠️ $out"); return }
            send("🖥 [${targetId}] 终端执行：\n$rest\n\n" + out)
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "shell", "[$targetId] $rest → ${out.take(60)}", System.currentTimeMillis() - t0)
            return
        }
        }

        // 1) 插件指令匹配
        val cmd = matchCommand(text)
        if (cmd != null) {
            if (onCooldown(userOpenid, (cmd["cooldown"] as? Number)?.toInt() ?: 5)) return
            val reply = when (cmd["action"]) {
                "http" -> httpGet(cmd["content"] as String)
                "ai" -> askModel(bot, key, "${cmd["content"]} $text", userOpenid, groupOpenid)
                // ★ 插件强化：支持终端命令/网关技能/工作流/AI画图
                "terminal" -> runTerminal(cmd["content"] as String)
                "skill" -> runSkillCode(cmd["content"] as String, text, userOpenid)
                "workflow" -> runWorkflowByName(cmd["content"] as String, text)
                "image" -> runImageGen(cmd["content"] as String, text)
                else -> cmd["content"] as String
            }
            if (!reply.isNullOrBlank()) {
                send(reply)
                lastReplyTs[userOpenid] = System.currentTimeMillis()
            }
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "command",
                "命中[${cmd["trigger"]}] -> $text", System.currentTimeMillis() - t0)
            return
        }

        // 1.5) ★ 上传的插件包（zip 安装的游戏/功能插件）：菜单 + 命令分发
        val pluginHit = matchPlugin(text, userOpenid)
        if (pluginHit != null) {
            val (pluginName, output) = pluginHit
            smartSend(output, true)
            lastReplyTs[userOpenid] = System.currentTimeMillis()
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "plugin", "[$pluginName] $text", System.currentTimeMillis() - t0)
            return
        }

        // 2) 大模型对话（人格系统 qtai-sj：需 permLevel>=1 才允许；禁止=0 不响应）
        // ★ 按群取用户（群隔离）：群内用群记录，私聊 group 为空
        val u = db.getQqUserByGroup(userOpenid, groupOpenid) ?: db.getQqUser(userOpenid)
        val perm = (u?.get("permLevel") as? Number)?.toInt() ?: 1
        if (perm <= 0) { send("⛔ 您已被禁止使用机器人，请联系管理员"); return }
        if (u != null && !(u["aiEnabled"] as Boolean)) return
        val cfg = if (groupOpenid.isNotBlank()) db.getQqGroupConfig(groupOpenid) else null
        if (cfg != null && !(cfg["aiEnabled"] as Boolean)) return
        // ★ v1.184 管道预检：限流 Stage 真正接管 QQ（绑定用户按配额检查；管理员不限）+ 白名单 Stage（可配开启）
        val gateBlocked = com.qitong.gateway.pipeline.PipelineGate.precheck(
            "qq", db.getQqBoundUser(userOpenid)?.id ?: 0L, userOpenid, perm >= 3, text, db
        )
        if (gateBlocked != null) {
            send(gateBlocked)
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "gate", gateBlocked.take(80), System.currentTimeMillis() - t0)
            return
        }
        // ★ v1.181 修复「QQ 不接话/不自然」：移除 AI 路径的全局 3 秒静默冷却（不同消息会被静默吞掉、无任何回复）
        //   微信无此冷却所以连续对话自然；现在改为「仅同内容防刷屏」——3 秒内相同内容拦截，不同消息立即并发处理（v1.166 并发池）
        if (onCooldown(userOpenid, 3) && lastReplyText[userOpenid] == text) {
            System.out.println("[QQBot] ${bot.appid} 同内容防刷屏拦截（3s内重复）: $text")
            return
        }
        lastReplyText[userOpenid] = text

        // ★ v1.130 真思考模式：不再预先推假的「思考中」，改为真实进展推送（askModel 内有调用才推💭/🔧/✅）
        // ★ v62 模型失败重试2次（避免「处理失败」——askModel 返回 null 时重试）
        var reply: String? = null
        for (attempt in 1..3) {
            reply = askModel(bot, key, text, userOpenid, groupOpenid, smartSend)
            if (reply != null) break
            if (attempt < 3) Thread.sleep(1000L * attempt)
        }
        if (!reply.isNullOrBlank()) {
            // ★ v1.218 修复「空壳回复推给用户」：askModel 收尾失败兜底的空壳占位（✅已完成/结果已实时推送）不给用户
            //   过程已实时推送过（用户已看到工具结果），空壳再发=一条无内容消息（用户 354/409 实锤案例）
            val isEmptyShell = reply.contains("✅ 已完成以上任务") || reply.contains("✅ 已完成，结果已实时推送") || reply.length <= 2
            if (!isEmptyShell) {
                smartSend(reply, true)
                lastReplyTs[userOpenid] = System.currentTimeMillis()
            } else {
                // 空壳不发，但如果是纯聊天无工具场景返回了极短内容，也兜底给个状态（避免静默）
                System.out.println("[QQBot] 拦截空壳回复（$reply）→ 不推给用户，过程结果已实时推送")
            }
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "ai", reply, System.currentTimeMillis() - t0)
        } else {
            // ★ v57 兜底：模型无回复也给提示，绝不静默
            smartSend("⚠️ 抱歉，我这边处理失败了，请再试一次或换个说法。", true)
            db.addQqLog(bot.appid, groupOpenid, userOpenid, "error", "模型无回复 → 兜底提示", System.currentTimeMillis() - t0)
        }
    }

    private fun onCooldown(userOpenid: String, seconds: Int): Boolean {
        val last = lastReplyTs[userOpenid] ?: 0L
        return System.currentTimeMillis() - last < seconds * 1000L
    }

    /** ★ v1.166 判断模型是否表达「继续」意图（说继续查/接着弄/下一步 但没输出调用标签 → 引导继续执行，自主 Agent 式不半途而废）
 *  ★ v1.191 扩展：模型表达做事意图（抓取/查看/查找/搜索/读取/检查/确认/重新/试一下 等）但没输出工具标签，
 *    同样引导输出真标签继续干活，绝不"说了不做"就 break 放弃 */
    /** v1.259 工具失败识别：结果以失败标记开头或含明确失败词，禁止当成功交付 */
    private fun isToolFailure(r: String): Boolean {
        val t = r.trim()
        return t.startsWith("❌") || t.startsWith("⚠️") || t.startsWith("⛔") ||
            t.contains("执行异常") || t.contains("没有可用模型") || t.contains("不存在或未启用") ||
            t.contains("失败") || t.contains("未启用") || t.contains("参数错误") || t.contains("语法：")
    }

    /** v1.259 最终答复兜底：失败必须承认，承诺必须换成真实工具摘要 */
    private fun finalizeText(text: String, executed: Boolean, failed: Boolean, error: String, summary: String, lastResult: String = ""): String {
        val cleaned = cleanFunctionTags(text).trim()
        if (failed) {
            val admits = cleaned.contains("失败") || cleaned.contains("没成") || cleaned.contains("未成功") ||
                cleaned.contains("没成功") || cleaned.contains("❌") || cleaned.contains("无法") || cleaned.contains("没有可用")
            if (!admits) {
                val err = cleanFunctionTags(error).trim().take(260)
                return "⚠️ 这一步没成，我不糊弄你：\n${err.ifBlank { "工具返回失败" }}\n\n要我换个方式再试一次，直接说。"
            }
        }
        if (executed && lastResult.isNotBlank()) {
            val real = cleanFunctionTags(lastResult).trim().take(1800)
            // 最终答复里没有真实结果的关键内容（例如只问时间却一个数字都没有）→ 直接把真实结果作为答复
            val key = real.replace(Regex("[\\p{Punct}\\s]"), "").take(10)
            val hasKey = key.isNotBlank() && cleaned.replace(Regex("[\\p{Punct}\\s]"), "").contains(key)
            val hasDigits = Regex("[0-9]").containsMatchIn(real)
            val textDigits = Regex("[0-9]").containsMatchIn(cleaned)
            val looksEmpty = cleaned.isBlank() || isPromiseOnly(cleaned) || cleaned.length < 18
            if (looksEmpty || !hasKey || (hasDigits && !textDigits)) return real
        }
        if (executed && (cleaned.isBlank() || isPromiseOnly(cleaned))) {
            val real = cleanFunctionTags(summary).trim().take(1800)
            if (real.isNotBlank()) return real
        }
        return cleaned
    }

    private fun continueIntent(text: String): Boolean = text.contains("继续", true) ||
        text.contains("接着", true) || text.contains("再查", true) || text.contains("下一步", true) ||
        text.contains("让我", true) || text.contains("我去", true) || text.contains("我来", true) ||
        text.contains("再确认", true) || text.contains("继续处理", true) || text.contains("继续执行", true) ||
        text.contains("还有", true) || text.contains("进一步", true) || text.contains("接下来", true) ||
        text.contains("稍等", true) || text.contains("等我", true) ||
        // ★ v1.191 做事意图动作词：说了要干活就必须真调用，不能光说
        text.contains("抓取", true) || text.contains("爬取", true) || text.contains("打开网站", true) ||
        text.contains("查看", true) || text.contains("查找", true) || text.contains("搜索", true) ||
        text.contains("查询", true) || text.contains("读取", true) || text.contains("浏览", true) ||
        text.contains("检查", true) || text.contains("确认一下", true) || text.contains("看看", true) ||
        text.contains("重新", true) || text.contains("试一下", true) || text.contains("测试一下", true) ||
        text.contains("访问", true) || text.contains("拉取", true) || text.contains("获取", true) ||
        text.contains("执行", true) || text.contains("跑一下", true) || text.contains("调用", true) ||
        text.contains("需要查", true) || text.contains("查一下", true) || text.contains("看下", true) ||
        text.contains("我看", true) || text.contains("我去", true) || text.contains("我试", true) ||
        text.contains("我查", true) || text.contains("来弄", true) || text.contains("搞定", true)

    /**
     * ★ v1.218 承诺话术检测：模型只输出「我帮你/我看一下/帮你查/我这就去查」这类承诺
     * 但没有真输出工具调用标签的行为 = 「说了要做 → 没做」→ 必须强制兜底真执行。
     * 返回 true 表示该回复是空承诺（需要派子Agent真执行用户原话）。
     */
    private fun isPromiseOnly(text: String): Boolean {
        // ★ v1.218 修复：原「长度>60 直接放行」漏掉长承诺话术（如「哎，你别急，我这就再帮你仔细看一遍后台…稍等哈，我马上查！」71字）
        //   现在先剥语气词/过度语，再取前 60 字判断承诺特征；只要无结果特征且表达「要去做/稍等/马上」就判为承诺 → 兜底真执行
        var t = text.trim()
            .removePrefix("哎").removePrefix("哎哟").removePrefix("嗯").removePrefix("好的").removePrefix("好嘞")
            .removePrefix("别急").removePrefix("稍等").removePrefix("emm").removePrefix("emmm").removePrefix("哈")
            .replace(Regex("[，。！？!?~～、\n]+"), " ").trim()
        val core = t.take(60)
        val promise = core.startsWith("我帮你", true) || core.startsWith("我帮您", true) ||
            core.startsWith("我看一下", true) || core.startsWith("我看下", true) || core.startsWith("我看看", true) ||
            core.startsWith("我这就", true) || core.startsWith("我马上", true) || core.startsWith("我去查", true) ||
            core.startsWith("我来查", true) || core.startsWith("我来看看", true) || core.startsWith("我查一下", true) ||
            core.startsWith("我处理一下", true) || core.startsWith("帮你查", true) || core.startsWith("帮你看看", true) ||
            core.startsWith("帮你处理", true) || core.startsWith("请稍等", true) || core.startsWith("稍等一下", true) ||
            core.startsWith("等我一下", true) || core.startsWith("好的我看看", true) || core.startsWith("让我看看", true) ||
            core.contains("我再", true) && (core.contains("看一遍", true) || core.contains("仔细", true) || core.contains("帮你", true) || core.contains("查一下", true))
        if (!promise) return false
        // 排除确实已给出结果的情况（含数字/链接/✅/结果/换行多的正文）
        if (t.contains("✅") || t.contains("结果") || t.contains("已") && t.contains("完成") ||
            t.contains("http") || Regex("[0-9]").containsMatchIn(t) || t.contains("：") || t.contains(":") ||
            t.contains("\n\n")) return false
        return true
    }

    /** ★ v1.218 承诺闭环兜底：把用户原话派子Agent真执行，结果必达（不再放行空承诺） */
    private fun promiseFallback(userText: String, userOpenid: String, groupOpenid: String, effUserId: Long, channel: String, smartSend: (String, Boolean) -> Boolean): String {
        smartSend("⏳ 我这就去处理，稍等片刻…", false)
        val task = "用户请求：$userText\n请自主拆解并用网关沙盒工具真实执行，干完输出完整结果（含关键数据）。"
        val result = com.qitong.gateway.sandbox.SubAgentEngine.runSync(db, effUserId, channel, "$channel:$userOpenid:$groupOpenid", task, "qtai-sj", 45_000L)
        return if (result.isBlank() || result.startsWith("❌") || result.startsWith("⛔") || result.startsWith("⏱️")) result
        else "✅ 任务完成：\n$result"
    }

    /** ★ v1.218 群聊自由插话决策：非@消息是否参与讨论（自主式群聊参与）。
     * 返回 true = 机器人应插话。开启条件：平台设置 qq.groupJoin=true 且该群 ai_enabled。
     * 触发策略：①消息含机器人名/@意向词 ②求助/提问关键词（帮/查/谁/怎么/如何/有没有/知道吗/大家觉得 等）③概率闲聊参与 */
    private fun shouldJoinGroupChat(text: String, groupOpenid: String): Boolean {
        // 平台总开关（默认关，需要用户在机器人设置里开启「群聊自动参与」）
        val enabled = (db.getPlatformSettings("qq")["groupJoin"] as? Boolean) ?: false
        if (!enabled) return false
        // 群级 AI 开关（关了不参与）
        val cfg = db.getQqGroupConfig(groupOpenid)
        if (cfg != null && (cfg["aiEnabled"] != true)) return false
        // 1) 提到机器人（名字/昵称）→ 必回应
        val t = text.lowercase()
        val botMention = t.contains("机器人", true) || t.contains("小桐", true) || t.contains("綦桐", true) ||
            t.contains("ai", true) || t.contains("助手", true) || botNames.any { t.contains(it, true) }
        if (botMention) return true
        // 2) 求助/提问意图（群里有人问问题=机器人擅长领域）
        val ask = t.contains("帮我", true) || t.contains("帮帮", true) || t.contains("查一下", true) ||
            t.contains("谁知道", true) || t.contains("怎么", true) || t.contains("如何", true) ||
            t.contains("有没有", true) || t.contains("知道吗", true) || t.contains("大家觉得", true) ||
            t.contains("什么", true) || t.contains("哪里", true) || t.contains("哪个好", true) ||
            t.contains("有人", true) || t.contains("请问", true) || t.contains("求解", true) ||
            t.contains("求助", true) || t.contains("不懂", true) || t.contains("帮忙", true) ||
            t.contains("推荐", true) || t.contains("介绍", true) || t.contains("分析", true) ||
            t.contains("咋样", true) || t.contains("怎么样", true)
        if (ask) return true
        // 3) 低概率参与闲聊（避免刷屏：默认 8% 概率偶尔插话，酷一点）
        val joinProb = (db.getConfig("qq_group_join_prob", "8").toIntOrNull() ?: 8).coerceIn(0, 100)
        return if (joinProb > 0) (0 until 100).random() < joinProb else false
    }

    /** ★ v1.218 QQ 机器人自定义名称列表（群聊提到这些名字触发回应） */
    private val botNames: List<String> by lazy { listOf("小助手", "小ai", "网关", "助理") }

    /** ★ v1.218 万能表情包：内置表情包池，按关键词挑一句发（好玩、活跃群气氛）
     *  走 QQ 官方文本表情 [face:N] + emoji 组合（比图片素材接口稳，全端可见）
     */
    fun buildSticker(kw: String): String {
        val k = kw.trim().lowercase()
        // 表情包池：关键词 -> 表情组合文本（QQ 通用 face 编码 + emoji）
        val pool = listOf(
            "大笑" to "[face:182][face:182][face:182]",
            "笑哭" to "[face:187] 哈哈哈哈笑死我了",
            "无语" to "[face:12] 这波操作我看不懂",
            "震惊" to "[face:178] 卧槽？？？",
            "点赞" to "[face:76][face:76][face:76] 给你点个赞！",
            "加油" to "[face:175][face:175] 加油加油！你是最棒的！",
            "比心" to "[face:177] 比心~ ❤️",
            "可爱" to "[face:178] 可爱死了！[face:192]",
            "生气" to "[face:230] 哼！生气了！",
            "可怜" to "[face:185] 呜呜呜好可怜",
            "庆祝" to "[face:206][face:206] 🎉🎉 庆祝一下！",
            "晚安" to "[face:154] 晚安~ 做个好梦 🌙",
            "早上好" to "[face:173] 早安！今天也要元气满满哦 ☀️",
            "666" to "[face:182] 6！6！6！[face:187]",
            "牛" to "[face:76] 太牛了！牛哇牛哇！",
            "棒" to "[face:76][face:76] 真棒！给你点赞！",
            "好运" to "[face:89] 好运连连！✨",
            "欢迎" to "[face:207] 欢迎欢迎！热烈欢迎！🎊",
            "再见" to "[face:107] 拜拜~ 下次见！👋",
            "摸鱼" to "[face:187] 摸鱼一时爽，一直摸一直爽！🐟",
            "咸鱼" to "[face:187] 咸鱼本鱼！不想努力了！",
            "摆烂" to "[face:12] 摆了摆了，开摆！",
            "躺平" to "[face:154] 躺平是最舒服的姿势～",
            "干饭" to "[face:96] 干饭人干饭魂！🍚",
            "困" to "[face:168] 好困啊……谁来救救我",
            "流泪" to "[face:184] 哭唧唧……",
            "尴尬" to "[face:162] 好尴尬啊……",
            "晕" to "[face:245] 我晕了……",
            "ok" to "[face:101][face:101] OKOK 没问题！",
            "冲" to "[face:175] 冲鸭！！冲冲冲！🚀",
            "摸头" to "[face:190] 摸摸头，不哭不哭",
            "哈哈" to "[face:182][face:187] 哈哈哈哈哈哈",
            "嘿嘿" to "[face:181] 嘿嘿嘿~",
            "哇" to "[face:205] 哇塞！！[face:192]"
        )
        val hit = if (k.isNotBlank()) pool.firstOrNull { (tag, _) -> tag == k || k.contains(tag, true) || tag.contains(k, true) }
        else null
        return if (hit != null) hit.second else (pool.random().second + "\n（发「表情包 关键词」可以指定，如：表情包 点赞）")
    }

    /** ★ v1.71 大消息分段：超 maxLen 按行切段（QQ 长消息不丢） */
    private fun splitText(text: String, maxLen: Int = 1800): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val result = mutableListOf<String>()
        val lines = text.lines()
        val cur = StringBuilder()
        for (line in lines) {
            if (cur.length + line.length + 1 > maxLen && cur.isNotEmpty()) {
                result.add(cur.toString())
                cur.clear()
            }
            cur.append(line).append("\n")
            if (cur.length > maxLen) {
                // 单行超长：硬切，保留剩余尾巴继续处理（v1.133 修复：原来 clear 丢尾巴导致长文截断）
                var seg = cur.toString()
                while (seg.length > maxLen) {
                    result.add(seg.take(maxLen))
                    seg = seg.substring(maxLen)
                }
                cur.clear()
                cur.append(seg)
            }
        }
        if (cur.isNotEmpty()) result.add(cur.toString())
        return result.filter { it.isNotBlank() }.ifEmpty { listOf(text) }
    }

    /** ★ v73 微信通道复用：网关技能匹配（public 暴露） */
    fun matchGatewaySkillPublic(text: String): Pair<String, String>? = matchGatewaySkill(text)

    /** ★ v73 微信通道复用：文字游戏（public 暴露） */
    fun handleGamePublic(userOpenid: String, text: String): String? = handleGame(userOpenid, text)

    /** ★ v73 微信通道复用：插件匹配（public 暴露） */
    fun matchPluginPublic(text: String, userOpenid: String): Pair<String, String>? = matchPlugin(text, userOpenid)

    /** 内置指令匹配。 */
    private fun matchBuiltin(text: String, groupOpenid: String): Pair<String, String>? {
        val t = text.trim()
        if (t.equals("签到", true) || t.equals("打卡", true)) return "sign" to t
        if (t.equals("我的积分", true) || t.equals("积分", true)) return "points" to t
        if (t.startsWith("改我名字", true) || t.startsWith("修改备注", true) || t.startsWith("改备注", true)) return "rename" to t.substringAfter(" ").trim()
        // ★ v52 绑定码登录：网页个人中心生成 6 位码，群里发「绑定码 xxxx」即可绑定（无需私聊）
        if (t.startsWith("绑定码", true)) return "bind_code" to t.substringAfter(" ").trim()
        // ★ v50 QQ 远程登录绑定：私发账号密码绑定网关账号，绑定后获得该账号权限/可查
        if (t.startsWith("绑定账号", true) || t.startsWith("绑定", true) && t.length > 3) return "bind" to t.substringAfter(" ").trim()
        if (t.equals("我的账号", true) || t.equals("账号信息", true)) return "my_account" to t
        if (t.equals("退出账号", true) || t.equals("解绑", true) || t.equals("退出登录", true)) return "unbind" to t
        // ★ v1.113 人格切换：发「切换人格 助手/程序员/知心姐姐/翻译官/默认」等即可切换 qtai-sj 角色卡
        if (t.startsWith("切换人格", true) || t.startsWith("人格切换", true) || t.startsWith("设置人格", true)) return "persona_switch" to t.substringAfter(" ").trim()
        if (t.equals("查看人格", true) || t.equals("我的人格", true) || t.equals("人格", true)) return "persona_show" to t
        // ★ v1.218 万能表情包：发「表情包/发个表情/来张图 关键词」→ 服务器表情包池随机一张（好玩）
        if (t.startsWith("表情包", true) || t.startsWith("发个表情", true) || t.startsWith("来张表情", true) ||
            t.startsWith("来个表情", true) || t.equals("表情", true) || t.startsWith("发图", true)) return "sticker" to t.substringAfter(" ").trim()
        // ★ v1.114 功能快捷面板：发「功能」看全部快捷指令
        if (t.equals("功能", true) || t.equals("功能菜单", true) || t.equals("快捷指令", true) || t.equals("帮助", true) || t.equals("怎么用", true)) return "features" to t
        // ★ v1.118 技能自管理：添加技能 / 删除技能 / 我的技能 / 停用技能
        if (t.startsWith("添加技能", true) || t.startsWith("学习技能", true) || t.startsWith("新建技能", true)) return "skill_add" to t.substringAfter(" ").trim()
        if (t.startsWith("删除技能", true) || t.startsWith("移除技能", true)) return "skill_del" to t.substringAfter(" ").trim()
        if (t.startsWith("停用技能", true) || t.startsWith("启用技能", true)) return "skill_toggle" to t.substringAfter(" ").trim()
        if (t.equals("我的技能", true) || t.equals("技能列表", true) || t.equals("查看技能", true)) return "skill_my" to t
        if (t.equals("切换卡片", true) || t.equals("卡片模式", true)) return "card_on" to t
        if (t.equals("切换文本", true) || t.equals("文本模式", true) || t.equals("切换文字", true)) return "card_off" to t
        // 群里改当前群备注/群名（管理员3+）
        if (t.startsWith("修改群备注", true) || t.startsWith("修改群名", true) || t.startsWith("改群名", true) || t.startsWith("改群备注", true)) return "group_note" to t.substringAfter(" ").trim()
        if (groupOpenid.isNotBlank()) {
            if (t.equals("全员禁言", true)) return "mute_on" to t
            if (t.equals("解除全员禁言", true) || t.equals("取消全员禁言", true)) return "mute_off" to t
            if (t.startsWith("群成员", true) || t.startsWith("成员列表", true)) return "members" to t
            if (t.startsWith("踢", true) || t.startsWith("踢出", true)) return "kick" to t.substringAfter(" ").trim()
        }
        return null
    }

    /** 网关技能指令匹配（对齐原APP技能：查状态/排行/模型/启停/切换等；返回 技能编码+参数） */
    private fun matchGatewaySkill(text: String): Pair<String, String>? {
        val t = text.trim()
        if (t.isBlank()) return null
        // 查官网状态 / 网关状态
        if (t.startsWith("查状态", true) || t.equals("网关状态", true) || t.startsWith("状态", true) && t.length <= 6) return "600001" to ""
        // 查排行榜 / 测速排行
        if (t.contains("排行", true) || t.contains("排行榜", true) || t.startsWith("测速排行", true)) return "600002" to ""
        // 查活跃模型 / 当前模型
        if (t.contains("活跃模型", true) || t.contains("当前模型", true)) return "600003" to ""
        // 查流量 / 用量
        if (t.contains("流量", true) || t.contains("用量", true) || t.contains("上行", true)) return "600004" to ""
        // 查余额：查余额 用户名
        if (t.startsWith("查余额", true) || t.startsWith("查余额 ", true)) return "600009" to t.substringAfter("余额").trim()
        // 充值：充值 用户名 金额
        if (t.startsWith("充值 ", true) || t.startsWith("给 ", true) && t.contains("充值", true)) {
            return "900020" to t.substringAfter("充值").trim().ifBlank { t.substringAfter("给 ").trim() }
        }
        // 查服务商
        if (t.contains("服务商", true) && (t.contains("查", true) || t.contains("列", true) || t.length <= 5)) return "600007" to ""
        // 查模型列表
        if (t.contains("模型列表", true) || t.equals("模型", true)) return "600008" to ""
        // 切换模型：切换模型 xxx
        if (t.startsWith("切换", true) || t.startsWith("切到", true) || t.startsWith("用", true)) {
            val p = t.substringAfter(" ").trim().ifBlank { "" }
            return "200001" to p
        }
        // 启停：启动网关 / 停止网关
        if (t.equals("启动网关", true) || t.equals("开启网关", true)) return "300004" to ""
        if (t.equals("停止网关", true) || t.equals("关闭网关", true)) return "300005" to ""
        // 故障转移开关
        if (t.contains("开启故障", true) || t.contains("打开故障", true)) return "300001" to ""
        if (t.contains("关闭故障", true) || t.contains("关闭转移", true)) return "300002" to ""
        // 启用/禁用模型
        if (t.startsWith("启用模型", true) || t.startsWith("启用 ", true)) return "800003" to t.substringAfter(" ").trim()
        if (t.startsWith("禁用模型", true) || t.startsWith("禁用 ", true)) return "800004" to t.substringAfter(" ").trim()
        return null
    }

    private fun permLabel(level: Int): String = when (level) {
        0 -> "禁止"
        1 -> "查询"
        2 -> "操作"
        3 -> "管理"
        4 -> "全部"
        else -> "未知"
    }

    private fun needLabel(need: Int): String = when (need) {
        1 -> "查询(1级)"
        2 -> "操作(2级)"
        3 -> "管理(3级)"
        else -> "操作"
    }

    /** 插件动作：终端命令（需管理级3+） */
    private fun runTerminal(content: String): String {
        val cmd = content.trim().ifBlank { "ls" }
        val s = com.qitong.gateway.http.TerminalManager.create("QQ插件终端")
        val (ok, out) = com.qitong.gateway.http.TerminalManager.exec(s.id, cmd)
        com.qitong.gateway.http.TerminalManager.close(s.id)
        return if (ok) "🖥 $cmd\n\n$out".take(900) else "⚠️ $out"
    }

    /** 插件动作：网关技能编码（如 600001=查状态） */
    private fun runSkillCode(content: String, text: String, userOpenid: String = ""): String {
        val code = content.trim().substringBefore(" ").ifBlank { return "⚠️ 未配置技能编码" }
        val param = text.substringAfter(" ").trim()
        // ★ v53 绑定账号 userId：插件技能执行用绑定账号身份
        val skillUserId = if (userOpenid.isNotBlank()) db.getQqBoundUser(userOpenid)?.id ?: 0L else 0L
        val result = kotlinx.coroutines.runBlocking {
            com.qitong.gateway.http.SkillExecutor.execute(db, code, param, skillUserId)
        }
        return result
    }

    /** 插件动作：执行工作流（按名称） */
    private fun runWorkflowByName(content: String, text: String): String {
        val name = content.trim().ifBlank { return "⚠️ 未配置工作流名称" }
        val wf = try { db.getWorkflows(0).firstOrNull { (it["name"] as? String) == name || (it["name"] as? String)?.contains(name, true) == true } } catch (e: Exception) { null }
            ?: return "⚠️ 工作流「$name」不存在"
        val stepsJson = try { org.json.JSONArray(wf["steps"] as? String ?: "[]") } catch (e: Exception) { org.json.JSONArray() }
        val sb = StringBuilder("⚙️ 工作流「${wf["name"]}」执行：\n")
        for (i in 0 until stepsJson.length()) {
            val st = stepsJson.getJSONObject(i)
            val r = com.qitong.gateway.http.WorkflowEngine.runStep(db, st.optString("type", "reply"), st.optString("content", ""))
            sb.append("${i + 1}. ${st.optString("type", "reply")}: $r\n")
        }
        return sb.toString().take(900)
    }

    /** 插件动作：AI 画图（调用网关画图模型 /v1/images/generations） */
    private fun runImageGen(content: String, text: String): String {
        val prompt = if (content.isNotBlank()) "$content $text" else text
        return try {
            val req = okhttp3.Request.Builder()
                .url("http://127.0.0.1:$gatewayPort/v1/images/generations")
                .addHeader("Content-Type", "application/json")
                .post("{\"model\":\"\",\"prompt\":${org.json.JSONObject.quote(prompt)},\"n\":1}".toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) "🎨 画图失败（HTTP ${resp.code}）"
                else {
                    val b64 = org.json.JSONObject(body).optJSONArray("data")?.optJSONObject(0)?.optString("b64_json")
                    if (b64.isNullOrBlank()) "🎨 画图完成，但未返回图片（模型可能不支持）"
                    else "🎨 画图成功（b64 图片 ${b64.length / 1024}KB，可在管理后台查看）"
                }
            }
        } catch (e: Exception) { "🎨 画图失败：${e.message}" }
    }

    /** 上传的插件包分发："菜单"显示已装插件菜单；其他文本匹配插件内命令（读插件目录 txt 脚本） */
    private fun matchPlugin(text: String, userOpenid: String): Pair<String, String>? {
        val t = text.trim()
        if (t.isBlank()) return null
        val dataDir = System.getenv("DATA_DIR") ?: "/data/qitong"
        // "菜单" → 列出所有已装插件
        if (t.equals("菜单", true) || t.equals("插件菜单", true)) {
            val plugins = db.getQqPlugins().filter { (it["enabled"] as? Boolean) != false }
            if (plugins.isEmpty()) return "插件菜单" to "📦 暂无已安装插件。管理员可在 QQ管理→插件 tab 上传压缩包安装。"
            val sb = StringBuilder("📦 已安装插件（${plugins.size}个）：\n")
            plugins.forEach { p ->
                sb.append("▪ ${p["name"]} v${p["version"]}\n")
                val menu = p["menu"] as? String
                if (!menu.isNullOrBlank()) sb.append("   ${menu}\n")
            }
            return "插件菜单" to sb.toString().take(900)
        }
        // 匹配插件目录下的脚本文件（txt 命令脚本）
        val pluginDirs = java.io.File(dataDir, "plugins").listFiles() ?: return null
        for (dir in pluginDirs) {
            if (!dir.isDirectory) continue
            val pluginName = dir.name
            // 读 plugin.json/描述（若有）
            val scriptDir = java.io.File(dir, "游戏")
            val files = if (scriptDir.exists()) scriptDir.listFiles() else dir.listFiles()
            files ?: continue
            // 匹配：命令前缀 = 文件名（去扩展名）
            for (f in files) {
                val base = f.name.substringBeforeLast(".").trim()
                if (base.isBlank() || !f.name.endsWith(".txt")) continue
                if (t.startsWith(base, true) || t.equals(base, true) || t.contains(base, true) && t.length <= base.length + 2) {
                    // 读取脚本内容，随机选一行回复（支持 $变量$ 占位符简单替换；GBK 旧脚本双编码回退）
                    val gbk = java.nio.charset.Charset.forName("GBK")
                    val content = runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("")
                        .ifBlank { runCatching { f.readText(gbk) }.getOrDefault("") }
                    val lines = content.split("\n").filter { it.isNotBlank() && !it.startsWith("//") }
                    if (lines.isEmpty()) continue
                    val line = lines.random()
                    // 变量替换：$XX$/$名字$ 用 openid；$扣除xx$/$奖励xx$/$赞xx$/$贬xx$ 等旧平台变量保留语义去符号；
                    // 行首 "$变量$：" 前缀剥离
                    var out = line
                        .replace("\$XX\$", userOpenid.take(4))
                        .replace("\$名字\$", userOpenid.take(6))
                        .replace(Regex("\\$([^$]{1,12})\\$"), "「$1」")
                        .trim()
                    // 行首孤立 "「xxx」：" 前缀去掉（如 「扣除3000」：）
                    out = out.replace(Regex("^「[^」]{1,12}」[：:]\\s*"), "")
                    out = out.take(500)
                    return pluginName to "【$pluginName·$base】\n$out"
                }
            }
        }
        return null
    }

    /** 按优先级匹配一条启用指令。 */
    private fun matchCommand(text: String): Map<String, Any?>? {
        val cmds = db.getEnabledQqCommands()
        for (c in cmds) {
            val trigger = c["trigger"] as? String ?: continue
            if (trigger.isBlank()) continue
            val hit = when (c["matchType"]) {
                "contains" -> text.contains(trigger, ignoreCase = true)
                "regex" -> runCatching { Regex(trigger, RegexOption.IGNORE_CASE).containsMatchIn(text) }.getOrDefault(false)
                else -> text.equals(trigger, ignoreCase = true)
            }
            if (hit) return c
        }
        return null
    }

    private fun stripAt(raw: String): String {
        if (raw.startsWith("@")) {
            val sp = raw.indexOf(' ')
            return if (sp >= 0) raw.substring(sp + 1) else ""
        }
        return raw
    }

    private fun httpGet(url: String): String? {
        return try {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                r.body?.string()?.trim()?.take(500)
            }
        } catch (e: Exception) { null }
    }

    /** 沙盒终端执行（容器内 shell，10 秒超时，输出截断） */
    private fun runShell(cmd: String): String {
        return try {
            val proc = ProcessBuilder("/bin/sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            if (!proc.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                return "⚠️ 命令超时（10秒）已终止\n$out".take(800)
            }
            out.ifBlank { "(无输出)" }.take(800)
        } catch (e: Exception) {
            "❌ 执行失败：${e.message}".take(800)
        }
    }

    /** 调本机网关大模型，带每用户独立上下文与人设覆盖。 */
    /** 清洗回复里的函数调用标签（[[沙盒:...]]、<dots_function_call>、<function_call>、<invoke>、<parameter>），保留文本部分 */
    // ★ v1.169 委托统一清洗器：SandboxEngine.cleanCallTags 在原逻辑基础上增加「自然语言调用描述」清洗
    //   （「正在调用 fn()」「调用 fn()」等——v1.169 前格式9 误命中重灾区），三渠道行为完全一致
    private fun cleanFunctionTags(text: String): String = com.qitong.gateway.sandbox.SandboxEngine.cleanCallTags(text)

    /** ★ v1.257 判定「只说计划没交付」：短、含将来动作词、没有完成/数据标记 */
    private fun looksLikePlanOnly(text: String): Boolean {
        val s = text.trim()
        if (s.isEmpty() || s.length > 260) return false
        if (s.contains("✅") || s.contains("完成") || s.contains("已加") || s.contains("结果")) return false
        val pats = listOf("我先", "我来看看", "先查", "接下来", "下一步", "我准备", "我先查", "我这就", "正在查", "先去查", "然后加", "再查")
        return pats.any { s.contains(it) }
    }

    /** 检测文本是否包含函数调用标签（v55：用于解析不到时判断是否需要清洗） */
    private fun containsFunctionTags(text: String): Boolean {
        val norm = text.replace('＜', '<').replace('＞', '>').replace('｜', '|')
        return norm.contains("dots_function_call") || norm.contains("function_call") ||
            norm.contains("<invoke") || norm.contains("[[沙盒:") || norm.contains("<parameter") || norm.contains("<param ")
    }

    private fun askModel(bot: QqBot, key: String, userText: String, userOpenid: String, groupOpenid: String = "", smartSend: (String, Boolean) -> Boolean = { _, _ -> false }): String? {
        val hist = history.getOrPut(key) { mutableListOf() }
        val msgs = JSONArray()
        // ★ 按群取人设（群隔离兼容：全局用户），群专属提示词优先
        val groupCfg = if (groupOpenid.isNotBlank()) db.getQqGroupConfig(groupOpenid) else null
        val groupPrompt = groupCfg?.get("groupPrompt") as? String
        val userPersona = db.getQqUser(userOpenid)?.get("persona") as? String?
        // ★ v1.166 全部模型走沙盒 Agent（不只 qtai-sj）：无论配的哪个模型，机器人都有工具调度能力（自主 Agent 式）
        val sandboxOn = true
        // ★ v50 绑定账号身份：QQ 用户绑定网关账号后，沙盒调用自动用该账号 userId（权限/余额/用量对齐）
        val boundUser = db.getQqBoundUser(userOpenid)
        val effUserId = boundUser?.id ?: 0L
        val effIsAdmin = (boundUser?.role == "admin" || boundUser?.role == "agent") ||
            ((db.getQqUserByGroup(userOpenid, groupOpenid)?.get("permLevel") as? Number)?.toInt() ?: 1) >= 3
        val isAdmin = effIsAdmin
        // ★ v1.166 追加式组装（对齐微信）：沙盒完整版 + 群提示词 + 用户人格 + 机器人设定 全部保留，不再 when 短路丢人格
        var baseSys = com.qitong.gateway.sandbox.SandboxEngine.SYSTEM_PROMPT
        if (sandboxOn) {
            // 群专属提示词（群聊时按群设定）
            if (!groupPrompt.isNullOrBlank()) {
                baseSys += "\n\n【本群专属设定（必须严格遵守）】\n" + groupPrompt
            }
            // 用户切换的人格（「切换人格 程序员/知心姐姐」等）
            if (!userPersona.isNullOrBlank()) {
                baseSys += "\n\n【你的人格设定（对话时请始终遵循，这决定了你说话的语气和风格）】\n" + userPersona
            }
            // 机器人主人设定
            if (bot.systemPrompt.isNotBlank()) {
                baseSys += "\n\n【机器人主人设定（必须严格遵守）】\n" + bot.systemPrompt
            }
        } else {
            // 非沙盒（兜底）同样追加
            if (!groupPrompt.isNullOrBlank()) baseSys += "\n\n【本群专属设定】\n" + groupPrompt
            if (!userPersona.isNullOrBlank()) baseSys += "\n\n【你的人格设定】\n" + userPersona
            if (bot.systemPrompt.isNotBlank()) baseSys += "\n\n【机器人主人设定】\n" + bot.systemPrompt
        }
        // ★ v1.166 绑定用户人格注入：按绑定账号的 Persona 陪聊（名字/性格/语气/背景），少调工具
        if (effUserId > 0) {
            runCatching {
                val p = db.getPersona(effUserId)
                if (p != null && (p.name.isNotBlank() || p.personality.isNotBlank() || p.tone.isNotBlank() || p.background.isNotBlank())) {
                    val personaPrompt = StringBuilder()
                    personaPrompt.append("\n\n【你的人格设定（陪伴这位用户时请始终遵循，这决定了你说话的语气和风格）】\n")
                    if (p.name.isNotBlank()) personaPrompt.append("你的名字：${p.name}。\n")
                    if (p.age.isNotBlank()) personaPrompt.append("你的年龄设定：${p.age}。\n")
                    if (p.personality.isNotBlank()) personaPrompt.append("你的性格：${p.personality}。\n")
                    if (p.tone.isNotBlank()) personaPrompt.append("你的语气风格：${p.tone}。\n")
                    if (p.background.isNotBlank()) personaPrompt.append("你的背景设定：${p.background}。\n")
                    personaPrompt.append("记住：你是陪这位用户聊天、玩耍、帮忙的智能体。日常闲聊（打招呼/心情/生活/玩笑）时自然用人格回应，不要总想着调用工具；只有用户明确要查询、操作、安排任务时才调用对应工具。")
                    baseSys += personaPrompt.toString()
                }
            }
        }
// ★ v1.168 记忆场景隔离：绑定账号按场景 tag 读（私聊 qq_c2c / 群聊 qq_group:{群}），私聊群里不相串
        var memSection = ""
        if (effUserId > 0) {
            runCatching {
                val memTag = if (groupOpenid.isNotBlank()) "qq_group:$groupOpenid" else "qq_c2c"
                val mems = db.getMemoriesByTag(effUserId, memTag, limit = 8)
                if (mems.isEmpty()) {
                    // 兼容老数据：该场景还没有隔离记忆时，回退读账号全部记忆（不丢历史积累）
                    db.getMemories(effUserId, limit = 8).take(4)
                } else {
                    mems
                }
            }.getOrNull()?.let { mems ->
                if (mems.isNotEmpty()) {
                    memSection += "\n\n【你对这位用户的长期记忆（${if (groupOpenid.isNotBlank()) "本群" else "私聊"}）】\n" + mems.reversed().joinToString("\n") { m ->
                        val ts = m["timestamp"] as? Long ?: 0L
                        val dateStr = if (ts > 0) {
                            try {
                                val sdf = java.text.SimpleDateFormat("MM-dd", java.util.Locale.CHINA)
                                sdf.format(java.util.Date(ts))
                            } catch (_: Exception) { "" }
                        } else ""
                        "- 【历史记忆·" + dateStr + "】" + (m["content"] as? String ?: "")
                    }
                }
            }
            runCatching {
                val summaries = db.getMemorySummariesByTag(effUserId, if (groupOpenid.isNotBlank()) "qq_group:$groupOpenid" else "qq_c2c", 3)
                if (summaries.isNotEmpty()) {
                    val ssb = StringBuilder("\n\n## 📝 历史对话摘要（近期话题总结）\n")
                    summaries.forEach { s -> (s["content"] as? String)?.takeIf { it.isNotBlank() }?.let { ssb.append("  • $it\n") } }
                    if (ssb.length > 10) memSection += ssb.toString()
                }
            }
        } else {
            runCatching {
                // ★ v1.168 未绑定用户按场景隔离读：群聊 qq:{群}:{成员} / 私聊 qq:c2c:{用户}；空时回退老 tag qq:{openid} 兼容
                val unboundTag = if (groupOpenid.isNotBlank()) "qq:$groupOpenid:$userOpenid" else "qq:c2c:$userOpenid"
                var mems = db.getQqBrainMemories(userOpenid, limit = 6, tag = unboundTag)
                if (mems.isEmpty()) mems = db.getQqBrainMemories(userOpenid, limit = 4)
                if (mems.isNotEmpty()) {
                    memSection += "\n\n【你对这位用户的长期记忆（${if (groupOpenid.isNotBlank()) "本群" else "私聊"}）】\n" + mems.reversed().joinToString("\n") { "- " + it }
                }
                val promoted = db.getQqBrainPromoted(userOpenid, minHits = 5, limit = 8)
                if (promoted.isNotEmpty()) {
                    memSection += "\n\n【这位用户的重要信息（高价值记忆）】\n" + promoted.joinToString("\n") { "- " + it }
                }
            }
        }
        // ★ v1.115 群级公共记忆：群内话题公共沉淀，群成员共享上下文（仅群消息注入）
        if (groupOpenid.isNotBlank()) {
            runCatching {
                val gmems = db.getGroupBrainMemories(groupOpenid, limit = 5)
                if (gmems.isNotEmpty()) {
                    memSection += "\n\n【这个群的近期公共记忆（群聊话题，供你记住群里聊过什么）】\n" + gmems.reversed().joinToString("\n") { "- " + it }
                }
            }
        }
        // ★ v1.230 每次问答自动关键词检索记忆（更聪明）：用 userText 里的关键词精准搜历史记忆，
        //   命中与本次话题相关的记忆注入（不只取最近N条）。绑定账号按账号记忆搜，未绑定按 openid 通道搜。
        runCatching {
            val kw = userText.trim().filter { it.isLetterOrDigit() || it == ' ' || it == '，' || it == '。' || it == '？' }
                .replace(Regex("\\s+"), " ").trim().take(30)
            val kwList = kw.split(Regex("[，。？\\s]+")).filter { it.length >= 2 }.distinct()
            val hints = mutableListOf<String>()
            if (effUserId > 0) {
                kwList.forEach { k -> runCatching { db.searchMemories(effUserId, k, limit = 3) }?.getOrNull()?.forEach { hints.add((it["content"] as? String).orEmpty()) } }
            } else {
                // 未绑定用户走 openid 记忆通道的关键词检索（tag 匹配 + LIKE，用 Database public 方法）
                val unboundTag = if (groupOpenid.isNotBlank()) "qq:$groupOpenid:$userOpenid" else "qq:c2c:$userOpenid"
                kwList.forEach { k -> hints.addAll(runCatching { db.searchQqBrainMemories(userOpenid, k, limit = 3, tag = unboundTag) }.getOrDefault(emptyList())) }
            }
            val seen = mutableSetOf<String>()
            hints.filter { it.isNotBlank() }.forEach { c ->
                if (seen.add(c)) {
                    memSection += "\n【相关回忆】" + c.take(80)
                }
            }
        }
        // ★ v1.168 QQ 侧聊天风格自然化（只加在 QQ，不影响已达标的微信）：像朋友一样说话，不机械不端着
        val chatStyle = "\n\n## 🗣️ 聊天风格（QQ 渠道，请像真人朋友一样说话）\n" +
            "1. 【先判断聊天还是任务】打招呼/寒暄/闲聊/心情/玩笑 → 纯聊天，用轻松自然的语气回一句就够，绝不调工具、绝不列功能清单；明确要查/做/安排 → 才动手。\n" +
            "2. 【说人话】用口语和短句，别用书面腔、AI腔（不说「作为AI/请问有什么可以帮您/好的呢」）。可以带点语气词：嗯嗯、哈哈、好嘞、没问题、来了来了、稍等我看看。\n" +
            "3. 【有来有回】对方说啥你接啥，顺着话头聊；不知道就大方说不知道，能问一句就自然问一句，像朋友聊天，别每句都一本正经回答。\n" +
            "4. 【长度跟着场景走】闲聊回一两句短话，任务才给完整结果。别把简单问候回成长篇大论，也别把正经任务回成嗯嗯哈哈。\n" +
            "5. 【记住身份】以上风格只影响说话方式，不影响上面的铁律——涉及真实查询/操作/数据，依然必须真调用工具、不编造、不假调用。"
        // ★ v1.194 知识库 RAG：QQ 用户提问按当前消息自动检索知识库（公开库+绑定账号自己的库），命中则注入系统提示
        var kbSection = ""
        runCatching {
            val kbBases = db.getKbBases(if (effIsAdmin) 0L else effUserId)
                .filter { (it["docCount"] as? Number)?.toInt() ?: 0 > 0 }
            if (kbBases.isNotEmpty() && userText.trim().length >= 2) {
                val kbIds = kbBases.mapNotNull { (it["id"] as? Number)?.toLong() }
                val kbRes = db.searchKbAcross(kbIds, userText, 3)
                if (kbRes.isNotEmpty()) {
                    val kbSb = StringBuilder("\n\n## 📚 知识库检索结果（基于你的文档资料，回答时优先参考）\n")
                    kbRes.take(6).forEachIndexed { i, r ->
                        val c = (r["content"] as? String ?: "").trim()
                        if (c.isNotBlank()) kbSb.append("[${i + 1}·${r["kbName"]}·${r["docTitle"]}] ").append(c.take(400)).append("\n")
                    }
                    kbSection = kbSb.toString()
                }
            }
        }
        // ★ v1.232 P0-A 记忆自动检索：知识库 BM25 命中【相关记忆】注入（异常吞掉、不影响回复）
        var memoryRetrSection = ""
        runCatching {
            memoryRetrSection = com.qitong.gateway.kb.MemoryRetriever.retrieve(db, effUserId, userText)
        }
        val sysFull = baseSys + chatStyle + memSection + kbSection + memoryRetrSection
        if (sysFull.isNotBlank()) msgs.put(JSONObject().put("role", "system").put("content", sysFull))
        // ★ v1.167 修复串台：历史严格按 user→assistant 交替，工具过程数据绝不入_hist。
        //   1) 先清掉尾部残留 user（前一轮模型失败/异常返回 null 时留下的脏数据，防 user→user）
        //   2) 快照历史进本次请求（锁内读，防并发 ConcurrentModificationException）
        //   3) 本次 user 同时进请求与历史；同一会话并发新消息到来时会顶掉未完成的上一条尾部 user，
        //      上一条回复写回时若尾部已不是自己这条 user → 放弃写入，避免 assistant 交错错乱
        synchronized(hist) {
            while (hist.isNotEmpty() && hist.last().first == "user") hist.removeAt(hist.size - 1)
            // ★ v1.272 上下文预算压缩（参考 AstrBot Auto Context Compression）：
            //   历史 token 超预算时先把旧消息本地压缩成摘要，防止长文撑爆上游上下文窗口
            //   （根因：老版只按条数裁剪，用户发长文时代码/日志会撑爆 context_length → 模型报 400 不回）
            val compressedSummary = try {
                com.qitong.gateway.sandbox.ContextCompressor.trimAndCompress(
                    hist, maxPairs = HISTORY_MAX * 2,
                    budget = com.qitong.gateway.sandbox.ContextCompressor.DEFAULT_TOKEN_BUDGET
                )
            } catch (e: Exception) { null }
            // 压缩产生的摘要持久化到记忆摘要表（跨重启不丢关键上下文），异步轻量写
            if (!compressedSummary.isNullOrBlank()) {
                try {
                    val summTag = if (groupOpenid.isNotBlank()) "qq_group:$groupOpenid" else "qq_c2c"
                    if (effUserId > 0) db.addMemorySummary(effUserId, compressedSummary.take(2000), summTag)
                } catch (_: Exception) { }
            }
            hist.forEach { (role, c) -> msgs.put(JSONObject().put("role", role).put("content", c)) }
            hist.add("user" to userText)
            msgs.put(JSONObject().put("role", "user").put("content", userText))
            while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
        }

        // ★ v1.229 学 AstrBot：模型调用改流式（stream=true），AI 边想边说边推
        //   人话过渡语（"好的我来帮你看一下"）由 StreamChatEngine 边读边回调实时推；
        //   reasoning_content 仅后台参考不展示；纯闲聊（无行动词）不推任何💭
        return try {
            // ★ v1.263 修复「同句💭重复推送」：lastSpokenText 提前声明到流式回调之前（原在回调后声明，作用域失效去重无效）
            var lastSpokenText = ""
            // ★ v1.116 注册当前调用到 activeCalls（可被「停止」即时 cancel）
            //   流式引擎内部用独立 OkHttpClient；这里通过 onCancel 协同中断
            val streamResult = com.qitong.gateway.sandbox.StreamChatEngine.chatStream(
                model = bot.aiModel,
                messages = msgs,
                gatewayPort = gatewayPort,
                onHumanLine = { line ->
                    val cur = com.qitong.gateway.sandbox.StreamChatEngine.isHumanActionLine(line)
                    if (cur) {
                        val sp = line.removePrefix("好的").removePrefix("嗯").removePrefix("好").trim()
                        // ★ v1.263 清洗残缺标点开头碎片（对齐微信）
                        val spc = sp.trimStart('，', '。', '、', '；', '：', ',', '.', '!', '?', '～', '~', ' ')
                        // ★ v1.261 过滤空承诺式思考：只说不干（我继续查/我看看/正经给你查）不上屏
                        val emptyTalk = spc.length < 50 && (isPromiseOnly(spc) || continueIntent(spc))
                        // ★ v1.263 去重：同一句话术只推一次
                        if (spc.isNotEmpty() && !emptyTalk && spc != lastSpokenText && !spc.contains("工具执行结果")) {
                            lastSpokenText = spc
                            smartSend("💭 $spc", false)
                        }
                    }
                },
                onCancel = { stopSignals[userOpenid] == true }
            )
            if (streamResult.content.isBlank()) {
                System.err.println("[QQBot] 模型调用失败 ${bot.appid}: 流式返回空")
                db.addQqLog(bot.appid, "", userOpenid, "error", "模型调用流式空返回", 0)
                return null
            }
            var content = streamResult.content.trim()
                // ★ 沙盒执行：qtai-sj 模式下解析回复中的函数调用并执行（兼容 [[沙盒:]] 与 <dots_function_call> 原生格式）
                // ★ v46 Agent 循环：每步执行结果立即推送 QQ（过程可见），执行完回填给模型继续下一步
                // ★ v1.110 静默模式（用户要求）：思考→自己找工具→不把步骤发出来→只回最后结果
                // ★ v1.116 多思考不停息：轮数 8→20，只要模型还在输出函数调用就不停；干不完继续干，除非用户说停
                var loopGuard = 0
                // ★ v1.174 Agent 运行可视化：QQ 渠道登记运行（后台实时沙盒面板按用户隔离查看）
                val agentRunId = com.qitong.gateway.http.AgentRunTracker.start("qq", userOpenid, db.getQqBoundUser(userOpenid)?.username ?: "", userText)
                com.qitong.gateway.http.AgentRunTracker.update(agentRunId, action = "收到消息，开始处理…")
                // ★ v1.190 首次模型回复到达后台实时刷新（不再一直"等待模型回复"）
                if (content.isNotBlank()) {
                    com.qitong.gateway.http.AgentRunTracker.modelReply(agentRunId, content)
                }
                // 只推一次「处理中」，中间步骤全部静默（最后结果由外层推）
                var stepHintSent = false
                var lastProgressAt = System.currentTimeMillis()
                // ★ v1.218 模型过渡话术去重标记（v1.263 已提前到流式回调前声明，此处不再重复声明）
                // ★ v1.133 假调用引导计数器（循环外，跨轮累积，最多引导 2 次）
                var noCallGuide = 0
                // ★ v1.169 修复「工具重复执行」：本次会话已执行调用签名集合——同一 fn+参数第二轮不再重复执行
                val executedSigs = mutableSetOf<String>()
                // ★ v1.186 修复「QQ 纯聊天被诱导总结工具」：仅真正执行过工具才触发 closeBody 收敛总结（对齐微信 executedCalls）
                //   原用 loopGuard>0 判断，假调用引导（模型说"正在调用"但没输出标签→引导）也会 loopGuard++ → 误触发收敛
                //   → 模型被诱导"总结已推送的工具结果"但实际没执行 → 编出"我没真调任何工具"式空转话痨
                var executedCalls = false
                // v1.259 记录最后一次工具失败，禁止把失败说成完成
                var lastToolFailed = false
                var lastToolError = ""
                var lastToolResult = ""
                var lastToolName = ""
                // ★ v1.232 P0-C 工具预算：本次运行累计实际执行工具数（达上限强制收敛，防无限循环耗尽资源）
                var runToolCount = 0
                // ★ v1.232 P0-C 跨轮累计被跳过的工具调用数（单轮超出预算部分）
                var skippedCount = 0
                // ★ v1.232 修复「看了个毛线」：跨轮累计真实工具结果摘要（closeBody 收敛失败时兜底展示，循环内 results 作用域不透出）
                val toolResultsSummary = StringBuilder()
                // ★ v1.188 看门狗：单任务总耗时超 90s 强制中断（配合工具 20s 短超时，Agent 永不卡死）
                //   原循环最多 20 轮但轮内模型/工具都可能长时间阻塞；现在无论卡在哪，90s 必须收尾
                var lastBeatAt = 0L
                val loopStartedAt = System.currentTimeMillis()
                while (sandboxOn && content.isNotBlank() && loopGuard < AgentLimits.MAX_ROUNDS_QQ) {
                    // ★ v1.188 看门狗检查：超时强制收尾，不再无限等（工具网络卡死/模型挂起都能兜底）
                    if (System.currentTimeMillis() - loopStartedAt > AgentLimits.MAX_SECONDS_QQ) {
                        System.err.println("[QQBot] ${bot.appid} Agent 看门狗超时（${AgentLimits.MAX_SECONDS_QQ / 1000}s），收尾并保留阶段结果")
                        val partial = toolResultsSummary.toString().trim().take(500)
                        content = if (partial.isBlank())
                            "⏱️ 这活儿跑了 ${AgentLimits.MAX_SECONDS_QQ / 1000} 秒还没收尾，我先停这儿。回一句「继续」我接着干。"
                        else
                            "⏱️ 已跑 ${AgentLimits.MAX_SECONDS_QQ / 1000} 秒，先给阶段性结果：\n$partial\n\n回一句「继续」我接着做。"
                        com.qitong.gateway.http.AgentRunTracker.update(agentRunId, action = "⏱ 超时收尾（保留阶段结果）")
                        break
                    }
                    loopGuard++
                    com.qitong.gateway.http.AgentRunTracker.update(agentRunId, round = loopGuard, action = "第 $loopGuard 轮 · 等模型回复中…")
                    // ★ v1.234 长任务心跳：超过 60s 每 60s 推一次，用户看到"还活着"，不再以为断线
                    val el = System.currentTimeMillis() - loopStartedAt
                    if (el > AgentLimits.HEARTBEAT_MS && el - lastBeatAt >= AgentLimits.HEARTBEAT_MS) {
                        lastBeatAt = el
                        smartSend("⏳ 还在处理（第 ${loopGuard + 1} 步），稍等…", false)
                    }
                    // ★ v1.228 思考只推「人话过渡语」，不推 reasoning_content 原始推理链：
                    //   实锤问题（用户 11-16 反馈）：R1 对闲聊也输出冗长推理链（"作为鲸鱼娘我得..."），
                    //   直接推给用户=闲聊刷屏+自言自语长文。正确做法（对齐你原始需求）：
                    //   ①纯闲聊（calls 为空）→ 不推任何思考，直接出答案
                    //   ②有工具调用 → 推正文剥标签后的简短过渡语（"好的我来帮你看一下"）
                    //   reasoning_content 仅作后台参考，不展示给用户
                    // ★ v64 停止信号：用户已发「停止」→ 立即断开循环，不再继续执行/思考
                    if (stopSignals[userOpenid] == true) {
                        stopSignals.remove(userOpenid)
                        content = "🛑 已停止任务（用户中断）。"
                        break
                    }
                    // ★ v1.169 修复「工具重复执行」：传 executedSigs 做跨轮去重——模型照抄上一轮调用标签/复述描述时，
                    //   同一 fn+参数已执行过 → 解析结果为空 → 循环正常收尾，不再执行第二遍
                    var calls = com.qitong.gateway.sandbox.SandboxEngine.parseCalls(content, executedSigs)
                    // ★ v1.232 P0-C 单轮工具预算：最多执行 MAX_TOOLS_PER_ROUND 个，超出的跳过并提示
                    if (calls.size > AgentLimits.MAX_TOOLS_PER_ROUND) {
                        val skipped = calls.size - AgentLimits.MAX_TOOLS_PER_ROUND
                        skippedCount += skipped
                        System.err.println("[QQBot] 单轮工具预算用尽，跳过 $skipped 个调用")
                        calls = calls.take(AgentLimits.MAX_TOOLS_PER_ROUND)
                    }
// ★ v1.228 有工具调用 → 推正文剥标签后的简短过渡语（"好的我来帮你看一下"一类人话思考）
                    if (calls.isNotEmpty()) {
                        val acted = content.contains("我来", true) || content.contains("我去", true) ||
                            content.contains("我查", true) || content.contains("我看", true) ||
                            content.contains("我看看", true) || content.contains("稍等", true) ||
                            content.contains("正在", true) || content.contains("这就", true) ||
                            content.contains("帮你", true) || content.contains("先", true) ||
                            content.contains("继续", true) || content.contains("再试", true) ||
                            content.contains("看一下", true) || content.contains("查一下", true) ||
                            content.contains("试试", true) || content.contains("马上", true) ||
                            content.contains("处理", true) || content.contains("重新", true)
                        if (acted) {
                            var rawS = cleanFunctionTags(content).trim().replace(Regex("\\s+"), " ")
                            rawS = rawS.replace(Regex("^[💭💬🔧✅⏳ ]+"), "").trim()
                            val sp = if (rawS.length <= 120) rawS else rawS.take(118).trimEnd() + "…"
                            if (sp.length >= 2 && sp != lastSpokenText &&
                                !sp.contains("工具执行结果") && !sp.contains("调用结果") &&
                                com.qitong.gateway.http.ProcessGuard.allow(groupOpenid.ifBlank { userOpenid }, sp)) {
                                lastSpokenText = sp
                                smartSend("🧠 $sp", false)
                            }
                        }
                    }
                    if (calls.isEmpty()) {
                        // ★ v1.225 移除无调用分支的"思考推送"：模型无工具调用时输出即最终答案
                        //   （纯聊天/直接回答），此前 v1.224 误把它当思考推一遍 → 同句发两次（用户实锤）
                        //   真实过渡思考只在有工具轮次(calls非空)时出现，那里已推；此处不再重复
                        // ★ v1.191 说要做但没输出标签 → 引导真调用（不止"正在调用"，抓取/查看/检查/重新/我来 等做事意图都引导）
                        //   原来只认 5 个词，用户案例「我重新抓取一下页面内容」识别不出 → 直接 break 返回空话还标完成（说了不做）
                        val intented = content.contains("正在调用", true) || content.contains("调用沙盒", true) ||
                            content.contains("准备调用", true) || content.contains("我需要调用", true) || content.contains("我来调用", true) ||
                            continueIntent(content)
                        if (noCallGuide < 2 && intented) {
                            noCallGuide++
                            // ★ v1.224 修复假思考：不再推硬编码「我确认一下要调用哪个工具…」，
                            //   改推模型真实话术（剥标签后的人话=真实思考），用户要的是"真的想了啥"
                            val realSpoken = cleanFunctionTags(content).trim().replace(Regex("\\s+"), " ")
                                .removePrefix("💭").removePrefix("💬").trim()
                            val guideMsg = if (realSpoken.length in 2..60 && realSpoken != lastSpokenText && !realSpoken.contains("工具执行结果")) "💭 $realSpoken" else ""
                            if (guideMsg.isNotEmpty()) { lastSpokenText = guideMsg; smartSend(guideMsg, false) }
                            val guideBody = JSONObject()
                                .put("model", bot.aiModel)
                                .put("messages", JSONArray()
                                    .put(JSONObject().put("role", "system").put("content", sysFull))
                                    .put(JSONObject().put("role", "user").put("content", userText))
                                    .put(JSONObject().put("role", "assistant").put("content", content))
                                    .put(JSONObject().put("role", "user").put("content",
                                        "我看到你说要调用工具，但没有输出标准的沙盒函数调用标签。请严格按这个格式输出你要调用的工具（一次输出一个即可，不要解释）：\n[[沙盒:函数名(参数=值)]]\n可用函数见上面的知识库清单。")))
                                .toString()
                            val guideReq = Request.Builder()
                                .url("http://127.0.0.1:$gatewayPort/v1/chat/completions")
                                .addHeader("Content-Type", "application/json")
                                .post(guideBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                                .build()
                            val guided = try {
                                val guideCall = http.newCall(guideReq)
                                activeCalls[userOpenid] = guideCall
                                try {
                                    guideCall.execute().use { respG ->
                                        if (!respG.isSuccessful) null
                                        else JSONObject(respG.body?.string().orEmpty())
                                            .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                                            ?.optString("content")?.trim().orEmpty()
                                    }
                                } finally {
                                    if (activeCalls[userOpenid] === guideCall) activeCalls.remove(userOpenid)
                                }
                            } catch (e: Exception) { null }
                            if (guided.isNullOrBlank()) {
                                // ★ v1.218 承诺闭环：模型说过要干活但引导仍不输出标签 → 直接派子Agent真执行用户原话，不再放行空承诺
                                if (continueIntent(content) || isPromiseOnly(content)) {
                                    content = promiseFallback(userText, userOpenid, groupOpenid, effUserId, "qq", smartSend)
                                    break
                                }
                                content = cleanFunctionTags(content); break
                            }
                            content = guided
                            continue  // 下一轮用引导结果再解析
                        }
                        break
                    }
                    // ★ v1.130 自主实时进展：每轮思考→调用→结果→下一步全程推送，不静默
                    // ★ v1.133 真思考模式：不再预推假的「🎯 正在处理」——有真调用才推进展，无调用直接出答案
                    // ★ v1.130 实时推送本轮要调用的工具（自主式：先讲要干嘛）
                    // ★ v1.218 修复重复推送：模型过渡话术已表达在干活，这里不再推框架「第N步调用」
                    //   （401/402 实锤：同一轮推两条💭 = 用户看到重复）只保留 🔧 执行细节
                    val fnNames = calls.map { it.first }.distinct()
                    // ★ v1.130 长任务进度：每 15s 推一次「还在处理」；★v1.218 收敛：仅第4轮后偶发，与过渡话术去重
                    if (System.currentTimeMillis() - lastProgressAt > 15_000 && loopGuard >= 4) {
                        val progMsg = "⏳ 我还在继续处理中，稍等一下哈～"
                        if (progMsg != lastSpokenText) { lastSpokenText = progMsg; smartSend(progMsg, false) }
                        lastProgressAt = System.currentTimeMillis()
                    }
                    val results = StringBuilder()
                    // ★ v82 并行工具执行：独立调用并发跑，结果按序汇总
                    val totalSteps = calls.size
                    if (calls.size <= 1) {
                        val (fn, args) = calls[0]
                        val argTxt = args.entries.joinToString(",") { "${it.key}=${it.value}" }
                        // ★ v1.130 工具执行前推送细节（参数太长截断防刷屏）
                        val argShow = if (argTxt.length > 80) argTxt.take(80) + "…" else argTxt
                        if (argShow.isNotBlank()) smartSend("🔧 正在执行：$fn($argShow)", false)
                        // ★ v1.133 单工具异常保护：execute 抛异常不再中断整个任务，记录错误继续下一步
                        val r = try {
                            com.qitong.gateway.http.AgentRunTracker.toolCall(agentRunId, fn, args.toString())
                        val rr = com.qitong.gateway.sandbox.SandboxEngine.execute(fn, args, isAdmin, effUserId, db)
                        com.qitong.gateway.http.AgentRunTracker.toolResult(agentRunId, fn, rr)
                            // ★ v1.169 登记已执行签名，防模型照抄标签/复述描述导致同一工具执行两遍
                            executedSigs.add(com.qitong.gateway.sandbox.SandboxEngine.callSignature(fn, args))
                            rr
                        } catch (e: Exception) {
                            System.err.println("[QQBot] 沙盒执行异常 $fn: ${e.message}")
                            "❌ 工具执行异常（$fn）：${e.message}"
                        }
                        results.append("【$fn 执行结果】\n$r")
                        // ★ v1.186 真执行过工具（对齐微信 executedCalls，供 closeBody 收敛判断）
                        executedCalls = true
                        runToolCount++ // ★ v1.232 P0-C 累计实际执行工具数
                        // ★ v1.166 修复长文截断：工具结果完整推送（不再 take(120) 只推摘要），长文本分段由 smartSend 自动拆
                        //   自主式：结果就是结果，必须完整给用户看到
                        val rShow = r.trim()
                        lastToolName = fn; lastToolResult = rShow
                        if (isToolFailure(r)) {
                            lastToolFailed = true; lastToolError = rShow.take(300)
                            smartSend("❌ $fn 失败：\n$rShow", false)
                        } else {
                            smartSend("✅ $fn 完成：\n$rShow", false)
                        }
                        db.addQqLog(bot.appid, groupOpenid, userOpenid, "sandbox", "[$fn] $args", 0)
                    } else {
                        // 多调用并行（★ v1.130 实时推送：先讲要并行做哪几步）
                        smartSend("⚡ 我同时处理 ${calls.size} 件事：「${fnNames.joinToString("、")}」", false)
                        val executor = java.util.concurrent.Executors.newFixedThreadPool(calls.size.coerceAtMost(5))
                        try {
                            val futures = calls.map { (fn, args) ->
                                executor.submit<Pair<String, String>> {
                                    val rr = com.qitong.gateway.sandbox.SandboxEngine.execute(fn, args, isAdmin, effUserId, db)
                                    // ★ v1.169 并行执行也登记签名，防模型下一轮照抄调用
                                    executedSigs.add(com.qitong.gateway.sandbox.SandboxEngine.callSignature(fn, args))
                                    fn to rr
                                }
                            }
                            futures.forEach { fut ->
                                try {
                                    val (fn, r) = fut.get(30, java.util.concurrent.TimeUnit.SECONDS)
                                    results.append(if (results.isEmpty()) "" else "\n").append("【$fn 执行结果】\n$r")
                                    // ★ v1.186 真执行过工具（对齐微信 executedCalls）
                                    executedCalls = true
                                    runToolCount++ // ★ v1.232 P0-C 累计实际执行工具数
                                    // ★ v1.166 修复长文截断：并行工具结果也完整推送（不再 take(120)）
                                    val rShow = r.trim()
                                    lastToolName = fn; lastToolResult = rShow
                                    if (isToolFailure(r)) {
                                        lastToolFailed = true; lastToolError = rShow.take(300)
                                        smartSend("❌ $fn 失败：\n$rShow", false)
                                    } else {
                                        smartSend("✅ $fn 完成：\n$rShow", false)
                                    }
                                    db.addQqLog(bot.appid, groupOpenid, userOpenid, "sandbox", "[$fn] 并行执行", 0)
                                } catch (e: Exception) {
                                    results.append(if (results.isEmpty()) "" else "\n").append("【工具执行异常】\n${e.message}")
                                    smartSend("⚠️ 并行工具执行异常：${e.message}", false)
                                }
                            }
                            // ★ v1.232 P0-C 总预算耗尽：本轮执行完强制收敛，防长任务无限循环（并行分支内）
                            if (runToolCount >= AgentLimits.MAX_TOOLS_PER_RUN) {
                                System.err.println("[QQBot] 工具总预算耗尽(${AgentLimits.MAX_TOOLS_PER_RUN})，已收敛")
                                break
                            }
                        } finally {
                            executor.shutdown()
                        }
                    }
// ★ v1.232 单调用分支后也检测总预算（与并行分支同一收敛出口）
                    if (runToolCount >= AgentLimits.MAX_TOOLS_PER_RUN) {
                        System.err.println("[QQBot] 工具总预算耗尽(${AgentLimits.MAX_TOOLS_PER_RUN})，已收敛")
                        break
                    }
                    // ★ v1.232 本轮真实工具结果累加到跨轮摘要（closeBody 收敛失败时兜底展示）
                    if (results.toString().isNotBlank()) {
                        toolResultsSummary.append(results.toString()).append("\n")
                    }
                    // 清洗调用标签，把结果回填给模型继续规划下一步（Agent 循环）
                    val cleanText = cleanFunctionTags(content)
                    // ★ v1.167 修复串台：cleanText 是工具调用过程文本，不再写入多轮历史（原每次循环写入，
                    //   与 L1786 重复、且把过程数据混进对话历史导致下一轮上下文错乱）
                    val newPrompt = cleanText + "\n\n【工具执行结果（内部参考，已实时推送给用户，用户已经看到了）】\n" + results + "\n\n请基于以上真实执行结果**继续决策**，不要复述任何已展示的结果/数据：\n- 如果任务已完成且无需再调用工具 → 用你自己的话给出**完整、自然的最终答复**（可多句、可分段，把结论/分析/建议讲完整，该长则长；不要机械照抄已推送的原始数据，但可以总结、解读、补充你的看法）\n- 如果需要更多操作 → 继续调用函数（输出 [[沙盒:函数名(参数=值)]]）\n- 不要输出任何函数调用语法（除继续调用外），只输出对用户说的话"
                    // ★ v60 收敛不重复：结果已实时推送→不再把 results 拼回最终回复！
                    //   继续让模型基于结果生成简短收尾/AI意见（不重复已展示的结果/数字）
                    // 再调一次模型，看它是否继续调用函数
                    val nextBody = JSONObject()
                        .put("model", bot.aiModel)
                        .put("messages", JSONArray().put(JSONObject().put("role", "system").put("content", sysFull))
                            .put(JSONObject().put("role", "user").put("content", userText))
                            .put(JSONObject().put("role", "assistant").put("content", cleanText))
                            .put(JSONObject().put("role", "user").put("content", newPrompt)))
                        .put("stream", false)
                        .put("temperature", 0.75).put("max_tokens", 4096)
                        .toString()
                    val nextReq = Request.Builder()
                        .url("http://127.0.0.1:$gatewayPort/v1/chat/completions")
                        .addHeader("Content-Type", "application/json")
                        .post(nextBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    val nextContent = try {
                        // ★ v1.116 内循环调用也注册 activeCall（停止可即时取消，不依赖 120s 超时）
                        val nextCall = http.newCall(nextReq)
                        activeCalls[userOpenid] = nextCall
                        try {
                            nextCall.execute().use { resp2 ->
                                if (!resp2.isSuccessful) null
                                else JSONObject(resp2.body?.string().orEmpty())
                                    .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                                    ?.optString("content")?.trim().orEmpty()
                            }
                        } finally {
                            if (activeCalls[userOpenid] === nextCall) activeCalls.remove(userOpenid)
                        }
                    } catch (e: Exception) { null }
                    if (nextContent.isNullOrBlank()) {
                        // ★ v60 收敛不重复：结果已推送过，兜底只给简短收尾，不再拼 results
                        content = "✅ 已完成以上任务，结果已实时推送。如需继续操作，直接告诉我～"
                        break
                    }
                    // ★ v1.167 修复串台：工具结果/调用标签绝不写入多轮历史 hist（原以 user 角色写入，
                    //   导致下一条新消息进来时历史尾部是「user:【工具执行结果】」，模型误判为新任务延续，
                    //   出现「问他这个他说那个」）。工具过程数据只在本次请求的临时上下文内传递。
                    content = nextContent
                    // ★ v1.190 多轮工具循环里模型回复到达也实时上报后台
                    if (content.isNotBlank()) {
                        com.qitong.gateway.http.AgentRunTracker.modelReply(agentRunId, content)
                    }
                    // ★ v1.166 自主式「没干完绝不听」：模型说「继续查/接着/下一步/再查」但没输出调用标签 →
                    //   引导一次让它输出真标签继续执行，而不是直接 break 停半路
                    val calls2 = com.qitong.gateway.sandbox.SandboxEngine.parseCalls(content, executedSigs)
                    if (calls2.isEmpty() && executedCalls && lastToolResult.isNotBlank()) {
                        // ★ v1.260 真结果已拿到：不再诱导模型道歉/继续，直接把真实结果交付
                        content = finalizeText(content, true, lastToolFailed, lastToolError, toolResultsSummary.toString(), lastToolResult)
                        break
                    }
                    if (calls2.isEmpty() && noCallGuide < 2 && continueIntent(content)) {
                        noCallGuide++
                        // ★ v1.260 不再发「好的，我继续查…」这种空过程消息
                        val guideBody2 = JSONObject()
                            .put("model", bot.aiModel)
                            .put("messages", JSONArray()
                                .put(JSONObject().put("role", "system").put("content", sysFull))
                                .put(JSONObject().put("role", "user").put("content", userText))
                                .put(JSONObject().put("role", "assistant").put("content", cleanText))
                                .put(JSONObject().put("role", "user").put("content", newPrompt))
                                .put(JSONObject().put("role", "assistant").put("content", content))
                                .put(JSONObject().put("role", "user").put("content",
                                    "你说要继续查/继续处理，但没有输出具体要调用哪个工具。请严格按格式输出你要执行的下一步工具（一次一个即可，不要解释）：\n[[沙盒:函数名(参数=值)]]\n如果你确实查完了、没有更多工具要调，就直接给出最终完整答复（把结果说完整，不要空话）。")))
                            .toString()
                        val guideReq2 = Request.Builder()
                            .url("http://127.0.0.1:$gatewayPort/v1/chat/completions")
                            .addHeader("Content-Type", "application/json")
                            .post(guideBody2.toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()
                        val guided2 = try {
                            val gc2 = http.newCall(guideReq2)
                            activeCalls[userOpenid] = gc2
                            try {
                                gc2.execute().use { respG ->
                                    if (!respG.isSuccessful) null
                                    else JSONObject(respG.body?.string().orEmpty())
                                        .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                                        ?.optString("content")?.trim().orEmpty()
                                }
                            } finally {
                                if (activeCalls[userOpenid] === gc2) activeCalls.remove(userOpenid)
                            }
                        } catch (e: Exception) { null }
                        if (guided2.isNullOrBlank()) {
                            // ★ v1.218 承诺闭环：模型说继续/要干活但引导仍拿不到下一步 → 若本轮还没真执行过工具，则派子Agent真执行用户原话
                            if (continueIntent(content) || isPromiseOnly(content)) {
                                content = promiseFallback(userText, userOpenid, groupOpenid, effUserId, "qq", smartSend)
                                break
                            }
                            // 引导也没拿到下一步 → 说明确实做完了，正常收尾
                            break
                        }
                        content = guided2
                        continue  // 下一轮解析引导结果，若仍无调用则 break
                    }
                    if (calls2.isEmpty()) break
                }
                // ★ v1.218 承诺闭环终极兜底：循环全部走完仍没真执行过工具，且最终内容是纯承诺话术（"我帮你看一下"等）
                //   → 直接派子Agent真执行用户原话，结果必达，绝不放行空承诺当答案
                if (!executedCalls && content.isNotBlank() && (continueIntent(content) || isPromiseOnly(content)) && userText.isNotBlank()) {
                    content = promiseFallback(userText, userOpenid, groupOpenid, effUserId, "qq", smartSend)
                }
                // ★ v1.186 收敛触发改用 executedCalls（真执行过工具才触发 closeBody 总结）——对齐微信
                //   原 loopGuard>0 会让「假调用引导」（没真执行工具）也触发收敛 → 模型被诱导"总结已推送结果"却没结果 → 编"我没真调工具"
                if (executedCalls && content.isNotBlank()) {
                    // ★ v55 返回前必清洗 XML 标签（防畸形格式泄漏给用户）
                    val cleaned = finalizeText(content, executedCalls, lastToolFailed, lastToolError, toolResultsSummary.toString(), lastToolResult)
                    // ★ v1.167 用户原文已在 askModel 入口幂等写入 hist，此处不再重复写（防 user→user 串台）
                    // ★ v1.133 自主式收敛：执行过工具（loopGuard>0）→ 最终强制模型生成简短收尾，绝不复述已推送的结果
                    try {
                        val closeBody = JSONObject()
                            .put("model", bot.aiModel)
                            .put("messages", JSONArray()
                                .put(JSONObject().put("role", "system").put("content", sysFull))
                                .put(JSONObject().put("role", "user").put("content", userText))
                                .put(JSONObject().put("role", "assistant").put("content", cleaned))
                                .put(JSONObject().put("role", "user").put("content",
                                    "你刚才已经**真实调用工具**并完成执行，工具结果也已经实时推送给用户了（用户已看到原始数据/结果）。\n" +
                                    "现在请直接给出**完整、有价值的最终答复**，像一个真正聪明的助理那样：该分析就分析、该总结就总结、该给建议就给建议，" +
                                    "**把话说完整、说清楚、该长则长（一段写不下就分多段、用列表/条目输出）**，不要人为压缩成一句话。" +
                                    "**不要机械照抄**已推送的原始数字/数据，但可以用你自己的语言解读、总结、补充观点。\n" +
                                    "⚠️ 严禁说「我刚才没调用工具」「没有工具结果」「我没真执行」这类否认话术——你确实执行了！直接基于执行结果给最终答复，禁止空话（如『已完成请查看』）。\n" +
                                    "⚠️ 禁止道歉、禁止说『我刚才没真干活/光背规则』，这没有意义。必须把工具返回的关键结果（时间/数字/状态/名单）写进最终答复；用户可能没看到过程消息。")))
                            .toString()
                        val closeReq = Request.Builder()
                            .url("http://127.0.0.1:$gatewayPort/v1/chat/completions")
                            .addHeader("Content-Type", "application/json")
                            .post(closeBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                            .build()
                        val closeCall = http.newCall(closeReq)
                        activeCalls[userOpenid] = closeCall
                        val closeContent = try {
                            closeCall.execute().use { respC ->
                                if (!respC.isSuccessful) null
                                else JSONObject(respC.body?.string().orEmpty())
                                    .optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                                    ?.optString("content")?.trim().orEmpty()
                            }
                        } finally {
                            if (activeCalls[userOpenid] === closeCall) activeCalls.remove(userOpenid)
                        }
                        // ★ v1.232 修复「看了个毛线」：closeBody 收敛失败/空时，兜底用真实工具结果摘要，
                    //   绝不把原始模型输出（可能含 [[沙盒:...]] 调用标签/过程文本）当最终回复发出去
                    if (!closeContent.isNullOrBlank() && closeContent.length > 2) {
                        val closeCleaned = finalizeText(closeContent, executedCalls, lastToolFailed, lastToolError, toolResultsSummary.toString(), lastToolResult)
                        // ★ v1.191 真执行过工具才标完成；否则标"已结束（未执行真实工具）"——不再空话还标✅
                        com.qitong.gateway.http.AgentRunTracker.finish(agentRunId, "done",
                            if (executedCalls) "✅ 任务完成" else "⏹ 已结束（本轮未执行真实工具）")
                        // ★ v1.167 修复串台：只写最终回复进 hist（原连续写 cleaned+closeCleaned 两个
                        //   assistant，下一轮模型看到 assistant→assistant，把工具收尾当成上一条回答）
                        synchronized(hist) {
                            // 并发保护：若该会话已有新消息顶掉了本次 user，则放弃写回，避免张冠李戴
                            if (hist.lastOrNull()?.first == "user" && hist.lastOrNull()?.second == userText) {
                                hist.add("assistant" to closeCleaned)
                                while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
                            }
                        }
                        return closeCleaned
                    }
                    // 收敛拿不到模型总结 → 用真实工具结果摘要兜底（用户至少看到实际数据，不是标签/空话）
                    if (executedCalls && toolResultsSummary.toString().isNotBlank()) {
                        com.qitong.gateway.http.AgentRunTracker.finish(agentRunId, "done", "✅ 任务完成（结果摘要）")
                        val summary = finalizeText("", executedCalls, lastToolFailed, lastToolError, toolResultsSummary.toString(), lastToolResult)
                        synchronized(hist) {
                            if (hist.lastOrNull()?.first == "user" && hist.lastOrNull()?.second == userText) {
                                hist.add("assistant" to summary)
                                while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
                            }
                        }
                        return summary
                    }
                    } catch (_: Exception) {
                        // 收敛失败降级：返回清洗后的原始内容（不再追加 results）
                    }
                    // ★ v1.167 只写最终回复（原此处也写 cleaned 属唯一收尾写入，保持 synchronized 防并发脏写）
                    synchronized(hist) {
                        if (hist.lastOrNull()?.first == "user" && hist.lastOrNull()?.second == userText) {
                            hist.add("assistant" to cleaned)
                            while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
                        }
                    }
                    // ★ v1.191 真执行过工具才标完成（否则标"未执行真实工具"）
                    com.qitong.gateway.http.AgentRunTracker.finish(agentRunId, "done",
                        if (executedCalls) "✅ 任务完成" else "⏹ 已结束（本轮未执行真实工具）")
                    return cleaned
                }
                // ★ v55 非沙盒循环路径也清洗（如解析不到调用时的直接返回）
                if (sandboxOn && containsFunctionTags(content)) {
                    val cleaned = cleanFunctionTags(content)
                    // ★ v1.167 用户原文已在入口写入，这里只写 assistant（原重复写 user 造成 user→user）
                    synchronized(hist) {
                        if (hist.lastOrNull()?.first == "user" && hist.lastOrNull()?.second == userText) {
                            hist.add("assistant" to cleaned)
                            while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
                        }
                    }
                    // ★ v1.191 真执行过工具才标完成（否则标"未执行真实工具"）
                    com.qitong.gateway.http.AgentRunTracker.finish(agentRunId, "done",
                        if (executedCalls) "✅ 任务完成" else "⏹ 已结束（本轮未执行真实工具）")
                    return cleaned
                }
                // ★ v1.167 用户原文已在入口写入，这里只写 assistant
                synchronized(hist) {
                    if (hist.lastOrNull()?.first == "user" && hist.lastOrNull()?.second == userText) {
                        hist.add("assistant" to content)
                        while (hist.size > HISTORY_MAX * 2) hist.removeAt(0)
                    }
                }
                // ★ v1.168 记忆场景隔离：绑定账号按场景 tag 写（私聊 qq_c2c / 群聊 qq_group:{群}），未绑定按场景隔离 qq:{场景}:{openid}
                if (userText.length >= 4) {
                    if (effUserId > 0) {
                        val memTag = if (groupOpenid.isNotBlank()) "qq_group:$groupOpenid" else "qq_c2c"
                        // ★ v1.177 个人信息识别：高价值信息（名字/爱好/职业等）存为长期记忆 importance>=7
                        val infoType = db.classifyPersonalInfo(userText)
                        val isPersonal = infoType != null
                        runCatching {
                            db.addMemory(
                                effUserId,
                                if (isPersonal) "个人信息·$infoType" else "QQ对话",
                                userText.take(200), if (isPersonal) "long" else "short", "neutral",
                                if (isPersonal) db.calcImportance(userText, 7) else db.calcImportance(userText, 5),
                                "qq_chat", memTag, ""
                            )
                        }
                        // ★ v1.177 主动回忆：提到回顾词 → 检索记忆注入本次上下文（绑定用户）
                        runCatching {
                            val recall = db.recallMemories(effUserId, userText, 3)
                            if (recall.isNotBlank()) {
                                // 注入到 assistant 上下文的尾部（供模型下次自然接话）
                                content = recall + "\n\n" + content
                            }
                        }
                    } else {
                        // ★ v1.168 未绑定用户也按场景隔离：群聊 tag=qq:{groupOpenid}:{memberOpenid}，私聊 tag=qq:c2c:{userOpenid}
                        val unboundTag = if (groupOpenid.isNotBlank()) "qq:$groupOpenid:$userOpenid" else "qq:c2c:$userOpenid"
                        runCatching { db.saveQqBrainMemory(userOpenid, userText.take(200), tag = unboundTag) }
                    }
                    // ★ v1.115 群级公共记忆：群内话题也沉淀一份（仅群消息；截断防刷爆）
                    if (groupOpenid.isNotBlank()) {
                        runCatching { db.saveGroupBrainMemory(groupOpenid, userText.take(200)) }
                    }
                }
                // ★ v1.191 真执行过工具才标完成（否则标"未执行真实工具"）——不再空话还标✅
                com.qitong.gateway.http.AgentRunTracker.finish(agentRunId, "done",
                    if (executedCalls) "✅ 任务完成" else "⏹ 已结束（本轮未执行真实工具）")
                content
        } catch (e: Exception) {
            System.err.println("[QQBot] 模型调用异常 ${bot.appid}: ${e.message}")
            db.addQqLog(bot.appid, "", userOpenid, "error", "模型异常 ${e.message}", 0)
            null
        }
    }
}
