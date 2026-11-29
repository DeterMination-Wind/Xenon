# Xenon 文档语言规范（Style Guide）

本规范适用于 Xenon 仓库内所有面向用户与开发者的文档（包括 `README.md`、`README_EN.md`、`FEATURE.md`、`docs/`、`CHANGELOG.md`、`release-notes/`、`aur/SETUP.md` 及 `scripts/` 说明），旨在统一项目术语、中英文排版与双语同步标准。

## 1. 写作定位与语调

* **以事实与可验证行为为准**：文档只描述当前仓库代码已实现的能力；尚未上线或处于实验阶段的功能必须显式标注状态，不得提前承诺。

* **简洁、克制、面向行动**：优先使用主动语态与直接动词（如“选择”“运行”“导入”），避免空泛的营销修饰词（如“极致”“完美”“全面颠覆”）。

* **准确区分职责边界**：明确区分在**启动器内**完成的操作（如实例管理、MDTBBS 房间创建/审批、Mod 管理、`settings.bin` 编辑）与在 **Mindustry 游戏内**完成的操作（如从游戏内 LAN 列表加入伪局域网房间）。

* **零隐私与本机路径泄露**：任何公开文档、示例命令与发布指南中，严禁出现维护者本机绝对路径（如 `C:\Users\<用户名>\...`）、临时工作树目录名或真实密钥路径，统一使用占位符（如 `<path-to-xenon>`、`~/.ssh/aur`）。

## 2. 核心术语表

| 规范写法（中文） | 规范写法（English） | 禁用 / 避免写法 | 说明 | 
| ----- | ----- | ----- | ----- | 
| Xenon | Xenon | xenon（句首/品牌名）、HMCL（非溯源语境） | 仅在开源致谢、GPLv3 许可溯源或历史兼容说明中提及 HMCL | 
| Mindustry | Mindustry | mindustry（专有名词）、MC / Minecraft | 目标游戏全称，首字母大写 | 
| 原版 / Vanilla | Vanilla | Original（表变体时） | 指 Anuken 官方正式版 | 
| Bleeding-Edge（简称 BE） | Bleeding-Edge (BE) | bleeding edge、B.E. | 官方测试构建 | 
| MindustryX | MindustryX | Mindustry X、Mindustry-X | 无空格 | 
| CN-ARC | CN-ARC | CN ARC、cn-arc | 保留连字符与全大写 | 
| Foo Client | Foo Client | FooClient、foo client | 保留空格与首字母大写 | 
| Mod | mod（英文句中）/ Mod（中文句中与标题） | MOD（除非全大写缩写）、模组与 Mod 混用 | 中文文档统一优先使用 `Mod`（`scripts/mod-ranking/README.md` 等中文说明若使用“模组”，单篇内保持一致） | 
| MDTBBS | MDTBBS | MDTbbs、MDT BBS、Mdtbbs | 社区与文件站统一全大写 `MDTBBS`（网址 `mdtbbs.cn` 除外） | 
| MindAuth | MindAuth | mindauth、Mind Auth | MDTBBS OAuth 授权体系 | 
| ScriptAgent4Mindustry（简称 ScriptAgent） | ScriptAgent4Mindustry (ScriptAgent) | Script Agent、scriptagent | 首次出现给全称并附仓库链接 | 
| 实例 | instance | 版本目录（表概念时） | 包含版本清单、JAR 与数据目录的完整运行单元 | 
| 数据目录 | data directory | 游戏目录、`.minecraft` | 对应 `-Dmindustry.data.dir` 与 `MINDUSTRY_DATA_DIR` | 
| 蓝图（`.msch`） | schematic (`.msch`) | blueprint（仅作 UI 兼容说明除外） | Mindustry 官方英文术语为 `schematic` | 
| 存档（`.msav`） | save (`.msav`) | world（Minecraft 遗留词） | 严禁使用 `world` 指代 Mindustry 存档 | 
| 整合包（`.xenon`） | modpack (`.xenon`) | CurseForge / Modrinth 整合包 | Xenon 仅支持 `.xenon` 格式 | 
| 便携模式 | portable mode | 绿色版（正文尽量用正式术语） | 对应 `Xenon.portable` 与 `XenonData/` | 

## 3. 中英文混排与标点规范

1. **中英文 / 数字间距**：中文字符与英文单词、数字之间保留 1 个半角空格（如 `Java 17+`、`MDTBBS 账号`、`WZ / MDTBBS 地图`）；中文与全角标点之间不加空格。

2. **标点全半角统一**：

   * 中文文档正文一律使用中文全角标点：`，。：；？！（）「」`。不得在中文句子中混用半角括号 `Portable(便携版)` 或半角冒号 `验证:`（应写作 `Portable（便携版）`、`验证：`）。

   * 英文文档正文一律使用英文半角标点，标点后接 1 个空格。

   * 代码块、行内代码（反引号内）、命令行参数、URL、文件路径内部严格保持半角字符。

3. **引号与界面元素引用**：

   * 中文文档中引用按钮或页签名称使用直角引号「」或行内代码（如「安装 Mindustry」或 `Install Mindustry`），全文保持同一风格。

   * 英文文档中使用双引号或粗体标注界面元素，命令行参数、文件名与配置键一律使用行内代码（如 `--set download.source`、`settings.bin`）。

4. **数值与单位**：数值与单位间保留 1 个半角空格（如 `1–30 MB/s`、`90 天`）；范围连接符使用 en-dash `–`（如 `1–30`）。

## 4. Markdown 排版约定

* **标题层级**：每篇文档仅允许 1 个一级标题 `#`，后续严格按 `##` → `###` 递增，不跳级。

* **代码块**：所有 fenced code block 必须声明语言标识（`bash`、`powershell`、`json`、`text` 等），避免裸 ```` ``` ````。

* **提示框**：GitHub 渲染文档优先使用标准 Callout 语法（`> [!NOTE]`、`> [!WARNING]`、`> [!TIP]`）。

* **表格**：对比表需注明数据核对日期与图例说明（` /  / `）；单元格保持精炼，不在表内堆砌大段说明。

* **截图与图片**：截图统一存放于 `docs/images/screenshots/`，必须提供有意义的 `alt` 文本，并注明截图对应的版本号与平台。

* **链接**：仓库内文档交叉引用一律使用相对路径（如 `[用户手册](docs/USAGE.md)`）；外部链接必须使用完整 `https://` URL，禁止遗留死链或指向 `hmcl.net` 的帮助链接。

## 5. 双语文档同步机制

* `README.md`（中文）与 `README_EN.md`（English）为项目双首页，顶部必须保留双向语言切换链接。

* 两者的章节结构、核心能力条目、快速开始步骤、竞品对比表与致谢名单必须保持**语义对等**；修改任一侧的功能描述或表格数据时，应在同一次提交中同步更新另一侧。

* `<!-- LAST_UPDATED:START -->` 与 `<!-- LAST_UPDATED:END -->` 区块由 CI 工作流自动维护，手工编辑文档时不得破坏该标记。

## 6. 发布前文档自检清单

每次发布新版本（或合并重大功能 PR）前，逐项核对：

* \[ \] `config/project.properties`、`CHANGELOG.md` 与 `release-notes/v<version>.md` 版本号一致，且 `CHANGELOG.md` 已收录最新版本条目。

* \[ \] `README.md` 与 `README_EN.md` 语义同步，无过时版本号、无事实偏差。

* \[ \] `docs/USAGE.md`、`docs/DEVELOPMENT.md` 与 `docs/README.md` 中的命令、参数名、配置文件路径与当前代码一致（例如 CLI 参数格式、本地 JAR 读取 `version.properties` 行为）。

* \[ \] 全套文档已排查个人绝对路径、临时目录名、Minecraft / HMCL 误导性残余词及死链。

* \[ \] 所有修改文件符合中英文混排、标点与 Markdown 规范，且以单个换行符结尾。