# M5 — current Steam launcher detection fix

2026-11-19. Fixed a confirmed catalog mismatch: running Steam on this host uses `steamrt64/steam`, while the adapter only searched for `ubuntu12_32/steam`. The older executable still exists, so capability could appear available while no active launcher matched. Earlier package-layout fixtures missed this current-client variation.

## Fix

Both exact layout names are now allowlisted at the existing native and per-user Flatpak roots. ELF/executable, canonical Flatpak-root containment, inode, pidfd, UID/start/boot and write-ahead recovery checks are unchanged. Neither arbitrary process names nor descendants/webhelpers/games were added. Existing Steam selections require no settings migration.

Zero owned pauses now produce an explicit waiting message and the Focus title “Waiting for Steam launcher”; this is distinct from the state with a verified owned pause. The adapter continues monitoring for a supported launch rather than treating absence as a dependency failure.

## Evidence and checks

Read-only host process inspection found two running `steam` processes whose executable is `/home/maks/.var/app/com.valvesoftware.Steam/.local/share/Steam/steamrt64/steam`. A discovery regression including old/current native and Flatpak layouts failed on the old implementation, then passed after the fix. A read-only invocation of the compiled catalog/process scanner now matches both actual running launchers. No real Steam process was signaled.

```sh
ULTIMA_FLATPAK_FOCUS_TEST=true bash gradlew :platform:desktop:test :shared:ui:jvmTest :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

Final checks passed: 20 platform tests and 32 UI tests (52 passed), one optional native notification test skipped, desktop JAR built. Fixtures cover pause/recovery for all four old/current package/layout combinations, unaffected unrelated processes and alias deduplication. The installed Flatpak runtime test now uses a temporary `steamrt64/steam` fixture and verifies host STOP/CONT and journal recovery. Waiting-state native/UI regressions pass. Existing ScrollableTabRow warning remains. Backend/persistence checks were not rerun because those boundaries are unchanged.

The selected local rule was observed disabled through a read-only SQLite query. It was left unchanged; this may reflect disabling it after the attempted test. After restarting the updated app, retry focus services and activate the saved rule through the existing confirmation. A time condition already satisfied or today's override still releases apps according to the rule. Live Steam UI/network/game behavior remains unverified and is not inferred from matching or isolated signal fixtures.

Reviewed the five changed Kotlin files against a pre-edit snapshot because no usable Git repository is available. No additional dependency, migration, helper, user-data mutation or signal-script change was introduced. Source research used [Valve's Steam Linux tracker](https://github.com/ValveSoftware/steam-for-linux/issues/13597) for the SteamRT64 layout; local process identity is the evidence for the diagnosed mismatch.

## New file inventory

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [docs/implementation/M5-steamrt64-fix.md](../../docs/implementation/M5-steamrt64-fix.md) | 3522 | Root cause, regression evidence, current launcher support, operating instructions and remaining live-client limit. |
