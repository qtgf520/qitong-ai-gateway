package com.qtwl.gateway.sync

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
 * 多设备同步 · 自动实时同步调度器（v3.18.40）
 *
 * 需求原文：「可添加远程自动实时同步数据」——即打开后后台按间隔自动跑，
 * 不需要用户每次手动点「同步」。设计要点：
 *
 *   · 【默认关闭】auto_sync_enabled 默认 false，用户显式开启才跑；
 *   · 【只在有启用通道时跑】没配通道直接空转，不消耗资源；
 *   · 【守护协程】使用 SupervisorJob，异常不拖垮整个服务；
 *   · 【与手动同步互斥】isSyncing 标记，避免同一目录并发读写造成半截文件；
 *   · 【间隔可配】auto_sync_interval_minutes，默认 10 分钟（5..120）。
 */
object SyncScheduler {

    private const val PREF = "gateway_config"
    private const val KEY_ENABLED = "auto_sync_enabled"
    private const val KEY_INTERVAL = "auto_sync_interval_minutes"
    private const val KEY_LAST_AT = "auto_sync_last_at"
    private const val KEY_LAST_RESULT = "auto_sync_last_result"
    private const val KEY_WIFI_ONLY = "auto_sync_wifi_only"

    @Volatile private var job: Job? = null
    @Volatile var isSyncing: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun prefs(context: Context) = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isEnabled(context: Context = GatewayApplication.getInstance()): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(enabled: Boolean, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) start(context) else stop()
    }

    fun getIntervalMinutes(context: Context = GatewayApplication.getInstance()): Int =
        prefs(context).getInt(KEY_INTERVAL, 10).coerceIn(5, 120)

    fun setIntervalMinutes(min: Int, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putInt(KEY_INTERVAL, min.coerceIn(5, 120)).apply()
    }

    fun isWifiOnly(context: Context = GatewayApplication.getInstance()): Boolean =
        prefs(context).getBoolean(KEY_WIFI_ONLY, false)

    fun setWifiOnly(v: Boolean, context: Context = GatewayApplication.getInstance()) {
        prefs(context).edit().putBoolean(KEY_WIFI_ONLY, v).apply()
    }

    fun getLastAt(context: Context = GatewayApplication.getInstance()): Long =
        prefs(context).getLong(KEY_LAST_AT, 0L)

    fun getLastResult(context: Context = GatewayApplication.getInstance()): String =
        prefs(context).getString(KEY_LAST_RESULT, "") ?: ""

    /** 启动自动同步循环（幂等，重复调用不会起多个） */
    fun start(context: Context = GatewayApplication.getInstance()) {
        if (!isEnabled(context)) return
        if (job?.isActive == true) return
        job = scope.launch {
            // 启动后先等 20 秒，避免和 App 启动时的其它初始化抢资源
            delay(20_000L)
            while (isActive) {
                val interval = getIntervalMinutes(context).coerceIn(5, 120)
                runCatching { runOnce(context) }
                delay(interval * 60_000L)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** 立即跑一轮（供自动循环与「立即同步」共用） */
    suspend fun runOnce(context: Context = GatewayApplication.getInstance()): SyncResult? {
        if (isSyncing) return null
        // WiFi 限定
        if (isWifiOnly(context) && !isOnWifi(context)) return null
        val engine = SyncEngine(context)
        val channels = engine.loadChannels().filter { it.enabled }
        if (channels.isEmpty()) return null
        isSyncing = true
        var last: SyncResult? = null
        val notes = mutableListOf<String>()
        try {
            for (ch in channels) {
                val r = runCatching { engine.syncNow(ch) }.getOrNull()
                if (r != null) {
                    last = r
                    notes.add("${ch.name.ifBlank { ch.summary() }}: ${if (r.ok) "成功" else "失败 ${r.message}"}")
                }
            }
        } finally {
            isSyncing = false
            prefs(context).edit()
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .putString(KEY_LAST_RESULT, notes.joinToString("；").take(300))
                .apply()
        }
        return last
    }

    private fun isOnWifi(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)
}
