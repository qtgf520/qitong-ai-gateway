package com.qtwl.gateway.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qtwl.gateway.sync.DeleteRequest
import com.qtwl.gateway.sync.SyncChannel
import com.qtwl.gateway.sync.SyncEngine
import com.qtwl.gateway.sync.SyncProtocol
import com.qtwl.gateway.sync.SyncScheduler
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ArrowDropDown
import com.qtwl.gateway.ui.viewmodel.GatewayViewModel
import com.qtwl.gateway.utils.localizedText
import kotlinx.coroutines.launch

/**
 * 多设备远程同步页
 *
 * 功能：
 *   · 添加/编辑/删除远程通道（FTP / SFTP / WebDAV）
 *   · 手动「立即同步」，并显示每台通道的最近结果
 *   · 展示其它设备发来的删除申请 → 同意 / 拒绝
 *   · 展示本机身份（设备名/ID），可改名
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncScreen(
    viewModel: GatewayViewModel = viewModel(factory = GatewayViewModel.Factory()),
    onBack: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val engine = remember { SyncEngine() }

    var channels by remember { mutableStateOf(engine.loadChannels()) }
    var identity by remember { mutableStateOf(engine.getIdentity()) }
    var editing by remember { mutableStateOf<SyncChannel?>(null) }
    var showAdd by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var pendingDeletes by remember { mutableStateOf<List<DeleteRequest>>(emptyList()) }
    var renameOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf(identity.deviceName) }

    fun reload() {
        channels = engine.loadChannels()
        identity = engine.getIdentity()
    }

    // 首次进入就拉一次待审批（用第一条启用的通道）
    LaunchedEffect(Unit) {
        val ch = channels.firstOrNull { it.enabled }
        if (ch != null) {
            pendingDeletes = engine.loadPendingForMe(ch)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(localizedText("🔄 多设备同步", "🔄 Multi-device sync")) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !busy,
                        onClick = {
                            scope.launch {
                                busy = true
                                statusText = localizedText("同步中…", "Syncing…")
                                // ★ v3.18.54 与后台自动同步互斥：两边同时写同一份 state/<id>.json
                                //   会写出半截 JSON，读侧解码失败又被吞掉 → “同步了但没变”。
                                if (SyncScheduler.isSyncing) {
                                    statusText = localizedText(
                                        "⏳ 后台自动同步进行中，请稍后再试",
                                        "⏳ Auto sync running, try again shortly"
                                    )
                                    busy = false
                                    return@launch
                                }
                                // ★ v3.18.41 兜底：真报错也要显示出来，不许闪退
                                try {
                                    var okCount = 0
                                    var failMsg = ""
                                    var deviceTotal = 0
                                    for (ch in channels.filter { it.enabled }) {
                                        val r = engine.syncNow(ch)
                                        if (r.ok) {
                                            okCount++
                                            deviceTotal = maxOf(deviceTotal, r.devicesOnline)
                                        } else {
                                            failMsg = r.message
                                        }
                                    }
                                    reload()
                                    statusText = if (okCount > 0)
                                        localizedText("✅ $okCount 条通道同步完成，在线设备 $deviceTotal 台", "✅ $okCount channel(s) synced, $deviceTotal device(s) online")
                                    else
                                        localizedText("❌ 同步失败：$failMsg", "❌ Sync failed: $failMsg")
                                    // 同步后刷新待审批
                                    val ch = channels.firstOrNull { it.enabled }
                                    if (ch != null) pendingDeletes = engine.loadPendingForMe(ch)
                                } catch (e: Throwable) {
                                    statusText = "❌ " + (e.message ?: e.javaClass.simpleName)
                                } finally {
                                    busy = false
                                }
                            }
                        }
                    ) {
                        if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Refresh, contentDescription = localizedText("立即同步", "Sync now"))
                    }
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
            // ---------- 本机身份 ----------
            item {
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            localizedText("📱 本机设备", "📱 This device"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = identity.deviceName,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = localizedText("设备ID：", "Device ID: ") + identity.deviceId,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        // ★ v3.18.53 显示硬件指纹，用户可直接对比两台设备是否不同（判断身份是否串货）
                        Text(
                            text = localizedText("设备指纹：", "Fingerprint: ") + identity.fingerprint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = localizedText(
                                "其它设备通过同一个远程目录与本机同步。删除操作必须其它设备同意，否则远程数据不会被删。",
                                "Other devices sync with this one through the same remote folder. Deletions require approval from other devices; otherwise remote data is never removed."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = { renameOpen = true }) {
                            Text(localizedText("✏️ 修改设备名", "✏️ Rename device"))
                        }
                    }
                }
            }

            // ---------- ★ v3.18.40 自动同步（实时后台同步）----------
            item {
                var autoOn by remember { mutableStateOf(SyncScheduler.isEnabled()) }
                var wifiOnly by remember { mutableStateOf(SyncScheduler.isWifiOnly()) }
                var interval by remember { mutableStateOf(SyncScheduler.getIntervalMinutes()) }
                var showIntervalMenu by remember { mutableStateOf(false) }
                val lastAt = SyncScheduler.getLastAt()
                val lastRes = SyncScheduler.getLastResult()
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    localizedText("⚡ 自动实时同步", "⚡ Auto sync"),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    localizedText(
                                        "开启后后台按间隔自动同步，无需手动点",
                                        "Runs automatically in background"
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Switch(checked = autoOn, onCheckedChange = {
                                autoOn = it
                                SyncScheduler.setEnabled(it)
                                statusText = if (it)
                                    localizedText("✅ 自动同步已开启", "✅ Auto sync enabled")
                                else localizedText("已关闭自动同步", "Auto sync disabled")
                            })
                        }
                        if (autoOn) {
                            // 间隔选择（下拉，与需求①一致：点击选时间，不拖动）
                            Box {
                                Surface(
                                    onClick = { showIntervalMenu = true },
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            localizedText("同步间隔：", "Interval: "),
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        Text(
                                            if (interval < 60) "$interval 分钟" else "${interval / 60} 小时",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Icon(Icons.Default.ArrowDropDown, contentDescription = null)
                                    }
                                }
                                DropdownMenu(
                                    expanded = showIntervalMenu,
                                    onDismissRequest = { showIntervalMenu = false }
                                ) {
                                    listOf(5, 10, 15, 30, 60, 120).forEach { m ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(if (m < 60) "$m 分钟" else "${m / 60} 小时")
                                            },
                                            leadingIcon = {
                                                if (m == interval) Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary
                                                )
                                            },
                                            onClick = {
                                                interval = m
                                                SyncScheduler.setIntervalMinutes(m)
                                                showIntervalMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        localizedText("仅 Wi-Fi 下同步", "Wi-Fi only"),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                    Text(
                                        localizedText("避免消耗移动数据", "Save mobile data"),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(checked = wifiOnly, onCheckedChange = {
                                    wifiOnly = it
                                    SyncScheduler.setWifiOnly(it)
                                })
                            }
                            if (lastAt > 0) {
                                Text(
                                    localizedText("上次自动同步：", "Last auto sync: ") +
                                        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                                            .format(java.util.Date(lastAt)) +
                                        if (lastRes.isNotBlank()) " · $lastRes" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
            // ---------- 状态 / 待审批 ----------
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

            if (pendingDeletes.isNotEmpty()) {
                item {
                    Text(
                        localizedText("⚠️ 待你确认的删除申请", "⚠️ Deletions awaiting your approval"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                items(pendingDeletes, key = { it.id }) { req ->
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "${req.targetLabel.ifBlank { req.targetKey }}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                localizedText("申请设备：", "Requested by: ") + req.requestedByDeviceName,
                                style = MaterialTheme.typography.bodySmall
                            )
                            if (req.reason.isNotBlank()) {
                                Text(
                                    localizedText("原因：", "Reason: ") + req.reason,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        scope.launch {
                                            val ch = channels.firstOrNull { it.enabled } ?: return@launch
                                            val r = engine.resolveDelete(ch, req.id, true)
                                            statusText = r.getOrNull() ?: (r.exceptionOrNull()?.message ?: "")
                                            pendingDeletes = engine.loadPendingForMe(ch)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                                ) { Text(localizedText("同意删除", "Approve")) }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            val ch = channels.firstOrNull { it.enabled } ?: return@launch
                                            val r = engine.resolveDelete(ch, req.id, false)
                                            statusText = r.getOrNull() ?: (r.exceptionOrNull()?.message ?: "")
                                            pendingDeletes = engine.loadPendingForMe(ch)
                                        }
                                    }
                                ) { Text(localizedText("拒绝（保留数据）", "Reject (keep data)")) }
                            }
                        }
                    }
                }
            }

            // ---------- ★ v3.18.41 独立「上传」「拉取」按钮（用户明确要求：上传下载都要有点击按钮）----------
            if (channels.any { it.enabled }) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                localizedText("📤 手动上传 / 📥 手动拉取", "📤 Upload / 📥 Pull"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                localizedText(
                                    "上传 = 把本机数据写到远端目录；拉取 = 把远端其它设备的数据读进本机。两者独立，可单独点。",
                                    "Upload = push this device's data to remote. Pull = read other devices' data into this device."
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            if (SyncScheduler.isSyncing) {
                                                statusText = localizedText(
                                                    "⏳ 后台自动同步进行中，请稍后再试",
                                                    "⏳ Auto sync running, try again shortly"
                                                )
                                                busy = false
                                                return@launch
                                            }
                                            statusText = localizedText("⏳ 正在上传…", "⏳ Uploading…")
                                            try {
                                                val n = channels.filter { it.enabled }
                                                val msgs = mutableListOf<String>()
                                                var okAll = true
                                                for (ch in n) {
                                                    val r = engine.pushOnly(ch)
                                                    if (!r.ok) okAll = false
                                                    msgs.add("${ch.name.ifBlank { ch.protocol }}: ${r.message}")
                                                }
                                                statusText = (if (okAll) "✅ " else "❌ ") + msgs.joinToString("；")
                                                reload()
                                            } catch (e: Throwable) {
                                                statusText = "❌ " + (e.message ?: e.javaClass.simpleName)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                ) {
                                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(localizedText("上传", "Upload"))
                                }
                                Button(
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            if (SyncScheduler.isSyncing) {
                                                statusText = localizedText(
                                                    "⏳ 后台自动同步进行中，请稍后再试",
                                                    "⏳ Auto sync running, try again shortly"
                                                )
                                                busy = false
                                                return@launch
                                            }
                                            statusText = localizedText("⏳ 正在拉取…", "⏳ Pulling…")
                                            try {
                                                val n = channels.filter { it.enabled }
                                                val msgs = mutableListOf<String>()
                                                var okAll = true
                                                var importedTotal = 0
                                                for (ch in n) {
                                                    val r = engine.pullOnly(ch)
                                                    if (!r.ok) okAll = false
                                                    importedTotal += r.count
                                                    msgs.add("${ch.name.ifBlank { ch.protocol }}: ${r.message}")
                                                }
                                                statusText = (if (okAll) "✅ " else "❌ ") + msgs.joinToString("；")
                                                // 拉取后刷新待审批与站点
                                                val ch = channels.firstOrNull { it.enabled }
                                                if (ch != null) pendingDeletes = engine.loadPendingForMe(ch)
                                                reload()
                                            } catch (e: Throwable) {
                                                statusText = "❌ " + (e.message ?: e.javaClass.simpleName)
                                            } finally {
                                                busy = false
                                            }
                                        }
                                    }
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(localizedText("拉取", "Pull"))
                                }
                            }
                        }
                    }
                }
            }

            // ---------- 通道列表 ----------
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        localizedText("🌐 远程同步通道", "🌐 Remote sync channels"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    FilledTonalButton(onClick = { showAdd = true }) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(localizedText("添加", "Add"))
                    }
                }
            }

            if (channels.isEmpty()) {
                item {
                    Text(
                        localizedText(
                            "还没有通道。点击「添加」绑定 FTP / SFTP / WebDAV 远程目录，两台手机填同一个目录就能互通。",
                            "No channel yet. Tap Add to bind an FTP / SFTP / WebDAV folder; two phones sharing the same folder will sync."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            items(channels, key = { it.id }) { ch ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                ch.name.ifBlank { SyncProtocol.fromName(ch.protocol).label },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            if (ch.enabled) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Text(
                                        localizedText("已启用", "Enabled"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            ch.summary(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (ch.lastResult.isNotBlank()) {
                            Text(
                                localizedText("上次：", "Last: ") + ch.lastResult,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (ch.lastResult.startsWith("失败")) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { editing = ch }) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(localizedText("编辑", "Edit"))
                            }
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        statusText = localizedText("测试中…", "Testing…")
                                        val err = engine.testChannel(ch)
                                        statusText = if (err == null) localizedText("✅ ${ch.name} 连通正常", "✅ ${ch.name} reachable")
                                        else localizedText("❌ ${ch.name}：$err", "❌ ${ch.name}: $err")
                                    }
                                }
                            ) { Text(localizedText("测试", "Test")) }
                            TextButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        val r = engine.syncNow(ch)
                                        statusText = if (r.ok) localizedText("✅ 同步完成：${r.message}", "✅ Synced: ${r.message}")
                                        else localizedText("❌ 同步失败：${r.message}", "❌ Failed: ${r.message}")
                                        reload()
                                        busy = false
                                    }
                                }
                            ) { Text(localizedText("同步", "Sync")) }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = {
                                engine.deleteChannel(ch.id)
                                reload()
                            }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = localizedText("删除通道", "Delete channel"),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------- 添加 / 编辑通道对话框 ----------
    if (showAdd || editing != null) {
        SyncChannelDialog(
            initial = editing,
            onDismiss = { showAdd = false; editing = null },
            onSave = { ch ->
                engine.upsertChannel(ch)
                reload()
                showAdd = false; editing = null
            },
            onTest = { ch ->
                scope.launch { engine.testChannel(ch) }
            }
        )
    }

    // ---------- 改名对话框 ----------
    if (renameOpen) {
        AlertDialog(
            onDismissRequest = { renameOpen = false },
            title = { Text(localizedText("修改设备名", "Rename device")) },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    singleLine = true,
                    label = { Text(localizedText("设备名", "Device name")) }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    engine.updateDeviceName(newName)
                    identity = engine.getIdentity()
                    renameOpen = false
                }) { Text(localizedText("保存", "Save")) }
            },
            dismissButton = {
                TextButton(onClick = { renameOpen = false }) { Text(localizedText("取消", "Cancel")) }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SyncChannelDialog(
    initial: SyncChannel?,
    onDismiss: () -> Unit,
    onSave: (SyncChannel) -> Unit,
    onTest: (SyncChannel) -> Unit
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var protocol by remember { mutableStateOf(initial?.protocol ?: SyncProtocol.WEBDAV.name) }
    var host by remember { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember { mutableStateOf(if ((initial?.port ?: 0) > 0) initial!!.port.toString() else "") }
    var username by remember { mutableStateOf(initial?.username.orEmpty()) }
    var password by remember { mutableStateOf(initial?.password.orEmpty()) }
    var basePath by remember { mutableStateOf(initial?.basePath.orEmpty()) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var testMsg by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    val engine = remember { SyncEngine() }

    fun build(): SyncChannel = (initial ?: SyncChannel()).copy(
        name = name.trim(),
        protocol = protocol,
        host = host.trim(),
        port = port.toIntOrNull() ?: 0,
        username = username.trim(),
        password = password,
        basePath = basePath.trim(),
        enabled = enabled
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) localizedText("添加同步通道", "Add sync channel") else localizedText("编辑同步通道", "Edit sync channel")) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, singleLine = true,
                    label = { Text(localizedText("名称（如：家里NAS）", "Name (e.g. Home NAS)")) },
                    modifier = Modifier.fillMaxWidth()
                )

                // 协议选择
                Text(localizedText("协议", "Protocol"), style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(SyncProtocol.FTP, SyncProtocol.SFTP, SyncProtocol.WEBDAV).forEach { p ->
                        FilterChip(
                            selected = protocol == p.name,
                            onClick = { protocol = p.name },
                            label = { Text(p.label) }
                        )
                    }
                }

                OutlinedTextField(
                    value = host, onValueChange = { host = it }, singleLine = true,
                    label = { Text(localizedText("主机 / 域名", "Host / domain")) },
                    placeholder = { Text("192.168.1.10 或 https://dav.example.com") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = port, onValueChange = { port = it.filter { c -> c.isDigit() } }, singleLine = true,
                    label = { Text(localizedText("端口（留空用默认）", "Port (blank = default)")) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username, onValueChange = { username = it }, singleLine = true,
                    label = { Text(localizedText("用户名", "Username")) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    label = { Text(localizedText("密码", "Password")) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = basePath, onValueChange = { basePath = it }, singleLine = true,
                    label = { Text(localizedText("远程目录（两台手机填同一个）", "Remote folder (same on both phones)")) },
                    placeholder = { Text("/qitong-sync") },
                    modifier = Modifier.fillMaxWidth()
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                    Spacer(Modifier.width(8.dp))
                    Text(localizedText("启用这条通道", "Enable this channel"))
                }

                if (testMsg.isNotBlank()) {
                    Text(
                        testMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (testMsg.startsWith("❌")) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }

                OutlinedButton(
                    enabled = !testing,
                    onClick = {
                        scope.launch {
                            testing = true
                            testMsg = localizedText("测试中…", "Testing…")
                            val err = engine.testChannel(build())
                            testMsg = if (err == null) localizedText("✅ 连通正常", "✅ Reachable")
                            else localizedText("❌ $err", "❌ $err")
                            testing = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (testing) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    else Text(localizedText("测试连通性", "Test connection"))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(build()) }) { Text(localizedText("保存", "Save")) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(localizedText("取消", "Cancel")) }
        }
    )
}