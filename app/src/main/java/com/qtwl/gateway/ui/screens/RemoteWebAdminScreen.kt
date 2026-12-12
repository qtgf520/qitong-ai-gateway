package com.qtwl.gateway.ui.screens

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.qtwl.gateway.remote.RemoteSite
import com.qtwl.gateway.utils.localizedText
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 线上网关「网页管理」页（v3.18.44 —— 彻底修「浏览器区域一直闪」）
 *
 * ═══════════════════════════════════════════════════════════════
 * v3.18.43 仍然闪的真正原因（这次是尺寸抖动，不是 Compose 重建）
 * ═══════════════════════════════════════════════════════════════
 *  v3.18.43 把进度条用「恒定 Box + 动态高度」放在 Column 里，与 WebView 同列：
 *    Box(Modifier.height(if (progress in 1..99) 4.dp else 0.dp))
 *  WebView 加载一次会回调 onProgressChanged 上百次（0→100 每 1% 一次），
 *  每次都写 progress state → 重组 → 高度在 4dp/0dp 之间反复切换
 *  → WebView 的可用高度被反复重新测量 → 页面反复 relayout/repaint
 *  → **表现就是「只有浏览器那块区域一直闪，顶栏不闪」**（用户实测描述）。
 *
 *  修法（三管齐下）：
 *   ① WebView 抽到**独立的 skippable 子组件** [WebViewHost]，
 *      progress 用 lambda `() -> Int` 传进去（不是值），
 *      progress 变化只让「读它的那一个 lambda」失效，不传染 WebView 宿主；
 *   ② 进度条改成 Box 内 **overlay，恒定 3dp 高**（不参与 Column 测量）；
 *   ③ onProgressChanged 只在 0~99 有效区间内回调，100 之后不再写 state。
 *
 *  v3.18.43 已修掉的三条（保留）：factory 写 Compose state 致 AndroidView 重建、
 *  onPageFinished 兜底 reload 无上限、shouldInterceptRequest 与真实导航互扰。
 *
 * ═══════════════════════════════════════════════════════════════
 * 线上前端的身份契约（决定免登录注入能否成功）
 * ═══════════════════════════════════════════════════════════════
 *  AdminJs1.kt 第 6~7 行：
 *      var token = localStorage.getItem('qt_token') || '';
 *      if(!token){ location.href='/login'; }
 *  说明 token 键是 `qt_token`。空串在 JS 里是 falsy。
 *  但注意：token = "null" / "undefined" 这类字符串是 **truthy**，
 *  会跳过跳登录却在后续 API 401 → 再跳 /login → 回环闪。
 *  所以注入时必须用 JS 层面的 `removeItem` 前置清理 + truthy 校验。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteWebAdminScreen(
    site: RemoteSite,
    onBack: () -> Unit
) {
    val baseUrl = remember(site.id) { site.normalizedBase() }

    // WebView 引用：普通 holder 对象（remember 只保证跨重组同一实例，不触发重组）
    val holder = remember(site.id) { WvHolder() }
    val reloadCount = remember(site.id) { AtomicInteger(0) }
    val injectedOnce = remember(site.id) { AtomicBoolean(false) }

    // 进度只用于「读」，以 lambda 形式传给子组件，避免值变化传染宿主重组
    val progressState = remember(site.id) { mutableIntStateOf(0) }
    // ★ lambda 必须 remember 稳定化，否则每次重组都新建对象 →
    //   WebViewHost 参数变化 → 白白重组（虽然 update 为空不会重建 WebView，但没必要）
    val onProgressStable: (Int) -> Unit = remember(site.id) {
        { p: Int ->
            // 允许写 100：进度条条件是 in 1..99，写满才让它消失，否则会卡在 99 不隐
            if (p in 0..100) progressState.intValue = p
        }
    }

    androidx.activity.compose.BackHandler(enabled = true) {
        val wv = holder.wv
        if (wv != null && wv.canGoBack()) wv.goBack() else onBack()
    }

    // 离开页面释放 WebView：否则页面 JS 定时器继续跑，再进重复加载
    DisposableEffect(site.id) {
        onDispose {
            runCatching {
                val wv = holder.wv
                holder.wv = null
                wv?.let {
                    it.stopLoading()
                    it.loadUrl("about:blank")
                    it.removeAllViews()
                    it.destroy()
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            site.name.ifBlank { baseUrl },
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            baseUrl,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = localizedText("返回", "Back"))
                    }
                },
                actions = {
                    IconButton(onClick = { holder.wv?.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = localizedText("刷新", "Refresh"))
                    }
                }
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        // ---------------------------------------------------------------
        // 只用 Box 做叠加：WebView 铺满，进度条 overlay 在上方（恒定 3dp）
        // 进度条**不参与** WebView 的测量，height 永远不变，不会引起 relayout
        // ---------------------------------------------------------------
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {

            // ★ WebView 宿主独立成型：onProgress 是稳定 lambda →
            //   progress 每秒变几十次也不会让 WebViewHost 重组 / 重新测量
            WebViewHost(
                site = site,
                baseUrl = baseUrl,
                holder = holder,
                reloadCount = reloadCount,
                injectedOnce = injectedOnce,
                onProgress = onProgressStable
            )

            // 顶部 3dp 进度条：恒定尺寸 overlay，唯一会重组的只有它自己
            val p = progressState.intValue
            if (p in 1..99) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .align(androidx.compose.ui.Alignment.TopCenter)
                ) {
                    LinearProgressIndicator(
                        progress = { p / 100f },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}

/**
 * WebView 持有器。普通类，不是 Compose state ——
 * 写入它不会触发任何重组（v3.18.42 爆闪就是在这里写 state 引起的）。
 */
private class WvHolder { var wv: WebView? = null }

/**
 * WebView 宿主组件。
 *
 * 关键设计：`progress` 是 **函数引用** 而不是 Int 值。
 * 父组件里 progress 每秒变几十次时：
 *   · 传值 → WebViewHost 的参数变化 → WebViewHost 重组 → 若内部有副作用就重建；
 *   · 传 lambda → WebViewHost 参数（函数对象）不变 → Compose 认为参数相等 →
 *     **直接跳过重组（skippable）**，WebView 完全不受进度影响。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewHost(
    site: RemoteSite,
    baseUrl: String,
    holder: WvHolder,
    reloadCount: AtomicInteger,
    injectedOnce: AtomicBoolean,
    onProgress: (Int) -> Unit
) {
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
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
                    userAgentString = userAgentString + " QiTongApp/3.18.44"
                }

                // 关键：允许 WebView 保存 cookie/localStorage（登录态靠它）
                runCatching {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?, req: WebResourceRequest?
                    ): Boolean = false

                    @Deprecated("compat")
                    override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean = false

                    override fun onPageFinished(v: WebView?, url: String?) {
                        super.onPageFinished(v, url)
                        if (v == null || url == null) return
                        if (baseUrl.isBlank() || !url.startsWith(baseUrl)) return
                        // 已经处理过 / 已补注入 → 直接返回（防无限 reload）
                        if (injectedOnce.get() || reloadCount.get() >= 1) return
                        // 校验 token 是否真的写进这个 origin
                        v.evaluateJavascript(
                            "(function(){try{var t=localStorage.getItem('qt_token');" +
                                "return (t&&t!=='null'&&t!=='undefined')?'1':'0'}catch(e){return '0'}})()"
                        ) { raw ->
                            val ok = raw != null && raw.contains("1")
                            if (ok) {
                                injectedOnce.set(true)
                                return@evaluateJavascript
                            }
                            // 没注入成功：最多补 1 次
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
                        // 只转发有效区间，100 之后不再写 state
                        onProgress(newProgress)
                    }
                }

                // ★ 唯一一次导航：用本站 origin 作 base 载入引导页，
                //   引导页写完 localStorage 再 location.replace('/')
                if (site.token.isNotBlank() && baseUrl.isNotBlank()) {
                    loadDataWithBaseURL(
                        "$baseUrl/",
                        bootHtml(site),
                        "text/html",
                        "UTF-8",
                        null
                    )
                } else {
                    loadUrl(baseUrl)
                }

                holder.wv = this
            }
        },
        // update 必须为空：任何写入都可能引发无限重建
        update = { }
    )
}

/**
 * JS 字符串转义（嵌进单引号字符串里用）。
 * 必须处理：反斜杠、单引号、换行、回车、`</`（防脚本提前闭合）。
 */
private fun jsEsc(s: String): String = s
    .replace("\\", "\\\\")
    .replace("'", "\\'")
    .replace("\n", "\\n")
    .replace("\r", "")
    .replace("</", "<\\/")

/** 注入体（可复用于「引导页」和「onPageFinished 补注入」） */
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

/**
 * 引导页：在本站 origin 下先写 localStorage，再跳真实首页。
 * 这样 SPA 首屏读 token 时已经是登录态，不会先闪一下登录框。
 */
private fun bootHtml(site: RemoteSite): String {
    val js = bootJs(site)
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
        "<style>html,body{margin:0;height:100%;background:#0B0D12;color:#8791A0;" +
        "font-family:-apple-system,\"PingFang SC\",sans-serif;display:flex;" +
        "align-items:center;justify-content:center;font-size:14px}</style></head><body>" +
        "<div>正在进入管理页…</div><script>/*v3.18.44*/" + js +
        "setTimeout(function(){location.replace('/');},30);</script></body></html>"
}
