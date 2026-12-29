<h1 align="center">Xenon — A Mindustry Launcher</h1>

<div align="center">

[![GitHub](https://img.shields.io/badge/GitHub-repo-blue?style=flat-square&logo=github)](https://github.com/DeterMination-Wind/Xenon)
[![Bilibili](https://img.shields.io/badge/Bilibili-gray?style=flat-square&logo=bilibili)](https://space.bilibili.com/1433776051)

</div>

---

**English** | [中文](../README.md) | [English Home](../README_EN.md)

## Introduction

Xenon is an open-source, cross-platform Mindustry launcher forked from [HMCL](https://github.com/HMCL-dev/HMCL). It keeps HMCL's JavaFX UI framework and replaces the Minecraft-specific backends with Mindustry equivalents, so you never have to configure Java arguments or data directories by hand.

Xenon manages 5 Mindustry-desktop client variants — Vanilla, Bleeding-Edge, MindustryX, CN-ARC and Foo Client — plus mods, saves, servers and ScriptAgent, each with its own isolated data directory.

## Key Features

- **GitHub mirror accelerator** — auto-picks the fastest mirror for China downloads with speed/ETA display and collapsible task diagnostics
- **5 client variants** — Vanilla / Bleeding-Edge / MindustryX / CN-ARC / Foo Client, side by side, with installed badges, version compatibility filtering and JAR integrity checks
- **Isolation & launch guards** — Bleeding-Edge forced isolation, shared data directory upgrade/downgrade risk guard, in-place update lock, and multi-select batch instance grouping/deletion
- **Steam Mindustry integration** — auto-discovers Windows Steam installs (incl. custom library folders)
- **Map & schematic management** — browse [mindustry.top](https://mindustry.top) and MDTBBS resources, parse `.msav` / `.msch` with share codes, offline schematic thumbnails, mod-embedded map resource stats, and paginated resource lists
- **Mod management** — community index, GitHub direct install, drag-and-drop import dialog, safe no-mods launch (`-Dmindustry.mods.skip=true`), and dependency fill / cycle detection
- **Settings editor** — full-table `settings.bin` editor with per-setting global override toggles, 13 inline advanced-setting help tooltips, and automatic backup/restore
- **UUID manager** — bind nicknames to UUIDs, injected at launch
- **Crash analyzer & logs** — 13-rule crash diagnostics, highlighted mod frames, issue templates, and native drag-to-export for crash log files
- **PostHog telemetry** — optional process-usage and crash statistics; installation IDs are hashed locally before upload
- **Server management** — multi-instance, live console, auto-restart, config editor, map pool
- **ScriptAgent integration** — one-click [ScriptAgent4Mindustry](https://github.com/way-zer/ScriptAgent4Mindustry) setup with hot-reload

## Quick Start

1. Download the [latest release](https://github.com/DeterMination-Wind/Xenon/releases): use the single-file `Xenon.exe` on Windows, or run `java -jar Xenon-<version>.jar` (Java 17+) on macOS / Linux.
2. Sidebar → **Install Mindustry** → pick a variant → install.
3. Sidebar → **Mindustry Versions** → **Launch** (its isolated data directory is prepared automatically on first launch).

See also: [User Guide](USAGE.md) · [Development & Build](DEVELOPMENT.md) · [Style Guide](STYLE_GUIDE.md) · [Feature Matrix](../FEATURE.md).

## Build

```bash
./gradlew -g .gradle-user-home :Xenon:shadowJar          # fat jar
./gradlew -g .gradle-user-home :Xenon:packagePortable    # portable zip
./gradlew -g .gradle-user-home :Xenon:packageAll         # platform native packages
```

Requires JDK 17+.

## Contact

- [Bilibili](https://space.bilibili.com/1433776051)
- QQ Group: `188709300`
- [GitHub Issues](https://github.com/DeterMination-Wind/Xenon/issues)

## Credits

Special thanks to [Wayzer / TinyLake](https://github.com/way-zer) (ScriptAgent & MindustryX), [DeterMination](https://github.com/DeterMination-Wind) (mirror hosting), [休闲 (Xiuxian)](https://alist.mindustry.ltd/Github/MindustryX) (China mirror for MindustryX), [爱看番的年兽sama](https://space.bilibili.com/433674920) (default background), the [HMCL team](https://github.com/HMCL-dev/HMCL) (UI framework), [Anuken](https://github.com/Anuken) (Mindustry), and all [contributors](https://github.com/DeterMination-Wind/Xenon/graphs/contributors).

## License

GPLv3 (following HMCL). See [LICENSE](../LICENSE).
