# M2 new-file inventory

Sizes are bytes at final source review. Existing-file changes are summarized in the M2 report.

| File | Bytes | Purpose and responsibility |
|---|---:|---|
| `docs/implementation/M2.md` | 6293 | M2 delivery evidence, architecture choices, checks and remaining gates |
| `kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTaskRepository.kt` | 6024 | Transactional revision checks, task ordering, compensating Undo and atomic outbox writes |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/3.sqm` | 1020 | Forward migration from M1: guest identity, task storage, pending operations and indexes |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Tasks.sq` | 949 | Typed account-scoped task, identity and outbox queries |
| `kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/TaskRepositoryTest.kt` | 8804 | SQLite persistence, migration, ordering, conflict, atomicity and large-board integration tests |
| `kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Tasks.kt` | 3608 | Task model, validation, status/focus rules and repository/use-case contracts |
| `kmp/shared/domain/src/commonTest/kotlin/app/ultima/domain/TaskRulesTest.kt` | 1461 | Calendar, input-limit and focus-completion business tests |
| `kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/TaskBoardPresenter.kt` | 7748 | Board intents, filtering, draft/drag state, busy/error handling and explicit rejected-move retry |
| `kmp/shared/presentation/src/commonTest/kotlin/app/ultima/presentation/TaskBoardPresenterTest.kt` | 4645 | Draft, intent, filter, cancellation and retry presentation regressions |
| `kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TaskOperation.kt` | 481 | Serializable durable task operation payload for the local outbox |
| `kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/TaskBoardScreen.kt` | 21013 | Responsive native board, task editor, accessible controls and pinned drag/autoscroll behavior |
| `kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/TaskBoardUiTest.kt` | 7472 | Native Compose keyboard, pointer, offscreen drag, large-board and large-text interaction tests |
| `docs/implementation/M2-files.md` | 2258 | Per-file size and responsibility report |
