package com.qtwl.gateway

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.qtwl.gateway.data.db.AppDatabase
import com.qtwl.gateway.service.GatewayForegroundService
import com.qtwl.gateway.utils.TranslationManager
import com.qtwl.gateway.utils.CrashHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class GatewayApplication : Application() {

    /** 全局数据库实例 */
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }

    /** 应用级协程作用域 */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * 主题配置是否已从 SharedPreferences 读入。
     *
     * 为什么需要：Activity 会因旋转屏幕、切换深色模式、分屏、字号变化而重建，
     * 每次重建都会走 onCreate。如果每次都调 ThemeState.load()，
     * 而用户刚用 setStyle() 改了内存里的值（SP 的 apply 是异步落盘），
     * load() 可能读到旧值，表现为「切了主题一旋转又变回去」。
     * 用进程级标记保证整个进程生命周期内只读一次 SP。
     */
    var themeLoaded: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        CrashHandler.init(this)  // ★ 初始化全局崩溃捕获
        TranslationManager.init(this)  // ★ 初始化多语言
        createNotificationChannel()
        // ★★ 初始化 Shizuku（本地模型保活用），授权状态变化时自动更新 ★★
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky {
                // Shizuku 服务连接后自动请求权限（本地模型需要）
                try { rikka.shizuku.Shizuku.requestPermission(1001) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        // ★★ 启动本地模型保活心跳（后台线程轮询，检测 server 是否掉线并尝试拉起）★★
        applicationScope.launch(Dispatchers.IO) {
            var lastLocalRunning = false
            while (true) {
                kotlinx.coroutines.delay(30_000)  // 每30秒检查一次
                try {
                    if (rikka.shizuku.Shizuku.pingBinder()) {
                        val isRunning = com.qtwl.gateway.local.LocalModelManager.refreshStatus()
                        if (lastLocalRunning && !isRunning) {
                            // 曾运行但掉了 → 尝试自愈（重新拉起 server）
                            kotlinx.coroutines.withContext(Dispatchers.IO) {
                                com.qtwl.gateway.local.LocalModelManager.autoRestart()
                            }
                        }
                        lastLocalRunning = isRunning
                    }
                } catch (_: Throwable) {}
            }
        }
        // ★★ 从 SharedPreferences 恢复上次网关运行状态（进程重建时最可靠的初始化）★★
        if (GatewayForegroundService.getGatewayWasRunning()) {
            GatewayForegroundService.isServiceRunning = true
        }
        // ★★ 恢复定时备份 WorkManager 调度 ★★
        if (GatewayForegroundService.getGatewayConfig("auto_backup_enabled", "false").toBoolean()) {
            val hour = GatewayForegroundService.getGatewayConfig("auto_backup_hour", "3").toIntOrNull() ?: 3
            val minute = GatewayForegroundService.getGatewayConfig("auto_backup_minute", "0").toIntOrNull() ?: 0
            com.qtwl.gateway.data.db.AutoBackupWorker.schedule(this, hour, minute)
        }
    }

    private fun createNotificationChannel() {
        // ★ Android 8.0 (API 26)+ 才需要 NotificationChannel；Android 6/7 直接跳过
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_description)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val CHANNEL_ID = "gateway_service_channel"
        @Volatile
        private var instance: GatewayApplication? = null
        fun getInstance(): GatewayApplication =
            instance ?: throw IllegalStateException("GatewayApplication not initialized")

        /**
         * ★ v3.18.46 长按图标快捷方式的一次性跳转意图。
         * 取值："sync"（多设备同步页）/ "stop"（退出网关）/ ""（无）。
         * 由 MainActivity 在 onCreate/onNewIntent 写入，MainScreen 消费后清零。
         */
        @Volatile
        var pendingGoto: String = ""
    }
}