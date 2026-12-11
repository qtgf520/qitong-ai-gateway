package com.qtwl.gateway.service

import android.app.PendingIntent
import android.app.Service
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.qtwl.gateway.GatewayApplication
import com.qtwl.gateway.MainActivity
import com.qtwl.gateway.R
import com.qtwl.gateway.utils.localizedText
import com.qtwl.gateway.gateway.GatewayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// ★★ 实时会话条目（歌词式，不持久化）★★
data class LiveSession(
    val id: Long = System.nanoTime(),
    val modelName: String,
    val requestPreview: String,
    val status: String = "发送",   // 发送 | 思考 | 回复
    val responsePreview: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

/**
 * 前台服务 —— 保持网关在后台持续运行，动态通知栏显示Token和流量
 */
class GatewayForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var gatewayService: GatewayService
    private var notificationJob: Job? = null
    private var wakeEnabled = false // 是否开启唤醒保活
    private var wakeLock: PowerManager.WakeLock? = null
    private var alarmKeepAliveJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        // ★★★ Android 15+ 前台服务启动超时修复：立即 startForeground()，避免5秒内未调用崩溃 ★★★
        // 关键：startForeground() 必须在 onCreate 最开头同步调用（不外包耗时逻辑），且 ServiceCompat 兼容
        val immediatePi = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val immediateNotification = NotificationCompat.Builder(this, GatewayApplication.CHANNEL_ID)
            .setContentTitle(localizedText("綦桐网关启动中...", "QiTong Gateway starting..."))
            .setContentText(localizedText("正在初始化...", "Initializing..."))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(immediatePi)
            .setOngoing(true)
            .build()
        // ★★★ 用 ServiceCompat.startForeground 兼容各版本，并显式声明前台服务类型 specialUse ★★★
        var fgStarted = false
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, immediateNotification,
                if (android.os.Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
            )
            fgStarted = true
        } catch (_: Exception) {
            // Android 13+ 未授予通知权限时可能抛异常——不能标记已启动，
            // 否则后续只走 notify() 会导致 ForegroundServiceDidNotStartInTimeException 崩溃
        }
        notificationInitialized = fgStarted

        val app = application as GatewayApplication
        gatewayService = GatewayService(app.database)
        // ★★★ v3.18.40：如用户开启过自动同步，服务启动后自动拉起后台同步循环（幂等）★★★
        runCatching { com.qtwl.gateway.sync.SyncScheduler.start(app) }
        wakeEnabled = getWakeEnabled()
        // ★★★ 恢复持久化的总流量统计（APP内使用）★★★ 通知栏流量不从持久化恢复，重启即清零
        totalUploadBytes.set(getSavedTraffic("total_upload"))
        totalDownloadBytes.set(getSavedTraffic("total_download"))
        // 通知栏流量从零开始（重启清零）
        trafficUploadBytes.set(0L)
        trafficDownloadBytes.set(0L)
        
        // ★★ 关屏保活：获取电源锁 + 定时Alarm唤醒 ★★
        if (wakeEnabled) {
            acquireWakeLock()
            scheduleAlarmKeepAlive()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 处理广播过来的唤醒/取消唤醒意图
        if (intent?.hasExtra(EXTRA_TOGGLE_WAKE) == true) {
            wakeEnabled = !wakeEnabled
            saveWakeEnabled(wakeEnabled)
            if (wakeEnabled) {
                acquireWakeLock()
                scheduleAlarmKeepAlive()
            } else {
                releaseWakeLock()
                cancelAlarmKeepAlive()
            }
        }

        // ★★ 处理退出按钮 ★★
        if (intent?.hasExtra("stop_service") == true) {
            gatewayService.stop()
            PipelineSpeedRunner.stop()  // ★ v3.18.37：停止后台测速引擎
            isServiceRunning = false
            saveGatewayRunningState(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        updateNotification()

        // ★★ 同步设置服务状态，确保ViewModel初始化时能读到正确值 ★★
        if (getGatewayWasRunning()) {
            isServiceRunning = true
        }

        serviceScope.launch {
            val port = getGatewayPort()
            if (getGatewayWasRunning()) {
                gatewayService.start(port = port)
                addDebugLog(" 自启网关已启动（上次运行中）")
                // ★★ v3.18.37：网关服务启动后自动开始后台流水线测速（服务常驻期间持续循环，UI 关闭不影响）★★
                try {
                    if (getAutoFailover()) {
                        addDebugLog(" 后台测速引擎启动（自动故障转移开启）")
                        PipelineSpeedRunner.start((application as GatewayApplication).database)
                    }
                } catch (e: Exception) {
                    addDebugLog(" 后台测速引擎启动失败: ${e.message}")
                }
            } else {
                addDebugLog(" 自启网关未启动（上次已关闭）")
            }
        }

        notificationJob?.cancel()
        notificationJob = serviceScope.launch {
            while (isActive) {
                delay(1000)
                updateNotification()
                // ★★★ 每10秒持久化流量统计 ★★★
                if (System.currentTimeMillis() % 10000 < 1000) saveTraffic()
            }
        }

        return START_STICKY
    }

    private var lastNotificationTitle: String = ""
    private var lastNotificationText: String = ""
    private var notificationInitialized = false

    private fun updateNotification() {
        val pendingIntent = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val port = getGatewayPort()

        // 从代理列表 JSON 中读取当前激活的代理（与APP内同步）
        val proxyListJson = getProxyListJson()
        var proxyText = localizedText("代理: 未开启", "Proxy: disabled")
        if (proxyListJson.isNotBlank()) {
            try {
                val arr = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                    .decodeFromString<kotlinx.serialization.json.JsonArray>(proxyListJson)
                for (elem in arr) {
                    val obj = elem.jsonObject
                    if (obj["enabled"]?.jsonPrimitive?.content == "true") {
                        val t = obj["type"]?.jsonPrimitive?.content ?: "HTTP"
                        val h = obj["host"]?.jsonPrimitive?.content ?: ""
                        val p = obj["port"]?.jsonPrimitive?.content ?: "0"
                        val u = obj["username"]?.jsonPrimitive?.content ?: ""
                        proxyText = localizedText("代理: ", "Proxy: ") + "$t $h:$p"
                        if (u.isNotBlank()) proxyText += " ($u)"
                        break
                    }
                }
            } catch (_: Exception) { }
        }

        // ★ 动态流量指示灯 — 累计模式，永不归零！仅通过时间戳判断活跃/空闲
        val upBytes = trafficUploadBytes.get()
        val downBytes = trafficDownloadBytes.get()
        val totalUp = totalUploadBytes.get()
        val totalDown = totalDownloadBytes.get()
        val hasTraffic = upBytes > 0 || downBytes > 0
        val now = System.currentTimeMillis()
        val idleSeconds = if (lastActivityTime > 0) (now - lastActivityTime) / 1000 else -1
        val isActive = idleSeconds >= 0 && idleSeconds < 30
        val nodeName = activeNodeName

        // 更新最后活跃时间（只在有流量时更新）
        if (upBytes > lastUploadBytes || downBytes > lastDownloadBytes) {
            lastActivityTime = now
            idleCount = 0
        } else if (hasTraffic) {
            idleCount++
        }
        lastUploadBytes = upBytes
        lastDownloadBytes = downBytes

        val text = buildString {
            append(localizedText("端口 ", "Port ")).append(port)
            append(localizedText("\n📊 当前会话 ", "\n📊 Current session ")).append("↑${formatBytes(upBytes)} ↓${formatBytes(downBytes)}")
            append(localizedText("\n📈 总统计 ", "\n📈 All-time totals ")).append("↑${formatBytes(totalUp)} ↓${formatBytes(totalDown)}")
            append("\n$proxyText")
        }
        val title = buildString {
            append(if (wakeEnabled) localizedText("綦桐网关保活", "QiTong Gateway (keep-alive)") else localizedText("綦桐网关", "QiTong Gateway"))
            if (nodeName.isNotBlank()) {
                val light = if (hasTraffic && isActive) " 🟢" else if (hasTraffic) " ⚪" else ""
                // ★★ 显示服务商ID：P服务商ID · 模型名 ★★
                val nodeDisplay = if (activeNodeProviderId > 0L) "P$activeNodeProviderId · $nodeName" else nodeName
                append(" ·$light $nodeDisplay")
            }
        }

        // ★★ 内容没变化不重建通知（避免通知栏闪烁）★★
        if (title == lastNotificationTitle && text == lastNotificationText) return
        lastNotificationTitle = title
        lastNotificationText = text

        // 唤醒/取消唤醒按钮
        val toggleWakeIntent = Intent(this, GatewayForegroundService::class.java).apply {
            putExtra(EXTRA_TOGGLE_WAKE, true)
        }
        val toggleWakePI = PendingIntent.getService(this, 2, toggleWakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        // ★★ 退出按钮 Intent：停止网关 + 前台服务 ★★
        val stopIntent = Intent(this, GatewayForegroundService::class.java).apply {
            putExtra("stop_service", true)
        }
        val stopPI = PendingIntent.getService(this, 3, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val notification = NotificationCompat.Builder(this, GatewayApplication.CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_sort_by_size,
                if (wakeEnabled) localizedText("取消唤醒", "Disable keep-alive") else localizedText("唤醒保活", "Enable keep-alive"), toggleWakePI)
            // ★★ 退出按钮（停止网关+前台服务）★★
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                localizedText("退出", "Exit"), stopPI)
            .build()

        // ★★ 首次用 startForeground 初始化，后续用 notify 更新避免闪烁 ★★
        if (!notificationInitialized) {
            try { startForeground(NOTIFICATION_ID, notification) } catch (_: Exception) {}
            notificationInitialized = true
        } else {
            try {
                val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.notify(NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        else -> "%.1fMB".format(bytes.toDouble() / (1024 * 1024))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        notificationJob?.cancel()
        alarmKeepAliveJob?.cancel()
        PipelineSpeedRunner.stop()  // ★ v3.18.37：服务销毁同步停止后台测速
        releaseWakeLock()
        cancelAlarmKeepAlive()
        gatewayService.stop()
        super.onDestroy()
    }

    // ★★ 关屏保活：WakeLock ★★
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            try {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "qitong:gateway_keepalive"
                ).apply {
                    setReferenceCounted(false)
                    acquire(30 * 60 * 1000L) // 最多30分钟自动释放
                }
                addDebugLog(" WakeLock acquired")
            } catch (_: Exception) { }
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (_: Exception) { }
        wakeLock = null
    }

    // ★★ 关屏保活：AlarmManager 定时唤醒（每5分钟自唤醒一次）★★
    private fun scheduleAlarmKeepAlive() {
        try {
            val alarmMgr = getSystemService(ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, GatewayForegroundService::class.java)
            val pi = PendingIntent.getService(this, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            alarmMgr.setRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + 300000,
                300000, // 每5分钟
                pi
            )
            addDebugLog(" Alarm keep-alive scheduled (5min)")
        } catch (_: Exception) { }
    }

    private fun cancelAlarmKeepAlive() {
        try {
            val alarmMgr = getSystemService(ALARM_SERVICE) as AlarmManager
            val intent = Intent(this, GatewayForegroundService::class.java)
            val pi = PendingIntent.getService(this, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            alarmMgr.cancel(pi)
            pi.cancel()
        } catch (_: Exception) { }
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        private const val PREF_NAME = "gateway_config"
        private const val KEY_GATEWAY_PORT = "gateway_port"
        private const val KEY_PROXY_ENABLED = "proxy_enabled"
        private const val KEY_PROXY_HOST = "proxy_host"
        private const val KEY_PROXY_PORT = "proxy_port"
        private const val KEY_PROXY_PROTOCOL = "proxy_protocol"
        private const val KEY_WAKE_ENABLED = "wake_enabled"
        private const val KEY_PROXY_LIST_JSON = "proxy_list_json"
        private const val KEY_DEBUG_MODE = "debug_mode"
        private const val KEY_AUTO_FAILOVER = "auto_failover"
        private const val KEY_FAILOVER_MODEL = "failover_model"
        private const val KEY_QTAI_SJ_ENABLED = "qtai_sj_enabled"
        private const val KEY_AUTO_CONTINUE_ON_LENGTH = "auto_continue_on_length"
        private const val KEY_QTAI_SJ_BRAIN = "qtai_sj_brain_model"
        private const val KEY_QTAI_SJ_NAME = "qtai_sj_name"
        private const val KEY_FORCED_MODEL = "forced_model"
        private const val KEY_LAST_REAL_MODEL = "last_real_model"
        private const val EXTRA_TOGGLE_WAKE = "toggle_wake"
        private const val KEY_TRAFFIC_UPLOAD = "traffic_upload"
        private const val KEY_TRAFFIC_DOWNLOAD = "traffic_download"
        private const val KEY_GATEWAY_RUNNING = "gateway_was_running" //  自启状态记录 
        private const val KEY_CONTINUOUS_CHAT = "continuous_chat" //  连续对话模式 
        private const val DISABLED_SKILLS = "disabled_skills" //  禁用的技能编码列表 
        private const val KEY_PIPELINE_INTERVAL = "pipeline_interval_minutes" //  自动测速间隔（分钟）
        // ★★★ v3.18.40 上游稳定性（对齐 Docker v1.318.9）
        private const val KEY_LIMITS_ENFORCED = "limits_enforced"                 // 服务商限流总开关（默认 false=不限）
        private const val KEY_SAME_MODEL_RETRY = "same_model_retry"               // 单把 key 最大尝试次数
        private const val KEY_RATE_LIMIT_RETRY = "rate_limit_retry"               // 429 时同 key 重试次数
        private const val KEY_KEY_RETRY_DELAY_MS = "key_retry_delay_ms"           // 换 key 基础间隔
        private const val PREFIX_PROVIDER_RPM = "provider_limit_"                 // provider_limit_<id>_rpm
        private const val PREFIX_PROVIDER_CONC = "provider_limit_"                // provider_limit_<id>_conc
        private const val DEFAULT_PORT = 8889
        private const val DEFAULT_PROXY_PORT = 7890

        // 运行时流量统计（由gateway更新）
        @Volatile var tokenPromptInput: Long = 0L
@Volatile var tokenCompletionOutput: Long = 0L
val trafficUploadBytes = java.util.concurrent.atomic.AtomicLong(0L)   //  通知栏显示（可重置）
val trafficDownloadBytes = java.util.concurrent.atomic.AtomicLong(0L) //  通知栏显示（可重置）
val totalUploadBytes = java.util.concurrent.atomic.AtomicLong(0L)     //  APP内总统计（持久化不重置）
val totalDownloadBytes = java.util.concurrent.atomic.AtomicLong(0L)   //  APP内总统计（持久化不重置）
        @Volatile var isServiceRunning: Boolean = false  // 由 start/stop 同步更新

        @Volatile var activeNodeName: String = ""
        @Volatile var activeNodeProviderId: Long = 0L  //  当前活跃模型的服务商ID（通知栏显示P服务商ID·模型名）
        @Volatile var lastUploadBytes: Long = 0L
        @Volatile var lastDownloadBytes: Long = 0L
        @Volatile var idleCount: Int = 0
        @Volatile var lastActivityTime: Long = 0L  //  最后活跃时间戳（毫秒）

        // ★★★ v3.18.40 通道动态观测（对齐 Docker v1.318.9 第⑥点）★★★
        //   · inFlight：当前在途请求数（请求进 → +1，出 → -1）
        //   · lastModelAt：每个模型最近一次被调用的时间戳（只读观测，绝不写 active_model_key）
        //   纯观测指标，不参与任何调度决策，零副作用。
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val inFlightPeak = java.util.concurrent.atomic.AtomicInteger(0)
        val lastModelAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /** 请求进入：计数 +1 并刷新峰值 */
        fun beginRequest() {
            val now = inFlight.incrementAndGet()
            if (now > inFlightPeak.get()) inFlightPeak.set(now)
            lastActivityTime = System.currentTimeMillis()
        }

        /** 请求结束：计数 -1，不低于 0 */
        fun endRequest() {
            if (inFlight.decrementAndGet() < 0) inFlight.set(0)
            lastActivityTime = System.currentTimeMillis()
        }

        /** 记录某模型被调用（key = "providerId::modelId"） */
        fun markModelUsed(providerId: Long, modelId: String) {
            lastModelAt[com.qtwl.gateway.data.model.ModelRouteKey.encode(providerId, modelId)] =
                System.currentTimeMillis()
        }

        /** 读取「最近 N 秒内活跃过的模型 key」 */
        fun activeModelsWithin(seconds: Int): List<String> {
            val cutoff = System.currentTimeMillis() - seconds * 1000L
            return lastModelAt.entries.filter { it.value >= cutoff }.map { it.key }
        }

        /** 清零通道动态统计（用户在 UI 上点「重置」时用） */
        fun resetChannelRuntime() {
            inFlight.set(0)
            inFlightPeak.set(0)
            lastModelAt.clear()
        }

        // ★★ 当前网关实例（供预测预热/远程调用）★★
        @Volatile var currentGatewayService: com.qtwl.gateway.gateway.GatewayService? = null

        // ★ Debug 日志（环形缓冲区，保留最近20条）
        @Volatile var debugLogBuffer = mutableListOf<String>()
        private const val MAX_DEBUG_LOG = 20
        
        // ★★ 实时会话条目（最近10条，不持久化）★★
        private val _liveSessions = mutableListOf<LiveSession>()
        private const val MAX_LIVE_SESSIONS = 10
        val liveSessions: List<LiveSession> get() = synchronized(_liveSessions) { _liveSessions.toList() }
        
        fun addLiveSession(session: LiveSession) {
            synchronized(_liveSessions) {
                _liveSessions.add(0, session)
                if (_liveSessions.size > MAX_LIVE_SESSIONS) {
                    _liveSessions.removeAt(_liveSessions.size - 1)
                }
            }
        }
        
        fun updateLiveSession(id: Long, status: String, responsePreview: String = "") {
            synchronized(_liveSessions) {
                val idx = _liveSessions.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    val old = _liveSessions[idx]
                    _liveSessions[idx] = old.copy(
                        status = status,
                        responsePreview = if (responsePreview.isNotBlank()) responsePreview else old.responsePreview
                    )
                }
            }
        }
        
        fun clearLiveSessions() {
            synchronized(_liveSessions) { _liveSessions.clear() }
        }

        fun addDebugLog(msg: String) {
            synchronized(debugLogBuffer) {
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                // 带上当前流量统计
                val up = trafficUploadBytes.get()
                val down = trafficDownloadBytes.get()
                val trafficInfo = if (up > 0 || down > 0) " ${formatBytesStatic(up)} ${formatBytesStatic(down)}" else ""
                debugLogBuffer.add("[$time$trafficInfo] $msg")
                if (debugLogBuffer.size > MAX_DEBUG_LOG) {
                    debugLogBuffer.removeAt(0)
                }
            }
        }
        fun getDebugLogs(): List<String> = synchronized(debugLogBuffer) { debugLogBuffer.toList() }
        fun clearDebugLogs() { synchronized(debugLogBuffer) { debugLogBuffer.clear() } }

        private fun formatBytesStatic(bytes: Long): String = when {
            bytes < 1024 -> "${bytes}B"
            bytes < 1024 * 1024 -> "${bytes / 1024}KB"
            else -> "%.1fMB".format(bytes.toDouble() / (1024 * 1024))
        }

        fun saveDebugMode(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_DEBUG_MODE, enabled).apply()
        }
        fun getDebugMode(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_DEBUG_MODE, false)

        fun saveAutoFailover(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_AUTO_FAILOVER, enabled).apply()
        }
        fun getAutoFailover(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_AUTO_FAILOVER, false)

        /**  v3.19.0：输出截断自动续写开关（finish_reason=length 时自动再请求一次） */
        fun saveAutoContinueOnLength(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_AUTO_CONTINUE_ON_LENGTH, enabled).apply()
        }
        fun getAutoContinueOnLength(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_AUTO_CONTINUE_ON_LENGTH, false)

        // ★★★ v3.18.40 上游稳定性配置读取（对齐 Docker v1.318.9）
        /** 服务商限流总开关：默认 false = 完全不限、不排队（延续 APP「聊天不断线」底线） */
        fun getLimitsEnforced(): Boolean =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_LIMITS_ENFORCED, false)

        fun saveLimitsEnforced(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_LIMITS_ENFORCED, enabled).apply()
        }

        /** 单把 key 最大尝试次数（含首次），默认 2；仅在多 key 或可重试错误时才有第二次 */
        fun getSameModelRetry(): Int =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_SAME_MODEL_RETRY, 2).coerceIn(1, 4)

        fun saveSameModelRetry(n: Int) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putInt(KEY_SAME_MODEL_RETRY, n.coerceIn(1, 4)).apply()
        }

        /** 429 时同 key 重试等待上限（毫秒），默认 2500 */
        fun getRateLimitRetryDelayMs(): Long =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_RATE_LIMIT_RETRY, 2500).toLong().coerceIn(0L, 10_000L)

        /** 换 key 基础间隔（毫秒），默认 600 */
        fun getKeyRetryDelayMs(): Long =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_KEY_RETRY_DELAY_MS, 600).toLong().coerceIn(0L, 5_000L)

        /** 服务商每分钟请求上限，0 = 不限（默认 0） */
        fun getProviderRpmLimit(providerId: Long): Int =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getInt("${PREFIX_PROVIDER_RPM}${providerId}_rpm", 0).coerceAtLeast(0)

        fun saveProviderRpmLimit(providerId: Long, rpm: Int) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putInt("${PREFIX_PROVIDER_RPM}${providerId}_rpm", rpm.coerceAtLeast(0)).apply()
        }

        /** 服务商并发上限，0 = 不限（默认 0） */
        fun getProviderConcurrencyLimit(providerId: Long): Int =
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getInt("${PREFIX_PROVIDER_CONC}${providerId}_conc", 0).coerceAtLeast(0)

        fun saveProviderConcurrencyLimit(providerId: Long, conc: Int) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putInt("${PREFIX_PROVIDER_CONC}${providerId}_conc", conc.coerceAtLeast(0)).apply()
        }

        fun saveQtaiSjEnabled(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_QTAI_SJ_ENABLED, enabled).apply()
        }
        fun getQtaiSjEnabled(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_QTAI_SJ_ENABLED, true)

        /**  qtai-sj 绑定的脑子模型ID  */
    fun saveQtaiSjBrain(modelId: String) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_QTAI_SJ_BRAIN, modelId).apply()
    }
    fun getQtaiSjBrain(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_QTAI_SJ_BRAIN, "") ?: ""
    
    /**  qtai-sj 人格名称（动态绑定，用户可自定义）  */
    fun saveQtaiSjName(name: String) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_QTAI_SJ_NAME, name).apply()
    }
    fun getQtaiSjName(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_QTAI_SJ_NAME, "") ?: ""

    // ★★ 连续对话模式 ★★
    fun setContinuousChat(enabled: Boolean) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_CONTINUOUS_CHAT, enabled).apply()
    }
    fun isContinuousChat(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_CONTINUOUS_CHAT, false)

    // ★★ 禁用技能列表（逗号分隔编码） ★★
    fun setDisabledSkills(skills: Set<String>) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(DISABLED_SKILLS, skills.joinToString(",")).apply()
    }
    fun getDisabledSkills(): Set<String> {
        val raw = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(DISABLED_SKILLS, "") ?: ""
        return raw.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
    }
    fun isSkillEnabled(code: String): Boolean = code !in getDisabledSkills()

    /**  自动测速间隔（分钟），默认30分钟，范围5~240  */
    fun savePipelineInterval(minutes: Int) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putInt(KEY_PIPELINE_INTERVAL, minutes.coerceIn(5, 240)).apply()
    }
    fun getPipelineInterval(): Int = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_PIPELINE_INTERVAL, 30).coerceIn(5, 240)
    
    fun saveForcedModel(modelId: String) {
        // ★ 保存上一个真实模型（用于qtai-sj选中时知道用户选过什么模型）
        val current = getForcedModel()
        if (current != "qtai-sj" && current.isNotBlank() && current != modelId) {
            saveLastRealModel(current)
        }
        if (modelId == "qtai-sj" && current != "qtai-sj" && current.isNotBlank()) {
            saveLastRealModel(current)
        }
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_FORCED_MODEL, modelId).apply()
        // ★★★ 同步维护强制故障多转移池 ★★★
        // 注意：清空强制模型（""）时【不再清空整个池】——用户多选的强制故障池必须持久保留，
        // 否则重启APP或取消强制切换后，精心设置的故障转移列表会全部丢失！
        if (modelId.isBlank()) {
            // 只清空强制模型，保留强制池（池是用户手动多选的故障转移列表）
            // 不调用 saveForcedPool(emptyList())，避免误清空用户配置
        } else {
            val pool = getForcedPool().toMutableList()
            if (pool.contains(modelId)) pool.remove(modelId)
            pool.add(0, modelId)  // 最新强制模型放到首位
            saveForcedPool(pool)
        }
    }
    fun getForcedModel(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_FORCED_MODEL, "") ?: ""

    // ★★★ 强制故障多转移池（多选，逗号分隔，可无限加）★★★
    private const val KEY_FORCED_POOL = "forced_pool"
    /** 获取强制故障池（有序，第一个为默认模型） */
    fun getForcedPool(): List<String> {
        val raw = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_FORCED_POOL, "") ?: ""
        return raw.split(",").filter { it.isNotBlank() }.map { it.trim() }.distinct()
    }
    /** 保存强制故障池 */
    fun saveForcedPool(pool: List<String>) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
            .putString(KEY_FORCED_POOL, pool.distinct().joinToString(",")).apply()
    }
    /** 从池中追加一个模型 */
    fun addToForcedPool(modelKey: String) {
        if (modelKey.isBlank()) return
        val pool = getForcedPool().toMutableList()
        pool.add(modelKey)
        saveForcedPool(pool)
        // 同时设为当前强制模型
        saveForcedModel(modelKey)
    }
    /** 从池中移除一个模型 */
    fun removeFromForcedPool(modelKey: String) {
        val pool = getForcedPool().toMutableList()
        pool.remove(modelKey)
        saveForcedPool(pool)
        // 若移除的是当前强制模型，切到池内下一个；池空则清空强制
        if (getForcedModel() == modelKey) {
            if (pool.isNotEmpty()) saveForcedModel(pool.first())
            else saveForcedModel("")
        }
    }
    fun saveLastRealModel(modelId: String) {
        GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_LAST_REAL_MODEL, modelId).apply()
    }
    fun getLastRealModel(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_LAST_REAL_MODEL, "") ?: ""

        fun saveFailoverModel(modelId: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_FAILOVER_MODEL, modelId).apply()
        }
        fun getFailoverModel(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_FAILOVER_MODEL, "") ?: ""

        fun saveGatewayPort(port: Int) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putInt(KEY_GATEWAY_PORT, port).apply()
        }
        fun getGatewayPort(): Int = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_GATEWAY_PORT, DEFAULT_PORT)

        fun saveGatewayConfig(key: String, value: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString("config_$key", value).apply()
        }
        fun getGatewayConfig(key: String, default: String = ""): String {
            return GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString("config_$key", default) ?: default
        }

        fun saveProxyEnabled(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_PROXY_ENABLED, enabled).apply()
        }
        fun isProxyEnabled(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_PROXY_ENABLED, false)

        fun saveProxyConfig(protocol: String, host: String, port: Int, username: String = "", password: String = "") {
            val e = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
            e.putString(KEY_PROXY_PROTOCOL, protocol).putString(KEY_PROXY_HOST, host).putInt(KEY_PROXY_PORT, port).apply()
        }
        fun getProxyHost(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_PROXY_HOST, "127.0.0.1") ?: "127.0.0.1"
        fun getProxyPort(): Int = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getInt(KEY_PROXY_PORT, DEFAULT_PROXY_PORT)
        fun getProxyProtocol(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_PROXY_PROTOCOL, "HTTP") ?: "HTTP"

        fun saveProxyListJson(json: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putString(KEY_PROXY_LIST_JSON, json).apply()
        }
        fun getProxyListJson(): String = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getString(KEY_PROXY_LIST_JSON, "") ?: ""

        private fun saveWakeEnabled(enabled: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply()
        }
        private fun getWakeEnabled(): Boolean = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_WAKE_ENABLED, false)

        /** ★ 设置页唤醒保活开关：写入配置；开启时同时启动常驻服务（服务内部读配置自动获取唤醒锁+定时唤醒） */
        fun setWakeKeepAlive(enabled: Boolean) {
            saveWakeEnabled(enabled)
            if (enabled) {
                // 启动前台服务：onStartCommand 会读取 wakeEnabled=true 自动 acquireWakeLock + scheduleAlarmKeepAlive
                start()
            } else {
                // 发广播让运行中的服务释放唤醒锁
                try {
                    val ctx = GatewayApplication.getInstance()
                    val intent = Intent(ctx, GatewayForegroundService::class.java).putExtra(EXTRA_TOGGLE_WAKE, true)
                    ctx.startService(intent)
                } catch (_: Exception) { }
            }
        }
        fun isWakeKeepAliveEnabled(): Boolean = getWakeEnabled()

        fun start() {
            val ctx = GatewayApplication.getInstance()
            val intent = Intent(ctx, GatewayForegroundService::class.java)
            try {
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    ContextCompat.startForegroundService(ctx, intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Exception) {
                // Android 12+ 后台启动前台服务受限，可能抛 ForegroundServiceStartNotAllowedException
                try { ctx.startService(intent) } catch (_: Exception) { }
            }
        }
        fun stop() {
            GatewayApplication.getInstance().stopService(Intent(GatewayApplication.getInstance(), GatewayForegroundService::class.java))
        }

        // ★★ 自启状态记录 ★★
        fun saveGatewayRunningState(isRunning: Boolean) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putBoolean(KEY_GATEWAY_RUNNING, isRunning).apply()
        }
        
        fun getGatewayWasRunning(): Boolean = GatewayApplication.getInstance()
            .getSharedPreferences(PREF_NAME, 0).getBoolean(KEY_GATEWAY_RUNNING, false)

        // ★ API密钥验证配置
        fun getRequireApiKey(): Boolean = getGatewayConfig("require_api_key", "false").toBooleanStrictOrNull() ?: false
        fun saveRequireApiKey(enabled: Boolean) = saveGatewayConfig("require_api_key", enabled.toString())
        fun getAllowedApiKeys(): Set<String> {
            val keysStr = getGatewayConfig("allowed_api_keys", "")
            return keysStr.split(",").map { it.trim() }.filter { it.isNotBlank() }.toSet()
        }
        fun saveAllowedApiKeys(keys: Set<String>) = saveGatewayConfig("allowed_api_keys", keys.joinToString(","))

        // ★★★ 流量统计持久化（总流量持久化，通知栏流量不持久化）★★★
        fun saveTraffic() {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putLong(KEY_TRAFFIC_UPLOAD + "_total", totalUploadBytes.get())
                .putLong(KEY_TRAFFIC_DOWNLOAD + "_total", totalDownloadBytes.get())
                .apply()
        }
        fun getSavedTraffic(type: String): Long {
            val sp = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
            val key = when (type) {
                "total_upload" -> KEY_TRAFFIC_UPLOAD + "_total"
                "total_download" -> KEY_TRAFFIC_DOWNLOAD + "_total"
                else -> return 0L
            }
            return try {
                sp.getLong(key, 0L)
            } catch (e: ClassCastException) {
                // ★★★ 兼容旧版：之前可能存成了String，解析为Long ★★★
                sp.getString(key, "0")?.toLongOrNull() ?: 0L
            }
        }
        
        /**  切换模型时调用：通知栏流量清零重新累计，APP内总统计不变  */
        fun resetNotificationTraffic() {
            trafficUploadBytes.set(0L)
            trafficDownloadBytes.set(0L)
        }
        
        /**  清除全部总统计（总上传+总下载+持久化） */
        fun clearTotalTraffic() {
            totalUploadBytes.set(0L)
            totalDownloadBytes.set(0L)
            trafficUploadBytes.set(0L)
            trafficDownloadBytes.set(0L)
            // 清除持久化
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putLong(KEY_TRAFFIC_UPLOAD + "_total", 0L)
                .putLong(KEY_TRAFFIC_DOWNLOAD + "_total", 0L)
                .apply()
        }
        
        // ★★ 多实例管理 ★★
        private const val KEY_INSTANCES = "gateway_instances"
        private const val KEY_CURRENT_INSTANCE = "current_instance"
        
        /** 获取所有实例名称列表 */
        fun getInstances(): List<String> {
            val raw = GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getString(KEY_INSTANCES, "default") ?: "default"
            return raw.split(",").filter { it.isNotBlank() }.distinct()
        }
        
        /** 保存实例名称列表 */
        fun saveInstances(instances: List<String>) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putString(KEY_INSTANCES, instances.joinToString(","))
                .apply()
        }
        
        /** 获取当前活跃实例 */
        fun getCurrentInstance(): String {
            return GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getString(KEY_CURRENT_INSTANCE, "default") ?: "default"
        }
        
        /** 设置当前活跃实例 */
        fun saveCurrentInstance(name: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putString(KEY_CURRENT_INSTANCE, name).apply()
        }
        
        /** 添加新实例 */
        fun addInstance(name: String) {
            val instances = getInstances().toMutableList()
            if (!instances.contains(name)) {
                instances.add(name)
                saveInstances(instances)
            }
            saveCurrentInstance(name)
        }
        
        /** 删除实例 */
        fun removeInstance(name: String) {
            val instances = getInstances().filter { it != name }.toMutableList()
            if (instances.isEmpty()) {
                instances.add("default")
            }
            saveInstances(instances)
            if (getCurrentInstance() == name) {
                saveCurrentInstance(instances.first())
            }
        }
        
        // ★★ modelMap 别名映射（实例级别）★★
        fun saveModelMap(instance: String, mapJson: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putString("model_map_$instance", mapJson).apply()
        }
        
        fun getModelMap(instance: String): String {
            return GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getString("model_map_$instance", "") ?: ""
        }
        
        // ★★ 远程日志上报地址 ★★
        fun saveLogServer(instance: String, url: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putString("log_server_$instance", url).apply()
        }
        
        fun getLogServer(instance: String): String {
            return GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getString("log_server_$instance", "") ?: ""
        }
        
        // ★★ 服务商自定义ID（pID可自定义显示，SharedPreferences 映射，避免数据库迁移）★★
        private fun providerCustomIdKey(providerId: Long) = "provider_custom_id_$providerId"
        fun saveProviderCustomId(providerId: Long, customId: String) {
            GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0).edit()
                .putString(providerCustomIdKey(providerId), customId.trim()).apply()
        }
        fun getProviderCustomId(providerId: Long): String {
            return GatewayApplication.getInstance().getSharedPreferences(PREF_NAME, 0)
                .getString(providerCustomIdKey(providerId), "") ?: ""
        }
        fun getProviderDisplayId(providerId: Long): String {
            val custom = getProviderCustomId(providerId)
            return if (custom.isNotBlank()) custom else providerId.toString()
        }

        // ★★ 后台保活优化：常驻前台服务 + 高版本Android稳定 ★★
        @Volatile var isKeepAliveOptimized = false

        // ============================================================
        // ★★ 预测式预热管理器 —— 思考阶段预判下一模型，提前预热连接 ★★
        // ============================================================
        private class PredictivePrewarmManager(
            private val gatewayService: com.qtwl.gateway.gateway.GatewayService,
            private val serviceScope: kotlinx.coroutines.CoroutineScope
        ) {
            private var lastThinkingModel: String? = null
            private var lastThinkingProvider: Long = 0L
            private var lastRequestType: String? = null
            private var prewarmJob: kotlinx.coroutines.Job? = null
            /** 思考开始：记录当前模型特征，预测下一模型并启动预热 */
            fun onThinkingStarted(modelId: String, providerId: Long, requestType: String) {
                lastThinkingModel = modelId
                lastThinkingProvider = providerId
                lastRequestType = requestType
                predictAndPrewarm()
            }
            /** 基于强制池/测速榜预测下一模型并预热连接 */
            private fun predictAndPrewarm() {
                val nextModel = predictNextModel() ?: return
                prewarmJob?.cancel()
                prewarmJob = serviceScope.launch {
                    gatewayService.prewarmConnection(nextModel, timeoutMs = 5000)
                }
                addDebugLog("🔮 预测预热: 下一模型 $nextModel → 已启动连接预热")
            }
            /** 预测策略：①强制池下一个 ②测速榜下一个 ③兜底 qtai-sj */
            private fun predictNextModel(): String? {
                val forcedPool = getForcedPool()
                if (forcedPool.isNotEmpty()) {
                    val currentIdx = forcedPool.indexOfFirst { it == lastThinkingModel }
                    if (currentIdx >= 0 && currentIdx + 1 < forcedPool.size) {
                        return forcedPool[currentIdx + 1]
                    }
                    return forcedPool.firstOrNull()
                }
                val speedRank = runCatching { gatewayService.getSpeedRanking() }.getOrNull().orEmpty()
                if (speedRank.isNotEmpty()) {
                    val currentIdx = speedRank.indexOfFirst { it.modelId == lastThinkingModel }
                    if (currentIdx >= 0 && currentIdx + 1 < speedRank.size) {
                        return speedRank[currentIdx + 1].modelId
                    }
                    return speedRank.firstOrNull()?.modelId
                }
                return if (getQtaiSjEnabled()) "qtai-sj" else null
            }
            /** 切换完成：清理状态 */
            fun onSwitchCompleted() {
                prewarmJob?.cancel()
                prewarmJob = null
                lastThinkingModel = null
                lastThinkingProvider = 0L
                lastRequestType = null
            }
            /** 销毁 */
            fun destroy() {
                prewarmJob?.cancel()
                prewarmJob = null
            }
        }
        @Volatile private var predictivePrewarmManager: PredictivePrewarmManager? = null

        /**
         * 思考阶段通知：记录当前模型特征 → 预测下一模型 → 预热连接
         * 供 GatewayService qtai-sj 大脑思考段调用
         */
        fun notifyThinkingStarted(gatewayService: com.qtwl.gateway.gateway.GatewayService, modelId: String, providerId: Long, requestType: String) {
            try {
                val mgr = predictivePrewarmManager
                    ?: PredictivePrewarmManager(gatewayService, kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)).also {
                        predictivePrewarmManager = it
                    }
                mgr.onThinkingStarted(modelId, providerId, requestType)
            } catch (_: Exception) { }
        }
        /** 切换完成：清理预热状态 */
        fun notifySwitchCompleted() {
            try {
                predictivePrewarmManager?.onSwitchCompleted()
            } catch (_: Exception) { }
        }
    }
}