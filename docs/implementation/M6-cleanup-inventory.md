# M6 cleanup — new-file inventory

Paths are repository-relative; sizes are bytes. Existing-file changes and test evidence are described in [the report](M6-cleanup.md).

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [backend/src/main/kotlin/app/ultima/server/InboxRetention.kt](../../backend/src/main/kotlin/app/ultima/server/InboxRetention.kt) | 3217 | Coordinates bounded retention batches, account locks, durable expiry and replayable byte purging. |
| [backend/src/main/kotlin/app/ultima/server/InboxCleanupWorker.kt](../../backend/src/main/kotlin/app/ultima/server/InboxCleanupWorker.kt) | 1349 | Owns startup/minute scheduling, IO dispatch, safe retry logging and application shutdown cancellation. |
| [backend/src/main/kotlin/app/ultima/server/persistence/RetentionRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/RetentionRepository.kt) | 273 | Typed persistence boundary for due-account discovery without device authentication. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgRetentionRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgRetentionRepository.kt) | 1084 | PostgreSQL due-account selection with bounded keyset pagination over existing tables/indexes. |
| [docs/implementation/M6-cleanup.md](../../docs/implementation/M6-cleanup.md) | 4066 | Behavior, operating limits, verification evidence and remaining M6 scope. |
| [docs/implementation/M6-cleanup-inventory.md](../../docs/implementation/M6-cleanup-inventory.md) | 1613 | Exact new-file names, byte sizes and responsibilities for this increment. |
