# Xenon 开发与构建

本文档面向构建、调试和发布 Xenon 的开发者。用户操作说明见 [用户手册](USAGE.md)，完整功能列表见 [FEATURE.md](../FEATURE.md)。

## 环境要求

- JDK 17+（构建 Launcher 与运行测试）。
- Windows 单文件 `Xenon.exe` 额外需要 .NET Framework 的 `csc.exe`（`packageWindowsSingleFileExe` 会调用）。
- 仓库自带 Gradle Wrapper，不需要单独安装 Gradle。

所有命令在仓库根目录执行；本仓库统一使用 `-g .gradle-user-home`，避免污染全局 Gradle 缓存。

## 本地构建

```bash
./gradlew -g .gradle-user-home :Xenon:shadowJar
./gradlew -g .gradle-user-home :Xenon:packagePortable
./gradlew -g .gradle-user-home :Xenon:packageWindowsSingleFileExe
./gradlew -g .gradle-user-home :Xenon:packageAll
```

产物：

| 任务 | 产物 |
| --- | --- |
| `:Xenon:shadowJar` | `Xenon/build/libs/Xenon-<version>.jar` |
| `:Xenon:packagePortable` | `Xenon/build/dist/Xenon-portable-<version>.zip` |
| `:Xenon:packageWindowsSingleFileExe` | `Xenon/build/dist/Xenon.exe` |
| `:Xenon:packageAll` | 便携 zip + 当前平台产物（Windows：`msi` + 单文件 `exe`；macOS：`dmg`；Linux：`deb` + `app-image` 目录） |

本地正式版本构建需要显式指定版本环境变量，否则产物名会带 `SNAPSHOT` / `unofficial`：

```bash
VERSION_ROOT=3.0 BUILD_NUMBER=0 VERSION_TYPE=stable \
  ./gradlew -g .gradle-user-home :Xenon:shadowJar :Xenon:packageWindowsSingleFileExe
```

产物为 `Xenon-3.0.0.jar` 与 `Xenon.exe`。

发布版本统一用脚本构建并同步到本地发布归档目录（默认 `../构建/Xenon/`，可通过脚本参数覆盖）：

```powershell
pwsh -NoProfile -File scripts/build-local-release.ps1 -Version 3.0.0
```

脚本会设置 `VERSION_ROOT` / `BUILD_NUMBER` / `VERSION_TYPE=stable`，运行
`shadowJar`、`packagePortable` 与 `packageWindowsSingleFileExe`，然后把
`Xenon-<version>.jar`、`Xenon-<version>.exe`、`Xenon-portable-<version>.zip`
及各自的 `.sha256` 复制过去，并校验 jar 的 `Implementation-Version`。
它只编译当前工作区，**不会**从 GitHub Release 下载任何资产；无 Windows 环境时可加
`-SkipExe`。

## 测试与检查

推荐使用聚合任务一键运行所有规范与测试检查：

```bash
./gradlew -g .gradle-user-home checkAgentRules
```

该任务等价于依次执行以下检查（也可按需单独运行）：

```bash
./gradlew -g .gradle-user-home :XenonCore:test :Xenon:test :XenonBoot:test
./gradlew -g .gradle-user-home :Xenon:compileJava :Xenon:checkTranslations
./gradlew -g .gradle-user-home :Xenon:checkstyle :XenonCore:checkstyle :XenonBoot:checkstyle
```

提交前至少通过 `checkAgentRules`（全部单元测试、`checkTranslations` 与三模块 `checkstyle`）。发布前再跑 `shadowJar` / `packagePortable` / 单文件 exe。

## 项目结构

- `Xenon/`：JavaFX UI、启动器外壳、打包与发布任务。
- `XenonCore/`：版本/下载/Mod/存档/云存档/联机/Mindustry 运行时后端。
- `XenonBoot/`：Java 8 兼容的启动引导。
- `XenonBootstrap/`：Windows 单文件 exe 的 C# 引导桩。
- `buildSrc/`、`gradle/`、`config/`：构建逻辑、依赖版本、Checkstyle 与翻译检查。
- `docs/`：用户手册、平台与本地化文档。
- `FEATURE.md`：完整功能与竞品对比。

## 发布流程

1. 更新 `config/project.properties` 的 `versionRoot`。
2. 更新 `CHANGELOG.md` 与 `release-notes/v<version>.md`。
3. 运行 `pwsh -NoProfile -File scripts/build-local-release.ps1 -Version <x.y.z>`：本地构建 jar / portable zip / 单文件 exe，并把它们连同 `.sha256` 复制到 `../构建/Xenon/`。该目录只能由本地源码构建填充，不要从 GitHub Release 下载 CI 产物。
4. 提交并 push `main`。
5. 创建并 push `v<version>` tag；`.github/workflows/release.yml` 会在 Windows runner 上重新构建 jar/exe、生成 SHA-256 表并创建 GitHub Release。
6. Release 必须只有一个 `.jar` 资产（安装器会取第一个 jar），可以与 `.exe` 并列；不要上传 Android/desktop 分类 jar、D8 输入包或其他中间产物。
7. 发布后检查 Release 资产、`Implementation-Version`、`Main-Class` 与工作流结果。

## 文档与本地化

- UI 文案位于 `Xenon/src/main/resources/assets/lang/I18N*.properties`（当前包含 9 份语言文件）。
- `I18N.properties`、`I18N_zh_CN.properties`、`I18N_zh.properties`、`I18N_lzh.properties` 四份核心语言文件必须保持同步；`checkTranslations` 会检查 `zh_CN` 键是否存在于英文、繁体与文言文文件，以及常见错别字。
- 用户文档遵循 [文档语言规范](STYLE_GUIDE.md)，保持中文为主、英文专有名词保留原文、中英文混排规范的统一风格。
- `README.md` 是中文首页，`README_EN.md` 是英文版；两份都在顶部互相链接，竞品对比表同时维护在两边。
- README 的“最后更新”由 `<!-- LAST_UPDATED:START -->` / `<!-- LAST_UPDATED:END -->` 标记包围，`.github/workflows/readme-last-updated.yml` 会在 push 与 tag 时把它改写为最新 tag 与 commit 日期；不要手工修改标记内的文字。
- README 截图位于 `docs/images/screenshots/`，取自真实运行的 Xenon 界面；更新界面后可重新截图替换同名文件。

## 关于 AI 辅助开发

本项目除 README 和部分文档外，几乎全部由 AI 生成。使用 AI 参与开发时，请始终记住：你需要对自己的代码负责。建议在 push 前用独立的 subagent 或 reviewer 审查一遍，这通常能发现不少低级问题。

## License

GPLv3（沿用 HMCL）。详见 [LICENSE](../LICENSE)。
