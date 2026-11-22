# M5 — Flatpak Steam launcher support

> Current-client fix: the catalog also covers `steamrt64/steam`; see [SteamRT64 regression evidence](M5-steamrt64-fix.md). The results below describe the earlier package-support increment.

2026-11-19. Native and Flatpak Steam ELF launcher discovery and best-effort host-side pause/recovery are implemented. **Actual Steam client workflow acceptance is still pending readiness confirmation.** No real Steam client, game or download was paused during this work. This report updates the earlier native-only support matrix.

## Behavior and architecture

- The existing `steam` logical ID now maps to a set of canonical executable paths. Native and Flatpak installations can coexist; data-directory aliases deduplicate. Saved local policies and published profiles need no migration or remapping.
- The closed catalog adds `~/.var/app/com.valvesoftware.Steam/.local/share/Steam/ubuntu12_32/steam` and its `data/Steam/...` alias. A Flatpak target must remain within the canonical application root, retain the expected `ubuntu12_32/steam` layout and be a regular executable ELF file. Scripts, non-executables and aliases escaping that root are rejected.
- Process enumeration checks both the canonical executable path and same-file identity. The bounded Python STOP operation independently rechecks the executable path and inode identity after opening a pidfd. This prevents a sandbox path that names a different host file from being accepted on path text alone.
- Same-user/start/boot identity checks and write-ahead leases remain authoritative for recovery. CONT deliberately does not require the executable to remain installed: updates/removal must not strand an owned pause.
- UI capability and activation consent now describe native/Flatpak launcher monitoring. Games, Snap, universal launch interception and tamper resistance remain outside scope. Ultima itself must run on the host in X11; sandboxed Ultima and Wayland remain unavailable.
- No `flatpak kill`, process-name/group signal, privileged helper, installed hook, new library, database migration or backend contract was added. The class retains the name NativeSteamCatalog because both discovered launchers are native ELF executables; it is no longer restricted to native packaging.

## Verification

```sh
bash gradlew :platform:desktop:test :shared:ui:jvmTest :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
ULTIMA_FLATPAK_FOCUS_TEST=true bash gradlew :platform:desktop:test --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

Both commands passed. Desktop JAR built. Final affected results: **19 platform tests passed, 1 optional native notification test skipped; 29 UI tests passed** (48 passed total). The platform rerun includes the opt-in physical Flatpak runtime test, so it is not counted twice. Existing ScrollableTabRow deprecation is unchanged. Backend/persistence suites were not repeated because no server, protocol, data or schema code changed; their last passing run is recorded in M5-acceptance.md.

New tests cover simultaneous native/Flatpak discovery, alias deduplication, invalid/escaped launcher rejection, actual fixture pause/recovery through the production catalog for both layouts, and preservation of an unrelated communication-app fixture. Existing dependency-loss, deleted-executable recovery, stale identity, externally stopped process and unsupported-configuration checks still pass.

The opt-in runtime test launches only a uniquely copied `sleep` executable through the installed `com.valvesoftware.Steam` Flatpak runtime. Network and X11/Wayland sockets are disabled. A read-only temporary filesystem grant is scoped to the test fixture; no persistent override or package setting is changed. Host inspection identifies the exact fixture, the production adapter STOPs it, and a fresh adapter recovers the journalled lease with CONT. The test then checks that the process resumed and the journal is empty. The real Steam launcher is not started. The opt-in environment variable participates in Gradle task inputs and forces execution rather than returning a cached result.

On this PC: elementary OS 8.1 / Ubuntu 24.04.3 base, X11; user-installed `com.valvesoftware.Steam` 1.0.0.87, x86_64/stable, `org.freedesktop.Platform/x86_64/26.08` runtime. A read-only invocation of the compiled production catalog detected exactly:

```text
/home/maks/.var/app/com.valvesoftware.Steam/.local/share/Steam/ubuntu12_32/steam
```

This confirms real installation discovery and host-to-sandbox signal feasibility. It does not establish how the full Steam UI, network operations or launch-while-active behave when its launcher is paused.

## Use and remaining acceptance

Run the updated desktop app, open Focus, and choose **Retry focus services**. The Steam mapping now includes the installed Flatpak launcher. Save the rule; activation continues to require the normal pause warning and explicit consent. Existing saved Steam selections work without reinstallation.

Before the live check, save work and stop games/downloads. With readiness confirmed, launch Steam and verify actual launcher pause/resume, time/task release, override, disable, normal close and controlled crash/reopen recovery. Record client/network side effects and launch races. M5 is not marked fully accepted until its actual-client criteria are demonstrated. Native package, other distributions and physical Wayland/Snap support are not inferred from the Flatpak fixture.

## Review and research

Source comparison used the pre-edit snapshot because no usable Git repository is present. Reviewed closed target selection, canonical root containment, deduplication, native compatibility, same-file checks, failed-lease retention, opt-in fixture cleanup, truthful UI consent and unchanged shared-policy identity. No unrelated source change or sensitive logging was introduced.

Flatpak installation metadata and sandbox/instance behavior were checked against the [Flatpak command reference](https://docs.flatpak.org/en/latest/flatpak-command-reference.html); package layout was inspected locally and against the [Flathub Steam package source](https://github.com/flathub/com.valvesoftware.Steam). Local installed files and the runtime fixture are the acceptance evidence for this host.

New-file names, exact byte sizes and responsibilities: [inventory](M5-flatpak-files.md).
