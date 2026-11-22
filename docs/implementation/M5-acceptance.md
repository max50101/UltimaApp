# M5 — acceptance status

> Flatpak update: Steam is installed on this PC as Flatpak. Discovery and installed-runtime fixture verification are now implemented; see [Flatpak support](M5-flatpak.md). The test totals below describe the earlier acceptance increment.

2026-11-19. The current implementation includes local focus rules, account publication/import, immutable activity synchronization, native capability/recovery handling and the task-selection usability work below. **The milestone remains in progress: actual native Steam workflow acceptance is not demonstrated.** This report supersedes the remaining-work lists in the historical M5 increment reports.

## This increment

The Focus task selector now searches task titles, offers a selected-only view, shows selected/result counts and virtualizes rows in a bounded list. Filtering never changes policy membership; missing/deleted selected IDs remain visible and persist until explicitly removed. While active, the list shows the fixed selected membership, editing is disabled, and removal has a task-specific accessible name and the existing confirmation. Task labels wrap and controls remain usable in a narrow window with 180% text sizing.

FocusTaskSelection owns only transient view state. FocusRuleEditor still owns the draft callback; presentation/domain/persistence ownership is unchanged. No dependency, migration, backend contract, OS helper or system configuration was added.

Native acceptance tests now verify that unsupported/unknown sessions, sandbox status and missing signal support neither pause an exact matching fixture nor acquire ownership. Unavailable proc access and unknown application selection cannot reach process scanning/signaling. These are adapter guard tests with injected conditions, not claims of physical Wayland/Flatpak/Snap support.

## Verification on this host

```sh
bash gradlew :shared:ui:jvmTest :platform:desktop:test :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
python3 backend/scripts/test-postgres.py --clients
bash gradlew :shared:ui:jvmTest --tests '*FocusScreenTest*' --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

| Check | Passed | Skipped |
| --- | ---: | ---: |
| Full shared UI suite | 29 | 0 |
| Desktop platform | 15 | 1 |
| Backend regression/integration | 19 | 0 |
| Shared data, including two-client integration | 55 | 0 |
| Total distinct tests across these suites | 118 | 1 |

Desktop JAR and server distribution build passed. The final Focus-only rerun covers nine tests and captures `kmp/shared/ui/build/reports/m5-focus-large-text.png`; it does not add nine to the total. The optional native notification check remains skipped. Existing ScrollableTabRow deprecation is unchanged. PostgreSQL checks use a disposable container and fresh schemas; application data is untouched.

New UI checks exercise 2,000 tasks, hidden and missing selection preservation, selected-only filtering, keyboard Space selection, narrow/large-text layout, active fixed membership, accessible removal and explicit confirmation. Prior ANY/ALL, DST/midnight, offline release, crash recovery, permission loss, remote completion/reopen, publication/import and audit tests remain the evidence linked from earlier reports. No actual user application was paused.

## Acceptance matrix

| Criterion | Evidence / status |
| --- | --- |
| ANY/ALL and fixed selected membership | Domain/presenter tests; persisted rule and UI checks. Implemented. |
| Offline time release, timezone/DST, midnight override reset | Domain/presenter/calendar tests in M5.md. Implemented. |
| Remote completion and reopening after sync | Real two-client integration, rerun with PostgreSQL. Implemented. |
| Rule distribution, disabled import, source ownership and retry | Backend/data/UI tests; M5-sharing.md. Implemented. |
| Immutable account activity and recovery/retry | Backend/data/UI tests; M5-audit.md. Implemented. |
| Native pause, resume, owned-lease crash recovery and capability loss | Real isolated process fixtures; M5-native-reliability.md. Implemented, fixture verified. |
| System/emergency apps excluded | Closed Steam-only policy validation plus unknown-app/unsupported guard checks. No arbitrary target or process-group route. |
| Large task selection and keyboard/text scaling | 2,000-task selection and 180% text/keyboard UI tests in this increment. Native screen-reader audit is still a readiness check. |
| Actual native Steam launcher workflow | **Not verified: the installed Steam variant is Flatpak. Its actual client workflow still awaits a controlled live test.** |
| Physical Wayland/Snap / wider OS matrix | Unsupported; no protection claim. Physical platform assessment remains M0/M6D work. Guard tests do not substitute for it. |

Measured development host is elementary OS 8.1 / Ubuntu 24.04.3 base, X11. Neither standard per-user native Steam executable nor a `steam` command was found. A later Flatpak inspection confirmed `com.valvesoftware.Steam` 1.0.0.87 is installed. No package was installed.

## Remaining real Steam acceptance

After readiness confirmation and any interactive Steam setup, record the launcher/package version and canonical executable. Save work, avoid active downloads/games, and activate focus through its explicit consent dialog. Verify the native launcher pauses; release through task completion, time, override, disable and normal close; verify launch-while-active is best effort. Record launcher/network side effects and successful recovery. Test crash recovery only in a controlled session, reopening the same workspace afterward. If behavior is unsuitable, keep protection unavailable or revise the adapter before claiming support.

Games, universal launch prevention, Wayland, Snap, owner-resistant enforcement and autonomous crash recovery are not advertised. No stronger helper is installed. Existing crash recovery requires reopening the same workspace; missing/denied dependencies may require repair first.

## Live Steam test, 2026-11-21 — pause rejected

Run with the owner at the PC. Host: elementary OS, X11, Steam Flatpak `com.valvesoftware.Steam` 1.0.0.87, launcher `steamrt64/steam`. The focus rule was activated through its consent dialog while Steam was open with no download or game.

| Check | Result |
| --- | --- |
| Launcher processes stopped | Yes. Both `steamrt64/steam` processes were in the stopped state and stayed so on a recheck 8 seconds later. |
| Ownership journaled | Yes. `focus-processes` listed exactly those two processes with start time and boot ID. |
| Other processes affected | None stopped. Eight `steamwebhelper` processes kept running, as designed. |
| What the user saw | The Steam window kept responding. Starting a game did not work and gave no explanation. |
| Owner verdict | Rejected as confusing. |

Release paths (task completion, time, override, disable, close) and crash recovery were not exercised in this session, because the approach was rejected first. The owner chose to replace the pause with close-and-keep-closed; see ADR-027. M5 acceptance therefore remains open until that replacement is implemented and tested live. Automated checks rerun the same day before the test: 20 platform tests and 10 focus UI tests passed, 1 optional native notification test skipped.

## Live Steam test, 2026-11-21 — close and keep closed (ADR-027), partial

Run with the owner at the PC on the build described in [M5-close.md](M5-close.md). Same host and Steam package as above. Evidence is a read-only process watcher (0.5 s resolution) plus the workspace focus history. **The owner accepted M5 on 2026-11-21 with the open rows below not run live** (see “Owner acceptance”).

| Check | Evidence | Result |
| --- | --- | --- |
| Activate closes Steam | Activated 14:08:12 through the consent dialog; every Steam process gone by 14:08:15. | Pass |
| Reopening is closed again | Steam started 14:08:20 and 14:08:27; gone again within 3 to 5 s each time. | Pass |
| Normal Ultima close stops the closing | Ultima closed 14:08:45 with the rule active; Steam started 14:09:50 and stayed open. | Pass |
| Disable stops the closing | Disabled 14:10:39; Steam started 14:10:43 and stayed open. | Pass |
| Game marker | With a game running, a `reaper` process existed beside the launcher and disappeared when Steam closed. | Marker confirmed; refusal of activation not exercised |
| No process left suspended | No stopped launcher at any point; `focus-processes` stayed empty. | Pass |
| Release by override, task completion and time | Not run live. Presenter tests; same stop-closing path as Disable. | Accepted without live run |
| Activation refused while a game runs | Not run live. Presenter and fixture tests. | Accepted without live run |
| Hold while a game runs (added after finding 2) | Not run live. Fixture test. | Accepted without live run |
| Kill Ultima mid-block, then start Steam | Not run live. Nothing is suspended or journaled, so there is no state to recover. | Accepted without live run |

Findings:

1. **Duplicate history rows (fixed).** Each close was recorded twice, one second apart, because Steam replaces its launcher process while starting. A close is now reported once, when the application is gone; fixture test added. The five `APP_CLOSED` rows from 14:08 in this workspace predate the fix.
2. **Steam closed with a game running when Ultima started.** Ultima was started at 14:10:32 with the rule still active while a game was running. It closed Steam and the game without a prompt; the client took 8 s to exit, close to the 10 s force limit. The owner decided the same day to hold the close while a game runs; implemented and recorded as an amendment to ADR-027. It was not rechecked live.
3. **A close interrupted by Disable is not recorded.** In the same sequence focus was disabled at 14:10:39, two seconds before Steam finished exiting, so no history row was written for that close.

### Owner acceptance

Offered a scripted live run of the open rows or acceptance as is, the owner chose to accept M5 as is on 2026-11-21. M5 is marked accepted in ROADMAP.md on that basis. The rows marked “Accepted without live run” rest on automated tests only; if any misbehaves in daily use, treat it as an M5 defect, not new scope.

## Review

Reviewed the source against the pre-edit snapshot (no usable Git repository), draft membership preservation, stable lazy row IDs, active edit restrictions, semantics, guard failures and test child cleanup. No unrelated source change, sensitive logging, dependency or database change was introduced. Broader native screen-reader and physical package/OS acceptance remain explicitly unverified.

New files, exact byte sizes and responsibilities: [inventory](M5-acceptance-files.md).
