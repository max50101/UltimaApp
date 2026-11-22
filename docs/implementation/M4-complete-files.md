# M4 completion — new files

Paths are repository-relative; sizes are bytes. Existing-file changes are described in [completion report](M4-complete.md).

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/8.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/8.sqm) | 691 | Forward migration for reminder routing, workspace view lock and recovery staging. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/ReminderSync.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/ReminderSync.sq) | 869 | Reminder transport queries, recipient metadata and durable reconciliation notices. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Recovery.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Recovery.sq) | 884 | Workspace lock and bounded snapshot staging/progress/archive queries. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlReminderSync.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlReminderSync.kt) | 13820 | Revisioned reminder transport retaining recipient delivery evidence. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlSyncRecovery.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlSyncRecovery.kt) | 5478 | Atomic snapshot installation preserving local drafts, operations and native history. |
| [kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/DesktopWorkspaces.kt](../../kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/DesktopWorkspaces.kt) | 2862 | Nonsecret workspace selection persistence and cancellable directory picker. |
| [kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/WorkspaceTest.kt](../../kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/WorkspaceTest.kt) | 1449 | Workspace selection persistence, invalid-path fallback and environment override checks. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/M4CompletionUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/M4CompletionUiTest.kt) | 2799 | Locked-view masking, recipient choice and recovery-confirmation regressions. |
| [docs/implementation/M4-complete.md](../../docs/implementation/M4-complete.md) | 7150 | Current M4 signoff, acceptance evidence, operating limits and verification. |
| [docs/implementation/M4-complete-files.md](../../docs/implementation/M4-complete-files.md) | 2577 | Exact new-file byte sizes and responsibilities for this completion increment. |
