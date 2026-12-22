package com.qtwl.gateway.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import com.qtwl.gateway.remote.RemoteSite

/**
 * 线上网关「网页管理」入口（v3.18.48 起改为独立 Activity）
 *
 * ── 演进与最终结论 ────────────────────────────────────────────────
 *  v3.18.42~44：怀疑 Compose 树重建 / 尺寸抖动，数次改法仍闪。
 *  v3.18.45   ：改判为宿主层毛玻璃（layerBackdrop 逐帧采样）拖累 WebView，
 *               把整页塞进 android.app.Dialog 并把底层 View 设 INVISIBLE。
 *               用户实测：**依然爆闪**。
 *  v3.18.48   ：定位到 Dialog 本身。它是 floating window，配 MATCH_PARENT +
 *               FLAG_LAYOUT_NO_LIMITS 后尺寸由系统反复协商，任何内容变化
 *               （进度条显隐、软键盘、滚动条）都会触发窗口重定位 → 窗口级重绘 → 爆闪。
 *               这是 Dialog 的固有特性，改布局只能减轻。
 *
 *  最终解法：WebView 交给独立的 RemoteWebActivity（全屏非浮动窗口），
 *  本 Composable 只负责「启动它」这一个动作，不再承载任何页面内容。
 *
 * 为什么这里用 LaunchedEffect 启动、并且立刻回调 onBack：
 *  · 页面切换由 Activity 接管后，Compose 侧的「网页管理页」不该继续存在，
 *    否则它会和 Activity 同时显示（用户会看到两层）。
 *  · 立刻 onBack() 让上层把 webSite 置 null，组合立即退出，无残留。
 */
@Composable
fun RemoteWebAdminScreen(
    site: RemoteSite,
    onBack: () -> Unit
) {
    val ctx = LocalContext.current
    val currentOnBack by rememberUpdatedState(onBack)

    LaunchedEffect(site.id) {
        val base = site.normalizedBase()
        if (base.isNotBlank()) {
            runCatching {
                ctx.startActivity(
                    RemoteWebActivity.intentOf(
                        ctx = ctx,
                        baseUrl = base,
                        name = site.name.ifBlank { base },
                        token = site.token,
                        user = site.displayName.ifBlank { site.username },
                        role = site.role
                    )
                )
            }
        }
        // 启动后立刻退出这一屏，让主界面回到正常状态
        currentOnBack()
    }
}