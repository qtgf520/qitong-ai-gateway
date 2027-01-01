package com.qtwl.gateway.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.qtwl.gateway.remote.RemoteClient
import com.qtwl.gateway.remote.RemoteMcpClient
import com.qtwl.gateway.remote.RemoteSite
import com.qtwl.gateway.utils.localizedText
import kotlinx.coroutines.launch

/**
 * ★ v3.18.52 线上网关 MCP 控制台
 *
 * ============================================================
 * 这一页解决什么问题
 * ============================================================
 * 线上 Docker 版网关从 v1.264 起就对外提供标准 MCP 服务端（POST /mcp）。
 * 但 APP 端一直只能通过「硬编码的 5 个 REST 接口」去控制它 ——
 * 线上加了新能力，APP 看不到、也调不了，必须等人改 APP 发新版。
 *
 * 本页把 MCP 协议完整接进来：
 *   1. 探活（GET /mcp）→ 确认该站点支不支持 MCP
 *   2. 握手（initialize）→ 拿到线上版本号与「当前以谁的身份操作」
 *   3. 工具清单（tools/list）→ 动态发现全部能力，无需改 APP 即可用上新能力
 *   4. 调用（tools/call）→ 点一个工具、填参数、直接执行，结果显示在本页
 *
 * ============================================================
 * 关键设计
 * ============================================================
 * · 授权码自动换取（见 RemoteMcpClient.ensureCode）：会话 token → 6 位码 → MCP
 * · 只读/写操作在列表里就用徽章标出来，避免误操作管理员级工具
 * · 工具数量可能 38+ 并持续增长 → 顶部搜索框按名字/描述过滤
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteMcpScreen(
    site: RemoteSite,
    onBack: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val client = remember { RemoteMcpClient() }
    val remoteClient = remember { RemoteClient() }

    // ★ v3.18.55 站点可编辑（改 MCP 头 key 后立刻用新站点重连，不必退出重进）
    var curSite by remember(site.id) { mutableStateOf(site) }

    var probe by remember { mutableStateOf<RemoteMcpClient.McpProbe?>(null) }
    var handshake by remember { mutableStateOf("") }
    var tools by remember { mutableStateOf<List<RemoteMcpClient.McpTool>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var calling by remember { mutableStateOf<RemoteMcpClient.McpTool?>(null) }
    var lastResult by remember { mutableStateOf("") }

    // ★ v3.18.55 头 key 绑定对话框
    var showHeaderDialog by remember { mutableStateOf(false) }
    // ★ v3.18.55 通过 MCP 拉线上模型的进度/结果
    var modelLoading by remember { mutableStateOf(false) }
    var modelMsg by remember { mutableStateOf("") }
    var mcpModels by remember { mutableStateOf<List<String>>(emptyList()) }

    suspend fun loadAll(s: RemoteSite) {
        loading = true
        try {
            val p = client.probe(s)
            probe = p
            if (!p.supported) {
                msg = localizedText(
                    "该站点未提供 MCP 端点：${p.message}",
                    "No MCP endpoint: ${p.message}"
                )
            } else {
                val init = client.initialize(s)
                if (init.ok) handshake = init.text
                val r = client.listTools(s)
                tools = r.getOrNull() ?: emptyList()
                msg = if (r.isSuccess) {
                    localizedText("发现 ${tools.size} 个线上能力", "Found ${tools.size} capabilities")
                } else {
                    localizedText(
                        "拉取工具失败：${r.exceptionOrNull()?.message ?: ""}",
                        "Failed: ${r.exceptionOrNull()?.message ?: ""}"
                    )
                }
            }
        } catch (e: Throwable) {
            msg = localizedText("异常：${e.message}", "Error: ${e.message}")
        } finally {
            loading = false
        }
    }

    /** 首次进入：探活 + 拿工具清单 */
    LaunchedEffect(site.id) {
        loadAll(curSite)
    }

    val filtered = remember(tools, query) {
        val q = query.trim().lowercase()
        if (q.isBlank()) tools
        else tools.filter {
            it.name.lowercase().contains(q) || it.description.lowercase().contains(q)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            localizedText("🔌 MCP 控制台", "🔌 MCP console"),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            site.name.ifBlank { site.normalizedBase() },
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = localizedText("返回", "Back"))
                    }
                },
                actions = {
                    // ★ v3.18.55 头 key 绑定入口
                    IconButton(onClick = { showHeaderDialog = true }) {
                        Icon(
                            androidx.compose.material.icons.Icons.Default.Lock,
                            contentDescription = localizedText("绑定头 Key", "Header key")
                        )
                    }
                    IconButton(onClick = {
                        scope.launch {
                            loadAll(curSite)
                        }
                    }) {
                        Icon(Icons.Default.Refresh, contentDescription = localizedText("刷新", "Refresh"))
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // ---------- 连接状态 ----------
            item {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = when {
                            probe == null -> MaterialTheme.colorScheme.surfaceVariant
                            probe?.supported == true -> MaterialTheme.colorScheme.primaryContainer
                            else -> MaterialTheme.colorScheme.errorContainer
                        }
                    )
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            when {
                                probe == null -> localizedText("探测中…", "Probing…")
                                probe?.supported == true -> localizedText("✅ MCP 已打通", "✅ MCP connected")
                                else -> localizedText("❌ 不支持 MCP", "❌ Not supported")
                            },
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.titleSmall
                        )
                        probe?.let { p ->
                            if (p.supported) {
                                Text(
                                    "${p.serverName} · v${p.version.ifBlank { "-" }} · ${p.endpoint}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                        if (handshake.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                handshake,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (msg.isNotBlank()) {
                            Text(msg, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }

            // ---------- ★ v3.18.55 头 Key 绑定 + 通过 MCP 获取线上模型 ----------
            item {
                val hdrBound = client.hasHeaderBinding(curSite)
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    localizedText("🔑 MCP 头 Key 绑定", "🔑 MCP header key"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    if (hdrBound) {
                                        curSite.mcpHeaderName.ifBlank { "X-MCP-Token" } + ": " +
                                            maskSecret(curSite.mcpHeaderValue)
                                    } else {
                                        localizedText(
                                            "未绑定（用登录 token 自动换 6 位授权码）",
                                            "Not bound (auto code exchange)"
                                        )
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (hdrBound) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = { showHeaderDialog = true }) {
                                Text(if (hdrBound) localizedText("修改", "Edit") else localizedText("绑定", "Bind"))
                            }
                        }
                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    localizedText("📦 通过 MCP 获取线上模型", "📦 Fetch online models via MCP"),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    localizedText(
                                        "调线上 model_get_all 工具，token 过期也能拉（只要有头 key）",
                                        "Calls model_get_all; works even if session token expired"
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                enabled = !modelLoading,
                                onClick = {
                                    scope.launch {
                                        modelLoading = true
                                        modelMsg = localizedText("⏳ 正在通过 MCP 获取…", "⏳ Fetching…")
                                        mcpModels = emptyList()
                                        val r = runCatching { client.fetchModelsViaMcp(curSite) }.getOrNull()
                                        val list = r?.getOrNull().orEmpty()
                                        if (list.isNotEmpty()) {
                                            mcpModels = list
                                            modelMsg = localizedText("✅ 获取到 ${list.size} 个模型", "✅ ${list.size} models")
                                        } else {
                                            modelMsg = "❌ " + (r?.exceptionOrNull()?.message ?: "获取失败")
                                        }
                                        modelLoading = false
                                    }
                                }
                            ) {
                                Text(localizedText("获取模型", "Fetch"))
                            }
                        }
                        if (modelMsg.isNotBlank()) {
                            Text(
                                modelMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (modelMsg.startsWith("❌")) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary
                            )
                        }
                        if (mcpModels.isNotEmpty()) {
                            Text(
                                mcpModels.take(40).joinToString("\n") { "· $it" } +
                                    if (mcpModels.size > 40) "\n… 共 ${mcpModels.size} 个" else "",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }

            // ---------- 搜索 ----------
            if (tools.isNotEmpty()) {
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(localizedText("搜索能力（名称 / 描述）", "Search tools")) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }
                    )
                }
            }

            // ---------- 上次结果 ----------
            if (lastResult.isNotBlank()) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    localizedText("📤 执行结果", "📤 Result"),
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = { lastResult = "" }) {
                                    Text(localizedText("收起", "Hide"))
                                }
                            }
                            Text(lastResult, style = MaterialTheme.typography.bodySmall)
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

            // ---------- 工具列表 ----------
            items(filtered, key = { it.name }) { t ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    onClick = { calling = t }
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                t.name,
                                fontWeight = FontWeight.Medium,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            if (t.readOnly) {
                                Text(
                                    localizedText("只读", "read"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                Text(
                                    localizedText("可写", "write"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        Text(
                            t.description,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (t.paramHint.isNotBlank()) {
                            Text(
                                t.paramHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (!loading && tools.isEmpty() && probe?.supported == true) {
                item {
                    Text(
                        localizedText(
                            "未取到工具清单。可能是授权码申请失败（站点登录态失效），或线上 MCP 已被管理员关闭。",
                            "No tools. Token may be stale or MCP disabled on server."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    // ---------- 调用对话框 ----------
    calling?.let { tool ->
        McpCallDialog(
            tool = tool,
            onDismiss = { calling = null },
            onRun = { args ->
                scope.launch {
                    val r = client.callTool(curSite, tool.name, args)
                    lastResult = if (r.ok) r.text else "❌ " + r.error.ifBlank { "调用失败" }
                    calling = null
                }
            }
        )
    }

    // ---------- ★ v3.18.55 头 Key 绑定对话框 ----------
    if (showHeaderDialog) {
        McpHeaderDialog(
            site = curSite,
            onDismiss = { showHeaderDialog = false },
            onSave = { name, value ->
                val saved = remoteClient.upsertSite(
                    curSite.copy(mcpHeaderName = name.trim(), mcpHeaderValue = value.trim())
                )
                curSite = saved
                showHeaderDialog = false
                msg = if (value.isBlank())
                    localizedText("已解除头 Key 绑定", "Header key cleared")
                else localizedText("✅ 已绑定头 Key，正在重连…", "✅ Header key bound, reconnecting…")
                scope.launch { loadAll(saved) }
            }
        )
    }
}

/** 把密钥打码，只留首尾（日志/界面都不允许出现完整 key） */
private fun maskSecret(v: String): String {
    val s = v.removePrefix("Bearer ").trim()
    if (s.isBlank()) return ""
    return if (s.length <= 8) "·".repeat(s.length)
    else s.take(4) + "·".repeat(minOf(8, s.length - 8)) + s.takeLast(4)
}

/**
 * ★ v3.18.55 MCP 头 Key 绑定对话框。
 * 用户可填任意请求头名（默认 X-MCP-Token），值与线上 resolveMcpAuth 对应：
 *   · 6 位纯数字 = 账号授权码（拿该账号权限）
 *   · sk- 开头 = 网关 API Key（拿 owner 权限）
 *   · 留空 = 走自动换码流程
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun McpHeaderDialog(
    site: RemoteSite,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit
) {
    var name by remember { mutableStateOf(site.mcpHeaderName.ifBlank { "X-MCP-Token" }) }
    var value by remember { mutableStateOf(site.mcpHeaderValue) }
    var reveal by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedText("🔑 MCP 头 Key 绑定", "🔑 MCP header key"), style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    localizedText(
                        "填 6 位账号授权码（个人中心 → 账号授权码）或 sk- 网关 API Key。" +
                            "绑定后每次 MCP 请求都会带上这个头，token 过期也能继续用。",
                        "Enter the 6-digit account code or an sk- API key. It is sent with every MCP request."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.trim() },
                    singleLine = true,
                    label = { Text(localizedText("头名称", "Header name")) },
                    placeholder = { Text("X-MCP-Token") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    label = { Text(localizedText("头值（授权码 / sk- Key）", "Header value")) },
                    visualTransformation = if (reveal) VisualTransformation.None
                    else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { reveal = !reveal }) {
                            Text(if (reveal) localizedText("隐藏", "Hide") else localizedText("显示", "Show"))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(name, value) }) {
                Text(localizedText("保存", "Save"))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onSave("", "") }) {
                    Text(localizedText("解除绑定", "Clear"))
                }
                TextButton(onClick = onDismiss) { Text(localizedText("取消", "Cancel")) }
            }
        }
    )
}

/**
 * 工具调用对话框：按 paramHint 自动生成输入框。
 * paramHint 格式：`k1: 说明1 ; k2: 说明2`（由 RemoteMcpClient.listTools 拼出）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun McpCallDialog(
    tool: RemoteMcpClient.McpTool,
    onDismiss: () -> Unit,
    onRun: (Map<String, String>) -> Unit
) {
    val params = remember(tool.name) {
        if (tool.paramHint.isBlank()) emptyList()
        else tool.paramHint.split(";").mapNotNull { seg ->
            val k = seg.substringBefore(":").trim()
            val d = seg.substringAfter(":", "").trim()
            if (k.isBlank()) null else k to d
        }
    }
    val values = remember(tool.name) {
        mutableStateMapOf<String, String>().apply { params.forEach { put(it.first, "") } }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tool.name, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(tool.description, style = MaterialTheme.typography.bodySmall)
                if (params.isEmpty()) {
                    Text(
                        localizedText("该工具无需参数，直接执行。", "No parameters needed."),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    params.forEach { (k, d) ->
                        OutlinedTextField(
                            value = values[k].orEmpty(),
                            onValueChange = { values[k] = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text(k) },
                            supportingText = if (d.isNotBlank()) {
                                { Text(d, style = MaterialTheme.typography.labelSmall) }
                            } else null
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRun(values.filterValues { it.isNotBlank() }) }) {
                Text(localizedText("执行", "Run"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(localizedText("取消", "Cancel"))
            }
        }
    )
}
