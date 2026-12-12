package com.qtwl.gateway.remote

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import com.qtwl.gateway.GatewayApplication
import com.qtwl.gateway.service.GatewayForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 线上网关状态同步器（v3.18.41）
 *
 * 需求原文：「后期可以设置通知栏线上状态，模型切换了啥可以直接同步过来」
 *
 * 实现：
 *   · 后台定时（默认 60 秒，可关）拉取已登录站点的 GET /api/status
 *   · 把「在线/版本/当前模型/在途数/运行时长」拼成一行，挂到本机通知栏独立通知
 *   · 模型切换了以后，下一轮拉取就能看到新模型名 → 等于「模型切换直接同步过来」
 *   · 全失败/无站点时自动撤掉该通知，不做噪音
 *
 * 设计原则：
 *   · 默认关闭（remote_status_notify，避免升级后突然多一条通知）
 *   · 独立通知 ID，绝不干扰网关自身的前台服务通知
 *   · 后台协程用 SupervisorJob，异常不外溢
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

    // ★ v3.18.42 指定要显示的站点（空 = 全部已登录站点）
    fun getPinnedSiteId(context: Context = GatewayApplication.getInstance()): String =
        prefs(context).getString(KEY_PINNED_SITE, "") ?: ""

    fun setPinnedSiteId(id: String, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putString(KEY_PINNED_SITE, id).apply()
    }

    fun getLastAt(context: Context = GatewayApplication.getInstance()): Long =
        prefs(context).getLong(KEY_LAST_AT, 0L)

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

    /** 一轮：拉所有已登录站点状态 → 拼文案 → 刷通知 */
    suspend fun tick(context: Context = GatewayApplication.getInstance()) {
        val client = RemoteClient(context)
        val pinned = getPinnedSiteId(context)
        var sites = client.loadSites().filter { it.isLoggedIn() }
        // ★ v3.18.42 若指定了某站，只显示该站
        if (pinned.isNotBlank()) {
            sites = sites.filter { it.id == pinned }
        }
        if (sites.isEmpty()) {
            cancelNotification(context)
            return
        }
        val parts = mutableListOf<String>()
        var anyOnline = false
        for (s in sites) {
            val st = runCatching { client.fetchRemoteStatus(s) }.getOrNull()
                ?: continue
            if (st.online) anyOnline = true
            val label = s.name.ifBlank { s.normalizedBase() }
            parts.add("$label ${st.summary()}")
        }
        val text = parts.joinToString("\n").ifBlank { "无可用站点" }
        prefs(context).edit()
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .putString(KEY_LAST_TEXT, text)
            .apply()
        if (!anyOnline && parts.isEmpty()) {
            cancelNotification(context)
        } else {
            showNotification(context, if (anyOnline) "🟢 线上网关状态" else "🔴 线上网关离线", text)
        }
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

    /** 用 NotificationChannel 兼容包构建（项目已有 androidx 依赖） */
    private fun buildNotification(context: Context, title: String, body: String): Notification {
        val pi = android.app.PendingIntent.getActivity(
            context, 0,
            android.content.Intent(context, com.qtwl.gateway.MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val b = androidx.core.app.NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body.lineSequence().firstOrNull() ?: "")
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
        return b.build()
    }

    private fun showNotification(context: Context, title: String, body: String) {
        ensureChannel(context)
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(context, title, body))
        }
    }

    private fun cancelNotification(context: Context) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
        }
    }
}