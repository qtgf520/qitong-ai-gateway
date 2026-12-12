package com.qtwl.gateway.ui.screens

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.qtwl.gateway.remote.RemoteSite
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 线上网关「网页管理」页（v3.18.45 —— 彻底脱离 Compose，改原生 Window 承载）
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  ★★★ 三版一直闪的真正原因（这才是根因，前两版都在治症状）★★★
 * ═══════════════════════════════════════════════════════════════════════
 *  MainScreen.kt 的实际层级：
 *
 *    Box(Modifier.fillMaxSize().layerBackdrop(glassBackdrop))
 *         ↑ 毛玻璃垫层：为了让模糊/折射生效，它会**逐帧采样并重绘下层内容**
 *      AnimatedContent(targetState = selectedTab, transitionSpec = { 滑入+淡入 })
 *         ↑ 页面转场容器
 *        RemoteSitesScreen(...)        ← 列表，自身多个 state（loading/status/…）
 *          RemoteWebAdminScreen(...)   ← ★ WebView 原本被埋在这一层
 *      Box { LiquidGlassBottomNav }    ← 悬浮玻璃胶囊，永不停止的动效
 *
 *  WebView 是原生 View（内部走 Surface/Texture 合成）。
 *  它一旦被放进 Compose 树、并且外层还有 `layerBackdrop` 这种「每帧抓下层像素」的
 *  图层时，WebView 会被**持续拉进重绘循环**；再加上兄弟节点（列表、玻璃胶囊）
 *  不断重组导致布局重新测量 —— 最终表现为「页面一直闪」。
 *
 *  → 结论：**问题不在注入、不在进度条、不在 reload，而在 WebView 的宿主环境。**
 *     不管 WebView 自己怎么优化，只要还在那条 Compose 子树里就一定会闪。
 *
 *  解法：整页搬进一个 **纯原生的 android.app.Dialog**（独立 Window + 独立 View 层级），
 *  Compose 只负责「打开 / 关闭」这一个动作，WebView 与 Compose 渲染管线彻底无关。
 *  这样底层 MainScreen 的毛玻璃、转场动画、玻璃胶囊全部影响不到它。
 *
 * ═══════════════════════════════════════════════════════════════════════
 *  免登录注入（沿用 v3.18.42~44 结论，逻辑不变）
 * ═══════════════════════════════════════════════════════════════════════
 *  线上前端 AdminJs1.kt 第 6~7 行：
 *      var token = localStorage.getItem('qt_token') || '';
 *      if(!token){ location.href='/login'; }
 *  → 键名 `qt_token`，空串 falsy；但 "null"/"undefined" 字符串是 truthy，
 *    所以 token 校验必须做真值判断，否则会「跳过登录 → API 401 → 再跳 /login」回环。
 *  注入必须「先写 localStorage 再跳首页」，用 loadDataWithBaseURL(本站 origin, 引导页)。
 */

/** 当前打开的网页管理窗口（单例，保证同时只存在一个，避免 Window 泄漏） */
private var activeDialog: Dialog? = null

/**
 * Compose 侧入口：只做「原生 Dialog 的创建与销毁」，本身不渲染任何页面内容。
 * 用一个 0 尺寸的占位 Box 挂在组合里，保证组合生命周期与 Dialog 一致。
 */
@Composable
fun RemoteWebAdminScreen(
    site: RemoteSite,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val onBackStable = remember(site.id) { onBack }

    DisposableEffect(site.id) {
        // ★★ 关键保险 ★★
        // 即使 Dialog 是独立 Window，底层 MainScreen 的毛玻璃层 / 玻璃胶囊动效
        // 仍在 Activity 的窗口里持续渲染（Window 叠加只保证画面盖住，不保证底层停止绘制）。
        // 这里把 Activity 的内容根 View 设为 INVISIBLE —— 直接跳过它的 draw pass，
        // 底层彻底不参与合成，WebView 只跟自己的 Window 打交道。
        // 注意：用 View.INVISIBLE（只跳过绘制，不销毁 View 树），
        // 退出时恢复 VISIBLE，Compose 状态完全不受影响。
        val activity = ctx as? android.app.Activity
        val contentRoot = activity?.window?.decorView?.findViewById<ViewGroup>(android.R.id.content)
        val contentChild = contentRoot?.getChildAt(0)
        val prevVisibility = contentChild?.visibility ?: View.VISIBLE

        val dialog = buildWebDialog(ctx, site, { onBackStable() })
        activeDialog?.dismiss()
        activeDialog = dialog
        runCatching { dialog.show() }
        runCatching { contentChild?.visibility = View.INVISIBLE }

        onDispose {
            runCatching { dialog.dismiss() }
            runCatching { contentChild?.visibility = prevVisibility }
            if (activeDialog === dialog) activeDialog = null
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════
//  以下全部是原生 Android 代码，不含任何 Compose
// ═══════════════════════════════════════════════════════════════════════

@SuppressLint("SetJavaScriptEnabled")
private fun buildWebDialog(
    ctx: Context,
    site: RemoteSite,
    onBack: () -> Unit
): Dialog {
    val baseUrl = site.normalizedBase()
    val reloadCount = AtomicInteger(0)
    val injectedOnce = AtomicBoolean(false)

    val dialog = Dialog(ctx, android.R.style.Theme_NoTitleBar).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
    }

    // ── 根容器：竖向 LinearLayout（顶栏 + 进度条 + WebView）──
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.rgb(11, 13, 18))
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
    }

    // ── 顶栏 ──
    val barHeight = dp(ctx, 56)
    val bar = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.rgb(18, 21, 28))
        setPadding(dp(ctx, 4), 0, dp(ctx, 4), 0)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, barHeight
        )
    }

    val backBtn = ImageButton(ctx).apply {
        setImageResource(android.R.drawable.ic_menu_revert)
        setBackgroundColor(Color.TRANSPARENT)
        contentDescription = "返回"
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))
    }

    val titleBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val tvName = TextView(ctx).apply {
        text = site.name.ifBlank { baseUrl }
        setTextColor(Color.rgb(214, 218, 225))
        textSize = 15f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    val tvUrl = TextView(ctx).apply {
        text = baseUrl
        setTextColor(Color.rgb(135, 145, 160))
        textSize = 11f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }
    titleBox.addView(tvName)
    titleBox.addView(tvUrl)

    val refreshBtn = ImageButton(ctx).apply {
        setImageResource(android.R.drawable.ic_popup_sync)
        setBackgroundColor(Color.TRANSPARENT)
        contentDescription = "刷新"
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44))
    }

    bar.addView(backBtn)
    bar.addView(titleBox)
    bar.addView(refreshBtn)

    // ── 进度条：固定 2dp 高度槽位，高度永不变化（不触发 WebView 重新测量）──
    val progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        progress = 0
        visibility = View.INVISIBLE
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 2))
    }

    // ── WebView 容器 ──
    val webWrap = FrameLayout(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
    }

    val webView = buildWebView(ctx, site, baseUrl, reloadCount, injectedOnce, progress)
    webWrap.addView(webView, FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
    ))

    root.addView(bar)
    root.addView(progress)
    root.addView(webWrap)

    // 返回键：有历史先回退，退到底才关闭窗口（闭包直接持有 webView，不用全局变量）
    backBtn.setOnClickListener { closeOrBack(dialog, webView, onBack) }
    // 刷新按钮接线
    refreshBtn.setOnClickListener { runCatching { webView.reload() } }

    dialog.setContentView(root)
    dialog.setOnDismissListener {
        // 释放 WebView，防止泄漏与后台 JS 继续跑
        runCatching {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webWrap.removeAllViews()
            webView.destroy()
        }
    }

    dialog.setOnShowListener {
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.rgb(11, 13, 18)))
            // 全屏、覆盖状态栏区域，避免系统栏反复显隐导致窗口尺寸变化
            setFlags(
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            )
            setDimAmount(0f)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            decorView.setPadding(0, statusBarHeight(ctx), 0, 0)
        }
    }

    return dialog
}

@SuppressLint("SetJavaScriptEnabled")
private fun buildWebView(
    ctx: Context,
    site: RemoteSite,
    baseUrl: String,
    reloadCount: AtomicInteger,
    injectedOnce: AtomicBoolean,
    progressBar: ProgressBar
): WebView = WebView(ctx).apply {
    setBackgroundColor(Color.rgb(11, 13, 18))

    settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true          // 必须有：localStorage 注入依赖它
        databaseEnabled = true
        loadWithOverviewMode = true
        useWideViewPort = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        setSupportMultipleWindows(false)
        javaScriptCanOpenWindowsAutomatically = false
        cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        userAgentString = userAgentString + " QiTongApp/3.18.45"
    }

    runCatching {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
    }

    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean = false

        @Deprecated("compat")
        override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean = false

        override fun onPageFinished(v: WebView?, url: String?) {
            super.onPageFinished(v, url)
            if (v == null || url == null) return
            if (baseUrl.isBlank() || !url.startsWith(baseUrl)) return
            // 已处理过 / 已补过一次 → 直接返回（防无限 reload）
            if (injectedOnce.get() || reloadCount.get() >= 1) return
            v.evaluateJavascript(
                "(function(){try{var t=localStorage.getItem('qt_token');" +
                    "return (t&&t!=='null'&&t!=='undefined')?'1':'0'}catch(e){return '0'}})()"
            ) { raw ->
                val ok = raw != null && raw.contains("1")
                if (ok) {
                    injectedOnce.set(true)
                    return@evaluateJavascript
                }
                if (!reloadCount.compareAndSet(0, 1)) {
                    injectedOnce.set(true)
                    return@evaluateJavascript
                }
                v.evaluateJavascript(bootJs(site)) {
                    injectedOnce.set(true)
                    v.postDelayed({ runCatching { v.reload() } }, 200)
                }
            }
        }
    }

    webChromeClient = object : android.webkit.WebChromeClient() {
        override fun onProgressChanged(v: WebView?, newProgress: Int) {
            if (newProgress in 1..99) {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = newProgress
            } else {
                progressBar.visibility = View.INVISIBLE
            }
        }
    }

    // 唯一一次导航：本站 origin 下先写 localStorage，再跳真实首页
    if (site.token.isNotBlank() && baseUrl.isNotBlank()) {
        loadDataWithBaseURL("$baseUrl/", bootHtml(site), "text/html", "UTF-8", null)
    } else {
        loadUrl(baseUrl)
    }

}

private fun closeOrBack(dialog: Dialog, wv: WebView?, onBack: () -> Unit) {
    if (wv != null && wv.canGoBack()) wv.goBack() else { onBack(); dialog.dismiss() }
}

private fun dp(ctx: Context, v: Int): Int =
    (v * ctx.resources.displayMetrics.density).toInt()

private fun statusBarHeight(ctx: Context): Int {
    val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
    return if (id > 0) runCatching { ctx.resources.getDimensionPixelSize(id) }.getOrDefault(0) else 0
}

private fun jsEsc(s: String): String = s
    .replace("\\", "\\\\")
    .replace("'", "\\'")
    .replace("\n", "\\n")
    .replace("\r", "")
    .replace("</", "<\\/")

private fun bootJs(site: RemoteSite): String {
    val t = jsEsc(site.token)
    val u = jsEsc(site.displayName.ifBlank { site.username })
    val r = jsEsc(site.role.ifBlank { "user" })
    return "try{" +
        "localStorage.setItem('qt_token','$t');" +
        "localStorage.setItem('qt_user','$u');" +
        "localStorage.setItem('qt_role','$r');" +
        "}catch(e){}"
}

private fun bootHtml(site: RemoteSite): String {
    val js = bootJs(site)
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
        "<style>html,body{margin:0;height:100%;background:#0B0D12;color:#8791A0;" +
        "font-family:-apple-system,\"PingFang SC\",sans-serif;display:flex;" +
        "align-items:center;justify-content:center;font-size:14px}</style></head><body>" +
        "<div>正在进入管理页…</div><script>/*v3.18.45*/" + js +
        "setTimeout(function(){location.replace('/');},30);</script></body></html>"
}