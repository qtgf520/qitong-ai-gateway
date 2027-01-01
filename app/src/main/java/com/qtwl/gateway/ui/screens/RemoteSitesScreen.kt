package com.qtwl.gateway.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qtwl.gateway.remote.RemoteClient
import com.qtwl.gateway.remote.RemoteSite
import com.qtwl.gateway.remote.RemoteStatusSync
import com.qtwl.gateway.ui.viewmodel.GatewayViewModel
import com.qtwl.gateway.utils.localizedText
import kotlinx.coroutines.launch

/**
 * 远程站点（登录渠道）页
 *
 * 用途：把线上 Docker 版网关当成「远程管理面板」。
 *   1. 添加站点：填自己的域名/服务器地址 + 账号密码
 *   2. 登录 → 拿 token（支持两步验证）
 *   3. 登录后直接看远程服务商/模型/概览，并能在 APP 内远程启停、同步模型
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteSitesScreen(
    viewModel: GatewayViewModel = viewModel(factory = GatewayViewModel.Factory()),
    onBack: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val client = remember { RemoteClient() }

    var sites by remember { mutableStateOf(client.loadSites()) }
    var editing by remember { mutableStateOf<RemoteSite?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }

    // 已登录站点的远程数据
    var activeId by remember { mutableStateOf("") }
    var remoteProviders by remember { mutableStateOf<List<Map<String, String>>>(emptyList()) }
    var remoteModels by remember { mutableStateOf<List<Map<String, String>>>(emptyList()) }
    var remoteStats by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var quickBusy by remember { mutableStateOf(false) }
    var remoteStatus by remember { mutableStateOf<RemoteClient.RemoteStatus?>(null) }
    // ★ v3.18.42「打开」= 直接进入该站网页管理
    var webSite by remember { mutableStateOf<RemoteSite?>(null) }
    // ★ v3.18.52 MCP 控制台（动态发现线上全部能力）
    var mcpSite by remember { mutableStateOf<RemoteSite?>(null) }

    fun reload() { sites = client.loadSites() }

    fun loadRemote(site: RemoteSite) {
        scope.launch {
            loading = true
            activeId = site.id
            // ★ v3.18.41 先拉实时状态（在线/版本/当前模型）
            remoteStatus = client.fetchRemoteStatus(site)
            remoteStats = client.fetchStats(site).getOrDefault(emptyMap())
            remoteProviders = client.fetchProviders(site).getOrDefault(emptyList())
            remoteModels = client.fetchModels(site).getOrDefault(emptyList())
            loading = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(localizedText("🌐 远程站点（登录渠道）", "🌐 Remote sites (login channels)")) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, contentDescription = "返回") }
                }
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            localizedText("💡 说明", "💡 About"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            localizedText(
                                "添加你自己的线上 Docker 版地址（域名或 IP:端口），登录后可在本 APP 内直接远程管理那台网关：看服务商/模型、远程启停、同步模型。",
                                "Add your own online Docker gateway (domain or IP:port). After logging in you can manage it right here: view providers/models, toggle them, sync models."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (statusText.isNotBlank()) {
                item {
                    Text(
                        statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (statusText.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
            }

            // ---------- ★ v3.18.41 线上状态同步到通知栏 ----------
            item {
                var notifyOn by remember { mutableStateOf(RemoteStatusSync.isEnabled()) }
                var lastText by remember { mutableStateOf(RemoteStatusSync.getLastText()) }
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    localizedText("🔔 线上状态通知", "🔔 Online status notification"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    localizedText(
                                        "开启后每分钟拉一次线上网关状态（在线/版本/当前模型），直接显示在通知栏",
                                        "Polls your online gateway every minute and shows it in the notification bar"
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(checked = notifyOn, onCheckedChange = {
                                notifyOn = it
                                RemoteStatusSync.setEnabled(it)
                                statusText = if (it) localizedText("✅ 已开启线上状态通知", "✅ Enabled")
                                else localizedText("已关闭线上状态通知", "Disabled")
                            })
                        }
                        if (notifyOn) {
                            TextButton(onClick = {
                                scope.launch {
                                    RemoteStatusSync.tick()
                                    lastText = RemoteStatusSync.getLastText()
                                }
                            }) {
                                Text(localizedText("🔄 立即刷新一次", "🔄 Refresh now"))
                            }
                            if (lastText.isNotBlank()) {
                                Text(
                                    lastText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        localizedText("站点列表", "Sites"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    FilledTonalButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(localizedText("添加站点", "Add site"))
                    }
                }
            }

            if (sites.isEmpty()) {
                item {
                    Text(
                        localizedText("还没有站点。点击「添加站点」填你自己的线上地址。", "No site yet. Tap Add site to enter your online address."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            items(sites, key = { it.id }) { site ->
                val loggedIn = site.isLoggedIn()
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (site.id == activeId) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                site.name.ifBlank { site.normalizedBase() },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Surface(
                                color = if (loggedIn) MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)
                                else MaterialTheme.colorScheme.outline.copy(alpha = 0.15f),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Text(
                                    if (loggedIn) localizedText("已登录", "Signed in")
                                    else localizedText("未登录", "Signed out"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (loggedIn) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                        Text(
                            site.normalizedBase(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (loggedIn) {
                            Text(
                                localizedText("账号：", "Account: ") + site.displayName.ifBlank { site.username } +
                                    site.role.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty(),
                                style = MaterialTheme.typography.bodySmall
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!loggedIn) {
                                TextButton(
                                    enabled = !quickBusy,
                                    onClick = {
                                        // ★ v3.18.41 一键登录：账号密码已存就直接登，不进对话框
                                        if (site.username.isBlank() || site.password.isBlank()) {
                                            editing = site
                                            return@TextButton
                                        }
                                        scope.launch {
                                            quickBusy = true
                                            statusText = localizedText("⏳ 正在一键登录…", "⏳ Signing in…")
                                            try {
                                                val out = client.login(site)
                                                statusText = when {
                                                    out.ok -> localizedText("✅ 登录成功", "✅ Signed in")
                                                    out.needTotp -> localizedText("❌ 需要两步验证码，请点「编辑」输入", "2FA required, tap Edit")
                                                    else -> "❌ " + out.message
                                                }
                                                reload()
                                                if (out.ok) loadRemote(client.getSite(site.id) ?: site)
                                            } catch (e: Throwable) {
                                                statusText = "❌ " + (e.message ?: e.javaClass.simpleName)
                                            } finally {
                                                quickBusy = false
                                            }
                                        }
                                    }
                                ) {
                                    if (quickBusy) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(localizedText("一键登录", "Quick sign in"))
                                }
                                IconButton(onClick = { editing = site }) {
                                    Icon(Icons.Default.Edit, contentDescription = localizedText("填写账号密码", "Enter credentials"))
                                }
                            } else {
                                // ★ v3.18.42：打开 = 直接进入该站的网页管理（免登录）
                                Button(
                                    onClick = {
                                        // ★ v3.18.54 打开前先验 token：线上会话 7 天过期，
                                        //   过期后注进 WebView 就是「页面能开、全 401、被跳登录」，
                                        //   用户看到的就是「获取不到登录态」。过期则用存的账密静默续期。
                                        scope.launch {
                                            statusText = localizedText("⏳ 检查登录态…", "⏳ Checking session…")
                                            val valid = runCatching { client.isTokenValid(site) }.getOrDefault(false)
                                            if (valid) {
                                                webSite = site
                                                statusText = ""
                                            } else {
                                                val renewed = runCatching { client.refreshSession(site) }.getOrNull()
                                                if (renewed != null) {
                                                    reload()
                                                    webSite = renewed
                                                    statusText = localizedText("✅ 登录态已自动续期", "✅ Session renewed")
                                                } else {
                                                    webSite = site
                                                    statusText = localizedText(
                                                        "⚠️ 登录态可能已过期，已尝试自动续期。若管理页跳登录，请点「一键登录」重登",
                                                        "⚠️ Session may be expired. If it jumps to login, tap Quick sign in"
                                                    )
                                                }
                                            }
                                        }
                                    },
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(localizedText("打开管理", "Open admin"))
                                }
                                // ★ v3.18.52 MCP 控制台：动态发现并调用线上全部能力
                                TextButton(onClick = { mcpSite = site }) {
                                    Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(localizedText("MCP", "MCP"))
                                }
                                TextButton(onClick = {
                                    // 展开/收起该站的原生面板（状态/服务商/模型）
                                    if (activeId == site.id) {
                                        activeId = ""
                                    } else {
                                        loadRemote(site)
                                    }
                                }) {
                                    Icon(
                                        if (activeId == site.id) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = null, modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(2.dp))
                                    Text(localizedText("展开", "Expand"))
                                }
                                TextButton(onClick = {
                                    scope.launch {
                                        try {
                                            client.logout(site)
                                            reload()
                                            if (activeId == site.id) {
                                                activeId = ""
                                                remoteProviders = emptyList()
                                                remoteModels = emptyList()
                                                remoteStats = emptyMap()
                                                remoteStatus = null
                                            }
                                            statusText = localizedText("已退出 ${site.name}", "Signed out of ${site.name}")
                                        } catch (e: Throwable) {
                                            statusText = "❌ " + (e.message ?: e.javaClass.simpleName)
                                        }
                                    }
                                }) {
                                    Icon(Icons.Default.Logout, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(localizedText("退出", "Sign out"))
                                }
                            }
                            TextButton(onClick = { editing = site }) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(localizedText("编辑", "Edit"))
                            }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = {
                                client.deleteSite(site.id)
                                reload()
                                if (activeId == site.id) activeId = ""
                            }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = localizedText("删除站点", "Delete site"),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }

            // ---------- 远程数据面板 ----------
            if (activeId.isNotBlank()) {
                val active = sites.firstOrNull { it.id == activeId }
                if (active != null) {
                    item {
                        HorizontalDivider()
                    }
                    item {
                        Text(
                            localizedText("📡 远程：", "📡 Remote: ") + (active.name.ifBlank { active.normalizedBase() }),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    // ★ v3.18.42 实时状态卡（在线/版本/当前模型/运行时长）
                    remoteStatus?.let { st ->
                        item {
                            Card(colors = CardDefaults.cardColors(
                                containerColor = if (st.online) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.errorContainer
                            )) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(st.summary(), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    if (st.online) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                            Text(
                                                localizedText("版本 ", "Version ") + st.version.ifBlank { "-" },
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                            Text(
                                                localizedText("模型 ", "Model ") + (st.runtimeActive.ifBlank { st.activeModel }).ifBlank { "-" },
                                                style = MaterialTheme.typography.labelSmall
                                            )
                                            Text("在途 ${st.inflightCount}", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    // ★ v3.18.42 通知栏固定显示该站
                                    val pinned = RemoteStatusSync.getPinnedSiteId() == active.id
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            localizedText("通知栏显示本站状态", "Show this site in notifications"),
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Switch(
                                            checked = pinned,
                                            onCheckedChange = { on ->
                                                RemoteStatusSync.setPinnedSiteId(if (on) active.id else "")
                                                if (on && !RemoteStatusSync.isEnabled()) {
                                                    RemoteStatusSync.setEnabled(true)
                                                    statusText = localizedText("✅ 已开启通知栏并固定本站", "✅ Pinned to notifications")
                                                } else {
                                                    statusText = if (on)
                                                        localizedText("✅ 通知栏已固定本站", "✅ Pinned")
                                                    else localizedText("通知栏改回显示全部站点", "Showing all sites")
                                                }
                                                scope.launch {
                                                    try { RemoteStatusSync.tick() } catch (_: Throwable) {}
                                                }
                                            },
                                            modifier = Modifier.height(24.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (loading) {
                        item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                Spacer(Modifier.width(8.dp))
                                Text(localizedText("读取中…", "Loading…"), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    if (remoteStats.isNotEmpty()) {
                        item {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(localizedText("概览", "Overview"), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                                    remoteStats.entries.take(12).forEach { (k, v) ->
                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                            Text(k, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            Text(v, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (remoteProviders.isNotEmpty()) {
                        item {
                            Text(
                                localizedText("服务商（${remoteProviders.size}）", "Providers (${remoteProviders.size})"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        items(remoteProviders) { p ->
                            val id = p["id"] ?: p["providerId"] ?: ""
                            val name = p["name"] ?: p["displayName"] ?: "P$id"
                            val enabled = (p["enabled"] ?: p["isEnabled"] ?: "true").let { it == "true" || it == "1" }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                        Text(
                                            p["baseUrl"] ?: p["type"] ?: "",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = enabled,
                                        onCheckedChange = { _ ->
                                            if ((p["id"] ?: "").isBlank()) return@Switch
                                            scope.launch {
                                                // ★ v3.18.41 新契约：传整条服务商记录（线上 toggle 走 POST /api/providers）
                                                val r = client.toggleProvider(active, p)
                                                statusText = r.getOrNull()?.let { "✅ $it" }
                                                    ?: ("❌ " + (r.exceptionOrNull()?.message ?: ""))
                                                loadRemote(active)
                                            }
                                        },
                                        modifier = Modifier.height(24.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (remoteModels.isNotEmpty()) {
                        item {
                            Text(
                                localizedText("模型（${remoteModels.size}）", "Models (${remoteModels.size})"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        items(remoteModels.take(60)) { m ->
                            val modelId = m["modelId"] ?: m["model"] ?: ""
                            val providerId = m["providerId"] ?: ""
                            val display = m["customAlias"]?.takeIf { it.isNotBlank() }
                                ?: m["displayName"] ?: modelId
                            val enabled = (m["enabled"] ?: m["isEnabled"] ?: "true").let { it == "true" || it == "1" }
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(display, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            "P$providerId · $modelId",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = enabled,
                                        onCheckedChange = { _ ->
                                            if (modelId.isBlank() || (m["id"] ?: "").isBlank()) return@Switch
                                            scope.launch {
                                                // ★ v3.18.41 新契约：传整条模型记录（线上用数字 id）
                                                val r = client.toggleModel(active, m)
                                                statusText = r.getOrNull()?.let { "✅ $it" }
                                                    ?: ("❌ " + (r.exceptionOrNull()?.message ?: ""))
                                                loadRemote(active)
                                            }
                                        },
                                        modifier = Modifier.height(24.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------- 添加 / 登录 站点对话框 ----------
    if (showAdd || editing != null) {
        RemoteSiteDialog(
            initial = editing,
            onDismiss = { showAdd = false; editing = null },
            onSaved = { reload(); showAdd = false; editing = null },
            onStatus = { statusText = it }
        )
    }

    // ---------- ★ v3.18.42 网页管理（免登录注入）----------
    webSite?.let { ws ->
        androidx.activity.compose.BackHandler { webSite = null }
        RemoteWebAdminScreen(site = ws, onBack = { webSite = null })
    }

    // ---------- ★ v3.18.52 MCP 控制台 ----------
    mcpSite?.let { ms ->
        androidx.activity.compose.BackHandler { mcpSite = null }
        RemoteMcpScreen(site = ms, onBack = { mcpSite = null })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RemoteSiteDialog(
    initial: RemoteSite?,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
    onStatus: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val client = remember { RemoteClient() }

    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var baseUrl by remember { mutableStateOf(initial?.baseUrl.orEmpty()) }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var totp by remember { mutableStateOf("") }
    var needTotp by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    // ★ v3.18.55 MCP 头 Key（可选：不填走自动换码）
    var mcpHeaderName by remember { mutableStateOf(initial?.mcpHeaderName.orEmpty().ifBlank { "X-MCP-Token" }) }
    var mcpHeaderValue by remember { mutableStateOf(initial?.mcpHeaderValue.orEmpty()) }

    fun doLogin() {
        scope.launch {
            busy = true
            msg = localizedText("连接中…", "Connecting…")
            // ★ v3.18.41 全包兜底：任何异常都只显示为提示，绝不让 APP 闪退
            try {
                val site = (initial ?: RemoteSite()).copy(
                    name = name.trim(),
                    baseUrl = baseUrl.trim(),
                    username = username.trim(),
                    password = password,
                    mcpHeaderName = mcpHeaderName.trim(),
                    mcpHeaderValue = mcpHeaderValue.trim()
                )
                if (site.normalizedBase().isBlank()) {
                    msg = "❌ " + localizedText("请填写网关地址", "Please enter gateway address")
                    busy = false
                    return@launch
                }
                val pingErr = client.ping(site)
                if (pingErr != null) {
                    msg = "❌ $pingErr"
                    busy = false
                    return@launch
                }
                val out = client.login(site, totp)
                if (out.needTotp) {
                    needTotp = true
                    msg = localizedText("请输入两步验证码", "Enter 2FA code")
                    busy = false
                    return@launch
                }
                if (out.ok) {
                    msg = localizedText("✅ 登录成功", "✅ Signed in")
                    onStatus(msg)
                    onSaved()
                } else {
                    msg = "❌ " + out.message
                }
            } catch (e: Throwable) {
                msg = "❌ " + localizedText("登录异常：", "Login error: ") +
                    (e.message ?: e.javaClass.simpleName)
                msg = msg.replace("\"", "'").replace("\n", " ")
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial?.isLoggedIn() == true) localizedText("编辑站点", "Edit site") else localizedText("添加 / 登录站点", "Add / sign in site")) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text(localizedText("备注名（如：香港服务器）", "Label (e.g. HK server)")) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = baseUrl, onValueChange = { baseUrl = it }, singleLine = true,
                    label = { Text(localizedText("地址", "Address")) },
                    placeholder = { Text("https://gw.example.com 或 1.2.3.4:18080") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username, onValueChange = { username = it }, singleLine = true,
                    label = { Text(localizedText("账号", "Username")) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    label = { Text(localizedText("密码", "Password")) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (needTotp) {
                    OutlinedTextField(
                        value = totp, onValueChange = { totp = it.filter { c -> c.isDigit() }.take(6) },
                        singleLine = true,
                        label = { Text(localizedText("两步验证码", "2FA code")) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                // ★ v3.18.55 MCP 头 Key（可选）
                OutlinedTextField(
                    value = mcpHeaderName, onValueChange = { mcpHeaderName = it.trim() }, singleLine = true,
                    label = { Text(localizedText("MCP 头名称（可选）", "MCP header name (optional)")) },
                    placeholder = { Text("X-MCP-Token") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = mcpHeaderValue, onValueChange = { mcpHeaderValue = it }, singleLine = true,
                    label = { Text(localizedText("MCP 头 Key（6 位授权码 / sk- Key，可选）", "MCP header key (optional)")) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                if (msg.isNotBlank()) {
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (msg.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
                Button(
                    enabled = !busy && baseUrl.isNotBlank(),
                    onClick = { doLogin() },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text(
                        if (needTotp) localizedText("提交验证码", "Submit code")
                        else localizedText("登录", "Sign in")
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // 仅保存配置不登录
                client.upsertSite(
                    (initial ?: RemoteSite()).copy(
                        name = name.trim(), baseUrl = baseUrl.trim(),
                        username = username.trim(), password = password,
                        mcpHeaderName = mcpHeaderName.trim(),
                        mcpHeaderValue = mcpHeaderValue.trim()
                    )
                )
                onSaved()
            }) { Text(localizedText("仅保存", "Save only")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(localizedText("取消", "Cancel")) }
        }
    )
}