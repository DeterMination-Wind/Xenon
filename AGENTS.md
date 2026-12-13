# AGENTS.md — Xenon

Mindustry launcher forked from HMCL. JavaFX shell lives in `Xenon/`; backend lives in `XenonCore/` under `determination.xenon.mindustry.*`; Java-8 bootstrap stub lives in `XenonBoot/`.

## Build, run, test

Run from repo root with `./gradlew` (Windows `.\gradlew.bat`), `-g .gradle-user-home`, and a 10-minute timeout for `test` tasks:

```bash
./gradlew -g .gradle-user-home :Xenon:compileJava
./gradlew -g .gradle-user-home :Xenon:run
./gradlew -g .gradle-user-home :Xenon:packagePortable
./gradlew -g .gradle-user-home checkAgentRules
```

`checkAgentRules` runs `:XenonCore:checkstyle`, `:Xenon:checkstyle`, `:XenonBoot:checkstyle`, `:Xenon:checkTranslations`, and all module tests (including architecture rules). Enable the local pre-commit hook via `git config core.hooksPath scripts/hooks`.

## Conventions not enforced by lint

- Nullability: annotate every class `@NotNullByDefault` and every nullable type/member/arg `@Nullable`; mark immutable collections/arrays `@Unmodifiable`/`@UnmodifiableView` (`String @Unmodifiable []`).
- Docs: write `///` Markdown Javadoc on classes, fields, and methods describing constraints and side effects.
- i18n: add new UI keys to `I18N.properties`, `I18N_zh_CN.properties`, `I18N_zh.properties`, and `I18N_lzh.properties` under `Xenon/src/main/resources/assets/lang/`.
- Never hand-pin JavaFX versions (owned by `buildSrc` `JavaFXPlatform`). Do not edit `docs/` during agent-doc refactors.

## Diff routing

| If the diff touches... | Read first |
| --- | --- |
| `XenonCore/**` | `XenonCore/AGENTS.md` |
| `Xenon/**`, `*.gradle.kts`, `buildSrc/**`, `XenonBootstrap/**` | `Xenon/AGENTS.md` |
| `XenonBoot/**` | `XenonBoot/AGENTS.md` |
| `release-notes/**` | Release notes section below + `release-notes/README.md` |

## Commit & release discipline

- One logical change per commit; stage only intended files. Don't push, tag, or publish. Don't edit `../AGENTS.md` or sibling repos.
- Release notes (`release-notes/v<x.y.z>.md`, bilingual `## 中文` / `## English`): `### 修复` / `### Fixed` must **only** list fixes for regressions affecting users of the previous official release—never internal polish for new features in the current release.
- Local release artifacts: every release must run `pwsh -NoProfile -File scripts/build-local-release.ps1 -Version <x.y.z>` to stage locally built jar/exe/portable zip + `.sha256` to `../构建/Xenon` (never download from GitHub/CI).
