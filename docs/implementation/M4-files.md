# M4 foundation — new files

Sizes are bytes. No new modules or runtime dependencies were introduced.

| File | Bytes | Purpose and responsibility |
|---|---:|---|
| [backend/scripts/test-postgres.py](../../backend/scripts/test-postgres.py) | 1944 | Creates a disposable PostgreSQL instance and runs backend integration checks without using the application database. |
| [backend/src/main/kotlin/app/ultima/server/AccountRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/AccountRoutes.kt) | 1138 | HTTP boundary: authentication, bounded JSON ingestion, and dispatch to identity/sync services. |
| [backend/src/main/kotlin/app/ultima/server/IdentityService.kt](../../backend/src/main/kotlin/app/ultima/server/IdentityService.kt) | 5082 | Account bootstrap, one-use confirmed pairing, device identity and revocation. |
| [backend/src/main/kotlin/app/ultima/server/PgStore.kt](../../backend/src/main/kotlin/app/ultima/server/PgStore.kt) | 4204 | Bounded JDBC transactions, principal revalidation, identifier validation and pairing rate limits. |
| [backend/src/main/kotlin/app/ultima/server/SyncService.kt](../../backend/src/main/kotlin/app/ultima/server/SyncService.kt) | 5854 | Revision checks, deduplicated mutations, canonical task ordering, retained changes and snapshot pages. |
| [backend/src/main/resources/db/migration/V2__accounts_and_sync.sql](../../backend/src/main/resources/db/migration/V2__accounts_and_sync.sql) | 1716 | Additive PostgreSQL schema for accounts, devices, pairing and synchronization records. |
| [backend/src/test/kotlin/app/ultima/server/AccountSyncTest.kt](../../backend/src/test/kotlin/app/ultima/server/AccountSyncTest.kt) | 21260 | Real PostgreSQL and HTTP regression scenarios for identity, isolation, concurrency and sync. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/SyncProtocol.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/SyncProtocol.kt) | 1827 | Serializable shared wire contracts for device pairing and revisioned synchronization. |
| [docs/implementation/M4.md](../../docs/implementation/M4.md) | 6653 | Delivered scope, local verification, API usage and remaining M4 work. |
| [docs/implementation/M4-files.md](../../docs/implementation/M4-files.md) | 2329 | New-file size and responsibility inventory for this increment. |
