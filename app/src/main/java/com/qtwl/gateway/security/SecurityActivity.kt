package com.qtwl.gateway.security

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.qtwl.gateway.data.db.BackupManager
import com.qtwl.gateway.sync.SyncEngine
import com.qtwl.gateway.utils.CrashHandler
import com.qtwl.gateway.utils.localizedText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 安全维护页（v3.18.46 新增）
 *
 * ── 为什么单独一个 Activity ─────────────────────────────────────────
 *  ① 需求是「长按 APP 图标 → 进入安全页面」：图标快捷方式只能指向 Activity，
 *     没法指向 Compose 里的某个 tab。
 *  ② 这是**应急工具**：APP 主界面出问题（例如闪屏、崩溃循环）时，
 *     用户还要能进来备份数据、导出日志。所以它必须**完全不依赖主界面**
 *     —— 纯原生 View + 独立 Activity，不碰 Compose、不碰 WebView。
 *  ③ 天然规避 v3.18.42~45 那一连串「被毛玻璃图层拖进重绘」的坑。
 *
 * ── 提供的能力 ─────────────────────────────────────────────────────
 *   · 一键备份（完整数据 → 下载目录，可加密）
 *   · 备份历史（列表 / 恢复 / 删除）
 *   · 导出日志（应用日志 + 崩溃日志，一次打包到下载目录）
 *   · 查看崩溃日志（有崩溃时高亮提示）
 *   · 远程同步快捷入口（上传 / 拉取，直接调 SyncEngine）
 *   · 设备信息 / 存储占用
 *   · 清除崩溃日志
 */
class SecurityActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var backupManager: BackupManager
    private lateinit var syncEngine: SyncEngine

    // 状态输出区
    private lateinit var statusView: TextView
    private lateinit var historyContainer: LinearLayout
    private lateinit var crashBadge: TextView

    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // BackupManager 依赖 AppDatabase（不是 Context）—— 必须从 Application 单例取
        backupManager = BackupManager(app.database)
        syncEngine = SyncEngine(app)
        setContentView(buildRoot())
        refreshHistory()
        refreshCrashBadge()
    }

    /** 应用单例（提供 database / 全局 context） */
    private val app: com.qtwl.gateway.GatewayApplication
        get() = application as com.qtwl.gateway.GatewayApplication

    override fun onDestroy() {
        super.onDestroy()
        runCatching { scope.cancel() }
    }

    // ══════════════════════════════════════════════════════════════
    //  UI 构建（纯原生，零 Compose）
    // ══════════════════════════════════════════════════════════════

    private val bgColor = Color.rgb(11, 13, 18)
    private val cardColor = Color.rgb(24, 28, 38)
    private val textColor = Color.rgb(214, 218, 225)
    private val mutedColor = Color.rgb(135, 145, 160)
    private val primaryColor = Color.rgb(62, 123, 250)
    private val dangerColor = Color.rgb(229, 99, 106)
    private val okColor = Color.rgb(63, 178, 127)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
        }

        // ── 顶栏 ──
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(18, 21, 28))
            setPadding(dp(8), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)
            )
        }
        val back = TextView(this).apply {
            text = "←"
            setTextColor(textColor)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { finish() }
        }
        val title = TextView(this).apply {
            text = localizedText("🛡 安全维护", "🛡 Safety & Maintenance")
            setTextColor(textColor)
            textSize = 17f
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(back)
        bar.addView(title)
        root.addView(bar)

        // ── 滚动内容 ──
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(32))
        }
        scroll.addView(content)
        root.addView(scroll)

        // 崩溃提示徽标
        crashBadge = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(dangerColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            setOnClickListener { showCrashLog() }
        }
        content.addView(crashBadge)

        // 状态输出
        statusView = TextView(this).apply {
            setTextColor(mutedColor)
            textSize = 12f
            setPadding(0, dp(10), 0, dp(6))
            text = localizedText(
                "备用维护通道：主界面出问题时也能备份数据、导出日志。",
                "Fallback maintenance: back up and export logs even if the main UI is broken."
            )
        }
        content.addView(statusView)

        // ── 数据备份 ──
        content.addView(sectionTitle(localizedText("💾 数据备份", "💾 Data backup")))
        content.addView(card {
            it.addView(row(
                primaryBtn(localizedText("立即备份（明文）", "Backup now")) { doBackup(encrypt = false) },
                primaryBtn(localizedText("立即备份（加密）", "Backup encrypted")) { doBackup(encrypt = true) }
            ))
            it.addView(hint(localizedText(
                "备份保存到手机下载目录 Operit/backup/qtkfbf/，可复制到电脑或其它设备导入。",
                "Saved to Operit/backup/qtkfbf/ under Downloads; copy it anywhere and import later."
            )))
        })

        content.addView(sectionTitle(localizedText("📂 备份历史", "📂 Backup history")))
        historyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(historyContainer)

        // ── 日志 ──
        content.addView(sectionTitle(localizedText("📋 日志", "📋 Logs")))
        content.addView(card {
            it.addView(row(
                primaryBtn(localizedText("导出日志包", "Export logs")) { doExportLogs() },
                ghostBtn(localizedText("查看崩溃日志", "View crash log")) { showCrashLog() }
            ))
            it.addView(row(
                ghostBtn(localizedText("清除崩溃日志", "Clear crash log")) { doClearCrash() },
                ghostBtn(localizedText("打开下载目录", "Open downloads")) { openDownloadDir() }
            ))
        })

        // ── 远程同步快捷 ──
        content.addView(sectionTitle(localizedText("🔄 远程同步", "🔄 Remote sync")))
        content.addView(card {
            it.addView(hint(localizedText(
                "直接触发已启用的同步通道（FTP / SFTP / WebDAV）。详细配置在 设置 → 多设备同步。",
                "Trigger enabled channels (FTP / SFTP / WebDAV). Configure in Settings → Multi-device sync."
            )))
            it.addView(row(
                primaryBtn(localizedText("📤 上传", "Upload")) { doSync(pushOnly = true) },
                primaryBtn(localizedText("📥 拉取", "Pull")) { doSync(pushOnly = false) }
            ))
            it.addView(ghostBtn(localizedText("测试全部通道连通性", "Test all channels")) { doTestChannels() })
        })

        // ── 设备信息 ──
        content.addView(sectionTitle(localizedText("ℹ️ 设备信息", "ℹ️ Device")))
        content.addView(card {
            val ident = runCatching { syncEngine.getIdentity() }.getOrNull()
            it.addView(hint(
                localizedText("设备名：", "Device: ") + (ident?.deviceName ?: "-") +
                    "\n" + localizedText("设备ID：", "ID: ") + (ident?.deviceId ?: "-") +
                    "\n" + localizedText("Android：", "Android: ") + (ident?.androidVersion ?: "-") +
                    "\n" + localizedText("应用版本：", "App: ") + appVersion() +
                    "\n" + localizedText("备份目录：", "Backup dir: ") + runCatching { backupManager.getBackupDir().absolutePath }.getOrDefault("-")
            ))
        })

        return root
    }

    // ── 小工具 ──
    private fun sectionTitle(t: String) = TextView(this).apply {
        text = t
        setTextColor(textColor)
        textSize = 14f
        setPadding(0, dp(18), 0, dp(8))
    }

    private fun card(block: (LinearLayout) -> Unit): View {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cardColor)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        block(c)
        return c
    }

    private fun row(vararg views: View): View {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        for (v in views) {
            (v.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = 0
                lp.weight = 1f
                lp.marginEnd = dp(6)
                v.layoutParams = lp
            }
            r.addView(v)
        }
        return r
    }

    private fun primaryBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        setTextColor(Color.WHITE)
        setBackgroundColor(primaryColor)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { if (!busy) onClick() }
    }

    private fun ghostBtn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        setTextColor(textColor)
        setBackgroundColor(Color.rgb(38, 44, 58))
        setPadding(dp(10), dp(10), dp(10), dp(10))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        setOnClickListener { if (!busy) onClick() }
    }

    private fun hint(t: String) = TextView(this).apply {
        text = t
        setTextColor(mutedColor)
        textSize = 11.5f
        setPadding(0, dp(6), 0, dp(2))
        setLineSpacing(dp(3).toFloat(), 1f)
    }

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "-"
    }.getOrDefault("-")

    // ══════════════════════════════════════════════════════════════
    //  操作
    // ══════════════════════════════════════════════════════════════

    private fun setStatus(msg: String, ok: Boolean? = null) {
        ui.post {
            statusView.text = msg
            statusView.setTextColor(
                when (ok) { true -> okColor; false -> dangerColor; null -> mutedColor }
            )
        }
    }

    private fun toast(msg: String) {
        ui.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun doBackup(encrypt: Boolean) {
        busy = true
        setStatus(localizedText("⏳ 正在备份…", "⏳ Backing up…"))
        scope.launch {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val dir = backupManager.getBackupDir()
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "qitong_${if (encrypt) "enc_" else ""}$stamp.qtbk")
                val r = backupManager.exportToFile(file, encrypt = encrypt, password = if (encrypt) DEFAULT_PWD else "")
                r.fold(
                    onSuccess = { f: File ->
                        setStatus(
                            localizedText("✅ 备份完成：", "✅ Backup done: ") + f.absolutePath +
                                "\n" + humanSize(f.length()), true
                        )
                        toast(localizedText("备份成功", "Backup succeeded"))
                    },
                    onFailure = { e: Throwable ->
                        setStatus(localizedText("❌ 备份失败：", "❌ Backup failed: ") + (e.message ?: e.javaClass.simpleName), false)
                    }
                )
            } catch (e: Throwable) {
                setStatus("❌ " + (e.message ?: e.javaClass.simpleName), false)
            } finally {
                busy = false
                withContext(Dispatchers.Main) { refreshHistory() }
            }
        }
    }

    private fun refreshHistory() {
        scope.launch {
            val list = runCatching { backupManager.getBackupHistory() }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                historyContainer.removeAllViews()
                if (list.isEmpty()) {
                    historyContainer.addView(hint(localizedText("暂无备份文件", "No backups yet")))
                    return@withContext
                }
                for (m in list.take(10)) {
                    val when_ = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(m.createdAt))
                    historyContainer.addView(card {
                        val t = TextView(this@SecurityActivity).apply {
                            text = "📦 $when_  ${humanSize(m.sizeBytes)}" + if (m.encrypted) "  🔒" else ""
                            setTextColor(textColor)
                            textSize = 13f
                        }
                        it.addView(t)
                        it.addView(hint(m.filePath))
                        it.addView(row(
                            ghostBtn(localizedText("删除", "Delete")) {
                                runCatching { File(m.filePath).delete() }
                                refreshHistory()
                            },
                            ghostBtn(localizedText("位置", "Locate")) {
                                toast(File(m.filePath).parent ?: "-")
                            }
                        ))
                    })
                }
            }
        }
    }

    private fun doExportLogs() {
        busy = true
        setStatus(localizedText("⏳ 正在收集日志…", "⏳ Collecting logs…"))
        scope.launch {
            try {
                val dir = File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS
                    ), "QiTongGateway/logs"
                ).apply { mkdirs() }
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val out = File(dir, "qitong_logs_$stamp.txt")

                val sb = StringBuilder()
                sb.appendLine("=== 綦桐AI网关 日志包 ===")
                sb.appendLine("生成时间: ${Date()}")
                sb.appendLine("应用版本: ${appVersion()}")
                sb.appendLine("Android: ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
                sb.appendLine("机型: ${android.os.Build.BRAND} ${android.os.Build.MODEL}")
                sb.appendLine()

                sb.appendLine("=== 崩溃日志 ===")
                runCatching { CrashHandler.getCrashLog() }.getOrNull()?.let {
                    if (it.isNotBlank()) sb.appendLine(it) else sb.appendLine("(无)")
                }
                sb.appendLine()

                sb.appendLine("=== logcat（本应用最近 800 行）===")
                runCatching {
                    val p = Runtime.getRuntime().exec(
                        arrayOf("logcat", "-d", "-t", "800", "-v", "time")
                    )
                    val txt: String = p.inputStream.bufferedReader().use { it.readText() }
                    p.destroy()
                    // 只保留与本包相关的行 + 通用错误
                    val lines: List<String> = txt.split('\n')
                        .filter { l: String ->
                            l.contains(packageName) || l.contains("AndroidRuntime") ||
                                l.contains("FATAL") || l.contains("qtwl")
                        }
                    lines.takeLast(500).joinToString("\n")
                }.getOrNull()?.let { if (it.isNotBlank()) sb.appendLine(it) else sb.appendLine("(无匹配行)") }

                out.writeText(sb.toString())
                setStatus(
                    localizedText("✅ 日志已导出：", "✅ Logs exported: ") + out.absolutePath +
                        "\n" + humanSize(out.length()), true
                )
                toast(localizedText("日志已导出", "Logs exported"))
            } catch (e: Throwable) {
                setStatus("❌ " + (e.message ?: e.javaClass.simpleName), false)
            } finally {
                busy = false
            }
        }
    }

    private fun showCrashLog() {
        val txt = runCatching { CrashHandler.getCrashLog() }.getOrNull().orEmpty()
        if (txt.isBlank()) {
            toast(localizedText("没有崩溃记录", "No crash log"))
            return
        }
        val scroll = ScrollView(this)
        val tv = TextView(this).apply {
            text = txt
            setTextColor(textColor)
            textSize = 11.5f
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundColor(cardColor)
            setTextIsSelectable(true)
        }
        scroll.addView(tv)
        android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_NoActionBar)
            .setTitle(localizedText("崩溃日志", "Crash log"))
            .setView(scroll)
            .setPositiveButton(localizedText("关闭", "Close"), null)
            .show()
    }

    private fun doClearCrash() {
        runCatching { CrashHandler.clearCrashLog() }
        refreshCrashBadge()
        toast(localizedText("已清除", "Cleared"))
    }

    private fun refreshCrashBadge() {
        val has = runCatching { CrashHandler.hasCrashLog() }.getOrDefault(false)
        crashBadge.visibility = if (has) View.VISIBLE else View.GONE
        if (has) {
            crashBadge.text = localizedText(
                "⚠️ 检测到上次崩溃记录，点击查看",
                "⚠️ Crash log found, tap to view"
            )
        }
    }

    private fun openDownloadDir() {
        runCatching {
            val dir = File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS
                ), "QiTongGateway"
            ).apply { mkdirs() }
            startActivity(Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(android.net.Uri.parse("file://${dir.absolutePath}"), "resource/folder")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }.onFailure { toast(localizedText("无法打开文件管理器", "No file manager")) }
    }

    private fun doSync(pushOnly: Boolean) {
        busy = true
        setStatus(localizedText("⏳ 同步中…", "⏳ Syncing…"))
        scope.launch {
            try {
                val channels = syncEngine.loadChannels().filter { it.enabled }
                if (channels.isEmpty()) {
                    setStatus(localizedText("❌ 没有启用的同步通道（设置 → 多设备同步）", "❌ No enabled channel"), false)
                    return@launch
                }
                val lines = mutableListOf<String>()
                var okAll = true
                for (ch in channels) {
                    val label = ch.name.ifBlank { ch.protocol }
                    val r = if (pushOnly) syncEngine.pushOnly(ch) else syncEngine.pullOnly(ch)
                    if (!r.ok) okAll = false
                    lines.add("$label: ${r.message}")
                }
                setStatus((if (okAll) "✅ " else "❌ ") + lines.joinToString("\n"), okAll)
            } catch (e: Throwable) {
                setStatus("❌ " + (e.message ?: e.javaClass.simpleName), false)
            } finally {
                busy = false
            }
        }
    }

    private fun doTestChannels() {
        busy = true
        setStatus(localizedText("⏳ 测试连通性…", "⏳ Testing…"))
        scope.launch {
            try {
                val channels = syncEngine.loadChannels()
                if (channels.isEmpty()) {
                    setStatus(localizedText("❌ 还没有配置同步通道", "❌ No channels configured"), false)
                    return@launch
                }
                val lines = mutableListOf<String>()
                var okAll = true
                for (ch in channels) {
                    val label = "${ch.protocol}://${ch.host}:${ch.effectivePort()}"
                    val err = syncEngine.testChannel(ch)
                    if (err != null) { okAll = false; lines.add("❌ $label\n   $err") }
                    else lines.add("✅ $label")
                }
                setStatus(lines.joinToString("\n"), okAll)
            } catch (e: Throwable) {
                setStatus("❌ " + (e.message ?: e.javaClass.simpleName), false)
            } finally {
                busy = false
            }
        }
    }

    private fun humanSize(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
        b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1024.0 / 1024.0)
        else -> String.format(Locale.US, "%.2f GB", b / 1024.0 / 1024.0 / 1024.0)
    }

    companion object {
        /** 默认加密口令（界面上不给用户填，保证「一键」体验） */
        private const val DEFAULT_PWD = "qitong"
    }
}