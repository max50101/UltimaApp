# M5 — native capability and recovery reliability

2026-11-19. This increment fixes stale Linux focus capability/discovery and tightens target identity. **M5 remains in progress** for actual Steam workflow and the wider OS/package acceptance matrix. No real user application was paused during this work.

## Changes

- Native capability and the closed Steam catalog are rechecked at most every five seconds using monotonic time. Installing/removing/updating the known native launcher or losing dependency/proc access no longer leaves a permanently cached answer.
- **Retry focus services** explicitly bypasses the short-lived cache. The domain port has a compatible default refresh method; the Linux adapter performs a fresh probe. Retry does not enable a disabled policy.
- Native Steam discovery is separated into `NativeSteamCatalog`. Canonical targets must retain the `ubuntu12_32/steam` layout, be regular executable files and have an ELF header. A Steam-path alias to an unrelated system executable is rejected. Standard per-user Steam aliases remain supported when they resolve to that layout.
- Process-access probing is lazy, so missing proc access is reported as unavailable rather than failing adapter construction. Failure to launch the bounded Python probe is also treated as unavailable.
- Capability loss triggers existing owned-pause release. A denied pause now attempts release of existing owned pauses before reporting unavailable. If CONT is unavailable, journal records remain for later recovery.
- Executable deletion/update does not discard an owned process lease. CONT still uses the existing UID/start/boot identity checks, independently of whether the old executable remains installed.

No database, backend API, sync protocol, dependency or privileged helper was added. The native signal resource, fixed membership rules, profile sharing and informational account history retain their existing behavior.

## Verification

```sh
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :platform:desktop:test :shared:presentation:jvmTest :shared:domain:jvmTest :shared:ui:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

| Affected suite | Passed | Skipped |
| --- | ---: | ---: |
| Desktop platform | 13 | 1 |
| Presentation | 14 | 0 |
| Domain | 10 | 0 |
| UI | 26 | 0 |
| Desktop application | 6 | 0 |
| Total | 69 | 1 |

The desktop artifact and all affected checks passed. New tests verify explicit discovery refresh, timed removal detection with actual fixture resume, dependency loss with retained leases followed by recovery, release after unlinking the executable, catalog alias rejection, and presenter Retry without activation. Native tests use a uniquely copied temporary `sleep` executable and only their own child process. The optional real-session notification test remains skipped. The existing ScrollableTabRow deprecation is unchanged.

Backend/database suites were not rerun because this increment changes no persistence or server implementation. Hosted CI, actual Steam functional testing and a physical OS/package matrix were not run.

## Review and remaining scope

Reviewed cache expiry, explicit refresh dispatch, canonical executable selection, lazy proc access, fail-open release attempts, retained failed CONT leases and structured presenter ownership. Pre-edit snapshots were used because this workspace has no usable Git repository. No source migration or user workspace was modified.

The adapter still advertises only voluntary, best-effort X11 native launcher monitoring. Games, Wayland, Flatpak/Snap, universal launch interception and tamper resistance are not claimed. Crash recovery still requires reopening the same workspace; repairing a missing/denied dependency may be necessary before recovery succeeds. Broader process/app identity and actual Steam side effects remain explicit M5/M0 acceptance work, not completed by fixture tests.

Each new file's exact size and responsibility: [native reliability inventory](M5-native-reliability-files.md).
