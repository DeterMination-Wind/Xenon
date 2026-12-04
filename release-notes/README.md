# Release Notes 编写规范 / Release Notes Guidelines

本目录存放 Xenon 每个正式版本的双语发布说明（`v<major>.<minor>.<patch>.md`）。

## 中文规范

### 1. 文件命名与双语结构
- 每个版本对应一个文件：`release-notes/v<major>.<minor>.<patch>.md`（例如 `v2.2.1.md`）。
- 顶部保留平台与运行环境提示（`> [!NOTE]`），正文包含 `## 中文` 与 `## English` 两个完整、语义对等的部分。
- 常用小节按需选取：`### 新增`、`### 调整`、`### 修复`、`### 说明`（对应英文 `### Added`、`### Changed`、`### Fixed`、`### Notes`）。

### 2. 「修复 / Fixed」段落的严格边界（必须遵守）
- **仅记录上一正式版用户实际会遇到的问题**：`### 修复` / `### Fixed` 段落只能收录针对**上一正式版（或更早正式版）已发布功能**的缺陷修复与回归修复。
- **严禁混入当期新特性开发过程中的内部修补**：在当前版本周期内开发全新功能时顺手修掉的中间 bug、样式微调、边界补丁或重构，**不得**写入 `### 修复` / `### Fixed`；它们属于该新特性本身，应直接合并体现在 `### 新增` / `### Added` 的功能描述中，或不写入面向用户的发版日志。

#### 正反例对照
- **应写入「修复」**：上一正式版 `v2.2.0` 中「点击账户卡片无反应」或「应用内更新未覆盖旧版 jar」，在本版修复 -> 写入 `### 修复` / `### Fixed`。
- **不应写入「修复」**：本版新开发的「导入指纹去重」在合入前修复了某次空指针或调整了弹窗文案 -> **不要**写入 `### 修复` / `### Fixed`，只需在 `### 新增` / `### Added` 中正常介绍「导入指纹去重」即可。

---

## English Guidelines

### 1. Naming & Bilingual Structure
- One file per release: `release-notes/v<major>.<minor>.<patch>.md` (for example `v2.2.1.md`).
- Keep the top runtime note (`> [!NOTE]`) and provide matching `## 中文` and `## English` sections.
- Use `### Added`, `### Changed`, `### Fixed`, and `### Notes` as applicable.

### 2. Strict Scope for `### Fixed` (Mandatory)
- **Only user-facing fixes relative to the previous official release**: `### Fixed` must only list bug fixes and regressions affecting functionality that already shipped in the previous official release (or earlier).
- **Never mix in development-time patches for new features**: intermediate bug fixes, edge-case patches, or UI tweaks made while building a feature introduced in the *current* release must **not** appear under `### Fixed`. Describe the finished capability cleanly under `### Added` (or omit internal churn altogether).
