# M6 completion — new-file inventory

Paths are repository-relative; sizes are bytes. Existing-file changes and checks are described in [the completion report](M6-complete.md). Generated build artifacts/fixtures are excluded.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/SharedFiles.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/SharedFiles.kt) | 710 | Wire contracts for receive codes, account grants, access state and per-device save summaries. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TextReceipt.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TextReceipt.kt) | 350 | Bounded persisted-text receive acknowledgment and source query contracts. |
| [backend/src/main/resources/db/migration/V10__shared_inbox.sql](../../backend/src/main/resources/db/migration/V10__shared_inbox.sql) | 1032 | Additive PostgreSQL grant/code/per-device receipt tables and text receive timestamp. |
| [backend/src/main/kotlin/app/ultima/server/FileSharingService.kt](../../backend/src/main/kotlin/app/ultima/server/FileSharingService.kt) | 7323 | Account invitation, immutable grant, per-chunk authorization, revoke and saved-report policy. |
| [backend/src/main/kotlin/app/ultima/server/persistence/FileSharingRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/FileSharingRepository.kt) | 1071 | Typed persistence boundary for code bindings, grant ownership, quotas and receipts. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgFileSharingRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgFileSharingRepository.kt) | 6402 | Parameterized PostgreSQL sharing persistence within the existing transaction session. |
| [backend/src/main/kotlin/app/ultima/server/http/FileSharingRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/FileSharingRoutes.kt) | 2034 | Authenticated bounded HTTP adapters for sharing, chunks and account grant operations. |
| [backend/src/test/kotlin/app/ultima/server/FileSharingServiceTest.kt](../../backend/src/test/kotlin/app/ultima/server/FileSharingServiceTest.kt) | 11154 | Real PostgreSQL security, quota, replay, reciprocal-lock and receipt acceptance regressions. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTextReceipts.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTextReceipts.kt) | 2582 | Durable text receive acknowledgment and source polling with bounded backoff. |
| [kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopFileSharing.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopFileSharing.kt) | 6831 | Client grant cache, ephemeral receive codes and offline-replayable revocation commands. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/15.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/15.sqm) | 850 | SQLite schema-16 sharing/receipt migration preserving existing records. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Sharing.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Sharing.sq) | 903 | Account-scoped grant cache, shared-download markers, notices and revoke queue queries. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/TextReceipts.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/TextReceipts.sq) | 783 | Persisted text receipt status, retry backoff and bounded pending/source queries. |
| [kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FileSharing.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FileSharing.kt) | 569 | Platform-neutral invitation and grant presentation models. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FileSharingPanel.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FileSharingPanel.kt) | 5255 | Explicit sharing-source/code form, receive-code display and confirmed grant revocation UI. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/FileSharingUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/FileSharingUiTest.kt) | 3662 | Verifies explicit account sharing actions and revoke confirmation; captures layout fixture. |
| [backend/scripts/test-restore.py](../../backend/scripts/test-restore.py) | 11764 | Executable disposable PostgreSQL/blob restore rehearsal and integrity/permission checks. |
| [docs/implementation/M6-complete.md](../../docs/implementation/M6-complete.md) | 9700 | Final behavior, architecture, verification evidence, migration limits and readiness boundary. |
| [docs/implementation/M6-complete-inventory.md](../../docs/implementation/M6-complete-inventory.md) | 4846 | Exact new-file names, byte sizes and responsibilities for the completed M6 increment. |
