# Xenon AGENTS.md

JavaFX UI and preserved HMCL shell. `api.github.com` prohibition, `jna-platform` test-only, `.data` delegation, `setAppUserModelID` guard, Win11 shell hooks, and `addOpens`/`runtimeCriticalClasses` presence are enforced by `XenonArchitectureRulesTest`.

## UI & shell contracts

- Keep the HMCL shell (`DecoratorAnimatedPage` + `AdvancedListBox` + `TabHeader`/`TransitionPane`) and route all Mindustry navigation through `MindustryRoutes`.
- Opening `MindustryServerDetailPage` must not start the server; `MindustryServerConsolePane` creates the runner only on Start.
- Delegate download/server/JDK logic to Core (`MindustryJavaPicker`/`JavaManager`); keep UI copy in i18n bundles, not inline literals.
- Mod browser ranking comes from `remote/mod-ranking.json` (`scripts/mod-ranking/generate.mjs`, `config.json`).
- Before reflecting into a new JavaFX/JDK internal package, add it to `addOpens` in `Xenon/build.gradle.kts`.
- `WindowsNativeUtils.getWindowHandle` tries `user32!FindWindowW` first because `privateLookupIn(Window.class, ...)` fails without `javafx.stage` open.

## Self-updater traps

- Self-update lives in `upgrade/{UpdateChecker,UpdateHandler,IntegrityChecker}` using `Metadata.XENON_UPDATE_URL` (override: `-Dxenon.update_source.override`).
- Jar updates must keep the `--apply-to <installed jar>` handover (`installJar`); launching directly from `%TEMP%` silently reverts on next launch.
- `installJar` must not run for the single-file bundle (`Xenon.bundle` / `app/Xenon.cfg`). Unwritable launcher directories must fail with the manual-download hint—never run from temp.

## Tests

- Run `:Xenon:test` and `:Xenon:checkTranslations`; keep new tests headless-friendly where possible.
