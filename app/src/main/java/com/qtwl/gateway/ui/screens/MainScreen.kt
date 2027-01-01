package com.qtwl.gateway.ui.screens

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.FastOutSlowInEasing
import kotlin.math.abs
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.input.pointer.pointerInput
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.ui.draw.scale
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.qtwl.gateway.data.model.AiModel
import com.qtwl.gateway.data.model.ModelRouteKey
import com.qtwl.gateway.data.model.routeKey
import com.qtwl.gateway.data.model.Provider
import com.qtwl.gateway.ui.theme.Error
import com.qtwl.gateway.ui.theme.Offline
import com.qtwl.gateway.ui.theme.Online
import com.qtwl.gateway.ui.theme.Warning
import com.qtwl.gateway.ui.viewmodel.GatewayViewModel
import com.qtwl.gateway.ui.viewmodel.pipelineStatus
import com.qtwl.gateway.ui.viewmodel.pipelineRunning
import com.qtwl.gateway.ui.viewmodel.pipelineProgress
import com.qtwl.gateway.ui.viewmodel.pipelineCountdown
import com.qtwl.gateway.service.LiveSession
import com.qtwl.gateway.service.GatewayForegroundService
import com.qtwl.gateway.gateway.GatewayScheduler
import com.qtwl.gateway.ui.components.AppIcons
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.qtwl.gateway.ui.components.GlassNavItem
import com.qtwl.gateway.ui.components.LiquidGlassBottomNav
import com.qtwl.gateway.utils.TranslationManager
import com.qtwl.gateway.utils.tr
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import com.qtwl.gateway.utils.localizedText
import com.qtwl.gateway.utils.localizeRuntimeText
import com.qtwl.gateway.utils.localizeGeneratedName
import com.qtwl.gateway.service.ThinkingConfigManager
import com.qtwl.gateway.service.GroupChatManager
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Person
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import com.qtwl.gateway.utils.PipelineStatusMark
import com.qtwl.gateway.utils.MessageMark

/**
 * 主屏幕 —— 带底部导航的容器
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    viewModel: GatewayViewModel = viewModel(factory = GatewayViewModel.Factory())
) {
    val context = LocalContext.current
    // Observe locale changes at the navigation root so every tab recomposes.
    val languageTick = TranslationManager.currentLanguageFlow.collectAsState().value
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    // ★ v3.18.46 消费长按图标快捷方式的一次性跳转意图
    LaunchedEffect(Unit) {
        val want = com.qtwl.gateway.GatewayApplication.pendingGoto
        if (want.isNotBlank()) {
            com.qtwl.gateway.GatewayApplication.pendingGoto = ""
            when (want) {
                "sync" -> selectedTab = 10          // 多设备同步
                "stop" -> runCatching {
                    // 直接停网关前台服务
                    context.startService(
                        android.content.Intent(context, com.qtwl.gateway.service.GatewayForegroundService::class.java)
                            .putExtra("stop_service", true)
                    )
                }
            }
        }
    }
    // ★★ 系统返回键适配：二级页（5-9）按返回回到设置页(4)，主 tab 交给系统退出 ★★
    androidx.activity.compose.BackHandler(enabled = selectedTab >= 5) {
        selectedTab = 4
    }
    val snackbarMessage by viewModel.snackbarMessage.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    // 处理 Snackbar 显示 → 改用 Toast（始终在最前面）
    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let {
            val ctx = context
            val toast = android.widget.Toast.makeText(ctx, localizeRuntimeText(MessageMark.strip(it)), android.widget.Toast.LENGTH_SHORT)
            // ★ 避免被底部玻璃导航盖住：偏上显示（屏幕高度 60% 处）
            toast.setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, 0, 400)
            toast.show()
            viewModel.clearSnackbar()
        }
    }

    // 右上角菜单展开状态
    var menuExpanded by remember { mutableStateOf(false) }
    // Liquid Glass：把整页内容录制成层，供底部导航栏采样模糊
    val glassBackdrop = rememberLayerBackdrop()

    // 界面手感开关：从设置页改完，切页回来立刻生效
    com.qtwl.gateway.utils.UiSettings.attach(context)
    val navStretch = remember(selectedTab) { com.qtwl.gateway.utils.UiSettings.navStretch }

    // 导航栏只看「所属主标签」：二级页归属到它的入口标签
    val navSelected = when (selectedTab) {
        5, 6, 7, 8, 10, 11 -> 4
        9 -> 2
        else -> selectedTab.coerceIn(0, 4)
    }

    Scaffold(
        // 关键：不让 Scaffold 自己消费 windowInsets，
        // 避免与 bottomBar 内的 imePadding/navigationBarsPadding 叠加
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        // ★★★ 顶部网关栏（TopAppBar）已删除 ★★★
        //   原因：
        //     1. 它是整条 56dp 的纯色块，占了大量垂直空间，
        //        而里面只有「应用名 + 一个三点菜单」。
        //     2. 三点菜单里只有「设置」一项，而底部导航第 5 格就是设置，
        //        功能完全重复。
        //   现在标题和版本号移到了「设置」页顶部，三个点里的入口也一并搬过去。
        //   省下来的 56dp 全部让给内容区。
        topBar = {},
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .padding(paddingValues)
                // ★ 补状态栏高度：topBar 删掉后 paddingValues.top 变成 0，
                //   不加这一句内容会钻到状态栏/挖孔屏底下。
                .statusBarsPadding()
        ) {
            // ★★★ 闪退根因修复 ★★★
            //   底栏要采样「页面内容」做折射，所以这一层必须是【只含页面】的。
            //   之前 layerBackdrop 挂在外层 Box 上，而底栏也在那个 Box 里，
            //   于是底栏把自己也录进了采样源 → 绘制时递归采样自己 → StackOverflow 闪退。
            //   现在拆成：内层只包 AnimatedContent，底栏放在外层、在内层之外。
            // ★★★「给导航栏留空位」★★★
            //
            //   之前页面内容一直铺到屏幕最底，导航栏是浮在上面的，
            //   于是滚到最底部时最后一项（首页那张黄色卡片）被压在胶囊底下看不见。
            //
            //   苹果的做法是：内容视口在导航栏之上就结束，导航栏下面是一条固定的空白带。
            //   所以这里给内容加一个底部内缩 = 胶囊总高（56dp 栏 + 上下留白），
            //   列表滚到底时最后一项正好停在胶囊上方。
            //
            //   注意：layerBackdrop 仍挂在【整个】区域上，所以页面滑动时导航栏
            //   依然能采样到被它覆盖的内容（模糊/折射不会因此消失）。
            Box(modifier = Modifier.fillMaxSize().layerBackdrop(glassBackdrop)) {
            // 页面转场：按 index 差值判断方向，横向整页推移（iOS 式滑过效果）
            AnimatedContent(
                targetState = selectedTab,
                transitionSpec = {
                    val forward = targetState > initialState
                    val dir = if (forward) 1 else -1
                    // 距离越远，滑得越快（跨多页时不会拖沓）
                    val distance = abs(targetState - initialState).coerceAtLeast(1)
                    val duration = (320 - (distance - 1) * 40).coerceAtLeast(180)
                    (slideInHorizontally(
                        animationSpec = tween(duration, easing = FastOutSlowInEasing)
                    ) { full -> dir * full } + fadeIn(tween(duration)))
                        .togetherWith(
                            slideOutHorizontally(
                                animationSpec = tween(duration, easing = FastOutSlowInEasing)
                            ) { full -> -dir * full } + fadeOut(tween(duration))
                        )
                        // 页面尺寸相同，禁用尺寸动画避免裁剪抖动
                        .using(SizeTransform(clip = false))
                },
                // ★ 回退：不再给内容区做底部内缩。
                //   内缩会在导航栏下方露出一条 Scaffold 白底 —— 用户看到的「白边挡住主视角」
                //   就是它，而且白底上没有内容可采样，胶囊也就模糊不出来。
                //   现在页面重新铺满全屏，模糊有真实内容可采；
                modifier = Modifier.fillMaxSize(),
                label = "page_transition"
            ) { tab ->
                when (tab) {
                    0 -> HomeScreen(viewModel)
                    1 -> ProvidersScreen(viewModel)
                    2 -> ModelsScreen(viewModel)
                    3 -> ChatScreen(viewModel)
                    // 导航栏第 5 项 = 设置页（统计/管理/实例/关于已收进它的「功能」分组）
                    4 -> SettingsScreen(viewModel, onNavigate = { selectedTab = it })
                    // 以下为设置页内跳转的二级页面，不占导航栏位置
                    5 -> DataManagementScreen(viewModel)
                    6 -> AboutScreen(viewModel)
                    7 -> InstancesScreen(viewModel)
                    8 -> StatsScreen(viewModel)
                    9 -> LocalModelScreen(viewModel, onBack = { selectedTab = 4 })
                    // 10 = 多设备同步，11 = 远程站点
                    10 -> SyncScreen(viewModel, onBack = { selectedTab = 4 })
                    11 -> RemoteSitesScreen(viewModel, onBack = { selectedTab = 4 })
                    else -> HomeScreen(viewModel)
                }
            }

            }

            // ★ 悬浮玻璃底栏：压在内容之上，内容从玻璃下面穿过去。
            //   胶囊四周看到的是页面本身，而不是 Scaffold 的纯色底
            //   —— 这就是之前那圈「白框」的来源。
            Box(modifier = Modifier.align(Alignment.BottomCenter)) {
                LiquidGlassBottomNav(
                    selectedTab = navSelected,
                    onTabSelected = { selectedTab = it },
                    items = listOf(
                        GlassNavItem(Icons.Outlined.Home, tr("nav_home")),
                        GlassNavItem(Icons.Outlined.Cloud, tr("nav_providers")),
                        GlassNavItem(Icons.Outlined.Memory, tr("nav_models")),
                        GlassNavItem(Icons.Outlined.ChatBubbleOutline, tr("nav_chat")),
                        GlassNavItem(Icons.Outlined.Settings, tr("nav_settings"))
                    ),
                    // ★ 背景采样已重新打开。
                    //   闪退的根因是「底栏自己在被采样的那一层里」，
                    //   结构已经拆开（见上面 layerBackdrop 那个内层 Box），
                    //   底栏是它的兄弟节点，采样安全，模糊/折射是真实的。
                    backdrop = glassBackdrop,
                    stretch = navStretch
                )
            }
        }
    }
}

// ============================================================
// 首页 —— 网关状态与启停控制
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(viewModel: GatewayViewModel) {
    val serviceRunning by viewModel.serviceRunning.collectAsState()
    val providers by viewModel.providers.collectAsState()
    val providerMap = remember(providers) { providers.associateBy { it.id } }

    // 群聊模式状态变量（需在函数级别，供对话框使用）
    val groupChatEnabled = remember { mutableStateOf(GroupChatManager.isEnabled()) }
    val groupChatSummarizer = remember { mutableStateOf(GroupChatManager.getSummarizerModel()) }
    val groupChatMaxRounds = remember { mutableStateOf(GroupChatManager.getMaxRounds().toString()) }
    var showGroupChatModelPicker by remember { mutableStateOf(false) }
    var showGroupChatSummarizerPicker by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            // navBottomPad：滚动内容底部留白，最后一项可停在胶囊上方
            .padding(bottom = 96.dp)
            .padding(16.dp),
        verticalArrangement = Arrangement.Top,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(16.dp))

        // 状态卡片
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (serviceRunning) tr("gateway_running") else tr("gateway_stopped"),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (serviceRunning) Online else Error
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(12.dp))

                // 网关端口设置
                val gatewayPort by viewModel.gatewayPort.collectAsState()
                var portInput by remember { mutableStateOf(gatewayPort.toString()) }
                
                LaunchedEffect(gatewayPort) {
                    portInput = gatewayPort.toString()
                }
                
                Text(
                    text = tr("port_label"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = portInput,
                        onValueChange = { 
                            portInput = it
                            if (it.toIntOrNull() in 1..65535) {
                                viewModel.setGatewayPort(it.toInt())
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                        singleLine = true
                    )
                    Text(
                        text = "${tr("default")} 8889",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                
                InfoRow(tr("port_value"), gatewayPort.toString())
                InfoRow(tr("service_status"),
                    if (serviceRunning) tr("running") else tr("stopped"),
                    if (serviceRunning) Online else Error
                )
// ★★ 实时活跃模型显示（优化：减少while循环频率）★★
                 var activeModel by remember { mutableStateOf("") }
                 LaunchedEffect(serviceRunning) {
                     while (serviceRunning) {
                         activeModel = GatewayForegroundService.activeNodeName
                         delay(2000)  // 保持2秒轮询，避免高频重组
                     }
                 }
                if (activeModel.isNotBlank()) {
                    InfoRow(
                        tr("active_model"),
                        activeModel,
                        MaterialTheme.colorScheme.primary
                    )
                }
                // 本地地址（可复制）
                val context = LocalContext.current
                val localAddr = "http://localhost:$gatewayPort"
                val localLanIp = remember { getLocalIpAddress() }
                val lanAddr = "http://$localLanIp:$gatewayPort"
                
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            copyToClipboard(context, localizedText("本地地址", "Local address"), localAddr)
                        }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("local_addr"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(4.dp))
                        Text("📋", style = MaterialTheme.typography.labelSmall)
                    }
                    Text(localAddr, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            copyToClipboard(context, localizedText("局域网地址", "LAN address"), lanAddr)
                        }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("lan_addr"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(4.dp))
                        Text("📋", style = MaterialTheme.typography.labelSmall)
                    }
                    Text(lanAddr, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 启停控制按钮
        Button(
            onClick = { viewModel.toggleGateway() },
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (serviceRunning) Error else Online
            )
        ) {
            Icon(
                imageVector = if (serviceRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = if (serviceRunning) tr("stop_gateway") else tr("start_gateway"),
                style = MaterialTheme.typography.titleMedium
            )
        }

        Spacer(modifier = Modifier.height(12.dp))

        // ★★ 自动故障转移开关 + 流水线测速看板 ★★
        val autoFailover by viewModel.autoFailover.collectAsState()
        val autoContinueOnLength = remember { mutableStateOf(GatewayForegroundService.getAutoContinueOnLength()) }
        val pStatus by pipelineStatus.collectAsState()
        val pRunning by pipelineRunning.collectAsState()
        val pProgress by pipelineProgress.collectAsState()
        val pCountdown by pipelineCountdown.collectAsState()
        val pRoundDone by com.qtwl.gateway.ui.viewmodel.pipelineRoundDone.collectAsState()
        val pRoundTotal by com.qtwl.gateway.ui.viewmodel.pipelineRoundTotal.collectAsState()
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                // 开关行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tr("auto_failover"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(
                            text = if (autoFailover) tr("failover_on") else tr("failover_off"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoFailover,
                        onCheckedChange = {
                            viewModel.toggleAutoFailover()
                        }
                    )
                }

                // ★★ v3.19.0：输出截断自动续写开关 ★★
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            localizedText("输出截断自动续写", "Auto-continue on length"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = localizedText(
                                "finish_reason=length 时自动带着已生成内容再请求一次，拿到完整输出",
                                "When finish_reason=length, automatically re-request with the generated content to get the full output"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoContinueOnLength.value,
                        onCheckedChange = {
                            autoContinueOnLength.value = it
                            GatewayForegroundService.saveAutoContinueOnLength(it)
                        }
                    )
                }

                // ★★ 测速排行榜 — 分两个框：框1=已完成，框2=正在测速 ★★
                Spacer(modifier = Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(modifier = Modifier.height(8.dp))

                // 标题 + 启停按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
Text(
                         text = localizedText("测速", "Speed test"),
                         style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    com.qtwl.gateway.ui.components.IosButton(
                        text = if (pRunning) localizedText("停止", "Stop") else localizedText("启动", "Start"),
                        onClick = {
                            if (pRunning) viewModel.stopPipelineTest()
                            else viewModel.startPipelineTest()
                        },
                        filled = !pRunning
                    )
                }

                // ★★ v3.18.48：本轮进度 + 倒计时（把「引擎在跑」和「正在测某个」区分开）★★
                if (pRunning) {
                    val roundText = if (pRoundTotal > 0)
                        " ${pRoundDone}/${pRoundTotal}"
                    else ""
                    Text(
                        text = if (pCountdown > 0)
                            "⏳ ${localizedText("本轮完成，等待下一轮", "Round done, waiting")}$roundText · " +
                                "%02d:%02d".format(pCountdown / 60, pCountdown % 60)
                        else
                            "🔄 ${localizedText("测速进行中", "Speed testing")}${if (roundText.isBlank()) " ${(pProgress * 100).toInt()}%" else roundText}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                    LinearProgressIndicator(
                        progress = { if (pCountdown > 0) 1f else pProgress },
                        modifier = Modifier.fillMaxWidth().height(3.dp).padding(top = 2.dp)
                    )
                }

                // ★★ 自动测速间隔设置（下拉选择，5分钟~4小时）★★
                //   v3.18.40：滑块改成点击下拉，因为滑块在手机上很难拖准
                //   （5~240 共 47 个刻度，一根手指根本对不齐），
                //   而且拖动时 onValueChange 会连发几十次导致界面抖动。
                var intervalMinutes by remember { mutableStateOf(GatewayForegroundService.getPipelineInterval()) }
                var intervalMenuOpen by remember { mutableStateOf(false) }
                val intervalOptions = remember { listOf(5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240) }
                fun intervalLabel(m: Int): String = when {
                    m < 60 -> localizedText("${m}分钟", "${m}min")
                    m % 60 == 0 -> localizedText("${m / 60}小时", "${m / 60}h")
                    else -> localizedText("${m / 60}小时${m % 60}分", "${m / 60}h${m % 60}m")
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = localizedText("⏱ 测速间隔", "⏱ Speed interval"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(80.dp)
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        // 点击区域：整块可点，带下拉箭头
                        Surface(
                            onClick = { intervalMenuOpen = true },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = intervalLabel(intervalMinutes),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = AppIcons.get("expand_more"),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = intervalMenuOpen,
                            onDismissRequest = { intervalMenuOpen = false }
                        ) {
                            intervalOptions.forEach { m ->
                                DropdownMenuItem(
                                    text = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                text = intervalLabel(m),
                                                color = if (m == intervalMinutes) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurface,
                                                fontWeight = if (m == intervalMinutes) FontWeight.Bold else FontWeight.Normal
                                            )
                                            if (m == intervalMinutes) {
                                                Spacer(Modifier.width(6.dp))
                                                Icon(
                                                    imageVector = AppIcons.get("check"),
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                    },
                                    onClick = {
                                        intervalMenuOpen = false
                                        if (m != intervalMinutes) {
                                            intervalMinutes = m
                                            GatewayForegroundService.savePipelineInterval(m)
                                            // 测速正在运行时自动重启使新间隔生效
                                            if (pRunning) {
                                                viewModel.stopPipelineTest()
                                                viewModel.startPipelineTest()
                                            }
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // ★★ 测速倒计时显示（仅在跑测阶段之外显示；跑测阶段已在上面统一显示）★★
                if (pCountdown > 0 && !pRunning) {
                    val mins = pCountdown / 60
                    val secs = pCountdown % 60
                    Text(
                        text = "⏱ ${localizedText("下一轮测速", "Next speed test in")}: ${"%02d:%02d".format(mins, secs)}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }

                // ★★ 指示灯 + 框1 + 框2 ★★
                // ★★ 排行榜显示优化：显示所有已启用模型（无需测速）；已测速的排前（按速度），未测速(⏳等待中)排后 ★★
                // 测速归测速、显示归显示、删除归删除 —— 只要模型存在于数据库即上排行，测速只影响排序不决定是否显示
                val doneItems = pStatus.sortedWith(
                    compareBy<com.qtwl.gateway.ui.viewmodel.PipelineTestItem> {
                        !PipelineStatusMark.isDone(it.status)
                    }.thenBy { it.latencyMs }
                )
                val forcedModelKey by viewModel.forcedModelKey.collectAsState()
                val hasReadyModel = doneItems.any { PipelineStatusMark.isOk(it.status) }
                val allFailed = doneItems.isNotEmpty() && doneItems.all { PipelineStatusMark.isFail(it.status) }

                // ★★ 指示灯：排行上方，亮红/绿灯 ★★
                Spacer(modifier = Modifier.height(4.dp))
                val indicatorColor = when {
                    pRunning -> MaterialTheme.colorScheme.primary
                    hasReadyModel -> Online
                    else -> Error
                }
                val indicatorText = when {
                    pStatus.isEmpty() && !pRunning -> localizedText("请先启动测速获取可用模型排行", "Start speed test first to get the available model ranking")
                    pRunning -> localizedText("测速中，完成一个即可使用", "Speed testing; you can use a model as soon as one completes")
                    hasReadyModel -> localizedText("全部测速完成，qtai-sj 已就绪", "All speed tests complete. qtai-sj is ready")
                    allFailed -> localizedText("全部模型异常，暂时无法使用", "All models are abnormal and temporarily unavailable")
                    else -> localizedText("部分模型异常，qtai-sj 可能受影响", "Some models are abnormal; qtai-sj may be affected")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Canvas(modifier = Modifier.size(14.dp)) {
                        drawCircle(color = indicatorColor)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = indicatorText,
style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = indicatorColor
                    )
                }
                // ★ v3.18.51：全盘失败时给可操作的诊断，而不是让用户干瞪眼
                //   用户原话：「测速 为啥全提示 错误 失败 修」——
                //   以前只显示一个大红点，用户不知道是网络、代理还是 Base URL 的问题。
                //   这里按失败原因归类并给出对应处置建议，等于把排障思路内置进界面。
                if (allFailed || (pStatus.isNotEmpty() && !pRunning && !hasReadyModel)) {
                    val reasons = doneItems.mapNotNull { it.errorMessage.takeIf { m -> m.isNotBlank() } }
                    val hint = when {
                        reasons.isEmpty() -> "点「启动」重新测速，若仍全失败请检查服务商 Base URL 与 API Key"
                        reasons.any { "超时" in it } ->
                            "多为网络不通：检查该模型的「走代理」开关，或代理端口/IP 白名单"
                        reasons.any { "域名解析" in it } ->
                            "Base URL 域名写错或 DNS 被拦：核对服务商地址是否含 /v1"
                        reasons.any { "TLS" in it || "证书" in it } ->
                            "证书校验失败：代理做了中间人，或域名与证书不匹配"
                        reasons.any { "连接被拒绝" in it } ->
                            "端口不通：代理未启动 / 端口填错 / 防火墙拦截"
                        reasons.any { "HTTP 401" in it || "HTTP 403" in it } ->
                            "鉴权失败：API Key 无效或无该模型权限"
                        reasons.any { "HTTP 404" in it } ->
                            "模型或路径不存在：核对 modelId 与 chatPath（多数是 /v1 重复或缺失）"
                        reasons.any { "HTTP 429" in it } ->
                            "被限流/余额不足：换 Key 或稍后重试"
                        else -> "全部失败，展开上方任一条查看具体原因"
                    }
                    Spacer(Modifier.height(4.dp))
                    Surface(
                        color = Error.copy(alpha = 0.08f),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(
                                localizedText("🧠 自动诊断", "🧠 Auto diagnosis"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Error
                            )
                            Text(
                                localizeRuntimeText(hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            // 原因去重后精简展示（最多 3 类，避免刷屏）
                            reasons.distinct().take(3).forEach { r ->
                                Text(
                                    "· $r",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Error.copy(alpha = 0.8f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                // ★★ 首页显示当前AI助手切换的模型 ★★
                val currentRankedItem = if (forcedModelKey.isNotBlank()) {
                    doneItems.find { it.selectionKey == forcedModelKey }
                } else {
                    doneItems.firstOrNull()
                }
                if (currentRankedItem != null) {
                    val currentRank = doneItems.indexOfFirst { it.selectionKey == currentRankedItem.selectionKey } + 1
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            localizedText("🤖 当前AI助手模型", "🤖 Current AI assistant model"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "#$currentRank · P${GatewayForegroundService.getProviderDisplayId(currentRankedItem.providerId)} · ${currentRankedItem.modelName}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // ★★★ v3.18.40 通道动态（对齐 Docker v1.318.9 第⑥点）★★★
                //   只读观测：在途请求数 / 峰值 / 最近 30 秒活跃模型数
                //   绝不写 active_model_key，不参与调度，纯展示。
                run {
                    val inFlight = com.qtwl.gateway.service.GatewayForegroundService.inFlight.get()
                    val peak = com.qtwl.gateway.service.GatewayForegroundService.inFlightPeak.get()
                    val activeModels = com.qtwl.gateway.service.GatewayForegroundService.activeModelsWithin(30)
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = AppIcons.get("bolt"),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            localizedText("通道动态", "Channel activity"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = localizedText(
                                "在途 $inFlight · 峰值 $peak · 活跃模型 ${activeModels.size}",
                                "In-flight $inFlight · peak $peak · active models ${activeModels.size}"
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (inFlight > 0) {
                            Canvas(modifier = Modifier.size(8.dp)) {
                                drawCircle(color = Online)
                            }
                        }
                    }
                }

                // ★★ 正在测速状态（仅测速运行时显示，精简不重复）★★
                val currentItem = pStatus.find { it.isCurrent && !PipelineStatusMark.isDone(it.status) }
                if (pRunning && currentItem != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = MessageMark.WARN + "${localizedText("测速中", "Testing speed")}: ${currentItem.modelName}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // ★★ 框1：全部已启用模型排行榜（已测速的按速度排前，未测速的排后）★★
                if (doneItems.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(localizedText("📊 模型排行榜（点击加入/移出强制故障池）", "📊 Model ranking (tap to add/remove from forced failover pool)"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                        color = Online)
                    Spacer(modifier = Modifier.height(4.dp))
// ★ 显示强制故障池指示
                    val forcedPoolBanner by viewModel.forcedPool.collectAsState()
                    val forcedPoolSet = remember(forcedPoolBanner) { forcedPoolBanner.toSet() }
                    if (forcedPoolBanner.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "🎯 ${localizedText("强制故障池", "Forced failover pool")} (${forcedPoolBanner.size}): " +
                                    forcedPoolBanner.joinToString(" | ") { key ->
                                        val item = doneItems.find { it.selectionKey == key }
                                        if (item != null) "P${GatewayForegroundService.getProviderDisplayId(item.providerId)}·${item.modelName}" else ModelRouteKey.modelIdOf(key)
                                    },
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            TextButton(onClick = { viewModel.clearForcedPool() }) {
                                Text(localizedText("↩️ 清空", "↩️ Clear"), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                        LazyColumn(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        itemsIndexed(
                            items = doneItems,
                            key = { _, item -> item.selectionKey }
                        ) { index, item ->
                            val isSelected = item.selectionKey in forcedPoolSet
                            val providerName = providerMap[item.providerId]?.name
                                ?: localizedText("未知服务商", "Unknown provider")
                            Card(
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { viewModel.toggleForcedPool(item.modelId, item.providerId) }
                                    .then(
                                        if (isSelected) Modifier.background(
                                            Warning.copy(alpha = 0.12f), MaterialTheme.shapes.small
                                        ) else Modifier
                                    ),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (isSelected) Warning.copy(alpha = 0.08f)
                                        else MaterialTheme.colorScheme.surface
                                )
                            ) {
                                Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) {
                                    // 第一行：排名 + 模型名 + 选中标记
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = "#${index + 1} · P${GatewayForegroundService.getProviderDisplayId(item.providerId)} · ",
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                                        )
                                        if (isSelected) {
                                            Text("🎯 ", style = MaterialTheme.typography.bodySmall)
                                        }
                                        Text(
                                            text = item.modelName,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        // ★★ 状态标记（与「模型」页同一套视觉语言）★★
                                        //   · 未测速 → 「待测」灰标
                                        //   · 已测速成功 → 「在线」绿标
                                        //   · 测速失败 → 「离线」红标
                                        //   之前这里只有一个小图标，没有文字标签，
                                        //   用户看着不知道这条到底是「没测」还是「测挂了」。
                                        Spacer(Modifier.width(6.dp))
                                        val statusLabel: Pair<String, androidx.compose.ui.graphics.Color> = when {
                                            PipelineStatusMark.isOk(item.status) ->
                                                localizedText("在线", "Online") to Online
                                            PipelineStatusMark.isFail(item.status) ->
                                                localizedText("离线", "Offline") to Error
                                            else ->
                                                localizedText("待测", "Pending") to MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                        Surface(
                                            color = statusLabel.second.copy(alpha = 0.15f),
                                            shape = MaterialTheme.shapes.small
                                        ) {
                                            Text(
                                                text = statusLabel.first,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = statusLabel.second,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                            )
                                        }
                                    }
                                    // 第二行：服务商名 · modelId
                                    Text(
                                        text = "$providerName · ${item.modelId}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    // 第三行：测速指标 + 状态
                                    // ★ v3.18.50：直接读结构化字段（ttftMs/tps/score/jitter），
                                    //   不再用三条正则从 status 字符串里刨数字。
                                    //   旧做法一旦文案微调就整行空白，是「测速数据看不到」的隐患。
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        val isError = PipelineStatusMark.isFail(item.status)
                                        val isSuccess = PipelineStatusMark.isOk(item.status)
                                        if (isSuccess && item.hasMetrics) {
                                            MetricChip("⚡", "${item.ttftMs}ms", "首字延迟")
                                            Spacer(modifier = Modifier.width(6.dp))
                                            if (item.tps > 0.0) {
                                                MetricChip("🚀", "%.1f".format(item.tps), "tok/s")
                                                Spacer(modifier = Modifier.width(6.dp))
                                            }
                                            MetricChip("⏱", "${item.latencyMs}ms", "总耗时")
                                            // 抖动：只有多轮采样且差值明显时才显示，避免占位噪音
                                            if (item.samples > 1 && item.jitterMs > 0L) {
                                                Spacer(modifier = Modifier.width(6.dp))
                                                val jitterColor = when {
                                                    item.jitterMs > 1500 -> Error
                                                    item.jitterMs > 600 -> Warning
                                                    else -> Online
                                                }
                                                Text(
                                                    "±${item.jitterMs}ms",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = jitterColor
                                                )
                                            }
                                            Spacer(modifier = Modifier.weight(1f))
                                            Icon(imageVector = AppIcons.get("check_circle"), contentDescription = null, tint = Online, modifier = Modifier.size(14.dp))
                                        } else if (isError) {
                                            // ★ v3.18.51：优先展示结构化 errorMessage
                                            //   用户反馈「测速为啥全提示错误失败」—— 光看到「失败」
                                            //   两个字根本没法排查。这里把真实原因亮出来：
                                            //   HTTP 404 · model not found / 连接超时 /
                                            //   域名解析失败 / TLS 握手失败 / 连接被拒绝…
                                            Text(
                                                localizeRuntimeText(
                                                    item.errorMessage.ifBlank {
                                                        PipelineStatusMark.strip(item.status)
                                                    }
                                                ),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Error,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            Icon(imageVector = AppIcons.get("error"), contentDescription = localizedText("不可用", "Unavailable"), tint = Error, modifier = Modifier.size(14.dp))
                                        } else {
                                            Spacer(modifier = Modifier.weight(1f))
                                            Text(localizeRuntimeText(PipelineStatusMark.strip(item.status)), style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (!pRunning && pStatus.isNotEmpty()) {
                    Text(
                        text = localizedText("测速排队中，请点击「启动」开始测速", "Speed test queued. Tap Start to begin"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                } else if (pStatus.isEmpty()) {
                    Text(
                        text = localizedText("暂无测速数据，点击「▶️ 启动」开始测速", "No speed-test data yet. Tap ▶️ Start to begin"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // ★★ 实时会话跑马灯（优化：水平滚动由 InfiniteTransition 动画驱动，会话列表低频刷新，避免全页每800ms重组卡顿）★★
        val currentSessions by viewModel.quickLiveSessions.collectAsState()
        if (currentSessions.isNotEmpty() && serviceRunning) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(localizedText("📡 实时会话", "📡 Live sessions"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { viewModel.clearLiveSessions() }) { Text(localizedText("🗑️ 清空", "🗑️ Clear"), style = MaterialTheme.typography.labelSmall) }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    val transition = rememberInfiniteTransition(label = "marquee")
                    Column(modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        currentSessions.take(10).forEachIndexed { idx, session ->
                            val offset by transition.animateFloat(
                                initialValue = 1200f, targetValue = -1200f,
                                animationSpec = infiniteRepeatable(
                                    animation = tween(durationMillis = (14000 + idx * 1000).toInt(), easing = LinearEasing, delayMillis = (idx * 600).toInt()),
                                    repeatMode = RepeatMode.Restart
                                ), label = "marquee_$idx"
                            )
                            Row(modifier = Modifier.fillMaxWidth().offset(x = offset.dp), verticalAlignment = Alignment.CenterVertically) {
                                // 时间
                                val timeStr = remember(session.timestamp) {
                                    val sdf = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                                    sdf.format(java.util.Date(session.timestamp))
                                }
                                Text(timeStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.width(4.dp))
                                // 状态
                                Text(localizeRuntimeText(session.status), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                                    color = if (session.status.contains("回复")) Online else MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(4.dp))
                                // 模型名
                                Text(session.modelName.take(12), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 70.dp))
                                Spacer(Modifier.width(4.dp))
                                // ★★ 合并发送+回复内容为一整行跑马灯 ★★
                                val marqueeText = buildString {
                                    if (session.requestPreview.isNotBlank()) {
                                        append(localizedText("📤 我：", "📤 Me: ") + session.requestPreview)
                                    }
                                    if (session.requestPreview.isNotBlank() && session.responsePreview.isNotBlank()) {
                                        append(" → ")
                                    }
                                    if (session.responsePreview.isNotBlank()) {
                                        append("📥 AI：${session.responsePreview}")
                                    }
                                }
                                if (marqueeText.isNotBlank()) {
                                    Text(marqueeText, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }
        }

        // ★★ 思考引导配置 ★★
        val thinkingEnabled = remember { mutableStateOf(ThinkingConfigManager.isEnabled()) }
        val thinkingDepth = remember { mutableStateOf(ThinkingConfigManager.getDepth()) }
        val depthOptions = ThinkingConfigManager.ThinkingDepth.entries
        var depthExpanded by remember { mutableStateOf(false) }
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Psychology, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(localizedText("🧠 思考引导", "🧠 Thinking guide"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Switch(checked = thinkingEnabled.value, onCheckedChange = { e ->
                        thinkingEnabled.value = e
                        ThinkingConfigManager.setEnabled(e)
                    })
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(localizedText("在 qtai-sj 回复前注入思考引导，让 AI 先分析再回答", "Inject a thinking guide before qtai-sj replies so the AI analyzes first, then answers"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (thinkingEnabled.value) {
                    Spacer(modifier = Modifier.height(8.dp))
                    ExposedDropdownMenuBox(expanded = depthExpanded, onExpandedChange = { depthExpanded = it }) {
                        OutlinedTextField(value = thinkingDepth.value.localizedLabel(), onValueChange = {}, readOnly = true,
                            label = { Text(localizedText("思考深度", "Thinking depth")) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = depthExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor())
                        ExposedDropdownMenu(expanded = depthExpanded, onDismissRequest = { depthExpanded = false }) {
                            depthOptions.forEach { opt ->
                                DropdownMenuItem(text = { Text(opt.localizedLabel()) }, onClick = {
                                    thinkingDepth.value = opt
                                    ThinkingConfigManager.setDepth(opt)
                                    if (opt == ThinkingConfigManager.ThinkingDepth.OFF) {
                                        ThinkingConfigManager.setEnabled(false)
                                        thinkingEnabled.value = false
                                    }
                                    depthExpanded = false
                                })
                            }
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))

        // ★★ 群聊模式配置 ★★
        Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Group, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(localizedText("💬 群聊模式", "💬 Group chat mode"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Switch(checked = groupChatEnabled.value, onCheckedChange = { e ->
                        groupChatEnabled.value = e
                        GroupChatManager.setEnabled(e)
                    })
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(localizedText("虚拟沙箱：用户发消息 → AI依次发言 → 总结者输出", "Virtual sandbox: user sends a message → AIs speak in order → summarizer outputs"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (groupChatEnabled.value) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(localizedText("参与模型: ", "Participant models: "), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(GroupChatManager.getParticipantModels().joinToString(", ").take(30) + if (GroupChatManager.getParticipantModels().joinToString(", ").length > 30) "..." else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(onClick = { showGroupChatModelPicker = true }, modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary)) {
                        Icon(Icons.Default.List, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(localizedText("📊 从测速排行榜选择模型 (", "📊 Select models from speed ranking (") + GroupChatManager.getParticipantModels().size + localizedText("个)", ")"))
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(localizedText("总结模型: ", "Summary model: "), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(GroupChatManager.getSummarizerModel().ifBlank { localizedText("未设置", "Not set") },
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Button(onClick = { showGroupChatSummarizerPicker = true }, modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)) {
                        Icon(Icons.Default.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(localizedText("🎯 选择总结模型", "🎯 Select summary model"))
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    OutlinedTextField(value = groupChatMaxRounds.value, onValueChange = { v ->
                        groupChatMaxRounds.value = v
                        v.toIntOrNull()?.let { GroupChatManager.setMaxRounds(it) }
                    }, label = { Text(localizedText("轮次", "Rounds")) }, singleLine = true, modifier = Modifier.width(100.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))

        // ★★ 强制故障多转移绑定管理卡片 ★★
        val forcedPoolCard by viewModel.forcedPool.collectAsState()
        // ★★ 当前活跃模型（用于点亮池内灯，2秒轮询响应式）★★
        var activeNodeKey by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            while (true) {
                activeNodeKey = com.qtwl.gateway.data.model.ModelRouteKey.encode(
                    com.qtwl.gateway.service.GatewayForegroundService.activeNodeProviderId,
                    com.qtwl.gateway.service.GatewayForegroundService.activeNodeName
                )
                delay(2000)
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Sync, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(localizedText("🎯 强制故障多转移绑定", "🎯 Forced failover multi-binding"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(localizedText("● 灯亮=当前使用模型，点灯可手动切换；▲▼ 调顺序（序号=切换优先级）", "● Lit=current model, tap light to switch; ▲▼ reorder (=priority)"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (forcedPoolCard.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(localizedText("已绑定 (${forcedPoolCard.size}):", "Bound (${forcedPoolCard.size}):"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    forcedPoolCard.forEachIndexed { idx, key ->
                        val item = pStatus.find { it.selectionKey == key }
                        val displayName = if (item != null) "P${item.providerId}·${item.modelName}" else ModelRouteKey.modelIdOf(key)
                        val isActive = key == activeNodeKey
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // ★★ 灯：当前活跃=绿色实心可点（手动切换），不活跃=灰色 ★★
                            val lightColor = if (isActive) Online else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                            Canvas(
                                modifier = Modifier.size(14.dp)
                                    .clickable {
                                        if (item != null) viewModel.forceModel(item.modelId, item.providerId)
                                    }
                                    .padding(2.dp)
                            ) {
                                drawCircle(color = lightColor)
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("${idx + 1}. ", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                                color = if (isActive) Online else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            IconButton(
                                onClick = { viewModel.moveForcedPoolUp(idx) },
                                enabled = idx > 0
                            ) { Text("▲", style = MaterialTheme.typography.labelSmall) }
                            IconButton(
                                onClick = { viewModel.moveForcedPoolDown(idx) },
                                enabled = idx < forcedPoolCard.size - 1
                            ) { Text("▼", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                    TextButton(onClick = {
                        viewModel.clearForcedPool()
                    }) {
                        Text(localizedText("↩️ 清空全部", "↩️ Clear all"), style = MaterialTheme.typography.labelSmall)
                    }
                    // ★ 调度说明 + 预热按钮
                    Text(localizedText("⚡ 模型自由调度：池内模型后台自动预热探活，故障时毫秒级切换到下一个可用模型，被调用APP无感知", "⚡ Free scheduling: pool models are pre-warmed in background; on failure the gateway switches to the next available model in ms, invisible to the calling APP"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = { viewModel.precheckForcedPoolModels() }) {
                        Text(localizedText("🔥 立即预热池内模型", "🔥 Pre-warm pool models now"), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))

        // 使用说明
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                Text(
                    text = localizedText("📖 使用说明", "📖 Usage guide"),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = localizedText("1. 添加服务商（AI API提供商）\n", "1. Add a provider (AI API provider)\n") +
                            localizedText("2. 为服务商同步模型列表\n", "2. Sync the provider model list\n") +
                            localizedText("3. 启动网关服务\n", "3. Start the gateway service\n") +
                            localizedText("4. 在第三方应用中设置 Base URL:\n", "4. Set the Base URL in the third-party app:\n") +
                            localizedText("   http://手机IP:8889/v1\n", "   http://phone-ip:8889/v1\n") +
                            localizedText("5. API Key 任意填写即可转发", "5. Any API key can be entered for forwarding"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // 提示
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = Warning.copy(alpha = 0.15f)
            )
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("⚠️", style = MaterialTheme.typography.titleLarge)
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = localizedText("请确保手机与目标设备在同一局域网内，\n且防火墙未阻止 8889 端口", "Make sure the phone and target device are on the same LAN,\nand that the firewall is not blocking port 8889"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }

    // ★ 参与模型选择弹窗（排行榜列表勾选）★★
    if (showGroupChatModelPicker) {
        val snapshotModels = remember(viewModel) {
            viewModel.enabledModels.value.ifEmpty {
                listOf<com.qtwl.gateway.data.model.AiModel>()
            }
        }
        val snapshotSortedIds = remember { com.qtwl.gateway.gateway.GatewayScheduler.pipelineSortedModelKeys.toList() }
        val sortedModels = remember {
            snapshotModels.sortedByDescending { snapshotSortedIds.indexOf(it.routeKey) }.reversed()
        }
        val currentParticipants = remember { mutableStateListOf<String>().apply { addAll(GroupChatManager.getParticipantModels()) } }
        AlertDialog(
            onDismissRequest = { showGroupChatModelPicker = false },
            title = { Text(localizedText("选择参与模型", "Select participant models"), fontWeight = FontWeight.Bold) },
            text = {
                if (sortedModels.isEmpty()) {
                    Text(localizedText("暂无可用模型，请先添加服务商和启用模型", "No available models. Add a provider and enable models first"))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                        items(sortedModels) { model ->
                            val isSelected = model.routeKey in currentParticipants
                            val rank = snapshotSortedIds.indexOf(model.routeKey)
                            val rankStr = if (rank >= 0) " #${rank + 1}" else ""
                            Row(modifier = Modifier.fillMaxWidth().clickable {
                                if (isSelected) currentParticipants.remove(model.routeKey)
                                else currentParticipants.add(model.routeKey)
                            }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = isSelected, onCheckedChange = { c ->
                                    if (c) currentParticipants.add(model.routeKey)
                                    else currentParticipants.remove(model.routeKey)
                                })
                                Spacer(Modifier.width(4.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("P${model.providerId}·${model.modelId}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                    Text(model.displayName.ifBlank { model.customAlias }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (rank >= 0) {
                                    Text(rankStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    GroupChatManager.setParticipantModels(currentParticipants.toList())
                    showGroupChatModelPicker = false
                }) { Text(localizedText("确定 (", "OK (") + currentParticipants.size + localizedText("个)", ")")) }
            },
            dismissButton = { TextButton(onClick = { showGroupChatModelPicker = false }) { Text(localizedText("取消", "Cancel")) } }
        )
    }
    // ★ 总结模型选择弹窗 ★★
    if (showGroupChatSummarizerPicker) {
        val snapshotModels = remember(viewModel) {
            viewModel.enabledModels.value.ifEmpty {
                listOf<com.qtwl.gateway.data.model.AiModel>()
            }
        }
        val snapshotSortedIds = remember { com.qtwl.gateway.gateway.GatewayScheduler.pipelineSortedModelKeys.toList() }
        val sortedModels = remember {
            snapshotModels.sortedByDescending { snapshotSortedIds.indexOf(it.routeKey) }.reversed()
        }
        var selectedSummarizer by remember { mutableStateOf(GroupChatManager.getSummarizerModel()) }
        AlertDialog(
            onDismissRequest = { showGroupChatSummarizerPicker = false },
            title = { Text(localizedText("选择总结模型", "Select summary model"), fontWeight = FontWeight.Bold) },
            text = {
                if (sortedModels.isEmpty()) {
                    Text(localizedText("暂无可用模型", "No available models"))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                        item {
                            Row(modifier = Modifier.fillMaxWidth().clickable { selectedSummarizer = "" }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = selectedSummarizer == "", onClick = { selectedSummarizer = "" })
                                Spacer(Modifier.width(4.dp))
                                Text(localizedText("无总结者", "No summarizer"), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        item { HorizontalDivider() }
                        items(sortedModels) { model ->
                            val rank = snapshotSortedIds.indexOf(model.routeKey)
                            val rankStr = if (rank >= 0) " #${rank + 1}" else ""
                            Row(modifier = Modifier.fillMaxWidth().clickable { selectedSummarizer = model.routeKey }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(selected = selectedSummarizer == model.routeKey, onClick = { selectedSummarizer = model.routeKey })
                                Spacer(Modifier.width(4.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("P${model.providerId}·${model.modelId}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                                    Text(model.displayName.ifBlank { model.customAlias }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (rank >= 0) {
                                    Text(rankStr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    GroupChatManager.setSummarizerModel(selectedSummarizer)
                    groupChatSummarizer.value = selectedSummarizer
                    showGroupChatSummarizerPicker = false
                }) { Text(localizedText("确定", "OK")) }
            },
            dismissButton = { TextButton(onClick = { showGroupChatSummarizerPicker = false }) { Text(localizedText("取消", "Cancel")) } }
        )
    }
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = valueColor
        )
    }
}

// ============================================================
// 服务商管理页面 —— 完整 CRUD
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProvidersScreen(viewModel: GatewayViewModel) {
    val providers by viewModel.providers.collectAsState()
    val showDialog by viewModel.showAddProviderDialog.collectAsState()
    val editProvider by viewModel.showEditProviderDialog.collectAsState()

    Scaffold(
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { viewModel.showAddProvider() },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(tr("add_provider")) },
                // ★ 底部避让：玻璃导航悬浮层会盖住 FAB，给 bottom padding 抬升
                modifier = Modifier.navigationBarsPadding().padding(bottom = 76.dp)
            )
        }
    ) { padding ->
        if (providers.isEmpty()) {
            // 空状态
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("🔌", fontSize = MaterialTheme.typography.displayLarge.fontSize)
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = localizedText("暂无服务商", "No providers yet"),
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = localizedText("点击右下角按钮添加 AI 服务商", "Tap the bottom-right button to add an AI provider"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    // ★ 底部留白：最后一项不被玻璃导航/悬浮按钮盖住
                    .padding(bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(providers.sortedBy { it.orderIndex }, key = { _, p -> p.id }) { index, provider ->
                    ProviderCard(
                        provider = provider,
                        onToggleEnabled = { viewModel.toggleProviderEnabled(provider) },
                        onEdit = { viewModel.showEditProvider(provider) },
                        onDelete = { viewModel.deleteProvider(provider) },
                        onSync = { viewModel.syncModels(provider) },
                        onFetch = { viewModel.fetchCandidateModels(provider) },
                        onMoveUp = if (index > 0) {{ viewModel.moveProvider(provider, -1) }} else null,
                        onMoveDown = if (index < providers.sortedBy { it.orderIndex }.size - 1) {{ viewModel.moveProvider(provider, 1) }} else null
                    )
                }
            }
        }
    }

    // 添加服务商对话框
    if (showDialog) {
        AddProviderDialog(
            viewModel = viewModel,
            onDismiss = { viewModel.hideAddProvider() }
        )
    }

    // 编辑服务商对话框
    editProvider?.let { provider ->
        EditProviderDialog(
            provider = provider,
            onDismiss = { viewModel.hideEditProvider() },
            onSave = { updated ->
                viewModel.updateProvider(updated)
            }
        )
    }

    // ★ v3.18.54 候选模型面板（获取 → 单独测速 → 勾选添加到本地）
    val candProviderId by viewModel.candidateProviderId.collectAsState()
    val candProvider = candProviderId?.let { pid -> providers.firstOrNull { it.id == pid } }
    if (candProvider != null) {
        CandidateModelsDialog(
            viewModel = viewModel,
            provider = candProvider,
            onDismiss = { viewModel.closeCandidatePanel() }
        )
    }
}

/**
 * ★ v3.18.54 候选模型面板
 *
 * 解决问题：旧「同步」是全量覆盖（把该服务商本地模型全删了重插），
 * 用户想「先看看上游有什么 → 挑几个快的 → 只加这几个」根本做不到。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CandidateModelsDialog(
    viewModel: GatewayViewModel,
    provider: Provider,
    onDismiss: () -> Unit
) {
    val candidates by viewModel.candidateModels.collectAsState()
    val loading by viewModel.candidateLoading.collectAsState()
    val message by viewModel.candidateMessage.collectAsState()
    val selected = remember { mutableStateMapOf<String, Boolean>() }
    var query by remember { mutableStateOf("") }

    val filtered = remember(candidates, query) {
        val q = query.trim().lowercase()
        if (q.isBlank()) candidates
        else candidates.filter { it.modelId.lowercase().contains(q) || it.displayName.lowercase().contains(q) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(
                    localizedText("📥 获取模型", "📥 Fetch models"),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    provider.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 480.dp)) {
                if (message.isNotBlank()) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (MessageMark.isFail(message) || MessageMark.isWarn(message))
                            MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text(localizedText("搜索模型", "Search models")) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) }
                )
                Spacer(Modifier.height(6.dp))
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(localizedText("正在获取…", "Loading…"), style = MaterialTheme.typography.bodySmall)
                    }
                }
                LazyColumn(modifier = Modifier.fillMaxWidth()) {
                    items(filtered, key = { it.modelId }) { c ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = selected[c.modelId] == true || c.added,
                                enabled = !c.added,
                                onCheckedChange = { on ->
                                    if (on) selected[c.modelId] = true else selected.remove(c.modelId)
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    c.modelId,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                if (c.speedText.isNotBlank()) {
                                    Text(
                                        c.speedText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (c.speedOk) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.error,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                } else if (c.added) {
                                    Text(
                                        localizedText("已添加", "Added"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            if (c.testing) {
                                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                            } else {
                                TextButton(onClick = { viewModel.testCandidateSpeed(provider, c.modelId) }) {
                                    Text(localizedText("测速", "Test"))
                                }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = selected.values.any { it },
                onClick = {
                    viewModel.addSelectedCandidates(provider, selected.filterValues { it }.keys.toList())
                    selected.clear()
                }
            ) {
                Text(localizedText("添加所选", "Add selected"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(localizedText("关闭", "Close")) }
        }
    )
}

/**
 * 服务商卡片标题（v3.18.48）
 *
 * 旧代码写死 `"P${provider.id}·${name}"` —— 用户在「添加/编辑服务商」里填的**自定义ID**
 * （如 P001、openai-main）根本没被用上，所以用户反馈「服务商自定义 p 什么 的显示不出来/被压缩」。
 * 现在：优先用自定义ID，回退到数据库ID；统一加 P 前缀，且标题独占一行不再被按钮挤压。
 */
private fun providerDisplayTitle(provider: Provider): String {
    val custom = runCatching { GatewayForegroundService.getProviderCustomId(provider.id) }.getOrDefault("").trim()
    val raw = custom.ifBlank { provider.id.toString() }
    val shown = if (raw.startsWith("P", ignoreCase = true)) raw else "P$raw"
    return "$shown·${localizeGeneratedName(provider.name)}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderCard(
    provider: Provider,
    onToggleEnabled: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSync: () -> Unit,
    onFetch: () -> Unit = onSync,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (provider.isEnabled)
                MaterialTheme.colorScheme.surface
            else
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                // 左侧：标题独占整行（★ v3.18.55 再改：右侧只留一个「⋮」菜单按钮，
                // 旧的 7 个按钮（▲▼🔴🔍🔄✏️🗑）把标题挤到只剩「P5·日…」几个字。
                // 现在标题能完整显示，「已启用」+ 类型/URL/Key 也不再被压。
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = providerDisplayTitle(provider),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Surface(
                        color = if (provider.isEnabled) Online.copy(alpha = 0.15f) else Offline.copy(alpha = 0.15f),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Text(
                            text = if (provider.isEnabled) localizedText("已启用", "Enabled") else localizedText("已禁用", "Disabled"),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (provider.isEnabled) Online else Offline,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                // 右侧：只留一个「⋮」菜单按钮
                Box {
                    var menuOpen by remember { mutableStateOf(false) }
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = localizedText("更多操作", "More"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (onMoveUp != null) {
                            DropdownMenuItem(
                                text = { Text(localizedText("▲ 上移", "▲ Move up")) },
                                onClick = { menuOpen = false; onMoveUp() }
                            )
                        }
                        if (onMoveDown != null) {
                            DropdownMenuItem(
                                text = { Text(localizedText("▼ 下移", "▼ Move down")) },
                                onClick = { menuOpen = false; onMoveDown() }
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (provider.isEnabled) localizedText("🔴 停用", "🔴 Disable")
                                    else localizedText("🟢 启用", "🟢 Enable")
                                )
                            },
                            onClick = { menuOpen = false; onToggleEnabled() }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                            text = { Text(localizedText("获取模型（可测速筛选）", "Fetch models (test & pick)")) },
                            onClick = { menuOpen = false; onFetch() }
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Default.Sync, null, Modifier.size(18.dp)) },
                            text = { Text(localizedText("同步模型（全量覆盖）", "Sync models (overwrite)")) },
                            onClick = { menuOpen = false; onSync() }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)) },
                            text = { Text(localizedText("编辑", "Edit")) },
                            onClick = { menuOpen = false; onEdit() }
                        )
                        DropdownMenuItem(
                            leadingIcon = { Icon(Icons.Default.Delete, null, Modifier.size(18.dp), tint = Error) },
                            text = { Text(localizedText("删除", "Delete"), color = Error) },
                            onClick = { menuOpen = false; onDelete() }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = localizedText("类型: ", "Type: ") + provider.type,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = provider.baseUrl,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp)
            )
            if (provider.apiKey != null) {
                Text(
                    text = "API Key: ${provider.apiKey.take(8)}...",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }
}

// ============================================================
// 添加服务商对话框
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddProviderDialog(
    viewModel: GatewayViewModel,
    onDismiss: () -> Unit
) {
    val form by viewModel.providerForm.collectAsState()
    val types = GatewayViewModel.PROVIDER_TYPES
    var selectedIndex by remember { mutableStateOf(0) }
    var showApiKey by remember { mutableStateOf(false) }
    
    // 判断当前类型是否匹配预设
    LaunchedEffect(form.type) {
        val idx = types.indexOfFirst { it.defaultType == form.type }
        if (idx >= 0) selectedIndex = idx else selectedIndex = 4 // 默认自定义
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(tr("add_provider"), fontWeight = FontWeight.Bold)
        },
        text = {
            // v3.18.48：内容过多时允许滚动，避免按钮被压没
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // 服务商名称
                OutlinedTextField(
                    value = form.name,
                    onValueChange = { viewModel.updateFormField("name", it) },
                    label = { Text(tr("provider_type_label")) },
                    placeholder = { Text(tr("provider_type_hint")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 大模型类型选择（下拉）
                var expanded by remember { mutableStateOf(false) }
                @OptIn(ExperimentalMaterial3Api::class)
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = { expanded = !expanded }
                ) {
                    @OptIn(ExperimentalMaterial3Api::class)
                    OutlinedTextField(
                        value = types.getOrElse(selectedIndex) { types[4] }.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(tr("model_type")) },
                        trailingIcon = {
                            @OptIn(ExperimentalMaterial3Api::class)
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                    )
                    
                    @OptIn(ExperimentalMaterial3Api::class)
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false }
                    ) {
                        types.forEachIndexed { index, preset ->
                            @OptIn(ExperimentalMaterial3Api::class)
                            DropdownMenuItem(
                                text = { Text(preset.displayName) },
                                onClick = {
                                    selectedIndex = index
                                    viewModel.selectProviderType(index)
                                    expanded = false
                                }
                            )
                        }
                    }
                }

                // 类型标识（自动匹配，只读）
                OutlinedTextField(
                    value = form.type,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(tr("provider_type")) },
                    placeholder = { Text(tr("type_options")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = false
                )

                // API 地址
                val finalUrl = remember(form.baseUrl, form.chatPath) {
                    val base = form.baseUrl.trimEnd('/')
                    val path = form.chatPath.ifBlank { "/v1/chat/completions" }
                    if (base.startsWith("http")) "$base$path" else ""
                }
                OutlinedTextField(
                    value = form.baseUrl,
                    onValueChange = { 
                        viewModel.updateFormField("baseUrl", it)
                        // 自动提取端口
                        val extractedPort = viewModel.extractPortFromUrl(it)
                        if (extractedPort.isNotBlank()) {
                            viewModel.updateFormField("port", extractedPort)
                        }
                    },
                    label = { Text(tr("api_url")) },
                    supportingText = {
                        if (form.baseUrl.startsWith("http")) {
                            Text("${tr("final_url")}: $finalUrl", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        } else {
                            Text(tr("url_hint"), style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    placeholder = { Text(tr("api_url_hint")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 端口
                OutlinedTextField(
                    value = form.port,
                    onValueChange = { viewModel.updateFormField("port", it) },
                    label = { Text(tr("port")) },
                    placeholder = { Text(tr("port_hint")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                // 对话接口路径
                val apiPathOptions = listOf("/v1/chat/completions", "/v1/messages", "/v1/completions", "/v1/embeddings", "/v1/rerank", "/v1/moderations", "/v1/audio/speech", "/v1/images/generations", "/v1/videos", "/chat/completions", "/completions", "/generate")
                var chatPathExpanded by remember { mutableStateOf(false) }
                var chatPathText by remember(form.chatPath) { mutableStateOf(form.chatPath) }
                ExposedDropdownMenuBox(expanded = chatPathExpanded, onExpandedChange = { chatPathExpanded = it }) {
                    OutlinedTextField(
                        value = chatPathText,
                        onValueChange = { v -> chatPathText = v; viewModel.updateFormField("chatPath", v); chatPathExpanded = true },
                        label = { Text(localizedText("对话接口路径（留空自动拼接）", "Chat API path (blank = auto-append)")) },
                        placeholder = { Text("/v1/chat/completions") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().menuAnchor(),
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = chatPathExpanded) }
                    )
                    ExposedDropdownMenu(expanded = chatPathExpanded, onDismissRequest = { chatPathExpanded = false }) {
                        val filtered = apiPathOptions.filter { chatPathText.isBlank() || it.contains(chatPathText, ignoreCase = true) }
                        filtered.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option, style = MaterialTheme.typography.bodyMedium) },
                                onClick = { chatPathText = option; viewModel.updateFormField("chatPath", option); chatPathExpanded = false }
                            )
                        }
                    }
                }
                // API Key
                OutlinedTextField(
                    value = form.apiKey,
                    onValueChange = { viewModel.updateFormField("apiKey", it) },
                    label = { Text("API Key") },
                    placeholder = { Text(tr("api_key_hint")) },
                    singleLine = true,
                    visualTransformation = if (showApiKey) VisualTransformation.None
                        else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Default.Visibility
                                    else Icons.Default.VisibilityOff,
                                contentDescription = if (showApiKey) localizedText("隐藏", "Hide") else localizedText("显示", "Show")
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                
                // 自定义ID（v3.18.48：label 从「自定义ID（pID显示用，留空=用数据库ID）」缩短，
                // 旧长 label 在窄屏上被 OutlinedTextField 压缩成多行/看不见，用户以为输入框坏了）
                OutlinedTextField(
                    value = form.customId,
                    onValueChange = { viewModel.updateFormField("customId", it) },
                    label = { Text(localizedText("自定义ID", "Custom ID")) },
                    placeholder = { Text(localizedText("如: P001", "e.g.: P001")) },
                    supportingText = {
                        Text(
                            localizedText("服务商卡片上显示的编号，留空则用数据库ID", "Shown on the provider card; blank = DB id"),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                
                // 提示信息
                if (selectedIndex != 4) {
                    Text(
                        text = localizedText("💡 已自动填充对应类型的默认配置，你可手动修改", "💡 Default configuration for this type has been filled automatically. You can edit it manually"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { viewModel.saveProvider() }) {
                Text(tr("save"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("cancel"))
            }
        }
    )
}

// ============================================================
// 编辑服务商对话框
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditProviderDialog(
    provider: Provider,
    onDismiss: () -> Unit,
    onSave: (Provider) -> Unit
) {
    var name by remember { mutableStateOf(provider.name) }
    var type by remember { mutableStateOf(provider.type) }
    var baseUrl by remember { mutableStateOf(provider.baseUrl) }
    var port by remember { mutableStateOf(provider.port) }
    var apiKey by remember { mutableStateOf(provider.apiKey ?: "") }
    var chatPath by remember { mutableStateOf(provider.chatPath ?: "") }
    var customId by remember { mutableStateOf(GatewayForegroundService.getProviderCustomId(provider.id)) }
    var showApiKey by remember { mutableStateOf(false) }
    // ★★★ v3.18.40：支持 system 角色开关（此前是「假开关」，本版起真生效）★★★
    var supportsSystemRole by remember { mutableStateOf(provider.supportsSystemRole) }
    var typeExpanded by remember { mutableStateOf(false) }
    val types = GatewayViewModel.PROVIDER_TYPES
    var selectedIndex by remember(type) { mutableStateOf(types.indexOfFirst { it.defaultType == type }.takeIf { it >= 0 } ?: 4) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(tr("edit_provider"), fontWeight = FontWeight.Bold)
        },
        text = {
            // v3.18.48：内容过多时允许滚动，避免按钮被压没
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(tr("provider_type_label")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // 大模型类型选择（下拉）
                ExposedDropdownMenuBox(expanded = typeExpanded, onExpandedChange = { typeExpanded = !typeExpanded }) {
                    @OptIn(ExperimentalMaterial3Api::class)
                    OutlinedTextField(
                        value = types.getOrElse(selectedIndex) { types[4] }.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(tr("model_type")) },
                        trailingIcon = {
                            @OptIn(ExperimentalMaterial3Api::class)
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = typeExpanded)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor()
                    )
                    
                    @OptIn(ExperimentalMaterial3Api::class)
                    ExposedDropdownMenu(
                        expanded = typeExpanded,
                        onDismissRequest = { typeExpanded = false }
                    ) {
                        types.forEachIndexed { index, preset ->
                            @OptIn(ExperimentalMaterial3Api::class)
                            DropdownMenuItem(
                                text = { Text(preset.displayName) },
                                onClick = {
                                    selectedIndex = index
                                    type = preset.defaultType
                                    baseUrl = preset.defaultBaseUrl
                                    port = preset.defaultPort
                                    typeExpanded = false
                                }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = type,
                    onValueChange = {},
                    readOnly = true,
                    label = { Text(tr("provider_type")) },
                    singleLine = true,
                    enabled = false,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { 
                        baseUrl = it
                        // 自动提取端口
                        val extractedPort = extractPortFromUrlSimple(it)
                        if (extractedPort.isNotBlank()) {
                            port = extractedPort
                        }
                    },
                    label = { Text(tr("api_url")) },
supportingText = {
                        if (baseUrl.startsWith("http")) {
                            val finalUrl = baseUrl.trimEnd('/') + (chatPath.ifBlank { "/v1/chat/completions" })
                            Text("${tr("final_url")}: $finalUrl", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        } else {
                            Text(tr("url_hint"), style = MaterialTheme.typography.labelSmall)
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it },
                    label = { Text(tr("port")) },
                    placeholder = { Text(tr("port_hint")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
                // 对话接口路径
                val apiPathOptions = listOf("/v1/chat/completions", "/v1/messages", "/v1/completions", "/v1/embeddings", "/v1/rerank", "/v1/moderations", "/v1/audio/speech", "/v1/images/generations", "/v1/videos", "/chat/completions", "/completions", "/generate")
                var chatPathExpanded by remember { mutableStateOf(false) }
                ExposedDropdownMenuBox(expanded = chatPathExpanded, onExpandedChange = { chatPathExpanded = it }) {
                    OutlinedTextField(
                        value = chatPath,
                        onValueChange = { v -> chatPath = v; chatPathExpanded = true },
                        label = { Text(localizedText("对话接口路径（留空自动拼接）", "Chat API path (blank = auto-append)")) },
                        placeholder = { Text("/v1/chat/completions") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().menuAnchor(),
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = chatPathExpanded) }
                    )
                    ExposedDropdownMenu(expanded = chatPathExpanded, onDismissRequest = { chatPathExpanded = false }) {
                        val filtered = apiPathOptions.filter { chatPath.isBlank() || it.contains(chatPath, ignoreCase = true) }
                        filtered.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option, style = MaterialTheme.typography.bodyMedium) },
                                onClick = { chatPath = option; chatPathExpanded = false }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(localizedText("API Key", "API Key")) },
                    placeholder = { Text(localizedText("多把 key 用英文逗号/换行分隔可自动轮转", "Multiple keys: comma/newline separated")) },
                    minLines = 1,
                    maxLines = 3,
                    singleLine = false,
                    supportingText = {
                        val n = apiKey.split(",", "\n", ";").map { it.trim() }.filter { it.isNotBlank() }.distinct().size
                        if (n > 1) Text(
                            localizedText("已识别 $n 把密钥：请求会自动轮转，撞 429 自动换下一把",
                                "$n keys detected: auto-rotate on 429"),
                            color = MaterialTheme.colorScheme.primary
                        )
                    },
                    visualTransformation = if (showApiKey) VisualTransformation.None
                        else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showApiKey = !showApiKey }) {
                            Icon(
                                imageVector = if (showApiKey) Icons.Default.Visibility
                                    else Icons.Default.VisibilityOff,
                                contentDescription = null
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                
                // 自定义ID（v3.18.48 同添加对话框：短 label + 辅助说明，避免窄屏被压缩）
                OutlinedTextField(
                    value = customId,
                    onValueChange = { customId = it },
                    label = { Text(localizedText("自定义ID", "Custom ID")) },
                    placeholder = { Text(localizedText("如: P001", "e.g.: P001")) },
                    supportingText = {
                        Text(
                            localizedText("服务商卡片上显示的编号，留空则用数据库ID", "Shown on the provider card; blank = DB id"),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // ★★★ v3.18.40：supportsSystemRole 真生效开关 ★★★
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(localizedText("上游支持 system 角色", "Upstream supports system role"),
                            style = MaterialTheme.typography.bodyMedium)
                        Text(
                            localizedText("关闭时：system 消息会合并进第一条 user，兼容不支持 system 的上游",
                                "Off: system messages merged into first user message"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = supportsSystemRole, onCheckedChange = { supportsSystemRole = it })
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                onSave(
                    provider.copy(
                        name = name,
                        type = type,
                        baseUrl = baseUrl.trimEnd('/'),
                        port = port,
                        apiKey = apiKey.ifBlank { null },
                        chatPath = chatPath.ifBlank { null },
                        supportsSystemRole = supportsSystemRole
                    )
                )
                GatewayForegroundService.saveProviderCustomId(provider.id, customId)
            }) {
                Text(tr("save"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("cancel"))
            }
        }
    )
}

/** 简单的端口提取函数（用于编辑对话框） */
private fun extractPortFromUrlSimple(url: String): String {
    if (url.isBlank()) return ""
    return try {
        val regex = Regex("://[^:]+:(\\d+)")
        regex.find(url)?.groupValues?.getOrNull(1) ?: ""
    } catch (_: Exception) { "" }
}

/**
 * 复制文本到剪贴板
 */
private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

/**
 * 获取设备当前的局域网 IP 地址（WiFi）
 */
private fun getLocalIpAddress(): String {
    try {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val intf = interfaces.nextElement()
            // 只遍历 wlan 或非回环接口
            if (intf.isLoopback || intf.isPointToPoint) continue
            val addrs = intf.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    return addr.hostAddress ?: continue
                }
            }
        }
    } catch (_: Exception) { }
    return localizedText("无法获取IP", "Unable to get IP")
}

// ============================================================
// 模型管理页面（带搜索）
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelsScreen(viewModel: GatewayViewModel) {
    val languageTick = TranslationManager.currentLanguageFlow.collectAsState().value
    val context = LocalContext.current
    val models by viewModel.models.collectAsState()
    val providers by viewModel.providers.collectAsState()
    val syncingProviderId by viewModel.syncingProviderId.collectAsState()
    val syncResult by viewModel.syncResult.collectAsState()
    val editModelDialogModel by viewModel.showEditModelDialog.collectAsState()

    var searchQuery by remember { mutableStateOf("") }
    var filterToolCall by remember { mutableStateOf(false) }
    var filterVision by remember { mutableStateOf(false) }
    var showManualAddModel by remember { mutableStateOf(false) }
    // ── v3.18.48 模型组（多选建组）──
    var selectMode by remember { mutableStateOf(false) }
    val selectedKeys = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    var showGroupDialog by remember { mutableStateOf(false) }
    // ★ v3.18.50：编辑态 + 删除确认态 + 组名输入
    //   editingGroupName 非空表示「正在编辑该组」（此时组名锁定不可改，避免改名后成员丢失）；
    //   pendingDeleteGroup 非空表示「正在确认删除该组」。
    var editingGroupName by remember { mutableStateOf("") }
    var pendingDeleteGroup by remember { mutableStateOf<com.qtwl.gateway.data.model.ModelGroup?>(null) }
    var groupNameInput by remember { mutableStateOf("") }
    // ★ v3.18.51：编辑对话框内的模型搜索词（成员/候选多时快速定位）
    var groupDialogQuery by remember { mutableStateOf("") }
    // 已存在的组（用于顶部快捷管理）
    var groupsVersion by remember { mutableStateOf(0) }
    val groups = remember(groupsVersion) { com.qtwl.gateway.data.model.ModelGroupStore.all() }

    // 搜索 + 标签筛选
    val filteredModels = remember(models, searchQuery, languageTick, filterToolCall, filterVision) {
        var fromDb = if (searchQuery.isBlank()) models
        else models.filter {
            it.displayName.contains(searchQuery, ignoreCase = true) ||
            it.modelId.contains(searchQuery, ignoreCase = true) ||
            it.customAlias.contains(searchQuery, ignoreCase = true)
        }
        if (filterToolCall) fromDb = fromDb.filter { com.qtwl.gateway.ui.viewmodel.ModelCapabilityManager.getCapabilities(it.modelId).first }
        if (filterVision) fromDb = fromDb.filter { com.qtwl.gateway.ui.viewmodel.ModelCapabilityManager.getCapabilities(it.modelId).second }
        listOfNotNull(
            AiModel(id = -1, modelId = "qtai-sj", displayName = localizedText("🔄 自动化切换", "🔄 Auto switch"), providerId = 0, isEnabled = true)
        ) + fromDb
    }

    // 按服务商分组（按服务商 orderIndex 排序）
    val groupedModels: List<Pair<String, List<AiModel>>> = remember(filteredModels, providers, languageTick) {
        val providersById = providers.associateBy { it.id }
        val providerOrder = providers.sortedBy { it.orderIndex }.map { it.id }
        filteredModels
            .groupBy { it.providerId }
            .entries
            .sortedBy { (providerId, _) ->
                providerOrder.indexOf(providerId).let { if (it < 0) Int.MAX_VALUE else it }
            }
            .map { (providerId, modelList) ->
                val providerName = providersById[providerId]?.name
                    ?: if (providerId == 0L) localizedText("自动切换", "Auto switch")
                    else localizedText("未知服务商", "Unknown provider")
                "P$providerId · $providerName" to modelList
            }
    }

    if (models.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("🤖", fontSize = MaterialTheme.typography.displayLarge.fontSize)
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = localizedText("暂无模型", "No models yet"),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = localizedText("请先添加服务商并同步模型列表", "Add a provider and sync the model list first"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                if (providers.isNotEmpty()) {
                    Text(
                        text = localizedText("在「服务商」页面点击同步按钮同步模型", "Tap Sync on the Providers page to sync models"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    } else {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            // ★ 底部留白：最后一项不被玻璃导航盖住
            .padding(bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // 搜索框 + 标签筛选
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    label = { Text("🔍 ${tr("search_model")}") },
                    placeholder = { Text(tr("search_hint")) },
                    singleLine = true,
                    trailingIcon = {
                        if (filterToolCall || filterVision || searchQuery.isNotBlank()) {
                            IconButton(onClick = {
                                searchQuery = ""
                                filterToolCall = false
                                filterVision = false
                            }) {
                                Icon(Icons.Default.Clear, contentDescription = "Clear")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = filterToolCall,
                    onClick = { filterToolCall = !filterToolCall },
                    label = { Text("🔧 工具调用") }
                )
                FilterChip(
                    selected = filterVision,
                    onClick = { filterVision = !filterVision },
                    label = { Text("👁️ 视觉") }
                )
            }
        }
        // ══════════════════════════════════════════════════════════════
        // ★ v3.18.48 模型组工具栏
        //
        // 需求：「多选可以，通过比如自定义 ai001，那用他时只跑对应他的模型」
        // 交互：
        //   · 点「建组」进入多选模式 → 勾选模型 → 「完成」弹框填组名 → 保存
        //   · 已存在的组以 Chip 形式列在下面，长按/点击可删除
        // ══════════════════════════════════════════════════════════════
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!selectMode) {
                        OutlinedButton(
                            onClick = { selectMode = true; selectedKeys.clear(); groupDialogQuery = "" },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(localizedText("＋ 多选建组", "+ New group"))
                        }
                    } else {
                        Text(
                            localizedText(
                                "已选 ${selectedKeys.count { it.value }} 个模型",
                                "${selectedKeys.count { it.value }} selected"
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { selectMode = false; selectedKeys.clear() }) {
                            Text(localizedText("取消", "Cancel"))
                        }
                        Button(
                            onClick = { showGroupDialog = true },
                            enabled = selectedKeys.any { it.value }
                        ) {
                            Text(localizedText("完成", "Done"))
                        }
                    }
                }
                if (groups.isNotEmpty()) {
                    Text(
                        localizedText("已有模型组（点击展开查看成员）", "Existing groups (tap to expand)"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    // ★ v3.18.50 重写：从「点击 Chip 直接删」改成**可展开列表行**
                    //
                    // 用户原话：「没有编辑 没有单独删除 能不能做成列表那种
                    //            点击展开 有哪些模型，然后 后面有删除和编辑按钮」
                    //
                    // 旧实现的三个问题：
                    //   ① 点击 = 直接删除，没有确认 —— 手滑就没了，且不可撤销；
                    //   ② 完全没有编辑入口，改成员只能删了重建；
                    //   ③ Chip 上只有「组名 (数量)」，看不到组里到底是谁。
                    //
                    // 新结构（每行一个 Card）：
                    //   ┌────────────────────────────────────┐
                    //   │ ● ai001          5 个模型   编辑 删除│  ← 标题行，整行可点击展开
                    //   ├────────────────────────────────────┤
                    //   │  ⚡ p1-gpt-4o      在线 320ms      │  ← 展开后：成员列表（含实时状态）
                    //   │  ⚡ p2-claude      在线 890ms      │
                    //   └────────────────────────────────────┘
                    //   删除走二次确认对话框，编辑复用建组对话框（预填名字与成员）。
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        groups.forEach { g ->
                            ModelGroupRow(
                                group = g,
                                models = models,
                                onEdit = {
                                    // 预填组名 + 预勾选成员，进入编辑态
                                    editingGroupName = g.name
                                    groupNameInput = g.name
                                    groupDialogQuery = ""
                                    selectedKeys.clear()
                                    g.routeKeys.forEach { selectedKeys[it] = true }
                                    showGroupDialog = true
                                },
                                onDelete = { pendingDeleteGroup = g },
                                // ★ v3.18.51：启用/禁用（数据模型早就有 enabled 字段，
                                //   但一直没有入口 —— 用户想「先停用某个组」只能删掉，
                                //   删掉后客户端配置就 404。这里补上开关。）
                                onToggleEnabled = {
                                    com.qtwl.gateway.data.model.ModelGroupStore.upsert(
                                        g.copy(enabled = !g.enabled)
                                    )
                                    groupsVersion++
                                    android.widget.Toast.makeText(
                                        context,
                                        localizeRuntimeText(
                                            if (g.enabled) "已停用模型组 ${g.name}" else "已启用模型组 ${g.name}"
                                        ),
                                        android.widget.Toast.LENGTH_SHORT
                                    ).apply {
                                        setGravity(
                                            android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL,
                                            0, 400
                                        )
                                    }.show()
                                },
                                // 组内成员一键测速：只测这一组，不动全站
                                onTestGroup = {
                                    val keys = g.routeKeys.toSet()
                                    val targets = models.filter { it.routeKey in keys }
                                    if (targets.isEmpty()) {
                                        android.widget.Toast.makeText(
                                            context,
                                            localizeRuntimeText("组内没有可用模型"),
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        targets.forEach { viewModel.testModelSpeed(it) }
                                        android.widget.Toast.makeText(
                                            context,
                                            localizeRuntimeText("已开始测速 ${targets.size} 个模型"),
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                                // 清理失效成员：模型真被删了，routeKey 已经指向不存在的对象
                                onCleanInvalid = {
                                    val byKey = models.associateBy { it.routeKey }
                                    val valid = g.routeKeys.filter { byKey[it] != null }
                                    if (valid.size == g.routeKeys.size) {
                                        android.widget.Toast.makeText(
                                            context,
                                            localizeRuntimeText("没有失效成员"),
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    } else {
                                        com.qtwl.gateway.data.model.ModelGroupStore.upsert(
                                            g.copy(routeKeys = valid)
                                        )
                                        groupsVersion++
                                        android.widget.Toast.makeText(
                                            context,
                                            localizeRuntimeText(
                                                "已清理 ${g.routeKeys.size - valid.size} 个失效成员"
                                            ),
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        // 同步结果提示
            syncResult?.let { result ->
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (MessageMark.isOk(result))
                                Online.copy(alpha = 0.15f)
                            else if (MessageMark.isFail(result))
                                Error.copy(alpha = 0.15f)
                            else
                                Warning.copy(alpha = 0.15f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = localizeRuntimeText(MessageMark.strip(result)),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { viewModel.clearSyncResult() }) {
                                Text(tr("close"))
                            }
                        }
                    }
                }
            }

            // 批量测速按钮 + 手动添加模型按钮
            item {
                Column {
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val isBatchTesting by viewModel.batchTesting.collectAsState()
                        Button(
                            onClick = { viewModel.batchTestAllModels() },
                            enabled = !isBatchTesting,
                            modifier = Modifier.weight(1f)
                        ) {
                            if (isBatchTesting) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(localizedText("测速中...", "Speed testing..."))
                            } else {
                                Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(localizedText("🔍 批量测速(自动开启)", "🔍 Batch speed test (auto-enable)"))
                            }
                        }
                        // ★★ 手动添加模型按钮 ★★
                        OutlinedButton(
                            onClick = { showManualAddModel = true },
                            enabled = providers.isNotEmpty()
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(localizedText("✏️ 手动添加", "✏️ Add manually"))
                        }
                    }
                    // 🔇 错误自动关闭开关
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("🔇 错误自动关闭", style = MaterialTheme.typography.bodyMedium)
                        Spacer(modifier = Modifier.weight(1f))
                        val autoClose by viewModel.batchTestingAutoClose.collectAsState()
                        Switch(
                            checked = autoClose,
                            onCheckedChange = { viewModel.setBatchTestingAutoClose(it) }
                        )
                    }

                    // ★★ v3.19.0：批量探测模型最大输出长度 ★★
                    var probingMaxOutput by remember { mutableStateOf(false) }
                    val probeScope = rememberCoroutineScope()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                localizedText("探测最大输出", "Probe max output"),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                localizedText(
                                    "二分探测各模型真实最大输出 tokens，结果用于自动续写",
                                    "Binary-probe each model's real max output tokens, used by auto-continue"
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (probingMaxOutput) {
                            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            TextButton(
                                onClick = {
                                    probingMaxOutput = true
                                    probeScope.launch {
                                        try {
                                            val prober = com.qtwl.gateway.utils.ModelMaxOutputProber()
                                            val modelsToProbe = models.filter { it.isEnabled && it.providerId != 0L }
                                            for (m in modelsToProbe) {
                                                val prov = providers.find { it.id == m.providerId } ?: continue
                                                prober.probe(m.modelId, prov.resolvedBaseUrl, prov.apiKey, prov.chatPath)
                                            }
                                            android.widget.Toast.makeText(
                                                context,
                                                localizeRuntimeText("探测完成，共 ${modelsToProbe.size} 个模型"),
                                                android.widget.Toast.LENGTH_SHORT
                                            ).apply {
                                                // ★ 避免被底部玻璃导航盖住，偏上显示
                                                setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, 0, 400)
                                            }.show()
                                        } finally {
                                            probingMaxOutput = false
                                        }
                                    }
                                },
                                enabled = providers.isNotEmpty()
                            ) {
                                Text(localizedText("开始探测", "Start probe"))
                            }
                        }
                    }
                }
            }
// 按服务商分组显示模型
            groupedModels.forEach { (providerLabel, modelList) ->
                item {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "📌 $providerLabel",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
                items(modelList, key = { it.id }) { model ->
                    ModelCard(
                        model = model,
                        viewModel = viewModel,
                        selectMode = selectMode,
                        selected = selectedKeys[model.routeKey] == true,
                        onToggleSelect = { checked ->
                            selectedKeys[model.routeKey] = checked
                        }
                    )
                }
            }

            item {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // 编辑模型别名对话框
    editModelDialogModel?.let { model ->
        EditModelAliasDialog(
            model = model,
            viewModel = viewModel,
            onDismiss = { viewModel.hideEditModelAlias() }
        )
    }

    // ★★ 手动添加模型对话框 ★★
    if (showManualAddModel) {
        var selectedProviderId by remember { mutableStateOf(providers.firstOrNull()?.id ?: 0L) }
        var newModelId by remember { mutableStateOf("") }
        var newModelName by remember { mutableStateOf("") }
        var addResult by remember { mutableStateOf<String?>(null) }
        var providerExpanded by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showManualAddModel = false },
            title = { Text(localizedText("✏️ 手动添加模型", "✏️ Add model manually"), fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // 选择服务商
                    ExposedDropdownMenuBox(expanded = providerExpanded, onExpandedChange = { providerExpanded = it }) {
                        val selectedProvider = providers.find { it.id == selectedProviderId }
                        OutlinedTextField(
                            value = selectedProvider?.name ?: "",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text(localizedText("选择服务商", "Select provider")) },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = providerExpanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor(),
                            singleLine = true
                        )
                        ExposedDropdownMenu(expanded = providerExpanded, onDismissRequest = { providerExpanded = false }) {
                            providers.forEach { provider ->
                                DropdownMenuItem(
                                    text = { Text("P${provider.id} · ${provider.name}") },
                                    onClick = { selectedProviderId = provider.id; providerExpanded = false }
                                )
                            }
                        }
                    }

                    // 模型ID输入
                    OutlinedTextField(
                        value = newModelId,
                        onValueChange = { newModelId = it },
                        label = { Text(localizedText("模型ID", "Model ID")) },
                        placeholder = { Text("gpt-4o, deepseek-chat, ...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    // 显示名称（可选）
                    OutlinedTextField(
                        value = newModelName,
                        onValueChange = { newModelName = it },
                        label = { Text(localizedText("显示名称 (可选)", "Display name (optional)")) },
                        placeholder = { Text(newModelId.ifBlank { localizedText("留空则使用模型ID", "Leave empty to use model ID") }) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    // 结果提示
                    addResult?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall,
                            color = if (MessageMark.isOk(it)) Online else Error)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newModelId.isNotBlank()) {
                            viewModel.manualAddModel(selectedProviderId, newModelId.trim(), newModelName.trim()) { success, msg ->
                                addResult = msg
                                if (success) {
                                    newModelId = ""
                                    newModelName = ""
                                }
                            }
                        }
                    },
                    enabled = newModelId.isNotBlank()
                ) {
                    Text(localizedText("添加", "Add"))
                }
            },
            dismissButton = { TextButton(onClick = { showManualAddModel = false }) { Text(localizedText("关闭", "Close")) } }
        )
    }
    // ══════════════════════════════════════════════════════════════════
    // ★ v3.18.50 建组 / 编辑组对话框
    //
    // 与旧版的差别：
    //   · 支持**编辑态**：editingGroupName 非空时标题变「编辑模型组」，
    //     组名输入框锁定（改组名等于换 key，会让客户端配置失效，宁可让用户删了重建）。
    //   · 组名输入提到外层 groupNameInput，供「编辑」按钮预填。
    //   · 底部列出「组内模型」现在支持**就地移除**（点 × 直接取消勾选），
    //     不用回到长列表里翻找。
    //
    // 校验规则保持不变：
    //   · 组名不能空、不能与已有组重名（编辑时排除自身）
    //   · 组名不能等于已存在的模型别名 / 路由键 / 裸 modelId
    //   · 至少选 1 个模型
    // ══════════════════════════════════════════════════════════════════
    if (showGroupDialog) {
        val isEditing = editingGroupName.isNotBlank()
        val takenNames = remember(groupsVersion) {
            models.flatMap { listOf(it.customAlias.trim(), it.modelId, it.routeKey) }
                .filter { it.isNotBlank() }.toSet()
        }
        val trimmed = groupNameInput.trim()
        val error = when {
            trimmed.isEmpty() -> localizedText("请填写组名，例如 ai001", "Enter a group name, e.g. ai001")
            com.qtwl.gateway.data.model.ModelGroupStore.nameTaken(
                trimmed,
                excludeName = editingGroupName.ifBlank { null }
            ) -> localizedText("该组名已被占用", "Name already used by another group")
            // 编辑态下组名不变，无需再做「与模型撞名」的检查
            !isEditing && takenNames.contains(trimmed) ->
                localizedText("该名称与已有模型/别名冲突，请换一个", "Conflicts with an existing model or alias")
            else -> ""
        }
        val memberModels = models.filter { selectedKeys[it.routeKey] == true }
        AlertDialog(
            onDismissRequest = {
                showGroupDialog = false
                editingGroupName = ""
            },
            title = {
                Text(
                    if (isEditing) localizedText("编辑模型组 · $editingGroupName", "Edit group · $editingGroupName")
                    else localizedText("新建模型组", "New model group")
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = groupNameInput,
                        onValueChange = { if (!isEditing) groupNameInput = it },
                        label = { Text(localizedText("组名（调用时填这个）", "Group name (use as model)")) },
                        placeholder = { Text("ai001") },
                        singleLine = true,
                        readOnly = isEditing,
                        enabled = !isEditing,
                        isError = error.isNotEmpty() && trimmed.isNotEmpty(),
                        supportingText = {
                            Text(
                                if (error.isNotEmpty()) error
                                else if (isEditing) localizedText(
                                    "组名不可修改（改组名会让已接入的客户端配置失效）。如需换名请删除后重建。",
                                    "Name is locked (renaming breaks clients). Delete and recreate to rename."
                                )
                                else localizedText(
                                    "调用时 model=\"${trimmed.ifBlank { "ai001" }}\" 只在该组的 ${memberModels.size} 个模型里跑",
                                    "model=\"${trimmed.ifBlank { "ai001" }}\" will only use these ${memberModels.size} models"
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    // ── v3.18.51：成员选择器（全量模型 + 复选框）──────────────
                    //   用户原话：「点击编辑 还可以 多选啊 添加 或删掉单个模型」
                    //
                    //   旧实现的硬伤：对话框里只列「已选成员」，旁边写着「请在下方列表勾选」，
                    //   但对话框是模态的，下面那份模型列表被挡住了 —— 根本点不到。
                    //   等于「只能删不能加」，改成员只能删组重来。
                    //
                    //   新做法：对话框内自带全量模型清单，勾选即入组、取消即出组，
                    //   配搜索框 + 全选/清空，几十个模型也能几秒配完。
                    val dialogQuery = groupDialogQuery.trim()
                    val dialogModels = if (dialogQuery.isEmpty()) models
                    else models.filter {
                        it.displayName.contains(dialogQuery, true) ||
                            it.modelId.contains(dialogQuery, true) ||
                            it.customAlias.contains(dialogQuery, true) ||
                            it.routeKey.contains(dialogQuery, true)
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            localizedText(
                                "组内模型（${memberModels.size}/${models.size}）",
                                "Members (${memberModels.size}/${models.size})"
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = {
                                    // 只对「当前搜索结果」生效：全选不会误伤被筛掉的模型
                                    dialogModels.forEach { selectedKeys[it.routeKey] = true }
                                },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 8.dp, vertical = 0.dp
                                )
                            ) {
                                Text(localizedText("全选", "All"), style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(
                                onClick = { selectedKeys.clear() },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                    horizontal = 8.dp, vertical = 0.dp
                                )
                            ) {
                                Text(localizedText("清空", "None"), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    OutlinedTextField(
                        value = groupDialogQuery,
                        onValueChange = { groupDialogQuery = it },
                        placeholder = { Text(localizedText("搜索模型（别名 / 模型名 / 服务商）", "Search models")) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        trailingIcon = {
                            if (groupDialogQuery.isNotEmpty()) {
                                IconButton(onClick = { groupDialogQuery = "" }, modifier = Modifier.size(32.dp)) {
                                    Icon(Icons.Default.Clear, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    // 可勾选模型清单（组可能很大，限高滚动，避免对话框撑爆）
                    //   · 勾上 = 加入组，取消 = 移出组（单删就是这个动作）
                    //   · 已选成员排在最前，边勾边看得到自己挑了什么
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(1.dp)
                    ) {
                        if (dialogModels.isEmpty()) {
                            Text(
                                localizedText(
                                    "没有匹配的模型，请换个关键词",
                                    "No model matches, try another keyword"
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 8.dp)
                            )
                        }
                        dialogModels
                            .sortedByDescending { selectedKeys[it.routeKey] == true }
                            .forEach { m ->
                                val checked = selectedKeys[m.routeKey] == true
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { selectedKeys[m.routeKey] = !checked }
                                        .padding(vertical = 1.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { selectedKeys[m.routeKey] = it },
                                        modifier = Modifier.size(30.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            m.customAlias.ifBlank { m.displayName },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = if (checked) FontWeight.Bold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        // 副标题只在有别名/与显示名不同的时候才显示，省纵向空间
                                        if (m.customAlias.isNotBlank() && m.displayName != m.customAlias) {
                                            Text(
                                                m.modelId,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val keys = memberModels.map { it.routeKey }
                        if (trimmed.isNotEmpty() && keys.isNotEmpty() && error.isEmpty()) {
                            com.qtwl.gateway.data.model.ModelGroupStore.upsert(
                                com.qtwl.gateway.data.model.ModelGroup(
                                    name = trimmed,
                                    routeKeys = keys,
                                    enabled = true
                                )
                            )
                            groupsVersion++
                            selectMode = false
                            selectedKeys.clear()
                            showGroupDialog = false
                            val savedMsg = if (isEditing) "已更新模型组 $trimmed" else "已创建模型组 $trimmed"
                            editingGroupName = ""
                            android.widget.Toast.makeText(
                                context,
                                localizeRuntimeText(savedMsg),
                                android.widget.Toast.LENGTH_SHORT
                            ).apply {
                                setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, 0, 400)
                            }.show()
                        }
                    },
                    enabled = error.isEmpty() && selectedKeys.any { it.value }
                ) {
                    Text(if (isEditing) localizedText("保存修改", "Save") else localizedText("保存", "Save"))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showGroupDialog = false
                    // 从编辑态退出时清空预勾选，避免污染下一次新建
                    if (isEditing) {
                        editingGroupName = ""
                        groupNameInput = ""
                        selectedKeys.clear()
                    }
                }) { Text(localizedText("取消", "Cancel")) }
            }
        )
    }

    // ★ v3.18.50：删除组二次确认
    //   旧版点 Chip 即删，无任何提示也无从恢复。删除组是不可逆操作（组配置直接丢弃），
    //   必须让用户确认，并在对话框里明确「删了不影响模型本身，只是不再有这个组名可调」。
    pendingDeleteGroup?.let { g ->
        AlertDialog(
            onDismissRequest = { pendingDeleteGroup = null },
            title = { Text(localizedText("删除模型组", "Delete group")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        localizedText(
                            "确定删除模型组「${g.name}」吗？",
                            "Delete model group \"${g.name}\"?"
                        ),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        localizedText(
                            "· 该组包含 ${g.routeKeys.size} 个模型\n· 只删除这个组名，模型本身不受影响\n· 删除后调用 model=\"${g.name}\" 会返回 404\n· 此操作不可撤销",
                            "· Contains ${g.routeKeys.size} models\n· Only the group is removed; models stay intact\n· model=\"${g.name}\" will return 404 afterwards\n· This cannot be undone"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        com.qtwl.gateway.data.model.ModelGroupStore.remove(g.name)
                        groupsVersion++
                        pendingDeleteGroup = null
                        // 若删的正是正在编辑的组，退出编辑态
                        if (editingGroupName.equals(g.name, ignoreCase = true)) {
                            editingGroupName = ""
                            groupNameInput = ""
                            selectedKeys.clear()
                            showGroupDialog = false
                        }
                        android.widget.Toast.makeText(
                            context,
                            localizeRuntimeText("已删除模型组 ${g.name}"),
                            android.widget.Toast.LENGTH_SHORT
                        ).apply {
                            setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL, 0, 400)
                        }.show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Error)
                ) {
                    Text(localizedText("删除", "Delete"))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteGroup = null }) {
                    Text(localizedText("取消", "Cancel"))
                }
            }
        )
    }
}
/**
 * ★ v3.18.50 新增：模型组列表行（可展开）
 *
 * 用户要的形态：「点击展开 有哪些模型，然后后面有删除和编辑按钮」
 *
 * 交互设计：
 *   · 整行（标题区）可点击 → 展开/收起成员列表，右侧箭头跟着转
 *   · 右侧常驻「编辑」「删除」两个图标按钮，不藏在滑动菜单里
 *     （手机上一堆手势已经够多，明面上的按钮最不容易误操作）
 *   · 展开后每个成员显示：名称 + 实时状态（在线/离线/待测）+ 延迟
 *     数据直接从首页排行榜的 pipelineStatus 取，不额外发请求
 *
 * 为什么成员状态要显示：
 *   用户点开组最想知道的其实是「这个组现在能不能用」。
 *   如果只列名字，他还得自己回排行榜一个个对照。
 */
@Composable
private fun ModelGroupRow(
    group: com.qtwl.gateway.data.model.ModelGroup,
    models: List<com.qtwl.gateway.data.model.AiModel>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: () -> Unit = {},
    onTestGroup: () -> Unit = {},
    onCleanInvalid: () -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    // 组内成员解析：routeKeys → 实际模型对象（找不到说明模型被删了，标记为「已失效」）
    val members = remember(group.routeKeys, models) {
        val byKey = models.associateBy { it.routeKey }
        group.routeKeys.map { key -> key to byKey[key] }
    }
    val effectiveCount = members.count { it.second != null }
    // ⚠️ Canvas 的 draw lambda 不是 @Composable 上下文，不能在里面读 MaterialTheme，
    //   必须在组合期先取色存到局部变量（否则报 "Composable invocations can only happen
    //   from the context of a @Composable function"）。
    val dotColor = when {
        !group.enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        effectiveCount > 0 -> Online
        else -> Error
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column {
            // ── 标题行 ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 状态点：有效成员数 > 0 才有意义
                Canvas(modifier = Modifier.size(8.dp)) {
                    drawCircle(color = dotColor)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        group.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = buildString {
                            append(
                                localizedText(
                                    "$effectiveCount 个模型",
                                    "$effectiveCount models"
                                )
                            )
                            if (effectiveCount < group.routeKeys.size) {
                                append(
                                    localizedText(
                                        " · ${group.routeKeys.size - effectiveCount} 个已失效",
                                        " · ${group.routeKeys.size - effectiveCount} invalid"
                                    )
                                )
                            }
                            if (!group.enabled) append(localizedText(" · 已禁用", " · off"))
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (effectiveCount == 0) Error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                // ★ v3.18.51：启用开关（数据模型有 enabled 字段，此前没有 UI 入口）
                //   用 Switch 而不是图标：开关一眼就知道是「通/断」，不需要试。
                //   放在编辑/删除前面，避免误触删除。
                Switch(
                    checked = group.enabled,
                    onCheckedChange = { onToggleEnabled() },
                    modifier = Modifier
                        .scale(0.7f)
                        .size(36.dp)
                )
                // 编辑
                IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = localizedText("编辑模型组", "Edit group"),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                // 删除
                IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = localizedText("删除模型组", "Delete group"),
                        tint = Error,
                        modifier = Modifier.size(18.dp)
                    )
                }
                // 展开箭头
                Icon(
                    imageVector = AppIcons.get(if (expanded) "expand_less" else "expand_more"),
                    contentDescription = if (expanded) localizedText("收起", "Collapse") else localizedText("展开", "Expand"),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
            }

            // ── 展开区：成员列表 ──
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                // ★ v3.18.51：组级批量操作
                //   有了这两个按钮，「组能不能用」就不用挨个去排行榜看了：
                //   · 测这一组 —— 只测组成员，不惊动全站几百个模型
                //   · 清失效   —— 模型被删后残留的孤儿 routeKey 一键抹掉，
                //                 否则「5 个模型 · 2 个已失效」会一直挂着
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 28.dp, end = 8.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    TextButton(
                        onClick = onTestGroup,
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 10.dp, vertical = 0.dp
                        )
                    ) {
                        Text(
                            localizedText("⚡ 测这一组", "⚡ Test group"),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    if (effectiveCount < group.routeKeys.size) {
                        TextButton(
                            onClick = onCleanInvalid,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 10.dp, vertical = 0.dp
                            )
                        ) {
                            Text(
                                localizedText(
                                    "🧹 清失效(${group.routeKeys.size - effectiveCount})",
                                    "🧹 Clean (${group.routeKeys.size - effectiveCount})"
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = Error
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 28.dp, end = 12.dp, top = 6.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    // 成员状态取自首页排行榜（同一份 pipelineStatus，零额外请求）
                    val statusMap = remember {
                        // 注意：这里不做 collectAsState，避免每个组各订阅一次；
                        // 用当前快照即可（每次 recomposition 都会重新读，够实时）
                        com.qtwl.gateway.ui.viewmodel._pipelineStatus.value.associateBy { it.selectionKey }
                    }
                    members.forEach { (key, model) ->
                        if (model == null) {
                            Text(
                                "· ${com.qtwl.gateway.data.model.ModelRouteKey.modelIdOf(key)}" +
                                    localizedText("（模型已删除）", " (deleted)"),
                                style = MaterialTheme.typography.labelSmall,
                                color = Error.copy(alpha = 0.7f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        } else {
                            val item = statusMap[key]
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "· ${model.customAlias.ifBlank { model.displayName }}",
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                // 状态标记
                                val (label, color) = when {
                                    item == null -> localizedText("待测", "Pending") to
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    PipelineStatusMark.isOk(item.status) -> localizedText("在线", "Online") to Online
                                    PipelineStatusMark.isFail(item.status) -> localizedText("离线", "Offline") to Error
                                    else -> localizedText("待测", "Pending") to
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                }
                                // 延迟：有实测指标才显示
                                if (item != null && item.ttftMs > 0L) {
                                    Text(
                                        "${item.ttftMs}ms",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                }
                                Surface(
                                    color = color.copy(alpha = 0.15f),
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = color,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * ★ v3.18.50 新增：单个测速指标小胶囊
 *
 * 用法：MetricChip("⚡", "320ms", "首字延迟")
 *
 * 为什么做组件而不是直接 Text：
 *   首页排行榜每行要显示 3～4 个指标（TTFT/TPS/总耗时/抖动），
 *   直接排 Text 会挤成一长条、小屏上互相压字。
 *   做成固定视觉权重的小胶囊后，指标之间有明确边界，扫一眼就能对比。
 */
@Composable
private fun MetricChip(icon: String, value: String, label: String) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "$icon $value",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ModelCard(
    model: AiModel,
    viewModel: GatewayViewModel,
    selectMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelect: ((Boolean) -> Unit)? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = when {
                selectMode && selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                model.isEnabled -> MaterialTheme.colorScheme.surface
                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
            }
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // 第一行：模型名称 + ID
            Row(verticalAlignment = Alignment.CenterVertically) {
                // ★ v3.18.48：多选模式下的勾选框（建组用）。
                // 只在 selectMode 出现，平时不占位，不影响原有手感。
                if (selectMode) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onToggleSelect?.invoke(it) }
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = localizeGeneratedName(model.displayName),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (!model.isEnabled) {
                            Spacer(modifier = Modifier.width(6.dp))
                            Surface(
                                color = Error.copy(alpha = 0.15f),
                                shape = MaterialTheme.shapes.small
                            ) {
                                Text(
                                    text = localizedText("已禁用", "Disabled"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Error,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = "ID: ${model.modelId}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // 第二行：操作按钮
            if (model.modelId == "qtai-sj") {
                Spacer(modifier = Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val qtaiSjEnabled by viewModel.qtaiSjEnabled.collectAsState()
                    val brainModelId = com.qtwl.gateway.service.GatewayForegroundService.getQtaiSjBrain()
                    var showBrainPicker by remember { mutableStateOf(false) }
                    Switch(checked = qtaiSjEnabled, onCheckedChange = { viewModel.toggleQtaiSj() })
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { showBrainPicker = true }) {
                        Text(if (brainModelId.isNotBlank()) "🧠 ${ModelRouteKey.display(brainModelId)}" else localizedText("🧠绑定", "🧠 Bind"), style = MaterialTheme.typography.labelSmall)
                    }
                    if (showBrainPicker) {
                        val enabledModels by viewModel.enabledModels.collectAsState()
                        AlertDialog(
                            onDismissRequest = { showBrainPicker = false },
                            title = { Text(tr("select_brain")) },
                            text = { LazyColumn(modifier = Modifier.heightIn(max = 300.dp)) {
                                item { TextButton(onClick = { com.qtwl.gateway.service.GatewayForegroundService.saveQtaiSjBrain(""); showBrainPicker = false }) { Text(tr("clear_brain")) } }
                                items(enabledModels) { m ->
                                    val isSelected = m.routeKey == brainModelId
                                    Row(modifier = Modifier.fillMaxWidth().clickable {
                                        com.qtwl.gateway.service.GatewayForegroundService.saveQtaiSjBrain(m.routeKey); showBrainPicker = false
                                    }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        RadioButton(selected = isSelected, onClick = {
                                            com.qtwl.gateway.service.GatewayForegroundService.saveQtaiSjBrain(m.routeKey); showBrainPicker = false
                                        })
                                        Spacer(Modifier.width(8.dp))
                                        Text("P${m.providerId}·${m.modelId}", fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal)
                                    }
                                }
                            } },
                            confirmButton = { TextButton(onClick = { showBrainPicker = false }) { Text(tr("close")) } }
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(4.dp))
                // ★ v3.18.55 模型卡片也用「⋮」菜单收起操作，避免一排按钮 + 文字
                //   （测速/别名/删除/代理/开关）把模型名挤没。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(modifier = Modifier.weight(1f))
                    Box {
                        var mOpen by remember { mutableStateOf(false) }
                        IconButton(onClick = { mOpen = true }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = localizedText("更多操作", "More"),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        DropdownMenu(expanded = mOpen, onDismissRequest = { mOpen = false }) {
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp)) },
                                text = { Text(localizedText("测速", "Test")) },
                                onClick = { mOpen = false; viewModel.testModelSpeed(model) }
                            )
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Default.Edit, null, Modifier.size(18.dp)) },
                                text = { Text(localizedText("编辑别名", "Edit alias")) },
                                onClick = { mOpen = false; viewModel.showEditModelAlias(model) }
                            )
                            DropdownMenuItem(
                                leadingIcon = { Icon(Icons.Default.Delete, null, Modifier.size(18.dp), tint = Error) },
                                text = { Text(localizedText("删除", "Delete"), color = Error) },
                                onClick = { mOpen = false; viewModel.deleteModel(model) }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                leadingIcon = { Text(if (model.useProxy) "🔄" else "🔗", Modifier.size(18.dp)) },
                                text = {
                                    Text(
                                        if (model.useProxy) localizedText("走代理（点此改直连）", "Proxy (tap → direct)")
                                        else localizedText("直连（点此改走代理）", "Direct (tap → proxy)")
                                    )
                                },
                                onClick = { mOpen = false; viewModel.toggleModelProxy(model) }
                            )
                        }
                    }
                    Switch(checked = model.isEnabled, onCheckedChange = { viewModel.toggleModelEnabled(model) }, modifier = Modifier.height(24.dp))
                }
            }
        }
    }
}

// ============================================================
// 编辑模型别名对话框
// ============================================================
@Composable
private fun EditModelAliasDialog(
    model: AiModel,
    viewModel: GatewayViewModel,
    onDismiss: () -> Unit
) {
    var aliasText by remember { mutableStateOf(model.customAlias) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedText("编辑模型别名", "Edit model alias")) },
        text = {
            Column {
                Text(
                    text = localizedText("模型: ", "Model: ") + model.displayName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = aliasText,
                    onValueChange = { aliasText = it },
                    label = { Text(localizedText("自定义别名", "Custom alias")) },
                    placeholder = { Text(localizedText("输入别名（留空则使用默认名称）", "Enter an alias (leave empty to use default name)")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    viewModel.saveModelAlias(model, aliasText)
                    onDismiss()
                }
            ) {
                Text(tr("save"))
            }
        },
        dismissButton = {
            TextButton(onClick = {
                viewModel.hideEditModelAlias()
                onDismiss()
            }) {
                Text(tr("cancel"))
            }
        }
    )
}