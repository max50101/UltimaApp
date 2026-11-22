# M6 file receipts — new-file inventory

Paths are repository-relative; sizes are bytes. Existing-file changes and test evidence are in [the implementation report](M6-receipts.md). Temporary fixtures and generated build artifacts are excluded.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FileReceipt.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FileReceipt.kt) | 455 | Additive saved-report and bounded query DTOs; defines receipt semantics without local paths. |
| [backend/src/main/resources/db/migration/V9__file_saved_receipts.sql](../../backend/src/main/resources/db/migration/V9__file_saved_receipts.sql) | 290 | Adds durable server verification and immutable receipt metadata; backfills existing READY uploads. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/14.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/14.sqm) | 517 | SQLite schema-15 receipt queue/watch migration and safe existing-file backfill. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FileReceipts.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FileReceipts.sq) | 1109 | Account-scoped receipt persistence, pending/watch selection, acknowledgment and retry queries. |
| [kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/SqlFileReceipts.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/SqlFileReceipts.kt) | 3148 | Authenticated receipt retry and bounded sender polling, isolated from transfer phases and filesystem IO. |
| [docs/implementation/M6-receipts.md](../../docs/implementation/M6-receipts.md) | 6248 | Implementation behavior, migration/compatibility limits, verification and remaining M6 scope. |
| [docs/implementation/M6-receipts-inventory.md](../../docs/implementation/M6-receipts-inventory.md) | 1985 | Exact new-file paths, byte sizes and responsibilities for this increment. |
