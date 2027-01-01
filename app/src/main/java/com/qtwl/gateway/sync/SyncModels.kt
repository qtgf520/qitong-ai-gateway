package com.qtwl.gateway.sync

import kotlinx.serialization.Serializable

/**
 * 多设备远程同步 —— 数据模型
 *
 * 设计目标（对应需求）：
 *   1. 两台（或多台）手机绑定同一个远程目录，数据自动实时同步
 *   2. 删除操作必须其他设备同意，否则远程数据禁止删除
 *   3. 远程目录里维护一份人类可读的设备台账 txt，记录几台设备、谁进谁出、谁换过设备
 *
 * 远程目录结构（所有设备共用同一个远端路径，例如 /qitong-sync/）：
 *
 *   sync/
 *   ├── device.txt                ← 人类可读设备台账（纯文本，随时可 cat）
 *   ├── state/
 *   │   ├── <deviceId>.json       ← 每台设备的最新数据快照（自己写自己那份，别人只读）
 *   │   └── ...
 *   ├── events/
 *   │   ├── <timestamp>_<dev>.json ← 事件流（新增/修改/删除申请/删除批准/删除拒绝）
 *   │   └── ...
 *   └── meta/
 *       └── pending_deletes.json  ← 待审批的删除清单（谁申请删什么、谁已经同意）
 */
object SyncConst {
    /** 远程同步根目录名（相对用户填的远端路径） */
    const val ROOT = "sync"
    const val DIR_STATE = "state"
    const val DIR_EVENTS = "events"
    const val DIR_META = "meta"
    const val FILE_DEVICE_TXT = "device.txt"
    const val FILE_PENDING_DELETES = "pending_deletes.json"

    /** 同步的数据域（可按需扩展） */
    val SYNC_DOMAINS = listOf("providers", "models", "settings", "keys", "routing")
}

/** 同步协议类型 */
enum class SyncProtocol(val label: String) {
    FTP("FTP"),
    SFTP("SFTP"),
    WEBDAV("WebDAV");

    companion object {
        fun fromName(n: String?): SyncProtocol =
            entries.firstOrNull { it.name.equals(n, ignoreCase = true) } ?: WEBDAV
    }
}

/**
 * 一条远程同步通道的配置。
 * 用户可添加多条（例如家里 NAS 走 WebDAV、办公室服务器走 SFTP），
 * 可勾选哪条启用、哪条做主推送、哪条做接收。
 */
@Serializable
data class SyncChannel(
    val id: String = "",
    val name: String = "",
    val protocol: String = SyncProtocol.WEBDAV.name,

    val host: String = "",
    val port: Int = 0,                 // 0 = 用协议默认端口
    val username: String = "",
    val password: String = "",
    /** 远端根路径，例如 /qitong-sync 或 /home/qitong/backup */
    val basePath: String = "",

    /** SFTP 私钥（可选，留空则用密码） */
    val privateKey: String = "",
    val privateKeyPassphrase: String = "",

    /** 是否启用这条通道 */
    val enabled: Boolean = true,
    /** 是否作为推送目标（本机数据写出去） */
    val pushEnabled: Boolean = true,
    /** 是否作为接收源（别人数据拉进来） */
    val pullEnabled: Boolean = true,
    // ★★★ v3.18.40 接收细粒度开关（用户可选只接收服务商/只接收模型/只接收配置）★★★
    /** 接收服务商 */
    val pullProviders: Boolean = true,
    /** 接收模型 */
    val pullModels: Boolean = true,
    /** 接收配置项 */
    val pullSettings: Boolean = true,
    /** 是否作为「同一目录」互斥锁（同一目录只能有一条主通道生效，避免自身互相覆盖） */
    val primary: Boolean = false,

    val lastSyncAt: Long = 0L,
    val lastResult: String = ""
) {
    fun effectivePort(): Int = if (port > 0) port else when (SyncProtocol.fromName(protocol)) {
        SyncProtocol.FTP -> 21
        SyncProtocol.SFTP -> 22
        SyncProtocol.WEBDAV -> 80
    }

    fun summary(): String = buildString {
        append(SyncProtocol.fromName(protocol).label)
        append("://")
        if (username.isNotBlank()) { append(username); append("@") }
        append(host.ifBlank { "?" })
        val p = effectivePort()
        if (p > 0) { append(":"); append(p) }
        if (basePath.isNotBlank()) { append(basePath) }
    }
}

/** 本机身份（首次启动生成并持久化，用于区分设备） */
@Serializable
data class DeviceIdentity(
    val deviceId: String = "",
    /** 人类可读名，默认取机型，可手改 */
    val deviceName: String = "",
    val model: String = "",
    val brand: String = "",
    val androidVersion: String = "",
    val firstSeenAt: Long = 0L,
    /**
     * ★ v3.18.53 本机硬件指纹（机型|ANDROID_ID）。
     * 用来识别「deviceId 被搬家/互传复制到了另一台手机」的情况：
     * 一旦本机指纹与落盘身份不一致，自动重新生成本机 deviceId，
     * 否则两台设备会抢写同一个 state/<deviceId>.json 且互相过滤 → 上传成功但永远拉不到。
     */
    val fingerprint: String = ""
)

/** 操作类型 */
object SyncOp {
    const val UPSERT = "upsert"
    const val DELETE_REQUEST = "delete_request"
    const val DELETE_APPROVE = "delete_approve"
    const val DELETE_REJECT = "delete_reject"
    const val DEVICE_JOIN = "device_join"
    const val DEVICE_LEAVE = "device_leave"
}

/** 远程事件（append-only 日志），任何设备读完不删，只按 seq 推进 */
@Serializable
data class SyncEvent(
    val id: String = "",              // 全局唯一：<deviceId>-<ts>-<rand>
    val ts: Long = 0L,
    val deviceId: String = "",
    val deviceName: String = "",
    val domain: String = "",          // providers / models / settings / keys / routing
    /** upsert / delete_request / delete_approve / delete_reject / device_join / device_leave */
    val op: String = "",
    /** 目标对象的稳定键，例如 provider 的 "p:3"、model 的 "m:3:gpt-4o" */
    val targetKey: String = "",
    /** upsert 时的对象 JSON；delete_* 里可空 */
    val payloadJson: String = "",
    /** 关联的删除申请 id（approve/reject 用） */
    val requestId: String = "",
    val note: String = ""
)

/** 一条删除申请 */
@Serializable
data class DeleteRequest(
    val id: String = "",
    val createdAt: Long = 0L,
    val domain: String = "",
    val targetKey: String = "",
    val targetLabel: String = "",     // 人类可读，例如 "P3 · 某服务商"
    val requestedByDeviceId: String = "",
    val requestedByDeviceName: String = "",
    val reason: String = "",
    /** 已同意的设备 id */
    val approvedBy: List<String> = emptyList(),
    /** 已拒绝的设备 id */
    val rejectedBy: List<String> = emptyList(),
    /** 申请时需要征求同意的其他设备（快照，避免后续设备变动影响判定） */
    val requiredApprovers: List<String> = emptyList(),
    val status: String = "pending"    // pending / approved / rejected / cancelled
) {
    /** 是否已满足删除条件：所有要求同意的设备都同意了 */
    fun isApproved(): Boolean =
        requiredApprovers.isNotEmpty() && requiredApprovers.all { it in approvedBy }

    fun isRejected(): Boolean = rejectedBy.isNotEmpty()
}

/** pending_deletes.json 的内容 */
@Serializable
data class PendingDeletes(
    val version: Int = 1,
    val requests: List<DeleteRequest> = emptyList()
)

/** 单台设备的最新数据快照（state/<deviceId>.json） */
@Serializable
data class DeviceSnapshot(
    val deviceId: String = "",
    val deviceName: String = "",
    val updatedAt: Long = 0L,
    /** domain -> (targetKey -> payloadJson) */
    val domains: Map<String, Map<String, String>> = emptyMap()
)

/** 同步结果 */
data class SyncResult(
    val ok: Boolean,
    val pushed: Int = 0,
    val pulled: Int = 0,
    val conflicts: Int = 0,
    val message: String = "",
    val devicesOnline: Int = 0
)
