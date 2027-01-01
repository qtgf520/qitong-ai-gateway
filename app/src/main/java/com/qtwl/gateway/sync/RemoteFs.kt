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

    /**
     * ★ v3.18.54 最近一次 listFiles 的失败原因（null = 成功 / 未执行）。
     * 为什么需要：把「列举失败」与「目录真的为空」区分开。
     * 旧实现两者都返回 emptyList()，上层据此报「暂无其它设备数据」，
     * 而真实原因是 401/403/405 —— 用户完全看不出问题在哪。
     */
    fun lastListError(): String? = null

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
        if (host.startsWith("https://", true)) { scheme = "https"; host = host.substring(8) }
        else if (host.startsWith("http://", true)) { scheme = "http"; host = host.substring(7) }
        host = host.trimEnd('/')

        // ★ v3.18.54 修 3 个拼装缺陷（子代理审计确认，会让 WebDAV 永远连不上）：
        //   1) https 站点 port 留空时，旧代码用 effectivePort() 返回 80 →
        //      拼出 https://host:80，必超时。现在按 scheme 分别取 443 / 80。
        //   2) host 里已经带了 :8443（用户直接填了端口）时，旧代码会再叠一个 :443
        //      → http://host:8443:443，非法 URL。现在优先采用 host 里的端口。
        //   3) basePath 没写前导 / 时，旧结果是 `http://hostqitong-sync`（整串变 host）。
        //      现在自动补前导斜杠。
        val (pureHost, hostPort) = splitHostPort(host)
        val port = when {
            ch.port > 0 -> ch.port
            hostPort != null -> hostPort
            scheme == "https" -> 443
            else -> 80
        }
        val portPart = if ((scheme == "http" && port == 80) || (scheme == "https" && port == 443) || port <= 0) "" else ":$port"
        var path = ch.basePath.trim().trimEnd('/')
        if (path.isNotEmpty() && !path.startsWith("/")) path = "/$path"
        return "$scheme://$pureHost$portPart$path"
    }

    /** 把 "host:port" / "[::1]:8080" 拆成 (host, port?) */
    private fun splitHostPort(raw: String): Pair<String, Int?> {
        if (raw.startsWith("[")) {
            val end = raw.indexOf(']')
            if (end > 0) {
                val p = if (end + 1 < raw.length && raw[end + 1] == ':')
                    raw.substring(end + 2).toIntOrNull() else null
                return raw.substring(0, end + 1) to p
            }
        }
        val i = raw.lastIndexOf(':')
        if (i > 0) raw.substring(i + 1).toIntOrNull()?.let { return raw.substring(0, i) to it }
        return raw to null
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
        // PROPFIND Depth:0 探测根目录 —— 比 GET 目录更标准（GET 目录多数服务端返回 405）
        val body = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/></d:prop></d:propfind>"""
        val r = exec(
            reqBuilder(url(""))
                .method("PROPFIND", body.toRequestBody("application/xml".toMediaType()))
                .header("Depth", "0")
                .build()
        ) ?: return "连接失败：无法访问 ${base()}"
        val code = r.first
        return when {
            code in 200..299 -> null
            code == 401 || code == 403 -> "认证失败（$code），请检查用户名/密码"
            code == 404 -> "路径不存在（404）：${base()}，请确认 WebDAV 根路径"
            code == 405 -> null          // 有些服务端不支持 PROPFIND 但目录存在，放行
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
        )
        // ★ v3.18.54 关键修复（子代理审计 P0-1）：
        //   旧实现在 PROPFIND 非 2xx / 网络失败时直接 return emptyList()，
        //   上层把「列举失败」当成「目录为空」→ 拉取永远拿不到数据、
        //   界面还显示「远端暂无其它设备数据」。现在把失败原因**记下来**。
        if (r == null) { listStatus = 0; listError = "网络失败：${url(relPath)}"; return emptyList() }
        listStatus = r.first
        if (r.first !in 200..299) {
            listError = "PROPFIND ${r.first}" + when (r.first) {
                401 -> "（认证失败）"
                403 -> "（无权限）"
                404 -> "（目录不存在）"
                405 -> "（服务端不支持 PROPFIND）"
                else -> ""
            }
            return emptyList()
        }
        val text = r.second?.toString(Charsets.UTF_8)
        if (text.isNullOrBlank()) { listError = "响应体为空"; return emptyList() }
        listError = null

        // 兼容：带属性的 href（<D:href xmlns:D="DAV:">）、数字/其它前缀（<ns0:href>）
        val regex = Regex("""<[A-Za-z0-9_.-]*:?href(?:\s[^>]*)?>([^<]+)</[A-Za-z0-9_.-]*:?href>""", RegexOption.IGNORE_CASE)
        val out = LinkedHashSet<String>()
        for (m in regex.findAll(text)) {
            val raw = m.groupValues[1].trim()
            if (raw.endsWith("/")) continue                 // 目录集合项直接跳过
            val seg = raw.substringAfterLast('/')
            if (seg.isBlank()) continue
            out.add(seg)
        }
        return out.toList()
    }

    /** ★ v3.18.54 最近一次 listFiles 的 HTTP 状态码（0=网络失败），供上层诊断 */
    @Volatile var listStatus: Int = 0

    /** ★ v3.18.54 最近一次 listFiles 的失败原因（null=成功） */
    @Volatile var listError: String? = null

    override fun lastListError(): String? = listError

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
        val root = abs("")
        return try {
            c.stat(root)
            null
        } catch (_: Exception) {
            // 根路径不存在就逐级创建；仍失败才报错（不能因「目录不存在」误判连不上）
            try {
                var acc = ""
                for (seg in root.trim('/').split('/').filter { it.isNotBlank() }) {
                    acc = "$acc/$seg"
                    try { c.stat(acc) } catch (_: Exception) { c.mkdir(acc) }
                }
                null
            } catch (e: Exception) {
                "远端路径不可用：$root（${e.message ?: e.javaClass.simpleName}）"
            }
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
// FTP（v3.18.46 重写：修 3 个致命协议时序缺陷）
// ============================================================
/**
 * 旧实现的三个致命 bug（就是「FTP 全线不可用」的根因）：
 *  ① open() 里先发了一次 PASV，dataSocket() 又发一次 —— 第一次的数据连接被丢弃，
 *    服务端认为有待处理事务，后续命令全部错位。
 *  ② cmd() 的多行解析写错：`if (l.length >= 4 && l[3] == ' ') break`
 *    对单行响应（"220 Welcome"，第 4 个字符是 'W'）永远不 break，
 *    于是它会继续把**下一条命令的响应**也读进来 —— 整个协议流从此彻底错位。
 *  ③ writeFile() 时序反了：先建数据连接再发 STOR，且用 cmd() 等 150 响应，
 *    而 150 已被 ② 吞掉 → 卡死或误判失败。
 *
 * 重写要点：
 *  · open() 只登录，绝不发 PASV。
 *  · cmd() 严格按 RFC 959 多行规则解析（"123-" 继续，"123 " 结束）。
 *  · 每次数据传输前「现开」一个数据连接（先 PASV 拿地址，再开 socket，最后发 STOR/RETR）。
 *  · 所有等待都用 readReply() 精确读一条完整响应，不再靠行数猜。
 */
class FtpFs(private val ch: SyncChannel) : RemoteFs {

    private var ctrl: java.net.Socket? = null
    private var reader: java.io.BufferedReader? = null
    private var writer: java.io.BufferedWriter? = null
    private var banner = ""

    /** 建立控制连接并登录（幂等）。注意：**不发 PASV**，PASV 只在数据传输前发。 */
    private fun open(): Boolean {
        if (ctrl?.isConnected == true && ctrl?.isClosed == false) return true
        return try {
            val s = java.net.Socket()
            s.connect(java.net.InetSocketAddress(ch.host.trim(), ch.effectivePort()), 15000)
            s.soTimeout = 25000
            s.tcpNoDelay = true
            ctrl = s
            reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            writer = s.getOutputStream().bufferedWriter(Charsets.ISO_8859_1)

            // 读欢迎语
            val greeting = readReply() ?: run { close(); return false }
            banner = greeting
            if (!greeting.startsWith("2")) { close(); return false }

            // 登录
            if (ch.username.isNotBlank()) {
                val u = send("USER " + ch.username)
                if (u.startsWith("3")) {                      // 331 需要密码
                    val p = send("PASS " + ch.password)
                    if (!p.startsWith("2")) { lastErr = p; close(); return false }
                } else if (!u.startsWith("2")) { lastErr = u; close(); return false }
            } else {
                val u = send("USER anonymous")
                if (u.startsWith("3")) send("PASS anonymous@")
            }
            // 二进制模式
            val t = send("TYPE I")
            if (!t.startsWith("2")) { lastErr = t; close(); return false }
            true
        } catch (e: Exception) {
            lastErr = e.message ?: e.javaClass.simpleName
            close(); false
        }
    }

    @Volatile private var lastErr: String = ""

    /**
     * 读一条完整 FTP 响应（严格按 RFC 959）：
     *   多行：第一行 "123-xxx"，后续任意行，直到出现 "123 "（同码 + 空格）
     *   单行："123 xxx"，直接返回
     */
    private fun readReply(): String? {
        val first = reader?.readLine() ?: return null
        if (first.length < 4) return first
        // 第 4 个字符不是 '-' → 单行响应
        if (first[3] != '-') return first
        val code = first.substring(0, 3)
        val sb = StringBuilder(first)
        while (true) {
            val l = reader?.readLine() ?: break
            sb.append("\n").append(l)
            // 结束行：code + 空格
            if (l.startsWith(code) && l.length >= 4 && l[3] == ' ') break
            if (l.length == 3 && l == code) break
        }
        return sb.toString()
    }

    /** 发一条命令并读响应 */
    private fun send(line: String): String {
        return try {
            writer?.write(line + "\r\n")
            writer?.flush()
            readReply() ?: ""
        } catch (_: Exception) { "" }
    }

    /** 判断响应是否为「传输前导」（150 / 125，表示数据连接即将开始） */
    private fun isPreliminary(r: String) = r.startsWith("1")

    /** 判断是否成功（2xx） */
    private fun isOk(r: String) = r.startsWith("2")

    /**
     * 打开被动数据连接：先 PASV 拿地址端口，再连。
     * 只在真正要传数据时调用，绝不在 open() 里预发。
     */
    private fun openPassive(): java.net.Socket? {
        val resp = send("PASV")
        // 227 Entering Passive Mode (h1,h2,h3,h4,p1,p2)
        val m = Regex("(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)").find(resp)
            ?: run { lastErr = "PASV 失败：$resp"; return null }
        val g = m.groupValues
        val ip = "${g[1]}.${g[2]}.${g[3]}.${g[4]}"
        val port = g[5].toInt() * 256 + g[6].toInt()

        // 尝试 1：用服务端给的地址
        runCatching {
            return java.net.Socket().apply {
                connect(java.net.InetSocketAddress(ip, port), 12000)
                soTimeout = 25000
                tcpNoDelay = true
            }
        }
        // 尝试 2：很多服务器（含 NAT/云主机）PASV 返回内网 IP，
        // 必须回落到「控制连接的对端地址」。这是 FTP 客户端必备的兜底。
        runCatching {
            val realIp = ctrl?.inetAddress?.hostAddress ?: return@runCatching
            return java.net.Socket().apply {
                connect(java.net.InetSocketAddress(realIp, port), 12000)
                soTimeout = 25000
                tcpNoDelay = true
            }
        }
        lastErr = "无法建立 FTP 数据连接（$ip:$port）"
        return null
    }

    private fun abs(relPath: String): String {
        val base = ch.basePath.trim()
        val p = relPath.trim('/')
        if (base.isBlank()) return if (p.isEmpty()) "/" else "/$p"
        val b = base.trimEnd('/')
        return if (p.isEmpty()) b else "$b/$p"
    }

    override fun test(): String? {
        if (!open()) return "FTP 连接或登录失败（${ch.host}:${ch.effectivePort()}）${if (lastErr.isNotBlank()) " · $lastErr" else ""}"
        val r = send("PWD")
        if (!r.startsWith("2")) return "FTP 已连接但 PWD 异常：${r.take(80)}"
        return null
    }

    override fun ensureDir(relPath: String): Boolean {
        if (!open()) return false
        val target = abs(relPath)
        // 从根逐级 MKD；已存在（550）视为成功
        var acc = ""
        for (seg in target.trim('/').split('/').filter { it.isNotBlank() }) {
            acc = "$acc/$seg"
            val r = send("MKD $acc")
            if (!isOk(r) && !r.startsWith("550")) {
                // 再确认一次它是否其实存在
                val cwd = send("CWD $acc")
                if (!isOk(cwd)) return false
            }
        }
        // 回到根，避免后续相对路径错乱
        send("CWD /")
        return true
    }

    override fun writeFile(relPath: String, data: ByteArray): Boolean {
        if (!open()) return false
        val parent = relPath.substringBeforeLast('/', "")
        if (parent.isNotEmpty() && !ensureDir(parent)) return false

        val ds = openPassive() ?: return false
        try {
            // 顺序关键：数据连接已就绪 → 发 STOR → 服务端回 150 → 写数据 → 关流 → 服务端回 226
            val pre = send("STOR " + abs(relPath))
            if (!isPreliminary(pre) && !isOk(pre)) { lastErr = "STOR 被拒绝：$pre"; return false }
            ds.getOutputStream().use { it.write(data); it.flush() }
        } catch (e: Exception) {
            lastErr = e.message ?: "写入数据流失败"
            return false
        } finally {
            runCatching { ds.close() }
        }
        // 关掉数据流后读最终 226
        val done = readReply() ?: ""
        return isOk(done) || done.isBlank()
    }

    override fun readFile(relPath: String): ByteArray? {
        if (!open()) return null
        val ds = openPassive() ?: return null
        return try {
            val pre = send("RETR " + abs(relPath))
            if (!isPreliminary(pre) && !isOk(pre)) { lastErr = "RETR 被拒绝：$pre"; ds.close(); return null }
            val bytes = ds.getInputStream().use { it.readBytes() }
            runCatching { ds.close() }
            runCatching { readReply() }   // 226
            bytes
        } catch (e: Exception) {
            lastErr = e.message ?: "读取数据流失败"
            runCatching { ds.close() }
            null
        }
    }

    override fun deleteFile(relPath: String): Boolean {
        if (!open()) return false
        val r = send("DELE " + abs(relPath))
        // 550 视为「本来就不存在」，对同步语义算成功
        return isOk(r) || r.startsWith("550")
    }

    override fun listFiles(relPath: String): List<String> {
        if (!open()) return emptyList()
        val ds = openPassive() ?: return emptyList()
        return try {
            val pre = send("NLST " + abs(relPath))
            if (!isPreliminary(pre) && !isOk(pre)) { ds.close(); return emptyList() }
            val text = ds.getInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
            runCatching { ds.close() }
            runCatching { readReply() }   // 226
            text.split('\n', '\r')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .map { it.substringAfterLast('/') }
                .filter { it.isNotBlank() && it != "." && it != ".." }
                .distinct()
        } catch (_: Exception) {
            runCatching { ds.close() }
            emptyList()
        }
    }

    override fun close() {
        runCatching { writer?.write("QUIT\r\n"); writer?.flush() }
        runCatching { ctrl?.close() }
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