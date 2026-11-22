# M4 timer increment — new files

Sizes are bytes. No new runtime dependencies or modules were introduced.

| File | Bytes | Purpose / responsibility |
|---|---:|---|
| [backend/src/main/kotlin/app/ultima/server/TimeService.kt](../../backend/src/main/kotlin/app/ultima/server/TimeService.kt) | 3734 | Account-serialized generation commands, immutable source evidence, deduplication, derived totals and optimistic overlap review. |
| [backend/src/main/resources/db/migration/V3__timer_continuity.sql](../../backend/src/main/resources/db/migration/V3__timer_continuity.sql) | 1342 | Additive PostgreSQL timer sessions, raw intervals, authority and request-result schema. |
| [backend/src/test/kotlin/app/ultima/server/TimeServiceTest.kt](../../backend/src/test/kotlin/app/ultima/server/TimeServiceTest.kt) | 12980 | Real PostgreSQL timer race, authorization, evidence immutability and review regression scenarios. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TimeSyncProtocol.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/TimeSyncProtocol.kt) | 1549 | Serializable time upload, authority command, evidence state and review contracts. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTimeSync.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlTimeSync.kt) | 15547 | Native clock/outbox coordination, frozen command recovery, handoff reconciliation and cached account totals. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/7.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/7.sqm) | 350 | Additive SQLite schema for time snapshots, remembered claims and durable pending commands. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/TimeSync.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/TimeSync.sq) | 1041 | Persistence queries for time transport, outbox snapshot coalescing and local takeover state. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/TimeSyncPanel.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/TimeSyncPanel.kt) | 7799 | Downloaded account totals, owner/takeover controls and explicit interval-review confirmation. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/TimeSyncUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/TimeSyncUiTest.kt) | 4855 | Compose remote-owner, explicit takeover, open-interval and review-confirmation checks. |
| [docs/implementation/M4-timers.md](../../docs/implementation/M4-timers.md) | 8562 | Delivered behavior, invariants, API, verification and remaining M4 timer scope. |
| [docs/implementation/M4-timers-files.md](../../docs/implementation/M4-timers-files.md) | 2786 | Per-file size and responsibility inventory for the timer increment. |
