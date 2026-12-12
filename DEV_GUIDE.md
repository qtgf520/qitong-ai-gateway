# 🚀 Android 应用 — 超级开发指南（自教文件）

> ⚡ **最高优先级：** 本文件是 AI 代理开发 Android 应用的**自教指南**，每次迭代必须优先阅读和执行
> **核心规则：优先启动 Debug 编译**（`./gradlew assembleDebug`），快速验证

---

## 📌 开发铁律（每次必读，违反即回滚）

0. **📖 每次开发前先读本文件** — 不跳步，不省略，禁止跳过任何一步
1. **🔢 启动检测：先读版本号，再开干** — 接到任何开发指令，**第一步必须先读 `app/build.gradle.kts` 确认当前 `versionName` 和 `versionCode`**，然后**立即递增**（测试版 `-N` +1，正式版走正式流程）。**禁止等用户提醒才升级版本号，AI自己记住要主动做**
2. **🔥 优先 Debug 编译** — 所有修改先 `assembleDebug` 验证通过才交付
3. **💾 改前先备份单个文件** — 改哪个文件就备份哪个文件（`cp xxx.kt xxx.kt.bak`），**不备份不准改**
4. **🔍 参照备份开发** — 打开备份文件（xxx.kt.bak）参考，修改现有文件（xxx.kt），避免花括号等格式错误
5. **❌ 编译报错时先恢复备份** — 从刚备份的 `.bak` 文件恢复，**绝对禁止从Git拉取**
6. **✅ 编译必须通过** — `BUILD SUCCESSFUL` 才能交付，不通过不交付
7. **🚿 Git提交前清理** — 删 `.bak`、`backup_*`、临时文件，不清不提交
8. **📖 每次改代码前先看本文件** — 严格按流程走，不跳步
9. **⌨️ 改代码优先使用工具编辑** — 用 `edit_file` 工具修改，避免手动替换导致格式错乱
10. **🚫 禁止卸载APP** — 签名不对重新签名，禁止卸载（保持用户数据）
11. **📲 安装使用 Shizuku 权限** — 无 root 权限时用 Shizuku 授权安装
12. **🔒 发布不泄漏本地凭证** — 签名证书(`*.jks`/`*.keystore`)、密码(`storePassword`/`keyPassword`)、构建产物(`*.idsig`/`*.apk`/`*.aab`) 禁止提交Git。`.gitignore` 已含规则，`git add` 前先 `git status` 检查有无敏感文件
13. **📄 每次发布前同步更新README.md和CHANGELOG.md** — 版本号、更新日志、功能描述必须与当前版本一致，改完再提交Git
14. **🏠 双轨Git制 — 测试版提交本地Git，正式版才推远程** — 测试版只 commit 到本地 `.git`，不 `git push`；正式版才 `git push origin` + 打标签 + Release。本地Git作为"测试版存档"，远程Git作为"正式版发布"
15. **🔐 编译前必须设置签名环境变量** — 根据项目实际签名配置设置，**不设不编译**
16. **🔢 每次开发必须升级版本号，严禁重复使用** — 无论测试版还是正式版，**每次修改代码（含修复、新功能、文档调整）都必须先递增 versionCode，versionName 同步递增**（测试版 `-N` 每次 +1，正式版去 `-N`）。**禁止重复使用同一个版本号**（重复会导致覆盖安装不生效、系统判定版本未更新或更新不兼容）。每次 `git commit` 前必须先确认 build.gradle.kts 版本号已递增且未与历史重复
17. **📛 APK 文件名必须统一格式 `AppName-版本号-android.apk`** — 测试版和正式版复制到 sdcard 的 APK 文件名必须统一使用 `AppName-版本号-android.apk` 格式（如 `QiTongGateway-3.18.16-android.apk`、`QiTongGateway-3.18.15-1-android.apk`），**禁止使用 `app-debug.apk` 等无版本号或不同格式的文件名直接安装**，否则 Android 系统会因包签名不一致或文件名差异导致更新不兼容（安装失败或无法覆盖安装）

---

## 1. 版本号规则

### 测试版
```
格式：主版本.次版本.修订号-N  （N是测试序号，每次测试递增）
例如：1.0.0-1 → 1.0.0-2 → 1.0.0-3 ...
```
- **测试版** = 只编译安装本地验证，不发Git远程
- 每次测试 versionCode 递增1，versionName 的 -N 数字递增
- **绝对不能重复使用同一个 -N 号**

### 正式版
```
格式：主版本.次版本.修订号  （去掉 -N）
例如：1.0.0-3 测试通过 → 发布 1.0.0
```
- **正式版** = 编译 + 复制到sdcard + 安装本地 + 推Git + 打标签 + GitHub Release
- 正式发布时 versionCode 保持测试版最后的值，versionName 去掉 -N 后缀

### 示例
| 阶段 | versionName | versionCode | 操作 |
|------|-------------|-------------|------|
| 测试1 | 1.0.0-1 | 1 | 编译安装验证 |
| 测试2 | 1.0.0-2 | 2 | 编译安装验证 |
| 测试3 | 1.0.0-3 | 3 | 编译安装验证 |
| 正式发布 | 1.0.0 | 3 | 编译+安装+Git+Release |

---

## 2. 修改代码（对照备份法）

### 2.1 核心修改流程
```
① 备份要改的文件  →  cp TargetFile.kt TargetFile.kt.bak
② 打开备份文件       →  参考其结构
③ 修改原文件         →  照着备份的逻辑去改
④ 编译验证           →  ./gradlew assembleDebug
⑤ 编译失败？         →  cp TargetFile.kt.bak TargetFile.kt（恢复备份）
⑥ 重新修改再编译
```

### 2.2 对照备份法详解
```
备份文件 TargetFile.kt.bak  ← 打开参考（不改它）
                ↓ 对照
现有文件 TargetFile.kt       ← 实际修改（编译它）
```
- 备份文件是**已知能编译通过的**，打开它看花括号、函数结构
- 照着备份的结构去改现有文件
- 这样就**不会出现花括号错乱、函数被吃**等问题

### 2.3 编译报错时**绝对禁止**的操作
```
❌ git checkout -- xxx.kt         ← 禁止！会丢失本地修改
❌ git restore xxx.kt             ← 禁止！会丢失本地修改
✅ cp xxx.kt.bak xxx.kt          ← 正确！从备份恢复
```
备份文件就是用来兜底的，`.bak` 就是你的安全网。

---

## 3. 编译

```bash
cd /path/to/your/project

# 先设置签名环境变量（必须，根据项目实际配置修改）
# export YOUR_KEY_PASSWORD=xxx
# export YOUR_KEY_ALIAS=xxx
# export YOUR_STORE_PASSWORD=xxx

# Debug 版（测试用，优先）
./gradlew assembleDebug

# Release 版（正式发布用）
./gradlew clean assembleRelease
```

---

## 4. 安装到设备

```bash
# ★★★ 复制到 sdcard（必须带版本号，命名统一为 AppName-版本号-android.apk）★★★
# 例如：QiTongGateway-3.18.16-android.apk（正式版） / QiTongGateway-3.18.15-1-android.apk（测试版）
cp app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/QiTongGateway-版本号-android.apk

# 安装（需先复制到 /data/local/tmp/）
cp /sdcard/Download/QiTongGateway-版本号-android.apk /data/local/tmp/app.apk
chmod 644 /data/local/tmp/app.apk
pm install -r /data/local/tmp/app.apk

# 验证版本
dumpsys package 你的包名 | grep -E 'versionName|versionCode'
```

### ⚠️ vivo/OriginOS 安装确认框自动点击（2026-10-28 实战验证）

> **现象：** `pm install` 在 vivo 设备上会弹出「安全守护」确认页（`com.android.packageinstaller` 的 `PackageInterceptActivity`），若无人手动点确认，`pm install` 会一直卡住直到超时（日志：`Failure [INSTALL_FAILED_ABORTED: User rejected permissions]`）。

**自动点击步骤（用 `Automatic_ui_base` 包）：**
```text
① 触发安装：pm install -r -t /data/local/tmp/xxx.apk（APK 先复制到 /data/local/tmp）
② 等 2~3 秒弹确认框 → get_page_info 确认当前是
   com.android.packageinstaller PackageInterceptActivity（vivo 安全守护页）
③ 先勾选「已了解应用的风险检测结果」复选框：
   click_element → resourceId=com.android.packageinstaller:id/deleted_file_state_cb
④ 再点「继续安装」按钮：
   click_element → resourceId=android:id/button1
⑤ 等 5 秒验证：dumpsys package 包名 | grep -E 'versionName|versionCode'
   能看到即安装成功
⑥ （可选）首次启动弹通知权限框 → 点 permission_allow_button 允许
```
**关键点：**
- **必须先勾选「已了解风险」再点「继续安装」**，顺序不能反
- vivo 安全守护页在大版本升级/未知来源安装时必现，UI 自动化可全自动处理
- 完成后 `pm list packages | grep 包名` 验证双包共存

---

## 5. 验证清单（通用）

- 应用正常启动 → 不闪退
- 核心功能正常 → 界面无错位
- 通知/服务 → 正常显示和运行
- 后台保活 → 关屏不掉线
- 权限 → 按需申请，不滥用
- 安装覆盖 → 旧版本数据不丢失
- 页面切换 → 无卡顿/崩溃

---

## 6. 测试版 vs 正式版（★双轨包名★）

> ⚡ **双轨包名机制（2026-10-28 起强制）：**
> - **正式版**：包名 `com.qtwl.gateway`，flavor = `formal`，应用名「綦桐AI网关」
> - **测试版**：包名 `com.qtwl.gateway.cs`，flavor = `cs`，应用名「綦桐AI网关」（包名带 .cs 区分）
> - **同一 qitong.jks 签名**，两包可**同时安装共存**，互不覆盖，数据互不干扰
> - **编译前必须修改最新版本号**（versionCode 递增 + versionName 同步），严禁重复使用同一版本号
> - flavor 内 versionName：formal = `x.x.x`，cs = `x.x.x-N`（测试序号递增）
> - **编译命令**：测试版 `./gradlew assembleCsDebug`；正式版 `./gradlew assembleFormalDebug`
> - **APK 产物路径**：测试版 `app/build/outputs/apk/cs/debug/app-cs-debug.apk`；正式版 `app/build/outputs/apk/formal/debug/app-formal-debug.apk`
> - **安装**：正式版 `pm install -r`（覆盖正式包）；测试版 `pm install -r`（覆盖测试包，不影响正式版数据）

### 测试模式（AI说"测试"时）
```
① 改版本号 → x.x.x-N（versionCode +1，N必须递增，不能重复）
② 改代码（对照备份法）
③ 设置签名环境变量
④ ./gradlew assembleCsDebug          ← 测试版专用 flavor
⑤ 复制APK到sdcard（带版本号，命名统一：QiTongGateway-x.x.x-N-android.apk）
⑥ 安装到设备（pm install -r，包名 com.qtwl.gateway.cs）
⑦ 验证功能
⑧ 提交本地Git（不 push 远程）
```
**不推远程Git，不打远程标签，不发GitHub Release**

### 正式模式（AI说"发布"时）
```
① 改版本号 → x.x.x（versionCode保持测试版最后值，flavor formal 的 versionName 去 -N）
② 更新CHANGELOG.md（追加新版本日志）
③ 更新README.md（版本号+版本历史表）
④ 设置签名环境变量
⑤ ./gradlew assembleFormalDebug      ← 正式版专用 flavor
⑥ 复制APK到sdcard（带版本号，命名统一：QiTongGateway-x.x.x.apk）
⑦ 安装到设备（pm install -r，包名 com.qtwl.gateway）
⑧ 验证功能
⑨ 清理备份文件（删.bak、backup_*）
⑩ 提交本地Git
⑪ 推远程Git + 打标签 + GitHub Release（APK上传）
```

---

## 7. 推送 Git & 发布

### 7.1 本地Git（测试版用，不碰远程）
测试版禁止推远程，但需要本地存档，方便回滚和比对。
```bash
cd /path/to/your/project

# ⚠️ 先检查有无敏感文件被跟踪
git status

# 清理备份文件
find . -name '*.bak' -delete
find . -name '*.before_py' -delete

# 提交到本地（不 push）
git add -A
git commit -m 'vx.x.x-N - 更新说明'
```

### 7.2 远程Git（正式版用）
正式版才推远程 + 打标签。
```bash
cd /path/to/your/project

# ⚠️ 先检查有无敏感文件被跟踪
git status
# 确认没有 *.jks *.keystore *.idsig *.apk *.aab 等文件再提交

# 清理备份文件
find . -name '*.bak' -delete
find . -name '*.before_py' -delete

# 提交
git add -A
git commit -m 'vx.x.x - 更新说明'
git push

# 打标签
git tag -f vx.x.x
git push origin vx.x.x -f
```

### 7.3 GitHub Release
```bash
GIT_TOKEN=$(git remote -v | head -1 | sed 's/.*用户名://;s/@.*//')
API_URL='https://api.github.com/repos/用户名/仓库名/releases'

# 创建 Release
curl -s -X POST "$API_URL" \
  -H "Authorization: Bearer $GIT_TOKEN" \
  -d '{"tag_name":"vx.x.x","name":"vx.x.x","prerelease":false}'

# 上传 APK（带版本号）
RELEASE_ID=$(curl -s -H "Authorization: Bearer $GIT_TOKEN" \
  "$API_URL/tags/vx.x.x" | python3 -c "import json,sys; print(json.load(sys.stdin)['id'])")

curl -s -X POST \
  "https://uploads.github.com/repos/用户名/仓库名/releases/$RELEASE_ID/assets?name=AppName-vx.x.x.apk" \
  -H "Authorization: Bearer $GIT_TOKEN" \
  -H "Content-Type: application/vnd.android.package-archive" \
  --data-binary @app/build/outputs/apk/debug/app-debug.apk
```

### 7.4 GitCode（AtomGit）双通道发布（2026-11-16 实测启用）

> **GitCode = 国内可直接访问的开源发布区**（AtomGit 为其开放平台品牌）。发布流程与 GitHub 并行，代码 + Release + 附件一起镜像。
> **API Host:** `https://api.atomgit.com/api/v5/`（不是 api.gitcode.com！）
> **鉴权:** `Authorization: Bearer <token>` 或 `PRIVATE-TOKEN: <token>` 均可（access_token query 形式不可用）
> **仓库地址:** 用企业命名空间！如 `qitong-ai-gateway/gateway-1`（不是用户名 qtgf520，用错会 403）

```bash
# 配置 git remote（幂等）
git remote | grep -qx gitcode || git remote add gitcode https://用户名:TOKEN@atomgit.com/企业空间/仓库.git

# 1. 推送分支（强制覆盖，保持与 GitHub 一致）
git push --force gitcode main

# 2. 推送全部 tag
git push --force gitcode --tags

# 3. 创建 Release（必须有 body，空 body 返回 400）
curl -s -X POST "https://api.atomgit.com/api/v5/repos/企业空间/仓库/releases" \
  -H "Authorization: Bearer $GC_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"tag_name":"vx.x.x","name":"vx.x.x","body":"发行说明"}' \
# release_status 可选 pre（预发布）/latest

# 4. 上传附件（两步：拿上传地址 → PUT 到 OBS）
# 4a. 获取上传地址（GET，带 file_name）
curl -s -H "Authorization: Bearer $GC_TOKEN" \
  "https://api.atomgit.com/api/v5/repos/企业空间/仓库/releases/vx.x.x/upload_url?file_name=App-vx.x.x.apk"
# 返回 {"url":"https://file.gitcode.com/...签名URL","headers":{...}}

# 4b. 用返回的 url + headers 发 PUT 请求（Content-Length + OBS 头）
curl -s -X PUT "$UPLOAD_URL" -H "x-obs-meta-project-id: ..." -H "x-obs-acl: private" \
  -H "x-obs-callback: ..." -H "Content-Length: 文件大小" --data-binary @本地.apk
# 返回 success 即成功，随后 release assets 会出现 type=attach 条目

# 5. 核验
git ls-remote gitcode main | awk '{print $1}'  # 与本地 HEAD 比对
curl -s -H "Authorization: Bearer $GC_TOKEN" \
  "https://api.atomgit.com/api/v5/repos/企业空间/仓库/releases/tags/vx.x.x" | python3 -m json.tool
```

> ⚠️ **注意：**
> - 创建 Release 用 POST 后，tag 应已存在（先 push tag 或用 target_commitish 指定）。tag 已存在时 POST 返回 409 Release already exists，属正常（说明已创建过）。
> - 删除附件为 `DELETE /releases/{tag}/attach_files/{file_name}`；删除 release 需先删 tag，release 随 tag 自动清理。
> - GitHub 源 404 的旧资产无法转存（如 v3.7.7 被删的 APK），属预期。
> - 批量迁移可参考：GET /user/repos 拿仓库列表 → 逐个 POST /releases → GET upload_url → PUT 上传。列表接口 per_page 最大 100，注意分页。
>
> 🚨 **镜像仓库锁写坑（2026-11-18 v3.18.37 实测踩坑）：** 若 GitCode 仓库被配置为 **GitHub 拉取镜像**（`repo_remote_mirror` 返回 `mirroring_enabled=true`、`url=https://github.com/...`），则该仓库 **禁止一切写操作**：git push 报 403 `repository is an image repository`、API 建 Release 报 400 同样错误。**处理：** ① 代码/Release 推送以 GitHub 为主，GitCode 镜像会按周期自动从 GitHub 拉取同步（无需也不能手动 push）；② 若需 GitCode 也立即有 Release，只能等镜像同步后由平台侧生成，或联系平台关闭镜像配置；③ 镜像同步有延迟（实测数小时级），GitHub 推完不能立即在 GitCode 看到，属正常。
> 🚨 **GitHub push 直连卡死中转方案（2026-11-18 v3.18.37 实测）：** 本地直连 GitHub 的 git 端点被限时（`git push` 一直 Terminated，但 `api.github.com`/`ls-remote` 正常），用**香港服务器中转**：本地 `git bundle create` → `scp` 到服务器 → 服务器 clone bundle → 配置内嵌 token 的 remote → 服务器 push 到 GitHub（**严禁 set -x/set -v 回显命令行**，token 会泄露）。服务器 clone bundle 后自带 origin，用 `git remote set-url origin` 覆盖。
>
> 🚨 **发布顺序坑（2026-11-16 实测踩坑）：** GitCode/AtomGit 网页 **Releases 按 created_at 降序显示**（后创建的在最前），而 GitHub 按版本新旧排。若批量迁移时创建顺序混乱，网页会乱序（如最早创建的 v3.7.7 反而顶到最前）。**正确姿势：** 迁移时按版本**从旧到新**逐个创建（v3.0.0 先建 → v3.18.36 最后建），这样网页降序显示 = 版本降序 = 与 GitHub 一致。若已建乱：删除全部 release 重建（删 tag 会连带删 release，tag 删前务必 `git rev-parse tag^{commit}` 备份 commit 指针，删完 `git push --force gitcode --tags` 恢复 tag，再按序重建 release + 重传附件）。

---

## 8. 清理旧文件

```bash
# 清理旧APK（保留最新）
cd /sdcard/Download
ls YourAppName*.apk 2>/dev/null | grep -v 'YourAppName-v当前版本.apk' | while read f; do rm -f "$f"; done
```

---

## 9. ⚠️ 终端失联紧急处理（Operit AI 专用）

> **症状：** terminal/shell 所有命令显示 "User cancelled"，重启应用无效，但文件读取正常
> **时间：** 2026-09-07 实战验证

### 根因
**Operit 的终端执行依赖 Android 无障碍服务（Accessibility）**。重启手机后，Operit AI 的无障碍服务不会自动重新启用，导致 terminal 和 super_admin:shell 均无法执行命令（所有命令被静默取消）。

### 快速诊断
```bash
# 尝试 shell 通道（需 Shizuku）
super_admin:shell → "echo shell-ok"
# 若报错 "Current ACCESSIBILITY unavailable: executor unavailable; Accessibility service is not enabled"
# 说明就是无障碍服务未启用
```

### 解决方案
1. 打开 **系统设置 → 无障碍 / 辅助功能（Accessibility）**
2. 找到 **Operit AI**
3. **开启无障碍服务**（Toggle ON）
4. 回到 Operit，terminal 立即恢复

### 恢复后验证
```bash
echo "terminal-ok"
# 输出 terminal-ok 说明已恢复
```

> 💡 **提示：** 重启手机后若 terminal 命令被持续 "User cancelled"，优先检查无障碍服务开关！

---

## 10. 綦桐AI网关 APP 开发错误字典（每次踩坑即登记，症状→根因→解法）

> **用途：** 开发中每遇到一个新错误，修复后立即在此追加一条；下次开发前先扫本字典，避免重复踩坑。
> **登记格式：** 出现版本 | 症状 | 根因 | 解法/预防

### 10.1 界面 / UI 类

| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| v3.18.28→29 | 测试版打开「还是老样子」，用户以为没更新 | 只迁移了功能内核（coagent/AgentGuard），主界面视觉层（液态玻璃导航/HyperOS 设置）没迁 | 迁移朋友源码必须 **代码+界面一起迁**；发布前逐屏核对与朋友版差异（MainScreen diff 659 行） |
| v3.18.30 | 设置页底部导航显示英文「Settings」 | `tr("nav_settings")` 翻译表缺 key，找不到回退显示英文 key | 新界面引用的所有 `tr()` key 必须注册到 TranslationManager（补 nav_settings/clear_brain） |
| v3.18.32 | 添加服务商等按钮「跑最底部」被玻璃导航盖住 | 底部导航悬浮层覆盖内容区 | FAB 加 `navigationBarsPadding + bottom 76dp`；列表底部留白；全面核对各页底部 padding |
| v3.18.33 | 服务商列表不能滑动 | ProviderCard 整卡 `combinedClickable(onClick={})` 抢占触摸、吞掉 LazyColumn 滚动手势 | 不要给列表整卡挂无意义手势监听；排序改卡片右侧 ▲▼ 点击式 |
| v3.18.34 | 服务商/模型列表拉不到底 | 玻璃导航盖住最后一项 | 列表底部留白 96dp；KeyManagement 104dp |
| v3.18.34 | 聊天输入框不跟随键盘 | 缺 imePadding | 输入区加 `Modifier.imePadding()` |
| v3.18.34 | 后台权限文案显示字面 `\n` | 源码里写死双反斜杠 `\\n` 没转义 | 全工程检索 `\\n` 双反斜杠修正 |
| v3.18.36 | Toast 被底部玻璃导航挡住 | Toast 默认 Gravity.BOTTOM 被悬浮层盖住 | Toast 置顶：`Gravity.TOP + y=400dp` |
| v3.18.39 | **大量 emoji 图标消失**（服务商启用灯、数据管理各分组标题、排行榜状态、统计卡片、空状态插图等全变空白） | v3.18.20→v3.18.30 之间做「去 emoji 统一图标」时，把 `Text("🔴")` 之类直接替换成 `Text("")` 空串，而不是替换成 `Icon(AppIcons.get(...))`。全项目遗留 16 处 `Text("")` + 约 130 处 emoji 被抹掉 | ① 全工程搜 `Text("")` / `text = ""`，`grep -c` 应恒为 0；② 恢复时用 Git 老 tag 做「去 emoji 后归一化比对」，只补 emoji、不改任何文案（本次从 v3.18.20 精确找回 131 处）；③ 以后去 emoji 必须同时换成矢量 Icon，不允许留空串 |
| v3.18.39 | **点底部导航「服务商」跳到「模型」**（触碰错位） | `LiquidGlassBottomNav` 落点判定用 `floor(idx + 0.5f)` 四舍五入。第 i 格占据 `[i, i+1)`，右半边 `[i+0.5, i+1)` 被四舍五入判给 i+1 → 每个格子右半区都跳下一格 | 轻点（未拖动）必须用 `downIdx.toInt()`（取所属格），只有拖动才用四舍五入吸附。改完点每格右边缘不再串页 |
| v3.18.39 | **测速排行榜与模型库不同步**：首页开启/删除模型后，排行还是旧的，要重启 APP | `_pipelineStatus` 只在 ViewModel `init` 里从数据库同步一次，之后没有任何监听 | 用 Room 的 `enabledModels` Flow（数据库级响应式）在 ViewModel init 中 `collect`，`update{}` 原子合并：保留已有测速结果，只做「补新 / 删旧 / 改名」。测速归测速，结果不被清 |
| v3.18.39 | **Release APK 装不上（解析包错误），体积 48.9MB 而非 60MB** | AGP 9.0.0 在 linux-aarch64 上 `optimizeXxxResources`（aapt2 optimize）只写 `output-metadata.json`，声明的 `resources-*-optimize.ap_` 不产出 → package 静默丢掉 `AndroidManifest.xml`/`resources.arsc`/`res/`，BUILD SUCCESSFUL 但包里只有 dex+so | `gradle.properties` 加 `android.enableResourceOptimizations=false`。校验标准：`unzip -l xx.apk \| grep -c "AndroidManifest.xml\|resources.arsc"` 必须 = 2，条数应 500 左右（非 142） |


### 10.2 功能被覆盖丢失（朋友源码全量迁移特有）
| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| v3.18.31 | 预测式自动切换没了 | 朋友源码全量拉过来时覆盖自研代码 | 迁移后必须逐项核对自研功能符号（prewarmConnection/Shizuku 心跳/绿灯/手势），**与备份版 grep 对比找回** |
| v3.18.34 | Shizuku 永久挂载消失 | GatewayApplication.onCreate 被朋友版覆盖 | 融合回 Shizuku 初始化 + 本地模型保活心跳（30 秒轮询自愈） |
| v3.18.35 | 通知栏绿灯🟢/流量↑↓丢失 | FGS updateNotification 被朋友版改成 ASCII `[·]` | 恢复 🟢/⚪ 状态灯、↑↓ 箭头、📊当前会话/📈总统计 |

### 10.3 崩溃 / 兼容性

| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| v3.18.36 (安卓15/vivo) | ForegroundServiceDidNotStartInTimeException 崩溃 | onCreate 里 startForeground 抛异常被 catch 后仍把 `notificationInitialized=true`，后续只 notify() 不再调 startForeground → 5 秒超时 | **仅成功才置 true**；`start()` 用 ServiceCompat/ContextCompat；Android 12+ 后台启动限制兜底 |
| v3.18.36 | Android 6/7 打开崩溃 | createNotificationChannel 在 API<26 无此 API | 加 `if (SDK_INT < 26) return` 保护 |
| v3.18.37 | 安卓 7~最新部分机型闪退 | compileOptions Java17 但没开 Core Library Desugaring → java.time/stream 在 API 24/25 `NoSuchMethodError` | 开 `isCoreLibraryDesugaringEnabled=true` + `desugar_jdk_libs`；Android 首次构建注意 |
| v3.18.38 | 网关用着用着掉线/没网，进程被杀重启（11-27/11-28 各一次） | `cleanupExpiredSessions` 遍历 `sessionLastActive`（LinkedHashMap fail-fast）时，Ktor 请求线程在 `updateSessionActivity` 并发写入 → `ConcurrentModificationException`，清理协程未捕获 → DefaultDispatcher 线程 FATAL | 会话容器全换 `ConcurrentHashMap`；遍历前先快照（`entries.map`）；value 为可变 list 的用 `computeIfAbsent` + `synchronized(list)`；整段 `runCatching` 兜底。**规则：任何跨协程/跨线程共享的集合禁用裸 `mutableMapOf/mutableSetOf`** |

### 10.4 后台逻辑

| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| v3.18.37 | 后台测速「只有打开 APP 才跑」 | 测速循环挂在 `ViewModel.viewModelScope`（生命周期绑定 UI） | 后台循环挂**常驻前台服务**的独立作用域（PipelineSpeedRunner）；ViewModel 只做委托 |
| v3.18.40 | **把 `try {` 插进已有 `try/catch` 内部，`finally` 挂到了外层 → 编译报错或异常语义错乱** | 改造主转发链路想加 finally 释放并发名额，但函数外层已有 try/catch，导致内层 try 无 catch 配对、finally 反而归属外层 | ① 加 try/finally 前先 `awk` 打印该函数的 try/catch/finally 骨架确认配对；② 外层已有 try/catch 时**不要新增内层 try**，直接把 finally 加在外层 catch 之后；③ 改完立刻编译，结构错误编译期即暴露 |
| v3.18.40 | **嵌套 data class 调外部类的「成员扩展函数」→ "Outer class of non-inner class cannot be used as receiver"** | 在类内写 `private fun String.xxx()` 成员扩展，被嵌套 `data class Resp` 调用，Kotlin 不允许非 inner 嵌套类拿外部类当接收者 | 工具函数写成**顶层函数**或顶层对象的函数，不要写成类的成员扩展；跨嵌套类型共用时尤其如此 |
| v3.18.40 | **`apply_file` 无法覆盖已存在文件**（写入失败/内容残缺） | 工具语义是「创建」而非「覆盖」 | 整文件重写先 `rm` 再 `create_file`；或改用 `edit_file` 精确替换。重写后回读关键行确认 |
| v3.18.40 | **大批量新建文件后出现乱码/错字**（如 `toMutableSet<龄String>()`、`}` 写成 `}}`） | 长文本一次性写入的字符级输入失误 | ① 每写完大文件 `grep -n` 抽查关键声明行；② 编辑工具的 diff 必须逐行核对，尤其括号数；③ 改完立刻编译 |
| v3.18.41 | **远程 Docker 登录一成功 APP 就闪退** | `@Serializable` 数据类漏写注解：`RemoteSite` 有 `@Serializable` 但登录走 `upsertSite()` → `json.encodeToString(list)` 时运行时抛 `SerializationException`，协程未捕获 → 进程崩 | ① **凡是要被 `json.encodeToString` 的数据类，类型声明上一行必须有 `@Serializable`**，编译期不报错但运行时必崩；② 序列化落盘一律 `runCatching` 包裹；③ Compose 里所有 `scope.launch{}` 涉及 IO/序列化的，统一 `try/catch(Throwable)/finally`，`busy` 在 finally 复位 |
| v3.18.41 | **远程同步提示「提交成功」但远端目录始终是空的（假成功）** | `syncNow()` 丢弃了 `fs.ensureDir()` / `fs.writeFile()` 的 `Boolean` 返回值，建目录与写文件失败都继续往下走，最后无条件 `SyncResult(ok=true)` | **凡返回 Boolean 的 IO 操作必须逐个判 `if (!x) return 失败`**；把「上传」「拉取」拆成独立方法各自报真实结果（含字节数），禁止最后统一写死 ok=true |
| v3.18.41 | **远程服务商/模型开关点了没反应** | 按想象写了不存在的接口：`/api/providers/{id}/toggle`（线上无此端点）、`/api/models/toggle` 传 `providerId+modelId`（线上只认数字 `id`）、`/api/models/sync/{providerId}`（真实为 `/api/providers/{id}/sync`） | **调线上接口前必须去 Docker 源码（docker-qitong-111/src/main/kotlin/.../Main.kt）grep 真实路由**，确认路径 + body 字段名；服务商开关要走 `POST /api/providers` 提交完整字段（只改 isEnabled），否则会把 name/baseUrl 写空 |
| v3.18.42 | **WebView 的 `shouldInterceptRequest` 里改 Compose state 会闪退** | 该方法在 WebView 的**后台线程**回调，而 `mutableStateOf` 必须在主线程写（Compose 快照系统非线程安全） | 在 `shouldInterceptRequest` / `onPageStarted` 等 WebView 回调里只允许用线程安全容器（`AtomicBoolean`/`AtomicInteger`/`@Volatile`），**绝不碰 mutableStateOf**；需要更新 UI 就 `view.post{}` 或换 Atomic 后在 Compose 侧读 |
| v3.18.42 | **WebView 免登录注入：直接 `loadUrl` 再 `evaluateJavascript` 会先闪一下登录框** | SPA 首屏 JS 立刻读 `localStorage`，此时 token 还没写进去 → 判定未登录 → 显示登录页，随后注入再刷新才进得去，用户看到两次跳转 | 用 `shouldInterceptRequest` 拦**首个主文档 GET（isForMainFrame 且非静态资源）**，返回一个极小的引导页 `localStorage.setItem(...); location.replace('/')`，先写凭证再跳真实首页，只有一次加载；同时保留 onPageFinished 的 token 检查作为兜底 |
| v3.18.43 | **点「打开管理」页面一直爆闪**（WebView 页反复重建，根本用不了） | ① `AndroidView` 的 `factory` 里写了 `webView = this` 给 Compose state 赋值 → 写 state 触发重组 → AndroidView 重新执行 factory → 反复重建 WebView；② `onPageFinished` 的兜底 `reload()` 没有次数上限，任何一次 token 判定不一致就无限 reload；③ `shouldInterceptRequest` 拦主文档与真实页面导航互相干扰（v3.18.42 的拦截方案本身就是抖源） | ① **`AndroidView` 的 `factory`/`update` 里绝不写 Compose state**，需要跨重组持有 View 用普通 holder 类（`class WvHolder { var wv: WebView? = null }` + `remember(id){ WvHolder() }`），`update = { }` 留空；② reload 必须限次（`AtomicInteger.compareAndSet(0,1)`，最多 1 次）+ `injectedOnce` 二次保险；③ 免登录改用 `loadDataWithBaseURL(本站origin, 引导页)` 单次导航，彻底删掉 `shouldInterceptRequest` |
| v3.18.43 | **WebView 页进度条一出现/消失就闪一下** | `Column` 里写 `if (progress in 1..99) { LinearProgressIndicator() }` 是**条件插入 slot**，进度条增删会改变 Column 的 slot 结构，Compose 可能把后面的 `AndroidView` 当新节点重建 → WebView 重建 → 重新导航 | 进度条必须占**恒定 slot**：外层套 `Box(Modifier.height(if(...) 4.dp else 0.dp))`，内部再 `if` 画进度条；AndroidView 永远复用同一节点 |
| v3.18.43 | **WebView 页退出后内存泄漏 / 再进来重复加载** | `AndroidView` 没有释放钩子，离开页面后 WebView 及页面 JS 定时器仍在跑 | `DisposableEffect(site.id) { onDispose { stopLoading(); loadUrl("about:blank"); removeAllViews(); destroy() } }`，并把 holder 里的引用置 null |
| v3.18.44 | **WebView 页面内容一直闪（只有网页那块闪、顶栏不闪）** | 进度条与 WebView **同列**放在 `Column` 里、高度随 progress 在 4dp↔0dp 切换。线上管理页有几个 setInterval 轮询（1s/4s/8s），每个 XHR 都让 `onProgressChanged` 在 99↔100 横跳 → 进度条高度反复切换 → **WebView 可用高度反复重新测量** → 页面反复 relayout/repaint = 一直闪 | ① 进度条必须做成 **overlay**（WebView 铺满 Box，进度条 `align(TopCenter)` + 恒定 `height(3.dp)` 叠在上层），**绝不与 WebView 同列参与测量**；② WebView 抽成独立 skippable 子组件，回调 lambda 用 `remember` 稳定化（否则每次重组新建对象导致子组件白白重组）；③ 进度允许写 0..100，若限制到 99 会导致进度条卡在 99 永不消失。**判据：只有局部区域闪、其余区域正常 → 先怀疑该区域尺寸被反复重测，不是 Compose 重建** |
| v3.18.45 | **WebView 放 Compose 里怎么优化都会闪（连续三版没修掉）** | **真根因是宿主环境，不是 WebView 自身**。`MainScreen.kt` 层级：`Box(Modifier.layerBackdrop(glassBackdrop))` → `AnimatedContent(转场动画)` → `RemoteSitesScreen(列表)` → `RemoteWebAdminScreen(WebView)`，旁边还有 `LiquidGlassBottomNav`(悬浮玻璃胶囊)。`layerBackdrop` 为了让毛玻璃模糊正确必须**逐帧采样并重绘下层内容**，把 WebView 拖进每帧重绘循环；兄弟节点（列表/胶囊）任何重组又让 Compose 重新测量定位 WebView → 画面持续抖动 | **WebView 绝不能放在带 `layerBackdrop`/毛玻璃/动画容器的 Compose 子树里**。正解：整页搬进**纯原生 `android.app.Dialog`**（独立 Window + 独立 View 层级，顶栏/进度条/WebView 全部原生 View 手搭，Compose 只留一个 `DisposableEffect` 管开关）+ **双保险**：Dialog 显示时把 `activity.window.decorView.findViewById<ViewGroup>(android.R.id.content).getChildAt(0).visibility = View.INVISIBLE`（Window 叠加只保证盖住，不保证底层停止绘制；INVISIBLE 才真正跳过 draw pass），退出时恢复。**排查顺序：先查宿主层级里有没有毛玻璃/模糊/Backdrop 层，再谈其他** |
| v3.18.46 | **FTP 同步全线不可用（连上了但上传/下载/列表全失败）** | 手写 FTP 协议实现三处致命时序错误：①`open()` 里先发过一次 `PASV`，`dataSocket()` 里又发一次 → 首个数据连接被丢弃，服务端留有未完成事务，后续命令全部错位；②`cmd()` 多行解析写成 `if (l.length >= 4 && l[3] == ' ') break`，对单行响应（`220 Welcome`，第4字符是 `W`）**永不 break**，会把下一条命令的响应当成本条一起读掉 → 协议流从此彻底错位；③`writeFile()` 先建数据连接再发 `STOR` 且用 `cmd()` 等 `150`，而 150 已被②吞掉 → 卡死或误判失败 | **FTP 必须严格按 RFC 959**：①`open()` 只做连接+登录，**绝不预发 PASV**；②响应解析必须先看第 4 个字符是不是 `-` 才决定是否继续读多行（结束条件是「同码 + 空格」）；③数据传输顺序固定为「PASV 拿地址 → 连数据 socket → 发 STOR/RETR 拿 150 → 传数据 → 关数据流 → 等 226」；④`PASV` 返回内网 IP 时必须回落到控制连接的对端地址（`ctrl.inetAddress.hostAddress`），否则云主机/NAT 场景必挂；⑤控制流统一 `ISO_8859_1` 编码（FTP 协议标准），别用 UTF-8 |
| v3.18.46 | **SFTP/WebDAV 明明能连上却被报「连接失败」** | SFTP `test()` 在 `basePath` 目录不存在时直接返回「远端路径不可用」，把「目录没建」误判成「连不上」；WebDAV `test()` 用 `GET` 探目录，多数服务端对目录 GET 返回 `405 Method Not Allowed` → 被误判失败 | 连通性测试只判断「能不能通信 + 认证是否通过」，**不能把业务层面的「路径不存在」当成连接失败**。SFTP 改为逐级 `mkdir` 后判定；WebDAV 改用标准的 `PROPFIND Depth:0`，并把 `405` 视为「目录存在」放行（有些服务端不支持 PROPFIND） |

### 10.5 版本 / 发布 / Git

| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| 多版 | GitHub/GitCode README 停在旧版本 | 发版只更新 CHANGELOG，README 头部版本号+历史表遗漏 | 每次发布闭环必须同步：README 最新版本号 + 历史表 + CHANGELOG + DEV_GUIDE |
| v3.18.32 | Release 上传 URL 用了 `REPLACE_ID` 占位符 | 脚本变量没替换成真实 release id | 上传前确认 URL 是真实 id（grep 校验） |
| 2026-11-16 | GitCode API 全挂（401/404/APIG.0101） | 用错 API Host（api.gitcode.com） | 正确 Host：`api.atomgit.com/api/v5/`；鉴权用 Authorization Bearer/PRIVATE-TOKEN |
| 2026-11-16 | GitCode Release 顺序乱（最新版沉底） | GitCode 网页按 created_at 降序，批量创建顺序与版本号无关 | 按版本**从旧到新**创建（v3.0.0 先建 → 最新最后建） |
| v3.18.37 | GitCode push 403 / 建 Release 400「image repository」 | 仓库被配置成 GitHub 拉取镜像（只读） | 项目推 GitHub 即可，GitCode 镜像周期自动同步；无 API 可解除，勿反复尝试 |
| v3.18.37 | GitHub push 一直 Terminated（直连被限） | github.com git 端点被限，但 api.github.com 正常 | 香港服务器中转：git bundle → scp → 服务器 push（严禁 set -x 回显 token） |
| v3.18.38 | 编译成功但 APK 签名是 `CN=Android Debug`，与历史包不同 → 覆盖安装失败/数据丢失 | 编译时未 export `QITONG_STORE_PASSWORD/QITONG_KEY_ALIAS/QITONG_KEY_PASSWORD`，`signingConfigs` 里 `releaseStorePassword.isPresent` 为 false → 走默认 debug 签名 | **每次编译前必须先 export 三个签名环境变量**（DEV_GUIDE 第3节铁律15）；出包后 `apksigner verify --print-certs` 校验证书 DN 必须是 `C=CN` 且 SHA-256 = `C3:F6:...:E4:3F`（qitong） |

### 10.6 安全事故

| 版本 | 症状 | 根因 | 解法 / 预防 |
|---|---|---|---|
| v1.174(Docker) | push 日志明文打印 GitHub Token | `set -x/set -v` 回显了含 token 的命令 | 服务器中转 push 严禁 set -x/set -v；输出/文档不贴完整 remote URL（截掉 token） |

### ⚠️ 登记提醒
- **开发前**：扫一遍本节，确认改动不触碰已知坑。
- **出错后**：修复完毕立即补一条（含版本号），不让错误重复发生。
- 环境类经验（Haven/proot、sdcard 慢文件系统等）另记在记忆库，不属于本节。

---

> **文档版本:** v3 — 通用版（第9节：终端失联紧急处理 + 第4节：vivo安装确认框自动点击 + 第6节：双轨包名机制 + 第10节：APP开发错误字典）
> **适用于:** 任何 Android 应用的 AI 辅助开发
> **通用化说明:** 本指南去除了特定项目引用，所有项目名/路径/包名/证书名均为占位符，使用时替换为实际值即可