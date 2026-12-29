# Changelog

All notable changes to Xenon will be documented in this file.

## [Unreleased]

## [3.0.0] — 2026-12-29

### Added

- **Built-in LanLink (`ll.mdtbbs.cn`) official relay netplay**: hosts LanLink rooms directly from Xenon without installing the LanLink mod inside Mindustry (protocol v3 `/ws/mod` control channel with `vanilla_join: true`, `LLK1` TCP relay bridge, and `LLKU` UDP relay bridge), plus a zero-mod guest proxy with automatic LAN discovery advertisement, public room browser, relay node picker, and LanLink account sign-in.
- **BE forced isolation and shared data-directory guard**: Bleeding-Edge (BE) builds enforce isolated data directories by default; legacy builds without `MINDUSTRY_DATA_DIR` support show explicit warnings; shared data directories prompt before cross-version upgrades or downgrades.
- **Instance update lock and pre-update checklist**: locks an instance against concurrent launches or updates while an in-place update or version switch is active, and previews automatic backup, lock status, and same-branch vs. cross-branch compatibility warnings.
- **13-rule crash diagnosis and drag-to-export**: diagnoses 13 common Mindustry crash patterns (Java module access, VRAM/atlas limits, mod dependency/config/archive/version issues, truncated game JAR, incompatible save/map, audio init, Steam API, native JVM/driver crash, system OOM, and OpenGL context failure), highlights suspected mods, builds issue templates, and supports native drag-to-export for crash log files.
- **Mod-embedded map resource analyzer**: analyzes local maps with enabled mod resource layers to report floor/wall ores, attribute floors, buildable area, liquid/mineable floors, core tiles, and effective dimensions.
- **Safe no-mods launch**: one-click pure/no-mods mode (`-Dmindustry.mods.skip=true`) to isolate mod-induced crashes.
- **Multi-select batch instance actions and drag-and-drop import dialog**: Ctrl/Shift multi-select batch grouping and batch deletion in the game list, plus a drop import dialog for `.jar`/`.zip`/`.msav`/`.msch` files and folders with target instance selection.
- **Unified resource pagination**: 50-items-per-page pagination with jump-to-page and back-to-top across Mods, Maps, Saves, and Schematics panes.
- **`settings.bin` per-setting global override and help tooltips**: per-setting global override checkbox column and inline `?` help descriptions for 13 common advanced settings.
- **Version page and download diagnostics**: installed-version badges, direct Release page links, extra Release attachment downloads, version compatibility filtering, JAR integrity verification, formatted transfer speed/ETA, and collapsible task diagnostics.
- **Update importance levels and Linux desktop integration**: `normal` / `important` / `critical` launcher update levels with "Skip this version" for non-critical updates, plus Linux `.desktop` entry generation and `.AppImage` self-update replacement.

### Changed

- **MDTBBS v2 & MindAuth OIDC protocol sync**: migrated MindAuth OAuth endpoints from `/api/{authorize,token,revoke}` to `/oauth/{authorize,token,revoke}`, switched CSRF warm-up to `/api/v2/site/capabilities`, updated forum endpoints to `/api/v2/posts` / `/api/v2/categories` / `/api/v2/me` / `/api/v2/notifications`, and moved realtime ticket requests to `POST /api/v2/realtime/tickets`.
- Updated `docs/` guides, `FEATURE.md`, and both Chinese and English `README` feature highlights and competitor comparison tables (Xenon column re-checked 2026-12-29), noting HTTP 404 competitor repositories.

### Fixed

- Validated cached response body integrity when GitHub Release endpoints return HTTP 304.
- Ignored macOS `__MACOSX/` and `.DS_Store` entries during mod parsing and filtered javadoc/sources/checksum assets when ranking desktop/client JARs in GitHub direct installs.
- Guarded `.msch` and `.msav` binary parsers against non-positive schematic dimensions and truncated/out-of-bounds save wall runs.

See the [bilingual release notes](release-notes/v3.0.0.md) for details.

## [2.2.4] — 2026-12-20

### Notes

- **Back up before migrating.** If an earlier migration left saves named `untitled` or lost campaign progress or controls, keep the original instance and older backups. Exit the game normally, migrate again from a complete copy, and verify progress in a separate instance before overwriting another directory. Updating cannot reconstruct data that was lost without a backup.
- Game data ZIPs and private `.xenon` packs may contain player identity and server lists. Use the sanitized export for public sharing.

### Added

- The Saves page can create, pin and restore full data snapshots, export a game-compatible ZIP, or make a private instance pack with the game JAR. With automatic backups enabled, changed data gets a snapshot after a clean exit.
- The instance page now shows game versions and release notes, checks Java and mod compatibility, and offers in-place updates or a new instance. You can roll back to the previous game JAR and restore game data separately from a snapshot.

### Changed

- Local migration includes settings, saves and external assets by default. You can start with a new identity while keeping progress and controls. Conflicts are previewed and destination data is preserved by default.
- When a launch ZIP changes under the same name, you can keep your progress, create a separate copy or switch to the new content. Incomplete ZIPs show a warning.
- Legacy server data migration now requires a preview and confirmation. The launcher waits for the game process to exit when its window disappears.

### Fixed

- Fixed migrations that kept world files but could lose save names, campaign progress, controls and server records. If settings are corrupt or the entry count drops sharply, Xenon preserves the original and prompts for recovery before writing player identity.
- Fixed old identities resurfacing from backups in duplicated instances, campaign fields leaking into copied preferences, and loss of an existing `manifest.json` when restoring a folder from the recycle bin.
- Fixed cloud saves crossing launch targets, stale files surviving full restores, and retries bypassing missing mod checks. Individual save downloads now verify the selected snapshot and save structure.
- Fixed concurrent writes to the same data directory from the CLI and GUI, premature backups or uploads during game self-updates, and mismatches between the selected directory and the one used by Steam builds.
- Fixed download cleanup deleting similarly named instances, error pages being saved as game JARs, cancellation while paused, and mirror use in official-only mode. Corrected MindustryX build and Java requirement detection.
- Fixed launcher updates leaving the original shortcut on an older version, stale results after switching update channels, incorrect server stop status and recovery after failed component installations.

## [2.2.3] — 2026-12-18

### Added
- Cross-instance resource copy for Mods, Saves, Maps and Schematics with Fill / Update / Overwrite modes, preview and result summaries; the new Maps page manages local maps with import, search and recycle-bin delete.
- Recycle bin batch operations: filtering, sorting, multi-select restore and permanent delete, with skip/overwrite conflict handling and missing-payload labels.
- Selective settings copy from another instance (excluding UUID, server history, Mod flags and campaign progress) and save-backup restore preflight with an automatic protection snapshot in the recycle bin.
- Local `server_list.json` management and direct-connect launch on the Multiplayer page; sanitized `.xenon` exports exclude a standalone `server_list.json`.
- Lossless `.msch` metadata editing (name, description, labels); per-tag Mod type labels, compatibility badges, Bleeding Edge v9 preview labels and import fingerprint duplicate detection.
- GitHub Release SHA-256 digest verification, HTTPS-only update metadata with SHA-256 checks for automatic installs, and a JavaFX startup failure dialog.
- `settings.bin` writes retry and verify every key/value before refreshing the backup; expired download staging folders and `.part` sidecars are reclaimed on version-root open.
- A windowless launch reports after 45 seconds with log/end-process actions; failed Mod reload replacement and development restart failures show dialogs.
- Mod archive import reports the replaced archive; instance tabs rescan on selection and depend on the effective data directory when a save archive changes.
- Cloud archive baselines are scoped per data directory and slot; restores validate Mod versions and hashes and report missing or mismatched Mods before launch.
- CLI `--launch` runs the automatic save backup after exit, `--export` validates arguments strictly, ambiguous instance references are rejected, and a damaged profile no longer falls back to the Home versions root.
- Hardened archive extraction, bootstrap payload hash verification, resumable download validation, instance/server path safety, server start/stop synchronization, and Mod sync backups.
- Fixed version comparison transitivity, download-throttle initial-timer hang, cloud quota cleanup overflow, empty `settings.bin` round-trip, and cloud archive path/entry validation.

### Changed
- Telemetry now sends only a locally hashed installation ID plus runtime context and error type; player names, UUIDs, nicknames and crash stack traces are removed.
- Recommended Mod ranking uses `DeterMination-Wind/mindustry-mod-index` with the hybrid v2 algorithm and falls back when unavailable.
- `.xenon` exports confirm the shared data directory scope and exclude backup history and notes.
- The competitor activity row in both READMEs now uses live GitHub last-commit badges instead of hand-maintained dates.

See the [bilingual release notes](release-notes/v2.2.3.md) for details.

## [2.2.2] — 2026-11-17

### Added
- Importing a local jar reads the jar's own `version.properties` and `Main-Class`: the build number, build type and Java requirement now come from the file, so a renamed download still launches with the right runtime. A jar that is not a readable archive is rejected with an explicit message instead of being copied and failing at launch.
- The save tab gained a local backup list under the archives: every `saves/backups/` file with its slot, time, size and note, a filter over save/time/note, one-click restore (the live file is backed up first), note editing and delete. "Back up all saves" runs manually and reports how many files were skipped because they were unchanged.
- `.xenon` exports strip the exporter's identity by default: `uuid`, `usid-*`, `ip`, `name`, the saved-server list and ban lists are removed from the packaged `settings.bin`, the manifest records which keys were dropped, and the CLI accepts `--keep-personal` for moving an instance between machines.
- The health report detects mod dependency loops (`A → B → A`), which Mindustry otherwise reports as a generic crash.
- Schematic rows show an offline thumbnail rendered from the file's own block dictionary (approximate colours by block category), with no game jar involved.
- Download progress shows the remaining time next to the speed, and a stalled transfer is aborted and retried on another mirror.

### Fixed
- Hashed player UUIDs before uploading telemetry for privacy (including historical records).
- Automatic save backups no longer copy a save that has not changed since its newest backup; the retention window is no longer consumed by duplicate files.
- A direct mirror download that ends early is rejected by a `Content-Length` / asset-size gate instead of being accepted as complete.
- The install button and the task dialog's progress label keep a fixed width, so their neighbours no longer shift while the text changes.

See the [bilingual release notes](release-notes/v2.2.2.md) for details.

## [2.2.1] — 2026-11-16

### Fixed
- Clicking an account card body (avatar, nickname or empty area) selects that Mindustry UID again; the radio dot, the sidebar account entry and `selectedAccount` in `config.json` follow the click, and the Move / Copy UUID / Delete buttons no longer change the selection.
- Deleting the selected account selects the first remaining account instead of leaving nothing selected; only an empty list leaves the launcher without a selection.
- Moving an account between Portable and Global keeps the selection on that account.
- The in-app update now actually replaces the installed launcher: the download is started with `--apply-to`, the new process copies itself over the installed jar (`installJar`) and starts that copy, retrying while the previous launcher releases the file. Packaged installs keep their jar name, and a refused write reports the manual-download hint instead of silently running the old version again.

See the [bilingual release notes](release-notes/v2.2.1.md) for details.

## [2.2.0] — 2026-11-08

### Added
- The community Mod browser opens on a new **Recommended** tab: Xenon scores the indexed mods from downloads, stars, release cadence, recent commits, release recency and latest-version compatibility, then shows the ranked list with `#N` badges and a Methodology dialog. **Community heat** and **All mods** remain one click away, the ranking is regenerated daily, and the project mirror caches it hourly.
- The community Mod browser marks each row Install, Update or Installed from the selected instance's `mods/` folder, shows the local → latest version on update rows, and disables the action for installed rows.
- The headless CLI gained `--version`, `--list-backups`, `--check-updates`, `--import`, `--restore-backup`, `--delete-backup` and `--delete-version`, a documented exit-code contract, `--yes` for destructive commands, and instance references that ignore case, repeated/full-width spaces and an optional `v` prefix. `--restore-backup` backs up the live slot before overwriting it, and a mutation is refused with exit code 6 while a launcher is running.

### Changed
- CLI commands now run in their own process instead of being forwarded to a running launcher as deep-link arguments, so scripts get the command's real exit code.
- `--set` refuses to write while a Xenon launcher is running (exit code 6) instead of racing the launcher's own config write.
- `README.md` is now the Chinese landing page and `README_EN.md` holds the English version; each links to the other at the top.
- The competitor matrix moved from `FEATURE.md` into both READMEs. Its "last updated" line is now rewritten automatically from the latest tag and commit date by `.github/workflows/readme-last-updated.yml`.
- The README now shows real screenshots of the instance list, download page, instance detail and multiplayer page.
- Release builds are now produced locally from the working tree and staged with SHA-256 files before the tag is pushed.

See the [bilingual release notes](release-notes/v2.2.0.md) for details.

## [2.1.0] — 2026-11-08

### Added
- Cloud archives can upload a file-level delta snapshot: only the blobs the cloud is missing are transferred (three workers, server-advertised retry delay), and a restore downloads only files that are missing or hash-mismatched. When the server rejects the manifest, the instance exceeds a file-count/size limit, or the quota check fails, the upload falls back to the whole-archive zip inside the same run.
- Host join requests are read from `GET /multiplayer/sessions/{id}/join-requests`; realtime events now only trigger a refresh, so a dropped event can no longer hide a pending request.
- `capabilities.limits` now caps hosted player counts, lobby page size, invites and presence connections; `INVITE_LIMIT_REACHED` and `PRESENCE_CONNECTION_LIMIT_REACHED` explain the limit instead of failing generically.
- The invite dialog searches non-friend users through `GET /users/search` and can invite them, subject to the server's friend/privacy policy.

### Fixed
- Creating a room while the account still owns a stale session no longer reports a generic failure: Xenon closes the leftover session and retries once, then offers a retry action naming the old session.
- The lobby button follows the server snapshot (`joinable`, `blocked_reason`, `can_request_join`) instead of guessing from `require_approval`, and blocked rows show the localized reason.
- `409 SAVE_SNAPSHOT_FORMAT_MISMATCH` and the other save-format codes now produce a readable, actionable message; a delta snapshot in the single-save tab is marked as restore-from-archive instead of offering a download that cannot work.

### Changed
- The competitor table was re-verified as of 2026-11-07, gained a last-push activity row, the MDTBBS 1.8 comparison, and Eliezer516/mindustry-launcher.

See the [bilingual release notes](release-notes/v2.1.0.md) for details.

## [2.0.0] — 2026-10-23

### Added
- MDTBBS multiplayer moved to API 1.7.0: orthogonal visibility/join-policy axes, host approval, a public lobby, realtime WebSocket events, the default join-intent launcher preference and a pseudo-LAN advertiser so guests pick the room from Mindustry's LAN list.
- Cloud saves gained the full conflict contract (`create_conflict_copy` / `force_replace_head` / head confirmation), `no_upload_required`, upload metadata with game/save/Mod/device fields, ETag and Last-Modified capture, slot renaming and snapshot deletion.
- Whole-instance cloud archives pack saves, maps, schematics, settings and restorable Mods, validate every zip entry, back up before restore, fill indexed Mods and run an opt-in pre-launch pull / post-exit push with a local sync baseline.
- A Mod development tab builds a project, deploys the newest artifact, watches sources with debounced single-flight rebuilds and restarts the game without triggering cloud sync or abnormal-exit dialogs.
- A headless CLI (`--list`, `--launch`, `--export`, `--get`, `--set`), standalone `.bat`/`.sh` launch scripts, and `xenon://launch` / `xenon://open` deep links.
- A recycle bin for instances and save archives, automatic save backups after sessions that reach a per-instance threshold, and single-level instance groups with a `group:` list filter.

### Fixed
- The third room preset no longer sends the removed `unlisted`/`open` values and can never 400 again; deprecated values are normalised before the request.
- The first peer heartbeat is sent immediately instead of after a full interval, removing a relay `PEER_UNAVAILABLE` race.
- The owner bridge retries the local game connection for eight seconds, so creating the room before starting the game works.

### Changed
- The competitor table was re-verified as of 2026-10-23 and now compares cloud archives, Mod development, the recycle bin, groups and the CLI.

See the [bilingual release notes](release-notes/v2.0.0.md) for details.

## [1.17.0] — 2026-10-19

### Added
- Cloud-save uploads show progress: the dialog replaces its body with a percentage bar and the tray menu mirrors the same status line, both cleared once the upload settles.
- Launching an instance whose selected Java executable no longer exists opens a guidance dialog that names the missing path. Its action jumps to Settings → Java management and opens the runtime download dialog, instead of surfacing the raw `CreateProcess error=2` failure.

### Fixed
- The Java picker skips registered runtimes whose executable disappeared and silently falls back to a working runtime, so a stale Java pool entry no longer blocks a launch.
- A cloud-save upload that fails during the PUT or the commit hands its server-side upload session back with a best-effort DELETE instead of leaving it behind; the original error is preserved when the cleanup request also fails.

### Changed
- The README competitor table was re-verified as of 2026-10-18: Copper's cloud saves and Windows file drag-out, the command line added in GXFQE/mindustry-launcher v1.3, and a new mobile / other-platform launcher list.

See the [bilingual release notes](release-notes/v1.17.0.md) for details.

## [1.16.0] — 2026-10-13

### Added
- Global download rate limiting for the whole Mindustry download chain: unlimited, 1 / 2 / 5 MB/s presets or a custom KiB/s rate with a 32 KB/s floor, applied live to racing mirrors, range segments and resumable streams through one shared token bucket.
- Mindustry download source tiers: prefer domestic, prefer official, domestic only and official only. The tier picks the version feed, gates every implicit fallback and is wired to the variant entries, so a variant that has no allowed feed is offered as a disabled card with the reason instead of failing later.
- Downloads are verified against the source manifest. The file station publishes a SHA-256 for every asset, so a mismatch now deletes the artifact, retries the same source once, then switches to the other source family, and finally reports the exact size or hash discrepancy. A pause or cancel never switches sides.
- Cloud saves are compared with the cloud once after startup, read-only, and files that differ are listed with both timestamps and sizes. A conflicting file can be resolved from a small prompt: overwrite local with the cloud copy after a backup, keep local and upload it, or decide later.
- Uploading a cloud save makes room in the storage quota first by dropping the oldest unpinned snapshots, never a pinned one and never the newest one, logging each irreversible deletion before it happens.

### Changed
- The competitor table in both READMEs was re-verified against each project's own repository (descriptions, licenses, last push and per-cell evidence) as of 2026-10-12, with new Java-management and download-source-policy rows and three newly found Windows-capable launchers.

See the [bilingual release notes](release-notes/v1.16.0.md) for details.

## [1.15.0] — 2026-10-11

### Added
- Offline accounts can import the Steam player UID: Xenon reads the local Steam client data (`loginusers.vdf`, `config.vdf`, the Mindustry app manifest and `userdata/`) and reproduces the exact UUID the Steam build uses.
- Mindustry instances can be duplicated together with their game data and player settings.
- Instances can view and edit every `settings.bin` entry by its original type, with automatic backups before saves and restore of the latest backup.
- The mod list supports batch enable/disable/delete and drag-and-drop installation, including nested archive unpacking.
- A launch interrupted during mod initialization can start in safe mode: Xenon snapshots the current configuration, disables all mods for that launch, and can restore the full configuration with one click.
- Starting Xenon again focuses the already running window and forwards `xenon://` join links; launching a different version asks whether to open a second window.
- GitHub API requests can reuse the credentials of a locally signed-in GitHub CLI, and the rate-limit dialog points to the token settings.

### Changed
- Download-page image thumbnails are cached with a bounded memory budget, the MDTBBS resource and map browsers are virtualized, community threads append incrementally, mod search is debounced, and the packaged launcher caps its heap at 1g with heap dumps on OOM.

### Fixed
- Mod state and crash-recovery snapshots survive runtime rebuilds, and the health check audits the effective launch data directory.
- The Chinese language bundles are valid UTF-8 again.
- Map version chips rebuild when paging appends rows, and a stale background load no longer pauses the displayed background.

See the [bilingual release notes](release-notes/v1.15.0.md) for details.

## [1.14.1] — 2026-10-05

### Fixed
- Community mod installs keep the release asset name and replace the previous archive of the same mod instead of stacking duplicates; archives without a `mod.hjson`/`mod.json` are listed as unrecognized and refused at install time.
- MDTBBS cloud saves upload and download against the current `/api/v1` contract, including the doubled URL prefix, slot size/revision display and cursor pagination.
- MDTBBS notifications, friend presence, map detail preview/mode and Rich Activity parsing now match the current server responses, with legacy-shape fallbacks.

See the [bilingual release notes](release-notes/v1.14.1.md) for details.

## [1.14.0] — 2026-10-04

### Added
- MDTBBS multiplayer: create or join rooms, join codes, friend invites, `xenon://join?intent=` links and an official relay data plane, with a one-click copy for the join code.
- Netplay page public server directory (mirror-backed) and EasyTier six-digit P2P rooms.
- GitHub account settings: paste a token to raise the API limit from 60 to 5000 requests per hour and see the remaining quota.
- Resumable downloads with pause/resume and cancel cleanup.
- Version lists tag eras and Java requirements and fall back to bundled offline snapshots; release notes render tables and images.
- Cross-instance data migration, both as a dialog and as an install-wizard seeding option.
- Automatic heap sizing from the enabled mod set, shown in the instance health check.
- Per-instance playtime statistics and a health check report.
- Trash-first deletion for saves, mods, schematics, maps and whole instances.
- Portable data mode through a `Xenon.portable` marker next to the launcher.

### Fixed
- EasyTier archives whose executables live in a nested folder no longer fail with "did not contain easytier-core".
- MDTBBS sessions are serialised: starting a new room leaves the previous one first, cancelled attempts clean up the session they created, stale relay failures report stable error codes, and a join code copy button was added.

### Changed
- Rewrote the user guide (`docs/USAGE.md`) for the current workflows and updated the README sections about netplay and instance tools.

See the [bilingual release notes](release-notes/v1.14.0.md) for details.

## [1.13.1] — 2026-10-02

### Fixed
- The "Last log" button on the Logs tab and "Open log file" in the abnormal-exit dialog now open the best available log instead of reporting a missing `last_log.txt`: the game's own log, then the launcher-captured process output, then the newest crash report.
- Every launch keeps its process output under `<instance folder>/logs/` (latest 10 files), so early crashes before Mindustry writes its own log stay diagnosable.
- The Logs tab follows the effective launch data directory, including save-archive runtimes.
- New game folders and profiles default to the official Mindustry data directory (`%APPDATA%\Mindustry` on Windows), and the remaining `.minecraft` example paths were removed.

See the [bilingual release notes](release-notes/v1.13.1.md) for details.

## [1.13.0] — 2026-10-02

### Added
- Native MDTBBS community page: browse categories and threads, search, read formatted posts and replies, post new threads, reply, like, bookmark and view notifications without opening a browser.
- MindAuth sign-in from the launcher with the system browser and a local callback; author names open their forum profile.
- Resource center tab for MDTBBS blueprints and maps: search, previews, one-click install into the selected instance, and uploads that enter forum moderation.
- Cloud saves for every instance: slots, history, upload, restore with a local backup, pinning and quota display.
- Friends and multiplayer helpers: presence and "playing now" activity, a friends and invites dialog, and `xenon://join?intent=` link handling.

### Fixed
- The shadow jar build now verifies the Kotlin/Okio classes OkHttp needs, so dependency minimization cannot silently drop them.
- Hiding a JFoenix popup twice no longer crashes on a JavaFX listener.
- Deleted or corrupted instances no longer throw while the game list renders or the game launches; they show a clear message instead.
- GitHub release responses that are not a release array now produce a readable error instead of a Gson crash.

### Changed
- Resource previews are limited to three concurrent downloads.

See the [bilingual release notes](release-notes/v1.13.0.md) for details.

## [1.12.1] — 2026-09-26

### Changed
- Mindustry downloads check the MDT File manifest first and use `file.mdtbbs.cn` when that asset is listed.
- Download clients use HTTP/1.1. A handshake reset retries once, rewriting a legacy `d.file.mdtbbs.cn` host to `file.mdtbbs.cn`, then falls back to the GitHub release asset through the existing mirror race.
- The mainland vanilla version list reads `https://file.mdtbbs.cn/api/v1/mindustry/manifest.json` instead of scraping the file-station HTML.

See the [bilingual release notes](release-notes/v1.12.1.md) for details.

## [1.12.0] — 2026-09-18

### Fixed
- Mindustry instances are now stored in the selected game folder (Profile) instead of falling back to the shared `%APPDATA%/Xenon` repository, so a custom folder actually owns the instances imported into it.
- Imported external installations only reuse their data directory when it lives inside the installation folder (Steam/portable); otherwise the instance is isolated instead of silently binding to `%APPDATA%/Mindustry`.
- Renaming an instance moves the directory, rewrites `version.json` and renames the jar; the manifest no longer keeps the old id/jar path, and instances broken that way are repaired automatically.
- HMCL's Minecraft version scan no longer renames Mindustry `version.json` files to `<id>.json`.

See the [bilingual release notes](release-notes/v1.12.0.md) for details.

## [1.11.0] — 2026-08-18

### Added
- Mainland China users now receive the original Mindustry builds from the MDTbbs mirror by default, with Windows, Linux, and macOS archive support.
- Mindustry archives can use bounded HTTP range-based segmented downloads, with an automatic single-stream fallback when the mirror does not support ranges.
- MDTbbs downloads include a `?reques=Xenon+<version>` attribution parameter.

See the [bilingual release notes](release-notes/v1.11.0.md) for details.

## [1.10.0] — 2026-08-17

### Fixed
- Launching a game could crash with a `NullPointerException` when no usable Java runtime could be resolved. The launcher now falls back to its own Java environment, or shows a clear error message instead of crashing.

See the [bilingual release notes](release-notes/v1.10.0.md) for details.

## [1.9.0] — 2026-08-02

See the [bilingual release notes](release-notes/v1.9.0.md) for the complete list of changes.

## [1.8.0] — 2026-07-10

### Added
- Update version root to 1.8.

## [0.1.0] — 2026-05-17

The first public release. Forked from HMCL, Mindustry support layered on top.

### Added — Foundations (W1)
- Repackage `org.jackhuang.hmcl` → `determination.xenon` (4699 occurrences in 848 files).
- Rename modules: `HMCL` → `Xenon`, `HMCLCore` → `XenonCore`, `HMCLBoot` → `XenonBoot`.
- Brand metadata: `Metadata.NAME` = "Xenon", upstream-repo constants for all 5 variants.
- Per-OS data directory: `%APPDATA%\Xenon` / `~/.xenon` / `~/Library/Application Support/Xenon`.
- License header rewritten across 449 files to GPLv3 + Xenon contributors.
- Default theme color → Mindustry orange `#ffa44a`.

### Added — Local launch (W2)
- `MindustryVersion` POJO + `XenonGameRepository` reading `versions/<id>/version.json`.
- `XenonLauncher`: `ProcessBuilder` + `-Dmindustry.data.dir=<.data>`, macOS auto-`-XstartOnFirstThread`.
- `MindustryJavaPicker`: reuses HMCL `JavaManager`, picks lowest JDK ≥ `javaReq`.
- `MindustryImportFlow`: sidebar entry "Import Mindustry jar" → FileChooser → register → launch.

### Added — Variant downloads (W3 / W4)
- Generic `GitHubReleaseClient` with ETag cache + `MirrorSelector` (4 China mirrors + upstream fallback).
- `VanillaVersionList`, `BeVersionList`, `MindustryXVersionList`, `CnArcVersionList`, `FooVersionList`.
- 4-step install wizard: variant → version → naming/isolation → pre-install mods.

### Added — Mods (W5)
- `MindustryLocalMod` + `MindustryModManager`: scan / enable (`.disabled` rename) / disable / delete / install.
- `mod.hjson` parser tolerating bare keys, comments, trailing commas.
- `MindustryModsIndexRepository` against `Anuken/mindustry-mods/master/mods.json`.
- `GitHubDirectInstaller`: input owner/repo → install latest release.

### Added — Saves / schematics / crashes (W6)
- `SaveFileReader` for `.msav` v7 header (mapName / build / wave / playtime / mode).
- `SaveBackupService`: list / backup / restore / rename / delete / export-zip / cross-version copy.
- `SchematicReader` + `SchematicManager` for `.msch` (header tags, import/export, base64).
- `MindustryCrashAnalyzer` + `IssueTemplateBuilder`: classify frames (JVM / MOD / NATIVE), build per-variant issue URL.

### Added — Servers (W7)
- `ServerInstance` / `ServerInstanceManager` / `ServerProcess` for multi-instance management.
- `ServerVersionList` + `ServerJarInstaller` for vanilla / BE / MindustryX server jars.
- `ServerConsoleSession` with `[I]/[W]/[E]` log level parsing and 200-entry command history.
- `ServerAutoRestartPolicy` + `ServerSessionRunner` (graceful stop, restart loop).
- `ServerConfigManager` (auto reload-config), `ServerMapPool`, `ServerModsBridge`.
- `PortChecker` for port-conflict detection.
- `ScriptAgentInstaller` + `ScriptAgentModuleManager` for kts module enable/disable/hot-reload.

### Added — Polish (W8)
- Update endpoint adapted to GitHub Release JSON (`tag_name` + `assets[*].browser_download_url`).
- jpackage tasks: `packageWindows` / `packageMac` / `packageLinuxDeb` / `packageLinuxAppImage` / `packagePortable` / `packageAll`.
- README, CHANGELOG, USAGE docs (this file).

### Removed
- Microsoft / Mojang / Authlib login pipelines.
- Forge / Fabric / Quilt / NeoForge / OptiFine / LiteLoader installers.
- Resourcepacks / Datapacks (Mindustry uses mods instead).
- HMCL's Terracotta multiplayer relay (replaced by Mindustry server management).
- Curseforge / Modrinth / mcbbs / multimc modpack flavours (replaced by `MindustryModsIndexRepository` + `GitHubDirectInstaller`).

### Known issues
- jpackage cross-platform CI not yet wired; `packageAll` runs only the host's target.
- Server console UI (`ServerConsolePage`), mod list UI (`MindustryModListPage`), crash list UI (`MindustryCrashListPage`), ScriptAgent page (`ScriptAgentPage`) — backends complete, JavaFX surfaces in progress (delegated to follow-up workers).
- Dependency-graph sanity check on mod install: shows warning, does not auto-resolve transitive deps.
- HMCL legacy "account" classes still present as type stubs; the visible UI now points at the UUID manager.

### Migration from HMCL
- HMCL settings file `hmcl.json` → `xenon.json`. The first launch creates a fresh empty config.
- HMCL launcher signing key (`META-INF/hmcl_signature`) → `META-INF/xenon_signature`.
- Environment variables `HMCL_*` → `XENON_*`.

[0.1.0]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v0.1.0
[1.8.0]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v1.8.0
[1.9.0]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v1.9.0
[1.11.0]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v1.11.0
[1.12.0]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v1.12.0
[1.12.1]: https://github.com/DeterMination-Wind/Xenon/releases/tag/v1.12.1
