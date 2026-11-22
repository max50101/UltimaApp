# M5 account activity — new files

Paths are repository-relative; sizes are bytes. Existing-file changes and verification are described in [the report](M5-audit.md). No dependency or module was added.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [backend/src/main/kotlin/app/ultima/server/sync/FocusAuditHandler.kt](../../backend/src/main/kotlin/app/ultima/server/sync/FocusAuditHandler.kt) | 2237 | Source/account validation, canonical labels and append-only focus activity acceptance. |
| [backend/src/main/resources/db/migration/V6__focus_audit.sql](../../backend/src/main/resources/db/migration/V6__focus_audit.sql) | 201 | Forward PostgreSQL entity-kind extension for account focus history. |
| [docs/implementation/M5-audit-files.md](../../docs/implementation/M5-audit-files.md) | 2352 | Exact new-file byte sizes and responsibilities for this increment. |
| [docs/implementation/M5-audit.md](../../docs/implementation/M5-audit.md) | 6086 | Delivered activity sync, ownership/retry/recovery semantics, checks and remaining M5 scope. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusAuditSync.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusAuditSync.kt) | 6697 | Frozen immutable uploads, duplicate reconciliation, cache ingestion and retained failure handling. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/11.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/11.sqm) | 436 | Additive SQLite activity cache/index, rejection markers and independent warning storage. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FocusAudit.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FocusAudit.sq) | 1210 | Bounded missing/pending history, received cache, rejection and explicit retry queries. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FocusAuditEvent.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FocusAuditEvent.kt) | 392 | Portable immutable device-reported history DTO, separate from control settings. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FocusActivityHistory.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FocusActivityHistory.kt) | 1624 | Bounded informational account activity list and explicit reporting retry action. |
