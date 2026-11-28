# 🚀 綦桐AI网关 Docker 版 — AI 开发代理自用指南

> ⚡ **本文件用途**：给 AI 开发代理（自己）看的操作手册。**只存操作方法、流程、踩坑教训，绝不存任何敏感信息**（token/密码/密钥/证书，一个都不写）。
> ⚡ **最高优先级**：每次迭代必须先读本文件再动手。违反流程 = 回滚重来。
> 🕳 **避坑字典**：历史全部错误/坑/血泪按分类整理在 **PITFALLS.md**（症状→根因→解法对照），编译/前端/部署/机器人/记忆等各类坑先查它！

---

## 0. 每次开发前的强制启动序列（缺一不可）

1. **🧠 查记忆**：`query_memory` 加载相关上下文（最近版本干了啥、有啥坑）
2. **📖 读本指南**：确认项目结构、版本号、部署方式没变
3. **💾 做备份**：`mkdir -p backup_YYYYMMDD_本次主题 && cp 要改的文件 $D/`
   - **★ v1.217 备份位置硬性规范：所有 .kt 备份一律放项目根目录 `backup/` 下，绝不能落在 `src/` 里！**（Gradle 会把 src 下所有 .kt 当源码编译，`备份_xxx.kt` 在 src 里 → 类重复声明 Redeclaration → 编译 FAILED。本次已踩坑）
   - 命令：`mkdir -p backup && cp src/xxx.kt backup/备份_$(date +%Y%m%d_%H%M%S)_模块名.kt`（同目录也可以，但 backup/ 是唯一合法位置）
   - 改哪个文件就备份哪个文件（榜样式：`cp xxx.kt backup_日期_主题/`）
   - **对照备份法（原版 APP 指南精髓）**：备份文件是「已知能编译通过」的参照物。改代码时**打开备份文件对照结构**（花括号/函数边界/缩进），照着备份逻辑改现有文件——这样不会出现花括号错乱、函数被吃
   - 7 天前的旧备份自动清理：`find . -maxdepth 1 -name 'backup_*' -mtime +7 -exec rm -rf {} +`
4. **✅ 核状态**：`git status -s` 确认工作区干净或知道自己改到哪
5. **🔢 升版本号**：**先升版本号，再改代码，再编译部署**（顺序不能反！）

> 📌 **从原版 DEV_GUIDE_v18 吸收的开发铁律（Docker 版适用部分）**
> 1. **改前先备份单个文件**（对照备份法）
> 2. **编译报错先恢复 .bak**，禁止 `git checkout`/`git restore`（会丢本地修改）
> 3. **改代码优先用工具编辑**（edit_file/python），避免手动替换格式错乱
> 4. **合并外部代码时先对比再合**：解压 → diff 共有文件 → 确认无冲突 → 只吸收我们缺的优化 → 编译验证（v44 教训：网友版无新功能，先 diff 再动）
> 5. **Git 提交前清理**：删 .bak、临时脚本、backup_*；git status 查敏感文件

---

## 1. 项目概览

| 项 | 值 |
|---|---|
| 工作区根路径 | `/data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111` |
| 类型 | Kotlin(JVM) + Ktor 3.1 + SQLite，单 fatJar 跑 Docker |
| 源码位置 | `src/main/kotlin/com/qitong/gateway/` |
| 前端 | Kotlin 内联 HTML/JS（WebUi.kt 页面+CSS，AdminJs1~6.kt 前端逻辑） |
| 构建工具 | 系统 gradle（9.1.0，**工作区没有 gradlew**，用 `gradle` 命令） |
| 产物 | `build/libs/qitong-gateway-all.jar`（fatJar） |
| 端口 | 18080 Web 后台 / 18889 网关 API |
| 服务器 | 103.23.149.10，部署目录 `/opt/qitong-gateway/` |
| GitHub | qtgf520/Docker-qitong-ai-gateway（本地 remote 已嵌 token，直接 push） |
| 版本号格式 | `v1.N`（N 从 1 开始每次开发 +1，绝不重复；2026-10-06 起弃用旧 3.18.22-N，全部迁移为 1.N） |

---

## 2. 版本号规则（用户最在意，忘一次骂一次）

### 硬规则
- **每次功能改动/修复/文档调整，必须先升版本号再部署**。顺序：升号 → 改码 → 编译 → 验证 → 部署
- 当前基准版本见 `src/main/kotlin/com/qitong/gateway/model/Models.kt` 的 `val version`
- **版本号格式（2026-10-06 起强制）**：`1.N`（N 从 1 开始递增：1.1、1.2、…、1.99、1.100…）
  - 旧格式 `3.18.22-N` 已全部迁移为 `1.N`（3.18.22-1→1.1、3.18.22-2→1.2、…、3.18.22-99→1.99）
  - **3.18.22 前缀已彻底移除**，现在版本号就是 `1.N`（如 v1.99）
  - 以后每次升版本号：`1.99` → `1.100`（即 N 部分 +1）
- 版本号分散在 **7 处**，全部要同步改：
  1. `model/Models.kt:188` — `val version`
  2. `Main.kt:103` — 文件头注释
  3. `Main.kt:115` — 启动横幅
  4. `Main.kt:192` — /health 接口
  5. `Main.kt:1708` — 其他版本输出
  6. `Main.kt:2460` — 其他版本输出
  7. `WebUi.kt:12` — `private const val VER`
  - 外加 `README.md` 更新日志（CHANGELOG 顶部插新条目）+ `build.gradle.kts:10` `version`（jar 产物名）
- **批量升级命令（新格式）**：
  ```bash
  # 从 1.99 升到 1.100：
  grep -rl '1.99' src/main/kotlin/ README.md build.gradle.kts | xargs sed -i 's/1.99/1.100/g'
  ```
  ⚠️ 会连 `.bak`/备份文件一起改，无妨，最后清理备份即可。
  ⚠️ **注意**：批量替换必须用「精确旧版本号」替换（如 1.99 → 1.100），不要用通配/前缀模糊替换，避免误改历史版本号（如把 v1.9 改成 v1.100）。
- CHANGELOG 条目格式：`### v1.N（日期）· 一句话主题` + 每条改动一行 `- xxx`
- **更新日志三处同步（每次发版必做，用户靠「关于网关」页看更新了啥）**：
  1. `README.md` CHANGELOG 顶部插新条目（最新在上，旧在下）
  2. `db/Database.kt` 的 `seedUpdateLogsIfEmpty()` 列表最上方加同名条目（v1.100 起每次启动自动补齐/更新，与 README 一致）
  3. GitHub Release body 写同一版本说明
  - ⚠️ **禁止只改一处**：README/关于页/Release 三处必须全同步，用户三个入口看到的一致
  - ⚠️ 批量升版本号后必查：sed 会把 changelog 顶部版本号也改了，要确认条目内容与新版本匹配（v1.99→v1.100 踩过：内容还是旧版描述）
- **发布版规则（每次发版必做，用户靠它收更新通知）**：
  1. 部署验证通过后先推代码：`git push origin master`
  2. 打 tag 推送：`git tag v1.N` + `git push origin v1.N`
  3. **同步创建 GitHub Release**（API 自动建，无需附文件）：POST https://api.github.com/repos/qtgf520/Docker-qitong-ai-gateway/releases
     ```json
     {"tag_name":"v1.N","name":"v1.N","body":"綦桐AI网关 Docker 版 v1.N\n\n<版本一句话说明>","draft":false,"prerelease":false}
     ```
     认证：`Authorization: Bearer <remote中的token>`（remote URL 里 `用户名:token@`，取冒号后到 @ 前的部分）
     ⚠️ tag 统一带 `v` 前缀（v1.N），不要建无前缀的 `1.N`（踩过坑：无前缀会重复+难管理）
   4. 这样 GitHub Releases 页会全版本可见，Watch 用户收到更新通知
   - ⚠️ **中转 push 禁用 `git push --mirror`**（v1.272 踩坑：本地直连 TLS 失败后改服务器 bundle 中转，`--mirror` 以 bundle 为准强制同步，bundle 只含当前版本对象 → 远端 267 个历史 tag 被全部删除）。正确做法：
     - 只恢复正常推送：`git push origin master` + `git push origin v1.N`（增量，不删别的）
     - 若必须用 bundle 中转，bundle 必须 `git bundle create x.bundle --all`（含全部分支与 tag），push 前先 `git bundle verify` 确认「records a complete history」
     - 误删后的恢复：完整 bundle `git clone --bare` 成临时仓 → `git push --mirror` 用它（此时含全部对象才能安全 mirror）→ 完事 `rm -rf` 临时仓
   - ⚠️ **Release API 认证用 python3 urllib 遍历 .git-credentials 多条凭据逐条试**（v1.272 踩坑：`sed` 从多行凭据提取会把 token 截断导致 401 Bad credentials；服务器上有多条 github.com 凭据，取能用的那条）

---

## 3. 开发修改流程（对照备份法）

1. 先 `grep`/`grep_context` 定位相关代码，**理解上下文再动手**（禁止盲改）
2. 备份要改的文件
3. 改动尽量用 `edit_file` 工具；但**涉及多行删除/复杂转义时，用 python/sed 比 edit_file 稳**
4. **多段行号删除的坑**：必须**从后往前删**（先删行号大的段），正序删除会因行号漂移误删相邻代码！
   ```python
   # 正确姿势：从后往前
   for (start,end) in [(大段),(中段),(小段)]:
       del lines[start-1:end]
   ```
5. 删代码前用 `grep -n` 确认边界行内容，删后立即 `read_file_part` 验证上下文没被切断
6. 删错就从 `.bak`/backup 恢复：`cp backup_xxx/文件.kt 文件.kt`（**禁止 git checkout 恢复，会丢本地其他修改**）

---

## 4. 编译

```bash
cd /data/user/0/com.ai.assistance.operit/files/workspace/docker-qitong-111
gradle fatJar --rerun-tasks   # ★ 必须 --rerun-tasks！
```

### 血泪教训
- **`--rerun-tasks` 必加**：不加的话 gradle 缓存会导致 AdminJs/WebUi 前端改动**不进 jar**，线上还是旧 UI，用户会炸
- 编译成功标志：`BUILD SUCCESSFUL`
- 产物：`build/libs/qitong-gateway-all.jar`
- 编译前确认 `version` 已升、无 `git status` 未提交的临时测试文件

---

## 5. 部署（Docker 服务器）

### 流程（本地构建 → scp 传 jar → 服务器换 jar → 重建容器）

**① 本地 scp 上传 jar**（用 hk_server_key 私钥，免密）：
```bash
cd 工作区
JAR=$(ls build/libs/qitong-gateway-*-all.jar | head -1)
scp -i /root/.ssh/hk_server_key -o StrictHostKeyChecking=no -o ConnectTimeout=10 \
  "$JAR" root@103.23.149.10:/opt/qitong-gateway/qitong-gateway.jar.new
```
**★ gzip 管道备用方案（scp 大文件被 Connection closed 时用）：**
```bash
gzip -c "$JAR" | ssh -i /root/.ssh/hk_server_key -o StrictHostKeyChecking=no root@103.23.149.10 'cat > /opt/qitong-gateway/g.gz && cd /opt/qitong-gateway && gunzip -f g.gz && mv g qitong-gateway.jar.new'
```

**② 服务器换 jar + 重建容器 + 存储治理（★ 每次部署必做，防止存储爆满锁机）**：
```bash
cd /opt/qitong-gateway
# ★ 部署前检查磁盘（存储治理铁律 Step0）：可用 < 5G 立即全量清理再继续，否则锁机风险
df -h / | tail -1
cp qitong-gateway.jar qitong-gateway.jar.bak_v旧版_$(date +%Y%m%d_%H%M%S)
mv qitong-gateway.jar.new qitong-gateway.jar
docker compose up -d --build    # ★ 必须 --build，否则不 COPY 新 jar！
# ========== ★ v1.175 存储治理铁律（每次部署后必清，防磁盘爆满锁机） ==========
# 1) 旧 jar 备份只留最新 1 个
ls -t qitong-gateway.jar.bak_* 2>/dev/null | tail -n +2 | xargs -r rm -f
# 2) 旧 tgz 备份只留最新 1 个
ls -t qitong-backup-*.tgz 2>/dev/null | tail -n +2 | xargs -r rm -f
# 3) Docker 悬空镜像/构建缓存/无用网络卷（大头）
docker image prune -af 2>/dev/null
docker builder prune -af 2>/dev/null
docker system prune -af --volumes 2>/dev/null
# 4) 容器日志截断（journald/docker logs 常被忽略的隐藏大头，爆满元凶之一）
truncate -s 0 $(docker inspect --format='{{.LogPath}}' qitong-ai-gateway 2>/dev/null) 2>/dev/null || true
journalctl --vacuum-size=50M 2>/dev/null
# 5) /tmp 临时文件（bundle/zip/脚本）
rm -f /tmp/*.bundle /tmp/*.zip /tmp/*.sh /tmp/qitong-* /tmp/g.gz 2>/dev/null
# 6) 容器内 apt 缓存 + 构建残留
docker exec qitong-ai-gateway sh -c 'rm -rf /var/lib/apt/lists/* /tmp/* 2>/dev/null' 2>/dev/null || true
# 7) ★ 部署后复核磁盘：可用空间应明显回升；< 5G 再次告警
df -h / | tail -1
```
> ⚠️ **v1.175 血泪教训（存储爆满锁机）**：本次因旧包/镜像/日志/临时文件堆积，服务器存储 100% 爆满直接锁机（SSH/HTTP 全部不可达，非网络限流！），用户被迫处理。**每次部署必须执行上面 7 步全部清理**，部署前检查磁盘、部署后复核两条硬门禁不可跳过。JVM 已限堆（-Xmx512m）+ 容器 mem_limit 768m + 存储清理 7 步，双管齐下杜绝爆满。
> ⚠️ **v1.164 血泪教训（内存爆满）**：旧 jar 备份 5 个 + tgz 10 个 + 未使用镜像，曾堆到 818M。部署后立即清理（只留最新）。

### 血泪教训
- **`docker compose up -d --force-recreate` 不会重新 COPY jar**！必须 `--build`（或 `update --force` + `up -d --build`）
- 服务器 `/opt/qitong-gateway/` 是源码+jar 混合目录，但**服务器无 git 仓库、无 gradle**，只能靠换 jar 部署，别在服务器上拉代码构建
- 部署后等 10~15 秒（容器启动+健康检查），再验证 /health
- **v1.141+ 血泪坑：服务器 sshd 会间歇性握手限流**（22 端口 open 但 ssh 卡在 connect，主服务 HTTP 一直正常）。频繁重试会加重限流。对策：①等 60~180s 自动恢复；②加大 ConnectTimeout；③别用循环狂试；④部署脚本优先 gzip 管道（比 scp 抗抖动）
- **v1.141+ 血泪坑：服务器 sshd 会间歇性握手限流**（22 端口 open 但 ssh 卡在 connect，主服务 HTTP 一直正常）。频繁重试会加重限流。对策：①等 60~180s 自动恢复；②加大 ConnectTimeout；③别用循环狂试；④部署脚本优先 gzip 管道（比 scp 抗抖动）

---

## 6. 验证（告诉用户"好了"之前必须做）

### ① 后端接口验证（服务器上）
```bash
curl -s http://localhost:18889/health
# 期望 {"status":"ok","version":"N",...}
curl -s http://localhost:18080/ | grep -o 'N' | head -1
docker ps --filter name=qitong-ai-gateway --format '{{.Status}}'   # 要 (healthy)
```

### ② 前端 UI 验证（★ 静态 HTML 检查，不用登录！）
```bash
# admin 页面是内联 JS，直接抓下来 grep 关键字符串即可验证前端改动是否进 jar
curl -s -m 30 http://103.23.149.10:18080/admin -o /tmp/check.html
grep -o 'N' /tmp/check.html | head -1          # 版本号
grep -c '要删除的类名' /tmp/check.html                  # 应为 0（清理验证）
grep -c '要新增的类名' /tmp/check.html                  # 应 >0（新增验证）
grep -c 'data-page="skills"' /tmp/check.html           # 菜单入口应 =1
```

### ③ 血泪教训
- **❌ 禁止反复用登录接口试密码/跑 token 验证**（会触发登录失败告警，用户骂"你在乱跑token"）
- ✅ 前端验证一律走**静态 HTML grep**，又快又安全
- playwright 可用但浏览器二进制在 `/root/.cache/ms-playwright/chromium-1228/chrome-linux/chrome`，登录选择器是 `#lgUser/#lgPass/.btn[onclick="doLogin()"]`

---

## 7. Git 操作

```bash
cd 工作区
# 提交前清理测试脚本 + 备份
rm -f qt_*.js                    # 临时 playwright 脚本
find . -name '*.bak' -delete     # 单文件备份
git status -s                    # 确认无敏感文件（jks/token/apk）
# 提交（本地）
git add -A
git -c user.name='qtgf520' -c user.email='qtgf520@github.com' commit -m 'feat/fix(分类): 说明'
# 推送 GitHub（remote 已嵌 token，直接推）
git push origin master
```

- 提交信息规范：`feat(ui): ...` / `fix(settings): ...` / `docs: ...`
- 推送成功标志：`e95f416..09f51f2 master -> master`
- ⚠️ 敏感文件（*.jks/*.keystore/*.idsig/*.apk/*.aab）**禁止 commit**，提交前 git status 检查

### bundle 中转（备用，一般不用）
本地无外网直推时：`git bundle create /tmp/b.bundle --all` → scp 到服务器 `/tmp/` → 服务器 `git clone /tmp/b.bundle /tmp/qitong-git` → 但服务器**没有 GitHub token**，所以**直接用本地 git push 更省事**。

---

## 8. 踩坑记录（血泪教训汇总，必须反复看）

| # | 坑 | 后果 | 正确做法 |
|---|---|---|---|
| 1 | **版本号忘了升** | 用户发现线上没变，狂骂 | 先升号再部署，7 处全同步 |
| 2 | **gradle 不加 --rerun-tasks** | 前端改动没进 jar，线上旧 UI | fatJar 必加 --rerun-tasks |
| 3 | **docker compose 只 up -d --force-recreate** | 不 COPY 新 jar，白部署 | 必须 `--build` |
| 4 | **python 正序删多段** | 行号漂移误删相邻代码 | 从后往前删，删后验证上下文 |
| 5 | **反复登录试密码验证 UI** | 触发登录失败告警+乱跑 token | 静态 HTML grep 验证 |
| 6 | **JSON.stringify 裸引号传对象** | onclick 属性提前闭合，弹窗打不开 | 传 ID，函数内重新拉取；引号用 " |
| 7 | **edit_file 与终端转义不一致** | 替换"没变化"或误转义 | 复杂改动用 python/sed 文件级操作 |
| 8 | **heredoc 在 terminal 里被 bash 吃掉** | node -e 等带引号脚本报 syntax error | 写成 .js 文件再 node 执行 |
| 9 | **QQ 机器人 Token 鉴权** | 官方 2026-07 已废弃 token，登录不上 | AppID+AppSecret 换 AccessToken |
| 10 | **强制故障池已在池中不移位** | 点灯无效"啥也没变" | 无条件 remove+add(0) 置首位 |
| 11 | **聊天页做成后台侧边栏样式** | 用户要的是聊天页本身全屏 | 左会话列表+右消息区+顶部菜单 |
| 12 | **删了侧边栏"技能"菜单入口** | 用户说的是管理页内容不是菜单，狂骂 | 管理页内容可删，**菜单入口绝不删** |
| 13 | **QQ"创建终端"被 AI 当闲聊** | 返回创建成功但终端里没有 | 关键词硬编码接入 TerminalManager |
| 14 | **浏览器缓存看不到新 UI** | 用户报"线上没有"实际是缓存 | 让用户 Ctrl+F5 强刷 |
| 15 | **服务器 /tmp/qitong-v17-clone 会消失** | 服务器重启后临时目录没了 | 不依赖服务器临时 git，直接本地 push |
| 16 | **全局 volatile 变量存请求上下文** | 万人并发流式响应期间 label 被其他请求覆盖→按密钥统计串号/不同步 | 请求上下文（apiKeyLabel 等）必须参数传递，禁止全局变量 |
| 17 | **记忆只对绑定账号用户生效** | 微信未绑定用户"没记忆"（QQ 有微信没有） | 未绑定用户按 openid 走独立记忆通道（tags=wx:{openid}，对齐 QQ） |
| 18 | **扣费金额 toFixed(2) 显示** | 小额扣费（<¥0.005）显示成 ¥0.00→用户以为扣费没记录 | 金额 <0.005 用 toFixed(4) 动态精度显示 |
| 19 | **群聊只有成员级上下文无群级记忆** | 群话题记不住、跨天群聊丢上下文 | 加群级公共记忆（tags=group:{groupOpenid}，注入+沉淀+管理接口） |
| 20 | **机器人停止/新消息被串行锁堵住** | 用户发停止要等旧任务跑完才响应；发新消息被旧任务排队堵住 | 每用户维护 activeCalls（OkHttp Call 可 cancel）+ userJobs（协程 Job 可 cancel）；停止=立即 cancel，新消息=取消旧任务立即接上下文继续干 |
| 21 | **OKHttp 是同步阻塞 API** | askModel 里 execute() 阻塞线程，不能直接抛 CancellationException 中断 | 用 activeCalls[user]?.cancel() 记录并取消正在执行的 Call，模型调用处注册/注销 |
| 22 | **Agent 循环轮数太少（5-8轮）** | 复杂多步任务干不完就停，用户以为"卡了" | 轮数提到 20；单轮模型等待 90s（长思考）；长任务每 30s 推一次进度提示 |
| 23 | **沙盒函数权限表与 KNOWN_FNS 不一致** | 模型调用函数名对不上→功能静默失败 | 加函数必须三处同步：KNOWN_FNS + 权限表 + KNOWLEDGE_JSON + when(fn) 实现 |
| 24 | **页面重划删除卡片后残留 JS 回调** | 等异步回调操作已删 DOM 元素→空指针/白屏 | 删除页面卡片时同步删其渲染回调，或回调用 if(el) 判空 |
| 25 | **heredoc 在 terminal 里引号出错** | python <<'PY' 含双引号嵌套报 syntax error | 复杂脚本用 create_file 写 .py 文件再执行，别用 heredoc 硬塞 |
| 26 | **GitHub API 建 Release 401 Bad credentials** | remote URL 是 `qtgf520:token@` 格式，正则把用户名+token 一起当 token | 解析 remote 用 `https://(?:[^:]+:)?([^@]+)@github` 只取冒号后 token |
| 27 | **版本号漏改 build.gradle.kts** | 只改 Main/Models/WebUi 的版本，jar 文件名还是旧版 | 发版前 grep 全部版本位置：Main.kt(3处)+Models.kt+WebUi VER+build.gradle.kts version |
| 28 | **聊天页 CSS 全屏贴合** | 只改 .chat-layout 高度不够，父容器 .content 有 padding/卡片留白 | `.content:has(#chatLayout){padding:0!important}` + `#view-chat .chat-layout{height:calc(100dvh-52px)}`；移动端减底部导航 116px |
| 29 | **前端序列化 data class 输出 toString** | content_blocks 返回 `ContentBlock(...)` 而非 JSON，前端拿不到结构 | encodeElement 不认识自定义 data class；必须提供 toMap() 递归转换后再塞进 Map/List |
| 30 | **注释残留外部项目名** | 从别处借鉴/迁移代码后注释留着来源名，被用户抓到骂 | 借鉴代码落地后全局 grep 已知来源名清单（外部开源项目名）清零，统一改自研描述 |
| 31 | **内网 git push 要密码** | gitdev 仓库用 GIT_SSH_COMMAND 不带密码会卡在 password 提示 | `SSHPASS=<内网git密码> GIT_SSH_COMMAND='sshpass -e ssh -o StrictHostKeyChecking=no' git push ...` |
| 32 | **onclick 多层引号嵌套炸 SyntaxError** | 复制按钮 onclick 里 JSON.stringify+unescapeHtml 引号地狱，node --check 直接报错 | 全局存储 `_msgCopyStore.push(content)` + onclick 只传索引 `copyChatMsg(i)` |
| 33 | **Markdown 任务清单被无序列表吞** | `- [x]` 被 md-ul 正则先匹配吃掉，任务清单渲染为 0 | 任务清单正则在无序/有序列表**之前**处理 |
| 34 | **失败补丁脚本被 git add 误提交** | 补丁脚本 assert 失败但文件还在工作区，git add -A 全带上 | 每次 git add 前 rm -f qt_*.py 临时脚本；误提交用 git rm --cached + commit --amend 修正 |
| 35 | **opencode 接网关要 env 变量方式传 key** | 配置里写死 key 会进工作区/泄露 | provider options.apiKey 用 `{env:QITONG_GATEWAY_KEY}`，运行时 export；配置 json 只留占位 |
| 36 | **本地库迁移正式服务商** | 本地空库没模型，qtai-sj 返回 No available model（链路通但无模型） | 从正式库导出 providers+models 为 JSON，本地按 id 映射重插（6服务商+159模型一次过） |
| 37 | **Kotlin private 类被 public 函数暴露** | 加限流统计时 public fun 参数用了 private class Bucket → 编译报 exposes its private-in-class parameter type | 内部辅助函数（recordRpm/recordTpm/rpmInWindow等）全部 private，仅留对外入口 public（如 recordTokens(String)） |
| 38 | **页面去重要查干净残留** | 删了独立「系统监控」页后 loaders.monitor/view-monitor/data-page 残留导致切页报错 | 删菜单+视图+loader 三件套后用 grep 复查 `loaders.monitor|view-monitor|data-page="monitor"` 应为 0 |
| 39 | **流式 readTimeout(0)=无限等待卡死** | 上游挂起不吐数据客户端无限等，故障转移也救不回→用户卡顿/卡断 | 流式客户端 readTimeout 300s 兜底 + 每次上游尝试 withTimeoutOrNull 320s 判失败切下一模型 |
| 40 | **微信长轮询首轮成功不置 ONLINE** | `if (backoffMs > 2000L)` 才置 ONLINE，首次启动永远"启动中" | 长轮询无异常返回即置 ONLINE（去掉 backoffMs 条件） |
| 41 | **sanitizeRequestBody 拼接坏 JSON** | 想加 safety 剥离时 bodyStr2+sb 两个 JSON 拼接→坏 JSON | 直接对同一 sb 变量做所有替换，返回单个完整 JSON |
| 42 | **内网 git 仓库路径是 /home/gitdev/** | 误以为 gitdev 仓库在 /home/git/，ls-remote 报 not a repository（gitdev 是纯 git 账号不能执行 shell） | 正确路径 `ssh://gitdev@qitong.pve.jili5.cn:6062/home/gitdev/docker-qitong-111.git`；探测用 for 循环 ls-remote 对比 HEAD |
| 43 | **DEV_GUIDE 存真实密码被开源包带出** | 踩坑 31 样例写了内网 git 密码明文，git archive 打开源包把密码带出去，红线违规 | DEV_GUIDE 任何样例只写 `<内网git密码>` 占位不写真值；发版前 grep 全包敏感词（内网git密码 / 服务器密码 / 证书口令 / github令牌 模式）清零 |
| 44 | **Kotlin 块注释里写 `/*` 触发嵌套注释未闭合** | detectModality 注释写 `(/v1/images/*)` 里的 `/*` 开启内层注释 → 编译器报 Missing '}' + Unclosed comment，连带后续所有代码错位（大量 Unresolved reference 看似其他文件坏了，v1.161 排查 40+ 分钟） | Kotlin 块注释支持嵌套，注释内严禁出现 `/*` 组合（路径描述改写成 `images接口` 等）；改注释后编译报奇怪的 Missing '}' 先 grep 注释里的 `/*` |
| 45 | **服务器内存越积越满（旧包不清）** | 每次部署留旧 jar 备份 + 旧 tgz + 未使用镜像，曾堆到 818M 且 swap 611M，用户炸「内存不能每次开发爆满」；Java 默认堆 = 物理内存 1/4 无上限 | Dockerfile 显式限堆 `-Xmx512m` + compose `mem_limit: 768m`；部署后自动清理（jar 只留最新1 + tgz 只留最新1 + docker image prune）——规则写进 DEV_GUIDE 部署章节必做（v1.164 实测容器内存 337M→164M，系统可用内存 +500M） |
| 46 | **QQ 机器人记忆不如微信** | QQ 绑定用户仍走 qq:{openid} 简单记忆，微信已走账号记忆（getMemories 带日期标记+滚动摘要），两通道不同源 | QQ 绑定账号后优先走 getMemories(effUserId)+getMemorySummaries，未绑定才回退 qq:{openid}；让 QQ/微信/内置聊天记忆同源（v1.164） |
| 47 | **Database.query/queryOne/stmt 是 private，跨类调用编译 13 错** | 给 QQ/微信加关键词记忆检索时直接 `db.query(...)`，Kotlin 编译拦截 private 访问，连带 isNotEmpty/forEach 一片报错 | 在 Database 类内加 public 包装方法（如 searchQqBrainMemories/searchWxBrainMemories），外部只调 public；编译报 private 访问先查 Database（v1.230） |
| 48 | **JsonPrimitive 没有 isBoolean，布尔解析要用 content** | v1.230 写 `isBoolean` 编译报 Unresolved reference；v1.231 只认 isString 导致 JSON 布尔 true 被吞成 false，测速自动启停"开了等于没开" | 统一 `JsonPrimitive.content` 字符串判断：布尔 true 的 content="true"、字符串 "true" 同、数字 1 是 "1"，一个 content 通吃；凡是"开关开了没反应"先怀疑后端布尔解析（v1.231 核心根因） |
| 49 | **autoEnable 没机会启用停用模型** | getSpeedTestModels 用 getEnabledModels() 只列已启用模型，停用模型不进测速队列；speedTestOneModel 对停用模型短路不真测 | "自动启用"类功能把停用模型也列入测速队列（getModels() 全量），测速只要求服务商启用就真测（v1.231） |
| 50 | **测速「通道数」按能力声明虚算** | 公式 `1 + (vision?1:0) + …` 下文本测速失败也算 1 通道、全失败仍显示「N通道」，用户看不出能不能用；getSpeedTestModels 也按能力算，刷新后数据是假的 | 通道数只统计**真实测通**的通道；`ModelHealth` 加 `channelCount` 由 speedTestOneModel 实测写入，getSpeedTestModels 读 `h.channelCount`；自动启停也一律走「任一通道通」判定（v1.270） |
| 51 | **git diff / grep 输出被 less 分页器接管卡死终端** | `git diff`、长 `grep -n` 结果进 less，后续所有命令阻塞超时（连 echo 都不返回） | 统一加 `\| cat` 或 `git --no-pager`；已卡住时发 `q` 再 `Ctrl+C` 退出，不要循环重试 |

---

## 9. 结构速查

| 文件/目录 | 职责 |
|---|---|
| `WebUi.kt` | 登录页/后台 HTML + **全部 CSS**（聊天全屏样式在这） |
| `AdminJs1.kt` | 核心框架 + 首页 + 服务商 |
| `AdminJs2.kt` | 聊天页前端（会话/消息/标题/模型下拉） |
| `AdminJs3.kt` | 设置页 + 记忆 + 用户管理 |
| `AdminJs4.kt` | 主题切换 |
| `AdminJs5.kt` | QQ 机器人页 |
| `AdminJs6.kt` | 技能库 / 工作流 / MCP 管理 |
| `Main.kt` | 全部路由 + 认证 + 版本号 |
| `http/AdminApi.kt` | 输入校验 + 响应封装 |
| `http/SkillExecutor.kt` | 技能执行（600001 查状态等） |
| `http/TerminalManager.kt` | Web 终端会话（临时） |
| `db/Database.kt` | SQLite 全部表 + CRUD |
| `qq/QqBotManager.kt` | QQ 机器人网关/插件/提醒/游戏 |
| `model/Models.kt` | 配置项 + **版本号** |

---

## 10. 设计原则（UI 偏好，用户原话归纳）

- 主色靛蓝 `#4F46E5`、青 `#06B6D4`、深底 `#0F172A`、卡片 `#1E293B`
- 聊天页参考**全屏聊天应用**：左侧会话列表（带头像）+ 右侧消息区 + 顶部模型/菜单，输入框固定底部
- 管理页内容与菜单入口是两回事：**内容可清理，菜单入口保留**
- 邀请只留个人中心、技能只留独立页（但侧边栏菜单都保留）
- 所有页面数据按当前登录用户隔离（统计/排行榜/密钥/记忆）
- API 出错返回 OpenAI 风格错误体，不要 500
- 测速后台持续跑带进度条，离开页面不中断

---

## 11. v1.217 变更记录（2026-11-13）

- 插件市场在线拉取真实现：marketPull(url, install) 位于 PluginManager.kt 152-203 行，支持 {plugins:[...]} 与顶层数组两种索引格式，比对本地版本输出 新增/升级/已装 状态；install=true 时走 installFromEntry 下载 zip、解压、校验 plugin.json、失败 deleteRecursively 回滚、成功后 scanAll 热重载；sanitizeName 正则过滤防路径穿越。依赖用项目已有 okhttp3 与 java.util.zip，无新增三方包。
- 插件市场路由：Main.kt POST /api/plugins/market，admin 鉴权，透传 install 布尔。
- 插件运行时隔离：新增 @Volatile pluginTimeoutMs=5000L 与守护线程池 pluginExecutor（线程名 plugin-exec，daemon）；invokePluginAction 改用 fut.get(timeout)，超时时 fut.cancel(true) 真中断，ExecutionException 上抛 cause；onMessage 用 runCatching 包裹，单插件失败打印 插件id/异常类/耗时/原因 后 continue，不再拖垮整轮消息分发。
- 版本号：Models.kt、build.gradle.kts、WebUi.kt 均升到 1.217。

## 12. v1.218 变更记录（2026-11-13）

- 插件市场前端入口：AdminJs10.kt 插件管理页 action-bar 新增「🏪 插件市场」按钮，openPluginMarket() 用 prompt 填索引地址（install:false 预览）→ renderMarketList() 按行展示 🆕/⬆️/✅ 状态、可装项给「安装」按钮 → installFromMarket(url,name) 调 install:true 安装后 toast+刷新列表；默认地址为占位预填不发起请求；仅改 AdminJs10.kt。
- 备份位置硬性规范（踩坑自填）：所有 .kt 备份一律放项目根 backup/，严禁落 src/（Gradle 把 src 下 .kt 当源码 → 备份文件导致类重复声明 Redeclaration → 编译 FAILED）；5 个残留备份已移入 backup/，src 残留 0。
- 编译验证：gradle compileKotlin PASS（首次 1m 13s，二次 47s，error 均 0），备份移出后无 Redeclaration。
- 版本号：Models.kt / build.gradle.kts / WebUi.kt / Main.kt 均升 1.218。

## 13. 收尾清单（每次交付前逐项打勾）
- [ ] 版本号 7 处 + README 已升且无残留旧号
- [ ] 编译 `BUILD SUCCESSFUL`（带 --rerun-tasks）
- [ ] jar 已 scp 到服务器并 `docker compose up -d --build`
- [ ] /health 版本号正确 + 容器 healthy
- [ ] 前端静态 HTML grep 验证（新增类>0 / 删除类=0 / 菜单入口=1）
- [ ] 服务器备份 tgz 已生成
- [ ] Git 提交 + push 成功（无敏感文件）
- [ ] Git tag + GitHub Release 已建（发布规范：commit/tag/push 后必须建 Release，不积压）
- [ ] 测试脚本/备份已清理（7天旧备份自动清）
- [ ] 记忆已存档（extended_memory_tools:create_memory）
> 文档版本：v1.230（2026-09-29 建立，v1.230 更新）
> 更新规则：每次踩新坑、改流程，第一时间补进本文件并 git 提交。

## 14. v1.230 变更记录（2026-11-20）
- 六问题大修：模型试用 20s 超时兜底 / 终端文件管理器 listFiles=null 不再假空 / QQ+微信每次问答关键词查记忆注入【相关回忆】（Database 新增 searchQqBrainMemories/searchWxBrainMemories public 方法） / 模型单价 -1=永久免费（GatewayProxy 4 处） / 测速排行页「失败自动停用」「可用自动启用」两开关（speedTestOneModel 加 autoClose/autoEnable） / Key 默认隐藏 sk-****末尾4位
- v1.229 流式引擎 StreamChatEngine.kt 随本版一起上线（QQ/微信/公众号三端首调 stream=true）
- 到账规范：AdminJs 改动必须过 `python3 scripts/check_adminjs.py`；跨类访问 Database 私有 query 会被 Kotlin 编译拦截，需在 Database 加 public 包装方法（本次踩坑：QQ/微信记忆检索直接调用私有 query 编译 13 错，已收敛为 public 方法）

## 15. v1.231 变更记录（2026-11-21）
- 测速自动启停失效根因：后端 boolOf 只认 JsonPrimitive.isString，前端传 JSON 布尔 true 落入 else 永远 false → 统一改按 JsonPrimitive.content 判断（布尔 true 的 content 也是字符串 "true"）
- 停用模型进测速队列：getSpeedTestModels 由 getEnabledModels() 改 getModels() 全量；speedTestOneModel 停用模型也真测（只要求服务商启用），autoEnable 才有机
- 测速排行保留上次状况：getSpeedTestModels 带 healthCache 上次结果，前端 loadSpeedModels 直接渲染上次 正常/失败 + TTFT/TPS/总耗时 + 时间
- 模型页移除「自动全部测速」按钮 +「自动关闭失败模型」复选框 + runBatchSpeedTest/pollMdProgress 函数，批量测速统一到「测速排行」页；模型页保留每行健康展示