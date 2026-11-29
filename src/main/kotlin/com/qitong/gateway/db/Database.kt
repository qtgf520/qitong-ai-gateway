package com.qitong.gateway.db

import com.qitong.gateway.model.*
import com.qitong.gateway.weixin.WeixinBot
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.Statement

/**
 * 数据访问层 —— 使用 JDBC + SQLite 对齐原 APP 的 Room 数据库（7表 + users + config + api_keys）
 */
class Database(private val dbPath: String) {
    /** ★ v1.124 供备份模块读取数据库文件路径 */
    fun dbPath(): String = dbPath

    /** ★ v1.124 JDBC URL（备份用） */
    fun jdbcUrl(): String = "jdbc:sqlite:$dbPath"

    @Volatile
    private var connRef: Connection? = null

    private val conn: Connection
        get() {
            connRef?.let { return it }
            synchronized(this) {
                connRef?.let { return it }
                Class.forName("org.sqlite.JDBC")
                val c = DriverManager.getConnection("jdbc:sqlite:$dbPath")
                c.createStatement().use { st ->
                    st.execute("PRAGMA journal_mode=WAL")
                    st.execute("PRAGMA foreign_keys=ON")
                }
                connRef = c
                return c
            }
        }

    init {
        ensureKbVecTable()
        ensureChannelTable()
        createTables()
        seedDefaults()
    }

    fun close() {
        synchronized(this) {
            connRef?.let { runCatching { it.close() } }
            connRef = null
        }
    }

    /** 建表（对齐原APP Room 实体 + 新增 users/config/api_keys） */
    private fun createTables() {
        conn.createStatement().use { st ->
            // 服务商
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS providers (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    type TEXT NOT NULL,
                    base_url TEXT NOT NULL,
                    port TEXT NOT NULL DEFAULT '',
                    api_key TEXT,
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    order_index INTEGER NOT NULL DEFAULT 0,
                    chat_path TEXT,
                    supports_system_role INTEGER NOT NULL DEFAULT 0,
                    custom_id TEXT NOT NULL DEFAULT ''
                )"""
            )
            // 模型
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS models (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    provider_id INTEGER NOT NULL,
                    model_id TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    is_default INTEGER NOT NULL DEFAULT 0,
                    sync_status TEXT NOT NULL DEFAULT 'Pending',
                    is_enabled INTEGER NOT NULL DEFAULT 1,
                    custom_alias TEXT NOT NULL DEFAULT '',
                    use_proxy INTEGER NOT NULL DEFAULT 1,
                    context_window INTEGER NOT NULL DEFAULT 4096,
                    supports_vision INTEGER NOT NULL DEFAULT 0,
                    supports_audio INTEGER NOT NULL DEFAULT 0,
                    supports_video INTEGER NOT NULL DEFAULT 0,
                    weight INTEGER NOT NULL DEFAULT 50,
                    FOREIGN KEY(provider_id) REFERENCES providers(id) ON DELETE CASCADE
                )"""
            )
            // 会话
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS conversations (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL DEFAULT '新对话',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    user_id INTEGER
                )"""
            )
            // 聊天消息
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS chat_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    conversation_id INTEGER NOT NULL,
                    role TEXT NOT NULL,
                    content TEXT NOT NULL,
                    model_id TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    parent_id INTEGER NOT NULL DEFAULT 0,
                    FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
                )"""
            )
            // ★ v86 旧库迁移：补 parent_id 列（树形对话分支：分叉/重生成基点）
            runCatching { st.executeUpdate("ALTER TABLE chat_messages ADD COLUMN parent_id INTEGER NOT NULL DEFAULT 0") }
            // 用量统计
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS token_usage (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    model_key TEXT NOT NULL,
                    model_name TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER NOT NULL DEFAULT 0,
                    prompt_tokens INTEGER NOT NULL DEFAULT 0,
                    completion_tokens INTEGER NOT NULL DEFAULT 0,
                    total_tokens INTEGER NOT NULL DEFAULT 0,
                    upload_bytes INTEGER NOT NULL DEFAULT 0,
                    download_bytes INTEGER NOT NULL DEFAULT 0,
                    api_key_label TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 余额账单（充值/扣费/返佣流水，用户可查）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS balance_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    type TEXT NOT NULL,
                    amount REAL NOT NULL DEFAULT 0,
                    balance_after REAL NOT NULL DEFAULT 0,
                    remark TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 测速历史
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS speed_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    model_key TEXT NOT NULL,
                    model_name TEXT NOT NULL,
                    provider_id INTEGER NOT NULL,
                    ttft_ms INTEGER NOT NULL,
                    tps REAL NOT NULL,
                    total_ms INTEGER NOT NULL,
                    success INTEGER NOT NULL,
                    measured_at INTEGER NOT NULL,
                    channel_mask INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 路由规则
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS routing_rule (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    priority INTEGER NOT NULL DEFAULT 0,
                    path_pattern TEXT NOT NULL DEFAULT '',
                    model_pattern TEXT NOT NULL DEFAULT '',
                    api_key_pattern TEXT NOT NULL DEFAULT '',
                    provider_id INTEGER,
                    target_model_key TEXT NOT NULL DEFAULT '',
                    action TEXT NOT NULL DEFAULT 'route',
                    block_message TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 后台用户（新增）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS users (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL UNIQUE,
                    password_hash TEXT NOT NULL,
                    role TEXT NOT NULL DEFAULT 'admin',
                    display_name TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    last_login_at INTEGER NOT NULL DEFAULT 0,
                    quota_limit INTEGER NOT NULL DEFAULT 0,
                    quota_used INTEGER NOT NULL DEFAULT 0,
                    bind_models TEXT NOT NULL DEFAULT '[]'
                )"""
            )
            // 兼容旧库：补齐 owner_id（0=系统资源，>0=用户私有）与权限列
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE providers ADD COLUMN is_public INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN is_public INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN price REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            // ★ v1.105 模型授权用户（JSON数组：被授权可单独使用该定制模型的用户ID列表；配合公用/私有实现"定制给某些人+独立收费+共享"）
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN authorized_users TEXT NOT NULL DEFAULT '[]'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_vision INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_audio INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN supports_video INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE speed_history ADD COLUMN channel_mask INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE models ADD COLUMN weight INTEGER NOT NULL DEFAULT 50") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE routing_rule ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE api_keys ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN permissions TEXT NOT NULL DEFAULT '[]'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN balance REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN total_recharge REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN inviter_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN invite_code TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN commission_rate REAL NOT NULL DEFAULT 0.1") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN email TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN notify_enabled INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN plan TEXT NOT NULL DEFAULT 'free'") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN plan_expire_at INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE users ADD COLUMN totp_secret TEXT NOT NULL DEFAULT ''") } catch (_: Exception) {}

            // ★ v1.143 充值卡密表：管理员生成卡密，用户兑换充值
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS recharge_cards (
                    code TEXT PRIMARY KEY,
                    amount REAL NOT NULL DEFAULT 0,
                    batch TEXT NOT NULL DEFAULT '',
                    used_by INTEGER NOT NULL DEFAULT 0,
                    used_at INTEGER NOT NULL DEFAULT 0,
                    created_by INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("ALTER TABLE token_usage ADD COLUMN user_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { st.executeUpdate("ALTER TABLE token_usage ADD COLUMN cost REAL NOT NULL DEFAULT 0") } catch (_: Exception) {}

            // ★ v1.146 套餐定义表（管理员可自定义增删改；用户可预览价格与介绍）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS plan_defs (
                    code TEXT PRIMARY KEY,
                    name TEXT NOT NULL DEFAULT '',
                    price REAL NOT NULL DEFAULT 0,
                    months INTEGER NOT NULL DEFAULT 1,
                    quota_limit INTEGER NOT NULL DEFAULT 0,
                    rate_qps INTEGER NOT NULL DEFAULT 60,
                    rate_daily INTEGER NOT NULL DEFAULT 10000,
                    intro TEXT NOT NULL DEFAULT '',
                    sort INTEGER NOT NULL DEFAULT 0,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    builtin INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.166 模型自定义价格表（管理员可增删改；计费时优先读此表，未收录回退内置 PricingTable）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_prices (
                    model_id TEXT PRIMARY KEY,
                    input_price REAL NOT NULL DEFAULT 0,
                    output_price REAL NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.166 模型映射（外部请求名 -> 内部模型Key有序列表，按序故障转移）
            // ★ v1.170 增加 owner_id：0=管理员全局映射（所有用户可见）；>0=用户自己的映射（仅该用户可见可用）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS model_mappings (
                    alias TEXT PRIMARY KEY,
                    targets TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.170 兼容老表：无 owner_id 列则补（存量映射视为全局 owner_id=0，管理员专用）
            try { st.executeUpdate("ALTER TABLE model_mappings ADD COLUMN owner_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            // ★ v1.166 表达式计费规则（条件命中 → 覆盖价或倍率；时段格式 HH:mm-HH:mm）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS pricing_rules (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    model_pattern TEXT NOT NULL DEFAULT '',
                    role TEXT NOT NULL DEFAULT '',
                    time_range TEXT NOT NULL DEFAULT '',
                    price REAL NOT NULL DEFAULT -1,
                    multiplier REAL NOT NULL DEFAULT 1.0,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.146 内置五档套餐种子（仅首次初始化，INSERT OR IGNORE 不覆盖管理员修改）
            // ★ v1.166 渠道分组（用户选组不选具体模型；组名如 fast/stable/cheap）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS channel_groups (
                    name TEXT PRIMARY KEY,
                    description TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL
                )"""
            )
            runCatching { st.executeUpdate("ALTER TABLE models ADD COLUMN channel_group TEXT NOT NULL DEFAULT ''") }
            runCatching {
                val defs = listOf(
                    listOf("free", "免费版", 0.0, 1, 100000L, 30, 3000, "体验版：10 万 token 额度，QPS 30，适合试用", 1, 1),
                    listOf("quota", "额度版", 29.0, 1, 10000000L, 120, 20000, "额度版：1000 万 token/月，QPS 120，日限 2 万次", 2, 1),
                    listOf("subscription", "订阅版", 99.0, 1, 50000000L, 300, 100000, "订阅版：5000 万 token/月，QPS 300，日限 10 万次", 3, 1),
                    listOf("agent", "代理版", 199.0, 1, 20000000L, 200, 50000, "代理版：2000 万 token/月，含分销返佣权益", 4, 1),
                    listOf("business", "商业版", 499.0, 1, 0L, 0, 0, "商业版：不限额度、不限速，全部模型解锁", 5, 1)
                )
                for (d in defs) {
                    val cnt = query("SELECT code FROM plan_defs WHERE code=?", d[0])
                    if (cnt.isEmpty()) {
                        stmt("INSERT INTO plan_defs (code,name,price,months,quota_limit,rate_qps,rate_daily,intro,sort,enabled,builtin,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                            d[0], d[1], d[2] as Double, d[3] as Int, d[4] as Long, d[5] as Int, d[6] as Int, d[7], d[8] as Int, d[9] as Int, 1, System.currentTimeMillis())
                    }
                }
            }
            // 人格配置表（对齐原APP人设系统）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS persona (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    name TEXT NOT NULL DEFAULT '',
                    age TEXT NOT NULL DEFAULT '',
                    personality TEXT NOT NULL DEFAULT '',
                    tone TEXT NOT NULL DEFAULT '',
                    background TEXT NOT NULL DEFAULT '',
                    openness REAL NOT NULL DEFAULT 0.5,
                    conscientiousness REAL NOT NULL DEFAULT 0.5,
                    extraversion REAL NOT NULL DEFAULT 0.5,
                    agreeableness REAL NOT NULL DEFAULT 0.5,
                    neuroticism REAL NOT NULL DEFAULT 0.5,
                    memory_enabled INTEGER NOT NULL DEFAULT 1,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 网关配置（替代 SharedPreferences）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS gateway_config (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL DEFAULT ''
                )"""
            )
            // API密钥（替代 KeyManager 的SP存储）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS api_keys (
                    key TEXT PRIMARY KEY,
                    label TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    allowed_models TEXT NOT NULL DEFAULT '[]',
                    qtai_sj_access INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // 登录会话（7天免登录）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS sessions (
                    token TEXT PRIMARY KEY,
                    user_id INTEGER NOT NULL,
                    expires_at INTEGER NOT NULL
                )"""
            )
            // 大脑记忆（按用户隔离，对齐原APP BrainMemoryManager）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS brain_memory (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    title TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'short',
                    emotion TEXT NOT NULL DEFAULT 'neutral',
                    importance INTEGER NOT NULL DEFAULT 5,
                    timestamp INTEGER NOT NULL,
                    access_count INTEGER NOT NULL DEFAULT 0,
                    source TEXT NOT NULL DEFAULT 'chat',
                    tags TEXT NOT NULL DEFAULT '',
                    model_id TEXT NOT NULL DEFAULT ''
                )"""
            )
            // ★ v1.166 滚动摘要表（对齐大脑模块建议3：原文堆叠改结构化摘要，token 降一个数量级）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS memory_summary (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    content TEXT NOT NULL DEFAULT '',
                    tags TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 记忆配置（每用户一条，含模型独立记忆开关，对齐原APP MemoryConfig）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS memory_config (
                    user_id INTEGER PRIMARY KEY,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    save_mode TEXT NOT NULL DEFAULT 'normal',
                    empathy_level INTEGER NOT NULL DEFAULT 8,
                    thinking_depth INTEGER NOT NULL DEFAULT 3,
                    catchphrases TEXT NOT NULL DEFAULT '',
                    forbidden_words TEXT NOT NULL DEFAULT '',
                    expertise TEXT NOT NULL DEFAULT '全栈通用',
                    communication_style TEXT NOT NULL DEFAULT '自然亲切、像朋友聊天',
                    model_independent INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 公告（管理员发布，首页顶部展示）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS announcements (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    author_id INTEGER NOT NULL DEFAULT 0,
                    is_pinned INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.194 知识库（RAG：多库管理 + 文档分块 + BM25 检索 + Agent 注入）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_bases (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    owner_id INTEGER NOT NULL DEFAULT 0,     -- 0=全局(管理员)，>0=用户私有
                    is_public INTEGER NOT NULL DEFAULT 0,     -- 公开=所有用户可见可用
                    doc_count INTEGER NOT NULL DEFAULT 0,
                    chunk_count INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_docs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    file_name TEXT NOT NULL DEFAULT '',
                    file_size INTEGER NOT NULL DEFAULT 0,
                    chunk_count INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'ok',       -- ok/failed
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS kb_chunks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    kb_id INTEGER NOT NULL,
                    doc_id INTEGER NOT NULL DEFAULT 0,
                    chunk_index INTEGER NOT NULL DEFAULT 0,
                    content TEXT NOT NULL,
                    tokens INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_kb_chunks_kb ON kb_chunks(kb_id)")
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_kb_docs_kb ON kb_docs(kb_id)")
            // 工单（用户可提交，管理员可反馈，聊天式）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS tickets (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL,
                    title TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'open',
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL,
                    closed_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 工单消息（跟聊天一样）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS ticket_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ticket_id INTEGER NOT NULL,
                    sender_id INTEGER NOT NULL,
                    role TEXT NOT NULL DEFAULT 'user',
                    content TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    FOREIGN KEY(ticket_id) REFERENCES tickets(id) ON DELETE CASCADE
                )"""
            )
            // 操作日志（管理员查看全部，用户看自己的）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS op_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    username TEXT NOT NULL DEFAULT '',
                    action TEXT NOT NULL DEFAULT '',
                    detail TEXT NOT NULL DEFAULT '',
                    ip TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 登录日志（宝塔风格：登录IP/成功失败/时间，所有用户独立可见）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS login_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_id INTEGER NOT NULL DEFAULT 0,
                    username TEXT NOT NULL DEFAULT '',
                    success INTEGER NOT NULL DEFAULT 1,
                    ip TEXT NOT NULL DEFAULT '',
                    detail TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 开放平台机器人（多号管理）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    appid TEXT NOT NULL UNIQUE,
                    token TEXT NOT NULL,
                    app_secret TEXT NOT NULL DEFAULT '',
                    use_sandbox INTEGER NOT NULL DEFAULT 0,
                    name TEXT NOT NULL DEFAULT '',
                    bot_openid TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    welcome TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // 旧库迁移：补 app_secret / use_sandbox 列（已存在则忽略）
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN app_secret TEXT NOT NULL DEFAULT ''") }
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN use_sandbox INTEGER NOT NULL DEFAULT 0") }
            // ★ v1.219 机器人自身 openid 持久化（握手 READY 写入；入站@精确匹配用）平滑升级
            runCatching { st.executeUpdate("ALTER TABLE qq_bots ADD COLUMN bot_openid TEXT NOT NULL DEFAULT ''") }
            // ★ v69 微信 ilink 机器人（多号管理，对齐 qq_bots）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    bot_token TEXT NOT NULL DEFAULT '',
                    ilink_bot_id TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v69 微信用户绑定
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_user_bindings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    wx_openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    bound_user_id INTEGER NOT NULL DEFAULT 0,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    perm_flags TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v69 微信运行日志（对齐 qq_logs）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS weixin_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    wx_openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 微信公众号（webhook 回调模式，多公众号管理，对齐 qq_bots/weixin_bots 风格）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_bots (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    appid TEXT NOT NULL DEFAULT '',
                    app_secret TEXT NOT NULL DEFAULT '',
                    token TEXT NOT NULL DEFAULT '',
                    encoding_aes_key TEXT NOT NULL DEFAULT '',
                    encrypt_mode TEXT NOT NULL DEFAULT 'plain',   -- plain / compatible / safe
                    enabled INTEGER NOT NULL DEFAULT 1,
                    ai_model TEXT NOT NULL DEFAULT 'qtai-sj',
                    system_prompt TEXT NOT NULL DEFAULT '',
                    welcome TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,        -- 关键词未命中时是否走 AI 智能回答
                    keyword_enabled INTEGER NOT NULL DEFAULT 1,   -- 关键词回答总开关
                    default_reply TEXT NOT NULL DEFAULT '',
                    bind_account_id INTEGER NOT NULL DEFAULT 0,   -- 绑定网关账号(公众号粉丝默认身份)
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 公众号关键词规则（每公众号独立：触发词 -> 固定回复/AI，对齐 qq_commands 风格）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_keywords (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'contains',  -- exact/contains/regex
                    action TEXT NOT NULL DEFAULT 'reply',         -- reply 固定回复 / ai 智能回答 / none 忽略
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.193 公众号粉丝 openid 绑定网关账号（对齐 weixin_user_bindings：权限/余额/用量）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_fans (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    bound_user_id INTEGER NOT NULL DEFAULT 0,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL,
                    UNIQUE(bot_id, openid)
                )"""
            )
            // ★ v1.193 公众号运行日志（对齐 weixin_logs）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mp_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT '',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // ★ v1.218 统一消息记录中心（QQ/微信/公众号 三渠道收发全量留存，后台可查；消息历史思路自研）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS platform_messages (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    channel TEXT NOT NULL DEFAULT 'qq',
                    bot_id INTEGER NOT NULL DEFAULT 0,
                    openid TEXT NOT NULL DEFAULT '',
                    group_openid TEXT NOT NULL DEFAULT '',
                    direction TEXT NOT NULL DEFAULT 'in',
                    content TEXT NOT NULL DEFAULT '',
                    model TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_pmsg_channel ON platform_messages(channel, created_at)") } catch (_: Exception) {}
            // QQ 群配置（按群 openid 隔离：AI开关/欢迎语/人格覆盖）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_groups (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_openid TEXT NOT NULL,
                    bot_appid TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,
                    welcome_enabled INTEGER NOT NULL DEFAULT 1,
                    greeting TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_qq_groups_openid ON qq_groups(group_openid)") } catch (_: Exception) {}
            // 旧库迁移：补群管权限开关（禁言/踢人/管理，管理员可对单个群开/关）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_mute INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_kick INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN admin_manage INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN group_name TEXT NOT NULL DEFAULT ''") }
            // 群专属提示词（每群可独立 system prompt，覆盖机器人默认人设）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN group_prompt TEXT NOT NULL DEFAULT ''") }
            // 卡片模式（0=文本 1=卡片markdown，群内发「切换卡片/切换文本」切换）
            runCatching { st.executeUpdate("ALTER TABLE qq_groups ADD COLUMN card_mode INTEGER NOT NULL DEFAULT 0") }
            // QQ 插件/自定义指令（命令式指令风格：触发器 -> 回复/HTTP/AI）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_commands (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'exact',
                    action TEXT NOT NULL DEFAULT 'reply',
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    cooldown INTEGER NOT NULL DEFAULT 5,
                    priority INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 插件包（上传压缩包安装的独立插件：名字/描述/菜单/版本）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_plugins (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL UNIQUE,
                    description TEXT NOT NULL DEFAULT '',
                    version TEXT NOT NULL DEFAULT '1.0.0',
                    menu TEXT NOT NULL DEFAULT '',
                    author TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 用户绑定（独立用户隔离：人设覆盖/AI开关/累计消息 + 权限控制）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_user_bindings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    qq_openid TEXT NOT NULL,
                    display_name TEXT NOT NULL DEFAULT '',
                    persona TEXT NOT NULL DEFAULT '',
                    ai_enabled INTEGER NOT NULL DEFAULT 1,
                    total_messages INTEGER NOT NULL DEFAULT 0,
                    last_active_at INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    perm_level INTEGER NOT NULL DEFAULT 1,
                    perm_flags TEXT NOT NULL DEFAULT ''
                )"""
            )
            // 旧库迁移：补权限列（已存在则忽略）
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN perm_level INTEGER NOT NULL DEFAULT 1") }
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN perm_flags TEXT NOT NULL DEFAULT ''") }
            // v50：QQ 用户绑定网关账号（私发账号密码远程绑定，bound_user_id=users.id，0=未绑定）
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN bound_user_id INTEGER NOT NULL DEFAULT 0") }
            // 群隔离：每个用户记录来自哪个群（好友私聊=空），同一 openid 在不同群独立管理
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN group_openid TEXT NOT NULL DEFAULT ''") }
            runCatching { st.executeUpdate("ALTER TABLE qq_user_bindings ADD COLUMN qq_nick TEXT NOT NULL DEFAULT ''") }
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_user_group ON qq_user_bindings(group_openid)") } catch (_: Exception) {}
            try { st.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_qq_user_openid ON qq_user_bindings(qq_openid)") } catch (_: Exception) {}
            // 技能库（对齐"技能 = 可执行动作"，支持自定义技能：触发器 -> SkillExecutor编码 / 终端命令 / HTTP / 大模型）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS skills (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    trigger TEXT NOT NULL DEFAULT '',
                    match_type TEXT NOT NULL DEFAULT 'exact',
                    action TEXT NOT NULL DEFAULT 'skill',
                    content TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // MCP 服务器对接（独立管理：名称/地址/类型/启停）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS mcp_configs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    server_type TEXT NOT NULL DEFAULT 'http',
                    url TEXT NOT NULL DEFAULT '',
                    auth_token TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            // 工作流（可做任何事的自动化：触发条件 -> 动作序列，qtai-sj 可创建/修改/执行）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS workflows (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL DEFAULT '',
                    description TEXT NOT NULL DEFAULT '',
                    trigger_type TEXT NOT NULL DEFAULT 'manual',
                    trigger_text TEXT NOT NULL DEFAULT '',
                    steps TEXT NOT NULL DEFAULT '[]',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    owner_id INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL,
                    updated_at INTEGER NOT NULL
                )"""
            )
            // 群级自动化（单群自定义提醒/自动化任务：按群 openid 独立）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_group_automation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    group_openid TEXT NOT NULL,
                    name TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'reminder',
                    content TEXT NOT NULL DEFAULT '',
                    cron TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_group_auto ON qq_group_automation(group_openid)") } catch (_: Exception) {}
            // QQ 全量运行日志（动态面板数据源）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    bot_appid TEXT NOT NULL DEFAULT '',
                    group_openid TEXT NOT NULL DEFAULT '',
                    user_openid TEXT NOT NULL DEFAULT '',
                    type TEXT NOT NULL DEFAULT 'message',
                    content TEXT NOT NULL DEFAULT '',
                    latency_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_qq_logs_time ON qq_logs(created_at DESC)") } catch (_: Exception) {}
            // ★ v1.166 系统动态持久化（首页 ⚡系统动态 历史记录数据源：模型切换/测速完成/故障转移/启动停止）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS gateway_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    type TEXT NOT NULL DEFAULT 'info',
                    content TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gateway_logs_time ON gateway_logs(created_at DESC)") } catch (_: Exception) {}
            // ★ v1.195 多子 Agent 调度表（主 Agent 派生子任务后台并行跑，结果可查可回填）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS subagent_tasks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    parent_user_id INTEGER NOT NULL DEFAULT 0,     -- 派发者（主 Agent 用户）
                    parent_channel TEXT NOT NULL DEFAULT 'chat',   -- 来源渠道 chat/qq/weixin/mp
                    parent_session TEXT NOT NULL DEFAULT '',       -- 来源会话标识（openid/会话id）
                    agent_name TEXT NOT NULL DEFAULT 'subagent',   -- 子 Agent 名称
                    task_desc TEXT NOT NULL DEFAULT '',            -- 子任务描述（给子 Agent 的指令）
                    model TEXT NOT NULL DEFAULT 'qtai-sj',         -- 子 Agent 用的模型
                    status TEXT NOT NULL DEFAULT 'running',        -- running/done/failed
                    result TEXT NOT NULL DEFAULT '',               -- 执行结果
                    error TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL,
                    finished_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_subagent_parent ON subagent_tasks(parent_user_id, status)")
            // ★ v1.187 节点域名表：自定义接入域名（首页优先显示节点、隐藏IP；首次安装引导添加）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS node_domains (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    domain TEXT NOT NULL,
                    port INTEGER NOT NULL DEFAULT 80,
                    country TEXT NOT NULL DEFAULT '',
                    note TEXT NOT NULL DEFAULT '',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    is_default INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )"""
            )
            // QQ 用户积分（签到系统，按群独立：同一用户在不同群积分隔离）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS qq_points (
                    openid TEXT NOT NULL,
                    group_openid TEXT NOT NULL DEFAULT '',
                    points INTEGER NOT NULL DEFAULT 0,
                    sign_count INTEGER NOT NULL DEFAULT 0,
                    last_sign_date TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (openid, group_openid)
                )"""
            )
            // 旧库迁移：补群字段（已存在则忽略）；旧表是 openid 单主键 → 若已建旧表则加列
            runCatching { st.executeUpdate("ALTER TABLE qq_points ADD COLUMN group_openid TEXT NOT NULL DEFAULT ''") }

            // ★ v76 计划任务表（AI 安排未来执行任务：提醒/稍后操作）
            st.execute(
                """CREATE TABLE IF NOT EXISTS scheduled_tasks (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    channel TEXT NOT NULL DEFAULT 'qq',          -- qq / weixin
                    user_openid TEXT NOT NULL DEFAULT '',
                    task_type TEXT NOT NULL DEFAULT 'remind',     -- remind / action / loop
                    content TEXT NOT NULL DEFAULT '',
                    run_at INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'pending',       -- pending / done / cancelled
                    created_at INTEGER NOT NULL DEFAULT 0,
                    cron_expr TEXT NOT NULL DEFAULT ''            -- ★ v84 cron：5字段表达式，空=一次性
                )"""
            )
            // ★ v84 旧库迁移：补 cron_expr 列（cron 周期任务）
            runCatching { st.executeUpdate("ALTER TABLE scheduled_tasks ADD COLUMN cron_expr TEXT NOT NULL DEFAULT ''") }

            // ★ v85 旧库迁移：补 interval_minutes 列（固定间隔循环任务）
            runCatching { st.executeUpdate("ALTER TABLE scheduled_tasks ADD COLUMN interval_minutes INTEGER NOT NULL DEFAULT 0") }

            // ★ v85 更新历史表（前端/QQ/微信/qtai-sj 都可查；Git 对接在后续版本接入）
            st.execute(
                """CREATE TABLE IF NOT EXISTS update_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    version TEXT NOT NULL DEFAULT '',
                    title TEXT NOT NULL DEFAULT '',
                    details TEXT NOT NULL DEFAULT '',
                    released_at INTEGER NOT NULL DEFAULT 0
                )"""
            )

            // ★ v88 待办任务表（对齐 todo_tool：QQ/微信/qtai-sj 都能建待办）
            st.execute(
                """CREATE TABLE IF NOT EXISTS todos (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    user_openid TEXT NOT NULL DEFAULT '',
                    channel TEXT NOT NULL DEFAULT 'qq',
                    content TEXT NOT NULL DEFAULT '',
                    done INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL DEFAULT 0,
                    done_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // ★ v98 旧库迁移：补 remind_at 列（待办到点提醒，0=不提醒）
            runCatching { st.executeUpdate("ALTER TABLE todos ADD COLUMN remind_at INTEGER NOT NULL DEFAULT 0") }
            // 补 remind_sent 列（已推送标记，避免重复推）
            runCatching { st.executeUpdate("ALTER TABLE todos ADD COLUMN remind_sent INTEGER NOT NULL DEFAULT 0") }

            // ★ v92 响应缓存表（同请求短时间命中直接返回，省 token 省延迟；key=model+messages哈希）
            st.execute(
                """CREATE TABLE IF NOT EXISTS response_cache (
                    cache_key TEXT PRIMARY KEY,
                    response_body TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )

            // ★ v1.104 SSH 配置持久化表（重启不丢）
            st.execute(
                """CREATE TABLE IF NOT EXISTS ssh_configs (
                    name TEXT PRIMARY KEY,
                    host TEXT NOT NULL DEFAULT '',
                    port INTEGER NOT NULL DEFAULT 22,
                    username TEXT NOT NULL DEFAULT '',
                    password TEXT NOT NULL DEFAULT '',
                    private_key TEXT NOT NULL DEFAULT '',
                    created_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            // 旧库迁移：缓存表已存在则补列（无则忽略）
            runCatching { st.executeUpdate("ALTER TABLE response_cache ADD COLUMN hit_count INTEGER NOT NULL DEFAULT 0") }
            // ★ v1.232 P0-B Agent 运行状态持久化（重启不丢，实时沙盒面板数据源）
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS agent_runs (
                    id TEXT PRIMARY KEY,
                    channel TEXT NOT NULL DEFAULT '',
                    user_key TEXT NOT NULL DEFAULT '',
                    user_name TEXT NOT NULL DEFAULT '',
                    status TEXT NOT NULL DEFAULT 'running',
                    round INTEGER NOT NULL DEFAULT 0,
                    current_action TEXT NOT NULL DEFAULT '',
                    tool_call TEXT NOT NULL DEFAULT '',
                    tool_result TEXT NOT NULL DEFAULT '',
                    started_at INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )"""
            )
            try { st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_agent_runs_status ON agent_runs(status)") } catch (_: Exception) {}
        }
    }

    private fun seedDefaults() {
        // 默认管理员账号 admin / admin888（首次启动自动创建）
        val count = queryOne("SELECT COUNT(*) FROM users WHERE username='admin'") ?: 0
        if (count == 0L) {
            val hash = org.mindrot.jbcrypt.BCrypt.hashpw("admin888", org.mindrot.jbcrypt.BCrypt.gensalt())
            stmt("INSERT INTO users (username, password_hash, role, display_name, created_at) VALUES ('admin', ?, 'admin', '管理员', ?)", hash, System.currentTimeMillis())
            println("✅ 已创建默认管理员账号：admin / admin888")
        }
    }

    // ============ 通用工具 ============

    private fun stmt(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, arg -> ps.setObject(i + 1, arg) }
            ps.executeUpdate()
        }
    }

    private fun query(sql: String, vararg args: Any?): List<Map<String, Any?>> {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, arg -> ps.setObject(i + 1, arg) }
            ps.executeQuery().use { rs ->
                val cols = rs.metaData.columnCount
                val list = mutableListOf<Map<String, Any?>>()
                while (rs.next()) {
                    val row = mutableMapOf<String, Any?>()
                    for (c in 1..cols) row[rs.getMetaData().getColumnLabel(c)] = rs.getObject(c)
                    list.add(row)
                }
                return list
            }
        }
    }

    private fun queryOne(sql: String, vararg args: Any?): Long? {
        return query(sql, *args).firstOrNull()?.values?.firstOrNull()?.let {
            when (it) {
                is Number -> it.toLong()
                else -> it.toString().toLongOrNull()
            }
        }
    }

    private fun rowToProvider(r: Map<String, Any?>) = Provider(
        id = (r["id"] as Number).toLong(),
        name = r["name"] as? String ?: "",
        type = r["type"] as? String ?: "",
        baseUrl = r["base_url"] as? String ?: "",
        port = r["port"] as? String ?: "",
        apiKey = r["api_key"] as? String,
        isEnabled = (r["is_enabled"] as? Number)?.toInt() == 1,
        orderIndex = (r["order_index"] as? Number)?.toInt() ?: 0,
        chatPath = r["chat_path"] as? String,
        supportsSystemRole = (r["supports_system_role"] as? Number)?.toInt() == 1,
        customId = r["custom_id"] as? String ?: "",
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0,
        isPublic = (r["is_public"] as? Number)?.toInt() == 1
    )

    private fun rowToModel(r: Map<String, Any?>) = AiModel(
        id = (r["id"] as Number).toLong(),
        providerId = (r["provider_id"] as Number).toLong(),
        modelId = r["model_id"] as? String ?: "",
        displayName = r["display_name"] as? String ?: "",
        isDefault = (r["is_default"] as? Number)?.toInt() == 1,
        syncStatus = r["sync_status"] as? String ?: "Pending",
        isEnabled = (r["is_enabled"] as? Number)?.toInt() == 1,
        customAlias = r["custom_alias"] as? String ?: "",
        useProxy = (r["use_proxy"] as? Number)?.toInt() == 1,
        contextWindow = (r["context_window"] as? Number)?.toInt() ?: 4096,
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0,
        isPublic = (r["is_public"] as? Number)?.toInt() == 1,
        price = (r["price"] as? Number)?.toDouble() ?: 0.0,
        authorizedUsers = (r["authorized_users"] as? String ?: "[]").let { s ->
            try { kotlinx.serialization.json.Json.decodeFromString<List<Long>>(s) } catch (_: Exception) { emptyList() }
        },
        supportsVision = (r["supports_vision"] as? Number)?.toInt() == 1,
        supportsAudio = (r["supports_audio"] as? Number)?.toInt() == 1,
        supportsVideo = (r["supports_video"] as? Number)?.toInt() == 1,
        weight = (r["weight"] as? Number)?.toInt() ?: 50
    )

    private fun rowToRoute(r: Map<String, Any?>) = RoutingRule(
        id = (r["id"] as Number).toLong(),
        name = r["name"] as? String ?: "",
        enabled = (r["enabled"] as? Number)?.toInt() == 1,
        priority = (r["priority"] as? Number)?.toInt() ?: 0,
        pathPattern = r["path_pattern"] as? String ?: "",
        modelPattern = r["model_pattern"] as? String ?: "",
        apiKeyPattern = r["api_key_pattern"] as? String ?: "",
        providerId = (r["provider_id"] as? Number)?.toLong(),
        targetModelKey = r["target_model_key"] as? String ?: "",
        action = r["action"] as? String ?: "route",
        blockMessage = r["block_message"] as? String ?: "",
        createdAt = (r["created_at"] as? Number)?.toLong() ?: 0,
        ownerId = (r["owner_id"] as? Number)?.toLong() ?: 0
    )

    // ============ 服务商 ============

    fun getProviders(): List<Provider> =
        query("SELECT * FROM providers ORDER BY order_index").map { rowToProvider(it) }

    fun getProviderById(id: Long): Provider? =
        query("SELECT * FROM providers WHERE id=?", id).firstOrNull()?.let { rowToProvider(it) }

    fun addProvider(p: Provider): Long {
        stmt(
            "INSERT INTO providers (name,type,base_url,port,api_key,is_enabled,order_index,chat_path,supports_system_role,custom_id,owner_id,is_public) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            p.name, p.type, p.baseUrl, p.port, p.apiKey, if (p.isEnabled) 1 else 0, p.orderIndex, p.chatPath, if (p.supportsSystemRole) 1 else 0, p.customId, p.ownerId, if (p.isPublic) 1 else 0
        )
        return lastInsertId()
    }

    fun updateProvider(p: Provider) {
        stmt(
            "UPDATE providers SET name=?,type=?,base_url=?,port=?,api_key=?,is_enabled=?,order_index=?,chat_path=?,supports_system_role=?,custom_id=?,owner_id=?,is_public=? WHERE id=?",
            p.name, p.type, p.baseUrl, p.port, p.apiKey, if (p.isEnabled) 1 else 0, p.orderIndex, p.chatPath, if (p.supportsSystemRole) 1 else 0, p.customId, p.ownerId, if (p.isPublic) 1 else 0, p.id
        )
    }

    fun deleteProvider(id: Long) {
        stmt("DELETE FROM providers WHERE id=?", id)
    }

    /** 仅获取某用户私有服务商 */
    fun getProvidersByOwner(ownerId: Long): List<Provider> =
        query("SELECT * FROM providers WHERE owner_id=? ORDER BY order_index", ownerId).map { rowToProvider(it) }

    /** 系统资源 + 某用户私有资源 */
    fun getVisibleProviders(ownerId: Long): List<Provider> =
        query("SELECT * FROM providers WHERE owner_id=0 OR owner_id=? ORDER BY order_index", ownerId).map { rowToProvider(it) }

    private fun lastInsertId(): Long {
        return queryOne("SELECT last_insert_rowid()") ?: 0
    }

    // ============ 模型 ============

    fun getModels(): List<AiModel> =
        query("SELECT * FROM models ORDER BY id").map { rowToModel(it) }

    fun getEnabledModels(): List<AiModel> =
        query("SELECT * FROM models WHERE is_enabled=1 ORDER BY id").map { rowToModel(it) }

    fun getModelById(id: Long): AiModel? =
        query("SELECT * FROM models WHERE id=?", id).firstOrNull()?.let { rowToModel(it) }

    fun getModelByKey(providerId: Long, modelId: String): AiModel? =
        query("SELECT * FROM models WHERE provider_id=? AND model_id=?", providerId, modelId).firstOrNull()?.let { rowToModel(it) }

    /** ★ v1.172 按别名反查真实模型：customAlias 精确命中（别名=模型的自定义显示名，对外使用时直接映射回真实模型） */
    fun findModelByAlias(alias: String): AiModel? {
        if (alias.isBlank()) return null
        return query("SELECT * FROM models WHERE custom_alias=? AND custom_alias<>'' LIMIT 1", alias).firstOrNull()?.let { rowToModel(it) }
    }

    /** 系统资源 + 某用户私有资源 */
    fun getVisibleModels(ownerId: Long): List<AiModel> =
        query("SELECT * FROM models WHERE owner_id=0 OR owner_id=? ORDER BY id", ownerId).map { rowToModel(it) }

    fun addModel(m: AiModel): Long {
        val authorized = kotlinx.serialization.json.Json.encodeToString(m.authorizedUsers)
        stmt(
            "INSERT INTO models (provider_id,model_id,display_name,is_default,sync_status,is_enabled,custom_alias,use_proxy,context_window,owner_id,is_public,price,authorized_users,supports_vision,supports_audio,supports_video,weight,channel_group) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            m.providerId, m.modelId, m.displayName, if (m.isDefault) 1 else 0, m.syncStatus, if (m.isEnabled) 1 else 0, m.customAlias, if (m.useProxy) 1 else 0, m.contextWindow, m.ownerId, if (m.isPublic) 1 else 0, m.price, authorized, if (m.supportsVision) 1 else 0, if (m.supportsAudio) 1 else 0, if (m.supportsVideo) 1 else 0, m.weight, m.channelGroup
        )
        return lastInsertId()
    }
    fun updateModel(m: AiModel) {
        val authorized = kotlinx.serialization.json.Json.encodeToString(m.authorizedUsers)
        stmt(
            "UPDATE models SET provider_id=?,model_id=?,display_name=?,is_default=?,sync_status=?,is_enabled=?,custom_alias=?,use_proxy=?,context_window=?,owner_id=?,is_public=?,price=?,authorized_users=?,supports_vision=?,supports_audio=?,supports_video=?,weight=?,channel_group=? WHERE id=?",
            m.providerId, m.modelId, m.displayName, if (m.isDefault) 1 else 0, m.syncStatus, if (m.isEnabled) 1 else 0, m.customAlias, if (m.useProxy) 1 else 0, m.contextWindow, m.ownerId, if (m.isPublic) 1 else 0, m.price, authorized, if (m.supportsVision) 1 else 0, if (m.supportsAudio) 1 else 0, if (m.supportsVideo) 1 else 0, m.weight, m.channelGroup, m.id
        )
    }

    fun deleteModel(id: Long) {
        stmt("DELETE FROM models WHERE id=?", id)
    }
    fun deleteModelsByProvider(providerId: Long) {
        stmt("DELETE FROM models WHERE provider_id=?", providerId)
    }

    // ============ 模型隐藏（★ v1.173 按用户隔离，非全局） ============

    /** 表：记录 "哪个用户隐藏了哪个模型"（user_id + model_id 唯一） */
    // ★ v1.245 知识库向量表（语义检索缓存；chunk_index + model 唯一）
    fun ensureKbVecTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS kb_vec (kb_id INTEGER NOT NULL, chunk_id INTEGER NOT NULL, model TEXT NOT NULL, dim INTEGER NOT NULL, vec TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(kb_id, chunk_id, model))") }
    }

    fun createModelHiddenTable() {
        ensureKbVecTable()
        runCatching { stmt("CREATE TABLE IF NOT EXISTS kb_vec (kb_id INTEGER NOT NULL, chunk_id INTEGER NOT NULL, model TEXT NOT NULL, dim INTEGER NOT NULL, vec TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY(kb_id, chunk_id, model))") }
        runCatching { stmt("CREATE TABLE IF NOT EXISTS model_hidden (user_id INTEGER NOT NULL, model_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (user_id, model_id))") }
    }

    /** 用户隐藏的模型ID集合 */
    fun getHiddenModelIds(userId: Long): Set<Long> = runCatching {
        query("SELECT model_id FROM model_hidden WHERE user_id=?", userId)
            .mapNotNull { (it["model_id"] as? Number)?.toLong() }
            .toSet()
    }.getOrDefault(emptySet())

    /** 隐藏模型（幂等） */
    fun hideModel(userId: Long, modelId: Long) {
        createModelHiddenTable()
        stmt("INSERT OR IGNORE INTO model_hidden (user_id, model_id, created_at) VALUES (?,?,?)", userId, modelId, System.currentTimeMillis())
    }

    /** 取消隐藏（幂等） */
    fun unhideModel(userId: Long, modelId: Long) {
        createModelHiddenTable()
        stmt("DELETE FROM model_hidden WHERE user_id=? AND model_id=?", userId, modelId)
    }

    // ============ 会话 ============
    fun getConversations(): List<Conversation> =
        query("SELECT * FROM conversations ORDER BY updated_at DESC").map {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    /** 按用户获取会话（多租户：用户只看自己的） */
    fun getConversationsByUser(userId: Long): List<Conversation> =
        query("SELECT * FROM conversations WHERE user_id=? OR user_id IS NULL ORDER BY updated_at DESC", userId).map {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    fun getConversationById(id: Long): Conversation? =
        query("SELECT * FROM conversations WHERE id=?", id).firstOrNull()?.let {
            Conversation(
                id = (it["id"] as Number).toLong(),
                title = it["title"] as? String ?: "新对话",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0,
                userId = (it["user_id"] as? Number)?.toLong()
            )
        }

    fun addConversation(title: String, userId: Long? = null): Long {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO conversations (title, created_at, updated_at, user_id) VALUES (?,?,?,?)", title, now, now, userId)
        return lastInsertId()
    }

    fun updateConversationTitle(id: Long, title: String) {
        stmt("UPDATE conversations SET title=?, updated_at=? WHERE id=?", title, System.currentTimeMillis(), id)
    }

    fun deleteConversation(id: Long) {
        stmt("DELETE FROM conversations WHERE id=?", id)
    }

    // ============ 消息 ============

    fun getMessagesByConversation(convId: Long): List<ChatMessage> =
        query("SELECT * FROM chat_messages WHERE conversation_id=? ORDER BY id", convId).map {
            ChatMessage(
                id = (it["id"] as Number).toLong(),
                conversationId = (it["conversation_id"] as Number).toLong(),
                role = it["role"] as? String ?: "user",
                content = it["content"] as? String ?: "",
                modelId = it["model_id"] as? String ?: "",
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                parentId = (it["parent_id"] as? Number)?.toLong() ?: 0
            )
        }

    fun addMessage(msg: ChatMessage): Long {
        stmt(
            "INSERT INTO chat_messages (conversation_id, role, content, model_id, created_at, parent_id) VALUES (?,?,?,?,?,?)",
            msg.conversationId, msg.role, msg.content, msg.modelId, msg.createdAt, msg.parentId
        )
        return lastInsertId()
    }

    /** ★ v86 更新消息内容（编辑历史消息用） */
    fun updateChatMessageContent(id: Long, content: String) {
        stmt("UPDATE chat_messages SET content=? WHERE id=?", content, id)
    }

    // ============ 树形对话分支（v86：重生成/编辑历史消息生成分叉） ============

    /** ★ v86 从指定消息截断：删除该消息之后的所有消息（重生成时用） */
    fun truncateMessagesAfter(convId: Long, afterId: Long) {
        stmt("DELETE FROM chat_messages WHERE conversation_id=? AND id>?", convId, afterId)
    }

    /** ★ v86 获取消息链（沿 parent_id 追溯到根的主线消息，用于重生成上下文） */
    fun getMessageChain(messages: List<ChatMessage>, startId: Long): List<ChatMessage> {
        val byId = messages.associateBy { it.id }
        val chain = mutableListOf<ChatMessage>()
        var cur = byId[startId]
        while (cur != null) {
            chain.add(0, cur)
            cur = if (cur.parentId > 0) byId[cur.parentId] else null
        }
        return chain
    }

    // ============ Token 预算上下文压缩（v86：Context Compact） ============

    /** ★ v86 上下文压缩：保留最近 N 条原文，更早的折叠成一段摘要（摘要置于消息流头部，不丢脉络） */
    fun compactContext(convId: Long, keepLast: Int): Boolean {
        val msgs = getMessagesByConversation(convId)
        if (msgs.size <= keepLast + 2) return false  // 不够长不压
        val old = msgs.dropLast(keepLast)
        val recent = msgs.takeLast(keepLast)
        if (old.isEmpty() || recent.isEmpty()) return false
        // 旧消息拼摘要（截断保护：最多 1500 字）
        val oldContent = old.joinToString("\n") { m ->
            "${if (m.role == "user") "用户" else if (m.role == "assistant") "助手" else "系统"}: ${m.content.take(200)}"
        }.take(1500)
        val summary = "【上下文已压缩】以下是更早的对话摘要（继续当前对话，历史细节已折叠）：\n$oldContent"
        // 第一条旧消息改成摘要（id 最小→自然排在头部），其余旧消息删除
        stmt("UPDATE chat_messages SET role='system', content=?, model_id='' WHERE id=?", summary, old.first().id)
        old.drop(1).forEach { m -> stmt("DELETE FROM chat_messages WHERE id=?", m.id) }
        return true
    }

    // ============ 用量统计 ============

    fun addTokenUsage(t: TokenUsage) {
        stmt(
            "INSERT INTO token_usage (model_key,model_name,provider_id,prompt_tokens,completion_tokens,total_tokens,upload_bytes,download_bytes,api_key_label,user_id,cost,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            t.modelKey, t.modelName, t.providerId, t.promptTokens, t.completionTokens, t.totalTokens, t.uploadBytes, t.downloadBytes, t.apiKeyLabel, t.userId, t.cost, t.createdAt
        )
    }

    fun getTokenUsageSummary(): List<Map<String, Any?>> =
        query("SELECT model_key, model_name, provider_id, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost, COUNT(*) as calls FROM token_usage GROUP BY model_key ORDER BY total_tokens DESC")

    /** 按用户维度的用量汇总（商业化）★v1.115 补全 upload/download（之前漏了导致普通用户统计缺列） */
    fun getTokenUsageByUser(userId: Long): List<Map<String, Any?>> =
        query("SELECT model_key, model_name, provider_id, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost, COUNT(*) as calls FROM token_usage WHERE user_id=? GROUP BY model_key ORDER BY total_tokens DESC", userId)

    fun getTokenUsageRecent(limit: Int = 200): List<TokenUsage> =
        query("SELECT * FROM token_usage ORDER BY id DESC LIMIT $limit").map {
            TokenUsage(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                promptTokens = (it["prompt_tokens"] as? Number)?.toLong() ?: 0,
                completionTokens = (it["completion_tokens"] as? Number)?.toLong() ?: 0,
                totalTokens = (it["total_tokens"] as? Number)?.toLong() ?: 0,
                uploadBytes = (it["upload_bytes"] as? Number)?.toLong() ?: 0,
                downloadBytes = (it["download_bytes"] as? Number)?.toLong() ?: 0,
                apiKeyLabel = it["api_key_label"] as? String ?: "",
                userId = (it["user_id"] as? Number)?.toLong() ?: 0,
                cost = (it["cost"] as? Number)?.toDouble() ?: 0.0,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0
            )
        }

    /** 当前用户自己的传输明细（普通用户用量隔离） */
    fun getTokenUsageRecentByUser(userId: Long, limit: Int = 200): List<TokenUsage> =
        query("SELECT * FROM token_usage WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId).map {
            TokenUsage(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                promptTokens = (it["prompt_tokens"] as? Number)?.toLong() ?: 0,
                completionTokens = (it["completion_tokens"] as? Number)?.toLong() ?: 0,
                totalTokens = (it["total_tokens"] as? Number)?.toLong() ?: 0,
                uploadBytes = (it["upload_bytes"] as? Number)?.toLong() ?: 0,
                downloadBytes = (it["download_bytes"] as? Number)?.toLong() ?: 0,
                apiKeyLabel = it["api_key_label"] as? String ?: "",
                userId = (it["user_id"] as? Number)?.toLong() ?: 0,
                cost = (it["cost"] as? Number)?.toDouble() ?: 0.0,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0
            )
        }

    /** 按 API Key 分组的用量（对齐原APP StatsScreen apiKeyUsageRows） */
    fun getTokenUsageByApiKey(): List<Map<String, Any?>> =
        query("SELECT api_key_label, COUNT(*) as calls, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost FROM token_usage WHERE api_key_label != '' GROUP BY api_key_label ORDER BY total_tokens DESC")

    /** 当前用户按 API Key 分组的用量（用户隔离） */
    fun getTokenUsageByApiKeyForUser(userId: Long): List<Map<String, Any?>> =
        query("SELECT api_key_label, COUNT(*) as calls, SUM(prompt_tokens) as prompt_tokens, SUM(completion_tokens) as completion_tokens, SUM(total_tokens) as total_tokens, SUM(upload_bytes) as upload_bytes, SUM(download_bytes) as download_bytes, SUM(cost) as cost FROM token_usage WHERE api_key_label != '' AND user_id=? GROUP BY api_key_label ORDER BY total_tokens DESC", userId)

    fun clearTokenUsage() {
        stmt("DELETE FROM token_usage")
    }

    /** 当前用户清空自己的用量（用户独立清理） */
    fun clearTokenUsageByUser(userId: Long) {
        stmt("DELETE FROM token_usage WHERE user_id=?", userId)
    }

    /** 删除单条用量记录（校验属主：管理员可删任何，普通用户只能删自己的） */
    fun deleteTokenUsage(id: Long, userId: Long? = null): Boolean {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE id=? AND user_id=?" else "DELETE FROM token_usage WHERE id=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, id)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate() > 0
            }
        } catch (_: Exception) { false }
    }

    /** 按模型删除用量（当前用户可见范围；管理员可删任意模型） */
    fun deleteTokenUsageByModel(modelKey: String, userId: Long? = null): Int {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE model_key=? AND user_id=?" else "DELETE FROM token_usage WHERE model_key=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, modelKey)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate()
            }
        } catch (_: Exception) { 0 }
    }

    /** ★ v1.107 按 API Key label 删除用量（管理员可删任意；普通用户删自己的） */
    fun deleteTokenUsageByApiKey(label: String, userId: Long? = null): Int {
        val sql = if (userId != null && userId > 0) "DELETE FROM token_usage WHERE api_key_label=? AND user_id=?" else "DELETE FROM token_usage WHERE api_key_label=?"
        return try {
            conn.prepareStatement(sql).use { ps ->
                ps.setObject(1, label)
                if (userId != null && userId > 0) ps.setObject(2, userId)
                ps.executeUpdate()
            }
        } catch (_: Exception) { 0 }
    }

    // ============ 测速历史 ============

    fun addSpeedHistory(s: SpeedHistory) {
        stmt(
            "INSERT INTO speed_history (model_key,model_name,provider_id,ttft_ms,tps,total_ms,success,measured_at,channel_mask) VALUES (?,?,?,?,?,?,?,?,?)",
            s.modelKey, s.modelName, s.providerId, s.ttftMs, s.tps, s.totalMs, if (s.success) 1 else 0, s.measuredAt, s.channelMask
        )
    }

    /** ★ v1.275 每模型最近一条测速记录（启动预热 healthCache 用，零网络开销） */
    fun getLatestSpeedHistoryPerModel(): List<SpeedHistory> =
        query("SELECT * FROM speed_history WHERE id IN (SELECT MAX(id) FROM speed_history GROUP BY model_key)").map {
            SpeedHistory(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                ttftMs = (it["ttft_ms"] as? Number)?.toInt() ?: 0,
                tps = (it["tps"] as? Number)?.toDouble() ?: 0.0,
                totalMs = (it["total_ms"] as? Number)?.toInt() ?: 0,
                success = (it["success"] as? Number)?.toInt() == 1,
                measuredAt = (it["measured_at"] as? Number)?.toLong() ?: 0,
                channelMask = (it["channel_mask"] as? Number)?.toInt() ?: 0
            )
        }

    fun getSpeedHistoryByModel(modelKey: String, limit: Int = 50): List<SpeedHistory> =
        query("SELECT * FROM speed_history WHERE model_key=? ORDER BY id DESC LIMIT $limit", modelKey).map {
            SpeedHistory(
                id = (it["id"] as Number).toLong(),
                modelKey = it["model_key"] as? String ?: "",
                modelName = it["model_name"] as? String ?: "",
                providerId = (it["provider_id"] as? Number)?.toLong() ?: 0,
                ttftMs = (it["ttft_ms"] as? Number)?.toInt() ?: 0,
                tps = (it["tps"] as? Number)?.toDouble() ?: 0.0,
                totalMs = (it["total_ms"] as? Number)?.toInt() ?: 0,
                success = (it["success"] as? Number)?.toInt() == 1,
                measuredAt = (it["measured_at"] as? Number)?.toLong() ?: 0,
                channelMask = (it["channel_mask"] as? Number)?.toInt() ?: 0
            )
        }

    // ============ 路由规则 ============

    fun getRoutingRules(): List<RoutingRule> =
        query("SELECT * FROM routing_rule ORDER BY priority DESC").map { rowToRoute(it) }

    fun getVisibleRoutingRules(ownerId: Long): List<RoutingRule> =
        query("SELECT * FROM routing_rule WHERE owner_id=0 OR owner_id=? ORDER BY priority DESC", ownerId).map { rowToRoute(it) }

    fun addRoutingRule(r: RoutingRule): Long {
        stmt(
            "INSERT INTO routing_rule (name,enabled,priority,path_pattern,model_pattern,api_key_pattern,provider_id,target_model_key,action,block_message,created_at,owner_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            r.name, if (r.enabled) 1 else 0, r.priority, r.pathPattern, r.modelPattern, r.apiKeyPattern, r.providerId, r.targetModelKey, r.action, r.blockMessage, r.createdAt, r.ownerId
        )
        return lastInsertId()
    }

    fun deleteRoutingRule(id: Long) {
        stmt("DELETE FROM routing_rule WHERE id=?", id)
    }

    // ============ 用户 ============

    fun getUserByUsername(username: String): User? =
        query("SELECT * FROM users WHERE username=?", username).firstOrNull()?.let { rowToUser(it) }

    fun getUserById(id: Long): User? =
        query("SELECT * FROM users WHERE id=?", id).firstOrNull()?.let { rowToUser(it) }

    fun getUserByInviteCode(code: String): User? =
        query("SELECT * FROM users WHERE invite_code=? LIMIT 1", code).firstOrNull()?.let { rowToUser(it) }

    /** 邀请人数（分销） */
    fun getInvitedCount(inviterId: Long): Long =
        queryOne("SELECT COUNT(*) FROM users WHERE inviter_id=?", inviterId) ?: 0

    fun getUsers(): List<User> =
        query("SELECT * FROM users ORDER BY id").map { rowToUser(it) }

    /** 代理的下级用户（自己开的号/邀请的号，按 inviter_id 归属） */
    fun getUsersByInviter(inviterId: Long): List<User> =
        query("SELECT * FROM users WHERE inviter_id=? ORDER BY id", inviterId).map { rowToUser(it) }

    /** 判断某用户是否是当前用户的下级（代理管理校验） */
    fun isSubordinate(parentId: Long, childId: Long): Boolean =
        queryOne("SELECT COUNT(*) FROM users WHERE id=? AND inviter_id=?", childId, parentId)?.let { it > 0 } ?: false

    /** 行转User（含额度/绑定模型/权限/余额） */
    private fun rowToUser(it: Map<String, Any?>): User = User(
        id = (it["id"] as Number).toLong(),
        username = it["username"] as? String ?: "",
        passwordHash = it["password_hash"] as? String ?: "",
        role = it["role"] as? String ?: "user",
        displayName = it["display_name"] as? String ?: "",
        createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
        lastLoginAt = (it["last_login_at"] as? Number)?.toLong() ?: 0,
        quotaLimit = (it["quota_limit"] as? Number)?.toLong() ?: 0,
        quotaUsed = (it["quota_used"] as? Number)?.toLong() ?: 0,
        bindModels = try {
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(it["bind_models"] as? String ?: "[]")
        } catch (_: Exception) { emptyList() },
        permissions = try {
            kotlinx.serialization.json.Json.decodeFromString<List<String>>(it["permissions"] as? String ?: "[]")
        } catch (_: Exception) { emptyList() },
        balance = (it["balance"] as? Number)?.toDouble() ?: 0.0,
        totalRecharge = (it["total_recharge"] as? Number)?.toDouble() ?: 0.0,
        inviterId = (it["inviter_id"] as? Number)?.toLong() ?: 0,
        inviteCode = it["invite_code"] as? String ?: "",
        commissionRate = (it["commission_rate"] as? Number)?.toDouble() ?: 0.1,
        email = it["email"] as? String ?: "",
        notifyEnabled = (it["notify_enabled"] as? Number)?.toInt() == 1,
        plan = it["plan"] as? String ?: "free",
        planExpireAt = (it["plan_expire_at"] as? Number)?.toLong() ?: 0,
        totpSecret = it["totp_secret"] as? String ?: ""
    )

    /** 更新用户绑定邮箱 + 通知开关（个人中心） */
    fun updateUserEmail(userId: Long, email: String, notifyEnabled: Boolean) {
        stmt("UPDATE users SET email=?, notify_enabled=? WHERE id=?", email, if (notifyEnabled) 1 else 0, userId)
    }

    /** ★ v1.166 两步验证：设置/清除 TOTP 密钥 */
    fun setTotpSecret(userId: Long, secret: String) {
        stmt("UPDATE users SET totp_secret=? WHERE id=?", secret, userId)
    }
    fun getTotpSecret(userId: Long): String = getUserById(userId)?.totpSecret ?: ""

    fun updateUserDisplayName(userId: Long, displayName: String) {
        stmt("UPDATE users SET display_name=? WHERE id=?", displayName, userId)
    }

    /** 生成唯一邀请码（用户ID+随机，避免老用户空码/临时码不持久化问题） */
    private fun generateUniqueInviteCode(): String {
        while (true) {
            val rand = (1000 + kotlin.random.Random.nextInt(9000)).toString()
            val code = "QT" + rand + (System.currentTimeMillis() % 100000L).toString().padStart(5, '0')
            if (getUserByInviteCode(code) == null) return code
        }
    }

    /** 确保用户有持久化邀请码：空码时生成并写回（老用户迁移 + 分销中心/个人中心统一） */
    fun ensureInviteCode(userId: Long): String {
        val user = getUserById(userId) ?: return ""
        if (user.inviteCode.isNotBlank()) return user.inviteCode
        val code = generateUniqueInviteCode()
        stmt("UPDATE users SET invite_code=? WHERE id=?", code, userId)
        return code
    }

    /** ★ v1.192 累计佣金收益（balance_log 中 type=commission 的正向总和，充值/消费返佣+模型分成合计） */
    fun getTotalCommission(userId: Long): Double =
        query("SELECT COALESCE(SUM(amount),0) AS s FROM balance_log WHERE user_id=? AND type='commission' AND amount>0", userId)
            .firstOrNull()?.get("s")?.let { (it as? Number)?.toDouble() ?: 0.0 } ?: 0.0

    fun addUser(username: String, passwordHash: String, role: String = "user", displayName: String = "", inviterId: Long = 0): Long {
        // 生成邀请码
        val code = "QT" + (System.currentTimeMillis() % 1000000000L).toString().padStart(9, '0')
        // ★ v1.166 注册默认免费套餐：plan='free' + quota_limit=免费套餐默认额度(10万) + quota_used=0
        //   避免新用户 quota_limit=0 显示「不限额度」而实际免费套餐是 10 万（对齐产品预期）
        val freeQuota = 100000L  // 对齐 plan_defs free 的 quotaLimit
        stmt(
            "INSERT INTO users (username, password_hash, role, display_name, created_at, inviter_id, invite_code, plan, quota_limit, quota_used) VALUES (?,?,?,?,?,?,?,?,?,?)",
            username, passwordHash, role, displayName, System.currentTimeMillis(), inviterId, code, "free", freeQuota, 0L
        )
        return lastInsertId()
    }

fun updateUserLogin(id: Long) {
        stmt("UPDATE users SET last_login_at=? WHERE id=?", System.currentTimeMillis(), id)
    }
    fun updateUserPassword(id: Long, newHash: String) {
        stmt("UPDATE users SET password_hash=? WHERE id=?", newHash, id)
    }

    // ★ v1.166 补全免费用户额度：扫 plan='free' 且 quota_limit<=0 的用户，补为免费套餐额度（对齐免费版 10 万）
    fun fixFreeUserQuotas(): Int {
        val freeQuota = 100000L  // 对齐 plan_defs free 的 quotaLimit
        val rows = query("SELECT id FROM users WHERE plan='free' AND quota_limit<=0")
        rows.forEach { r ->
            val uid = (r["id"] as? Number)?.toLong() ?: return@forEach
            stmt("UPDATE users SET quota_limit=? WHERE id=? AND plan='free' AND quota_limit<=0", freeQuota, uid)
        }
        return rows.size
    }

    fun deleteUser(id: Long) {
        stmt("DELETE FROM users WHERE id=?", id)
    }

    /** 更新用户资料（昵称/角色/额度/绑定模型/权限）★v1.192 增加佣金比例 */
    fun updateUser(user: User) {
        val bindModels = kotlinx.serialization.json.Json.encodeToString(user.bindModels)
        val permissions = kotlinx.serialization.json.Json.encodeToString(user.permissions)
        stmt(
            "UPDATE users SET role=?, display_name=?, quota_limit=?, quota_used=?, bind_models=?, permissions=?, plan=?, plan_expire_at=?, commission_rate=? WHERE id=?",
            user.role, user.displayName, user.quotaLimit, user.quotaUsed, bindModels, permissions, user.plan, user.planExpireAt, user.commissionRate, user.id
        )
    }

    /** 用户额度增加使用量（返回是否超额，超额则拒绝） */
    fun consumeQuota(userId: Long, tokens: Long): Boolean {
        val user = getUserById(userId) ?: return false
        if (user.quotaLimit <= 0) return true  // 不限额度
        if (user.quotaUsed + tokens > user.quotaLimit) return false  // 超额
        stmt("UPDATE users SET quota_used = quota_used + ? WHERE id=?", tokens, userId)
        return true
    }

    // ============ 商业化：余额/充值/扣费 ============

    /** 写余额账单流水（充值/扣费/返佣） */
    fun addBalanceLog(userId: Long, type: String, amount: Double, remark: String) {
        val bal = getUserBalance(userId)
        stmt("INSERT INTO balance_log (user_id,type,amount,balance_after,remark,created_at) VALUES (?,?,?,?,?,?)",
            userId, type, amount, bal, remark, System.currentTimeMillis())
    }

    /** 查询某用户余额账单（按时间倒序） */
    fun getBalanceLogs(userId: Long, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT * FROM balance_log WHERE user_id=? ORDER BY created_at DESC LIMIT $limit", userId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "type" to (row["type"] as? String ?: ""),
                "amount" to ((row["amount"] as? Number)?.toDouble() ?: 0.0),
                "balanceAfter" to ((row["balance_after"] as? Number)?.toDouble() ?: 0.0),
                "remark" to (row["remark"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** 充值（增加余额 + 累计充值 + 给邀请人返佣 + 记流水） */
    fun rechargeBalance(userId: Long, amount: Double): Boolean {
        val user = getUserById(userId) ?: return false
        if (amount < 0) return false
        stmt("UPDATE users SET balance = balance + ?, total_recharge = total_recharge + ? WHERE id=?", amount, amount, userId)
        addBalanceLog(userId, "recharge", amount, "余额充值")
        // 分销返佣：邀请人获得 amount * commissionRate 佣金
        if (user.inviterId > 0 && user.inviterId != userId) {
            val inviter = getUserById(user.inviterId)
            if (inviter != null) {
                val commission = amount * (inviter.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1)
                if (commission > 0) {
                    stmt("UPDATE users SET balance = balance + ? WHERE id=?", commission, user.inviterId)
                    addBalanceLog(user.inviterId, "commission", commission, "下级 ${user.username} 充值返佣")
                }
            }
        }
        return true
    }

    /** 管理员手动扣款（余额扣减，扣成负数也允许标记欠费） */
    fun deductBalanceAdmin(userId: Long, amount: Double): Boolean {
        if (amount <= 0) return false
        stmt("UPDATE users SET balance = balance - ? WHERE id=?", amount, userId)
        addBalanceLog(userId, "admin_deduct", -amount, "管理员扣款")
        return true
    }

    /** ★ v1.107 管理员直接设置余额（精确值） + 累计充值（后台可改） */
    fun setUserBalance(userId: Long, newBalance: Double): Boolean {
        if (newBalance < 0) return false
        val user = getUserById(userId) ?: return false
        val diff = newBalance - user.balance
        stmt("UPDATE users SET balance = ? WHERE id=?", newBalance, userId)
        addBalanceLog(userId, "admin_deduct", diff, if (diff >= 0) "管理员调整余额" else "管理员调整余额")
        return true
    }

    /** ★ v1.107 管理员直接设置累计充值（后台可改） */
    fun setUserTotalRecharge(userId: Long, newTotal: Double): Boolean {
        if (newTotal < 0) return false
        stmt("UPDATE users SET total_recharge = ? WHERE id=?", newTotal, userId)
        return true
    }

    /** 扣费：从余额扣款（精确到分；余额不足返回 false，不允许出现负数）★v1.107 备注带模型名便于对账 */
    fun deductBalance(userId: Long, amount: Double, remark: String = "模型调用扣费"): Boolean {
        if (amount <= 0) return true
        val user = getUserById(userId) ?: return false
        // 用 BigDecimal 精确计算；余额不足则拒绝（不允许负数）
        val bal = BigDecimal(user.balance)
        val amt = BigDecimal(amount)
        if (bal.compareTo(amt) < 0) return false  // 余额不足
        val newBal = bal.subtract(amt)
        stmt("UPDATE users SET balance = ? WHERE id=?", newBal.toDouble(), userId)
        addBalanceLog(userId, "consume", -amount, remark)
        return true
    }

    /** ★ v1.192 消费分佣①：下级消费后给上级（inviter_id）返佣。
     *  在 deductBalance 成功后调用；按上级自己的 commissionRate 比例（默认10%）。
     *  上级不存在/是自己/比例为0 → 不派佣。返回是否派佣成功。 */
    fun payConsumeCommission(childId: Long, amount: Double, remark: String = ""): Boolean {
        if (amount <= 0) return false
        val child = getUserById(childId) ?: return false
        val inviterId = child.inviterId
        if (inviterId <= 0 || inviterId == childId) return false
        val inviter = getUserById(inviterId) ?: return false
        val rate = inviter.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1
        val commission = amount * rate
        if (commission <= 0) return false
        stmt("UPDATE users SET balance = balance + ? WHERE id=?", commission, inviterId)
        addBalanceLog(inviterId, "commission", commission, "下级 ${child.username} 消费返佣${if (remark.isBlank()) "" else "（$remark）"}")
        return true
    }

    /** ★ v1.192 消费分佣②：别人用了某用户添加的模型（model.ownerId>0），给归属者分成。
     *  只在实际消费用户 != 归属者时派佣；按归属者自己的 commissionRate 比例。 */
    fun payModelOwnerShare(ownerId: Long, consumerId: Long, amount: Double, modelName: String): Boolean {
        if (amount <= 0 || ownerId <= 0 || ownerId == consumerId) return false
        val owner = getUserById(ownerId) ?: return false
        val rate = owner.commissionRate.takeIf { it in 0.0..1.0 } ?: 0.1
        val share = amount * rate
        if (share <= 0) return false
        stmt("UPDATE users SET balance = balance + ? WHERE id=?", share, ownerId)
        addBalanceLog(ownerId, "commission", share, "模型归属分成·${modelName}")
        return true
    }

    /** 查询用户余额 */
    fun getUserBalance(userId: Long): Double = getUserById(userId)?.balance ?: 0.0

    // ============ v1.143 充值卡密 ============
    /** 批量生成卡密（返回生成的明文卡密列表） */
    fun genRechargeCards(amount: Double, count: Int, batch: String, createdBy: Long): List<String> {
        val list = mutableListOf<String>()
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = java.util.Random()
        for (i in 1..count.coerceIn(1, 500)) {
            val sb = StringBuilder()
            for (j in 1..16) sb.append(chars[rnd.nextInt(chars.length)])
            val code = "QT" + sb.toString()
            try {
                stmt("INSERT INTO recharge_cards (code,amount,batch,created_by,created_at) VALUES (?,?,?,?,?)",
                    code, amount, batch, createdBy, System.currentTimeMillis())
                list.add(code)
            } catch (_: Exception) {}
        }
        return list
    }
    /** 卡密列表（管理员） */
    fun getRechargeCards(batch: String = "", limit: Int = 200): List<Map<String, Any?>> {
        val sql = if (batch.isBlank()) "SELECT * FROM recharge_cards ORDER BY created_at DESC LIMIT $limit"
                  else "SELECT * FROM recharge_cards WHERE batch=? ORDER BY created_at DESC LIMIT $limit"
        val rows = if (batch.isBlank()) query(sql) else query(sql, batch)
        return rows.map { row ->
            mapOf(
                "code" to (row["code"] as? String ?: ""),
                "amount" to ((row["amount"] as? Number)?.toDouble() ?: 0.0),
                "batch" to (row["batch"] as? String ?: ""),
                "usedBy" to ((row["used_by"] as? Number)?.toLong() ?: 0L),
                "usedAt" to ((row["used_at"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }
    /** 兑换卡密：成功返回充值金额，失败返回 null（无效/已用） */
    fun redeemRechargeCard(code: String, userId: Long): Double? {
        val c = code.trim().uppercase()
        val rows = query("SELECT * FROM recharge_cards WHERE code=?", c)
        val row = rows.firstOrNull() ?: return null
        val usedBy = (row["used_by"] as? Number)?.toLong() ?: 0L
        if (usedBy > 0) return null
        val amount = (row["amount"] as? Number)?.toDouble() ?: return null
        stmt("UPDATE recharge_cards SET used_by=?, used_at=? WHERE code=? AND used_by=0",
            userId, System.currentTimeMillis(), c)
        // 复核：确认本次更新生效（防并发重复兑换）
        val after = query("SELECT used_by FROM recharge_cards WHERE code=?", c).firstOrNull()
        if ((after?.get("used_by") as? Number)?.toLong() != userId) return null
        rechargeBalance(userId, amount)
        addBalanceLog(userId, "card", amount, "卡密充值 " + c)
        return amount
    }

    // ============ v1.146 套餐定义（管理员可自定义增删改） ============
    fun getPlanDefs(onlyEnabled: Boolean = false): List<Map<String, Any?>> {
        val sql = if (onlyEnabled) "SELECT * FROM plan_defs WHERE enabled=1 ORDER BY sort ASC, price ASC"
                  else "SELECT * FROM plan_defs ORDER BY sort ASC, price ASC"
        return query(sql).map { row ->
            mapOf(
                "code" to (row["code"] as? String ?: ""),
                "name" to (row["name"] as? String ?: ""),
                "price" to ((row["price"] as? Number)?.toDouble() ?: 0.0),
                "months" to ((row["months"] as? Number)?.toInt() ?: 1),
                "quotaLimit" to ((row["quota_limit"] as? Number)?.toLong() ?: 0L),
                "rateQps" to ((row["rate_qps"] as? Number)?.toInt() ?: 60),
                "rateDaily" to ((row["rate_daily"] as? Number)?.toInt() ?: 10000),
                "intro" to (row["intro"] as? String ?: ""),
                "sort" to ((row["sort"] as? Number)?.toInt() ?: 0),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1),
                "builtin" to (((row["builtin"] as? Number)?.toInt() ?: 0) == 1)
            )
        }
    }
    fun getPlanDef(code: String): Map<String, Any?>? = getPlanDefs().firstOrNull { it["code"] == code }
    fun upsertPlanDef(code: String, name: String, price: Double, months: Int, quotaLimit: Long, rateQps: Int, rateDaily: Int, intro: String, sort: Int, enabled: Boolean) {
        val exist = query("SELECT code FROM plan_defs WHERE code=?", code).isNotEmpty()
        if (exist) {
            stmt("UPDATE plan_defs SET name=?,price=?,months=?,quota_limit=?,rate_qps=?,rate_daily=?,intro=?,sort=?,enabled=?,updated_at=? WHERE code=?",
                name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, if (enabled) 1 else 0, System.currentTimeMillis(), code)
        } else {
            stmt("INSERT INTO plan_defs (code,name,price,months,quota_limit,rate_qps,rate_daily,intro,sort,enabled,builtin,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                code, name, price, months, quotaLimit, rateQps, rateDaily, intro, sort, if (enabled) 1 else 0, 0, System.currentTimeMillis())
        }
    }
    fun deletePlanDef(code: String): Boolean {
        val row = query("SELECT builtin FROM plan_defs WHERE code=?", code).firstOrNull() ?: return false
        if (((row["builtin"] as? Number)?.toInt() ?: 0) == 1) return false  // 内置不可删
        stmt("DELETE FROM plan_defs WHERE code=?", code)
        return true
    }
    // ============ 人格配置 ============

    fun getPersona(userId: Long): Persona? =
        query("SELECT * FROM persona WHERE user_id=?", userId).firstOrNull()?.let { rowToPersona(it) }

    private fun rowToPersona(it: Map<String, Any?>): Persona = Persona(
        id = (it["id"] as Number).toLong(),
        userId = (it["user_id"] as? Number)?.toLong() ?: 0,
        name = it["name"] as? String ?: "",
        age = it["age"] as? String ?: "",
        personality = it["personality"] as? String ?: "",
        tone = it["tone"] as? String ?: "",
        background = it["background"] as? String ?: "",
        openness = (it["openness"] as? Number)?.toDouble() ?: 0.5,
        conscientiousness = (it["conscientiousness"] as? Number)?.toDouble() ?: 0.5,
        extraversion = (it["extraversion"] as? Number)?.toDouble() ?: 0.5,
        agreeableness = (it["agreeableness"] as? Number)?.toDouble() ?: 0.5,
        neuroticism = (it["neuroticism"] as? Number)?.toDouble() ?: 0.5,
        memoryEnabled = (it["memory_enabled"] as? Number)?.toInt() == 1,
        updatedAt = (it["updated_at"] as? Number)?.toLong() ?: 0
    )

    /** 保存人格配置（不存在则插入） */
    fun savePersona(p: Persona) {
        val now = System.currentTimeMillis()
        val exists = queryOne("SELECT COUNT(*) FROM persona WHERE user_id=?", p.userId) ?: 0
        if (exists > 0) {
            stmt(
                "UPDATE persona SET name=?, age=?, personality=?, tone=?, background=?, openness=?, conscientiousness=?, extraversion=?, agreeableness=?, neuroticism=?, memory_enabled=?, updated_at=? WHERE user_id=?",
                p.name, p.age, p.personality, p.tone, p.background, p.openness, p.conscientiousness, p.extraversion, p.agreeableness, p.neuroticism,
                if (p.memoryEnabled) 1 else 0, now, p.userId
            )
        } else {
            stmt(
                "INSERT INTO persona (user_id,name,age,personality,tone,background,openness,conscientiousness,extraversion,agreeableness,neuroticism,memory_enabled,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                p.userId, p.name, p.age, p.personality, p.tone, p.background, p.openness, p.conscientiousness, p.extraversion, p.agreeableness, p.neuroticism,
                if (p.memoryEnabled) 1 else 0, now
            )
        }
    }

    // ============ ★ v1.194 知识库（RAG：多库/文档/分块） ============

    /** 全部知识库（按 owner 可见：管理员全部；普通用户=带授权逻辑的） */
    fun getKbBases(ownerId: Long = 0L, includeHidden: Boolean = true): List<Map<String, Any?>> {
        val rows = if (ownerId > 0)
            query("SELECT * FROM kb_bases WHERE owner_id=0 OR owner_id=? OR is_public=1 ORDER BY id", ownerId)
        else query("SELECT * FROM kb_bases ORDER BY id")
        return rows.map { row ->
            val kbId = (row["id"] as Number).toLong()
            mapOf(
                "id" to kbId,
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "isPublic" to ((row["is_public"] as? Number)?.toInt() == 1),
                "docCount" to ((row["doc_count"] as? Number)?.toInt() ?: 0),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    fun getKbBaseById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM kb_bases WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "isPublic" to ((row["is_public"] as? Number)?.toInt() == 1),
                "docCount" to ((row["doc_count"] as? Number)?.toInt() ?: 0),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 新建知识库，返回 id */
    fun createKbBase(name: String, description: String, ownerId: Long, isPublic: Boolean): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO kb_bases (name,description,owner_id,is_public,created_at,updated_at) VALUES (?,?,?,?,?,?)",
            name, description, ownerId, if (isPublic) 1 else 0, now, now
        )
        return lastInsertId()
    }

    /** 更新知识库元信息，返回是否成功 */
    fun updateKbBase(id: Long, name: String, description: String, isPublic: Boolean): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM kb_bases WHERE id=?", id) ?: 0
        if (exists == 0L) return false
        stmt("UPDATE kb_bases SET name=?, description=?, is_public=?, updated_at=? WHERE id=?",
            name, description, if (isPublic) 1 else 0, System.currentTimeMillis(), id)
        return true
    }

    /** 删除知识库（连带删文档和分块） */
    fun deleteKbBase(id: Long) {
        stmt("DELETE FROM kb_chunks WHERE kb_id=?", id)
        stmt("DELETE FROM kb_docs WHERE kb_id=?", id)
        stmt("DELETE FROM kb_bases WHERE id=?", id)
    }

    /** 知识库内文档列表 */
    fun getKbDocs(kbId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM kb_docs WHERE kb_id=? ORDER BY id DESC", kbId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "kbId" to kbId,
                "title" to (row["title"] as? String ?: ""),
                "fileName" to (row["file_name"] as? String ?: ""),
                "fileSize" to ((row["file_size"] as? Number)?.toLong() ?: 0L),
                "chunkCount" to ((row["chunk_count"] as? Number)?.toInt() ?: 0),
                "status" to (row["status"] as? String ?: "ok"),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 新增文档（返回 docId） */
    fun addKbDoc(kbId: Long, title: String, fileName: String, fileSize: Long): Long {
        stmt(
            "INSERT INTO kb_docs (kb_id,title,file_name,file_size,status,created_at) VALUES (?,?,?,?,'ok',?)",
            kbId, title, fileName, fileSize, System.currentTimeMillis()
        )
        return lastInsertId()
    }

    /** 写入文档分块（批量），并更新文档/知识库统计 */
    fun addKbChunks(kbId: Long, docId: Long, chunks: List<String>, chunkSize: Int = 500) {
        chunks.forEachIndexed { i, c ->
            if (c.isNotBlank()) {
                stmt("INSERT INTO kb_chunks (kb_id,doc_id,chunk_index,content,tokens,created_at) VALUES (?,?,?,?,?,?)",
                    kbId, docId, i, c.take(chunkSize * 3), com.qitong.gateway.kb.KBEngine.estimateTokens(c), System.currentTimeMillis())
            }
        }
        // 更新统计
        val ck = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE doc_id=?", docId) ?: 0
        val ckAll = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE kb_id=?", kbId) ?: 0
        val dc = queryOne("SELECT COUNT(*) FROM kb_docs WHERE kb_id=?", kbId) ?: 0
        stmt("UPDATE kb_docs SET chunk_count=? WHERE id=?", ck, docId)
        stmt("UPDATE kb_bases SET doc_count=?, chunk_count=?, updated_at=? WHERE id=?", dc, ckAll, System.currentTimeMillis(), kbId)
    }

    /** 删除单个文档（连带分块 + 更新统计） */
    // ============ ★ v1.247 消息渠道（飞书/钉钉/Slack/Discord/自定义 Webhook） ============

    fun ensureChannelTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channels (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, type TEXT NOT NULL, webhook_url TEXT NOT NULL DEFAULT '', secret TEXT NOT NULL DEFAULT '', ai_enabled INTEGER NOT NULL DEFAULT 1, created_at INTEGER NOT NULL)") }
    }

    fun getChannels(): List<Map<String, Any?>> = runCatching {
        ensureChannelTable()
        query("SELECT * FROM channels ORDER BY id DESC").map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "name" to (r["name"] as? String ?: ""),
                "type" to (r["type"] as? String ?: "custom"),
                "webhookUrl" to (r["webhook_url"] as? String ?: ""),
                "secret" to (r["secret"] as? String ?: ""),
                "aiEnabled" to ((r["ai_enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((r["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun getChannelById(id: Long): Map<String, Any?>? = getChannels().firstOrNull { (it["id"] as Long) == id }

    fun saveChannel(id: Long, name: String, type: String, webhookUrl: String, secret: String, aiEnabled: Boolean): Long {
        ensureChannelTable()
        return if (id > 0) {
            stmt("UPDATE channels SET name=?, type=?, webhook_url=?, secret=?, ai_enabled=? WHERE id=?", name, type, webhookUrl, secret, if (aiEnabled) 1 else 0, id)
            id
        } else {
            stmt("INSERT INTO channels (name,type,webhook_url,secret,ai_enabled,created_at) VALUES (?,?,?,?,?,?)", name, type, webhookUrl, secret, if (aiEnabled) 1 else 0, System.currentTimeMillis())
            lastInsertId()
        }
    }

    fun deleteChannel(id: Long) { ensureChannelTable(); stmt("DELETE FROM channels WHERE id=?", id) }

    fun ensureChannelScheduleTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channel_schedules (id INTEGER PRIMARY KEY AUTOINCREMENT, channel_id INTEGER NOT NULL, name TEXT NOT NULL, cron TEXT NOT NULL, content TEXT NOT NULL DEFAULT '', ai_prompt TEXT NOT NULL DEFAULT '', target_type TEXT NOT NULL DEFAULT 'channel', target_id TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1, last_run INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN ai_prompt TEXT NOT NULL DEFAULT ''") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN target_type TEXT NOT NULL DEFAULT 'channel'") }
        runCatching { stmt("ALTER TABLE channel_schedules ADD COLUMN target_id TEXT NOT NULL DEFAULT ''") }
    }

    fun getChannelSchedules(channelId: Long = 0L): List<Map<String, Any?>> = runCatching {
        ensureChannelScheduleTable()
        val sql = if (channelId > 0) "SELECT * FROM channel_schedules WHERE channel_id=? ORDER BY id" else "SELECT * FROM channel_schedules ORDER BY id"
        val rs = if (channelId > 0) query(sql, channelId) else query(sql)
        rs.map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "channelId" to ((r["channel_id"] as Number).toLong()),
                "name" to (r["name"] as? String ?: ""),
                "cron" to (r["cron"] as? String ?: ""),
                "content" to (r["content"] as? String ?: ""),
                "aiPrompt" to (r["ai_prompt"] as? String ?: ""),
                "targetType" to (r["target_type"] as? String ?: "channel"),
                "targetId" to (r["target_id"] as? String ?: ""),
                "enabled" to ((r["enabled"] as? Number)?.toInt() == 1),
                "lastRun" to ((r["last_run"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())

    fun saveChannelSchedule(id: Long, channelId: Long, name: String, cron: String, content: String, aiPrompt: String, targetType: String, targetId: String, enabled: Boolean): Long {
        ensureChannelScheduleTable()
        return if (id > 0) {
            stmt("UPDATE channel_schedules SET channel_id=?, name=?, cron=?, content=?, ai_prompt=?, target_type=?, target_id=?, enabled=? WHERE id=?", channelId, name, cron, content, aiPrompt, targetType, targetId, if (enabled) 1 else 0, id)
            id
        } else {
            stmt("INSERT INTO channel_schedules (channel_id,name,cron,content,ai_prompt,target_type,target_id,enabled,last_run,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)", channelId, name, cron, content, aiPrompt, targetType, targetId, if (enabled) 1 else 0, 0L, System.currentTimeMillis())
            lastInsertId()
        }
    }

    fun deleteChannelSchedule(id: Long) { ensureChannelScheduleTable(); stmt("DELETE FROM channel_schedules WHERE id=?", id) }

    fun markChannelScheduleRun(id: Long, ts: Long) { ensureChannelScheduleTable(); stmt("UPDATE channel_schedules SET last_run=? WHERE id=?", ts, id) }

    fun ensureChannelLogTable() {
        runCatching { stmt("CREATE TABLE IF NOT EXISTS channel_logs (id INTEGER PRIMARY KEY AUTOINCREMENT, channel_id INTEGER NOT NULL, direction TEXT NOT NULL, text TEXT NOT NULL, ok INTEGER NOT NULL DEFAULT 1, detail TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL)") }
    }

    fun addChannelLog(channelId: Long, direction: String, text: String, ok: Boolean, detail: String = "") {
        ensureChannelLogTable()
        runCatching { stmt("INSERT INTO channel_logs (channel_id,direction,text,ok,detail,created_at) VALUES (?,?,?,?,?,?)", channelId, direction, text.take(1000), if (ok) 1 else 0, detail.take(500), System.currentTimeMillis()) }
        runCatching { stmt("DELETE FROM channel_logs WHERE id NOT IN (SELECT id FROM channel_logs ORDER BY id DESC LIMIT 2000)") }
    }

    fun getChannelLogs(channelId: Long, limit: Int = 50): List<Map<String, Any?>> = runCatching {
        ensureChannelLogTable()
        query("SELECT * FROM channel_logs WHERE channel_id=? ORDER BY id DESC LIMIT ${limit.coerceIn(1, 500)}", channelId).map { r ->
            mapOf(
                "id" to ((r["id"] as Number).toLong()),
                "direction" to (r["direction"] as? String ?: ""),
                "text" to (r["text"] as? String ?: ""),
                "ok" to ((r["ok"] as? Number)?.toInt() == 1),
                "detail" to (r["detail"] as? String ?: ""),
                "createdAt" to ((r["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }.getOrDefault(emptyList())



    fun deleteKbDoc(docId: Long, kbId: Long) {
        stmt("DELETE FROM kb_chunks WHERE doc_id=?", docId)
        stmt("DELETE FROM kb_docs WHERE id=?", docId)
        val ckAll = queryOne("SELECT COUNT(*) FROM kb_chunks WHERE kb_id=?", kbId) ?: 0
        val dc = queryOne("SELECT COUNT(*) FROM kb_docs WHERE kb_id=?", kbId) ?: 0
        stmt("UPDATE kb_bases SET doc_count=?, chunk_count=?, updated_at=? WHERE id=?", dc, ckAll, System.currentTimeMillis(), kbId)
    }

    /** 清空文档（重建用） */
    fun clearKbDocs(kbId: Long) {
        stmt("DELETE FROM kb_chunks WHERE kb_id=?", kbId)
        stmt("DELETE FROM kb_docs WHERE kb_id=?", kbId)
        stmt("UPDATE kb_bases SET doc_count=0, chunk_count=0, updated_at=? WHERE id=?", System.currentTimeMillis(), kbId)
    }

    /** 获取知识库全部分块（检索用；带 docTitle 便于展示出处） */
    fun getKbChunks(kbId: Long, limit: Int = 2000): List<Map<String, Any?>> =
        query("SELECT c.*, d.title AS doc_title FROM kb_chunks c LEFT JOIN kb_docs d ON c.doc_id=d.id WHERE c.kb_id=? ORDER BY c.chunk_index LIMIT $limit", kbId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "kbId" to kbId,
                "docId" to ((row["doc_id"] as? Number)?.toLong() ?: 0L),
                "chunkIndex" to ((row["chunk_index"] as? Number)?.toInt() ?: 0),
                "content" to (row["content"] as? String ?: ""),
                "tokens" to ((row["tokens"] as? Number)?.toInt() ?: 0),
                "docTitle" to (row["doc_title"] as? String ?: "")
            )
        }

    /** ★ v1.245 读取某知识库已缓存的向量（chunkIndex → 向量） */
    fun getKbVectors(kbId: Long, model: String): MutableMap<Long, DoubleArray> {
        val out = HashMap<Long, DoubleArray>()
        query("SELECT chunk_id, vec FROM kb_vec WHERE kb_id=? AND model=?", kbId, model).forEach { row ->
            val idx = (row["chunk_id"] as? Number)?.toLong() ?: return@forEach
            val parts = (row["vec"] as? String ?: "").split(',')
            if (parts.size > 1) {
                val arr = parts.mapNotNull { it.toDoubleOrNull() }.toDoubleArray()
                if (arr.isNotEmpty()) out[idx] = arr
            }
        }
        return out
    }

    /** ★ v1.245 保存向量缓存（覆盖写） */
    fun saveKbVectors(kbId: Long, model: String, vectors: Map<Long, DoubleArray>) {
        val now = System.currentTimeMillis()
        vectors.forEach { (cid, v) ->
            runCatching {
                stmt("INSERT OR REPLACE INTO kb_vec (kb_id,chunk_id,model,dim,vec,created_at) VALUES (?,?,?,?,?,?)",
                    kbId, cid, model, v.size, v.joinToString(","), now)
            }
        }
    }

    /** ★ v1.245 清理知识库向量缓存（文档变更/删除时调用） */
    fun clearKbVectors(kbId: Long) {
        runCatching { stmt("DELETE FROM kb_vec WHERE kb_id=?", kbId) }
    }

    /** 跨库检索（沙盒 kb_search 支持多个 kb 逗号分隔） */
    fun searchKbAcross(kbIds: List<Long>, query: String, topKPerKb: Int = 3): List<Map<String, Any?>> {
        if (kbIds.isEmpty()) return emptyList()
        val results = mutableListOf<Map<String, Any?>>()
        for (kid in kbIds) {
            runCatching {
                val r = com.qitong.gateway.kb.KBEngine.search(this, kid, query, topKPerKb)
                val kbName = getKbBaseById(kid)?.get("name") as? String ?: "库$kid"
                r.forEach { res ->
                    results.add(mapOf(
                        "kbId" to kid,
                        "kbName" to kbName,
                        "content" to (res["content"] as? String ?: ""),
                        "docTitle" to (res["docTitle"] as? String ?: ""),
                        "score" to (res["score"] as? Double ?: 0.0)
                    ))
                }
            }
        }
        return results.sortedByDescending { it["score"] as? Double ?: 0.0 }
    }

    // ============ ★ v1.195 多子 Agent 任务（subagent_tasks） ============

    /** 新增子任务（返回任务ID） */
    fun addSubagentTask(parentUserId: Long, parentChannel: String, parentSession: String, agentName: String, taskDesc: String, model: String = "qtai-sj"): Long {
        stmt(
            "INSERT INTO subagent_tasks (parent_user_id,parent_channel,parent_session,agent_name,task_desc,model,status,created_at) VALUES (?,?,?,?,?,?,?,?)",
            parentUserId, parentChannel, parentSession, agentName, taskDesc, model, "running", System.currentTimeMillis()
        )
        return lastInsertId()
    }

    /** 完成子任务（成功/失败） */
    fun finishSubagentTask(id: Long, success: Boolean, result: String = "", error: String = "") {
        stmt(
            "UPDATE subagent_tasks SET status=?, result=?, error=?, finished_at=? WHERE id=?",
            if (success) "done" else "failed", result, error, System.currentTimeMillis(), id
        )
    }

    /** 查子任务（按父用户/状态过滤） */
    fun getSubagentTasks(parentUserId: Long = 0L, status: String? = null, limit: Int = 20): List<Map<String, Any?>> {
        val conds = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (parentUserId > 0) { conds.add("parent_user_id=?"); args.add(parentUserId) }
        if (status != null) { conds.add("status=?"); args.add(status) }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        val rows = query("SELECT * FROM subagent_tasks$where ORDER BY id DESC LIMIT $limit", *args.toTypedArray())
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "parentUserId" to ((row["parent_user_id"] as? Number)?.toLong() ?: 0L),
                "parentChannel" to (row["parent_channel"] as? String ?: ""),
                "parentSession" to (row["parent_session"] as? String ?: ""),
                "agentName" to (row["agent_name"] as? String ?: "subagent"),
                "taskDesc" to (row["task_desc"] as? String ?: ""),
                "model" to (row["model"] as? String ?: "qtai-sj"),
                "status" to (row["status"] as? String ?: "running"),
                "result" to (row["result"] as? String ?: ""),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "finishedAt" to ((row["finished_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 查单个子任务 */
    fun getSubagentTaskById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM subagent_tasks WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "parentUserId" to ((row["parent_user_id"] as? Number)?.toLong() ?: 0L),
                "parentChannel" to (row["parent_channel"] as? String ?: ""),
                "parentSession" to (row["parent_session"] as? String ?: ""),
                "agentName" to (row["agent_name"] as? String ?: "subagent"),
                "taskDesc" to (row["task_desc"] as? String ?: ""),
                "model" to (row["model"] as? String ?: "qtai-sj"),
                "status" to (row["status"] as? String ?: "running"),
                "result" to (row["result"] as? String ?: ""),
                "error" to (row["error"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L),
                "finishedAt" to ((row["finished_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 删除子任务（清理） */
    fun deleteSubagentTask(id: Long) { stmt("DELETE FROM subagent_tasks WHERE id=?", id) }

    // ============ 大脑记忆（按用户隔离） ============

    /** ★ v1.166 统计用户记忆条数（滚动摘要触发用，不触发 accessCount） */
    fun getMemoriesCount(userId: Long): Int =
        (queryOne("SELECT COUNT(*) FROM brain_memory WHERE user_id=?", userId) as? Number)?.toInt() ?: 0

    /** ★ v1.166 读取最近 N 条记忆内容（滚动摘要用，不触发 accessCount） */
    fun getMemoriesForSummary(userId: Long, limit: Int = 5): List<String> =
        query("SELECT content FROM brain_memory WHERE user_id=? ORDER BY timestamp DESC LIMIT $limit", userId)
            .map { (it["content"] as? String).orEmpty() }
            .filter { it.isNotBlank() }

    /** ★ v1.166 读取用户记忆（注入用）：带日期来源标记，让模型分清「历史」和「当下」
     *  对齐大脑模块建议 1/2：注入格式 【历史记忆·日期】内容；accessCount 命中即 +1 */
    fun getMemories(userId: Long, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT * FROM brain_memory WHERE user_id=? ORDER BY importance DESC, timestamp DESC LIMIT $limit", userId).map {
            val mid = (it["id"] as Number).toLong()
            // ★ 命中即 +1（建议2：让 accessCount 真正增长，long 层不再做空壳）
            runCatching { stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", mid) }
            mapOf(
                "id" to mid,
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0) + 1,
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to (it["tags"] as? String ?: ""),
                "modelId" to (it["model_id"] as? String ?: "")
            )
        }

    // ★ v1.168 场景隔离：绑定账号的 QQ 记忆按场景 tag 读写（私聊 tags=qq_c2c / 群聊 tags=qq_group:{groupOpenid}）
    fun getMemoriesByTag(userId: Long, tag: String, limit: Int = 8): List<Map<String, Any?>> =
        query("SELECT * FROM brain_memory WHERE user_id=? AND tags=? ORDER BY importance DESC, timestamp DESC LIMIT $limit", userId, tag).map {
            val mid = (it["id"] as Number).toLong()
            runCatching { stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", mid) }
            mapOf(
                "id" to mid,
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0) + 1,
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to (it["tags"] as? String ?: ""),
                "modelId" to (it["model_id"] as? String ?: "")
            )
        }
    fun getMemorySummariesByTag(userId: Long, tag: String, limit: Int = 3): List<Map<String, Any?>> =
        query("SELECT * FROM memory_summary WHERE user_id=? AND tags=? ORDER BY created_at DESC LIMIT $limit", userId, tag).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "tags" to (it["tags"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    /** ★ v1.166 记忆淘汰：importance 优先 + 时间兜底（不再纯 takeLast 砍高分）
     *  对齐大脑模块建议 6：重要性评分真正参与淘汰，importance>=7 的记忆不会被普通对话挤掉 */
    fun trimMemories(userId: Long, max: Int) {
        val total = queryOne("SELECT COUNT(*) FROM brain_memory WHERE user_id=?", userId)?.toInt() ?: 0
        if (total <= max) return
        // 高分保护段：importance>=7 全保留；剩余名额按时间最新保留
        val high = query("SELECT id FROM brain_memory WHERE user_id=? AND importance>=7 ORDER BY timestamp DESC", userId)
        val keepIds = high.map { (it["id"] as Number).toLong() }.toMutableList()
        val remain = max - keepIds.size
        if (remain > 0) {
            val rest = query("SELECT id FROM brain_memory WHERE user_id=? AND importance<7 ORDER BY timestamp DESC LIMIT $remain", userId)
            keepIds.addAll(rest.map { (it["id"] as Number).toLong() })
        }
        // 删除不在保留名单的
        if (keepIds.isEmpty()) {
            stmt("DELETE FROM brain_memory WHERE user_id=?", userId)
        } else {
            val placeholders = keepIds.joinToString(",") { "?" }
            stmt("DELETE FROM brain_memory WHERE user_id=? AND id NOT IN ($placeholders)", userId, *keepIds.toTypedArray())
        }
    }

    /** ★ v1.166 滚动摘要表：每 N 轮把对话压成结构化摘要（token 降一个数量级，对齐大脑模块建议 3） */
    fun addMemorySummary(userId: Long, content: String, tags: String = ""): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO memory_summary (user_id,content,tags,created_at) VALUES (?,?,?,?)",
            userId, content.take(800), tags, now
        )
        // 每用户只保留最近 8 条摘要
        val total = queryOne("SELECT COUNT(*) FROM memory_summary WHERE user_id=?", userId)?.toInt() ?: 0
        if (total > 8) {
            val oldIds = query("SELECT id FROM memory_summary WHERE user_id=? ORDER BY created_at DESC LIMIT $total", userId)
                .map { (it["id"] as Number).toLong() }
            oldIds.takeLast(total - 8).forEach { stmt("DELETE FROM memory_summary WHERE id=?", it) }
        }
        return lastInsertId()
    }

    /** ★ v1.166 读取最近 N 条滚动摘要（注入用，比原文堆叠省 token） */
    fun getMemorySummaries(userId: Long, limit: Int = 3): List<Map<String, Any?>> =
        query("SELECT * FROM memory_summary WHERE user_id=? ORDER BY created_at DESC LIMIT $limit", userId).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "tags" to (it["tags"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** ★ v1.166 记忆重要性弱规则：关键词命中 +1（基线 5，不超过 9，避免「记住很重要」就永久霸位） */
    fun calcImportance(content: String, base: Int = 5): Int {
        val keywords = listOf("很重要", "记住", "务必", "关键", "密码", "账号", " deadline", "截止", "提醒", "别忘")
        val hit = keywords.count { content.contains(it, true) }
        return (base + hit).coerceAtMost(9)
    }

    // ============ ★ v1.177 记忆智能化：个人信息识别 + 主动回忆 ============

    /**
     * 识别消息是否为「高价值个人信息」（名字/职业/喜好/习惯/家庭/身份/联系方式等）。
     * 命中则返回该信息的类型标签（如 name/job/hobby/habit/family/contact/agree），否则返回 null。
     * 规则驱动（够用且不依赖模型），命中信息存为 type=long 长期记忆、importance 高。
     */
    fun classifyPersonalInfo(content: String): String? {
        val c = content.trim()
        if (c.length < 2 || c.length > 80) return null   // 太短/太长不算
        // 名字：我叫/我是/你可以叫我/叫我（不含"我是谁"这类疑问）
        if (Regex("""(我叫|我的名字是|你可以叫我|叫我|别人叫我|朋友叫我)[\s:：]?[\u4e00-\u9fa5A-Za-z]{1,12}""").containsMatchIn(c) && !c.contains("?")) return "name"
        // 自我介绍句式：我是[职业/身份]（我是学生/我是程序员/我是老师）
        if (Regex("""我是(一名|一个|个)?[\u4e00-\u9fa5A-Za-z]{1,10}(生|师|员|工|医生|护士|工程师|程序员|设计师|学生|老师|老板|宝妈)?$""").containsMatchIn(c)) return "identity"
        // 职业：做...工作 / 在...上班 / 干...
        if (Regex("""(做|干|从事|负责|现在的职业是)[\s:：]?[\u4e00-\u9fa5A-Za-z]{1,14}(工作|行业|职业)?""").containsMatchIn(c) || c.contains("上班") || c.contains("的职业是")) return "job"
        // 喜好：我喜欢/爱/最爱/喜欢[xx] / 不太喜欢
        if (Regex("""(我喜欢|我爱|我超喜欢|最爱|我最爱|特别喜欢|超爱)[\s:：]?[\u4e00-\u9fa5A-Za-z0-9]{1,16}""").containsMatchIn(c) || c.contains("我喜欢")) return "hobby"
        // 习惯/日常：我习惯/我一般/我每天/我经常/我通常
        if (Regex("""(我习惯|我一般|我每天|我经常|我通常|我平时|我总爱)[\s:：]?[\u4e00-\u9fa5A-Za-z0-9]{1,20}""").containsMatchIn(c)) return "habit"
        // 家庭/情感：我家人/我爸妈/我孩子/我对象/我老公/我老婆/我家
        if (Regex("""(我家人|我爸爸|我妈妈|我爸妈|我孩子|我儿子|我女儿|我对象|我老公|我老婆|我男|我女|我家里|我家)""").containsMatchIn(c)) return "family"
        // 联系方式/账号：我QQ/我微信/我电话/我邮箱
        if (Regex("""(我QQ|我的QQ|我微信|我的微信|我电话|我的电话|我邮箱|我的邮箱|我手机|我的手机)""").containsMatchIn(c)) return "contact"
        // 重要约定：答应/说好/约定/一起（含"下次/明天/到时候"）
        if (Regex("""(说好了|答应你|约定|下次一定|说好|一言为定|改天|有空一起)""").containsMatchIn(c)) return "agree"
        return null
    }

    /**
     * ★ 主动回忆：按回顾关键词命中记忆，返回格式化的「回忆注入」文本。
     * 触发词：上次/之前/以前/我记得/还记得/你叫什么/我叫什么/我们说好/约定。
     * 只返回 importance 高 + 最近访问的记忆，控制条数防刷屏。
     */
    fun recallMemories(userId: Long, message: String, limit: Int = 3): String {
        if (userId <= 0) return ""
        val triggers = listOf("上次", "之前", "以前", "我还记得", "你记得", "还记得", "说好", "约定", "我们说", "我叫什么", "你叫什么")
        if (!triggers.any { message.contains(it, true) }) return ""
        // 从消息里提取可能的回忆关键词（去掉停用词后取实词片段，最多取 2 个）
        val words = message.replace(Regex("[，。！？、,.!?\\s：:]+"), " ")
            .split(" ")
            .map { it.trim() }
            .filter { it.length >= 2 && !triggers.contains(it) }
            .take(2)
        // 构造查询：base 条件（高价值记忆） + 每个关键词 AND (content LIKE ? OR title LIKE ?)
        val cond = StringBuilder("user_id=? AND (type='long' OR importance>=6)")
        val args = mutableListOf<Any>(userId)
        for (w in words) {
            cond.append(" AND (content LIKE ? OR title LIKE ?)")
            args.add("%$w%")
            args.add("%$w%")
        }
        val rows = try {
            query(
                "SELECT content FROM brain_memory WHERE $cond ORDER BY importance DESC, access_count DESC, timestamp DESC LIMIT $limit",
                *args.toTypedArray()
            )
        } catch (_: Exception) { emptyList() }
        if (rows.isEmpty()) return ""
        return rows.map { "【回忆】${(it["content"] as? String ?: "").take(60)}" }.joinToString("\n")
    }

    /** 按 ID 批量取记忆内容（主动回忆命中后组装注入用） */
    fun getMemoriesByIds(ids: List<Long>): List<Map<String, Any?>> {
        if (ids.isEmpty()) return emptyList()
        val idsStr = ids.joinToString(",")
        return try {
            query("SELECT * FROM brain_memory WHERE id IN ($idsStr)").map {
                mapOf(
                    "id" to ((it["id"] as Number).toLong()),
                    "title" to (it["title"] as? String ?: ""),
                    "content" to (it["content"] as? String ?: ""),
                    "type" to (it["type"] as? String ?: "short"),
                    "importance" to ((it["importance"] as? Number)?.toInt() ?: 5)
                )
            }
        } catch (_: Exception) { emptyList() }
    }

    /** ★ v1.166 获取全部记忆（管理员用）：含账号记忆 + QQ/微信/群 来源记忆，备注来源标签
     *  ★ v1.161 记忆隔离升级：管理员默认只返回自己的账号记忆；传 userId 查指定账号、传 openid/botId 查指定渠道用户 */
    fun getAllMemories(
        limit: Int = 500,
        userId: Long = 0L,
        openid: String = "",
        botId: Long = 0L
    ): List<Map<String, Any?>> {
        val where = StringBuilder("1=1")
        val args = mutableListOf<Any>()
        if (userId > 0) { where.append(" AND user_id=?"); args.add(userId) }
        if (openid.isNotBlank()) {
            // 微信记忆 tags=wx:{openid} 或 wx:{botId}:{openid}；QQ记忆 tags=qq:{openid}
            where.append(" AND (tags=? OR tags=? OR tags=?)")
            args.add("qq:$openid"); args.add("wx:$openid"); args.add("wx:$botId:$openid")
        }
        if (botId > 0) {
            where.append(" AND tags LIKE ?")
            args.add("wx:$botId:%")
        }
        val sql = "SELECT * FROM brain_memory WHERE $where ORDER BY importance DESC, timestamp DESC LIMIT $limit"
        return query(sql, *args.toTypedArray()).map { it ->
            val tags = (it["tags"] as? String ?: "")
            // 解析来源备注：qq:openid → QQ用户openid；wx:openid/wx:botId:openid → 微信用户openid；group:xxx → 群xxx；空 → 账号记忆
            val sourceNote = when {
                tags.startsWith("qq:") -> "QQ用户 ${tags.removePrefix("qq:")}"
                tags.startsWith("wx:") -> {
                    val wxId = tags.removePrefix("wx:")
                    if (wxId.contains(":")) "微信用户 ${wxId.substringAfter(":")}（bot#${wxId.substringBefore(":")}）" else "微信用户 $wxId"
                }
                tags.startsWith("group:") -> "QQ群 ${tags.removePrefix("group:")}"
                else -> "账号记忆"
            }
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "type" to (it["type"] as? String ?: "short"),
                "emotion" to (it["emotion"] as? String ?: "neutral"),
                "importance" to ((it["importance"] as? Number)?.toInt() ?: 5),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0),
                "accessCount" to ((it["access_count"] as? Number)?.toInt() ?: 0),
                "source" to (it["source"] as? String ?: "chat"),
                "tags" to tags,
                "modelId" to (it["model_id"] as? String ?: ""),
                "sourceNote" to sourceNote
            )
        }
    }

    /** v47 记忆命中计数：记忆被使用时 access_count+1，返回新计数 */
    fun bumpMemoryAccess(id: Long): Int {
        stmt("UPDATE brain_memory SET access_count=access_count+1 WHERE id=?", id)
        return queryOne("SELECT access_count FROM brain_memory WHERE id=?", id)?.toInt() ?: 0
    }

    /** v47 高频记忆提升：access_count>=5 的记忆（可注入系统提示词） */
    fun getPromotedMemories(userId: Long, minHits: Int = 5, limit: Int = 10): List<String> =
        query("SELECT content FROM brain_memory WHERE user_id=? AND access_count>=? ORDER BY access_count DESC, importance DESC LIMIT $limit", userId, minHits)
            .map { (it["content"] as? String).orEmpty() }
            .filter { it.isNotBlank() }
    fun addMemory(userId: Long, title: String, content: String, type: String, emotion: String, importance: Int, source: String, tags: String, modelId: String): Long {
        val now = System.currentTimeMillis()
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,?,?,?)",
            userId, title, content, type, emotion, importance, now, source, tags, modelId
        )
        val id = lastInsertId()
        // ★ v1.183 记忆沉淀事件发布：三渠道（内置聊天/QQ/微信）统一在此发布 MEMORY_SAVED 事件
        //   订阅者可联动首页系统动态/审计统计/用户画像，事件总线由 v1.178 管道装配挂载，无订阅者零开销
        if (importance >= 5) {
            try {
                com.qitong.gateway.pipeline.GatewayEventBus.publish(
                    com.qitong.gateway.pipeline.GatewayEventBus.Events.MEMORY_SAVED,
                    mapOf(
                        "userId" to userId, "title" to title, "content" to content.take(120),
                        "type" to type, "importance" to importance, "source" to source
                    )
                )
            } catch (_: Exception) { /* 事件发布失败不影响记忆落库 */ }
        }
        return id
    }

    // ============ 响应缓存（v92：同请求短时间命中直接返回，省 token 省延迟） ============

    fun getResponseCache(cacheKey: String, maxAgeMs: Long = 5 * 60 * 1000L): String? {
        // queryOne 只返回 Long，这里用 query 取字符串
        val rows = query("SELECT response_body FROM response_cache WHERE cache_key=? AND created_at>?", cacheKey, System.currentTimeMillis() - maxAgeMs)
        val body = rows.firstOrNull()?.get("response_body") as? String
        if (body.isNullOrBlank()) return null
        // 命中则计数 +1（异步忽略失败）
        runCatching { stmt("UPDATE response_cache SET hit_count=hit_count+1 WHERE cache_key=?", cacheKey) }
        return body
    }

    fun putResponseCache(cacheKey: String, responseBody: String) {
        stmt(
            "INSERT INTO response_cache (cache_key,response_body,created_at,hit_count) VALUES (?,?,?,0) ON CONFLICT(cache_key) DO UPDATE SET response_body=excluded.response_body, created_at=excluded.created_at",
            cacheKey, responseBody, System.currentTimeMillis()
        )
    }

    fun clearResponseCache() {
        stmt("DELETE FROM response_cache")
    }

    /** ★ v92 缓存统计（沙盒 cache_stats 用） */
    fun getResponseCacheStats(): Pair<Long, Long> {
        val total = queryOne("SELECT COUNT(*) FROM response_cache") ?: 0
        val hits = queryOne("SELECT COALESCE(SUM(hit_count),0) FROM response_cache") ?: 0
        return total to hits
    }

    fun deleteMemory(id: Long, userId: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND user_id=?", id, userId)
    }

    fun clearMemories(userId: Long) {
        stmt("DELETE FROM brain_memory WHERE user_id=?", userId)
    }

    /** ★ v1.166 管理员删除任意来源记忆（含QQ/微信/群标签记忆） */
    fun deleteMemoryAny(id: Long): Boolean {
        val exists = queryOne("SELECT id FROM brain_memory WHERE id=?", id) != null
        if (exists) stmt("DELETE FROM brain_memory WHERE id=?", id)
        return exists
    }

    /** ★ v1.166 管理员清空全部记忆（含账号/QQ/微信/群来源） */
    fun clearAllMemories(): Int {
        val n = queryOne("SELECT COUNT(*) FROM brain_memory")?.toInt() ?: 0
        stmt("DELETE FROM brain_memory")
        return n
    }

    // ============ ★ v1.166 模型自定义价格表（管理员可维护；计费优先读此表，回退内置 PricingTable） ============

    /** 全部自定义价格（model_id → input/output/updatedAt） */
    fun getAllModelPrices(): List<Map<String, Any?>> =
        query("SELECT * FROM model_prices ORDER BY model_id").map { it ->
            mapOf(
                "modelId" to (it["model_id"] as? String ?: ""),
                "inputPrice" to ((it["input_price"] as? Number)?.toDouble() ?: 0.0),
                "outputPrice" to ((it["output_price"] as? Number)?.toDouble() ?: 0.0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 查某模型自定义输入价（未收录返回 null → 回退内置 PricingTable） */
    fun getModelPrice(modelId: String): Map<String, Any?>? =
        query("SELECT * FROM model_prices WHERE model_id=?", modelId).firstOrNull()?.let { it ->
            mapOf(
                "modelId" to (it["model_id"] as? String ?: ""),
                "inputPrice" to ((it["input_price"] as? Number)?.toDouble() ?: 0.0),
                "outputPrice" to ((it["output_price"] as? Number)?.toDouble() ?: 0.0)
            )
        }

    /** 保存/新增模型价格（upsert） */
    fun saveModelPrice(modelId: String, inputPrice: Double, outputPrice: Double) {
        val now = System.currentTimeMillis()
        val exists = queryOne("SELECT model_id FROM model_prices WHERE model_id=?", modelId) != null
        if (exists) {
            stmt("UPDATE model_prices SET input_price=?, output_price=?, updated_at=? WHERE model_id=?",
                inputPrice, outputPrice, now, modelId)
        } else {
            stmt("INSERT INTO model_prices (model_id,input_price,output_price,updated_at) VALUES (?,?,?,?)",
                modelId, inputPrice, outputPrice, now)
        }
    }

    /** 删除模型价格（返回是否存在） */
    fun deleteModelPrice(modelId: String): Boolean {
        val exists = queryOne("SELECT model_id FROM model_prices WHERE model_id=?", modelId) != null
        if (exists) stmt("DELETE FROM model_prices WHERE model_id=?", modelId)
        return exists
    }

    /** 清空全部自定义价格（管理员） */
    // ============ ★ v1.166 模型映射（alias -> targets 有序列表） ============
    // ★ v1.170 owner_id 隔离：ownerId=0 查全局（管理员）；>0 查全局+自己的
    fun getModelMappings(ownerId: Long = 0L): List<Map<String, Any?>> {
        val rows = if (ownerId > 0)
            query("SELECT * FROM model_mappings WHERE owner_id=0 OR owner_id=? ORDER BY updated_at DESC", ownerId)
        else
            query("SELECT * FROM model_mappings ORDER BY updated_at DESC")
        return rows.map { row ->
            mapOf(
                "alias" to (row["alias"] as? String ?: ""),
                "targets" to (row["targets"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }
    fun getModelMapping(alias: String): Map<String, Any?>? {
        val rows = query("SELECT * FROM model_mappings WHERE alias=?", alias)
        val row = rows.firstOrNull() ?: return null
        return mapOf(
            "alias" to (row["alias"] as? String ?: ""),
            "targets" to (row["targets"] as? String ?: ""),
            "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
            "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0L),
            "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
        )
    }
    fun saveModelMapping(alias: String, targets: String, enabled: Boolean, ownerId: Long = 0L) {
        // ★ v1.170 冲突处理：同一 alias 若已被他人（owner 不同）占用 → 拒绝覆盖；自己的或全局的允许更新
        val existRow = query("SELECT owner_id FROM model_mappings WHERE alias=?", alias).firstOrNull()
        val exist = existRow?.let { (it["owner_id"] as? Number)?.toLong() ?: 0L }
        if (exist != null && exist != ownerId) { return }  // 撞名：静默失败（调用侧可提示）
        stmt(
            "INSERT INTO model_mappings (alias,targets,enabled,owner_id,updated_at) VALUES (?,?,?,?,?) ON CONFLICT(alias) DO UPDATE SET targets=?, enabled=?, owner_id=?, updated_at=?",
            alias, targets, if (enabled) 1 else 0, ownerId, System.currentTimeMillis(), targets, if (enabled) 1 else 0, ownerId, System.currentTimeMillis()
        )
    }
    fun deleteModelMapping(alias: String, ownerId: Long = 0L): Boolean {
        val existRow = query("SELECT owner_id FROM model_mappings WHERE alias=?", alias).firstOrNull()
        if (existRow == null) return false
        val existOwner = (existRow["owner_id"] as? Number)?.toLong() ?: 0L
        // ★ v1.170 归属保护：仅属主或管理员(ownerId=0 标记)可删；他人别名不可删
        if (existOwner != ownerId && ownerId != 0L) return false
        stmt("DELETE FROM model_mappings WHERE alias=?", alias)
        return true
    }
    fun clearModelMappings(ownerId: Long = 0L): Int {
        val n = if (ownerId > 0)
            queryOne("SELECT COUNT(*) FROM model_mappings WHERE owner_id=?", ownerId)?.toInt() ?: 0
        else
            queryOne("SELECT COUNT(*) FROM model_mappings")?.toInt() ?: 0
        if (ownerId > 0) stmt("DELETE FROM model_mappings WHERE owner_id=?", ownerId) else stmt("DELETE FROM model_mappings")
        return n
    }

    // ============ ★ v1.166 表达式计费规则 ============
    fun getPricingRules(): List<Map<String, Any?>> =
        query("SELECT * FROM pricing_rules ORDER BY updated_at DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "modelPattern" to (row["model_pattern"] as? String ?: ""),
                "role" to (row["role"] as? String ?: ""),
                "timeRange" to (row["time_range"] as? String ?: ""),
                "price" to ((row["price"] as? Number)?.toDouble() ?: -1.0),
                "multiplier" to ((row["multiplier"] as? Number)?.toDouble() ?: 1.0),
                "enabled" to (((row["enabled"] as? Number)?.toInt() ?: 1) == 1),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun savePricingRule(id: Long, name: String, modelPattern: String, role: String, timeRange: String, price: Double, multiplier: Double, enabled: Boolean) {
        if (id > 0) stmt(
            "UPDATE pricing_rules SET name=?,model_pattern=?,role=?,time_range=?,price=?,multiplier=?,enabled=?,updated_at=? WHERE id=?",
            name, modelPattern, role, timeRange, price, multiplier, if (enabled) 1 else 0, System.currentTimeMillis(), id
        )
        else stmt(
            "INSERT INTO pricing_rules (name,model_pattern,role,time_range,price,multiplier,enabled,updated_at) VALUES (?,?,?,?,?,?,?,?)",
            name, modelPattern, role, timeRange, price, multiplier, if (enabled) 1 else 0, System.currentTimeMillis()
        )
    }
    fun deletePricingRule(id: Long) { stmt("DELETE FROM pricing_rules WHERE id=?", id) }
    fun clearPricingRules(): Int {
        val n = queryOne("SELECT COUNT(*) FROM pricing_rules")?.toInt() ?: 0
        stmt("DELETE FROM pricing_rules")
        return n
    }

    // ============ ★ v1.166 渠道分组 ============
    fun getChannelGroups(): List<Map<String, Any?>> =
        query("SELECT * FROM channel_groups ORDER BY updated_at DESC").map { row ->
            mapOf(
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveChannelGroup(name: String, description: String) {
        stmt(
            "INSERT INTO channel_groups (name,description,updated_at) VALUES (?,?,?) ON CONFLICT(name) DO UPDATE SET description=?, updated_at=?",
            name, description, System.currentTimeMillis(), description, System.currentTimeMillis()
        )
    }
    fun deleteChannelGroup(name: String) {
        stmt("DELETE FROM channel_groups WHERE name=?", name)
        // 同步清掉该组下模型的 group
        stmt("UPDATE models SET channel_group='' WHERE channel_group=?", name)
    }

    fun clearAllModelPrices(): Int {
        val n = queryOne("SELECT COUNT(*) FROM model_prices")?.toInt() ?: 0
        stmt("DELETE FROM model_prices")
        return n
    }

    // ============ 计划任务（v76：AI 安排未来执行任务；v84：CronExpression 周期任务） ============

    fun addScheduledTask(channel: String, userOpenid: String, taskType: String, content: String, runAt: Long, cronExpr: String = "", intervalMinutes: Int = 0): Long {
        stmt(
            "INSERT INTO scheduled_tasks (channel,user_openid,task_type,content,run_at,status,created_at,cron_expr,interval_minutes) VALUES (?,?,?,?,?,?,?,?,?)",
            channel, userOpenid, taskType, content, runAt, "pending", System.currentTimeMillis(), cronExpr, intervalMinutes
        )
        return lastInsertId()
    }
    fun getScheduledTasks(channel: String? = null, userOpenid: String? = null, status: String? = null, limit: Int = 100): List<Map<String, Any?>> {
        val conds = mutableListOf<String>()
        val args = mutableListOf<Any>()
        if (channel != null) { conds.add("channel=?"); args.add(channel) }
        if (userOpenid != null) { conds.add("user_openid=?"); args.add(userOpenid) }
        if (status != null) { conds.add("status=?"); args.add(status) }
        val where = if (conds.isEmpty()) "" else " WHERE " + conds.joinToString(" AND ")
        return query("SELECT * FROM scheduled_tasks$where ORDER BY run_at ASC LIMIT $limit", *args.toTypedArray()).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "channel" to (it["channel"] as? String ?: ""),
                "userOpenid" to (it["user_openid"] as? String ?: ""),
                "taskType" to (it["task_type"] as? String ?: "remind"),
                "content" to (it["content"] as? String ?: ""),
                "runAt" to ((it["run_at"] as? Number)?.toLong() ?: 0),
                "status" to (it["status"] as? String ?: "pending"),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "cronExpr" to (it["cron_expr"] as? String ?: ""),
                "intervalMinutes" to ((it["interval_minutes"] as? Number)?.toInt() ?: 0)
            )
        }
    }

    /** 到期且 pending 的任务（心跳扫描用） */
    fun getDueScheduledTasks(now: Long): List<Map<String, Any?>> =
        getScheduledTasks(status = "pending").filter { (it["runAt"] as? Long ?: 0) <= now }

    // ============ 更新历史（v85：前端/QQ/微信/qtai-sj 可查更新了啥） ============

    /** ★ v1.104 幂等写入：同版本已存在则不重复插入（每次发版启动时同步最新条目到「关于页」） */
    fun addUpdateLog(version: String, title: String, details: String, releasedAt: Long = System.currentTimeMillis()) {
        val exists = queryOne("SELECT COUNT(*) FROM update_logs WHERE version=?", version) ?: 0
        if (exists > 0) {
            // 已存在 → 更新内容（保证与 README 一致）
            stmt("UPDATE update_logs SET title=?, details=?, released_at=? WHERE version=?", title, details, releasedAt, version)
        } else {
            stmt(
                "INSERT INTO update_logs (version,title,details,released_at) VALUES (?,?,?,?)",
                version, title, details, releasedAt
            )
        }
    }

    fun getUpdateLogs(limit: Int = 50): List<Map<String, Any?>> =
        query("SELECT * FROM update_logs ORDER BY released_at DESC LIMIT $limit").map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "version" to (it["version"] as? String ?: ""),
                "title" to (it["title"] as? String ?: ""),
                "details" to (it["details"] as? String ?: ""),
                "releasedAt" to ((it["released_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** ★ v1.104 每次启动补齐更新日志（不再只空表播种）：与 README CHANGELOG 保持全量同步，最新在上 */

    // ★ v1.123 多模态迁移：为旧库 models 表补 supports_vision/audio/video 列
    fun migrateMultimodal() {
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_vision INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_audio INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN supports_video INTEGER NOT NULL DEFAULT 0") }
        runCatching { stmt("ALTER TABLE models ADD COLUMN weight INTEGER NOT NULL DEFAULT 50") }
        // ★ v1.173 模型按用户隐藏表（启动即建，防首次访问 no such table）
        runCatching { stmt("CREATE TABLE IF NOT EXISTS model_hidden (user_id INTEGER NOT NULL, model_id INTEGER NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (user_id, model_id))") }
    }
    fun seedUpdateLogsIfEmpty() {
 val logs = listOf(
                                Triple("v1.276", "测速失败可见原因 + 推理模型不再误判", "①根因一：推理型模型（R1 类，如 sensenova）响应体只有 reasoning/reasoning_content 字段、没有 content，measureModel 与 parseDelta 只取 content 得到空串 → 一律判测速失败。已改为 content → reasoning_content → reasoning 逐级回退（非流式与流式同步）。②根因二：上游直接拒绝（如 OpenRouter 香港 IP 403「not available in your region」）时只显示笼统失败。新增 ModelHealth.failReason + classifyFailReason，识别地域限制/鉴权失败/余额不足/无权访问/模型不存在/限流/上游异常，写进缓存与接口。③前端三处同步展示人话原因：首页排行榜徽章、测速页状态列（含刷新后 lastFailReason）、批量/单模型测速结果与详情 title。④顺带补 /api/status healthCache 缺失的 channelCount/channelMask 字段。"),
                Triple("v1.275", "重启不丢状态", "修复重启后测速排行显示自相矛盾（有通道图标却标未测速）：内存健康缓存为空时 lastHealthy/耗时/通道数全部回落落库历史，首页与测速页永久一致。"),
                Triple("v1.274", "实测通道落库", "修复 speed_history 表无 channel_mask 列导致测速排行重启后丢失通道图标；新增字段+DDL+迁移+写入+读取，测速页与首页通道展示永久一致。"),
                Triple("v1.273", "多模态通道真探针：测速/首页统一显示「真测通的」通道图标", "①根因：probeModality 的音频/视频探测是假的——直接返回 model.supportsAudio/supportsVideo 能力声明值，只有 vision 有真实 PNG 探针；且 refreshHealthCache 只在文本失败时才补测多模态，文本通了通道数恒为 1，用户永远看不到多模态实测结果。②重写 probeModality 为三模态真实探针：vision 用 1x1 PNG、audio 用 60ms 静音 WAV(input_audio)、video 用 1 帧极简 MP4(video_url)，全部内联 base64、max_tokens=8、零外部依赖零磁盘IO；非 2xx/网络异常一律判不通（宁严勿虚报）。③ModelHealth 新增 channelMask 位掩码(1文/2图/4音/8视)+hasChannel，healthCacheSnapshot 输出 channelMask/channelCount。④refreshHealthCache 与 speedTestOneModel 改为多模态全量实测（声明支持即真测），通道数=Integer.bitCount(mask)。⑤前端：测速排行模态列改按实测 mask 三态渲染（绿=实测通过/红=声明支持但上游不接受/灰=未声明未测），首页模型排行榜新增「实测通道」列与测速页完全同步。"),
Triple("v1.272", "上下文预算压缩引擎：修「长文撑爆 context_length 导致机器人突然不回」", "①根因：QQ/微信多轮历史只按条数裁剪（QQ HISTORY_MAX=10→20 条；微信硬编码 20 条），不看 token 数量，用户贴长文（代码/日志）时轻易突破几万 token 撑爆上下文窗口，表现为机器人不回或回空。②新增 sandbox/ContextCompressor.kt：本地 token 估算（CJK 1 字≈1 token、其余 4 字符≈1 token，偏保守）+ 6000 token 预算触发 + 保留最近 6 条原文、更早消息本地结构化拼接摘要以 system 插回开头，全程纯本地零 token 成本。③接入 QQ 群聊/私聊、微信单聊 askModel 历史快照点，条数上限与 token 预算双重裁剪，压缩摘要持久化 memory_summaries 表（qq_group/wx_c2c 分 tag）。④防退化：旧摘要再压缩原样继承，不层层嵌套。"),
Triple("v1.271", "context_window 根因修复：同步模型时写入上游真实上下文窗口（修「668 个模型全被 4096 占位值污染」）", "①根因定位：syncProviderModels 里 addModel 未传 contextWindow，AiModel.contextWindow 默认值 4096 生效，新同步的模型一律被写成 4096。此前唯一填了真实值 100,000,000 的 deepseek-ai/deepseek-v4.1-flash 处于停用状态，其余 668 个模型全是占位值，长对话被硬截断、模型不断丢上文。②修复：同步时从上游 /v1/models 响应里提取真实窗口，兼容 OpenAI 的 context_window / context_length / max_context_length / max_tokens 四种字段名；上游未返回任何窗口字段时才兜底 4096。③影响范围：仅影响新同步的模型（getModelByKey 判重只拦新增，不更新已存在模型）；已存在的 668 个模型需在下次同步时由判重逻辑决定是否更新，或手动触发全量同步。"),
Triple("v1.270", "测速通道判定落地：真实通道数 + 通道级自动启停", "①通道数改为真实实测值：文本/图片/语音/视频各算一个通道，只统计真正测通的，测速失败不再虚报 N 通道（原先 1+能力声明硬算，导致失败也显示通道）。②自动启用条件改按通道判定：任一通道通 且 当前停用 → 自动启用；全通道不通且连续 2 次才自动停用（防误杀）。③healthCache 新增 channelCount 字段，测速页/首页排行刷新后仍能显示真实通过的通道数。"),
Triple("v1.261", "空承诺不上屏：只说“我继续查”不再发到群里", "①流式思考过滤：单独的“我继续查/我看看/正经给你查”等空承诺不再作为💭消息推送；②v1.260 最终结果必达逻辑保留：真实工具结果一定进入最终答复，不再出现查完了却什么都不说。"),
Triple("v1.260", "工具结果必达：不再让用户只看到一句“我继续查”", "①最终答复强制包含真实工具返回：只问时间但答复里没有时间数字时，直接用真实结果作为答复，不再出现“正经给你查”后什么都没有。②工具结果拿到后不再诱导模型道歉/继续：已执行真实工具且已有结果时，直接交付并结束，禁止“我刚才没真干活/光背规则了”这类自我检讨。③移除硬编码空过程消息“好的，我继续查…”：进程消息只在有真实动作时发。④最终答复提示词明确：过程消息用户可能没看到，必须把时间/数字/状态/名单写进答复；失败必须如实说失败。"),
Triple("v1.259", "QQ 真执行闭环与强制池防误清", "①工具结果不再被模型话术覆盖：模型回复只更新动作，实时沙盒结果列保留真实工具返回，避免把 failover_add 的失败当成成功。②工具失败如实播报：结果以 ❌/⚠️/⛔ 或含失败词时，QQ 推送改为「❌ 工具失败」，并按失败内容收尾，禁止把失败说成完成。③清空强制池必须二次确认：failover_clear / gateway_forced_pool(action=clear) 没有 confirm=true 一律拒绝，清空前自动备份到 forced_pool_backup，模型不能自作主张全清。④failover_add 逐 key 校验：无效或不存在的 key 明确回显「未加入」原因，并给出可用 key 示例，不再静默丢弃后宣布成功。⑤入站重复留档修复：同一条群消息不再在分支和主路径各记一条，消息记录只落一次。⑥最终答复兜底：工具已执行但回复仍是「我看看/我来查」时，改用真实工具摘要；工具失败且回复不提失败时，强制如实交付失败原因。"),
Triple("v1.258", "实时沙盒状态与计时修复", "①已完成计时冻结：实时沙盒面板对已完成/异常/被替换的任务，用时按结束时间固定，不再跟着当前时间一直涨；运行中才显示已跑。②超时清理落库：90 秒无进展被标记结束时同步更新时间并持久化，状态从运行中切为已完成，不再残留假运行。③新任务替换旧任务时给旧运行标注「被新任务替换」并立即落库，避免同一用户出现多条运行中。④保留 v1.257 的真实结果兜底、强制池工具与进度可见。"),Triple("v1.257", "修复长任务只回计划、强制池工具臆造与反馈隐藏", "①只回计划不交付：工具已真实执行但最终答复仍是「我先查/我来看看」时，自动改用真实工具结果摘要交付，避免用户只看到一句计划后以为卡住。②强制池工具对齐：新增 failover_add / failover_clear 两个真实工具，模型不再臆造 failover_xxx 名字；提示词明确只允许 gateway_forced_pool / failover_add / failover_clear。③过程反馈默认可见：QQ 进度默认从 quiet 改为 verbose，工具执行「🔧 正在… / ✅ 完成」实时可见，不再只看到思考后长时间没动静。④保留上版 900 秒长任务、20 秒心跳、入站与过程消息去重。"),Triple("v1.256", "QQ/微信智能体执行纪律与响应稳定性升级", "①执行纪律：任务型请求第一轮就真实调用工具，禁止只描述计划、禁止反复问「要不要」；禁止装饰性思考前缀与空话，进度只同步正在执行的具体动作。②过程消息去重：同一目标 15 秒内重复/近似进度只发一次，修思考连发与重连重复投递。③思考推送不再截半句：最长 120 字、尽量完整，去掉重复表情前缀。④入站幂等增加内容层：同一用户 5 秒内重复同一句只处理一次，修 QQ 双事件导致的两遍执行。⑤长任务上限放宽：QQ/微信单次运行 300s→900s、轮数 20→30，心跳 60s→20s，长任务不再中途被砍，持续反馈还在处理。⑥保留并整合测速排行与故障切换查询/控制接口及后台故障切换卡。"),
Triple("v1.254", "定时播报直发 QQ 群 / 微信联系人", "①渠道定时推送的目标从「Webhook 渠道」扩展到 QQ 群、微信联系人：同一条 cron 计划可选推到 QQ 群（填 group openid）或微信（填用户 openid），不用再绕外部 Webhook。②QQ 走 QqBotManager 主动发群消息（复用已启用机器人，成功/失败回传真实结果），微信走 WeixinBotManager 主动发消息并校验机器人在线。③QQ/微信目标失败会回显具体原因（群 openid 不对/机器人未启用/离线），日志与「立即推」都能看到。④计划列表显示目标类型与 ID，后台弹窗新增目标选择器，选 QQ/微信自动展开 ID 输入框，默认仍是当前消息渠道。"),
Triple("v1.253", "插件市场升级：运势/抽签/骰子/时间支持 AI 工具调用", "①官方市场今日运势、抽签、摇骰子、时间助手四个插件升级到 1.1.0，manifest 开启 tool：模型可以直接把「帮我看下今天运势」「摇个骰子」当工具调用，不必用户恰好发指令。②插件管理列表对已开启工具化的插件显示「AI 工具」紫色徽章与工具名，一眼分清哪些能被模型主动调用。③市场索引同步版本与说明，后台「一键更新」可把旧版插件升到支持工具调用的版本。④工具参数保留可选（如运势可带星座），不填也能调用，降低模型调用门槛。"),
Triple("v1.252", "AI 定时播报：定时任务可让模型现写内容再推送", "①渠道定时推送支持「AI 生成内容」：只填提示词（如写一段今天的早安问候+天气提醒），到点先调模型生成成品文案再推到群里，固定文案与 AI 生成二选一，AI 优先生效。②AI 生成走网关自身模型路由（可在渠道页设置 channel_ai_model，不设就用第一个启用模型），max_tokens 800，提示词要求直接输出可发群的成品文案、不解释过程。③生成失败时不会发空消息，日志里记录失败原因；手动「立即推」同样支持 AI 生成，方便先看效果再定时。④后台计划列表用「AI 生成」徽章区分，一眼看出哪条是模型现写、哪条是固定文案。"),
Triple("v1.251", "渠道收发日志 + 多群一键群发", "①每条消息渠道自动记录收发日志：入站原文、AI/插件回复、定时推送、手动推送、测试消息全部留痕，含成功/失败与平台回执，单渠道最多保留 2000 条自动滚动清理。②后台「日志」弹窗按时间倒序查看收/发/定时三类记录，失败原因直接显示，不用再靠猜。③「📢 群发」支持勾选多个渠道一次发送同一条消息，不勾即全部渠道；返回逐渠道成功/失败明细与汇总。④群发与单发都写日志，定时器推送同样入账，排障时能直接定位是哪一步断的。"),
Triple("v1.250", "插件工具化：插件可被 AI 当工具直接调用", "①插件 manifest 新增 tool / toolName / toolDesc / toolParams：开启后插件自动出现在模型能力清单里，模型按「[[沙盒:工具名(参数=值)]]」直接调用，不再只靠关键词碰运气。②工具清单每次请求动态拼（内置能力 + 已启用插件工具），插件热重载后立即生效，不用重启。③插件工具复用原有 action：reply 直接返回渲染后的文本（支持 {user}/{args} 变量），webhook 走外部工作流并把回复带回给模型，cooldown 照常生效。④新增 GET /api/plugins/tools（OpenAI 风格工具 schema）与 POST /api/plugins/invoke（管理员调试/外部 Agent 直接调用），第三方平台也能把网关插件当工具用。"),
Triple("v1.249", "知识库语义检索可视化配置：指定模型 + 一键重建向量", "①知识库详情新增语义检索状态条：直接显示当前用的是哪个 embedding 模型、是手动指定还是自动识别；没找到模型时明确提示仍走关键词检索。②「⚙️ 语义检索」弹窗可手动指定 embedding 模型（列出全部已启用模型，含自动识别选项），保存即写入 kb_embedding_model，无需重启。③「重建向量」一键按当前模型重算整个知识库的向量缓存，切换模型后不会出现旧缓存混用。④重建走批量 16 条 /embeddings，失败时回显「服务商不支持或返回为空」，不会默默清空向量。"),
Triple("v1.248", "渠道定时推送：cron 到点自动发飞书/钉钉/Slack/Discord", "①消息渠道新增定时推送：标准 5 字段 cron（分 时 日 月 周），到点自动把内容推到渠道，支持每天早报、晚安问候、每周周报、每月账单提醒。②一条渠道可挂多条计划，各自独立开关与下次触发时间；计划名/内容支持 {date} {time} {channel} {name} 变量。③常驻调度协程每 20 秒检查一次，重启后从当前时刻重算下次触发，不补发历史消息；同一分钟只触发一次防重复。④后台「定时」弹窗可查看全部计划、下次触发时间，支持新建、立即推送验证、删除；cron 写错直接回显示例，不会静默失败。⑤已本地实测：计划创建、立即推送到 Webhook、列表返回 nextRun 均正常。"),
Triple("v1.247", "多平台消息渠道：飞书 / 钉钉 / Slack / Discord / 自定义 Webhook", "①新增「消息渠道」模块，一套配置同时管出站推送与入站回调：飞书/钉钉走各自 text 结构，Slack/Discord 走 text/content，自定义 Webhook 原样传 text，出站统一点「测发送」验证连通。②入站地址 /api/channels/{id}/inbound?token=密钥，收到的消息先过插件（签到/指令直接回），没命中再交 AI 回复，回复自动推回该渠道，飞书/钉钉/Slack 的文本结构都能识别。③内置飞书事件订阅 URL 校验（GET/POST 带 challenge 自动回显），填回调地址即可通过校验。④后台渠道表展示类型、模式、入站地址一键复制，支持新建/编辑/删除/推送/测发送；密钥为空则不做 token 校验，方便内网自建。"),
Triple("v1.246", "知识库文件上传：PDF / DOCX 直接解析入库", "①后台知识库上传支持直接选文件，不再只能粘贴文本：PDF 用 PDFBox 抽取文字（按位置排序，多栏不乱序），DOCX 直接解包 word/document.xml 还原段落与表格，TXT/MD/CSV/JSON 原样读取。②上传走 JSON+Base64（≤25MB），解析后自动清洗空行、截断超长文本，再走原有 500 字分块与向量化流程。③旧版 .doc 给出明确提示「请另存为 .docx」，扫描版 PDF 提示「请先 OCR」，错误信息直接回显给上传者。④文档新增/删除/清空、知识库清空时同步清理 kb_vec 向量缓存，避免旧向量污染检索结果。⑤前端弹窗改为「选文件 + 可选标题 + 可粘贴文本」三合一，选中文件即显示大小与解析提示。"),
Triple("v1.245", "知识库语义检索（embedding + BM25 RRF 融合）", "①自动挑选 embedding 模型——配置了 kb_embedding_model 就用它，否则自动识别 modelId/显示名含 embed/bge/m3e/gte/text-embedding 的已启用模型，不改配置也能跑。②向量缓存表 kb_vec（kb_id+chunk_index+model 主键，vec 存逗号分隔向量），首次检索现算并落库，后续直接读缓存；文档/库清理时配套 clearKbVectors。③检索融合——BM25 与向量各取 top-2k，用 RRF（1/(60+rank)）合并排序，同义词/换说法也能召回，纯稀疏检索的关键词死板问题解决。④批量 16 条一次 /embeddings，连接 10s/读 30s，provider 不支持则自动退回 BM25 不影响原功能。"),
Triple("v1.244", "插件 webhook 动作：一句话把消息转发给 Dify / Coze / n8n / 自建工作流", "插件 action 新增 webhook：命中后 POST {text,user,group,nick,channel,plugin} 到配置的 webhookUrl（可带 Bearer webhookToken），响应自动兼容 {answer}/{reply}/{content}/{text}/data.answer/纯文本，超时 8s 连接 30s 读；失败返回明确提示不吞消息。实测外部 mock 工作流返回『你好，这是外部工作流的回复』链路通。这样不用改代码就能把第三方 Agent（Dify/Coze/百炼应用/n8n）挂到 QQ/微信群里当插件用。"),
Triple("v1.243", "插件市场扩到 12 个开箱插件 + 随机回复池 + 随机数变量 + 后台强制不走缓存", "①新增 8 个零依赖插件：今日运势、抽签、摇骰子（{random:1-6}）、早安问候、晚安问候、群规、冷笑话、功能菜单，市场从 4 个变 12 个。②插件 manifest 支持 replies 随机回复池，同一句触发每次不同答案，不再死板。③变量模板新增 {random:a-b} 随机整数，骰子/抽奖类插件不用写代码。④后台 / /admin /login /app 全部加 Cache-Control: no-store，改版后浏览器不会再拿旧 JS（这次『线上没更新』的体感根因之一）。"),
Triple("v1.242", "服务商官方预设扩到 22 家（Gemini/Groq/Mistral/Together/Fireworks/DeepInfra/星火/阶跃/百川/零一万物）", "在原有 12 家基础上补齐主流官方 OpenAI 兼容入口：Google Gemini（v1beta/openai）、Groq、Mistral AI、Together AI、Fireworks AI、DeepInfra、讯飞星火、阶跃星辰、百川智能、零一万物；选中即自动填名称/BaseURL/ChatPath，配合「测连通」一键验 Key。各家路径不一致的（如智谱 /api/paas/v4、百炼 compatible-mode/v1、火山 /api/v3、Gemini /v1beta/openai）已按官方文档填好。"),
Triple("v1.241", "服务商「测连通」一键探测（地址+Key 是否可用）", "服务商列表每行新增「测连通」：后端 POST /api/providers/{id}/probe 自动把 chatPath 推成 /models（兼容 /v1/chat/completions、/api/paas/v4/chat/completions 等各家路径），带 Bearer Key 请求，10 秒超时，返回 HTTP 码、可用模型数量、耗时；前端 toast 秒回成功/失败原因。不用真跑对话、不烧 token，加服务商后第一时间知道 Key 和地址对不对。"),
Triple("v1.240", "插件市场卡片化 + 一键安装/更新 + 插件试触发调试", "①市场不再弹 prompt 粘地址——后台直接卡片列表：名称/版本/本地版本/描述/可安装·可更新·已最新三态徽章，顶部搜索过滤。②一键安装/更新全部——统计可安装+可更新数量，逐个安装并自动刷新。③插件试触发——「🧪 试触发」输入任意一句话，返回命中哪个插件、回复什么（变量已渲染），不真的发群，调参不怕打扰人。④新增结构化接口 GET /api/plugins/market/list（默认 jsdelivr 镜像源），市场数据不再靠解析中文文本行。⑤市场源统一 jsdelivr（raw.githubusercontent 有 CDN 缓存，更新后几分钟仍读旧索引，实测踩坑）。"),
Triple("v1.239", "插件引擎升级：指令集/多匹配模式/冷却/优先级/变量模板 + 插件调试接口 + 官方市场四件套", "①指令集 commands——插件可声明「签到」「/签到」「查询 参数」，等值或「指令+空格参数」命中，参数可注入回复。②匹配模式 match——contains（默认）/exact/prefix/regex 四种，触发词更可控。③冷却 cooldown——按「插件+用户」计时，签到每小时/每天限一次不再刷屏。④优先级 priority——数值大的插件先匹配，避免通用关键词抢答。⑤变量模板——回复内容支持 {nick} {user} {group} {args} {time} {date} {plugin} {channel} 运行时替换，插件能说人话。⑥插件调试接口 POST /api/plugins/test——后台可直接模拟一条消息看哪个插件命中、回复什么，不用真发群。⑦官方市场升级——签到助手 1.0.2（exact+冷却6小时+昵称时间）、摸鱼提醒 1.0.1、夸夸机 1.0.1、新增「时间助手」演示变量；插件页展示指令列与匹配说明。⑧插件目录文案改为 /data/qitong/plugins（持久化）。"),
Triple("v1.238", "【紧急】后台整页 JS 崩溃修复（单引号截断）", "v1.236 给模型编辑框加的三个快捷键按钮 onclick=\"$('mdPrice').value=-1;\" 写在外层单引号 JS 字符串里，内层单引号把字符串截断，整个后台 inline script 语法错误 → 页面能开但所有按钮/菜单全失效（控制台 SyntaxError: Unexpected identifier 'mdPrice'）。QQ/微信人格按钮 setPersona('qbPrompt',...) 同样踩坑。修复：内层单引号统一改 HTML 实体 &#39;（浏览器解码后执行），并新增 tools/check_admin_js.py：起本地实例抓 /admin 提取 inline JS 跑 node --check，作为发版前必过检查，防止同类问题再上线。"),
Triple("v1.237", "插件持久化修复（重启不丢）+ 后台登录500兜底 + 版本号统一", "①插件重启全丢根治——PluginManager.pluginRoot 原来固定取 user.dir/plugins（容器内 /app/plugins，不在持久化卷），每次 docker restart 安装的插件全部消失（线上实测扫描 0 个）；改为优先 PLUGIN_DIR、其次跟随 DB_PATH 同级的 plugins（容器即 /data/qitong/plugins，随数据卷持久化）、最后才退 ./plugins。②后台登录500兜底——AuthManager.login/loginWithTotp 的 BCrypt.checkpw 遇到旧格式/损坏密码哈希会抛异常直接 500（后台登录报错却查不到原因），统一 try/catch 返回『用户名或密码错误』。③版本号统一 1.237——Models/WebUi/Main 三处 health 版本字符串与 UA 同步，不再出现后台已是新版但 /health 还显示 1.231。"),
Triple("v1.236", "插件真能用（QQ/微信钩子+中文目录+URL安装+官方市场）+ 模型-1永久免费显示 + 服务商官方预设 + 人格模板", "①插件钩子原来只接 Telegram（PluginManager.onMessage 仅 TgBotManager 调用），QQ/微信入口从不触发——已在 QQ dispatch、微信 handleMessage 入站幂等后接入，命中直接回复/IGNORE 静默。②中文插件名被 sanitizeName 压成下划线互相覆盖（签到助手/夸夸机都变 ___，装3个只剩2个）——正则保留中文。③新增「从 URL 安装」粘贴 GitHub 仓库地址自动转 archive zip 并拍平 repo-main/ 目录。④自建官方插件市场 market/plugins.json + 签到/摸鱼/夸夸三个开箱插件，默认市场地址从 AstrBot 不存在的 plugins.json 改到本站。⑤模型单价 -1 列表原显示『默认价』误导——改绿色徽章永久免费 + 编辑弹窗三个快捷键（永久免费/-1、默认价/0、1元每M）。⑥服务商弹窗加 12 家官方预设一键填（DeepSeek/智谱/Kimi/百炼/硅基流动/火山/MiniMax/千帆/混元/OpenRouter/OpenAI/Ollama）。⑦QQ/微信设置页各加 5 个人格模板一键套用。"),
Triple("v1.231", "测速自动启停修复 + 测速排行保留上次状况 + 模型页测速按钮移除", "①开关失效根因修复——boolOf 只认 isString，前端传 JSON 布尔 true 落到 else 永远 false，统一改用 JsonPrimitive.content 判断（true 的 content=字符串 true），autoClose/autoEnable 真正生效。②停用模型进测速队列——getSpeedTestModels 改用 getModels() 全量（原来只列启用，autoEnable 永远没机会启用停用模型）；speedTestOneModel 对停用模型也只要求服务商启用就真测。③测速排行保留上次状况——getSpeedTestModels 带 healthCache 上次结果（lastHealthy/lastTtftMs/lastTps/lastTotalMs/lastCheckTime），前端 loadSpeedModels 直接渲染上次正常/失败+指标，不再一律待测速。④模型页移除「自动全部测速」按钮+「自动关闭失败模型」复选框+runBatchSpeedTest/pollMdProgress 及相关 DOM 引用，批量测速统一到「测速排行」页（含自动启停开关），模型页保留每行健康展示。"),
Triple("v1.230", "六问题大修：试用超时兜底/终端文件管理器假空/每次问答自动查记忆/单价-1=永久免费/测速自动启停/Key默认隐藏", "①模型试用卡死——tryModel 加 20s AbortController 超时兜底，不再无限『正在请求模型』，超时明确提示模型可能未启用/服务商不可用（AdminJs2）。②终端文件管理器假空根治——后端 listDir 区分『无权限(listFiles=null)』返回明确错误，不再当空目录；前端 fmLoad 识别『（空目录）/path』整行直接展示不渲染成可点击文件（TerminalManager+AdminJs5）。③每次问答自动查记忆——QQ/微信两侧加关键词实时检索注入：绑定账号 searchMemories，未绑定 QQ 走 searchQqBrainMemories(tag 场景隔离)/微信走 searchWxBrainMemories(多bot隔离)，命中注入【相关回忆】（QqBotManager+WeixinBotManager+Database）。④模型单价 -1=永久免费——GatewayProxy 4处价格逻辑支持 price==-1 视为免费（请求价/成本价/免费过滤/计费豁免），前端编辑模型页提示更新。⑤测速自动启停——测速排行页加『测速失败自动停用』『测速可用自动启用』两个独立选项（localStorage 持久化），后端 speedTestOneModel 加 autoClose/autoEnable 参数、/api/speedtest/start 解析传入（AdminJs2+AdminApi+Main）。⑥Key 默认隐藏防截屏泄露——maskKey()/toggleKeyShow() 列表只显 sk-****末尾4位，点击虚线边框展开完整 key，复制按钮保留（AdminJs3）。"),
Triple("v1.229", "流式引擎架构升级（学 AstrBot：stream=true 边想边说边干活）", "①统一流式引擎 StreamChatEngine.kt——SSE 流式读、完整句切分、行动词过滤、工具标签出现即停推、reasoning 仅后台参考；QQ/微信/公众号三端模型首调全部切换流式（chatLoopback 签名加 openid/pSend 对齐）。②AI 边想边说——含行动词的完整句实时推💭（『好的我来帮你看一下』边读边推），进入工具标签段自动停推不刷屏；纯闲聊无行动词不推💭只回最终答案。③reasoning_content（R1 推理链）仅内部参考不直接推给用户（防冗长自语刷屏）。"),
Triple("v1.218", "插件市场前端入口（🏪按钮 + openPluginMarket/renderMarketList/installFromMarket 三函数）", "后台插件管理页 action-bar 新增「🏪 插件市场」按钮：openPluginMarket() 用 prompt 填索引地址（install:false 预览不安装）→ renderMarketList() 按行展示 🆕新增/⬆️升级/✅已装 状态，可装项给「安装」按钮 → installFromMarket(url,name) 调 install:true 真安装后 toast+刷新列表；默认地址占位预填不发起请求；仅改 AdminJs10.kt 一处。"),
Triple("v1.217", "插件市场在线拉取真实现（marketPull）+ 插件运行时隔离（守护线程池+真超时取消）", "①marketPull(url, install)——拉 JSON 索引（{plugins:[...]} 或顶层数组两种格式）比对本地插件版本输出 新增/升级/已装 状态，install=true 走 installFromEntry 下载 zip→解压→校验 plugin.json→失败 deleteRecursively 回滚→成功 scanAll 热重载；sanitizeName 正则过滤防路径穿越；后端路由 Main.kt POST /api/plugins/market（admin 鉴权）。②插件运行时隔离——守护线程池 pluginExecutor（daemon，主进程退得出）+ pluginTimeoutMs=5000L 超时控制，invokePluginAction 用 fut.get(timeout) 超时 fut.cancel(true) 真中断，ExecutionException 上抛 cause；onMessage runCatching 包裹，单插件失败打印 插件id/异常类/耗时/原因 后 continue，不再拖垮整轮消息分发。③踩坑自填——备份 .kt 误落 src/ 导致 Gradle 类重复声明 Redeclaration 编译 FAILED，5 个残留备份移入项目根 backup/ 后 PASS；DEV_GUIDE 写入备份位置硬性规范。"),
Triple("v1.216", "子Agent/MP关键词/知识库页面 加载中加载不完 根治（JS .take() 误用）", "根因：前端 JS 误用 Kotlin 的 .take(N)（如 t.taskDesc.take(50)），JS String 无 take 方法，列表非空渲染抛 TypeError 页面卡死加载中（子Agent页空列表走暂无分支不崩，一有任务就崩）。修复：AdminJs1.kt 全局补 String.prototype.take polyfill（一处生效覆盖子Agent/MP关键词/知识库 3 处），同时修复 esc() 引号实体（&quot; 被编辑工具误伤）。验证：前端注入 polyfill=1、esc 实体正常、容器 healthy、QQ READY。"),
Triple("v1.208", "QQ「问了回答了然后没了」根治（被动回复业务失败自动降级主动消息）", "①根因实锤——用户用「綦小桐 xxx」唤醒前缀提问（非@全量消息）最终回复带 msg_id 走被动回复，QQ 官方对非@消息的被动回复返回 HTTP 200+业务错误码（旧代码只看 HTTP 状态误判成功），回复生成了但用户永远收不到（消息记录中心只有 in 无 out）。②源头修复——非@消息（GROUP_MESSAGE_CREATE 全量/唤醒前缀触发）回复一律走主动消息（不挂 msg_id），只有真@消息(GROUP_AT_MESSAGE_CREATE)才用被动回复（passiveAllowed=msg.isAt 传入 dispatch，smartSend 的 usePassive=isFinal&&passiveAllowed，handleGroup send lambda的 sendMsgId 同规则）。③兜底修复——QqApiClient.groupRaw 解析 body 业务错误码（11205/11252/11260/11262/11272/4003/4004，HTTP 200 但 body 带错）映射为 422，sendGroupMessage 遇 422/400 自动降级主动消息（去 msg_id）重发一遍，绝不再无声丢消息。④注入@提问者——主动消息带 <@!提问者openid> 点名前缀仍能@到本人，配合 atAsker 开关。"),
 Triple("v1.207", "群聊回复自动@提问者本人（丢给在问的人）+ 自然分段讲话", "①群聊回复@提问者——QQ 群里机器人所有最终回复自动带 `<@!提问者openid>` 前缀（点名丢给在问的人，像真人讲话），过程推送不@（防刷屏）；长回复分段时每段都带@，读者始终知道在回谁。②后台开关 atAsker——数据库 getPlatformSettings/defaultPlatformSettings/setPlatformSettings 三处加 atAsker 字段（默认 true），Main.kt /api/platform/settings POST 解析，前端 AdminJs10 机器人设置页 QQ 卡片新增「群聊回复自动@提问者本人」开关，沙盒 platform_settings_get 展示/platform_settings_set 支持 atAsker 遥控（智能体一句话「把QQ回复@本人关掉」）。③自然分段——接续 v1.206 的 1800 字分段能力，最终回复按段推送不丢字。④私聊不受影响（私聊无需@）。实现：QqBotManager handleGroup send 与 smartSend 两处注入 at 前缀。"),
 Triple("v1.206", "隐藏步骤语义重构（思考不隐藏只藏工具细节）+ QQ发信加固 + 万能表情包", "①隐藏步骤语义重构（QQ/微信同步）——发「隐藏步骤」后只隐藏工具调用细节（🔧正在执行/💭调用/✅完成），思考内容（💭思考中/⏳处理中）与执行进度照常推送，最终答案必达；「显示步骤」全量推送（思考+工具细节都有）。不再出现跑一半停掉/执行了但没答案。②过程推送预算根治——原工具细节预算 5 条太紧，长任务 6~14 轮工具调用全部被静默（日志实锤预算已耗尽 14/5）→ 预算提到 20 条且只约束工具细节，思考/进度/最终回复永不被吞。③QQ 发信三重加固——群/私聊发送 401（AccessToken失效）改二次强制刷新+退避重试（原一次刷新缓存竞态仍失败），重试失败不静默。④万能表情包——群里发「表情包」「表情包 点赞/大笑/加油/666/比心」→ 内置 35+ 表情包池按关键词发 QQ 官方 [face:N] 表情组合；新增沙盒函数 send_sticker 智能体可自主发（user/modify）；私聊/微信/公众号渠道同样可用。⑤QQ 富媒体接口预备——QqApiClient 新增发群图片（msg_type=1 富媒体）与群消息表态（reaction 官方表情点赞）接口，供后续图床/素材对接。"),
 Triple("v1.205", "后台 UI 修复（黑名单/白名单输入框 JS 引号嵌套错误导致整页崩溃）", "修复 v1.204 引入的 AdminJs10.kt 黑名单/白名单输入框 id 属性单引号提前闭合（`id=\"bs_'+ch+'_bl' value=\"...\"` 应为 `id=\"bs_'+ch+'_bl\" value=\"...\"`）导致 JS 语法错误、后台页面白屏/功能不可用；python3 scripts/check_adminjs.py 全量 JS 语法校验通过后重新编译部署。"),
 Triple("v1.204", "Telegram 平台适配器（多平台架构第一站）+ 消息管道钩子", "P1-3 多平台适配器 Telegram 先行（对齐主流智能体平台多平台架构，自研实现）：①TgBotManager——Bot Token 长轮询收消息（getUpdates timeout=50s 长轮询，update_id 游标续传防重复）→ 调网关 AI（loopback /v1/chat/completions）→ sendMessage 回复；②后台配置——POST /api/tg/bot 保存 botToken（存 gateway_config tg_bots，逗号分隔多号），GET /api/tg/status 查运行状态；③启动——Main.kt 启动时 startAll 自动拉起已配置的号（无配置不启动，安全默认）；④插件钩子——Telegram 消息也走 PluginManager.onMessage（命中插件直接回复）；⑤消息记录——收发都写 platform_messages（channel=tg）；⑥多平台架构验证——新增平台=写一个适配器+后台配 token，主逻辑不动（QQ/微信/公众号/TG 四通道）。"),
Triple("v1.203", "插件系统（目录扫描·manifest·热重载·on_message钩子·市场预留）", "P0-3 Star 插件框架轻量移植（自研实现）：①插件目录规范——plugins/{插件名}/plugin.json（name/version/desc/author/enabled/triggers/action/content），PluginManager 启动时扫描加载；②热重载——改 plugin.json 后 POST /api/plugins/reload 立即生效无需重启进程；③on_message 钩子——命中 triggers 关键词时按 action 处理：reply=固定回复/ignore=忽略（\u0000IGNORE\u0000 标记上层不回复）/ai=放行走 AI，QQ 群消息入口已接入（命中插件直接回复秒回，插件日志入 qq_logs type=plugin）；④启用/停用开关——POST /api/plugins/toggle 持久化写回 manifest；⑤卸载——POST /api/plugins/remove 删除目录；⑥插件市场——POST /api/plugins/market 接口预留（在线仓库对接后续）；⑦API 全套——GET /api/plugins 列表、reload/toggle/remove/market；⑧启动日志输出「插件系统就绪：扫描 N 个插件」。插件管理模式：后台直接放 plugins/ 目录即可，无需编译。"),
Triple("v1.202", "设置体系补全3项（引用回复开关·黑白名单·冷却参数化）+ QQ 群过滤", "P0-2 剩余设置补齐（对齐一流智能体平台）：①引用回复开关 quoteReply——默认开=被引用/回复时触发；关=引用不触发；②黑白名单——blacklist 逗号分隔（关键词或 openid 命中直接忽略不回复）、whitelist 逗号分隔（非空时仅白名单成员/关键词可触发），QQ 群消息入口真实拦截；③冷却参数化 joinCooldownSec——群聊插话冷却秒数从写死 20 秒改为后台可配（0-600），replyFreqLimit 预留每分钟回复上限；④四层全打通——DB platform_settings 加 5 字段、API POST 全解析、沙盒 platform_settings_get 展示/platform_settings_set 支持 blacklist/whitelist/joinCooldownSec/replyFreqLimit 遥控（智能体一句话「把广告加进黑名单」）、后台机器人设置页新增引用回复开关+黑白名单输入框+插话冷却输入；⑤QQ handleGroup 接入黑白名单过滤 + 冷却参数化，安全默认：黑名单空/白名单空/冷却 20 秒。"),
Triple("v1.201", "唤醒/回话设置体系（@必回开关·唤醒前缀·私聊开关·忽略自己）+ 对接全平台设置", "补齐机器人唤醒/回话完整设置体系（对齐一流智能体平台唤醒配置，自研实现）：①@回话开关——atReply 默认开=群聊@机器人必回；关=@也走插话决策，后台可配；②唤醒前缀——wakePrefix 如「小桐」，群里消息以它开头即使不@也触发（跳过插话冷却，被叫必回），实现「叫名字就应」；③私聊自动回复开关——c2cAuto 关=私聊不自动 AI 应答（绑定/管理指令仍可用），微信/QQ 双端生效；④忽略自己消息——ignoreSelf 防机器人自我循环（QQ/微信 handler 入口拦截）；⑤忽略@全体预留 ignoreAtAll、无权限提示开关 noPermReply（对齐 no_permission_reply 思路）；⑥设置四层全打通——DB platform_settings 加 6 个字段、API /api/platform/settings POST 全解析、沙盒 platform_settings_get 展示唤醒项/platform_settings_set 支持 atReply/wakePrefix/c2cAuto/ignoreSelf 遥控（一句话「把@必回关掉」「设置唤醒前缀小桐」）、后台机器人设置页三渠道卡片新增 4 个唤醒开关+唤醒前缀输入框；⑦QQ handleGroup 重构——ignoreSelf 入口拦截 + wakePrefix 命中直接参与 + atReply 关时@也进插话决策。"),
Triple("v1.200", "QQ 反复断登根治（invalid session 死循环 + 主动消息无权限防护）", "修复 QQ 机器人一直断登「好烦」的问题：①根因确诊——服务器日志 invalid session 265 次 vs READY 仅 3 次：AccessToken 被 QQ 提前吊销后，getAccessToken 换新失败时仍降级返回缓存里的死 token → identify 永远 INVALID_SESSION → 无限重连死循环；②修复——getAccessToken 换 token 失败/网络异常时不再降级死 token，直接清缓存返回 null（由上层走换取失败稍后重试分支）；token 缓存提升为静态伴生共享（QqApiClient companion object），QqGatewayClient 收到 op 9 invalid session 时立刻清共享缓存 + 断开旧连接 + 立即重连（下次 connect 换新 token），杜绝拿死 token 反复 identify；③主动消息 40034105 无权限防护——群聊自由插话（v1.199 全量消息）走主动消息有 QQ 官方配额限制，频繁插话会触发无权限；新增群插话冷却（同一群 20 秒只插一句）+ 参与概率节流，从源头避免烧配额；④保留 401 兜底（forceRefreshToken 改走静态共享缓存）。"),
Triple("v1.199", "QQ群聊自由插话（不@也接话，官方全量群消息通道）", "让 QQ 机器人在群里像真人一样自动参与讨论（自主式群聊参与能力）：①底层通道——QQ 官方机器人 API 支持 GROUP_MESSAGE_CREATE 全量群消息事件（机器人在开放平台开启「接收所有消息」后，群里每条消息不@也推送），QqGatewayClient 新增解析该事件，QqGroupMessage 数据类加 isAt 标志（@消息 vs 全量消息）与 memberName 昵称；②参与决策 shouldJoinGroupChat——非@消息按三级策略决定是否插话：提到机器人名字（小桐/綦桐/机器人/助手/AI 等）必回应；求助/提问意图（帮我/查一下/谁知道/怎么/如何/有没有/推荐/分析等 25+ 关键词）高概率参与；否则按概率（默认 8%）偶尔参与闲聊避免刷屏；③开关与配置——后台「机器人→机器人设置」QQ 卡片新增「群聊自动参与」开关 + 参与概率输入（1-100%），默认关（避免未开全量权限的机器人收到未知事件）；平台设置数据层/API/沙盒四件套同步加 groupJoin/groupJoinProb 字段，智能体可一句话「把QQ群聊自动参与打开」遥控；④@消息（GROUP_AT_MESSAGE_CREATE）必回不受影响，新群欢迎语仅@消息触发避免全量刷屏，消息记录中心照常留存全量消息；⑤参与插话时走完整沙盒 Agent 循环（自主调工具干活），并受平台 AI 开关与群级 ai_enabled 双重控制。"),
Triple("v1.198", "机器人说了就干（承诺闭环根治：「我帮你看一下」不再断链）", "根治机器人在群里说「我帮你看一下」「我这就去查」后没下文的断链问题：①根因——模型输出承诺话术（我帮你/我看一下/帮你查/稍等一下等）但没输出沙盒工具调用标签时，原逻辑引导2次失败后直接 break 把空承诺原样发给用户=任务根本没执行；②修复——QQ/微信 askModel 三处断链点全部接入承诺兜底：引导失败时检测到继续意图/承诺话术即派子Agent真执行用户原话（新增 SubAgentEngine.runSync 同步执行器 45s 必出结果），循环全走完仍未真执行且是纯承诺话术同样兜底，绝不放行空承诺当答案；③新增 isPromiseOnly 承诺话术检测（我帮你/我看一下/我这就去/帮你查/稍等/等我一下等20+前缀，排除含结果数字/链接/✅的真回复）+ promiseFallback 兜底（先推「我这就去处理」→派子Agent真执行→✅任务完成+完整结论必达）；④三处断链点覆盖：首次引导失败、二次引导失败、循环结束仍未执行工具。"),
Triple("v1.197", "机器人平台设置（QQ/微信/公众号三渠道 AI开关·消息记录·主动问候·欢迎语·模型·人设）+ 统一消息记录中心 + 智能体遥控", "把机器人平台配置体系拉到一流智能体平台水平（自研实现）：①机器人设置页——后台「机器人→机器人设置」新增三渠道独立设置面板：AI智能回答开关（关=机器人不 AI 应答，管理指令仍可用；QQ/微信/公众号三处消息入口全部真实生效）、消息记录开关、主动问候开关（关=心跳智能体不再对该渠道主动冒泡）、默认欢迎语/默认模型/默认人设（供后续按渠道兜底）。②统一消息记录中心——新增 platform_messages 表存 QQ/微信/公众号三渠道收发全量消息（方向 in/out、渠道、目标、模型），后台「消息记录」页可筛选渠道/查看内容/清空，超 8000 条自动滚动；QQ 群/QQ私聊/微信/公众号四处收发入口全部埋点。③智能体遥控——沙盒新增 platform_settings_get（查平台设置）/platform_settings_set（改开关，管理员）/platform_messages（查消息记录），一句话「把QQ的AI开关关掉」「查下微信最近消息」即可代改代查。④网关全接口远程可控原则再延伸：平台级配置同样纳入智能体按身份操作范围。"),
Triple("v1.196", "加载中永不消失根治 + 主动发消息工具（send_message_to_user）", "让后台/前端永不再卡「加载中」，让智能体能主动找用户说话：①加载态根治三连——api() 加 15 秒 fetch 超时（AbortController）并返回 timeout 标志，请求挂起不再让 promise 永不 resolve，「加载中」占位不再永远不消失；新增统一请求函数 apiL()（带加载态控制：请求中显示⏳ 加载中…、失败显示红色错误+重试按钮）；AdminJs10.kt 注入全局「加载中」守护（12 秒未响应自动替换为⚠️ 加载超时+刷新按钮，兜底所有页面）。②主动发消息沙盒工具 send_message_to_user——智能体可自主给用户/群主动推送消息（对标一流智能体平台 proactive message，自研实现）：参数 text=内容/target=目标/image=图片/file=文件；QQ 渠道支持 group:群号 与 user:openid 私聊（新增 QqBotManager.sendToUserC2C）；微信渠道调用 sendActiveGreet；公众号渠道调 MpPush 客服消息；权限 user/modify（用户只能发自己会话）。③全量外部项目名残留清零：历史注释里的外部开源项目名全部改写为自研描述（界面零外部来源名）。"),
Triple("v1.195", "多子Agent调度 + Cron定时AI Agent（subagent_run/subagent_result + ai:前缀）", "让智能体拥有分身干活能力，对标一流智能体平台多Agent架构：①多子Agent调度——沙盒新增 subagent_run（派发子任务：task=描述, model=模型, wait=1前台等结果 or 后台）/ subagent_result（查询结果）；子Agent独立上下文、最多8轮、可自主调沙盒工具真执行、线程池并发上限8个，干完出结论；结果存 subagent_tasks 表。②后台任务管理——管理页智能体→子Agent 查看所有子任务（状态/结果/删除，普通用户看自己的），API /api/subagent/tasks。③Cron定时AI Agent——计划任务内容新增 ai: 前缀（如 ai:查一下今天服务商健康并汇报），到点由心跳引擎调子Agent引擎真执行（配合已有 cron 表达式定时主动干活），扩展现有 cmd:/wf:/mail: 前缀。④心跳引擎 executeDueAction 扩展支持 AI 智能体执行。"),
Triple("v1.194", "知识库（RAG 检索增强：多库管理 + 文档分块 + BM25 检索 + 三渠道自动注入）", "上传文档让 AI 基于资料精准回答：①多知识库管理——后台「知识库」菜单可新建/编辑/删除多个知识库（公开/私有，owner 隔离），每库独立文档；②文档自动分块——粘贴 txt/md 内容自动按段落/句子边界递归分块（500字/块、80字重叠，中英混合识别），kb_docs/kb_chunks 表入库；③BM25 稀疏检索——自研词频+逆文档频率打分（无需 embedding 离线可用），searchKbAcross 支持多库跨库检索；④三渠道自动注入——内置聊天/QQ/微信用户提问时自动检索知识库（公开库+绑定账号自己的库），命中结果注入 System Prompt 让 AI 优先参考文档回答（kb_list/kb_search 沙盒工具可自主调用）；⑤管理页检索测试——知识库详情可直接输入检索词验证命中效果。"),
Triple("v1.193", "微信公众号接入（webhook 回调模式·多公众号·关键词回答+AI智能回答·步骤显示开关）", "新增公众号独立模块，与 QQ/微信机器人并行：①多公众号管理——mp_bots 表，每号独立 AppID/AppSecret/Token/EncodingAESKey/加密模式/AI模型/人设/欢迎语/默认回复/关键词开关；管理页「机器人→公众号」支持添加/编辑/删除/详情，列表直接展示每个号的 Webhook 回调地址（微信公众平台「服务器配置」填这个）。②关键词回答——mp_keywords 表每公众号独立规则：触发词（精确/包含/正则）→ 固定回复/AI智能回答/忽略，命中即 5 秒内被动回复秒回。③AI 智能回答——关键词未命中且 AI 开关开时走网关大模型（复用 qtai-sj 等，loopback 同 QQ/微信链路），每粉丝 openid 独立多轮上下文；先回「处理中」占位防 5s 超时，AI 结果通过客服消息异步推送（认证服务号；订阅号借用 48h 会话窗口）。④步骤显示开关——默认 quiet 不推过程，粉丝发「显示步骤」开启 verbose（AI 干活步骤实时推送），「隐藏步骤」关闭；开关按公众号绑定账号记忆。⑤粉丝 openid 可绑定网关账号（权限/余额/用量对齐 QQ/微信），公众号运行日志 mp_logs 全程记录。⑥URL 验签——GET /mp/webhook/{id} 用 sha1(token+ts+nonce) 完成公众平台配置校验。"),
Triple("v1.192", "价格表指定价格全局生效（0=免费公益）+ 消费分佣（下级返佣+模型归属分成）", "让模型定价真正全局可控、让代理真正能靠消费赚钱：①价格表指定模型价格全局生效——模型价格表里设置某个模型的输入价后，全平台所有用户调用该模型都按这个价计费；输入价填 0 = 该模型免费（公益），不再回落默认价；未设置价格的模型才按 模型单价 → 内置默认价 计费；免费模型不套计费规则、免费就是免费。②消费分佣双通道——①下级消费返上级：用户每次消费付费模型扣费成功后，他的邀请人（上级/代理）按自己的佣金比例自动获得返佣入账；②模型归属者分成：别人用了我添加的模型（私有模型 ownerId>0）时，模型添加者按自己的佣金比例自动获得分成入账。佣金实时进余额、记入 balance_log 返佣流水（个人中心余额账单可见，绿字+），个人中心展示累计佣金收益与佣金比例，管理员在用户管理里可编辑每个用户的佣金比例（默认10%）。③修复连带：余额不足的用户看可用模型时，价格表设为0的免费模型正确可见（原逻辑只看模型单价）。"),
Triple("v1.191", "说了不做根治（意图识别扩大 + 真执行才标完成）", "让智能体真正做到说了就做、不做不标完成：①意图识别大扩展——QQ/微信首次无标签分支从只认5个词扩展到30+做事动作词（抓取/爬取/打开网站/查看/查找/搜索/查询/读取/浏览/检查/确认一下/看看/重新/试一下/访问/拉取/获取/执行/跑一下/需要查/查一下/看下/我看/我试/我查/来弄/搞定等），模型说「我重新抓取一下页面内容」这类做事意图也识别并引导输出真标签继续执行，不再直接break返回空话；②真执行才标完成——QQ/微信全部收尾路径（closeBody/清洗/非沙盒/最终返回）的 finish 条件统一改为 executedCalls 判断：真执行过工具才标✅任务完成，只说了没动手标⏹已结束（本轮未执行真实工具），后台沙盒不再出现空话还标完成的假完成；③沙盒状态如实反映执行进度。"),
                                                                                                                                                                        Triple("v1.190", "后台实时沙盒状态完善（模型回复/任务完成实时刷新）", "面板不再一直等待模型回复：①模型回复实时上报——QQ/微信每次模型回复到达（含首次+多轮工具循环内）后台实时刷新为模型已回复内容摘要；②任务完成实时收尾——QQ/微信 Agent 循环跑完（全部收尾路径 closeBody/清洗/普通返回）后台立即标记任务完成，不再一直 running；③面板展示——复用 currentAction/toolResult 字段，等模型回复→模型已回复→任务完成全程实时可见。"),
            Triple("v1.189", "双模式智能体规约（闲聊自然陪聊 + 任务自主Agent，无缝切换人格不变）", "让网关智能体能像真人一样该聊就聊、该干就干：①最高优先级规则注入——作为 System Prompt 最前段，长对话也不会被冲刷，每轮先自检闲聊还是任务；②模式A日常陪聊——聊天/倾诉/唠嗑/生活话题保持人格自然回应，绝不调工具不列功能清单；③模式B Agent自主执行——修bug/写代码/网关配置/查余额/部署/排查/运维等任务自动 ReAct 循环（拆解→调真实工具→评估→收尾），完成任务但人格底色不变（口语化有温度不机械冰冷）；④专属场景——查余额调 user_balance 拿真实数值，机器人对接排查输出适配网关的修复方案。"),
            Triple("v1.188", "Agent 卡死根治（网络工具短超时 + 循环看门狗）", "让智能体像真 Agent 一样边想边干边讲、永不卡住：①根因1——web_search 每次 new OkHttpClient()（readTimeout=0 无限超时）、web_browse 用 UpstreamClient（60s 长连接），目标站挂起时线程永久阻塞，外层 withTimeout(35s) 取消不了同步阻塞 IO，Agent 循环等结果等不到卡死；新增 WebToolClient（connect 8s/read 15s/callTimeout 20s 不重试），web_search/web_browse/image_gen 全部改用它，任何网络工具 20s 内必返回配合 35s withTimeout 兜底；②根因2——QQ/微信 Agent 循环最多 20 轮但轮内可长时间阻塞，卡住就无限等；QQ/微信循环新增看门狗，单任务 90s 强制中断并提示任务处理超时已自动结束，配合后台面板 90s 无进展标记，哪里卡住都能兜底收尾。"),
            Triple("v1.187", "节点域名体系（自定义接入域名，首页隐藏IP优先显示节点）", "新增 node_domains 表 + /api/nodes CRUD：域名/端口（默认80无需填写，443/8443自动https）/国家/说明/启停/设为默认/删除/编辑；POST /api/nodes/auto-detect 一键把当前访问域名加入节点（首次安装引导：无节点时首页顶部提示添加绑定域名，支持自动获取或手动填写）；首页接入实例有节点时默认显示节点域名（隐藏IP），多个节点全部列出可复制，带☆默认/国家/说明/当前标记，无节点才显示IP兜底。"),
            Triple("v1.186", "QQ 私聊不回复 + QQ 不自然修复（AccessToken 401 自动刷新 + 收敛误触发）", "①QQ 私聊收不到回复根治：日志实锤私聊消息发送失败 HTTP 401 AccessToken无效或过期——模型正常处理结果已生成但发送时 Token 被官方吊销本地缓存仍认为有效（7200s 未到期），用户永远看不到回复；修复：私聊/群消息/卡片发送遇 401 自动强制刷新 AccessToken 并重试一次（forceRefreshToken 清缓存→换新 token→重新发送）。②QQ 不像人/总解释没真调工具根治：原 closeBody 收敛触发条件用 loopGuard>0（只要循环过就触发），但假调用引导（模型说正在调用却无标签→引导）也会+1 → 纯聊天被诱导总结已推送的工具结果却没结果→编出没真调任何工具式空转话痨；修复：改用 executedCalls（真执行过工具才触发收敛总结），完全对齐微信。"),
            Triple("v1.185", "进度模式一句话控制 + 智能体全量管理权限", "①进度模式——对 QQ/微信说「隐藏步骤/别发步骤/只回结果/简洁模式」开启简洁模式：干活过程不再推送只回最终结果；说「显示步骤/打开步骤/完整模式」恢复实时过程推送；按绑定用户存储 progress_mode，QQ/微信各自生效，msg语法兼容多种口语表达；②智能体管理权限补齐——沙盒新增 provider_sync（同步服务商模型，管理员）、model_hide/model_unhide（按当前用户隐藏/恢复模型，用户级），已注册 KNOWN_FNS/权限表/KNOWLEDGE_JSON 三处同步，qtai-sj 可直接自主调用，网关全部设置一句话搞定。"),
            Triple("v1.184", "管道 Stage 深化（限流/白名单 Stage 真正接管三渠道）", "统一编排层从骨架到真正生效：①新增 PipelineGate 管道预检——三渠道（内置聊天/QQ/微信）消息进入正式处理前统一过预检；②限流 Stage 真正生效——绑定用户按配额（QPS/每日/RPM/TPM）检查，管理员不限，之前限流只存在于管道骨架没接进实际链路，现在 QQ/微信/内置聊天四入口全部接入；③白名单 Stage 可配——pipeline_whitelist_enabled=true 时未绑定用户仅放行绑定类指令（默认关，不破坏未绑定可聊体验）；④零侵入——只加判断不改原流程，与现有 askModel/并发池完全兼容。"),
            Triple("v1.183", "记忆沉淀事件接入（MEMORY_SAVED 发布 → 首页系统动态）", "事件总线四项事件全部闭环：①三渠道统一发布——在记忆落库统一入口 addMemory 发布 memory.saved 事件（内置聊天/QQ/微信所有记忆沉淀全覆盖，一次接入），携带 userId/title/content/type/importance/source；②订阅→系统动态——高价值长期记忆（importance>=7，如 v1.177 个人信息）实时写入首页系统动态，记住用户一目了然；③可扩展——任意新增插件/记忆分析/用户画像订阅 memory.saved 即可联动；至此事件总线四项事件全部闭环：message.received/message.replied/tool.executed/memory.saved。"),
            Triple("v1.182", "工具执行事件接入（TOOL_EXECUTED 发布 → 首页系统动态实时可见）", "兑现事件总线完整价值：①三渠道统一发布——在沙盒统一执行入口 executeSuspend 发布 tool.executed 事件（内置聊天/QQ/微信所有工具执行全覆盖，一次接入），携带 fn/args/result/userId/channel；②订阅→系统动态——订阅事件并把重要工具执行（modify 类操作 + 失败/异常）写入首页系统动态实时可见，高频只读查询自动过滤不刷屏；③可扩展——任意新增插件/审计/统计订阅 tool.executed 即可联动，无需改核心执行链路。"),
            Triple("v1.181", "QQ 对话自然化（移除静默冷却 + 过程推送配额保护）", "让 QQ 像微信一样自然接话、长任务反馈不中断：①移除 3 秒静默吞消息——AI 路径原 onCooldown 3s 会把用户 3 秒内连发的不同消息静默吞掉（无任何回复），表现 QQ 不接话、像被指令了一下；改为仅同内容防刷屏——3 秒内相同内容才拦截，不同消息立即并发处理（v1.166 并发池），QQ 恢复有来有回连续对话；②过程推送配额保护——QQ 主动消息有每日配额，长任务多轮工具调用逐条烧会提前耗尽配额导致中途推送全失败；单次任务过程推送（💭/🔧/✅）默认最多 5 条（可配 qq_progress_budget），超预算后静默、把配额留给最终回复（必达），微信无此限制不受影响。"),
            Triple("v1.180", "QQ 在线静默守护（修复微信能聊QQ收不到消息）", "根治 QQ 机器人「状态在线却收不到消息」的假死问题：①根因——QQ 官方 WebSocket 在推送通道损坏时不会主动报错（状态仍 ONLINE），旧掉线监控只看 ERROR/OFFLINE 检测不到，表现为微信（长轮询主动拉）正常、QQ（WS 被动收）失灵；②在线假死检测——QqGatewayClient 记录最后一次收到业务消息（Dispatch）的时间 lastDispatchAtMs，READY/群消息/私聊消息都刷新；③静默守护——掉线监控增强：状态 ONLINE 但超过阈值分钟无任何业务消息推送 → 判定通道假死自动重启（默认 30 分钟，可配 qq_silent_guard_min，设 0 关闭）。"),
            Triple("v1.179", "三渠道（QQ/微信）全面接入事件总线", "补全 v1.178 统一消息管道的三渠道覆盖：①QQ 群消息进入管道时发布 message.received 事件（带 groupOpenid 群语义），QQ 私聊消息同样接入；②微信消息进入管道时发布 message.received 事件；③三渠道闭环：内置聊天 + QQ + 微信全部走统一事件总线，任何新增能力只需订阅事件即可三端同时生效。"),
            Triple("v1.178", "统一消息管道 + 事件总线 + 平台适配（三渠道接入）", "把学习到的架构思想真正落进网关主项目：①新增 MessageBus（消息总线）+ MessagePipeline（可插拔管道），把内置聊天/QQ/微信三渠道散落的消息处理收拢成统一入口；②责任链式 Stage（白名单→限流→Agent→回复），每段可插拔可独立开关，新增能力只需加一个 Stage；③平台适配器模式：三渠道差异收敛到适配层，核心逻辑只写一次，新增渠道只需实现一个适配器；④事件驱动解耦：消息收发/回复/工具调用/记忆存取全部走事件总线，各模块解耦，新增插件只需订阅事件。"),
            Triple("v1.177", "记忆智能化：个人信息自动提炼 + 主动回忆 + 智能体体验打磨", "①个人信息自动提炼：对话中用户主动透露的名字/职业/喜好/习惯/家庭/重要约定等信息，按规则识别为高价值长期记忆（importance 高），与普通寒暄分开沉淀，检索时优先命中。②主动回忆：新消息出现「上次/之前/我记得/名字/你叫什么」等回顾信号时，自动调 getMemoriesWithHints 翻阅命中记录注入上下文，机器人像老朋友一样自然接话、不遗忘重要约定。③记忆注入更聪明：按 importance + 最近访问排序，控制注入条数防刷屏；寒暄不背诵、重要不遗忘。④智能体体验打磨：工具过程推送一句话同步进度，结果不刷屏。"),
            Triple("v1.176", "内置聊天接入沙盒工具 + 存储治理铁律", "①修复内置聊天不调用工具的真正根因：AdminApi.chat 构造 messages 时漏注入 SandboxEngine.SYSTEM_PROMPT（QQ/微信均有、独缺内置聊天），模型看不到任何工具知识库（含 linux_run）从不输出调用标签，导致「执行一半就卡住/不会用 Linux」。已补注入，内置聊天现与 QQ/微信一致可自主调度全部沙盒工具。②Linux 端到端验证通过：内置聊天要求「用 Linux 执行 uname」→ 模型自主 [[沙盒:linux_run(cmd=uname -a)]] → qtai-sj 专属终端 proot 真实执行成功（x86_64 Linux）。③proot 固化进 Docker 镜像（服务器 Dockerfile 补 proot/tar/xz-utils + COPY 修正），容器重启不再丢。④存储治理铁律：每次部署必清旧包/镜像/缓存/日志/tmp 并复核磁盘，防存储 100% 爆满锁机（本次真实事故教训已写 DEV_GUIDE 部署章节）。"),
            Triple("v1.175", "Linux接入智能体 + 沙盒卡顿修复 + 执行可见", "①Linux 系统接入沙盒智能体：qtai-sj 新增 linux_run（在 Linux 系统执行命令）/ linux_list（列出 Linux 终端会话）/ linux_create（新建 Linux 终端）三个工具，QQ/微信/内置聊天三渠道均可用，智能体自己会调用 Linux 专属终端干活（如装软件/跑脚本/查系统）。②执行卡住修复：Linux 命令改异步任务机制（长任务后台跑、轮询查结果），不再同步阻塞 30 秒卡死沙盒；沙盒 withTimeout 35s 与机器人单轮 60s 对齐，消除 Agent 循环卡点。③执行可见：AgentRunTracker 循环结束/异常自动标记状态，实时沙盒面板能看清每步干到哪、为何停。"),
            Triple("v1.174", "隐藏延伸至测速/OpenAI接口 + 沙盒Agent运行可视化 + Linux终端系统", "①隐藏功能延伸：模型按用户隐藏不再只过滤模型管理页列表——首页测速排行、OpenAI 兼容接口 /v1/models 同样按当前用户隐藏模型过滤（跟停用一个道理，隐藏=对你彻底不可见不可用）。②沙盒 Agent 运行可视化：新增实时运行状态面板，QQ/微信/内置聊天 正在跑的 Agent 任务（轮次/工具调用/结果/状态）实时推送后台，按绑定用户隔离，群内消息保持简洁不再刷屏过程。③Linux 终端系统：终端页新增「Linux 系统」能力，可下载安装适配的 Ubuntu/Linux rootfs（proot 用户态运行），从此网关内有真实 Linux 环境；新建终端可改时长（默认30分钟/可永久），qtai-sj 专属永久终端不可删除、Agent 可操作。"),
            Triple("v1.173", "服务商Key密码验证提取 + 模型按用户隐藏", "①服务商 API Key 全面脱敏：后台服务商列表 Key 一律掩码显示（管理员也不例外），不再直接明文展示任何人的 Key。②密码验证提取：新增 POST /api/providers/{id}/reveal，需输入该服务商添加者（属主）的登录密码（BCrypt 校验）才能提取完整 Key；系统级服务商验证当前管理员自己的密码；其他管理员也无法直接查看，杜绝互相窥探。③模型按用户隐藏：模型列表每行新增「隐藏」按钮，隐藏后该模型对当前用户关闭显示（纯按用户隔离，非全局）；提供「显示已隐藏」开关随时恢复。④全员可用：后台管理员、用户代理、普通用户都可对自己的模型列表执行隐藏/恢复，互不影响。"),
            Triple("v1.172", "预测式自动切换（思考阶段预热，故障转移毫秒级）", "对齐原APP v3.18.24 预测式预热：①思考阶段介入——当请求发出（含 QQ/微信/qtai-sj 大脑），自动记录当前模型特征（modelId/providerId/请求模态/用户池），触发三级预测预热；②三级预测策略——强制故障池当前命中模型的下一个（池序=切换优先）→ 测速排行榜当前模型的下一个健康模型 → 兜底全局最优模型；③连接预建——对预测目标发轻量 HEAD 请求（5s 超时、后台异步、失败静默），提前完成 TCP+TLS+HTTP/2 握手，连接放入 OkHttp 共享连接池（复用 UpstreamClient 200 连接池）；④切换零感知——故障转移时目标连接已就绪，切换到下一模型毫秒级完成；⑤命中统计——/api/status 新增 prewarm 状态（已预热目标/累计预热次数/累计命中次数），预热命中自动登记。完全后台异步，不阻塞主请求，不影响现有故障转移/测速逻辑。"),
            Triple("v1.171", "模型配置customAlias直接作对外别名 + 显示名按钮颜色修复", "①模型配置里单独模型的自定义别名（customAlias）直接对外生效：/v1/models 对这些模型追加密名条目（id=别名、display_name=别名、alias_of=真实模型），外部 APP 拉列表即看到别名；请求侧 GatewayProxy 实时反查 findModelByAlias（命中 customAlias → 映射回真实模型转发，带归属校验），配置里改别名立即生效，无需额外配置。②修复模型页「🏷️ 显示名管理」按钮文字看不见：青色文字在靛蓝背景上对比度不足，改纯白。③Shizuku 保活宿主APP与綦桐AI网关（RUN_IN_BACKGROUND/START_FOREGROUND/deviceidle 白名单/standby active）。"),
            Triple("v1.170", "模型试用401修复 + 模型自定义显示名(对外别名) + OpenAI余额查询", "①修复模型页「试用」按钮 401：tryModel 的 fetch 请求没带 Authorization 头（/api/chat/stream 强制 requireAuth），补 Bearer token 即可。②模型自定义显示名（对外别名）：复用 model_mappings 表并新增 owner_id 字段做用户隔离——管理员映射全局共享，普通用户可自建自己的别名（如「DeepSeek 免费」→ 真实 deepseek-chat）；/v1/models 对外列表在真实模型后追加别名条目（id=别名、display_name=自定义名），外部 APP 拉模型列表看到的就是自定义名，用别名请求时网关自动反查映射到真实模型转发（同一轮注册的全局/用户映射都能命中）；后台模型页新增「显示名」管理入口（管理员=全部映射，用户=自己的）。③OpenAI 兼容余额查询：新增 GET /v1/dashboard/billing/credit_grants（按 API Key 属主隔离，普通用户只看自己的余额/累计充值/配额用量；本地请求免 key 时归属 0 不泄露），对接方可像 OpenAI 一样查余额。④模型测速与速度排行沿用现有用户隔离逻辑不变（/api/status healthCache 只显示当前用户可见模型）。"),
            Triple("v1.169", "修复工具重复执行（Agent 循环跨轮去重 + 统一标签清洗）", "①根因：模型同一轮输出「[[沙盒:fn()]] 标签 + 正在调用 fn() 自然语言描述」或下一轮复述上一轮调用描述时，格式9（自然语言识别）无条件下启用 → parseCalls 把描述二次解析为真调用 → 同一工具被执行两遍（如「开一个终端开了俩」）。修复双保险：②解析侧跨轮去重：SandboxEngine 新增带 executed 集合的 parseCalls 重载 + callSignature（函数名+参数排序拼接），QQ/微信/AdminApi 三渠道 Agent 循环统一在循环外建 executedSigs，每次工具执行成功后登记签名，下一轮 parseCalls 自动过滤已执行过的调用——同一 fn+参数不会被二次执行，失败异常不登记、允许模型改参数重试；③回传侧统一清洗：新增 SandboxEngine.cleanCallTags 统一清洗器（覆盖原 QQ/微信各自 cleanFunctionTags 全部规则 + 新增「正在调用 fn()/调用 fn()/我需要调用 fn()」自然语言调用描述抹除），三渠道 cleanFunctionTags 全部改为委托它——从源头不给模型照抄的机会。④格式9 收紧：自然语言描述识别仅在严格格式一个都没命中时才启用，且函数名必须真实存在于知识库 KNOWN_FNS。"),
            Triple("v1.168", "QQ 私聊/群记忆场景隔离 + 会话防串台 + 聊天风格自然化", "①修复QQ私聊与群聊长期记忆串台：私聊和群聊现在各自独立读写记忆，不管是否管理员都不再串。绑定账号用户私聊用 qq_c2c、群聊用 qq_group:{群号}；未绑定用户私聊用 qq:c2c:{用户}、群聊用 qq:{群}:{成员}。读取时新场景记忆为空自动回退老数据，存量记忆不丢失。②会话历史 key 加 botId 前缀（{bot.id}:g:群:成员 / {bot.id}:c:用户），多机器人同手机不串台。③修复幽灵回调：被遗弃的旧 WebSocket 延迟回调不再触发误重连。④QQ 渠道新增聊天风格段：说话更像真人朋友，但沙盒铁律不受影响（仅 QQ 渠道，微信侧不变）。"),
            Triple("v1.167", "修复机器人上下文串台（问他这个他说那个）", "根因：Agent 循环把工具调用文本+工具执行结果写入多轮历史，且用户原文滞后补写、收尾重复/缺失 assistant 写回、并发无同步保护 → 下一条新消息进来模型看到错乱上下文尾部，误判旧任务延续。修复（QQ/微信两侧同一套规则）：①入口幂等写入（清尾部脏user→锁内快照→写本次user，上限20）②删工具过程写历史（只在本请求临时上下文传递）③删循环内补写user④收敛/普通/非沙盒三条收尾路径统一只写assistant 最终回复+归属保护（尾部已不是自己user原文则放弃）⑤全部 hist 读写 synchronized 防并发异常。QQ群聊/私聊独立上下文、微信多bot按 bot.id:from 隔离保持不变。"),
            Triple("v1.166", "修复具体模型请求被强制池错误接管（连接卡顿/断连）", "v1.159 把强制故障池错误应用到所有请求，导致具体模型请求（如 deepseek-chat）被强制池接管、请求模型没置首、全部走池内模型还都失败→卡顿/断连。现对齐原APP精确语义：qtai-sj→强制切换（大脑绑定→用户池→全局池→活跃→智能路由兜底，按池顺序故障转移）；其他模型→测速排行（请求模型置首+强制池其余按序作候选，无池时按测速排行故障切换，不再接管请求）。保留v1.159主页系统动态持久化+强制池表格化展示。"),
            Triple("v1.159", "强制故障池对齐原APP结构 + 主页动态持久化", "①qtai-sj专用配置（大脑绑定）真正生效：请求qtai-sj时优先走大脑绑定→用户强制池→全局池→活跃模型，最后才是智能路由/测速排行兜底，不再一上来就跳测速排行。②强制池卡片改表格化展示（对齐测速排行榜：序号/模型/服务商/状态/操作列），每个模型独立一行，▲▼调序/点灯强制切换/移出池按钮分开独立。③新增gateway_logs表持久化系统动态（模型切换/测速完成/故障转移/启动停止），首页「⚡系统动态」先渲染最近10条历史、刷新不丢，再实时增量推送。修复WebUi顶栏VER历史残留。"),
            Triple("v1.158", "强制故障池支持调顺序（序号=切换优先）", "首页强制故障池每个模型新增▲▼排序按钮，点▲上移提高切换优先、点▼下移降低；序号=切换优先，越靠前越先尝试，故障转移严格按池顺序。接口 POST /api/gateway/forced-pool 新增 action=move（dir=up/down），管理员全局池、普通用户自己的池。沙盒 gateway_forced_pool 新增 move 动作+dir 参数，QQ/微信/qtai-sj 可远程调顺序。修复 WebUi 顶栏版本号 VER 历史残留（v1.133→v1.158）。"),
            Triple("v1.157", "六大能力升级（2FA安全 + 四件套 + 冒烟测试）", "两步验证2FA（TOTP，个人中心开启，登录需动态码，防暴力破解）。模型映射（外部请求名→内部模型列表按序路由故障转移）。表达式计费（按模型/角色/时段差异化定价，覆盖价或倍率）。渠道分组（fast/cheap/stable，用户请求组名只在该组内自动选模型）。记忆分组管理（按来源筛选+批量删除）。自动化冒烟测试（scripts/smoke_test.sh发版后自动验证核心链路）。"),
            Triple("v1.156", "机器人提速 + 元宝Bot下线 + 模型权重 + 在线试用", "QQ/微信回复提速（单轮超时90→60s、网关流式空闲300→120s全链路收敛，超时快速失败触发故障转移）。元宝Bot彻底下线（路由/菜单/表/前端全链路移除）。沙盒System Prompt新增自主式自动化编排铁律（失败自动重试2次/多步任务不中断/异步长任务轮询/批量并行/主动补全）。模型权重负载均衡（按渠道优先级加权落地：weight字段默认50，故障转移同延迟权重高优先）。Playground在线试用（模型页每行「试用」按钮，弹窗输入流式试玩）。"),
            Triple("v1.155", "智能体全接口对齐：网关接口全部开放给沙盒 Agent", "沙盒智能体（QQ/微信/qtai-sj）新增 40+ 网关函数，实现后台全部接口远程可控：价格表查询/自定义维护、用量统计、网关总览、系统监控、数据备份/恢复、套餐管理、卡密生成/兑换、SSH 远程执行、工单列表/创建/详情、操作/登录/QQ/微信日志、记忆库查看/添加/清空、QQ用户列表/积分调整、网关全局启停、我的API开关、活跃模型查看/切换、强制故障池管理、自动测速开关、通知配置查看/测试发送、路由规则增删查、我的会话列表。按用户/管理员双层权限隔离，普通用户只读+自助，管理员全权。"),
            Triple("v1.154", "用户管理菜单修复 + 价格表可维护 + 个人中心额度显示", "修复用户管理菜单消失（历史版本误删入口，视图/loader一直在，已补回）。模型价格表可手动维护：新增 model_prices 表+接口（GET/POST/DELETE/clear），管理员可在价格表页添加/编辑/删除/清空自定义价格，计费优先级：自定义表→模型单价→内置表。个人中心账户卡补额度使用+到期时间显示。扫bug：价格表只读→可维护全链路，计费取价逻辑对齐自定义表（余额检查+扣费两处）"),
            Triple("v1.153", "心跳指定目标推送 + 记忆并入总记忆多选 + 页面多选下拉", "心跳推送只发指定目标：不再全群/全联系人广播（QQ发配置的群 heartbeat_target_qq，微信发配置的openid heartbeat_target_wx，没配兜底发第一个群/最近联系人）。记忆并入总记忆+备注来源：管理员记忆页可见全部来源（账号/QQ用户/微信用户/QQ群），每条备注来源；普通用户只看自己的。记忆页多选：复选框全选+批量删除+按来源筛选下拉。模型页多选改下拉：批量操作从按钮改下拉（批量启用/停用/设公用/删除）+执行。服务商页多选：全选+下拉批量删除/启用/停用。修复记忆批量删除接口类型错误、心跳推送目标逻辑"),
            Triple("v1.152", "修复长文截断 + Agent 半途而废（干完才停）", "修复长文被截断：工具结果推送从 take(120) 摘要改为完整推送（QQ/微信单工具+并行全改）。修复「说要继续查却停了」：Agent 循环里模型说继续查/接着弄/下一步但没输出调用标签时原来直接 break，现在识别继续意图并引导输出真标签再执行（最多2次仍无调用才收尾），像自主 Agent 一样干不完绝不听。closeBody 收敛放开：最终答复强调该长则长、分多段列表输出，不再压缩成一句话。分段推送确认无丢尾巴"),
            Triple("v1.151", "全部模型走沙盒Agent + 重要消息主动推送 + 自主化", "QQ/微信全部模型走沙盒 Agent：以前只有配 qtai-sj 的机器人有工具调度能力，现在无论配哪个模型都进完整沙盒 Agent 循环（自主规划→调工具→结果回填→多轮执行轮数20）。心跳引擎新增模型健康告警（可用模型占比<30%自动汇报，QQ群+微信双推）。沙盒新增铁律7重要消息醒目呈现（关键结果前置/异常主动汇报/过程克制结果满足）。web_browse 权限表补齐。沙盒自主化：自主循环/并行批处理/异步终端轮询/主动记忆检索/技能自提炼/网页浏览/模型健康感知"),
            Triple("v1.150", "十项体验升级：官网首页/权限收紧/模态路由/多选/智能体增强", "官网首页上线（/ 根路径未登录显示官网，已登录进控制台）；网关开关仅管理员可操作（普通用户隐藏+403，独立 user-toggle 管自己的 API 开关）；服务商 Key 仅原添加者可见（非属主 **** + 提示）；网关设置新增模态路由（文本/图片/语音/视频/输入/输出 六类可指定固定模型，不设置默认全通）；QQ 机器人掉线重连退避改进（连续失败10次固定60s周期，连上复位，掉线自动恢复不用重启容器）；系统动态去重+只留重要事件+样式低调；模型页多选批量操作（全选/批量启停/设公用/删除）；智能体新增 web_browse 网页浏览（抓取标题/正文/链接，felinks 式）；反代理文档更新官网首页说明"),
            Triple("v1.149", "修复服务商同步模型全部失败（SQLite 参数错位）", "修复「服务商获取模型仍失败」真正根因：addModel 的 INSERT 语句 16 个占位符却传了 19 个参数（v1.105 加授权字段时尾部 supportsVision/Audio/Video 重复复制三遍）→ JDBC「Parameter index out of range」异常，只要该服务商有新增模型同步就必然失败。排查过程：容器内实测上游 /v1/models 全部 HTTP 200、key 有效、itboy 62 个模型都能拉到，但落库为 0 → 定位 SQL 参数不匹配。已修复参数对齐；顺带全库扫描其他 INSERT 均正常"),
            Triple("v1.148", "服务商获取模型失败精准修复", "修复「服务商无法获取模型」：同步模型固定走代理通道导致直连服务商全失败。改为直连+代理双通道（优先直连，失败切代理兜底）；区分具体错误原因展示给前端（网络不通/401鉴权失败/403/404接口不支持/429限流/5xx/格式异常）；兼容 Ollama models[] 与 OpenAI data[] 两种返回格式"),
            Triple("v1.133", "机器人全面审计修复（自主闭环式）", "审计 QQ/微信 askModel 代码定位并修复 7 大缺陷：①微信 loop++ 双递增 bug（每轮+2 → 任务最多跑10轮就被截断=「卡住」元凶）②QQ 缺假调用引导（模型说在调用但没输出标签 → 直接中断，对齐微信 v77）③QQ 单工具执行无异常保护（execute 抛异常 → 整个任务崩溃）④QQ 预推假思考（一进循环就推「正在处理」，与实际脱节，改真思考）⑤hist 不记执行结果（「接着弄」时模型看不到之前干了啥，上下文断档）⑥微信 send lambda 无异常保护（推送失败中断 AI 思考）⑦循环内记录工具调用结果到上下文（连续操作上下文不断链）"),
            Triple("v1.131", "机器人不重复内容（自主式收敛修复）", "修复「重复执行里的内容」：过程推送已实时展示工具结果但最终回复模型又复述。QQ 补 closeBody 最终收敛（循环结束且执行过工具→单独调模型生成简短自然收尾，绝不复述）；newPrompt 精修明确用户已看到结果只做决策严禁重复粘贴；自主闭环式精髓（过程实时推送+最终简洁收尾）"),
            Triple("v1.130", "机器人自主智能进化（QQ/微信）", "QQ/微信 Agent 循环从静默模式改为每步实时推送（💭调用工具→🔧执行细节→✅每步结果→继续下一步）；真思考模式（不再预先推假的思考中，模型真调用才推进展，无调用直接出答案）；进度心跳 30s→10s（长任务不显卡死）；连续操作轮数20不停息，用户不喊停止一直干一直推；停止指令即时打断保留"),
            Triple("v1.128b", "修复内置聊天 401 流式失败", "内置聊天发消息报「流式请求失败（401）」：v1.127 前端直调网关 /v1/chat/completions 用了后台登录 token，而网关只认 sk- API Key。新增 /api/chat/stream 后端 SSE 流式代理（后台登录鉴权→回环转发网关→SSE 字节透传），前端改走新接口，保留打字机流式+思考实时展示"),
            Triple("v1.128", "悬浮胶囊玻璃顶栏", "顶栏悬浮胶囊化（顶部10px留白+左右16px边距+圆角+阴影）；侧边栏/内容区/聊天/toast 全端联动适配；保留聊天顶部不被遮挡、底部输入框贴导航"),
            Triple("v1.127", "内置聊天 SSE 流式流水", "内置聊天改为流式输出（fetch ReadableStream 逐字渲染，打字机效果）；流式中实时展示思考过程折叠（reasoning_content分块累积）；流式完成后自动落库（新会话自动生成ID），历史消息仍走结构化渲染；60ms防抖渲染长回复不卡顿"),
            Triple("v1.123", "性能监控实时化 + 多模态自动切换（图片/语音/视频）", "首页性能监控每10秒自动刷新（内存/线程/GC/流量/缓存命中率）；模型编辑页新增图片理解🖼/语音🎤/视频🎬三能力勾选+列表标识；发送图片/语音/视频请求自动识别模态（支持OpenAI多模态格式），故障转移优先选支持该模态的模型；旧库自动补三列"),
            Triple("v1.122", "聊天 Markdown 渲染全面增强 + 消息一键复制", "标题/表格/无序有序列表/任务清单(- [x])/引用块/行内代码/斜体/链接全部原生渲染；每条助手回复右上角加📋一键复制按钮（含代码/表格原文）；表格引用任务配套样式（主色边框、hover高亮、响应式滚动）"),
            Triple("v1.121", "聊天理解链结构化流水渲染（思考→工具→结果→答案）", "助手回复里的思考过程/工具调用/工具结果/最终答案自动拆成折叠卡片按顺序铺开（💭思考卡/🔧工具调用卡/📦结果卡，点击展开收起）；多轮工具自动成组「思考与工具(N)」；打开旧会话自动对历史消息结构化；纯自研内容解析器（thinking/think/tool/tool_result/search/details），无外部依赖"),
            Triple("v1.120", "聊天界面全新改版（全屏贴合）", "左上角☰三横线展开/关闭会话列表抽屉；聊天区撑满整个可视区不再中间留白；消息气泡圆角优化+用户气泡主色半透明+输入框胶囊样式；移动端会话抽屉84vw紧凑撑满避开底部导航"),
            Triple("v1.118", "技能/工具用户自管理", "QQ/微信发「添加技能 名称|触发词|回复内容」创建自己的技能，「我的技能/删除技能 编号/停用技能 编号」管理；qtai-sj 新增 skill_my/add/del/toggle（普通用户可加自己的技能，管理员可管公共）；三端自动生效；技能归属隔离"),
            Triple("v1.117", "机器人全接口远程化", "网关全部功能远程可查可改：新增 provider_list/add/update/delete/enable/disable、model_set_name/price/public/authorized/delete、api_key_list/create/delete、user_list/set_balance/set_role/delete、config_get/set、announcement_list/add/delete、ticket_reply/close 等智能体管理函数；QQ/微信/qtai-sj 三通道共用；权限模型：管理员全量读写，普通用户只读自己的，公告人人可读"),
            Triple("v1.116", "页面重划+机器人流畅性三连修+Git版本查询", "个人中心/网关设置重划（人格/改密/大脑绑定/语言/限流移个人中心）；机器人停止即时生效（发停止立即中断模型调用）；不间断追问（执行中发新消息立即接入上下文继续干）；Agent轮数8→20单轮等待90秒（多思考不停息）；长任务每30秒推进度；qtai-sj新增git_version/git_log查版本与提交历史"),
            Triple("v1.115", "记忆补全+扣费显示+统计并发安全", "微信长期记忆补全（未绑定用户按openid记忆，对齐QQ）；新增群级公共记忆（群内话题公共沉淀、成员共享上下文）；余额账单小额扣费4位小数显示（不再显示¥0.00）；API Key标签改参数传递（修复万人并发下按密钥统计串号/不同步）；普通用户用量统计补上行/下行字节列；新增微信/群记忆管理接口"),
            Triple("v1.114", "功能快捷面板（QQ/微信）", "QQ/微信发「功能/帮助/怎么用」一键看常用指令（签到/查余额/网关状态/体检/提醒/待办/切换人格/画图等），管理员额外显示管理指令"),
            Triple("v1.113", "人格切换（多角色对话）", "QQ/微信发「切换人格 程序员/知心姐姐/翻译官/老师/助手/默认」切换qtai-sj角色卡，对话风格随之改变，按用户独立存储；发「查看人格」看当前设定"),
            Triple("v1.112", "qtai-sj 更聪明（主动记忆+任务节奏+对话温度）", "主动用记忆回忆上下文；复杂任务先给一句话计划再执行、关键步骤简短同步不刷屏；对话口语化有温度自然回应；追问有度一次只问最关键的1个问题"),
            Triple("v1.111", "菜单分类重构+网关设置瘦身", "菜单重分类为5大板块（概览/模型接入/机器人/智能体/系统）；网关设置改管理员专属，个人配置归位个人中心；用户隔离全面核验（技能/工作流/MCP/工单/日志/公告按当前用户隔离）"),
            Triple("v1.110", "静默Agent+充值权限修复+机器人掉线修复", "修复严重bug：充值/扣款技能无管理员校验（任何用户可给自己充钱）→已加管理员/代理守卫；Agent静默模式（QQ/微信）思考→找工具→只回最终结果；qtai-sj智能理解增强；机器人掉线自动重连优化"),
            Triple("v1.109", "费用修复 + API 持久不掉线（超时兜底）", "费用不再0.000——模型未设自定义价时自动用价格表默认价计费；非流式请求加60s读超时+120s总超时，流式SSE加5分钟空闲超时，上游挂起快速失败→故障转移→友好提示，对接者不再收重试5遍不回复"),
            Triple("v1.108", "用量统计修复（token/费用/密钥统计全正常）", "修复API密钥用量统计不到（currentApiKeyLabel从未赋值→从请求attributes读取）；修复流式token全0（SSE流内解析usage）；按模型用量汇总加删除按钮；传输明细费用随token正确计算"),
            Triple("v1.107", "用量统计完善 + 万人并发 + 多项体验修复", "按API密钥用量可单独删除某Key统计；OkHttp连接池5→200每host并发200 Dispatcher256线程顶万人并发；/v1/models按测速排序附healthy修复不可用模型返回空白；余额扣费流水备注带模型名；管理员可调整用户余额和累计充值；移除智能工具页；弹窗支持滚动；首页统计卡片与网关控制隔开"),
            Triple("v1.106", "对外模型展示服务商 P 标识", "对外 /v1/models 每个模型显示「P几·模型名」（服务商自定义ID或P+ID），新增 provider_label/provider_name 字段；后台模型页/聊天下拉/密钥选择器同步显示 P 标识，前后台一一对应"),
            Triple("v1.105", "密钥页模型用户隔离 + 模型可授权用户", "密钥添加/编辑可选模型动态按当前用户隔离（管理员=全部，普通用户=公用+自己的+被授权）；模型可授权给指定用户/代理单独使用（授权用户+属主可见，配合自定义单价独立收费）；网关API与/v1/models按API Key属主隔离模型列表"),
            Triple("v1.104", "admin 页面 JS 语法错误修复", "修复 admin 页 SyntaxError（missing ) after argument list）：文件管理器重命名/删除按钮传文件名由引号转义改为 encodeURIComponent 传参、函数内 decodeURIComponent 还原；修复 fmLoad/fmGlob/fmRename/fmDelete 函数闭合结构错乱"),
            Triple("v1.103", "SSH持久化 + 文件管理增强 + Agent进度 + 每日体检", "SSH配置存数据库重启不丢；文件管理器新增重命名/删除（安全护栏）；QQ/微信多步执行显示第N步/共M步进度；启动预置每天8点 sys_health 体检任务（幂等）"),
            Triple("v1.102", "计划任务到期执行真动作", "定时任务 content 支持前缀分派——cmd:命令跑终端 / wf:工作流名触发工作流 / mail:收件人|主题|内容发邮件 / 默认纯提醒；到点自动执行并随心跳推送结果"),
            Triple("v1.101", "Agent 卡顿修复（说执行必返回）", "模型调用加总超时兜底（QQ 45s/微信 40s）——上游模型慢或挂起时快速返回处理超时提示，不再让用户干等，Agent 循环不会无限卡住"),
            Triple("v1.100", "UI修复 + 终端增强 + 指南同步", "修复移动端侧边栏「关于我们」被底部导航遮挡、终端「永久」时长被误存30分钟；关于页更新日志与 README 同步全量展示；终端新增文件管理/共享存储挂载增强"),
            Triple("v1.99", "待办列表显示提醒时间", "todo_list 每条待办显示提醒时间（⏰ MM-dd HH:mm 提醒 / 已提醒），配合 v1.98 待办到点提醒闭环"),
            Triple("v1.98", "待办到点提醒闭环", "todo_add 支持 remind_minutes（多少分钟后提醒），到点自动推送 QQ 群 + 微信（todos 表加 remind_at/remind_sent 列 + 每 5 秒调度器扫到期，防重复推送）"),
            Triple("v1.97", "智能路由", "简单问题自动走便宜快模型（mini/flash/lite 按延迟排序），复杂任务自动选强模型（pro/max/sonnet/deepseek-r1 按上下文+延迟）；用户点灯/强制池仍最高优先"),
            Triple("v1.96", "内置聊天页自定义技能自动触发", "skills 表技能命中触发词直接执行（对齐 QQ/微信）——skill 编码走网关技能执行器、沙盒函数名走沙盒、固定回复直接发文本、其他走工作流引擎"),
            Triple("v1.95", "工作流模板市场 + 沙盒函数兼容", "后台工作流页新增模板市场（每日网关体检/余额报告/模型速查）一键创建；工作流/技能里的 skill 步骤支持沙盒函数名（sys_health/cache_stats/update_logs 等）"),
            Triple("v1.94", "技能市场 + 自定义技能真执行", "后台技能页新增技能市场（10个常用技能包一键安装）；修复自定义技能命中只发文本不执行的bug——按动作类型真执行（技能编码/沙盒函数/固定回复/工作流）"),
            Triple("v1.93", "响应缓存后台管理", "设置页新增启用响应缓存开关+缓存统计按钮（实时看条数/命中次数/一键清空），新增缓存统计与清理接口"),
            Triple("v1.92", "网关增强：响应缓存+记忆闭环+技能自进化", "相同请求5分钟缓存命中直接返回（实测快480倍）；微信qtai-sj模式也沉淀长期记忆；skill_auto_learn模型完成任务主动沉淀可复用技能；SYSTEM_PROMPT新增自进化引导"),
            Triple("v1.91", "QQ机器人稳定化", "修复掉线重连Timer叠加、换token失败杀旧连接、启停按钮不动态三大问题；掉线自动重登提速到60秒"),
            Triple("v1.90", "技能自动触发 + 图像生成封装", "skill_learn学会的技能按触发词自动匹配执行（QQ/微信全通道）；image_gen沙盒函数真出图（优先本地画图通道）"),
            Triple("v1.84", "周期任务调度引擎", "新增标准 cron 周期任务：支持 分 时 日 月 周 表达式（如 0 8 * * * 每天8点、*/30 * * * * 每30分钟），到期自动执行并滚动到下一周期"),
            Triple("v1.83", "返回内容不截断", "工具执行结果/工作流/终端大输出完整推送，超长自动分多条不丢内容"),
            Triple("v1.82", "并行工具执行", "Agent 多工具并发执行，批量查询几秒全出"),
            Triple("v1.81", "执行纪律强化", "说了就必须做/少问多干/交付真实成果/完成前自我验证/并行批处理"),
            Triple("v1.80", "邮件发送", "新增邮件发送真功能，根除假调用"),
            Triple("v1.79", "MCP 增强 + 沙盒隔离", "MCP 工具 schema 面板、连接状态、终端按用户隔离"),
            Triple("v1.78", "微信回复去重", "工具结果实时推送后最终回复不重复"),
            Triple("v1.77", "假调用修复", "自然语言描述也能识别执行"),
            Triple("v1.76", "心跳高级配置 + 计划任务 + 远程启停 + 微信提醒/记忆", "网关设置页心跳UI、计划任务表、机器人远程启停、微信提醒/记忆"),
            Triple("v1.75", "qtai-sj 真人化", "自主找工具、思考推送、自由停止"),
            Triple("v1.74", "微信多轮上下文", "微信 Agent 循环 + 思考推送 + 每用户隔离"),
            Triple("v1.73", "微信功能对齐QQ", "技能/游戏/插件/工作流微信全打通"),
            Triple("v1.72", "智能工具真融合", "状态一览 + 微信动态预览 + 日志管理"),
            Triple("v1.71", "大消息分段 + 人设生效", "超长消息分多条推送，人设始终注入"),
            Triple("v1.70", "微信编辑修复", "编辑保存不覆盖 token")
        )
        // ★ v1.168 修复更新日志排序：addUpdateLog 默认用当前时间戳，每次启动遍历会把历史版本 released_at 刷新成无序值
        //   （旧版本反而排最前）。改为按列表索引（新→旧）显式递减时间戳，ORDER BY released_at DESC 恒为最新在前。
        val now = System.currentTimeMillis()
        logs.forEachIndexed { idx, (v, t, d) -> addUpdateLog(v, t, d, now - idx * 60000L) }
    }

    fun markScheduledTaskDone(id: Long) {
        stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
    }

    /** ★ v84/v85 周期/循环任务推进：执行后把 run_at 推到下一时刻（cron→下一匹配；interval→+间隔分钟；否则 done） */
    fun advanceScheduledTask(id: Long, cronExpr: String, intervalMinutes: Int, now: Long) {
        if (cronExpr.isNotBlank()) {
            val next = com.qitong.gateway.sandbox.CronExpression.parse(cronExpr)?.next(now)
            if (next != null) {
                stmt("UPDATE scheduled_tasks SET run_at=?, status='pending' WHERE id=?", next, id)
            } else {
                stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
            }
        } else if (intervalMinutes > 0) {
            // 固定间隔循环：下次 = now + interval
            stmt("UPDATE scheduled_tasks SET run_at=?, status='pending' WHERE id=?", now + intervalMinutes * 60_000L, id)
        } else {
            stmt("UPDATE scheduled_tasks SET status='done' WHERE id=?", id)
        }
    }

    fun cancelScheduledTask(id: Long, userOpenid: String? = null) {
        if (userOpenid != null) stmt("UPDATE scheduled_tasks SET status='cancelled' WHERE id=? AND user_openid=?", id, userOpenid)
        else stmt("UPDATE scheduled_tasks SET status='cancelled' WHERE id=?", id)
    }

    // ============ 待办任务（v88：QQ/微信/qtai-sj 通用；v98 加到点提醒） ============

    fun addTodo(userOpenid: String, channel: String, content: String, remindAt: Long = 0): Long {
        stmt(
            "INSERT INTO todos (user_openid,channel,content,done,created_at,remind_at) VALUES (?,?,?,0,?,?)",
            userOpenid, channel, content, System.currentTimeMillis(), remindAt
        )
        return lastInsertId()
    }

    /** ★ v98 到期待办提醒：remind_at<=now 且未推送 且未完成 */
    fun getDueTodoReminders(now: Long): List<Map<String, Any?>> =
        query("SELECT * FROM todos WHERE done=0 AND remind_at>0 AND remind_sent=0 AND remind_at<=?", now).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userOpenid" to (it["user_openid"] as? String ?: ""),
                "channel" to (it["channel"] as? String ?: "qq"),
                "content" to (it["content"] as? String ?: "")
            )
        }

    /** ★ v98 标记待办提醒已推送 */
    fun markTodoReminded(id: Long) {
        stmt("UPDATE todos SET remind_sent=1 WHERE id=?", id)
    }

    fun getTodos(userOpenid: String, includeDone: Boolean = false): List<Map<String, Any?>> {
        val cond = if (includeDone) "user_openid=?" else "user_openid=? AND done=0"
        return query("SELECT * FROM todos WHERE $cond ORDER BY done ASC, id DESC LIMIT 100", userOpenid).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "content" to (it["content"] as? String ?: ""),
                "done" to ((it["done"] as? Number)?.toInt() ?: 0),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "doneAt" to ((it["done_at"] as? Number)?.toLong() ?: 0),
                "remindAt" to ((it["remind_at"] as? Number)?.toLong() ?: 0),
                "remindSent" to ((it["remind_sent"] as? Number)?.toInt() ?: 0)
            )
        }
    }

    fun markTodoDone(id: Long, userOpenid: String): Boolean {
        stmt("UPDATE todos SET done=1, done_at=? WHERE id=? AND user_openid=?", System.currentTimeMillis(), id, userOpenid)
        return true
    }

    fun deleteTodo(id: Long, userOpenid: String) {
        stmt("DELETE FROM todos WHERE id=? AND user_openid=?", id, userOpenid)
    }

    // ============ SSH 配置持久化（v1.104：重启不丢） ============

    fun saveSshConfig(name: String, host: String, port: Int, username: String, password: String, privateKey: String = ""): Boolean {
        if (name.isBlank() || host.isBlank() || username.isBlank()) return false
        stmt(
            """INSERT INTO ssh_configs (name,host,port,username,password,private_key,created_at) VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(name) DO UPDATE SET host=excluded.host, port=excluded.port, username=excluded.username,
               password=excluded.password, private_key=excluded.private_key""",
            name, host, port, username, password, privateKey, System.currentTimeMillis()
        )
        return true
    }

    fun listSshConfigs(): List<Map<String, Any?>> =
        query("SELECT * FROM ssh_configs ORDER BY created_at DESC").map {
            mapOf(
                "name" to (it["name"] as? String ?: ""),
                "host" to (it["host"] as? String ?: ""),
                "port" to ((it["port"] as? Number)?.toInt() ?: 22),
                "username" to (it["username"] as? String ?: ""),
                "hasPassword" to ((it["password"] as? String ?: "").isNotBlank())
            )
        }

    fun getSshConfig(name: String): Map<String, Any?>? =
        query("SELECT * FROM ssh_configs WHERE name=?", name).firstOrNull()?.let {
            mapOf(
                "name" to (it["name"] as? String ?: ""),
                "host" to (it["host"] as? String ?: ""),
                "port" to ((it["port"] as? Number)?.toInt() ?: 22),
                "username" to (it["username"] as? String ?: ""),
                "password" to (it["password"] as? String ?: ""),
                "privateKey" to (it["private_key"] as? String ?: "")
            )
        }

    fun deleteSshConfig(name: String): Boolean {
        stmt("DELETE FROM ssh_configs WHERE name=?", name)
        return true
    }

    // ============ 会话搜索（v88：跨对话检索历史记忆，对齐 session_search） ============

    /** ★ v88 简单记忆检索：按关键词在 brain_memory 里搜（LIKE 匹配 title/content），返回最近命中 */
    fun searchMemories(userId: Long, keyword: String, limit: Int = 8): List<Map<String, Any?>> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        return query(
            "SELECT * FROM brain_memory WHERE user_id=? AND (title LIKE ? OR content LIKE ?) ORDER BY timestamp DESC LIMIT $limit",
            userId, "%$kw%", "%$kw%"
        ).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "timestamp" to ((it["timestamp"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    // ============ 配置（替代 SharedPreferences） ============

    fun getAllConfigs(): List<Map<String, String>> =
        query("SELECT key, value FROM gateway_config").map { row ->
            mapOf(
                "key" to (row["key"] as? String ?: ""),
                "value" to (row["value"] as? String ?: "")
            )
        }

    fun getConfig(key: String, default: String = ""): String {
        return query("SELECT value FROM gateway_config WHERE key=?", key).firstOrNull()?.values?.firstOrNull()?.toString() ?: default
    }

    fun setConfig(key: String, value: String) {
        val exists = queryOne("SELECT COUNT(*) FROM gateway_config WHERE key=?", key) ?: 0
        if (exists > 0) {
            stmt("UPDATE gateway_config SET value=? WHERE key=?", value, key)
        } else {
            stmt("INSERT INTO gateway_config (key, value) VALUES (?,?)", key, value)
        }
    }

    /** 用户级配置：key = "user:{userId}:{confKey}" */
    fun getUserConfig(userId: Long, key: String, default: String = ""): String =
        getConfig("user:$userId:$key", default)

    fun setUserConfig(userId: Long, key: String, value: String) {
        setConfig("user:$userId:$key", value)
    }

    // ============ 登录会话（7天免登录） ============

    /** 保存会话token，days天后过期 */
    fun saveSession(token: String, userId: Long, days: Long) {
        val expires = System.currentTimeMillis() + days * 24 * 60 * 60 * 1000
        stmt("INSERT OR REPLACE INTO sessions (token, user_id, expires_at) VALUES (?,?,?)", token, userId, expires)
    }

    /** 按token取用户ID（过期返回null） */
    fun getSessionUser(token: String): Long? {
        val row = query("SELECT user_id, expires_at FROM sessions WHERE token=?", token).firstOrNull() ?: return null
        val expires = (row["expires_at"] as? Number)?.toLong() ?: 0
        if (System.currentTimeMillis() > expires) {
            stmt("DELETE FROM sessions WHERE token=?", token)
            return null
        }
        return (row["user_id"] as? Number)?.toLong()
    }

    /** 删除会话（注销） */
    fun deleteSession(token: String) {
        stmt("DELETE FROM sessions WHERE token=?", token)
    }

    fun getAllConfig(): Map<String, String> =
        query("SELECT * FROM gateway_config").associate { (it["key"] as? String ?: "") to (it["value"] as? String ?: "") }

    // ============ API 密钥 ============

    fun getApiKeys(): List<ApiKeyEntry> =
        query("SELECT * FROM api_keys ORDER BY created_at").map { rowToApiKey(it) }

    fun getApiKeysByOwner(ownerId: Long): List<ApiKeyEntry> =
        query("SELECT * FROM api_keys WHERE owner_id=0 OR owner_id=? ORDER BY created_at", ownerId).map { rowToApiKey(it) }

    private fun rowToApiKey(it: Map<String, Any?>): ApiKeyEntry = ApiKeyEntry(
        key = it["key"] as? String ?: "",
        label = it["label"] as? String ?: "",
        enabled = (it["enabled"] as? Number)?.toInt() == 1,
        allowedModels = (it["allowed_models"] as? String ?: "[]").let { s ->
            try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(s) } catch (_: Exception) { emptyList() }
        },
        qtaiSjAccess = (it["qtai_sj_access"] as? Number)?.toInt() == 1,
        createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
        ownerId = (it["owner_id"] as? Number)?.toLong() ?: 0
    )

    fun addApiKey(e: ApiKeyEntry): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM api_keys WHERE key=?", e.key) ?: 0
        if (exists > 0) return false
        val allowed = kotlinx.serialization.json.Json.encodeToString(e.allowedModels)
        stmt("INSERT INTO api_keys (key,label,enabled,allowed_models,qtai_sj_access,created_at,owner_id) VALUES (?,?,?,?,?,?,?)", e.key, e.label, if (e.enabled) 1 else 0, allowed, if (e.qtaiSjAccess) 1 else 0, e.createdAt, e.ownerId)
        return true
    }

    fun deleteApiKey(key: String) {
        stmt("DELETE FROM api_keys WHERE key=?", key)
    }

    fun updateApiKey(e: ApiKeyEntry): Boolean {
        val exists = queryOne("SELECT COUNT(*) FROM api_keys WHERE key=?", e.key) ?: 0
        if (exists == 0L) return false
        val allowed = kotlinx.serialization.json.Json.encodeToString(e.allowedModels)
        stmt("UPDATE api_keys SET label=?,enabled=?,allowed_models=?,qtai_sj_access=?,owner_id=? WHERE key=?", e.label, if (e.enabled) 1 else 0, allowed, if (e.qtaiSjAccess) 1 else 0, e.ownerId, e.key)
        return true
    }

    fun validateApiKey(key: String): ApiKeyEntry? =
        query("SELECT * FROM api_keys WHERE key=? AND enabled=1", key).firstOrNull()?.let {
            ApiKeyEntry(
                key = it["key"] as? String ?: "",
                label = it["label"] as? String ?: "",
                enabled = true,
                allowedModels = (it["allowed_models"] as? String ?: "[]").let { s ->
                    try { kotlinx.serialization.json.Json.decodeFromString<List<String>>(s) } catch (_: Exception) { emptyList() }
                },
                qtaiSjAccess = (it["qtai_sj_access"] as? Number)?.toInt() == 1,
                createdAt = (it["created_at"] as? Number)?.toLong() ?: 0,
                ownerId = (it["owner_id"] as? Number)?.toLong() ?: 0
            )
        }

    // ============ 记忆配置（对齐原APP MemoryConfig：模型独立记忆） ============

    fun getMemoryConfig(userId: Long): Map<String, Any?> {
        val row = query("SELECT * FROM memory_config WHERE user_id=?", userId).firstOrNull()
        return mapOf(
            "userId" to userId,
            "enabled" to (((row?.get("enabled") as? Number)?.toInt() ?: 1) == 1),
            "saveMode" to (row?.get("save_mode") as? String ?: "normal"),
            "empathyLevel" to ((row?.get("empathy_level") as? Number)?.toInt() ?: 8),
            "thinkingDepth" to ((row?.get("thinking_depth") as? Number)?.toInt() ?: 3),
            "catchphrases" to (row?.get("catchphrases") as? String ?: ""),
            "forbiddenWords" to (row?.get("forbidden_words") as? String ?: ""),
            "expertise" to (row?.get("expertise") as? String ?: "全栈通用"),
            "communicationStyle" to (row?.get("communication_style") as? String ?: "自然亲切、像朋友聊天"),
            "modelIndependent" to (((row?.get("model_independent") as? Number)?.toInt() ?: 0) == 1)
        )
    }

    fun saveMemoryConfig(userId: Long, config: Map<String, Any?>) {
        val now = System.currentTimeMillis()
        val enabled = if ((config["enabled"] as? Boolean) == true) 1 else 0
        val saveMode = config["saveMode"] as? String ?: "normal"
        val empathy = (config["empathyLevel"] as? Number)?.toInt() ?: 8
        val thinking = (config["thinkingDepth"] as? Number)?.toInt() ?: 3
        val catchphrases = config["catchphrases"] as? String ?: ""
        val forbidden = config["forbiddenWords"] as? String ?: ""
        val expertise = config["expertise"] as? String ?: "全栈通用"
        val style = config["communicationStyle"] as? String ?: "自然亲切、像朋友聊天"
        val independent = if ((config["modelIndependent"] as? Boolean) == true) 1 else 0
        val exists = queryOne("SELECT COUNT(*) FROM memory_config WHERE user_id=?", userId) ?: 0
        if (exists > 0) {
            stmt("UPDATE memory_config SET enabled=?, save_mode=?, empathy_level=?, thinking_depth=?, catchphrases=?, forbidden_words=?, expertise=?, communication_style=?, model_independent=?, updated_at=? WHERE user_id=?",
                enabled, saveMode, empathy, thinking, catchphrases, forbidden, expertise, style, independent, now, userId)
        } else {
            stmt("INSERT INTO memory_config (user_id,enabled,save_mode,empathy_level,thinking_depth,catchphrases,forbidden_words,expertise,communication_style,model_independent,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                userId, enabled, saveMode, empathy, thinking, catchphrases, forbidden, expertise, style, independent, now)
        }
    }

    // ============ 公告（管理员发布，首页顶部展示） ============

    fun getAnnouncements(limit: Int = 50): List<Map<String, Any?>> =
        query("SELECT * FROM announcements ORDER BY is_pinned DESC, created_at DESC LIMIT $limit").map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "title" to (it["title"] as? String ?: ""),
                "content" to (it["content"] as? String ?: ""),
                "authorId" to ((it["author_id"] as? Number)?.toLong() ?: 0),
                "isPinned" to (((it["is_pinned"] as? Number)?.toInt() ?: 0) == 1),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun addAnnouncement(title: String, content: String, authorId: Long, isPinned: Boolean) {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO announcements (title,content,author_id,is_pinned,created_at,updated_at) VALUES (?,?,?,?,?,?)",
            title, content, authorId, if (isPinned) 1 else 0, now, now)
    }

    fun updateAnnouncement(id: Long, title: String, content: String, isPinned: Boolean) {
        stmt("UPDATE announcements SET title=?, content=?, is_pinned=?, updated_at=? WHERE id=?",
            title, content, if (isPinned) 1 else 0, System.currentTimeMillis(), id)
    }

    fun deleteAnnouncement(id: Long) {
        stmt("DELETE FROM announcements WHERE id=?", id)
    }

    // ============ 工单（用户提交，管理员反馈，聊天式） ============

    fun getTickets(userId: Long?, isAdmin: Boolean, limit: Int = 100): List<Map<String, Any?>> {
        val sql = if (isAdmin) "SELECT * FROM tickets ORDER BY updated_at DESC LIMIT $limit"
            else "SELECT * FROM tickets WHERE user_id=? ORDER BY updated_at DESC LIMIT $limit"
        return (if (isAdmin) query(sql) else query(sql, userId)).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "title" to (it["title"] as? String ?: ""),
                "status" to (it["status"] as? String ?: "open"),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0),
                "closedAt" to ((it["closed_at"] as? Number)?.toLong() ?: 0),
                "lastMsg" to getTicketLastMessage((it["id"] as Number).toLong())
            )
        }
    }

    fun getTicketLastMessage(ticketId: Long): String =
        query("SELECT content FROM ticket_messages WHERE ticket_id=? ORDER BY id DESC LIMIT 1", ticketId)
            .firstOrNull()?.get("content") as? String ?: ""

    fun addTicket(userId: Long, title: String): Long {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO tickets (user_id,title,status,created_at,updated_at) VALUES (?,?,?,?,?)",
            userId, title, "open", now, now)
        return lastInsertId()
    }

    fun getTicketMessages(ticketId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM ticket_messages WHERE ticket_id=? ORDER BY id ASC", ticketId).map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "ticketId" to ((it["ticket_id"] as? Number)?.toLong() ?: 0),
                "senderId" to ((it["sender_id"] as? Number)?.toLong() ?: 0),
                "role" to (it["role"] as? String ?: "user"),
                "content" to (it["content"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun addTicketMessage(ticketId: Long, senderId: Long, role: String, content: String) {
        val now = System.currentTimeMillis()
        stmt("INSERT INTO ticket_messages (ticket_id,sender_id,role,content,created_at) VALUES (?,?,?,?,?)",
            ticketId, senderId, role, content, now)
        stmt("UPDATE tickets SET updated_at=? WHERE id=?", now, ticketId)
    }

    fun updateTicketStatus(ticketId: Long, status: String) {
        val closedAt = if (status == "closed") System.currentTimeMillis() else 0
        stmt("UPDATE tickets SET status=?, closed_at=?, updated_at=? WHERE id=?", status, closedAt, System.currentTimeMillis(), ticketId)
    }

    fun deleteTicket(ticketId: Long) {
        stmt("DELETE FROM tickets WHERE id=?", ticketId)
    }

    fun isTicketOwner(ticketId: Long, userId: Long): Boolean =
        (queryOne("SELECT user_id FROM tickets WHERE id=?", ticketId)?.takeIf { it == userId } ?: 0L) == userId

    // ============ 操作日志（管理员查看） ============

    fun addOpLog(userId: Long, username: String, action: String, detail: String, ip: String = "") {
        try {
            stmt("INSERT INTO op_logs (user_id,username,action,detail,ip,created_at) VALUES (?,?,?,?,?,?)",
                userId, username, action, detail, ip, System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    // ============ Agent 运行状态持久化（P0-B：重启不丢） ============

    /** 写入/更新一条 Agent 运行记录（幂等 upsert） */
    fun upsertRun(id: String, channel: String, userKey: String, userName: String, status: String, round: Int,
                  currentAction: String, toolCall: String, toolResult: String, startedAt: Long, updatedAt: Long) {
        try {
            stmt(
                """INSERT OR REPLACE INTO agent_runs (id,channel,user_key,user_name,status,round,current_action,tool_call,tool_result,started_at,updated_at)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?)""",
                id, channel, userKey, userName, status, round, currentAction, toolCall, toolResult, startedAt, updatedAt
            )
        } catch (_: Exception) {}
    }

    /** 按状态列出运行记录（按开始时间倒序） */
    fun listRunsByStatus(status: String, limit: Int = 100): List<Map<String, Any?>> = try {
        query(
            "SELECT * FROM agent_runs WHERE status=? ORDER BY started_at DESC LIMIT $limit", status
        ).map {
            mapOf(
                "id" to (it["id"] as? String ?: ""),
                "channel" to (it["channel"] as? String ?: ""),
                "userKey" to (it["user_key"] as? String ?: ""),
                "userName" to (it["user_name"] as? String ?: ""),
                "status" to (it["status"] as? String ?: ""),
                "round" to ((it["round"] as? Number)?.toInt() ?: 0),
                "currentAction" to (it["current_action"] as? String ?: ""),
                "toolCall" to (it["tool_call"] as? String ?: ""),
                "toolResult" to (it["tool_result"] as? String ?: ""),
                "startedAt" to ((it["started_at"] as? Number)?.toLong() ?: 0L),
                "updatedAt" to ((it["updated_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    } catch (_: Exception) { emptyList() }

    /** 把库中所有 running 标记为 interrupted（启动时清理上次崩溃残留） */
    fun markRunsInterrupted() {
        try {
            stmt("UPDATE agent_runs SET status='interrupted', updated_at=? WHERE status='running'", System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    /** 登录日志（宝塔风格：成功/失败 + IP + 详情） */
    fun addLoginLog(userId: Long, username: String, success: Boolean, ip: String, detail: String = "") {
        try {
            stmt("INSERT INTO login_logs (user_id,username,success,ip,detail,created_at) VALUES (?,?,?,?,?,?)",
                userId, username, if (success) 1 else 0, ip, detail, System.currentTimeMillis())
        } catch (_: Exception) {}
    }

    /** 登录日志查询：管理员=全部；普通用户=自己的 */
    fun getLoginLogs(userId: Long? = null, limit: Int = 200): List<Map<String, Any?>> {
        val list = if (userId != null && userId > 0) {
            query("SELECT * FROM login_logs WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId)
        } else {
            query("SELECT * FROM login_logs ORDER BY id DESC LIMIT $limit")
        }
        return list.map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "username" to (it["username"] as? String ?: ""),
                "success" to ((it["success"] as? Number)?.toInt() == 1),
                "ip" to (it["ip"] as? String ?: ""),
                "detail" to (it["detail"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** 操作日志查询：管理员=全部；普通用户=自己的（用户独立） */
    fun getOpLogs(userId: Long? = null, limit: Int = 200): List<Map<String, Any?>> {
        val list = if (userId != null && userId > 0) {
            query("SELECT * FROM op_logs WHERE user_id=? ORDER BY id DESC LIMIT $limit", userId)
        } else {
            query("SELECT * FROM op_logs ORDER BY id DESC LIMIT $limit")
        }
        return list.map {
            mapOf(
                "id" to ((it["id"] as Number).toLong()),
                "userId" to ((it["user_id"] as? Number)?.toLong() ?: 0),
                "username" to (it["username"] as? String ?: ""),
                "action" to (it["action"] as? String ?: ""),
                "detail" to (it["detail"] as? String ?: ""),
                "ip" to (it["ip"] as? String ?: ""),
                "createdAt" to ((it["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    fun clearOpLogs() {
        stmt("DELETE FROM op_logs")
    }

    fun clearLoginLogs() {
        stmt("DELETE FROM login_logs")
    }

    // ============ QQ 开放平台机器人 ============

    fun getQqBots(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_bots ORDER BY id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    fun getQqBotById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM qq_bots WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: "")
            )
        }

    fun getQqBotByAppid(appid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_bots WHERE appid=?", appid).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "appid" to (row["appid"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "useSandbox" to ((row["use_sandbox"] as? Number)?.toInt() == 1),
                "name" to (row["name"] as? String ?: ""),
                "botOpenid" to (row["bot_openid"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: "")
            )
        }

    /** 新增或更新（appid 为主键）。返回 bot id。 */
    fun upsertQqBot(appid: String, token: String, appSecret: String, useSandbox: Boolean, name: String, enabled: Boolean,
                    aiModel: String, systemPrompt: String, welcome: String): Long {
        val existing = queryOne("SELECT id FROM qq_bots WHERE appid=?", appid)
        if (existing != null) {
            stmt(
                "UPDATE qq_bots SET token=?, app_secret=?, use_sandbox=?, name=?, enabled=?, ai_model=?, system_prompt=?, welcome=? WHERE appid=?",
                token, appSecret, if (useSandbox) 1 else 0, name, if (enabled) 1 else 0, aiModel, systemPrompt, welcome, appid
            )
            return existing
        }
        stmt(
            "INSERT INTO qq_bots (appid,token,app_secret,use_sandbox,name,enabled,ai_model,system_prompt,welcome,created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
            appid, token, appSecret, if (useSandbox) 1 else 0, name, if (enabled) 1 else 0, aiModel, systemPrompt, welcome, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM qq_bots WHERE appid=?", appid) ?: 0
    }

    fun updateQqBotOpenid(id: Long, botOpenid: String) {
        if (id <= 0 || botOpenid.isBlank()) return
        try { stmt("UPDATE qq_bots SET bot_openid=? WHERE id=?", botOpenid, id) }
        catch (e: Exception) { System.err.println("[DB] updateQqBotOpenid 失败: ${e.message}") }
    }

    fun deleteQqBot(id: Long) {
        stmt("DELETE FROM qq_bots WHERE id=?", id)
    }

    // ============ 技能库 ============
    fun getSkills(ownerId: Long = 0): List<Map<String, Any?>> =
        query("SELECT * FROM skills WHERE owner_id=? OR owner_id=0 ORDER BY id", ownerId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "skill"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveSkill(id: Long?, name: String, trigger: String, matchType: String, action: String, content: String, enabled: Boolean, ownerId: Long): Long {
        if (id != null) {
            // v48：只传 enabled 时（启停切换）保留原 name/trigger/action/content
            val cur = queryOne("SELECT COUNT(*) FROM skills WHERE id=?", id) ?: 0
            if (cur > 0) {
                val curRow = query("SELECT * FROM skills WHERE id=?", id).firstOrNull()
                val finalName = name.ifBlank { (curRow?.get("name") as? String) ?: "" }
                val finalTrigger = trigger.ifBlank { (curRow?.get("trigger") as? String) ?: "" }
                val finalMatch = if (matchType.isBlank()) (curRow?.get("match_type") as? String ?: "exact") else matchType
                val finalAction = action.ifBlank { (curRow?.get("action") as? String) ?: "skill" }
                val finalContent = if (content.isBlank()) (curRow?.get("content") as? String) ?: "" else content
                stmt("UPDATE skills SET name=?, trigger=?, match_type=?, action=?, content=?, enabled=? WHERE id=?",
                    finalName, finalTrigger, finalMatch, finalAction, finalContent, if (enabled) 1 else 0, id)
                return id
            }
        }
        stmt("INSERT INTO skills (name,trigger,match_type,action,content,enabled,owner_id,created_at) VALUES (?,?,?,?,?,?,?,?)",
            name, trigger, matchType, action, content, if (enabled) 1 else 0, ownerId, System.currentTimeMillis())
        return queryOne("SELECT id FROM skills ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteSkill(id: Long) { stmt("DELETE FROM skills WHERE id=?", id) }

    // ============ MCP 服务器 ============
    fun getMcpConfigs(): List<Map<String, Any?>> =
        query("SELECT * FROM mcp_configs ORDER BY id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "serverType" to (row["server_type"] as? String ?: "http"),
                "url" to (row["url"] as? String ?: ""),
                "authToken" to (row["auth_token"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveMcpConfig(id: Long?, name: String, serverType: String, url: String, authToken: String, enabled: Boolean): Long {
        if (id != null) {
            stmt("UPDATE mcp_configs SET name=?, server_type=?, url=?, auth_token=?, enabled=? WHERE id=?",
                name, serverType, url, authToken, if (enabled) 1 else 0, id)
            return id
        }
        stmt("INSERT INTO mcp_configs (name,server_type,url,auth_token,enabled,created_at) VALUES (?,?,?,?,?,?)",
            name, serverType, url, authToken, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM mcp_configs ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteMcpConfig(id: Long) { stmt("DELETE FROM mcp_configs WHERE id=?", id) }

    // ============ 工作流（可做任何事） ============
    fun getWorkflows(ownerId: Long = 0): List<Map<String, Any?>> =
        query("SELECT * FROM workflows WHERE owner_id=? OR owner_id=0 ORDER BY id", ownerId).map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "triggerType" to (row["trigger_type"] as? String ?: "manual"),
                "triggerText" to (row["trigger_text"] as? String ?: ""),
                "steps" to (row["steps"] as? String ?: "[]"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "ownerId" to ((row["owner_id"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0),
                "updatedAt" to ((row["updated_at"] as? Number)?.toLong() ?: 0)
            )
        }
    fun saveWorkflow(id: Long?, name: String, description: String, triggerType: String, triggerText: String, steps: String, enabled: Boolean, ownerId: Long): Long {
        val now = System.currentTimeMillis()
        if (id != null) {
            stmt("UPDATE workflows SET name=?, description=?, trigger_type=?, trigger_text=?, steps=?, enabled=?, updated_at=? WHERE id=?",
                name, description, triggerType, triggerText, steps, if (enabled) 1 else 0, now, id)
            return id
        }
        stmt("INSERT INTO workflows (name,description,trigger_type,trigger_text,steps,enabled,owner_id,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?)",
            name, description, triggerType, triggerText, steps, if (enabled) 1 else 0, ownerId, now, now)
        return queryOne("SELECT id FROM workflows ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteWorkflow(id: Long) { stmt("DELETE FROM workflows WHERE id=?", id) }

    // ============ 群级自动化（单群独立：提醒/定时任务） ============
    fun getGroupAutomation(groupOpenid: String? = null): List<Map<String, Any?>> {
        val rows = if (groupOpenid.isNullOrBlank())
            query("SELECT * FROM qq_group_automation ORDER BY id")
        else
            query("SELECT * FROM qq_group_automation WHERE group_openid=? ORDER BY id", groupOpenid)
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "name" to (row["name"] as? String ?: ""),
                "type" to (row["type"] as? String ?: "reminder"),
                "content" to (row["content"] as? String ?: ""),
                "cron" to (row["cron"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }
    fun saveGroupAutomation(id: Long?, groupOpenid: String, name: String, type: String, content: String, cron: String, enabled: Boolean): Long {
        if (id != null) {
            stmt("UPDATE qq_group_automation SET group_openid=?, name=?, type=?, content=?, cron=?, enabled=? WHERE id=?",
                groupOpenid, name, type, content, cron, if (enabled) 1 else 0, id)
            return id
        }
        stmt("INSERT INTO qq_group_automation (group_openid,name,type,content,cron,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
            groupOpenid, name, type, content, cron, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM qq_group_automation ORDER BY id DESC LIMIT 1") ?: 0
    }
    fun deleteGroupAutomation(id: Long) { stmt("DELETE FROM qq_group_automation WHERE id=?", id) }

    fun setQqBotEnabled(id: Long, enabled: Boolean) {
        stmt("UPDATE qq_bots SET enabled=? WHERE id=?", if (enabled) 1 else 0, id)
    }

    fun getQqGroups(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_groups ORDER BY id DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "welcomeEnabled" to ((row["welcome_enabled"] as? Number)?.toInt() == 1),
                "greeting" to (row["greeting"] as? String ?: ""),
                // ★ v1.166 补全群配置字段：群名称/群专属提示词/群管开关 让前端能显示和编辑
                "groupName" to (row["group_name"] as? String ?: ""),
                "groupPrompt" to (row["group_prompt"] as? String ?: ""),
                "adminMute" to ((row["admin_mute"] as? Number)?.toInt() == 1),
                "adminKick" to ((row["admin_kick"] as? Number)?.toInt() == 1),
                "adminManage" to ((row["admin_manage"] as? Number)?.toInt() == 1),
                "cardMode" to ((row["card_mode"] as? Number)?.toInt() == 1)
            )
        }

    fun getQqGroupConfig(groupOpenid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_groups WHERE group_openid=?", groupOpenid).firstOrNull()?.let { row ->
            mapOf(
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "welcomeEnabled" to ((row["welcome_enabled"] as? Number)?.toInt() == 1),
                "greeting" to (row["greeting"] as? String ?: ""),
                "groupName" to (row["group_name"] as? String ?: ""),
                "groupPrompt" to (row["group_prompt"] as? String ?: ""),
                "adminMute" to ((row["admin_mute"] as? Number)?.toInt() == 1),
                "adminKick" to ((row["admin_kick"] as? Number)?.toInt() == 1),
                "adminManage" to ((row["admin_manage"] as? Number)?.toInt() == 1),
                "cardMode" to ((row["card_mode"] as? Number)?.toInt() == 1)
            )
        }

    /** ★ v1.166 最近活跃的 QQ 群（窗口期内有过用户消息且 AI 开启，用于智能体主动活跃） */
    fun getActiveQqGroups(windowMs: Long, limit: Int = 5): List<Map<String, Any?>> =
        runCatching {
            val cutoff = System.currentTimeMillis() - windowMs
            query(
                "SELECT g.group_openid, g.group_name, g.ai_enabled FROM qq_groups g " +
                    "WHERE g.ai_enabled=1 AND EXISTS (SELECT 1 FROM qq_logs l WHERE l.group_openid=g.group_openid AND l.created_at>?) " +
                    "ORDER BY (SELECT MAX(l.created_at) FROM qq_logs l WHERE l.group_openid=g.group_openid) DESC LIMIT $limit",
                cutoff
            ).map { row ->
                mapOf(
                    "groupOpenid" to (row["group_openid"] as? String ?: ""),
                    "groupName" to (row["group_name"] as? String ?: ""),
                    "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1)
                )
            }
        }.getOrElse { emptyList() }

    /** ★ v1.166 最近活跃的微信用户（窗口期内有过消息，用于智能体主动活跃） */
    fun getActiveWxUsers(windowMs: Long, limit: Int = 5): List<Map<String, Any?>> =
        runCatching {
            val cutoff = System.currentTimeMillis() - windowMs
            query(
                "SELECT DISTINCT wx_openid FROM weixin_logs WHERE created_at>? ORDER BY MAX(created_at) DESC LIMIT $limit",
                cutoff
            ).map { row ->
                mapOf("openid" to (row["wx_openid"] as? String ?: ""))
            }
        }.getOrElse { emptyList() }

    /** 记录/更新一个已知群（收到消息时自动落库）。 */
    fun touchQqGroup(groupOpenid: String, botAppid: String) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_groups WHERE group_openid=?", groupOpenid) ?: 0
        if (exists == 0L) {
            stmt(
                "INSERT INTO qq_groups (group_openid,bot_appid,created_at) VALUES (?,?,?)",
                groupOpenid, botAppid, System.currentTimeMillis()
            )
        } else if (botAppid.isNotBlank()) {
            stmt("UPDATE qq_groups SET bot_appid=? WHERE group_openid=?", botAppid, groupOpenid)
        }
    }

    fun updateQqGroup(groupOpenid: String, aiEnabled: Boolean?, welcomeEnabled: Boolean?, greeting: String?, adminMute: Boolean?, adminKick: Boolean?, adminManage: Boolean?, groupName: String?, groupPrompt: String? = null, cardMode: Boolean? = null) {
        touchQqGroup(groupOpenid, "")
        aiEnabled?.let { stmt("UPDATE qq_groups SET ai_enabled=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        welcomeEnabled?.let { stmt("UPDATE qq_groups SET welcome_enabled=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        greeting?.let { stmt("UPDATE qq_groups SET greeting=? WHERE group_openid=?", it, groupOpenid) }
        adminMute?.let { stmt("UPDATE qq_groups SET admin_mute=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        adminKick?.let { stmt("UPDATE qq_groups SET admin_kick=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        adminManage?.let { stmt("UPDATE qq_groups SET admin_manage=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
        groupName?.let { stmt("UPDATE qq_groups SET group_name=? WHERE group_openid=?", it, groupOpenid) }
        groupPrompt?.let { stmt("UPDATE qq_groups SET group_prompt=? WHERE group_openid=?", it, groupOpenid) }
        cardMode?.let { stmt("UPDATE qq_groups SET card_mode=? WHERE group_openid=?", if (it) 1 else 0, groupOpenid) }
}

    /** 删除群配置（同时清空该群下用户记录） */
    fun deleteQqGroup(groupOpenid: String) {
        stmt("DELETE FROM qq_user_bindings WHERE group_openid=?", groupOpenid)
        stmt("DELETE FROM qq_group_automation WHERE group_openid=?", groupOpenid)
        stmt("DELETE FROM qq_groups WHERE group_openid=?", groupOpenid)
    }

    // ============ QQ 用户绑定（回退群隔离：同一 openid 全局唯一） ============

    /** 删除单个用户记录 */
    fun deleteQqUser(openid: String) {
        stmt("DELETE FROM qq_user_bindings WHERE qq_openid=?", openid)
    }

    /** 收到消息时登记/累计（回退群隔离：同一 openid 全局唯一，群/私聊共享；qq_nick 存最近昵称） */
    fun touchQqUser(openid: String, groupOpenid: String = "", qqNick: String = "") {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        val now = System.currentTimeMillis()
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,group_openid,qq_nick,total_messages,last_active_at,created_at) VALUES (?,?,?,?,?,?)",
                openid, groupOpenid, qqNick, 1, now, now)
        } else {
            stmt("UPDATE qq_user_bindings SET total_messages=total_messages+1, last_active_at=?, qq_nick=?, group_openid=? WHERE qq_openid=?",
                now, qqNick, groupOpenid, openid)
        }
    }

    /** 按群+openid查询用户（兼容：有群记录用群，否则回退全局） */
    fun getQqUserByGroup(openid: String, groupOpenid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_user_bindings WHERE qq_openid=?", openid).firstOrNull()?.let { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "qqNick" to (row["qq_nick"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: "")
            )
        }

    /** 按群更新用户（备注修改：用户改自己的，管理员帮改） */
    fun updateQqUserByGroup(openid: String, groupOpenid: String = "", displayName: String? = null, persona: String? = null, aiEnabled: Boolean? = null) {
        touchQqUser(openid, groupOpenid)
        displayName?.let { stmt("UPDATE qq_user_bindings SET display_name=? WHERE qq_openid=? AND group_openid=?", it, openid, groupOpenid) }
        persona?.let { stmt("UPDATE qq_user_bindings SET persona=? WHERE qq_openid=? AND group_openid=?", it, openid, groupOpenid) }
        aiEnabled?.let { stmt("UPDATE qq_user_bindings SET ai_enabled=? WHERE qq_openid=? AND group_openid=?", if (it) 1 else 0, openid, groupOpenid) }
    }

    /** 按群更新用户权限 */
    fun setQqUserPermByGroup(openid: String, groupOpenid: String, level: Int, flags: String) {
        touchQqUser(openid, groupOpenid)
        stmt("UPDATE qq_user_bindings SET perm_level=?, perm_flags=? WHERE qq_openid=? AND group_openid=?", level.coerceIn(0, 4), flags, openid, groupOpenid)
    }

    // ============ QQ 插件/指令 ============

    fun getQqCommands(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_commands ORDER BY priority DESC, id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "cooldown" to ((row["cooldown"] as? Number)?.toInt() ?: 5),
                "priority" to ((row["priority"] as? Number)?.toInt() ?: 0)
            )
        }

    /** 运行时取启用的指令（按优先级）。 */
    fun getEnabledQqCommands(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_commands WHERE enabled=1 ORDER BY priority DESC, id").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "exact"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "cooldown" to ((row["cooldown"] as? Number)?.toInt() ?: 5)
            )
        }

    fun upsertQqCommand(id: Long?, name: String, trigger: String, matchType: String,
                        action: String, content: String, enabled: Boolean, cooldown: Int, priority: Int): Long {
        if (id != null && id > 0) {
            stmt(
                "UPDATE qq_commands SET name=?,trigger=?,match_type=?,action=?,content=?,enabled=?,cooldown=?,priority=? WHERE id=?",
                name, trigger, matchType, action, content, if (enabled) 1 else 0, cooldown, priority, id
            )
            return id
        }
        stmt(
            "INSERT INTO qq_commands (name,trigger,match_type,action,content,enabled,cooldown,priority,created_at) VALUES (?,?,?,?,?,?,?,?,?)",
            name, trigger, matchType, action, content, if (enabled) 1 else 0, cooldown, priority, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM qq_commands ORDER BY id DESC LIMIT 1") ?: 0
    }

    fun deleteQqCommand(id: Long) { stmt("DELETE FROM qq_commands WHERE id=?", id) }

    // ============ QQ 插件包（压缩包安装） ============

    fun getQqPlugins(): List<Map<String, Any?>> =
        query("SELECT * FROM qq_plugins ORDER BY id DESC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "version" to (row["version"] as? String ?: "1.0.0"),
                "menu" to (row["menu"] as? String ?: ""),
                "author" to (row["author"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1)
            )
        }

    fun getQqPluginByName(name: String): Map<String, Any?>? =
        query("SELECT * FROM qq_plugins WHERE name=?", name).firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "name" to (row["name"] as? String ?: ""),
                "description" to (row["description"] as? String ?: ""),
                "version" to (row["version"] as? String ?: "1.0.0"),
                "menu" to (row["menu"] as? String ?: ""),
                "author" to (row["author"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1)
            )
        }

    fun upsertQqPlugin(name: String, description: String, version: String, menu: String, author: String, enabled: Boolean = true): Long {
        val exists = queryOne("SELECT id FROM qq_plugins WHERE name=?", name) ?: 0
        if (exists > 0) {
            stmt("UPDATE qq_plugins SET description=?, version=?, menu=?, author=?, enabled=? WHERE name=?",
                description, version, menu, author, if (enabled) 1 else 0, name)
            return exists
        }
        stmt("INSERT INTO qq_plugins (name,description,version,menu,author,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
            name, description, version, menu, author, if (enabled) 1 else 0, System.currentTimeMillis())
        return queryOne("SELECT id FROM qq_plugins WHERE name=?") ?: 0
    }

    fun deleteQqPlugin(name: String) { stmt("DELETE FROM qq_plugins WHERE name=?", name) }

    /** 插件启用/停用切换 */
    fun setQqPluginEnabled(name: String, enabled: Boolean) {
        stmt("UPDATE qq_plugins SET enabled=? WHERE name=?", if (enabled) 1 else 0, name)
    }

    /** 更新插件配置（标题/描述/版本/菜单/作者） */
    fun updateQqPluginConfig(name: String, description: String?, version: String?, menu: String?, author: String?) {
        val cur = getQqPluginByName(name) ?: return
        stmt("UPDATE qq_plugins SET description=?, version=?, menu=?, author=? WHERE name=?",
            description ?: (cur["description"] as? String ?: ""),
            version ?: (cur["version"] as? String ?: "1.0.0"),
            menu ?: (cur["menu"] as? String ?: ""),
            author ?: (cur["author"] as? String ?: ""),
            name)
    }

    // ============ QQ 用户绑定（独立隔离） ============

    fun getQqUser(openid: String): Map<String, Any?>? =
        query("SELECT * FROM qq_user_bindings WHERE qq_openid=?", openid).firstOrNull()?.let { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0)
            )
        }

    // ============ QQ 绑定网关账号（v50：私发账号密码远程登录绑定） ============

    /** ★ v1.166 绑定 QQ openid 到网关账号 users.id（同时把历史 openid 记忆迁移进账号，避免「记忆没同步」） */
    fun setQqUserBound(openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,bound_user_id,created_at) VALUES (?,?,?)",
                openid, userId, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_user_bindings SET bound_user_id=? WHERE qq_openid=?", userId, openid)
        }
        // ★ v1.166 记忆迁移：把该 openid 历史记忆（qq:{openid}）迁进账号记忆，读账号记忆时不再丢历史
        runCatching {
            val oldMems = query("SELECT content, type, emotion, importance, timestamp FROM brain_memory WHERE tags=?", "qq:$openid")
            if (oldMems.isNotEmpty()) {
                for (m in oldMems) {
                    val c = (m["content"] as? String)?.trim().orEmpty()
                    if (c.isNotBlank()) {
                        stmt("INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,'qq_migrated','', '')",
                            userId, "QQ对话", c.take(500), (m["type"] as? String) ?: "short", (m["emotion"] as? String) ?: "neutral",
                            (m["importance"] as? Number)?.toInt() ?: 5, (m["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis())
                    }
                }
                stmt("DELETE FROM brain_memory WHERE tags=?", "qq:$openid")
            }
        }
    }

    /** 获取 QQ openid 绑定的网关账号 User（未绑定返回 null） */
    fun getQqBoundUser(openid: String): com.qitong.gateway.model.User? {
        val boundId = queryOne("SELECT bound_user_id FROM qq_user_bindings WHERE qq_openid=?", openid)?.toLong() ?: 0
        return if (boundId > 0) getUserById(boundId) else null
    }

    /** 解绑 QQ openid 的网关账号 */
    fun clearQqUserBound(openid: String) {
        stmt("UPDATE qq_user_bindings SET bound_user_id=0 WHERE qq_openid=?", openid)
    }

    /** 设置 QQ 用户权限（level: 0=禁止 1=查询 2=操作 3=管理 4=全部；flags: 细分权限逗号分隔） */
    fun setQqUserPerm(openid: String, level: Int, flags: String) {
        val exists = queryOne("SELECT COUNT(*) FROM qq_user_bindings WHERE qq_openid=?", openid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_user_bindings (qq_openid,perm_level,perm_flags,created_at) VALUES (?,?,?,?)",
                openid, level.coerceIn(0, 4), flags, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_user_bindings SET perm_level=?, perm_flags=? WHERE qq_openid=?", level.coerceIn(0, 4), flags, openid)
        }
    }
    fun getQqUserPerm(openid: String): Int {
        return (queryOne("SELECT perm_level FROM qq_user_bindings WHERE qq_openid=?", openid) as? Number)?.toInt() ?: 1
    }

    // ============ 微信 ilink 机器人（v69，对齐 QQ 结构） ============

    fun getWeixinBots(): List<WeixinBot> =
        query("SELECT * FROM weixin_bots ORDER BY id").map { row ->
            WeixinBot(
                id = (row["id"] as Number).toLong(),
                name = row["name"] as? String ?: "",
                botToken = row["bot_token"] as? String ?: "",
                ilinkBotId = row["ilink_bot_id"] as? String ?: "",
                enabled = (row["enabled"] as? Number)?.toInt() != 0,
                aiModel = row["ai_model"] as? String ?: "qtai-sj",
                systemPrompt = row["system_prompt"] as? String ?: "",
                createdAt = (row["created_at"] as? Number)?.toLong() ?: 0L
            )
        }

    fun getWeixinBotById(id: Long): WeixinBot? =
        query("SELECT * FROM weixin_bots WHERE id=?", id).firstOrNull()?.let { row ->
            WeixinBot(
                id = (row["id"] as Number).toLong(),
                name = row["name"] as? String ?: "",
                botToken = row["bot_token"] as? String ?: "",
                ilinkBotId = row["ilink_bot_id"] as? String ?: "",
                enabled = (row["enabled"] as? Number)?.toInt() != 0,
                aiModel = row["ai_model"] as? String ?: "qtai-sj",
                systemPrompt = row["system_prompt"] as? String ?: "",
                createdAt = (row["created_at"] as? Number)?.toLong() ?: 0L
            )
        }

    fun saveWeixinBot(b: WeixinBot) {
        if (b.id > 0) {
            stmt("UPDATE weixin_bots SET name=?, bot_token=?, ilink_bot_id=?, enabled=?, ai_model=?, system_prompt=? WHERE id=?",
                b.name, b.botToken, b.ilinkBotId, if (b.enabled) 1 else 0, b.aiModel, b.systemPrompt, b.id)
        } else {
            stmt("INSERT INTO weixin_bots (name,bot_token,ilink_bot_id,enabled,ai_model,system_prompt,created_at) VALUES (?,?,?,?,?,?,?)",
                b.name, b.botToken, b.ilinkBotId, if (b.enabled) 1 else 0, b.aiModel, b.systemPrompt, System.currentTimeMillis())
        }
    }

    fun deleteWeixinBot(id: Long) { stmt("DELETE FROM weixin_bots WHERE id=?", id) }

    // ============ ★ v1.193 微信公众号（webhook 回调模式） ============

    /** 全部公众号 */
    fun getMpBots(): List<Map<String, Any?>> =
        query("SELECT * FROM mp_bots ORDER BY id").map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun getMpBotById(id: Long): Map<String, Any?>? =
        query("SELECT * FROM mp_bots WHERE id=?", id).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun getMpBotByAppid(appid: String): Map<String, Any?>? =
        query("SELECT * FROM mp_bots WHERE appid=?", appid).firstOrNull()?.let { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "name" to (row["name"] as? String ?: ""),
                "appid" to (row["appid"] as? String ?: ""),
                "appSecret" to (row["app_secret"] as? String ?: ""),
                "token" to (row["token"] as? String ?: ""),
                "encodingAesKey" to (row["encoding_aes_key"] as? String ?: ""),
                "encryptMode" to (row["encrypt_mode"] as? String ?: "plain"),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "aiModel" to (row["ai_model"] as? String ?: "qtai-sj"),
                "systemPrompt" to (row["system_prompt"] as? String ?: ""),
                "welcome" to (row["welcome"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() != 0),
                "keywordEnabled" to ((row["keyword_enabled"] as? Number)?.toInt() != 0),
                "defaultReply" to (row["default_reply"] as? String ?: ""),
                "bindAccountId" to ((row["bind_account_id"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 保存公众号（id>0 更新；else 新建） */
    fun saveMpBot(m: Map<String, Any?>): Long {
        val id = (m["id"] as? Number)?.toLong() ?: 0L
        if (id > 0) {
            stmt(
                "UPDATE mp_bots SET name=?, appid=?, app_secret=?, token=?, encoding_aes_key=?, encrypt_mode=?, enabled=?, ai_model=?, system_prompt=?, welcome=?, ai_enabled=?, keyword_enabled=?, default_reply=?, bind_account_id=? WHERE id=?",
                m["name"] ?: "", m["appid"] ?: "", m["appSecret"] ?: "", m["token"] ?: "", m["encodingAesKey"] ?: "",
                m["encryptMode"] ?: "plain", if ((m["enabled"] as? Boolean) ?: true) 1 else 0,
                m["aiModel"] ?: "qtai-sj", m["systemPrompt"] ?: "", m["welcome"] ?: "",
                if ((m["aiEnabled"] as? Boolean) ?: true) 1 else 0, if ((m["keywordEnabled"] as? Boolean) ?: true) 1 else 0,
                m["defaultReply"] ?: "", (m["bindAccountId"] as? Number)?.toLong() ?: 0L, id
            )
            return id
        } else {
            stmt(
                "INSERT INTO mp_bots (name,appid,app_secret,token,encoding_aes_key,encrypt_mode,enabled,ai_model,system_prompt,welcome,ai_enabled,keyword_enabled,default_reply,bind_account_id,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                m["name"] ?: "", m["appid"] ?: "", m["appSecret"] ?: "", m["token"] ?: "", m["encodingAesKey"] ?: "",
                m["encryptMode"] ?: "plain", if ((m["enabled"] as? Boolean) ?: true) 1 else 0,
                m["aiModel"] ?: "qtai-sj", m["systemPrompt"] ?: "", m["welcome"] ?: "",
                if ((m["aiEnabled"] as? Boolean) ?: true) 1 else 0, if ((m["keywordEnabled"] as? Boolean) ?: true) 1 else 0,
                m["defaultReply"] ?: "", (m["bindAccountId"] as? Number)?.toLong() ?: 0L, System.currentTimeMillis()
            )
            return lastInsertId()
        }
    }

    fun deleteMpBot(id: Long) {
        stmt("DELETE FROM mp_bots WHERE id=?", id)
        stmt("DELETE FROM mp_keywords WHERE bot_id=?", id)
        stmt("DELETE FROM mp_fans WHERE bot_id=?", id)
    }

    /** 公众号关键词规则 */
    fun getMpKeywords(botId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM mp_keywords WHERE bot_id=? ORDER BY id", botId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to botId,
                "trigger" to (row["trigger"] as? String ?: ""),
                "matchType" to (row["match_type"] as? String ?: "contains"),
                "action" to (row["action"] as? String ?: "reply"),
                "content" to (row["content"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() != 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun saveMpKeyword(k: Map<String, Any?>): Long {
        val id = (k["id"] as? Number)?.toLong() ?: 0L
        if (id > 0) {
            stmt("UPDATE mp_keywords SET trigger=?, match_type=?, action=?, content=?, enabled=? WHERE id=?",
                k["trigger"] ?: "", k["matchType"] ?: "contains", k["action"] ?: "reply", k["content"] ?: "",
                if ((k["enabled"] as? Boolean) ?: true) 1 else 0, id)
            return id
        } else {
            stmt("INSERT INTO mp_keywords (bot_id,trigger,match_type,action,content,enabled,created_at) VALUES (?,?,?,?,?,?,?)",
                (k["botId"] as? Number)?.toLong() ?: 0L, k["trigger"] ?: "", k["matchType"] ?: "contains", k["action"] ?: "reply", k["content"] ?: "",
                if ((k["enabled"] as? Boolean) ?: true) 1 else 0, System.currentTimeMillis())
            return lastInsertId()
        }
    }

    fun deleteMpKeyword(id: Long) { stmt("DELETE FROM mp_keywords WHERE id=?", id) }
    fun deleteMpKeywordsByBot(botId: Long) { stmt("DELETE FROM mp_keywords WHERE bot_id=?", botId) }

    /** 公众号粉丝（openid 绑定网关账号） */
    fun getMpFans(botId: Long): List<Map<String, Any?>> =
        query("SELECT * FROM mp_fans WHERE bot_id=? ORDER BY id DESC", botId).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to botId,
                "openid" to (row["openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0L),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    fun setMpFanBound(botId: Long, openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM mp_fans WHERE bot_id=? AND openid=?", botId, openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO mp_fans (bot_id,openid,bound_user_id,created_at) VALUES (?,?,?,?)", botId, openid, userId, System.currentTimeMillis())
        else stmt("UPDATE mp_fans SET bound_user_id=? WHERE bot_id=? AND openid=?", userId, botId, openid)
    }

    fun getMpFanBound(botId: Long, openid: String): Long =
        (queryOne("SELECT bound_user_id FROM mp_fans WHERE bot_id=? AND openid=?", botId, openid) as? Number)?.toLong() ?: 0L

    /** 公众号运行日志 */
    fun addMpLog(botId: Long, openid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO mp_logs (bot_id,openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?)",
            botId, openid, type, content, latencyMs, System.currentTimeMillis())
        // 只保留最近 1000 条
        runCatching { stmt("DELETE FROM mp_logs WHERE id NOT IN (SELECT id FROM mp_logs ORDER BY id DESC LIMIT 1000)") }
    }

    fun getMpLogs(botId: Long = 0, limit: Int = 50): List<Map<String, Any?>> = run {
        val sql = if (botId > 0) "SELECT * FROM mp_logs WHERE bot_id=? ORDER BY id DESC LIMIT $limit" else "SELECT * FROM mp_logs ORDER BY id DESC LIMIT $limit"
        val rows = if (botId > 0) query(sql, botId) else query(sql)
        rows.map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "openid" to (row["openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    // ============ ★ v1.218 平台设置（QQ/微信/公众号 三渠道全局设置：AI开关/消息记录/主动问候/欢迎语） ============

    /** 读取某渠道平台设置（无则给默认值；gateway_config 存 JSON 字符串） */
    fun getPlatformSettings(channel: String): Map<String, Any?> {
        val raw = getConfig("bot_settings_$channel", "")
        if (raw.isNotBlank()) {
            return try {
                val o = org.json.JSONObject(raw)
                mapOf(
                    "channel" to channel,
                    "aiEnabled" to (o.optBoolean("aiEnabled", true)),
                    "msgRecord" to (o.optBoolean("msgRecord", true)),
                    "proactiveEnabled" to (o.optBoolean("proactiveEnabled", true)),
                    "groupJoin" to (o.optBoolean("groupJoin", false)),
                    "groupJoinProb" to (o.optInt("groupJoinProb", 8)),
                    // ★ v1.218 唤醒/回话设置（对齐一流智能体平台唤醒体系）
                    "atReply" to (o.optBoolean("atReply", true)),           // @机器人必回（群聊）
                    "wakePrefix" to (o.optString("wakePrefix", "")),        // 唤醒前缀，如「小桐」开头即触发（无需@）
                    "ignoreAtAll" to (o.optBoolean("ignoreAtAll", false)),  // 忽略@全体（防止全体消息误触发）
                    "ignoreSelf" to (o.optBoolean("ignoreSelf", false)),    // 忽略自己发送的消息
                    "c2cAuto" to (o.optBoolean("c2cAuto", true)),           // 私聊消息自动回复开关
                    "noPermReply" to (o.optBoolean("noPermReply", false)),  // 无权限时是否回复提示（对齐 no_permission_reply）
                    "quoteReply" to (o.optBoolean("quoteReply", true)),  // ★引用回复开关：被引用/回复时是否触发
                    // ★ v1.218 黑白名单 + 冷却参数化
                    "blacklist" to (o.optString("blacklist", "")),        // 黑名单（逗号分隔：关键词或openid，命中不回复）
                    "whitelist" to (o.optString("whitelist", "")),        // 白名单（逗号分隔：仅这些openid/关键词可触发，空=不限制）
                    "joinCooldownSec" to (o.optInt("joinCooldownSec", 20)), // 群聊插话冷却秒数
                    "replyFreqLimit" to (o.optInt("replyFreqLimit", 0)),  // 回复频率限制（每分钟最多N条，0=不限）
                    // ★ v1.218 群聊回复 @ 提问者本人（像真人点名回答，对齐一流智能体平台群聊体验）
                    "atAsker" to (o.optBoolean("atAsker", false)),          // ★ v1.223 群聊回复不再自动@提问者（默认关，可后台开启）
                    "welcome" to (o.optString("welcome", "")),
                    "aiModel" to (o.optString("aiModel", "")),
                    "systemPrompt" to (o.optString("systemPrompt", ""))
                )
            } catch (e: Exception) { defaultPlatformSettings(channel) }
        }
        return defaultPlatformSettings(channel)
    }

    private fun defaultPlatformSettings(channel: String): Map<String, Any?> = mapOf(
        "channel" to channel,
        "aiEnabled" to true,
        "msgRecord" to true,
        "proactiveEnabled" to true,
        "groupJoin" to false,
        "groupJoinProb" to 8,
        // ★ v1.218 唤醒/回话默认值（@必回默认开；其余默认安全值）
        "atReply" to true,
        "wakePrefix" to "",
        "ignoreAtAll" to false,
        "ignoreSelf" to false,
        "c2cAuto" to true,
        "noPermReply" to false,
        "quoteReply" to true,
        "blacklist" to "",
        "whitelist" to "",
        "joinCooldownSec" to 20,
        "replyFreqLimit" to 0,
        // ★ v1.223 群聊回复不再自动@提问者（默认关，可后台开启）
        "atAsker" to false,
        "welcome" to "",
        "aiModel" to "",
        "systemPrompt" to ""
    )

    /** 保存某渠道平台设置（只更新传入的非空键） */
    fun setPlatformSettings(channel: String, updates: Map<String, Any?>) {
        val cur = getPlatformSettings(channel)
        val next = org.json.JSONObject()
        next.put("aiEnabled", updates["aiEnabled"] as? Boolean ?: (cur["aiEnabled"] as? Boolean ?: true))
        next.put("msgRecord", updates["msgRecord"] as? Boolean ?: (cur["msgRecord"] as? Boolean ?: true))
        next.put("proactiveEnabled", updates["proactiveEnabled"] as? Boolean ?: (cur["proactiveEnabled"] as? Boolean ?: true))
        next.put("groupJoin", updates["groupJoin"] as? Boolean ?: (cur["groupJoin"] as? Boolean ?: false))
        next.put("groupJoinProb", updates["groupJoinProb"] as? Int ?: (cur["groupJoinProb"] as? Int ?: 8))
        // ★ v1.218 唤醒/回话字段
        next.put("atReply", updates["atReply"] as? Boolean ?: (cur["atReply"] as? Boolean ?: true))
        next.put("wakePrefix", (updates["wakePrefix"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["wakePrefix"] as? String ?: ""))
        next.put("ignoreAtAll", updates["ignoreAtAll"] as? Boolean ?: (cur["ignoreAtAll"] as? Boolean ?: false))
        next.put("ignoreSelf", updates["ignoreSelf"] as? Boolean ?: (cur["ignoreSelf"] as? Boolean ?: false))
        next.put("c2cAuto", updates["c2cAuto"] as? Boolean ?: (cur["c2cAuto"] as? Boolean ?: true))
        next.put("noPermReply", updates["noPermReply"] as? Boolean ?: (cur["noPermReply"] as? Boolean ?: false))
        next.put("quoteReply", updates["quoteReply"] as? Boolean ?: (cur["quoteReply"] as? Boolean ?: true))
        next.put("blacklist", (updates["blacklist"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["blacklist"] as? String ?: ""))
        next.put("whitelist", (updates["whitelist"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["whitelist"] as? String ?: ""))
        next.put("joinCooldownSec", updates["joinCooldownSec"] as? Int ?: (cur["joinCooldownSec"] as? Int ?: 20))
        next.put("replyFreqLimit", updates["replyFreqLimit"] as? Int ?: (cur["replyFreqLimit"] as? Int ?: 0))
        next.put("atAsker", updates["atAsker"] as? Boolean ?: (cur["atAsker"] as? Boolean ?: true))
        next.put("welcome", (updates["welcome"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["welcome"] as? String ?: ""))
        next.put("aiModel", (updates["aiModel"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["aiModel"] as? String ?: ""))
        next.put("systemPrompt", (updates["systemPrompt"] as? String)?.takeIf { it.isNotBlank() } ?: (cur["systemPrompt"] as? String ?: ""))
        setConfig("bot_settings_$channel", next.toString())
    }

    // ============ ★ v1.218 统一消息记录中心（三渠道收发全量留存，后台可查可清） ============

    /** 保存一条平台消息记录（在/出站均可）；超 8000 条自动清最旧 */
    fun addPlatformMessage(channel: String, botId: Long, openid: String, groupOpenid: String, direction: String, content: String, model: String = "") {
        runCatching {
            if (content.isBlank()) return
            // 消息记录开关：关闭则不存（默认开）
            if (getConfig("bot_settings_$channel", "") == "{}") { /* 显式空对象=保持默认开 */ }
            val settings = getPlatformSettings(channel)
            if ((settings["msgRecord"] as? Boolean) ?: true) {
                stmt("INSERT INTO platform_messages (channel,bot_id,openid,group_openid,direction,content,model,created_at) VALUES (?,?,?,?,?,?,?,?)",
                    channel, botId, openid, groupOpenid, direction, content.take(2000), model.take(100), System.currentTimeMillis())
                runCatching { stmt("DELETE FROM platform_messages WHERE id NOT IN (SELECT id FROM platform_messages ORDER BY id DESC LIMIT 8000)") }
            }
        }
    }

    /** 查询消息记录（channel 空=全部；direction 空=全部；limit 默认 100） */
    fun getPlatformMessages(channel: String = "", direction: String = "", limit: Int = 100): List<Map<String, Any?>> {
        val sb = StringBuilder("SELECT * FROM platform_messages WHERE 1=1")
        val params = mutableListOf<Any>()
        if (channel.isNotBlank()) { sb.append(" AND channel=?"); params.add(channel) }
        if (direction.isNotBlank()) { sb.append(" AND direction=?"); params.add(direction) }
        sb.append(" ORDER BY id DESC LIMIT ?")
        params.add(limit.coerceIn(1, 500))
        return query(sb.toString(), *params.toTypedArray()).map { row ->
            mapOf(
                "id" to (row["id"] as Number).toLong(),
                "channel" to (row["channel"] as? String ?: ""),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "openid" to (row["openid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "direction" to (row["direction"] as? String ?: "in"),
                "content" to (row["content"] as? String ?: ""),
                "model" to (row["model"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 按渠道清空消息记录（channel 空=全部清空），返回清空条数 */
    fun clearPlatformMessages(channel: String = ""): Int {
        val count = if (channel.isBlank())
            (queryOne("SELECT COUNT(*) FROM platform_messages") as? Number)?.toInt() ?: 0
        else
            (queryOne("SELECT COUNT(*) FROM platform_messages WHERE channel=?", channel) as? Number)?.toInt() ?: 0
        if (channel.isBlank()) stmt("DELETE FROM platform_messages")
        else stmt("DELETE FROM platform_messages WHERE channel=?", channel)
        return count
    }
    fun setWeixinUserBound(openid: String, userId: Long) {
        val exists = queryOne("SELECT COUNT(*) FROM weixin_user_bindings WHERE wx_openid=?", openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO weixin_user_bindings (wx_openid,bound_user_id,created_at) VALUES (?,?,?)", openid, userId, System.currentTimeMillis())
        else stmt("UPDATE weixin_user_bindings SET bound_user_id=? WHERE wx_openid=?", userId, openid)
        // ★ v1.166 记忆迁移：把该 openid 历史微信记忆（wx:{openid} 与 wx:{botId}:{openid}）迁进账号记忆，避免「单独用户记忆没同步」
        runCatching {
            val oldMems = query("SELECT content, type, emotion, importance, timestamp FROM brain_memory WHERE tags=? OR tags LIKE ?", "wx:$openid", "wx:%:$openid")
            if (oldMems.isNotEmpty()) {
                for (m in oldMems) {
                    val c = (m["content"] as? String)?.trim().orEmpty()
                    if (c.isNotBlank()) {
                        stmt("INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,source,tags,model_id) VALUES (?,?,?,?,?,?,?,'wx_migrated','', '')",
                            userId, "微信对话", c.take(500), (m["type"] as? String) ?: "short", (m["emotion"] as? String) ?: "neutral",
                            (m["importance"] as? Number)?.toInt() ?: 5, (m["timestamp"] as? Number)?.toLong() ?: System.currentTimeMillis())
                    }
                }
                stmt("DELETE FROM brain_memory WHERE tags=? OR tags LIKE ?", "wx:$openid", "wx:%:$openid")
            }
        }
    }

    /** 获取微信 openid 绑定的网关账号 User（未绑定返回 null） */
    fun getWeixinBoundUser(openid: String): com.qitong.gateway.model.User? {
        val boundId = (queryOne("SELECT bound_user_id FROM weixin_user_bindings WHERE wx_openid=?", openid) as? Number)?.toLong() ?: 0
        return if (boundId > 0) getUserById(boundId) else null
    }

    fun clearWeixinUserBound(openid: String) {
        stmt("UPDATE weixin_user_bindings SET bound_user_id=0 WHERE wx_openid=?", openid)
    }

    fun setWeixinUserPerm(openid: String, level: Int) {
        val exists = queryOne("SELECT COUNT(*) FROM weixin_user_bindings WHERE wx_openid=?", openid) ?: 0
        if (exists == 0L) stmt("INSERT INTO weixin_user_bindings (wx_openid,perm_level,created_at) VALUES (?,?,?)", openid, level.coerceIn(0, 4), System.currentTimeMillis())
        else stmt("UPDATE weixin_user_bindings SET perm_level=? WHERE wx_openid=?", level.coerceIn(0, 4), openid)
    }

    fun getWeixinUserPerm(openid: String): Int {
        return (queryOne("SELECT perm_level FROM weixin_user_bindings WHERE wx_openid=?", openid) as? Number)?.toInt() ?: 1
    }

    /** 微信运行日志（只保留最近 50 条，对齐 qq_logs） */
    fun addWeixinLog(botId: Long, wxOpenid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO weixin_logs (bot_id,wx_openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?)",
            botId, wxOpenid, type, content.take(500), latencyMs, System.currentTimeMillis())
        runCatching {
            val cnt = (queryOne("SELECT COUNT(*) FROM weixin_logs") as? Number)?.toLong() ?: 0
            if (cnt > 50) stmt("DELETE FROM weixin_logs WHERE id NOT IN (SELECT id FROM weixin_logs ORDER BY id DESC LIMIT 50)")
        }
    }

    fun getWeixinLogs(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM weixin_logs ORDER BY id DESC LIMIT $limit").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "botId" to ((row["bot_id"] as? Number)?.toLong() ?: 0L),
                "wxOpenid" to (row["wx_openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0L),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** ★ v72 微信日志单条删除 */
    fun deleteWeixinLog(id: Long) { stmt("DELETE FROM weixin_logs WHERE id=?", id) }
    /** ★ v72 微信日志清空 */
    fun clearWeixinLogs() { stmt("DELETE FROM weixin_logs") }

    fun getQqUsers(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM qq_user_bindings ORDER BY last_active_at DESC LIMIT $limit").map { row ->
            mapOf(
                "openid" to (row["qq_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "persona" to (row["persona"] as? String ?: ""),
                "aiEnabled" to ((row["ai_enabled"] as? Number)?.toInt() == 1),
                "totalMessages" to ((row["total_messages"] as? Number)?.toLong() ?: 0),
                "lastActiveAt" to ((row["last_active_at"] as? Number)?.toLong() ?: 0),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: "")
            )
        }

    /** ★ v1.166 微信用户列表（对齐 getQqUsers，微信独立隔离：openid/botId 区分） */
    fun getWeixinUsers(limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM weixin_user_bindings ORDER BY created_at DESC LIMIT $limit").map { row ->
            mapOf(
                "openid" to (row["wx_openid"] as? String ?: ""),
                "displayName" to (row["display_name"] as? String ?: ""),
                "boundUserId" to ((row["bound_user_id"] as? Number)?.toLong() ?: 0L),
                "permLevel" to ((row["perm_level"] as? Number)?.toInt() ?: 1),
                "permFlags" to (row["perm_flags"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** ★ v1.166 更新微信用户（备注/权限；对齐 QQ updateQqUser） */
    fun updateWeixinUser(openid: String, displayName: String?, permLevel: Int?, permFlags: String?) {
        displayName?.let { stmt("UPDATE weixin_user_bindings SET display_name=? WHERE wx_openid=?", it, openid) }
        permLevel?.let { stmt("UPDATE weixin_user_bindings SET perm_level=? WHERE wx_openid=?", it.coerceIn(0, 4), openid) }
        permFlags?.let { stmt("UPDATE weixin_user_bindings SET perm_flags=? WHERE wx_openid=?", it, openid) }
    }

    /** ★ v1.166 删除微信用户绑定记录（解绑） */
    fun deleteWeixinUser(openid: String) { stmt("DELETE FROM weixin_user_bindings WHERE wx_openid=?", openid) }

    /** ★ v1.166 删除微信用户记忆（含多 bot 隔离的 wx:{botId}:{openid} 全清） */
    fun clearWxUserAllMemories(openid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=? OR tags=?", "wx:$openid", "wx:%:$openid")
        // 补一条兜底：LIKE 匹配 wx:{botId}:{openid}
        stmt("DELETE FROM brain_memory WHERE tags LIKE ?", "wx:%:$openid")
    }

    fun updateQqUser(openid: String, displayName: String?, persona: String?, aiEnabled: Boolean?) {
        touchQqUser(openid)
        displayName?.let { stmt("UPDATE qq_user_bindings SET display_name=? WHERE qq_openid=?", it, openid) }
        persona?.let { stmt("UPDATE qq_user_bindings SET persona=? WHERE qq_openid=?", it, openid) }
        aiEnabled?.let { stmt("UPDATE qq_user_bindings SET ai_enabled=? WHERE qq_openid=?", if (it) 1 else 0, openid) }
    }

    // ============ QQ 运行日志 ============

    fun addQqLog(botAppid: String, groupOpenid: String, userOpenid: String, type: String, content: String, latencyMs: Long = 0) {
        stmt("INSERT INTO qq_logs (bot_appid,group_openid,user_openid,type,content,latency_ms,created_at) VALUES (?,?,?,?,?,?,?)",
            botAppid, groupOpenid, userOpenid, type, content.take(500), latencyMs, System.currentTimeMillis())
        // 实时动态：只保留最近 50 条，超出自动删除旧记录
        trimQqLogs(50)
    }

    fun getQqLogs(limit: Int = 200, type: String? = null): List<Map<String, Any?>> {
        val rows = if (type.isNullOrBlank())
            query("SELECT * FROM qq_logs ORDER BY id DESC LIMIT $limit")
        else
            query("SELECT * FROM qq_logs WHERE type=? ORDER BY id DESC LIMIT $limit", type)
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "botAppid" to (row["bot_appid"] as? String ?: ""),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "userOpenid" to (row["user_openid"] as? String ?: ""),
                "type" to (row["type"] as? String ?: ""),
                "content" to (row["content"] as? String ?: ""),
                "latencyMs" to ((row["latency_ms"] as? Number)?.toLong() ?: 0),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** QQ 运行日志：保留最近 N 条，超出的自动删除（实时动态不无限堆积） */
    fun trimQqLogs(keep: Int = 50) {
        try { stmt("DELETE FROM qq_logs WHERE id NOT IN (SELECT id FROM qq_logs ORDER BY id DESC LIMIT ?)", keep) } catch (_: Exception) {}
    }

    /** QQ 运行日志：删除单条 */
    fun deleteQqLog(id: Long) { stmt("DELETE FROM qq_logs WHERE id=?", id) }

    /** QQ 运行日志：清空全部 */
    fun clearQqLogs() { stmt("DELETE FROM qq_logs") }

    // ============ 系统动态日志（首页⚡系统动态持久化，v1.166） ============

    /** 写入系统动态：模型切换/测速完成/故障转移/启动停止等重要事件 */
    fun addGatewayLog(type: String, content: String) {
        try {
            stmt("INSERT INTO gateway_logs (type,content,created_at) VALUES (?,?,?)",
                type, content.take(300), System.currentTimeMillis())
            // 只保留最近 30 条，避免无限堆积
            stmt("DELETE FROM gateway_logs WHERE id NOT IN (SELECT id FROM gateway_logs ORDER BY id DESC LIMIT 30)")
        } catch (_: Exception) {}
    }

    /** 读取最近系统动态（limit 默认 10 条，管理员可见全部，普通用户也可见全局动态但不含敏感信息） */
    fun getGatewayLogs(limit: Int = 10): List<Map<String, Any?>> {
        val rows = query("SELECT * FROM gateway_logs ORDER BY id DESC LIMIT $limit")
        return rows.map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "type" to (row["type"] as? String ?: "info"),
                "content" to (row["content"] as? String ?: ""),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }
    }

    /** 清空系统动态（管理员） */
    fun clearGatewayLogs() { stmt("DELETE FROM gateway_logs") }

    // ============ 节点域名（v1.187：自定义接入域名，首页优先显示、支持多节点） ============

    /** 全部节点域名 */
    fun getNodeDomains(): List<Map<String, Any?>> =
        query("SELECT * FROM node_domains ORDER BY is_default DESC, id ASC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: ""),
                "enabled" to ((row["enabled"] as? Number)?.toInt() == 1),
                "isDefault" to ((row["is_default"] as? Number)?.toInt() == 1),
                "createdAt" to ((row["created_at"] as? Number)?.toLong() ?: 0)
            )
        }

    /** 启用的节点域名（首页接入实例用；默认节点优先） */
    fun getEnabledNodeDomains(): List<Map<String, Any?>> =
        query("SELECT * FROM node_domains WHERE enabled=1 ORDER BY is_default DESC, id ASC").map { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: ""),
                "isDefault" to ((row["is_default"] as? Number)?.toInt() == 1)
            )
        }

    /** 添加节点域名（域名唯一；首条自动设默认） */
    fun addNodeDomain(domain: String, port: Int, country: String, note: String, enabled: Boolean): Long {
        val d = domain.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/')
        if (d.isBlank()) return 0
        val exists = queryOne("SELECT id FROM node_domains WHERE domain=?", d)
        if (exists != null) return exists
        val first = queryOne("SELECT COUNT(*) FROM node_domains") ?: 0
        stmt(
            "INSERT INTO node_domains (domain,port,country,note,enabled,is_default,created_at) VALUES (?,?,?,?,?,?,?)",
            d, port, country, note, if (enabled) 1 else 0, if (first == 0L) 1 else 0, System.currentTimeMillis()
        )
        return queryOne("SELECT id FROM node_domains WHERE domain=?", d) ?: 0
    }

    /** 更新节点域名 */
    fun updateNodeDomain(id: Long, domain: String, port: Int, country: String, note: String, enabled: Boolean) {
        stmt(
            "UPDATE node_domains SET domain=?, port=?, country=?, note=?, enabled=? WHERE id=?",
            domain.trim().lowercase().removePrefix("https://").removePrefix("http://").trimEnd('/'),
            port, country, note, if (enabled) 1 else 0, id
        )
    }

    /** 删除节点域名 */
    fun deleteNodeDomain(id: Long) { stmt("DELETE FROM node_domains WHERE id=?", id) }

    /** 停用/启用节点域名 */
    fun setNodeDomainEnabled(id: Long, enabled: Boolean) {
        stmt("UPDATE node_domains SET enabled=? WHERE id=?", if (enabled) 1 else 0, id)
    }

    /** 设为默认节点 */
    fun setNodeDomainDefault(id: Long) {
        stmt("UPDATE node_domains SET is_default=0")
        stmt("UPDATE node_domains SET is_default=1 WHERE id=?", id)
    }

    /** 默认节点域名（无则返回空） */
    fun getDefaultNodeDomain(): Map<String, Any?>? =
        query("SELECT * FROM node_domains WHERE enabled=1 ORDER BY is_default DESC, id ASC LIMIT 1").firstOrNull()?.let { row ->
            mapOf(
                "id" to ((row["id"] as Number).toLong()),
                "domain" to (row["domain"] as? String ?: ""),
                "port" to ((row["port"] as? Number)?.toInt() ?: 80),
                "country" to (row["country"] as? String ?: ""),
                "note" to (row["note"] as? String ?: "")
            )
        }

    /** 按群清理聊天记录（群聊天记录单独管理） */
    fun clearQqLogsByGroup(groupOpenid: String) { stmt("DELETE FROM qq_logs WHERE group_openid=?", groupOpenid) }

    /** 概览统计：今日消息数 / 群数 / 用户数。 */
    fun qqOverview(): Map<String, Any?> {
        val dayStart = System.currentTimeMillis() / 86400000 * 86400000
        return mapOf(
            "todayMessages" to (queryOne("SELECT COUNT(*) FROM qq_logs WHERE created_at>=?", dayStart) ?: 0),
            "totalGroups" to (queryOne("SELECT COUNT(*) FROM qq_groups") ?: 0),
            "totalUsers" to (queryOne("SELECT COUNT(*) FROM qq_user_bindings") ?: 0),
            "totalCommands" to (queryOne("SELECT COUNT(*) FROM qq_commands WHERE enabled=1") ?: 0),
            "todayErrors" to (queryOne("SELECT COUNT(*) FROM qq_logs WHERE type='error' AND created_at>=?", dayStart) ?: 0)
        )
    }

    // ============ QQ 积分/签到 ============

    fun getQqPoints(openid: String, groupOpenid: String = ""): Map<String, Any?> {
        val row = query("SELECT * FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid).firstOrNull()
        if (row == null) return mapOf("openid" to openid, "groupOpenid" to groupOpenid, "points" to 0, "signCount" to 0, "lastSignDate" to "")
        return mapOf(
            "openid" to (row["openid"] as String),
            "groupOpenid" to (row["group_openid"] as? String ?: ""),
            "points" to ((row["points"] as? Number)?.toInt() ?: 0),
            "signCount" to ((row["sign_count"] as? Number)?.toInt() ?: 0),
            "lastSignDate" to (row["last_sign_date"] as? String ?: "")
        )
    }

    /** 按群查询积分排行（群隔离） */
    fun getAllQqPoints(groupOpenid: String = "", limit: Int = 200): List<Map<String, Any?>> =
        query("SELECT * FROM qq_points WHERE group_openid=? ORDER BY points DESC LIMIT $limit", groupOpenid).map { row ->
            mapOf(
                "openid" to (row["openid"] as String),
                "groupOpenid" to (row["group_openid"] as? String ?: ""),
                "points" to ((row["points"] as? Number)?.toInt() ?: 0),
                "signCount" to ((row["sign_count"] as? Number)?.toInt() ?: 0),
                "lastSignDate" to (row["last_sign_date"] as? String ?: "")
            )
        }

    /** 签到（按群独立）：今日已签返回 null；否则返回本次获得积分。 */
    fun signQqUser(openid: String, reward: Int, groupOpenid: String = ""): Int? {
        val today = java.time.LocalDate.now().toString()
        val cur = query("SELECT last_sign_date, points, sign_count FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid).firstOrNull()
        if (cur != null) {
            if ((cur["last_sign_date"] as? String) == today) return null
            stmt("UPDATE qq_points SET points=points+?, sign_count=sign_count+1, last_sign_date=?, updated_at=? WHERE openid=? AND group_openid=?",
                reward, today, System.currentTimeMillis(), openid, groupOpenid)
        } else {
            stmt("INSERT INTO qq_points (openid,group_openid,points,sign_count,last_sign_date,updated_at) VALUES (?,?,?,?,?,?)",
                openid, groupOpenid, reward, 1, today, System.currentTimeMillis())
        }
        return reward
    }

    /** 按群调整积分 */
    fun adjustQqPoints(openid: String, delta: Int, groupOpenid: String = "") {
        val exists = queryOne("SELECT COUNT(*) FROM qq_points WHERE openid=? AND group_openid=?", openid, groupOpenid) ?: 0
        if (exists == 0L) {
            stmt("INSERT INTO qq_points (openid,group_openid,points,updated_at) VALUES (?,?,?,?)", openid, groupOpenid, delta, System.currentTimeMillis())
        } else {
            stmt("UPDATE qq_points SET points=points+?, updated_at=? WHERE openid=? AND group_openid=?", delta, System.currentTimeMillis(), openid, groupOpenid)
        }
    }

    // ============ QQ 长期大脑记忆（复用 brain_memory 表，tags=qq:{openid}） ============
    /** 读取某 QQ 用户最近的记忆（用于注入 system 上下文）。★v1.168 tag 参数支持场景隔离，默认 qq:{openid} 兼容旧调用 */
    fun getQqBrainMemories(openid: String, limit: Int = 6, tag: String = "qq:$openid"): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            tag
)
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }
    /** ★ v1.230 QQ 关键词记忆检索：按当前提问关键词精准搜历史记忆（未绑定用户场景隔离 tag），供每次问答自动注入 */
    fun searchQqBrainMemories(openid: String, keyword: String, limit: Int = 3, tag: String = "qq:$openid"): List<String> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        return try {
            val rows = query(
                "SELECT content FROM brain_memory WHERE tags=? AND content LIKE ? ORDER BY timestamp DESC LIMIT $limit",
                tag, "%$kw%"
            )
            rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
        } catch (e: Exception) { emptyList() }
    }
    /** ★ v1.230 微信关键词记忆检索：按当前提问关键词精准搜微信独立记忆（tags=wx:{botId}:{openid} 多 bot 隔离） */
    fun searchWxBrainMemories(openid: String, keyword: String, limit: Int = 3, botId: Long = 0L): List<String> {
        val kw = keyword.trim()
        if (kw.isBlank()) return emptyList()
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        return try {
            val rows = query(
                "SELECT content FROM brain_memory WHERE tags=? AND content LIKE ? ORDER BY timestamp DESC LIMIT $limit",
                tags, "%$kw%"
            )
            rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
        } catch (e: Exception) { emptyList() }
    }

    /** v47 读取某 QQ 用户高频记忆（access_count>=5，注入系统提示词强化记住） */
    fun getQqBrainPromoted(openid: String, minHits: Int = 5, limit: Int = 8): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? AND access_count>=? ORDER BY access_count DESC, timestamp DESC LIMIT $limit",
            "qq:$openid", minHits
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** 写入一条 QQ 用户记忆。★v1.168 tag 参数支持场景隔离（群聊/私聊分开存，默认 qq:{openid} 兼容旧调用） */
    fun saveQqBrainMemory(openid: String, content: String, type: String = "short", tag: String = "qq:$openid") {
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'qq',?, '')",
            openid, content.take(500), type, "neutral", 5, System.currentTimeMillis(), tag
        )
    }
/** 清空某 QQ 用户记忆。 */
    fun clearQqBrainMemories(openid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=?", "qq:$openid")
    }

    /** 读取某 QQ 用户记忆明细（带 id/时间，供前端单条删除）。 */
    fun getQqBrainMemoryItems(openid: String, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", "qq:$openid").map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }
    /** 删除单条 QQ 用户记忆。 */
    fun deleteQqBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'qq:%'", id)
    }

    // ============ ★ v1.115 群级公共记忆（复用 brain_memory 表，tags=group:{groupOpenid}，群内话题公共沉淀） ============

    /** 读取某群最近的公共记忆（注入 system，群内成员共享群话题上下文）。 */
    fun getGroupBrainMemories(groupOpenid: String, limit: Int = 5): List<String> {
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            "group:$groupOpenid"
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** 写入一条群公共记忆。 */
    fun saveGroupBrainMemory(groupOpenid: String, content: String, type: String = "short") {
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'group',?, '')",
            groupOpenid, content.take(500), type, "neutral", 4, System.currentTimeMillis(), "group:$groupOpenid"
        )
    }

    /** 清空某群公共记忆。 */
    fun clearGroupBrainMemories(groupOpenid: String) {
        stmt("DELETE FROM brain_memory WHERE tags=?", "group:$groupOpenid")
    }

    /** 自动过期：清理 N 天前的群记忆。 */
    fun cleanOldGroupMemories(days: Int = 15) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'group:%' AND timestamp < ?", cutoff)
    }

    /** 读取某群记忆明细（供前端单条删除）。 */
    fun getGroupBrainMemoryItems(groupOpenid: String, limit: Int = 100): List<Map<String, Any?>> =
        query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", "group:$groupOpenid").map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }

    /** 删除单条群记忆。 */
    fun deleteGroupBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'group:%'", id)
    }



    /** 自动过期：清理 N 天前的 QQ 记忆。 */
    fun cleanOldQqMemories(days: Int = 30) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'qq:%' AND timestamp < ?", cutoff)
    }

    // ============ ★ v1.115 微信长期大脑记忆（复用 brain_memory 表，tags=wx:{openid}，对齐 QQ） ============

    /** ★ v1.166 读取某微信用户最近的记忆（多 bot 隔离：botId>0 只读该 bot 的记忆；botId=0 读全部微信记忆） */
    fun getWxBrainMemories(openid: String, limit: Int = 6, botId: Long = 0L): List<String> {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        val rows = query(
            "SELECT content FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit",
            tags
        )
        return rows.map { (it["content"] as? String).orEmpty() }.filter { it.isNotBlank() }
    }

    /** ★ v1.166 写入一条微信用户记忆（多 bot 隔离：botId>0 时 tags=wx:{botId}:{openid}，各微信 bot 记忆互不串） */
    fun saveWxBrainMemory(openid: String, content: String, type: String = "short", botId: Long = 0L) {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        stmt(
            "INSERT INTO brain_memory (user_id,title,content,type,emotion,importance,timestamp,access_count,source,tags,model_id) VALUES (0,?,?,?,?,?,?,0,'weixin',?, '')",
            openid, content.take(500), type, "neutral", 5, System.currentTimeMillis(), tags
        )
    }

    /** ★ v1.166 清空某微信用户记忆（多 bot 隔离：botId>0 只清该 bot 的；botId=0 清全部微信记忆） */
    fun clearWxBrainMemories(openid: String, botId: Long = 0L) {
        if (botId > 0) stmt("DELETE FROM brain_memory WHERE tags=?", "wx:$botId:$openid")
        else stmt("DELETE FROM brain_memory WHERE tags=?", "wx:$openid")
    }

    /** ★ v1.166 读取某微信用户记忆明细（供前端单条删除；多 bot 隔离）。 */
    fun getWxBrainMemoryItems(openid: String, limit: Int = 100, botId: Long = 0L): List<Map<String, Any?>> {
        val tags = if (botId > 0) "wx:$botId:$openid" else "wx:$openid"
        return query("SELECT id, content, type, timestamp FROM brain_memory WHERE tags=? ORDER BY timestamp DESC LIMIT $limit", tags).map { row ->
            mapOf(
                "id" to ((row["id"] as? Number)?.toLong() ?: 0L),
                "content" to (row["content"] as? String).orEmpty(),
                "type" to (row["type"] as? String).orEmpty(),
                "timestamp" to ((row["timestamp"] as? Number)?.toLong() ?: 0L)
            )
        }
    }

    /** 删除单条微信用户记忆。 */
    fun deleteWxBrainMemoryById(id: Long) {
        stmt("DELETE FROM brain_memory WHERE id=? AND tags LIKE 'wx:%'", id)
    }

    /** 自动过期：清理 N 天前的微信记忆。 */
    fun cleanOldWxMemories(days: Int = 30) {
        val cutoff = System.currentTimeMillis() - days * 86400000L
        stmt("DELETE FROM brain_memory WHERE tags LIKE 'wx:%' AND timestamp < ?", cutoff)
    }
}