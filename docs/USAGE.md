# Xenon 用户手册

本手册面向 Xenon 3.0，按功能给出操作路径与预期结果，方便上手与排错。

## 1. 安装 Xenon

### 1.1 发行版与便携包

1. Windows 用户可直接运行单文件 `Xenon.exe`，或解压 `Xenon-portable-<版本>.zip`；macOS / Linux 用户使用 Java 17+ 运行 `java -jar Xenon-<版本>.jar`；
2. 首次启动会自动创建默认数据目录：
   - Windows：`%APPDATA%\Xenon`
   - Linux：`~/.xenon`（或 `$XDG_DATA_HOME/Xenon`）
   - macOS：`~/Library/Application Support/Xenon`

### 1.2 系统包（msi / dmg / deb / app-image）

`./gradlew -g .gradle-user-home :Xenon:packageAll` 在对应系统上产出安装包（Windows 为 `msi` 与单文件 `exe`，macOS 为 `dmg`，Linux 为 `deb` 与 `app-image` 目录）；安装后行为与便携版一致，所有用户数据仍写入上述配置目录。Linux 环境下另支持自动生成 `.desktop` 快捷方式及 `.AppImage` 运行时自更新替换。

### 1.3 便携数据模式（数据随程序）

适合放在 U 盘或移动硬盘：

1. 设置 → 下载 → 「缓存目录」选择 **便携模式（数据保存在 Xenon.jar 同目录）**；
2. 设置页会在启动器目录写入 `Xenon.portable` 标记，并在其旁边创建 `XenonData/`；
3. **重启 Xenon** 后生效：实例、存档、Java、缓存等全部改存 `XenonData/`；
4. 想改回默认目录：删除 `Xenon.portable` 标记并重启，数据会回到 `%APPDATA%\Xenon`。

> 安装包版本不提供该选项（程序目录由安装器管理）。

校验：重启后设置页显示的目录应为 `<程序目录>\XenonData`。

## 2. 网络与下载设置

设置 → 下载：

- **GitHub 账号（可选）**：粘贴个人访问令牌后点「验证」，可把 GitHub API 限额从每小时 60 次提升到 5000 次，避免版本列表、Mod 索引因限流加载失败。令牌只用于直连 `api.github.com` 的请求，不会发给任何镜像站。
- **GitHub CLI 认证（默认开启）**：本机安装并登录 `gh` 后，Xenon 会自动调用它获取凭证；手填 token 优先于 `gh`。`gh` 凭证只保留在内存中，不会写入配置文件。状态行会显示当前来源（手填 token / `gh` CLI 账号 / 匿名）与限流情况；未安装或未登录时会提示先执行 `gh auth login`。
- **缓存目录 / 下载线程数 / 代理**：按需调整。

下载过程中的行为：

- **断点续传**：中断（网络失败、关闭启动器）后重新下载会从已下载的字节继续；
- **暂停 / 继续**：下载进度对话框里有「暂停」按钮，暂停时不会占用带宽，继续后从原位置接续；
- **取消即清理**：点「取消」会停止下载并删除临时文件；
- **进度与诊断**：进度条实时显示传输速率与预计剩余时间，任务列表支持展开/折叠详细诊断信息；
- **镜像自动回退**：优先使用 MDTBBS 文件站与国内镜像，不可用时自动切换，全程无需手动干预。

校验：暂停后进度条不再增长；继续或重启后重新下载时进度从上次位置开始。

## 3. 安装一个 Mindustry 变体

1. 侧栏点 `Install Mindustry`；
2. **第 1 步 — 变体**：Vanilla / Bleeding-Edge / MindustryX / CN-ARC / Foo Client；
3. **第 2 步 — 版本**：版本列表按时代（V4/V5/V6/V7/V8）与 Java 需求标注，已安装的版本显示「已安装」角标；支持查看 Release 说明、在浏览器中打开对应 Release 页面及下载附加 Release 附件；旧版本选中时会提示“不支持现代 Mod 与多人协议”。断网且无缓存时会显示内置离线快照；
4. **第 3 步 — 命名 / 隔离**：
   - 版本 id（默认 `<变体>-<build>`）；只接受字母/数字/`._-`；
   - 数据目录策略：
     - **Isolated（推荐）**：保存在 `<config>/versions/<id>/.data/`；
     - **Global**：与官方 Mindustry 数据目录共享；
     - **Custom**：填写绝对路径；
   - **BE 强制隔离与共享目录守卫**：Bleeding-Edge（BE）版本默认强制使用独立数据目录（禁用 Global 选项），防止测试版写坏正式版存档；不支持 `MINDUSTRY_DATA_DIR` 的旧构建会提示无法隔离并提醒备份；使用共享数据目录跨版本升降级启动时，启动器会先弹出风险确认对话框；
   - 勾选「从现有实例复制数据」可把已有实例的存档、Mod、蓝图、地图和游玩统计复制进新实例；
5. **第 4 步 — 预装 Mod**（可选）：选择若干社区 Mod 一同安装；点 `Skip` 或 `Install selected`；
6. 完成后侧栏 `Mindustry Versions` 出现新条目，点 `Launch` 启动。实例正在执行原地更新或切换版本时会自动加更新锁，阻止并发启动或重复更新。

校验：新实例能在多实例间独立启停，互不覆盖存档与 Mod。

## 4. 导入本地 jar

1. 侧栏点 `Import Mindustry jar`；
2. FileChooser 选 `.jar`；
3. 输入 id；
4. Xenon 会直接读取 JAR 内的 `version.properties` 与 `Main-Class` 并执行 JAR 完整性校验，识别版本号、构建类型与 Java 需求，保存到 `<config>/versions/<id>/<id>.jar` 后即可启动。

## 5. Mod 管理

侧栏 → `Mindustry Versions` 选实例 → 「Mod 管理」页：

- 已装 Mod：启用/禁用（重命名 `.disabled` 后缀，同时写入游戏设置）、删除；支持安全无 Mod 启动（通过 `-Dmindustry.mods.skip=true` 临时跳过全部 Mod，便于排查崩溃）；
- **批量操作**：每行左侧有复选框，点击行可普通单选、Shift 连选、Ctrl 切换，工具栏提供「全选 / 清除」与「启用 / 禁用 / 删除」；删除会二次确认并尽量移入回收站，一次批量只写一次 `settings.bin`；
- **拖拽导入**：把 `.jar` / `.zip` / `.msav` / `.msch` 文件或文件夹直接拖入窗口即可触发导入对话框，自动识别资源类型并选择目标实例；文件夹会递归查找（跳过隐藏目录与 macOS `__MACOSX/` 残余项），逐个安装，失败项汇总显示而不中断其余文件；
- **列表分页**：Mod、地图、存档与蓝图四类资源列表均提供统一分页栏（每页 50 条），支持上一页、下一页、跳页与一键回到顶部；
- 社区索引：从 `Anuken/mindustry-mods` 拉取，按所选实例显示「安装 / 更新 / 已安装」角标；"Install" 走 GitHub Release 并优先挑选桌面端 JAR 资产（过滤 javadoc/sources/校验和文件）；安装文件沿用 Release 资源名（如 `LogicSugar-v5.7.0.jar`），同一 Mod 的新版本会替换旧文件，不再并排堆叠两个同名内部 Mod；
- 缺少 `mod.hjson`/`mod.json` 的压缩包会自动拆包：包内只有一个 `.jar`/`.zip` 时（例如 `Mod.zip` 包着 `Mod.jar` 的发布包）会解出内层并安装；包内没有描述符且为多文件时仍会识别为「无法识别」列在列表末尾并给出原因，安装时也会直接报错而不是丢进 `mods/`；
- GitHub 直装：输入 `owner/repo`；
- 缺失依赖时弹「自动补齐」对话框；`minGameVersion > 当前 build` 会高亮警告。

删除说明：Mod、存档、蓝图、地图以及整个实例都优先移入系统回收站，误删可从回收站找回。

## 6. 游戏内设置编辑（settings.bin）

侧栏 → `Mindustry Versions` 选实例 → 「游戏内设置」页：

- 以表格列出 `settings.bin` 的全部条目，按**原始类型**编辑：布尔用复选框，整数 / 长整数 / 浮点数带输入校验，字符串直接编辑，二进制字段只读（悬停显示十六进制）；
- **单项覆盖全局与高级设置帮助**：每条设置提供「覆盖全局」复选列，可按需控制该项是否覆盖全局设置；13 项常用高级设置（`fpscap`、`vsync`、`uiscale`、`multithreading`、`antialias`、`lighting`、`bloom`、`pixelate`、`autosave`、`autosaveSpacing`、`maxLogLength`、`locale`、`fullscreen`）旁附带 `?` 行内帮助说明；
- 顶部搜索框可按键名或值过滤；`name` / `uuid` / `name-forced` 以及 `mod-*-enabled` 由启动器或 Mod 列表写入，会标出「由启动器管理」，仍可手动修改；
- **保存**：只提交改动的键；保存前自动生成 `settings-backups/settings-<时间戳>.bin` 备份，保留最近 10 份。可随时「打开备份目录」，「恢复最近备份」会先备份当前文件再恢复；
- **运行中限制**：实例正在运行时禁止保存与恢复，避免游戏退出时覆盖你的修改；游戏退出后重新进入本页即可看到游戏写回的变化；
- 若 `settings.bin` 解析失败，本页整页只读并给出原因，可用「恢复最近备份」自救，不会把未知数据覆盖成空表；
- 选择「存档档案」启动时，本页编辑的是解压出的运行时目录；该目录由档案生成，档案更新后会重建。

本页不新增 / 删除条目，也不接管启动器自身的昵称 / UUID 写入。

## 7. 存档与云存档

侧栏 → `Mindustry Versions` 选实例 → 「存档」页：

- 列表显示 `mapName` / `build` / `wave` / 修改时间，并支持分页浏览；解析 `.msav` 时对截断或越界数据做安全防护；
- **Backup** → 在 `saves/backups/<base>-<时间戳>.msav` 生成备份；
- **Export ZIP** → 导出为单文件 zip；
- **Delete** → 移入系统回收站；
- 选择某个存档归档启动时，日志与崩溃报告也会跟随该数据目录。

登录 MDTBBS 后还提供**云存档**：云端槽位与历史快照、上传、一键恢复（恢复前自动备份本地文件）、固定重要版本并显示额度。

冲突处理不会自动选边：检查结果提供「用云端覆盖本地（先备份）」「覆盖云端（先下载云端副本）」「保留两份（云端冲突副本）」三种显式选择；服务端返回的 `SAVE_CONFLICT` 也会提示建议策略。

云存档对话框顶部可切换**整实例归档**模式：把 `saves/`、`maps/`、`schematics/`、`settings.bin` 与 Mod 清单打成一个包。官方索引可找到的 Mod 只记录清单不打包，私有 Mod 在预算内打包，恢复后自动从公共索引补齐缺失 Mod。自动同步是**按实例 opt-in**，启动前拉取、退出后上传，冲突时只提示不覆盖；共享数据目录的实例禁用整实例模式。

整实例归档支持**文件级差量（manifest 快照）**：上传时只传云端缺失的文件，恢复时只下载缺失或哈希不一致的文件。服务端未开启差量、超出文件数/大小限制、配额不足或拒绝清单时，会在同一次上传中自动回退为整包 zip，不会截断内容。差量快照在「单存档」历史里会标注为差量，需在整实例归档页或 MDTBBS 网页端恢复；遇到 409 快照格式不匹配时，对话框会提示升级 Xenon 或改用网页端，不会删除任何本地文件。设置系统属性 `-Dxenon.cloud.delta=false` 可停止产生新的差量快照。

删除的实例与存档归档会进入本地回收站（`<root>/.trash`），可在实例页工具栏的「回收站」中恢复或永久删除。

## 8. 蓝图

侧栏 → `Mindustry Versions` 选实例 → 「蓝图」页：

1. **Import .msch**：FileChooser 选 `.msch`（解析时校验合法尺寸，拦截异常蓝图）；
2. **Import (paste base64)**：粘贴游戏内复制的分享代码；
3. 选中条目后可 **Copy as base64** / **Export .msch** / **Delete**；列表支持分页与离线缩略图预览。

## 9. 地图与资源

- 本地地图：实例「地图」页支持分页查看本地地图，并提供**地图资源概览**（结合已启用 Mod 的自定义资源层，统计地表/墙体矿物、属性地板、可建造面积、液体/可开采地板、核心格数与有效尺寸）；
- 在线地图：侧栏下载页的「地图」可浏览并安装 [mindustry.top](https://mindustry.top) 上的地图；
- 资源：下载页的「资源」可搜索 MDTBBS 上的蓝图与地图，预览后一键安装到指定实例，也可以把本地蓝图或地图提交审核。

## 10. 联机

侧栏「联机」页包含三种方式，可按场景选用。

### 10.1 公共服务器

- 列表来自官方 Mindustry 服务器目录（自动走镜像、失败时读缓存）；
- 「复制地址」复制 `host:port`；「启动游戏」会先复制地址再启动选定实例，随后在游戏「加入服务器」中粘贴即可。

### 10.2 MDTBBS 联机（官方中继）

需要先登录 MDTBBS（社区页登录即可）。MDTBBS 联机基于 1.7.0 核心会话/审批契约并支持 1.8.0 大厅准入字段（`joinable`、`blocked_reason`、`can_request_join`），将「谁能看到房间」与「谁能加入」拆成两个正交选项，建房时分别选择：

- **可见范围**：仅自己 / 好友 / 所有人；
- **加入权限**：仅受邀者 / 我的好友 / 所有人；
- **需要房主批准**：独立开关（仅受邀者模式没有申请路径，会自动关闭）；
- 快捷「创建加入码房间」= `private + public`，房间码只在加入权限为“所有人”时签发。

1. **房主**：点「创建房间」，再在游戏内正常选择「多人游戏 → 主持游戏」。房主可以先建房、8 秒内再启动游戏，客人的 TCP 连接会自动重试；
2. **客人**：可直接从「公开房间」大厅加入，或输入 10 位加入码/会话 id；需要批准的房间会先发送申请，房主在「加入申请」列表批准后客人自动加入；
3. 客人等待状态变为「中继已连接」后，房间会出现在游戏的**局域网列表**里，直接选择即可；若未出现，仍可点「复制地址」把 `127.0.0.1:<端口>` 粘贴到「加入服务器」。

说明：

- 每个账号同一时间只允许一个活跃房间：上次异常退出或另一台设备遗留的会话会让建房返回 `SESSION_ALREADY_ACTIVE`，Xenon 会先结束遗留房间并自动重试一次；仍失败时显示旧会话 id 并提供「重试」按钮。房主心跳超时后服务端约 60 秒关闭遗留房间。
- 公开房间的按钮直接读取服务端的 `joinable` / `can_request_join`；不可加入时显示 `blocked_reason` 的中文原因（已在该账号的其他房间、隐私限制、房间已满、仅好友、仅接受申请等），不再由客户端猜测。
- 房主的「加入申请」列表以服务端快照为准，实时事件只作为刷新信号；断线重连、审批面板刷新或心跳周期都会重新拉取，漏收事件不会永久丢申请。
- 数据经 MDTBBS 官方中继转发，双方无需公网 IP；凭证自动续期；
- 房主也可以在房间内点「邀请好友」，从好友列表直接发出邀请；对话框还能按用户名搜索非好友并邀请，是否成功由服务端的隐私/好友策略与邀请上限决定；好友列表的「加入 / 申请加入」按钮遵循服务端 `actions` 结果；
- 达到邀请或在线连接上限时会提示等待过期或关闭多余连接，而不是笼统报错；
- 从 MDTBBS 网页或好友面板发起的邀请会通过 `xenon://join?intent=` 链接唤起启动器，确认后自动加入；
- 「设为默认联机启动器」会把已注册的 Xenon 客户端写为 MDTBBS 的默认加入目标；
- 遇到「中继拒绝了联机凭证」时，先点「离开房间」，再重新创建房间（凭证为一次性）。

实时事件通过一次性 ticket → `/realtime/v1` WebSocket 接收，断线会自动重连并从最后游标恢复；`resume_failed` 时会重新拉取会话快照。服务端 `capabilities.limits` 会收敛建房人数、大厅分页与邀请上限；在线连接数超限时会给出提示。

### 10.3 EasyTier P2P 房间（六位房号）

无需登录 MDTBBS 的备用方案：

1. 第一次使用会提示下载 EasyTier（约 20 MB）；
2. 房主点「随机房号」或输入六位房号 →「启动联机」；
3. 双方填写相同房号并启动联机，等待成员列表出现对方；
4. 房主在游戏内「主持游戏」，客人用「复制主机地址」得到的 `虚拟IP:6567` 加入。

> Windows 下 EasyTier 需要管理员权限创建虚拟网卡；启动失败时界面会提示以管理员身份重启 Xenon。

## 11. 实例工具

「实例」页（选中某个实例后）提供：

- **安全无 Mod 启动**：可一键开启纯净/无 Mod 模式（`-Dmindustry.mods.skip=true`），用于快速判断崩溃是否由 Mod 引起；
- **原地更新与更新锁**：更新前展示检查清单（自动备份、更新锁状态及同分支/跨分支兼容提示），更新期间锁定实例防止并发启动；
- **健康检查**：显示实例信息、游玩时长、兼容性问题，以及**推荐内存**——自动值会结合已启用 Mod 的体积计算（显式 `-Xmx` 优先）；
- **迁移数据**：从其他实例复制存档、Mod、蓝图、地图、`settings.bin` 与游玩统计，可选择是否覆盖同名文件；
- **导出 .xenon**：把整个实例打包，便于迁移或分享；
- **日志与崩溃诊断**：每次启动的进程输出单独保存在实例目录 `logs/`（保留最近 10 份），游戏自身日志缺失时也能查看报错；崩溃分析器内置 13 条规则自动诊断常见原因（如 Java 模块访问、显存/图集超限、Mod 缺依赖/版本不兼容/损坏、JAR 截断、存档不兼容、音频/OpenGL/原生崩溃、OOM 等），高亮可疑 Mod、生成 Issue 模板，并支持将崩溃日志文件直接拖出到桌面或聊天窗口。

### 11.1 Mod 开发

实例页新增「开发」页：

1. 填写工程目录、构建命令（默认 `gradlew build` / `./gradlew build`）与产物 glob（默认 `build/libs/*.jar`）；
2. 「构建并部署」会流式显示构建日志，取最新产物安装到实例 `mods/`（同 internal name 的旧包会被替换）；
3. 勾选「工程文件变化时自动重建」后，保存源码会经 1.5 秒防抖触发一次重建；构建期间的新改动只排队一次；
4. 勾选「构建成功后重启游戏」会结束当前进程并重新启动，开发重启不会触发云同步、自动备份或异常退出弹窗。

### 11.2 实例分组与批量操作

实例页工具栏「实例分组」可设置单层分组名，留空清除。游戏列表搜索框支持 `group:<名称>` 只显示该分组的 Mindustry 实例（空值显示未分组实例）。在游戏列表支持按 Ctrl / Shift 多选实例，一键执行**批量分组**或**批量删除**（带二次确认）。

### 11.3 命令行与深链

无窗口 CLI 在 JavaFX 启动前执行：

```text
xenon --help
xenon --version
xenon --list
xenon --list-backups <instance>
xenon --launch <instance>
xenon --export <instance> <out.zip> [--keep-personal]
xenon --get download.source
xenon --set download.speed 2048
xenon --import <jar> [--as <id>] [--name <显示名>] [--variant <variant>]
xenon --delete-version <instance> --yes
xenon --delete-backup <instance> [备份文件名或时间戳] --yes
xenon --restore-backup <instance> [备份文件名或时间戳] --yes
xenon --check-updates [--variant <variant>]
```

实例参数可以是实例 id 或显示名；匹配忽略大小写、连续/全角空格与可选的 `v` 前缀，所以 `V146`、`v 146`、`Mindustry 146`、`Mindustry v146` 都能找到同一个实例。含空格的名称要按 shell 规则加引号。

`--export` 默认执行脱敏导出（移除个人身份、服务器收藏与封禁名单），添加 `--keep-personal` 可原样保留个人数据以便换机迁移。

`--list-backups` 按时间倒序输出「槽名、时间戳、字节数、文件名」。`--delete-backup` / `--restore-backup` 省略备份参数时选择最新一份；也可以给完整文件名或时间戳片段，片段命中多份时会报错并列出候选，不会自行挑一个。`--restore-backup` 会先把当前同名槽备份到 `saves/backups/`，再覆盖目标，失败时保留这份保护副本并返回 9。

`--import` 的 `--as` 省略时会根据 jar 文件名生成一个不冲突的 id；显式 id 已存在时不覆盖，返回 8。`--variant` 接受 `vanilla`、`be`、`mindustryx`、`cn-arc`、`foo`、`custom`。

`--check-updates` 默认检查已安装实例涉及的所有变体；`--variant` 可只查一个。输出远端最新 build 与本地最高 build。

破坏性命令（`--delete-*`、`--restore-backup`）必须带 `--yes`，缺省返回 2 且不落盘；`--yes` 可以放在命令行的任意位置。会改数据的命令（`--set`、`--import`、`--restore-backup`、`--delete-*`）在启动器运行时返回 6，避免运行中的启动器稍后回写 `xenon.json` 覆盖 CLI 的修改。

退出码：

| 码 | 含义 |
| --- | --- |
| 0 | 成功 |
| 1 | 命令失败 |
| 2 | 用法错误或未知设置键 |
| 3 | 实例或备份不存在 |
| 5 | 导出失败 |
| 6 | 启动器正在运行，拒绝改写 |
| 7 | 删除失败 |
| 8 | 导入失败（同 id 不覆盖） |
| 9 | 恢复失败（当前存档未被替换） |
| 10 | `--check-updates` 发现新版本 |
| 11 | `--check-updates` 的所有变体源都不可达 |

`--launch` 不套用上表：它等待游戏进程结束并透传游戏自己的退出码。

`--set` 只接受 `download.source`、`download.speed`、`github.token` 三个白名单键，未知键退出码为 2。`download.source` 的取值为 `PREFER_DOMESTIC`、`PREFER_OFFICIAL`、`DOMESTIC_ONLY`、`OFFICIAL_ONLY`。实例页工具栏「导出启动脚本」会生成包含 Java、JVM 参数、数据目录与工作目录的 `.bat`/`.sh` 脚本。

深链支持 `xenon://join?intent=`、`xenon://launch?instance=`（启动前确认）与 `xenon://open?instance=`（仅导航）。CLI 命令不受单实例转发影响，会在独立进程中执行。

## 12. 服务端管理

侧栏「服务器」：

- 创建实例 → 选 server jar → 自动生成 `<config>/servers/<sid>/server.json`；
- 启动 → 实时控制台（INFO / WARN / ERR 分色）+ stdin 命令通道；
- 自动重启：进程异常退出且勾选 `autoRestart` 时按配置重试；
- `ServerConfigManager` 编辑 `config/config.json` 后自动 `reload-config`；
- 端口占用检测（`PortChecker.isPortFree(int)`）；服务端地图池与 Mod 同步。

## 13. ScriptAgent

服务端实例的 ScriptAgent 页：

1. 一键安装：从 `way-zer/ScriptAgent4Mindustry` 拉取 release，jar 进 `.data/mods/`，scripts 解压到 `.data/config/scripts/`；
2. kts 模块列表：复选启用/禁用，写盘后立即生效；
3. 快捷按钮 `sa scan` / `sa load <module>` / `sa hotReload <module>` 经 stdin 发出。

首次启动 server 后 kts 编译可能耗时 10–30 秒，界面会显示 `Compiling scripts…`。

## 14. UUID 管理

侧栏 → `账户列表` → 「添加 Mindustry 玩家 UID」：

- 新建：输入昵称 → 自动生成 12 字符（8 字节）base64 UID；在「高级」里可以直接粘贴已有 UID；
- 高级 → UUID 输入框旁的「从 Steam 导入」：读取本机 Steam 客户端数据（`config/loginusers.vdf`、`config.vdf`、Mindustry 的 `appmanifest_1127400.acf` 与 `userdata/`），按 Steam 账号 ID 推导出与 Steam 版一致的玩家 UID；多账号时可选择，昵称合法时自动填入；
- 启动 Mindustry 时通过 `-Dmindustry.player.uuid` / `-Dmindustry.player.name` 传给 JVM，并写入实例的 `settings.bin`；
- Vanilla Mindustry 不读这两个 system property，但配合社区 `uuidManager` 类 Mod 可生效；
- 经 Steam 客户端启动时游戏始终使用 Steam 账号推导出的 UID，导入它是为了让两种启动方式的联机身份保持一致。

## 15. 自更新

启动时 `UpdateChecker` 拉取 `Metadata.XENON_UPDATE_URL`（默认指向 GitHub Release）：

- **完整性校验**：自动解析 GitHub Release 资产中的 SHA-256 `digest` 字段（覆盖 `.jar` 与 `.exe`）；自定义更新端点亦支持 `jarsha256`。只有通过 HTTPS 且具备有效 64 位 SHA-256 摘要的资产才会允许自动安装；
- **重要程度与跳过版本**：更新提示按 `normal` / `important` / `critical` 区分等级；对非关键（非 `critical`）版本可在更新弹窗中选择「跳过此版本」，避免重复打扰；
- **Linux 自更新**：在 `.AppImage` 运行环境下支持安全替换并重启，同时可维护 `.desktop` 菜单入口。

## 反馈

- B 站：<https://space.bilibili.com/1433776051>
- QQ 群：`188709300`
- GitHub Issues：<https://github.com/DeterMination-Wind/Xenon/issues>
