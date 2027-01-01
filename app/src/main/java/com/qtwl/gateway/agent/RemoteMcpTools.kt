package com.qtwl.gateway.agent

import com.qtwl.gateway.remote.RemoteClient
import com.qtwl.gateway.remote.RemoteMcpClient
import com.qtwl.gateway.remote.RemoteSite

/**
 * ★ v3.18.52 线上网关 MCP 工具（给云端模型用）
 *
 * 与 utils/AgentTools 里的 remote_mcp（本地模型用）是同一套设计的两面：
 * 都只暴露「一个工具 + 两个动作」，而不是把线上 38+ 个能力逐条铺开。
 *
 * 原因：
 *   · 线上能力会持续增加，逐个硬编码 = 永远追不上
 *   · 工具列表越长，模型选错/瞎编的概率越高
 *   · 两步式（先 list 再 call）让模型自己先看清有什么再动手，准确率高很多
 *
 * 站点选择：不指定 site 时用第一个已登录站点。
 */
object RemoteMcpTools {

    fun all(): List<AgentTool> = listOf(remoteMcpTool())

    private fun remoteMcpTool() = AgentTool(
        name = "remote_mcp",
        description = "操控线上 Docker 版网关。action=list 查看线上有哪些能力（模型/测速/用量/工单/终端等）；" +
            "action=call 执行某个能力，需 name=能力名，args=参数（k=v 逗号分隔）。",
        parameters = listOf(
            ToolParam(
                name = "action",
                type = "string",
                description = "list=列出线上全部能力；call=调用某个能力"
            ),
            ToolParam(
                name = "name",
                type = "string",
                description = "action=call 时的能力名（如 gateway_status / speed_ranking）",
                required = false
            ),
            ToolParam(
                name = "args",
                type = "string",
                description = "可选，参数串，形如 kb_ids=3,query=报销",
                required = false
            ),
            ToolParam(
                name = "site",
                type = "string",
                description = "可选，站点名（不填用第一个已登录站点）",
                required = false
            )
        )
    ) { args ->
        try {
            val client = RemoteMcpClient()
            val rc = RemoteClient()
            val sites = rc.loadSites()
            if (sites.isEmpty()) {
                return@AgentTool ToolResult.fail("还没有添加线上站点。请到「设置 → 远程站点」添加并登录。")
            }
            val siteRaw = args["site"].orEmpty().trim()
            val site: RemoteSite = if (siteRaw.isNotBlank()) {
                sites.firstOrNull { it.name.contains(siteRaw) || it.normalizedBase().contains(siteRaw) }
                    ?: return@AgentTool ToolResult.fail(
                        "找不到站点「$siteRaw」。可用：" +
                            sites.joinToString("、") { it.name.ifBlank { it.normalizedBase() } }
                    )
            } else {
                sites.firstOrNull { it.token.isNotBlank() }
                    ?: return@AgentTool ToolResult.fail("没有已登录的站点，请先到「设置 → 远程站点」登录。")
            }
            val action = args["action"].orEmpty().trim().lowercase()
            if (action == "list" || action.isBlank()) {
                val r = client.listTools(site)
                return@AgentTool r.fold(
                    onSuccess = { list ->
                        if (list.isEmpty()) {
                            ToolResult.fail("线上未返回任何能力（可能是授权码申请失败，或 MCP 已被管理员关闭）")
                        } else {
                            ToolResult.ok(
                                "线上共 ${list.size} 个能力：\n" + list.joinToString("\n") { t ->
                                    val tag = if (t.readOnly) "[只读]" else "[可写]"
                                    "$tag ${t.name} — ${t.description.take(50)}"
                                }
                            )
                        }
                    },
                    onFailure = { ToolResult.fail(it.message ?: "拉取能力清单失败") }
                )
            }
            if (action != "call") {
                return@AgentTool ToolResult.fail("action 只能是 list 或 call（收到：$action）")
            }
            val name = args["name"].orEmpty().trim()
            if (name.isBlank()) {
                return@AgentTool ToolResult.fail("action=call 时必须提供 name（能力名）")
            }
            val argMap = mutableMapOf<String, String>()
            args["args"].orEmpty().split(",").forEach { seg ->
                val k = seg.substringBefore("=").trim()
                val v = seg.substringAfter("=", "").trim()
                if (k.isNotBlank() && v.isNotBlank()) argMap[k] = v
            }
            val r = client.callTool(site, name, argMap)
            if (r.ok) ToolResult.ok(r.text) else ToolResult.fail(r.error.ifBlank { "调用失败" })
        } catch (e: Throwable) {
            ToolResult.fail(e.message ?: e.javaClass.simpleName)
        }
    }
}
