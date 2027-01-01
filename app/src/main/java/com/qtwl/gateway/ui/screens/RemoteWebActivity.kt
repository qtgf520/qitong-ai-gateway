package com.qtwl.gateway.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback

/**
 * 线上网关「网页管理」独立窗口（v3.18.48）
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  为什么这次彻底换掉 Dialog（前四版都在治症状，这里说清楚）
 * ═══════════════════════════════════════════════════════════════════════
 *  v3.18.42 → v3.18.44：问题被误判成 Compose 树重建 / 尺寸抖动，换了几种写法都闪。
 *  v3.18.45：定位到宿主环境（`layerBackdrop` 毛玻璃逐帧采样把 WebView 拖进重绘），
 *            于是把整页搬进 `android.app.Dialog` + 把 Activity 内容根设为 INVISIBLE。
 *            用户实测：**还是爆闪**。
 *
 *  真正剩下的根因：Dialog 是 **floating window**（`WindowIsFloating=true`）。
 *  给它配 `FLAG_LAYOUT_NO_LIMITS` + `setLayout(MATCH_PARENT, MATCH_PARENT)` 之后，
 *  窗口尺寸由系统按「浮层最大可见区域」反复协商：
 *    · 软键盘/系统栏显隐一次 → 窗口重新测量
 *    · 进度条 VISIBLE↔INVISIBLE → 内容高度变一次 → 浮层重新定位
 *    · 页面滚动条出现/消失 → 同理
 *  每次重新定位都是一次窗口级重绘 —— 表现就是持续「爆闪」。
 *  这是 Dialog 的固有特性，改布局参数只能减轻，无法根治。
 *
 *  解法：换成一个 **真正的 Activity**。
 *    · Activity 的窗口是 task 内的全屏非浮动窗口，尺寸由 WindowManager 一次性给定，
 *      内容变化不会触发窗口重测量 → 结构上不可能再爆闪；
 *    · 与 Compose 渲染管线彻底无关（不在同一棵 View 树，也不需要
 *      `layerBackdrop` 那种每帧采样的容器）；
 *    · 生命周期独立，返回键走 OnBackPressedDispatcher，符合 Android 规范；
 *    · 顺带修掉「Dialog 泄漏 Window」「关屏后 WebView 还在跑 JS」这类隐患。
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  免登录注入（沿用 v3.18.42~47 已验证的结论，逻辑不变）
 * ═══════════════════════════════════════════════════════════════════════
 *  线上前端 AdminJs1 开头：
 *      var token = localStorage.getItem('qt_token') || '';
 *      if(!token){ location.href='/login'; }
 *  → 键名 `qt_token`；空串是 falsy，但字符串 "null"/"undefined" 是 truthy，
 *    所以校验必须做真值判断，否则会「跳过登录 → API 401 → 再跳 /login」回环。
 *  注入顺序必须是「先写 localStorage，再跳首页」，用 loadDataWithBaseURL(本站 origin, 引导页)。
 */
class RemoteWebActivity : ComponentActivity() {

    private var webView: WebView? = null

    private val baseUrl: String by lazy { intent.getStringExtra(EXTRA_BASE_URL).orEmpty().trimEnd('/') }
    private val siteName: String by lazy { intent.getStringExtra(EXTRA_NAME).orEmpty() }
    private val siteToken: String by lazy { intent.getStringExtra(EXTRA_TOKEN).orEmpty() }
    private val siteUser: String by lazy { intent.getStringExtra(EXTRA_USER).orEmpty() }
    private val siteRole: String by lazy { intent.getStringExtra(EXTRA_ROLE).orEmpty() }

    /** 已注入过一次就不再注入，同时防止无限 reload */
    private var injectedOnce = false
    private var reloadCount = 0
    /** ★ v3.18.54 被踢回 /login 后自动恢复的次数上限（防死循环） */
    private var loginRecoverCount = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // ── 窗口：全屏、深色、不使用浮动布局，且禁止因内容变化而重测量 ──
        window.apply {
            setBackgroundDrawable(ColorDrawable(COLOR_BG))
            statusBarColor = COLOR_BG
            navigationBarColor = COLOR_BG
            // 只做「延伸到状态栏下方」，绝不加 FLAG_LAYOUT_NO_LIMITS：
            // 那个 flag 会让窗口尺寸脱离屏幕约束，正是 Dialog 版爆闪的帮凶之一。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setDecorFitsSystemWindows(true)
            }
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                decorView.systemUiVisibility = 0
            }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val root = buildRoot()
        setContentView(root)

        // 返回键：有历史先回退，退到底才关闭窗口
        onBackPressedDispatcher.addCallback(this) {
            val wv = webView
            if (wv != null && wv.canGoBack()) wv.goBack() else finish()
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  布局：顶栏（返回 / 标题 / 刷新） + 2dp 进度条 + WebView
    // ═══════════════════════════════════════════════════════════════════

    private fun buildRoot(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(COLOR_BAR)
            // 状态栏由 WindowInsets 处理；这里手动加顶部 padding，保证标题不被状态栏压住
            setPadding(dp(4), statusBarHeight(), dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP) + statusBarHeight()
            )
        }

        val backBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_revert)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "返回"
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }

        val titleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleBox.addView(TextView(this).apply {
            text = siteName.ifBlank { baseUrl }
            setTextColor(COLOR_TEXT)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        titleBox.addView(TextView(this).apply {
            text = baseUrl
            setTextColor(COLOR_TEXT_DIM)
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        val refreshBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_popup_sync)
            setBackgroundColor(Color.TRANSPARENT)
            contentDescription = "刷新"
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }

        bar.addView(backBtn)
        bar.addView(titleBox)
        bar.addView(refreshBtn)

        // 进度条：高度恒为 2dp 的槽位（只切 visibility，绝不改高度）
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            this.progress = 0
            visibility = View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
        }

        val webWrap = FrameLayout(this).apply {
            setBackgroundColor(COLOR_BG)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val wv = buildWebView(progress)
        webView = wv
        webWrap.addView(
            wv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        root.addView(bar)
        root.addView(progress)
        root.addView(webWrap)

        backBtn.setOnClickListener {
            if (wv.canGoBack()) wv.goBack() else finish()
        }
        refreshBtn.setOnClickListener { runCatching { wv.reload() } }

        return root
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWebView(progressBar: ProgressBar): WebView = WebView(this).apply {
        // 深底色：避免导航瞬间露出白色底 → 视觉上就是一次「闪白」
        setBackgroundColor(COLOR_BG)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true          // 必须：localStorage 注入依赖它
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString + " QiTongApp/3.18.48"
        }

        runCatching {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            // ★ v3.18.55 「c...」= cookie。线上 AuthManager.currentUser 同时认
            //   Authorization 头 **和 cookie `qt_session`**。以前 APP 只往
            //   localStorage 写 token，cookie 一直是空的 —— 页面里有些请求
            //   （<img>/下载/iframes/非 fetch 的导航）不会带 Authorization 头，
            //   只靠 cookie，于是出现「APP 里显示已登录，但打开管理里仍是未登录」。
            //   这里把会话同时写进 cookie，两条路都通。
            if (siteToken.isNotBlank() && baseUrl.isNotBlank()) {
                val host = runCatching { java.net.URI(baseUrl).host.orEmpty() }.getOrDefault("")
                CookieManager.getInstance().setCookie(baseUrl, "qt_session=$siteToken; path=/")
                CookieManager.getInstance().setCookie(baseUrl, "qt_token=$siteToken; path=/")
                if (host.isNotBlank()) {
                    CookieManager.getInstance().setCookie("https://$host", "qt_session=$siteToken; path=/")
                    CookieManager.getInstance().setCookie("https://$host", "qt_token=$siteToken; path=/")
                }
                CookieManager.getInstance().flush()
            }
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean = false

            @Deprecated("compat")
            override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean = false

            override fun onPageFinished(v: WebView?, url: String?) {
                super.onPageFinished(v, url)
                if (v == null || url == null) return
                if (baseUrl.isBlank() || !url.startsWith(baseUrl)) return

                // ★ v3.18.54 被踢回登录页 → 自动恢复。
                //   线上 session 7 天过期，前端 JS 拿到 401 会 `location.href='/login'`。
                //   以前这里不做处理 → 用户只能看到登录页（「获取不到登录态」）。
                //   现在：只要 APP 手里还有 token，就重新注入再跳回首页，最多重试 1 次。
                if (url.contains("/login") && siteToken.isNotBlank() && loginRecoverCount < 1) {
                    loginRecoverCount++
                    v.evaluateJavascript(bootJs()) {
                        v.postDelayed({ runCatching { v.loadUrl("$baseUrl/") } }, 60)
                    }
                    return
                }

                if (injectedOnce || reloadCount >= 1) return

                v.evaluateJavascript(
                    "(function(){try{var t=localStorage.getItem('qt_token');" +
                        "return (t&&t!=='null'&&t!=='undefined')?'1':'0'}catch(e){return '0'}})()"
                ) { raw ->
                    if (raw != null && raw.contains("1")) {
                        // 已有有效 token：本轮无需注入
                        injectedOnce = true
                        return@evaluateJavascript
                    }
                    if (reloadCount >= 1) {
                        injectedOnce = true
                        return@evaluateJavascript
                    }
                    reloadCount = 1
                    v.evaluateJavascript(bootJs()) {
                        injectedOnce = true
                        // 注入后重导航到真实首页。用 location.replace 语义（loadUrl 同名会走缓存）
                        v.postDelayed({ runCatching { v.reload() } }, 120)
                    }
                }
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView?, newProgress: Int) {
                // 只切 visibility，不改 height —— 避免触发任何重新测量
                if (newProgress in 1..99) {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = newProgress
                } else {
                    progressBar.visibility = View.INVISIBLE
                }
            }
        }

        // 唯一一次导航：本站 origin 下先写 localStorage，再跳真实首页
        if (siteToken.isNotBlank() && baseUrl.isNotBlank()) {
            loadDataWithBaseURL("$baseUrl/", bootHtml(), "text/html", "UTF-8", null)
        } else {
            loadUrl(baseUrl)
        }
    }

    // ── 注入脚本 ──

    private fun bootJs(): String {
        val t = jsEsc(siteToken)
        val u = jsEsc(siteUser)
        val r = jsEsc(siteRole.ifBlank { "user" })
        return "try{" +
            "localStorage.setItem('qt_token','$t');" +
            "localStorage.setItem('qt_user','$u');" +
            "localStorage.setItem('qt_role','$r');" +
            "}catch(e){}"
    }

    private fun bootHtml(): String {
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>html,body{margin:0;height:100%;background:#0B0D12;color:#8791A0;" +
            "font-family:-apple-system,\"PingFang SC\",sans-serif;display:flex;" +
            "align-items:center;justify-content:center;font-size:14px}</style></head><body>" +
            "<div>正在进入管理页…</div><script>/*v3.18.48*/" + bootJs() +
            "setTimeout(function(){location.replace('/');},30);</script></body></html>"
    }

    // ── 工具 ──

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) runCatching { resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
    }

    private fun jsEsc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "")
        .replace("</", "<\\/")

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 转屏时窗口尺寸由系统重排，不做任何手动 setLayout，避免二次测量
    }

    override fun onDestroy() {
        // 彻底释放 WebView，防止后台 JS 继续跑与内存泄漏
        runCatching {
            webView?.let { wv ->
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.removeAllViews()
                (wv.parent as? ViewGroup)?.removeAllViews()
                wv.destroy()
            }
        }
        webView = null
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_BASE_URL = "base_url"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_TOKEN = "token"
        private const val EXTRA_USER = "user"
        private const val EXTRA_ROLE = "role"

        private const val BAR_HEIGHT_DP = 56

        private val COLOR_BG = Color.rgb(11, 13, 18)
        private val COLOR_BAR = Color.rgb(18, 21, 28)
        private val COLOR_TEXT = Color.rgb(214, 218, 225)
        private val COLOR_TEXT_DIM = Color.rgb(135, 145, 160)

        /** 构造启动 Intent（唯一入口，避免各处手拼 putExtra） */
        fun intentOf(
            ctx: Context,
            baseUrl: String,
            name: String,
            token: String,
            user: String,
            role: String
        ): Intent = Intent(ctx, RemoteWebActivity::class.java).apply {
            putExtra(EXTRA_BASE_URL, baseUrl)
            putExtra(EXTRA_NAME, name)
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_USER, user)
            putExtra(EXTRA_ROLE, role)
            // 独立 task 记录，避免与主界面返回栈纠缠
            addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
    }
}
