# XenonCore AGENTS.md

Backend module (`determination.xenon.mindustry.*`). Module isolation, zero-JavaFX policy, `.data` path centralization, `api.github.com` confinement, and `jna-platform` test-only rules are enforced by `CoreArchitectureRulesTest`.

## Package map

- `mindustry/` — `MindustryVersion`, `VersionVariant`, `XenonGameRepository`, `DataDirectoryPolicy` (`ISOLATED` default / `GLOBAL` / `CUSTOM`), `LaunchOptions` (`-Dmindustry.data.dir`), `XenonLauncher` (`MINDUSTRY_DATA_DIR`), `MindustryPlayerLaunchHook`.
- `mindustry/download/` — `MirrorDownloader`, `MirrorSelector`, `MindustryDownloadPolicy`, `GitHubReleaseClient` (ETag-cached via `Metadata.getCachesDirectory()`), variant `*VersionList`.
- `mindustry/server/` — `ServerInstance(Manager)`, `ServerProcess`, `ServerConsoleSession`, `ServerSessionRunner`, `ServerAutoRestartPolicy`, `ServerConfig(Manager)`, `ServerMapPool`, `ServerModsBridge`, `PortChecker`.
- `mindustry/mod/` (local mods, `mindustry-mods` index, `MindustryModRanking`), `save/` (`.msav`), `schematic/` (`.msch`), `crash/` (`IssueTemplateBuilder`), `uuid/` (`uuid-profiles.json`), `scriptagent/`, `community/`, `map/`, `modpack/`, `migrate/`, `playtime/`, `steam/`, `netplay/`.
- `java/` — JDK discovery/metadata (Adoptium/Temurin-aware).

## Behavioral invariants

- **Server lifecycle:** `ServerSessionRunner.stop()` writes `stop\n`, waits ~3 s, then force-kills. Exit code 0 never auto-restarts (`ServerAutoRestartPolicy`). `ServerModsBridge` and `ScriptAgentInstaller` write under the resolved data dir (`mods/`, `config/scripts/`). `PortChecker.isPortFree` is advisory only, not a reservation.
- **Downloads:** Add/change mirrors only in `MirrorSelector`/`MindustryDownloadPolicy`. Policy verifies manifest size/hash, retries the same source once, then switches source family; pause/cancel never switches. Respect GitHub token/rate-limit paths.
- **Tests:** Run `:XenonCore:test` (single class: `--tests '<FQCN>'`).
