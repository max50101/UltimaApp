# Desktop development guide

The Linux desktop remains the `:apps:desktop` Compose application. Its shared domain/repository interfaces, state-holder pattern and manual dependency wiring are retained. Android implementation is still deferred; this refactor is verified on JVM/Linux.

## Application lifetime

Paths in this table are relative to `src/jvmMain/kotlin/app/ultima/desktop/`.

| File | Responsibility |
| --- | --- |
| `Main.kt` | Resolve nonsecret workspace preferences, construct the controller and open the application. |
| `DesktopApplication.kt` | Render the window, toolbar/loading states and close/switch/logout confirmations; send controller actions. |
| `DesktopController.kt` | Publish application state, serialize workspace transitions and scope all presenter/intent coroutines. |
| `WorkspaceSession.kt` | Define the running-workspace/factory interfaces and Open/Logout/Retry actions. |
| `DesktopSessionFactory.kt` | Construct repositories, presenters, sync and native adapters once for the chosen directory. |
| `DesktopSession.kt` | Run services, wait for pairing before loading locked content, and coordinate task-completion timer prompts. |
| `DesktopResources.kt` | Own the canonical directory, exclusive lock, SQLite driver and HTTP transport; clean up partial opens and normal closure. |

The controller cancels and joins both background workers and in-flight intents before logout or resource closure. A worker failure releases the directory before waiting for Retry/Open. All close operations are attempted; secondary close failures are suppressed onto the original failure. A cancelled open closes resources that were already acquired. A second instance cannot acquire the same workspace lock.

`WorkspaceSelection` is a small platform interface for nonsecret remembered-directory selection. `WorkspaceSessionFactory` and `WorkspaceSession` are the lifecycle boundaries used by both the real composition root and deterministic controller tests. Existing domain ports remain the boundary for tasks, timers, reminders, credentials and sync; there is no extra repository/DI framework.

## Shared desktop-facing code

- `shared/presentation`: state/intent contracts live in `ActivityState.kt`, `ServerState.kt` and `TaskBoardState.kt`. Presenters handle commands and state updates. `ActivityMonitor` owns periodic recovery, checkpointing, availability checks and claim-before-native-submission processing under the existing presenter mutex.
- `shared/ui`: workspace navigation/status, persistent timer/history, reminder list/editor, task columns/cards/editor, pairing form and task conflict card have separate components. Screen roots compose these components. Geometry, pointer handling, focus and lazy-item pinning remain in UI. Form drafts remain remembered at screen scope, preserving field lifetime and connection-reset keys. Labels, semantics and test tags are retained.
- `shared/data`: `SqlServerSync` coordinates account connection and sync. `SqlTaskSync` owns transaction-scoped task application, conflict mapping/resolution and queueing. `TaskSyncTransport` freezes exact task requests, sends them outside SQLite transactions and reconciles replies. `SnapshotRecovery` resumes bounded downloads and invokes the existing atomic `SqlSyncRecovery` installer. Reminder and time sync remain separate collaborators using the same gate/dispatcher and schema.
- `platform/desktop`: Linux credentials/notifications/clock and workspace selection retain their platform boundary.

Production Kotlin in these desktop-facing source sets was formatted using the Kotlin language style of [ktfmt](https://kotlin.github.io/ktfmt/). The standalone formatter was downloaded to `/tmp` for this task; no runtime dependency, Gradle formatting plugin or global IDE setting was added. No backend code, SQL migration, wire contract or mobile-specific implementation was changed.

## Verification

```sh
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:ui:jvmTest :shared:presentation:jvmTest :shared:domain:jvmTest :platform:desktop:test --no-daemon
python3 backend/scripts/test-postgres.py --clients
```

Verified on 2026-11-18:

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Desktop application lifecycle | 4 | 0 |
| Shared UI | 20 | 0 |
| Shared presentation | 10 | 0 |
| Shared domain | 6 | 0 |
| Desktop platform | 5 | 1 |
| Shared data including PostgreSQL-backed desktop sync | 46 | 0 |
| Backend regression | 17 | 0 |
| Total | 108 | 1 |

The four lifecycle tests cover switch cancellation/join order including an in-flight intent, logout-before-locked-reopen order, failed-worker cleanup before retry, and real duplicate-open rejection/lock release. Existing tests cover task moves/Undo, timer continuity, recipient-only reminders, pairing/logout, server shutdown and interrupted snapshot recovery. UI tests exercise extracted components; rendered desktop board, conflict review and locked workspace were inspected.

The optional real-session native-notification test remains skipped; a full graphical OS/keyring matrix and hosted CI were not run. An initial new-test compile failed on Kotlin's `Path`/`+=` overload and was corrected to `add` before the final passing run. The existing ScrollableTabRow deprecation remains a warning.

Final review used pre-edit source snapshots and a formatter-normalized comparison because the workspace has no usable Git repository. Existing source changes outside the structural extraction are formatting-only. No running user workspace or production database was modified. Run instructions remain in the [root README](../../../README.md#desktop). Every new file's exact byte size and responsibility is in the [refactor inventory](../../../docs/implementation/desktop-refactor-files.md).

The desktop header groups workspace actions in `WorkspaceMenu`, supplied by DesktopApplication through the shared workspace header slot. Timer controls remain in `PersistentTimer`; directory selection and switch/logout confirmations remain root-owned. See [header redesign](../../../docs/implementation/desktop-header.md) for screenshots, checks and file inventory.

Time, Reminders, Server and Focus use scoped utility-screen styling from ScreenComponents. Task board and application chrome retain their existing styling. Screen state and confirmation ownership are unchanged; see [utility screen redesign](../../../docs/implementation/utility-screens.md) for previews, verification and new-file inventory.
