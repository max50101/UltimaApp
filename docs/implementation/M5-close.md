# M5 — close and keep closed (ADR-027), plan steps A1 and A2

2026-11-21. Implements Phase A1 and A2 of [remaining-plan.md](remaining-plan.md). A3 ran partially and the owner accepted M5 the same day; see [M5-acceptance.md](M5-acceptance.md).

## A1 — Focus screen no longer redraws every second

`FocusPresenter` marked the state busy around its one-second background refresh, which disabled and re-enabled every Focus control twice a second. Only user intents mark `busy` now; the refresh keeps the same error handling. A presenter test runs the loop idle for two further refreshes and sees no new state, and sees `busy` during an intent.

## A2 step 1 — close mechanism, measured on the real client

Host: elementary OS, X11, Flatpak `com.valvesoftware.Steam` 1.0.0.87, launcher `steamrt64/steam`, no game running. Steam was restarted between tries and left running afterwards.

| Method | Result |
| --- | --- |
| (a) Steam's own request, `flatpak run com.valvesoftware.Steam -shutdown` | Whole client gone within 4 s, exit code 0. But it starts a second sandbox, is Flatpak-specific, and with no client listening it ran a full client bootstrap for 20 s before exiting. |
| (b) SIGTERM to the two identified launcher processes | Whole client (launchers, 6 web helpers, sandbox) gone within 3 s; Steam's log records its own `Shutdown`. |
| (c) `flatpak kill` | Everything gone within 1 s, no shutdown logged. Flatpak only. |
| Force check: SIGKILL to the two launchers only | Launchers gone at once; the web helpers and sandbox exited by themselves within 8 s. |

**Chosen: (b), then SIGKILL of the same processes after a bounded 10 s wait.** It is as gentle as (a) in effect (Steam runs its shutdown path), reuses the existing exact-identity pidfd path for native and Flatpak alike, executes nothing by name, and cannot start Steam during a launch race, which (a) can. (c) is not needed because killing the launchers already takes the helpers down.

Not measured live: the game marker. Steam's `reaper` wrapper exists beside the launcher in both layouts on this host, and the adapter treats a running `reaper` there as “a game is running”, but no game was started for this step. Confirm it in A3.

## A2 — what changed

- **Domain (`Focus.kt`):** `FocusEnforcement.pausedProcesses` became `keptClosed` (selected applications not running now) plus `closedNow` (this call found the application gone after closing it). `FocusEnforcer` gained `gameRunning`. `FocusRepository` gained `record` and `FocusCalendar` gained `clock`.
- **Adapter:** `LinuxFocusEnforcer` closes as described above and keeps the catalog, identity checks and unsupported-session guards unchanged. `release` forgets pending closes and still resumes journaled pauses from an older build; new code journals nothing. `focus_signal.py` sends TERM, KILL or CONT instead of STOP or CONT.
- **Presenter:** activation is refused while a game runs; each close is recorded once as `APP_CLOSED` and its local time is kept in `FocusState.lastClosed` (this session only).
- **UI:** consent dialog, rule description and status titles (“Closing Steam”, “Steam is kept closed”) describe closing; the last close time is shown; history labels the new event.

## Deviations from the plan

1. **Server change.** The plan says no server change, but the backend only accepts a fixed list of history actions and would reject the new one. `APP_CLOSED` was added to that list in `FocusAuditHandler`. An older backend rejects these uploads and the client shows its existing “update the backend, then retry” notice. No protocol type, migration or database change.
2. **History without a revision bump.** The existing audit path saves the whole policy and raises its revision. Doing that on every close would invalidate a shared-rule review in progress, so `FocusRepository.record` inserts only the history row through the existing query.

## Verification

```sh
ULTIMA_FLATPAK_FOCUS_TEST=true bash gradlew :shared:presentation:jvmTest :platform:desktop:test :shared:ui:jvmTest :apps:desktop:jvmJar :apps:desktop:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
python3 backend/scripts/test-postgres.py --clients
```

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Desktop platform, including the installed Flatpak runtime fixture | 21 | 1 (optional native notification) |
| Shared presentation | 18 | 0 |
| Shared UI | 40 | 0 |
| Backend (disposable PostgreSQL) | 35 | 0 |
| Shared data | 66 | 0 |

Desktop app tests and the desktop JAR build passed. Fixtures cover close and re-close, all four native/Flatpak layout combinations with an unrelated process untouched, force only after the bounded wait, release forgetting a pending close, stale identity, denied signals, unsupported sessions, legacy journal resume, game detection and refused activation.

## Remaining risks

- Release by override, task and time, refusal and hold with a real game, and kill mid-block were not run live; the owner accepted them on automated tests.
- Hold while a game runs (owner decision after the live run, ADR-027 amendment): a rule that blocks during a running game waits and closes Steam when the game ends. Fixture tested, not rechecked live. A game started in the short window between a Steam launch and its close would also hold the close.
- The last close time is not kept across an Ultima restart.
