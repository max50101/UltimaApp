# M3 new-file inventory

Sizes are bytes at final source review. Existing module/build/root/context/README changes are summarized in M3.md.

| File | Bytes | Purpose and responsibility |
|---|---:|---|
| `kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/TimeTracking.kt` | 3762 | Clock/session/segment contracts, elapsed recovery rules, timer use cases and explicit task-completion choice |
| `kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Reminders.kt` | 1601 | Reminder models, delivery states and repository/calendar/notification capability ports |
| `kmp/shared/domain/src/commonTest/kotlin/app/ultima/domain/TimeRulesTest.kt` | 2442 | Sleep/clock-jump/reboot/finalized-segment and completion-choice business tests |
| `kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TimeOperations.kt` | 822 | Serializable timer, segment and reminder pending-operation snapshots |
| `kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlLocalIdentity.kt` | 413 | Reuse the persisted guest identity and stable local-device UUID across repositories |
| `kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTimerRepository.kt` | 7799 | Transactional timer lifecycle, immutable final segments, checkpoints, totals/history and atomic outbox writes |
| `kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlReminderRepository.kt` | 5746 | Transactional scheduling, cancellation, claims, interrupted-delivery recovery, retry and orphan cleanup |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/4.sqm` | 1948 | Forward M2-to-M3 migration preserving task operations and adding time/reminder/device storage |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Outbox.sq` | 328 | Generic transactional pending-operation writes and aliased entity metadata reads |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Time.sq` | 1690 | Typed timer/session/segment and expandable history/total queries |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Reminders.sq` | 946 | Typed reminder schedule/state, due-claim, orphan and expandable list queries |
| `kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/TimeReminderRepositoryTest.kt` | 10609 | Timer/reminder persistence, migration, conflict, atomicity, recovery, deduplication and history expansion integration tests |
| `kmp/shared/data/src/jvmTest/resources/m2-schema.sql` | 1252 | Immutable pre-M3 schema fixture for verifying owner/task/pending-operation preservation |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxTime.kt` | 2517 | Sleep-aware Linux uptime/boot clock and JDK timezone/DST resolution/formatting |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxNotifications.kt` | 2983 | Nonblocking capability checks and safe freedesktop notification-tool submission with cancellation cleanup |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/DesktopTimeTest.kt` | 1512 | Native clock comparability, calendar validation and DST gap/overlap tests |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/NativeNotificationsTest.kt` | 805 | Opt-in real graphical-session notification capability/submission integration test |
| `kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/ActivityPresenter.kt` | 9826 | App-owned timer/reminder polling, drafts, navigation, state/errors, history expansion and completion follow-up |
| `kmp/shared/presentation/src/commonTest/kotlin/app/ultima/presentation/ActivityPresenterTest.kt` | 6838 | Denied capabilities, claimed submission, retained drafts, persistent navigation and explicit timer-stop tests |
| `kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/DesktopWorkspaceScreen.kt` | 15318 | Native Tasks/Time/Reminders navigation, persistent timer, history, delivery states and reminder/completion dialogs |
| `kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/DesktopWorkspaceUiTest.kt` | 4449 | Native navigation, persistent timer, task actions, capability/estimate states and explicit completion-choice UI tests |
| `docs/implementation/M3.md` | 7214 | Delivery, migration/dependency rationale, verification evidence and remaining limitations |
| `docs/implementation/M3-files.md` | 4317 | Per-file size and responsibility report |
