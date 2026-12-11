package com.qtwl.gateway.sync

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * 远程文件系统抽象 —— FTP / SFTP / WebDAV 三套实现，同一套接口。
 *
 * 为什么自己写而不引第三方库：
 *   · 本项目在 aarch64 proot 环境编译，多引一个库就多一份依赖风险
 *   · FTP 用 sun.net.ftp 在 Android 上不可用，但 Apache commons-net 体积大且和 okhttp 无关
 *     这里用最轻的「FTP 命令流手写」实现，只覆盖同步需要的 6 个操作
 *   · SFTP 直接复用项目已有的 JSch（utils/SshTunnel.kt 已在用，零新增依赖）
 *   · WebDAV 直接用已有的 OkHttp，标准 PUT/GET/DELETE/MKCOL/PROPFIND
 */
interface RemoteFs {
    /** 连通性测试（不抛异常，返回 null 表示成功，否则返回错误信息） */
    fun test(): String?

    /** 确保某个相对目录存在（逐级创建） */
    fun ensureDir(relPath: String): Boolean

    /** 写文件（自动覆盖） */
    fun writeFile(relPath: String, data: ByteArray): Boolean

    /** 读文件；不存在返回 null */
    fun readFile(relPath: String): ByteArray?

    /** 删除文件（不存在视为成功） */
    fun deleteFile(relPath: String): Boolean

    /** 列目录下的文件名（不存在返回空表） */
    fun listFiles(relPath: String): List<String>

    fun close()
}

// ============================================================
// WebDAV
// ============================================================
class WebDavFs(private val ch: SyncChannel) : RemoteFs {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun base(): String {
        var scheme = "http"
        // 用户可能自己写了 scheme 在 host 里
        var host = ch.host.trim()
        if (host.startsWith("https://")) { scheme = "https"; host = host.removePrefix("https://") }
        else if (host.startsWith("http://")) { scheme = "http"; host = host.removePrefix("http://") }
        host = host.trimEnd('/')
        val port = ch.effectivePort()
        val portPart = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443) || port <= 0) "" else ":$port"
        val path = ch.basePath.trim().trimEnd('/')
        return "$scheme://$host$portPart$path"
    }

    private fun url(relPath: String): String {
        val p = relPath.trim('/')
        return if (p.isEmpty()) base() + "/" else base() + "/" + p
    }

    private fun reqBuilder(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        if (ch.username.isNotBlank()) {
            b.header("Authorization", Credentials.basic(ch.username, ch.password))
        }
        return b
    }

    private fun exec(req: Request): Pair<Int, ByteArray?>? = try {
        client.newCall(req).execute().use { r ->
            r.code to (if (r.isSuccessful) r.body?.bytes() else null)
        }
    } catch (_: Exception) { null }

    override fun test(): String? {
        val r = exec(reqBuilder(url("")).get().build()) ?: return "连接失败：无法访问 ${base()}"
        val code = r.first
        return when {
            code in 200..299 -> null
            code == 401 || code == 403 -> "认证失败（$code），请检查用户名/密码"
            code == 404 -> "路径不存在（404）：${base()}，请确认 WebDAV 根路径"
            else -> "WebDAV 返回 $code"
        }
    }

    override fun ensureDir(relPath: String): Boolean {
        var acc = ""
        for (seg in relPath.trim('/').split('/').filter { it.isNotBlank() }) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            val u = url(acc)
            val r = exec(reqBuilder(u).method("MKCOL", ByteArray(0).toRequestBody(null)).build())
            // 201 创建成功 / 405 已存在 都算成功
            if (r == null) return false
            if (r.first !in 200..299 && r.first != 405) return false
        }
        return true
    }

    override fun writeFile(relPath: String, data: ByteArray): Boolean {
        val parent = relPath.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) ensureDir(parent)
        val r = exec(
            reqBuilder(url(relPath))
                .put(data.toRequestBody("application/octet-stream".toMediaType()))
                .build()
        ) ?: return false
        return r.first in 200..299
    }

    override fun readFile(relPath: String): ByteArray? {
        val r = exec(reqBuilder(url(relPath)).get().build()) ?: return null
        return if (r.first in 200..299) r.second else null
    }

    override fun deleteFile(relPath: String): Boolean {
        val r = exec(reqBuilder(url(relPath)).delete().build()) ?: return false
        return r.first in 200..299 || r.first == 404
    }

    override fun listFiles(relPath: String): List<String> {
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
        val r = exec(
            reqBuilder(url(relPath))
                .method("PROPFIND", body.toRequestBody("application/xml".toMediaType()))
                .header("Depth", "1")
                .build()
        ) ?: return emptyList()
        val text = r.second?.toString(Charsets.UTF_8) ?: return emptyList()
        // 极简解析：抓 <d:href>...</d:href>（也兼容 <D:href> 与无前缀）
        val out = mutableListOf<String>()
        val regex = Regex("<[a-zA-Z]*:?href>([^<]+)</[a-zA-Z]*:?href>", RegexOption.IGNORE_CASE)
        for (m in regex.findAll(text)) {
            val href = m.groupValues[1].trimEnd('/')
            val name = href.substringAfterLast('/')
            if (name.isNotBlank()) out.add(name)
        }
        return out.distinct()
    }

    override fun close() { /* OkHttp 共享连接池，无需显式关闭 */ }
}

// ============================================================
// SFTP（JSch）
// ============================================================
class SftpFs(private val ch: SyncChannel) : RemoteFs {

    private var session: Session? = null
    private var sftp: ChannelSftp? = null
    private var lastError: String = ""

    private fun connect(): ChannelSftp? {
        sftp?.let { if (it.isConnected) return it }
        return try {
            val jsch = JSch()
            if (ch.privateKey.isNotBlank()) {
                val keyBytes = ch.privateKey.toByteArray(Charsets.UTF_8)
                jsch.addIdentity("qt-sync-key", keyBytes, null,
                    ch.privateKeyPassphrase.ifBlank { null }?.toByteArray(Charsets.UTF_8))
            }
            val s = jsch.getSession(ch.username, ch.host, ch.effectivePort())
            if (ch.privateKey.isBlank()) s.setPassword(ch.password)
            s.setConfig(Properties().apply {
                put("StrictHostKeyChecking", "no")
                put("PreferredAuthentications", "publickey,password,keyboard-interactive")
            })
            s.timeout = 20000
            s.connect(20000)
            val c = s.openChannel("sftp") as ChannelSftp
            c.connect(20000)
            session = s
            sftp = c
            c
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    private fun abs(relPath: String): String {
        val base = ch.basePath.trim().trimEnd('/')
        val p = relPath.trim('/')
        return if (base.isEmpty()) "/$p" else "$base/${p}"
    }

    override fun test(): String? {
        val c = connect() ?: return "连接失败：$lastError"
        return try {
            c.stat(abs(""))
            null
        } catch (_: Exception) {
            // 根路径可能不存在，尝试创建
            try { c.mkdir(abs("")); null } catch (_: Exception) { "远端路径不可用：${abs("")}" }
        }
    }

    override fun ensureDir(relPath: String): Boolean {
        val c = connect() ?: return false
        val target = abs(relPath)
        var acc = ""
        for (seg in target.trim('/').split('/').filter { it.isNotBlank() }) {
            acc = "$acc/$seg"
            try { c.stat(acc) } catch (_: Exception) {
                try { c.mkdir(acc) } catch (_: Exception) { return false }
            }
        }
        return true
    }

    override fun writeFile(relPath: String, data: ByteArray): Boolean {
        val c = connect() ?: return false
        val parent = relPath.substringBeforeLast('/', "")
        if (parent.isNotEmpty() && !ensureDir(parent)) return false
        return try {
            ByteArrayInputStream(data).use { c.put(it, abs(relPath), ChannelSftp.OVERWRITE) }
            true
        } catch (_: Exception) { false }
    }

    override fun readFile(relPath: String): ByteArray? {
        val c = connect() ?: return null
        return try {
            c.get(abs(relPath)).use { it.readBytes() }
        } catch (_: Exception) { null }
    }

    override fun deleteFile(relPath: String): Boolean {
        val c = connect() ?: return false
        return try { c.rm(abs(relPath)); true } catch (_: Exception) { true }
    }

    override fun listFiles(relPath: String): List<String> {
        val c = connect() ?: return emptyList()
        return try {
            val out = mutableListOf<String>()
            @Suppress("UNCHECKED_CAST")
            val vec = c.ls(abs(relPath)) as java.util.Vector<ChannelSftp.LsEntry>
            for (e in vec) if (e.filename != "." && e.filename != "..") out.add(e.filename)
            out
        } catch (_: Exception) { emptyList() }
    }

    override fun close() {
        try { sftp?.disconnect() } catch (_: Exception) {}
        try { session?.disconnect() } catch (_: Exception) {}
        sftp = null; session = null
    }
}

// ============================================================
// FTP（最轻量命令流实现，只覆盖同步所需操作）
// ============================================================
class FtpFs(private val ch: SyncChannel) : RemoteFs {

    private var ctrl: java.net.Socket? = null
    private var reader: java.io.BufferedReader? = null
    private var writer: java.io.BufferedWriter? = null
    private var passive = true

    private fun open(): Boolean {
        if (ctrl?.isConnected == true && !ctrl!!.isClosed) return true
        return try {
            val s = java.net.Socket()
            s.connect(java.net.InetSocketAddress(ch.host, ch.effectivePort()), 15000)
            s.soTimeout = 25000
            ctrl = s
            reader = s.getInputStream().bufferedReader(Charsets.UTF_8)
            writer = s.getOutputStream().bufferedWriter(Charsets.UTF_8)
            val greeting = reader!!.readLine() ?: return false
            if (!greeting.startsWith("2")) return false
            if (ch.username.isNotBlank()) {
                if (!cmd("USER ${ch.username}").startsWith("3")) return false
                if (!cmd("PASS ${ch.password}").startsWith("2")) return false
            } else {
                cmd("USER anonymous")
                cmd("PASS anonymous@")
            }
            cmd("TYPE I")
            val p = cmd("PASV")
            passive = p.startsWith("2")
            if (!passive) cmd("PORT 127,0,0,1,0,0") // 退化：大多数服务端支持 PASV，忽略
            true
        } catch (_: Exception) {
            close(); false
        }
    }

    private fun cmd(line: String): String {
        val out = StringBuilder()
        writer?.write(line + "\r\n"); writer?.flush()
        while (true) {
            val l = reader?.readLine() ?: break
            out.append(l)
            // 多行响应：以 "123-" 开头继续读，直到 "123 "
            if (l.length >= 4 && l[3] == ' ') break
            if (l.length <= 3) break
        }
        return out.toString()
    }

    /** 打开被动数据连接 */
    private fun dataSocket(): java.net.Socket? {
        repeat(3) {
            val resp = cmd("PASV")
            val m = Regex("(\\d+),(\\d+),(\\d+),(\\d+),(\\d+),(\\d+)").find(resp) ?: return null
            val ip = "${m.groupValues[1]}.${m.groupValues[2]}.${m.groupValues[3]}.${m.groupValues[4]}"
            val port = m.groupValues[5].toInt() * 256 + m.groupValues[6].toInt()
            try {
                val d = java.net.Socket()
                d.connect(java.net.InetSocketAddress(ip, port), 12000)
                d.soTimeout = 25000
                return d
            } catch (_: Exception) {
                // 有些服务器 PASV 返回内网 IP，用控制通道的对端地址重试
                try {
                    val d = java.net.Socket()
                    d.connect(java.net.InetSocketAddress(ctrl?.inetAddress?.hostAddress ?: ip, port), 12000)
                    d.soTimeout = 25000
                    return d
                } catch (_: Exception) {
                    cmd("ABOR")
                }
            }
        }
        return null
    }

    private fun abs(relPath: String): String {
        val base = ch.basePath.trim()
        val p = relPath.trim('/')
        if (base.isBlank()) return "/$p"
        return base.trimEnd('/') + "/" + p
    }

    override fun test(): String? {
        if (!open()) return "FTP 连接或登录失败（${ch.host}:${ch.effectivePort()}）"
        val r = cmd("NOOP")
        return if (r.startsWith("2")) null else "FTP 返回 $r"
    }

    override fun ensureDir(relPath: String): Boolean {
        if (!open()) return false
        var acc = ""
        for (seg in relPath.trim('/').split('/').filter { it.isNotBlank() }) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            val full = abs(acc)
            val r = cmd("MKD $full")
            // 257 创建成功；550 可能已存在 → 用 CWD 验证
            if (!r.startsWith("2")) {
                if (!cmd("CWD $full").startsWith("2")) return false
            }
        }
        cmd("CWD /")
        return true
    }

    override fun writeFile(relPath: String, data: ByteArray): Boolean {
        if (!open()) return false
        val parent = relPath.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) ensureDir(parent)
        val d = dataSocket() ?: return false
        try {
            val resp = cmd("STOR ${abs(relPath)}")
            if (!resp.startsWith("1") && !resp.startsWith("2")) { d.close(); return false }
            d.getOutputStream().use { it.write(data); it.flush() }
        } catch (_: Exception) { return false } finally { try { d.close() } catch (_: Exception) {} }
        // 等服务端 226
        var guard = 0
        while (guard++ < 3) {
            val line = reader?.readLine() ?: break
            if (line.startsWith("2")) return true
        }
        return true
    }

    override fun readFile(relPath: String): ByteArray? {
        if (!open()) return null
        val d = dataSocket() ?: return null
        return try {
            val resp = cmd("RETR ${abs(relPath)}")
            if (!resp.startsWith("1") && !resp.startsWith("2")) { d.close(); return null }
            val bytes = d.getInputStream().readBytes()
            try { d.close() } catch (_: Exception) {}
            // 读 226
            try { reader?.readLine() } catch (_: Exception) {}
            bytes
        } catch (_: Exception) {
            try { d.close() } catch (_: Exception) {}
            null
        }
    }

    override fun deleteFile(relPath: String): Boolean {
        if (!open()) return false
        val r = cmd("DELE ${abs(relPath)}")
        return r.startsWith("2") || r.startsWith("550") // 550 视为已不存在
    }

    override fun listFiles(relPath: String): List<String> {
        if (!open()) return emptyList()
        val d = dataSocket() ?: return emptyList()
        return try {
            val resp = cmd("NLST ${abs(relPath)}")
            if (!resp.startsWith("1") && !resp.startsWith("2")) { d.close(); return emptyList() }
            val text = d.getInputStream().bufferedReader().readText()
            try { d.close() } catch (_: Exception) {}
            try { reader?.readLine() } catch (_: Exception) {}
            text.split('\n').map { it.trim().substringAfterLast('/') }.filter { it.isNotBlank() }
        } catch (_: Exception) {
            try { d.close() } catch (_: Exception) {}
            emptyList()
        }
    }

    override fun close() {
        try { cmd("QUIT") } catch (_: Exception) {}
        try { ctrl?.close() } catch (_: Exception) {}
        ctrl = null; reader = null; writer = null
    }
}

/** 工厂 */
object RemoteFsFactory {
    fun create(ch: SyncChannel): RemoteFs = when (SyncProtocol.fromName(ch.protocol)) {
        SyncProtocol.FTP -> FtpFs(ch)
        SyncProtocol.SFTP -> SftpFs(ch)
        SyncProtocol.WEBDAV -> WebDavFs(ch)
    }
}