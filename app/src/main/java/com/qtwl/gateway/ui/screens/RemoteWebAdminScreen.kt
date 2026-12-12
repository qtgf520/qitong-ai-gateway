package com.qtwl.gateway.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.qtwl.gateway.remote.RemoteSite
import com.qtwl.gateway.utils.localizedText
import java.io.ByteArrayInputStream

/**
 * 线上网关「网页管理」页（v3.18.42）
 *
 * 需求原文：「远程站点 打开 直接打开 已登录好的 进入管理页面 进入网页管理
 *            但打开前让网页获取当前登录的每个不一样的登录参数」
 *
 * 实现要点（**关键**）：
 *   线上前端（AdminJs1.kt）用 localStorage 存三样东西：
 *     qt_token = 登录 token
 *     qt_user  = 显示用用户名
 *     qt_role  = 角色（admin / user）
 *   每个站点这三样都不一样，所以必须在**真实页面加载之前**把它们写进该站点的
 *   localStorage —— 按 origin（scheme://host:port）天然隔离，多站点互不污染。
 *
 * 做法：拦截首个文档请求（/ 或 /admin 等），返回一个几十字节的引导页：
 *     <script>localStorage.setItem('qt_token','...');...location.replace('/');</script>
 *   浏览器执行后立刻跳到真实首页，此时 localStorage 已就绪（SPA 读 token 时能拿到），
 *   用户看到的是**真实页面直接打开且已登录**，没有「先显示登录框再跳转」的闪烁。
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteWebAdminScreen(
    site: RemoteSite,
    onBack: () -> Unit
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    // ★ 注意：WebView 的 shouldInterceptRequest 在**后台线程**回调，
    //   绝不能在此写 Compose state（会崩），所以用 AtomicBoolean 而非 mutableStateOf
    val booted = remember { java.util.concurrent.atomic.AtomicBoolean(false) }

    // ★ v3.18.42 返回键：网页能后退就先后退，退到根才关闭本页
    androidx.activity.compose.BackHandler(enabled = true) {
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onBack()
        }
    }

    val baseUrl = remember(site.id) { site.normalizedBase() }

    /** 把站点凭证拼成一段安全的 JS（单引号/反斜杠转义，防注入破坏脚本） */
    fun bootHtml(): String {
        fun esc(s: String): String = s
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "")
            .replace("</", "<\\/")
        val token = esc(site.token)
        val user = esc(site.displayName.ifBlank { site.username })
        val role = esc(site.role)
        return """
            <!DOCTYPE html><html><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{background:#0F172A;color:#4F46E5;font-family:sans-serif;display:flex;
            align-items:center;justify-content:center;height:100vh;margin:0;font-size:14px}</style>
            </head><body>
            <div>正在进入管理页…</div>
            <script>
              try {
                localStorage.setItem('qt_token','$token');
                localStorage.setItem('qt_user','$user');
                localStorage.setItem('qt_role','$role');
              } catch (e) {}
              location.replace('/');
            </script>
            </body></html>
        """.trimIndent()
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
                    IconButton(onClick = { webView?.reload() }) {
                        Icon(Icons.Default.Refresh, contentDescription = localizedText("刷新", "Refresh"))
                    }
                }
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (progress in 1..99) {
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            }
            Box(modifier = Modifier.fillMaxSize()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true          // ★ 必须：localStorage 才能用
                                databaseEnabled = true
                                loadWithOverviewMode = true
                                useWideViewPort = true
                                setSupportZoom(true)
                                builtInZoomControls = true
                                displayZoomControls = false
                                javaScriptCanOpenWindowsAutomatically = false
                                setSupportMultipleWindows(false)
                                cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                                userAgentString = userAgentString + " QiTongApp/3.18.42"
                            }
                            // Cookie 也带上 token，部分接口/中间件可能读 cookie
                            runCatching {
                                CookieManager.getInstance().setAcceptCookie(true)
                                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            }
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): Boolean = false   // 全部在应用内打开

                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?
                                ): WebResourceResponse? {
                                    val req = request ?: return null
                                    // 只拦「主文档 GET」，且只拦第一次（避免后续导航被劫持）
                                    if (booted.get()) return null
                                    if (req.method != "GET") return null
                                    if (!req.isForMainFrame) return null
                                    val url = req.url?.toString() ?: return null
                                    // 只处理本站点（同 origin）的页面
                                    if (!url.startsWith(baseUrl)) return null
                                    // 静态资源不拦
                                    if (url.substringBefore('?').matches(Regex(".*\\.(js|css|png|jpg|jpeg|svg|ico|woff2?|ttf|map)$"))) {
                                        return null
                                    }
                                    booted.set(true)
                                    val html = bootHtml()
                                    return WebResourceResponse(
                                        "text/html", "UTF-8",
                                        ByteArrayInputStream(html.toByteArray(Charsets.UTF_8))
                                    )
                                }

                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    // 兜底：如果真实页面加载完发现没有 token（引导页执行失败），
                                    // 再注入一次并刷新，保证一定能免登录进去
                                    view?.evaluateJavascript(
                                        "(function(){try{return localStorage.getItem('qt_token')||''}catch(e){return ''}})()"
                                    ) { tokenInPage ->
                                        val has = tokenInPage != null && tokenInPage != "null" &&
                                            tokenInPage.trim('"').isNotBlank()
                                        if (!has && url != null && url.startsWith(baseUrl) &&
                                            !url.contains("__qtboot")) {
                                            val js = buildString {
                                                append("try{")
                                                fun put(k: String, v: String) {
                                                    val e = v.replace("\\", "\\\\").replace("'", "\\'")
                                                        .replace("\n", "\\n").replace("\r", "")
                                                    append("localStorage.setItem('").append(k).append("','")
                                                        .append(e).append("');")
                                                }
                                                put("qt_token", site.token)
                                                put("qt_user", site.displayName.ifBlank { site.username })
                                                put("qt_role", site.role)
                                                append("}catch(e){}")
                                            }
                                            view.evaluateJavascript(js) {
                                                view.postDelayed({ view.reload() }, 120)
                                            }
                                        }
                                    }
                                }
                            }
                            webChromeClient = object : android.webkit.WebChromeClient() {
                                override fun onProgressChanged(v: WebView?, newProgress: Int) {
                                    progress = newProgress
                                }
                            }
                            loadUrl(baseUrl)
                            webView = this
                        }
                    },
                    update = { webView = it }
                )
            }
        }
    }
}