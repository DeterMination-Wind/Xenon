# XenonBoot AGENTS.md

Java-8 bootstrap stub (`Main` -> `EntryPoint.main`). Java 8 release enforcement and module isolation are verified by `BootArchitectureRulesTest`.

- `EntryPoint` here is a dummy overwritten by `Xenon/src/main/java/determination/xenon/EntryPoint.java` in the packaged jar; do not add real startup logic here.
- `DOWNLOAD_PAGE` and `EntryPoint`'s HMCL wording are stale upstream leftovers, not Xenon contracts.
- Self-update lives in `Xenon/upgrade/`; JavaFX self-patching lives in `Xenon/util/SelfDependencyPatcher`.
- Run `:XenonBoot:test`.
