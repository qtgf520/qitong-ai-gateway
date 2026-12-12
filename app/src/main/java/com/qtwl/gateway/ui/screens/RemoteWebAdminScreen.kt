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
 * 线上网关「网页管理」页（v3.18.43 重写，修「爆闪」）
 *
 * ── v3.18.42 「一直闪」的三个根因（全部修掉）──────────────────────
 *  ① AndroidView 的 factory 里写了 `webView = this`（Compose state）
 *     → 写完触发重组 → AndroidView 再次执行 → 反复重建 WebView → 爆闪
 *     修：WebView 实例用普通 local var 持有（remember 只为跨重组保留引用），
 *         绝不在 factory / update 里写任何 Compose state。
 *  ② onPageFinished 的兜底「token 缺失就 reload」没有次数上限
 *     → 任何一次判定不一致就无限 reload → 爆闪
 *     修：reload 最多 1 次（AtomicInteger.compareAndSet）。
 *  ③ 拦截主文档请求的方案与真实页面导航互相干扰 → 抖
 *     修：彻底放弃 shouldInterceptRequest 拦截，改为
 *         loadDataWithBaseURL(本站origin, 引导页) —— 只导航一次。
 *
 * ── 现在的加载策略（三层保险，且只导航一次）──────────────────────
 *   1) 若站点有 token：loadDataWithBaseURL(baseUrl + "/", 引导页)
 *      引导页在本站 origin 下写 localStorage 后 location.replace('/')。
 *      base 与目标同源，所以写入的 localStorage 正是该站域，跳过去即可见到登录态。
 *   2) onPageFinished 检查 token，最多补注入 1 次（补完仅 reload 一次）。
 *   3) 无 token：直接 loadUrl，让用户自己登录（不注入、不刷新）。
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteWebAdminScreen(
    site: RemoteSite,
    onBack: () -> Unit
) {
    val baseUrl = remember(site.id) { site.normalizedBase() }

    // ★★★ 关键：这些都不是 Compose state —— v3.18.42 爆闪就是在这里写 state 引起的 ★★★
    // 用普通 holder 对象装 WebView 引用（remember 保证跨重组是同一个对象，但不触发重组）
    class WvHolder { var wv: WebView? = null }
    val holder = remember(site.id) { WvHolder() }
    val reloadCount = remember(site.id) { AtomicInteger(0) }
    val injectedOnce = remember(site.id) { AtomicBoolean(false) }

    // 进度条是纯 UI 状态，必须由主线程写；onProgressChanged 本身就在主线程，安全
    var progress by remember(site.id) { mutableIntStateOf(0) }

    androidx.activity.compose.BackHandler(enabled = true) {
        val wv = holder.wv
        if (wv != null && wv.canGoBack()) wv.goBack() else onBack()
    }

    // 离开页面必须销毁 WebView：否则 JS 定时器/页面脚本继续跑，下次进来还会重复加载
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

    fun jsEsc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\n", "\\n")
        .replace("\r", "")
        .replace("</", "<\\/")

    fun bootHtml(): String {
        val t = jsEsc(site.token)
        val u = jsEsc(site.displayName.ifBlank { site.username })
        val r = jsEsc(site.role)
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<style>html,body{margin:0;height:100%;background:#0F172A;color:#8B8FF0;" +
            "font-family:-apple-system,sans-serif;display:flex;align-items:center;" +
            "justify-content:center;font-size:14px}</style></head><body>" +
            "<div>正在进入管理页…</div><script>(function(){try{" +
            "localStorage.setItem('qt_token','$t');" +
            "localStorage.setItem('qt_user','$u');" +
            "localStorage.setItem('qt_role','$r');" +
            "}catch(e){}setTimeout(function(){location.replace('/');},30);})();</script></body></html>"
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
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            // ★ 进度条必须占「恒定 slot」：v3.18.43 初版写的是 `if (progress in 1..99) { ... }`，
            //   进度条出现/消失会改变 Column 的 slot 结构，Compose 有可能把后面的 AndroidView
            //   当作新节点重建 → WebView 重建 → 重新导航 → 又是一次闪。
            //   改成恒定占位的 Box + 动态高度，slot 永不变，AndroidView 永远复用同一个节点。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (progress in 1..99) 4.dp else 0.dp)
            ) {
                if (progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            loadWithOverviewMode = true
                            useWideViewPort = true
                            setSupportZoom(true)
                            builtInZoomControls = true
                            displayZoomControls = false
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                            userAgentString = userAgentString + " QiTongApp/3.18.43"
                        }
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

                            // 不拦截任何资源，交给系统正常加载
                            override fun shouldInterceptRequest(
                                v: WebView?, req: WebResourceRequest?
                            ): WebResourceResponse? = null

                            override fun onPageFinished(v: WebView?, url: String?) {
                                super.onPageFinished(v, url)
                                if (v == null || url == null) return
                                if (baseUrl.isBlank() || !url.startsWith(baseUrl)) return
                                // 已经补过 / 已刷过 → 直接返回，绝不重复触发（爆闪根因②）
                                if (injectedOnce.get() || reloadCount.get() >= 1) return
                                v.evaluateJavascript(
                                    "(function(){try{return localStorage.getItem('qt_token')||''}catch(e){return ''}})()"
                                ) { raw ->
                                    val has = raw != null && raw != "null" && raw.trim('"').isNotBlank()
                                    if (!has && reloadCount.compareAndSet(0, 1)) {
                                        injectedOnce.set(true)
                                        val js = "try{" +
                                            "localStorage.setItem('qt_token','${jsEsc(site.token)}');" +
                                            "localStorage.setItem('qt_user','${jsEsc(site.displayName.ifBlank { site.username })}');" +
                                            "localStorage.setItem('qt_role','${jsEsc(site.role)}');" +
                                            "}catch(e){}"
                                        v.evaluateJavascript(js) {
                                            v.postDelayed({ v.reload() }, 200)
                                        }
                                    } else {
                                        injectedOnce.set(true)
                                    }
                                }
                            }
                        }

                        webChromeClient = object : android.webkit.WebChromeClient() {
                            override fun onProgressChanged(v: WebView?, newProgress: Int) {
                                progress = newProgress
                            }
                        }

                        // ★ 唯一一次导航
                        if (site.token.isNotBlank() && baseUrl.isNotBlank()) {
                            loadDataWithBaseURL(
                                "$baseUrl/",
                                bootHtml(),
                                "text/html",
                                "UTF-8",
                                null
                            )
                        } else {
                            loadUrl(baseUrl)
                        }

                        holder.wv = this   // 写入 holder，不触发重组
                    }
                },
                // ★ update 必须为空：写 state 或 loadUrl 都会引发无限重建
                update = { }
            )
        }
    }
}