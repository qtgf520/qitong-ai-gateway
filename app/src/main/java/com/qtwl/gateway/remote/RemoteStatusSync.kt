package com.qtwl.gateway.remote

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.qtwl.gateway.GatewayApplication
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 线上网关状态同步器（v3.18.43 —— 通知栏样式对齐 APP 自身的网关通知）
 *
 * ── v3.18.42 的问题 ──────────────────────────────────────────────
 * 原来只把 status 字段拼成一行纯文本，跟 APP 自己的网关通知完全两个样子。
 * 綦桐要求：「通知栏显示跟 APP 一样那种同步的」。
 *
 * ── 现在的样式（与本机前台通知保持同一套视觉语言）────────────────
 *   标题：🟢 线上网关 · 站点名 · P服务商ID · 模型名     （在线绿 / 离线灰红）
 *   正文：
 *     端口XXXX · 版本 vX · 运行 3h
 *     📊 当前会话 ↑上行 ↓下行
 *     📈 总统计   ↑累计上行 ↓累计下行
 *     代理/在途：在途 N 个请求
 *     ──────────
 *     其它站点：🟢 A站 · 模型x  /  🔴 B站 离线
 *
 * 本机通知的取数口径：GatewayForegroundService 的流量/模型/代理。
 * 远程站点没有本地流量计数器，所以统一取线上 /api/status 的 inflight / uptime /
 * version / activeModel，并在同一条通知里把多站点列成「设备列表」，和 APP 列表一致。
 *
 * 设计约束（沿用）：
 *   · 默认关闭（remote_status_notify），升级不打扰；
 *   · 独立通知 ID 2002 + 独立渠道，不与前台服务通知抢位置；
 *   · 多站点：既支持「全部站点逐行列出」，也支持「固定显示某一站」；
 *   · 内容不变不重建（避免通知栏闪烁）。
 */
object RemoteStatusSync {

    private const val PREF = "gateway_config"
    private const val KEY_ENABLED = "remote_status_notify"
    private const val KEY_INTERVAL = "remote_status_interval_sec"
    private const val KEY_LAST_AT = "remote_status_last_at"
    private const val KEY_LAST_TEXT = "remote_status_last_text"
    private const val KEY_PINNED_SITE = "remote_status_pinned_site"
    private const val NOTIF_ID = 2002
    private const val CHANNEL_ID = "qitong_remote_status"

    @Volatile private var job: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isEnabled(context: Context = GatewayApplication.getInstance()): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context) else { stop(); cancelNotification(context) }
    }

    fun getIntervalSec(context: Context = GatewayApplication.getInstance()): Int =
        prefs(context).getInt(KEY_INTERVAL, 60).coerceIn(30, 600)

    fun setIntervalSec(sec: Int, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putInt(KEY_INTERVAL, sec.coerceIn(30, 600)).apply()
    }

    fun getLastText(context: Context = GatewayApplication.getInstance()): String =
        prefs(context).getString(KEY_LAST_TEXT, "") ?: ""

    fun getLastAt(context: Context = GatewayApplication.getInstance()): Long =
        prefs(context).getLong(KEY_LAST_AT, 0L)

    /** 指定要显示的站点（空 = 全部已登录站点） */
    fun getPinnedSiteId(context: Context = GatewayApplication.getInstance()): String =
        prefs(context).getString(KEY_PINNED_SITE, "") ?: ""

    fun setPinnedSiteId(id: String, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putString(KEY_PINNED_SITE, id).apply()
    }

    /** 启动后台轮询（幂等） */
    fun start(context: Context = GatewayApplication.getInstance()) {
        if (!isEnabled(context)) return
        if (job?.isActive == true) return
        job = scope.launch {
            delay(10_000L)
            while (isActive) {
                runCatching { tick(context) }
                delay(getIntervalSec(context) * 1000L)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** 构建「和 APP 一样」的通知体：标题带绿灯+模型、正文分节 */
    private data class Built(val title: String, val text: String, val online: Boolean)

    private fun buildContent(
        pinnedLabel: String?,
        rows: List<Pair<String, RemoteClient.RemoteStatus>>
    ): Built {
        if (rows.isEmpty()) return Built("🔴 线上网关 · 无站点", "还没有已登录的站点", false)

        val primary = rows.firstOrNull { pinnedLabel != null && it.first == pinnedLabel } ?: rows.first()
        val st = primary.second
        val light = if (st.online) "🟢" else "⚪"
        val title = buildString {
            append("$light 线上网关 · ${primary.first}")
            if (st.online) {
                val model = st.runtimeActive.ifBlank { st.activeModel }
                if (model.isNotBlank()) append(" · $model")
            } else {
                append(" · 离线")
            }
        }

        val text = buildString {
            if (st.online) {
                append("端口").append(st.gatewayPort.ifBlank { "-" })
                append(" · ").append(if (st.running) "已运行" else "网关未开")
                if (st.version.isNotBlank()) append(" · v").append(st.version)
                if (st.uptimeSec > 0) {
                    val h = st.uptimeSec / 3600
                    val m = (st.uptimeSec % 3600) / 60
                    append(" · 运行 ").append(if (h > 0) "${h}h" else "${m}m")
                }
                append("\n")
                append("📊 当前会话  在途 ").append(st.inflightCount).append(" 个请求")
                append("\n")
                append("📈 当前模型  ").append(
                    (st.runtimeActive.ifBlank { st.activeModel }).ifBlank { "未指定" }
                )
                val addr = st.domain.ifBlank { st.serverIp }
                if (addr.isNotBlank()) {
                    append("\n")
                    append("🌐 地址  ").append(addr)
                }
            } else {
                append(st.message.ifBlank { "无法连接" })
            }

            // 多站点：其余站点逐行列出（与 APP 列表口径一致）
            if (rows.size > 1) {
                append("\n──────────")
                rows.forEach { (label, s) ->
                    append("\n")
                    append(if (s.online) "🟢" else "⚪").append(" ").append(label)
                    if (s.online) {
                        val m = s.runtimeActive.ifBlank { s.activeModel }
                        if (m.isNotBlank()) append(" · ").append(m)
                        if (s.inflightCount > 0) append(" · 在途").append(s.inflightCount)
                    } else {
                        append(" · 离线")
                    }
                }
            }
        }
        return Built(title, text, rows.any { it.second.online })
    }

    /** 一轮：拉站点状态 → 拼「APP 风格」通知 */
    suspend fun tick(context: Context = GatewayApplication.getInstance()) {
        val client = RemoteClient(context)
        val pinned = getPinnedSiteId(context)
        var sites = client.loadSites().filter { it.isLoggedIn() }
        if (pinned.isNotBlank()) sites = sites.filter { it.id == pinned }
        if (sites.isEmpty()) {
            cancelNotification(context)
            return
        }
        val rows = mutableListOf<Pair<String, RemoteClient.RemoteStatus>>()
        for (s in sites) {
            val label = s.name.ifBlank { s.normalizedBase() }
            val st = runCatching { client.fetchRemoteStatus(s) }.getOrNull()
                ?: RemoteClient.RemoteStatus(false, message = "请求失败")
            rows.add(label to st)
        }
        val built = buildContent(if (pinned.isNotBlank()) rows.firstOrNull()?.first else null, rows)
        prefs(context).edit()
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .putString(KEY_LAST_TEXT, built.text)
            .apply()
        showNotification(context, built.title, built.text, built.online)
    }

    private fun ensureChannel(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = android.app.NotificationChannel(
                    CHANNEL_ID,
                    "线上网关状态",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "显示已登录线上 Docker 网关的实时状态与当前模型"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(context: Context, title: String, body: String, online: Boolean): Notification {
        // 点击通知 → 打开 APP（本机通知同一交互；不引入新 Service/Receiver，避免扩大回归面）
        val pi = PendingIntent.getActivity(
            context, 0,
            Intent(context, com.qtwl.gateway.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: "")
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            // ★ 小图标与本机网关通知完全一致（v3.18.43 对齐）
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            // 让通知能展开：与本机通知同款大文本样式
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())
            .build()
    }

    @Volatile private var lastTitle: String = ""
    @Volatile private var lastBody: String = ""

    private fun showNotification(context: Context, title: String, body: String, online: Boolean) {
        // 内容没变就不重建（避免通知栏闪烁，与本机通知同一策略）
        if (title == lastTitle && body == lastBody) return
        lastTitle = title
        lastBody = body
        ensureChannel(context)
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(context, title, body, online))
        }
    }

    private fun cancelNotification(context: Context) {
        lastTitle = ""
        lastBody = ""
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
    }
}