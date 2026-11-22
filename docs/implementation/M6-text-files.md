# M6 text inbox — new files

Paths are repository-relative; sizes are bytes. Existing-file changes and checks are described in [the report](M6-text.md).

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [backend/src/main/kotlin/app/ultima/server/InboxService.kt](../../backend/src/main/kotlin/app/ultima/server/InboxService.kt) | 3225 | Validate and authorize directed text delivery, exact retry, quota and expiry in account transactions. |
| [backend/src/main/kotlin/app/ultima/server/http/InboxRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/InboxRoutes.kt) | 764 | Authenticated bounded HTTP adapters for explicit send and recipient-only polling. |
| [backend/src/main/kotlin/app/ultima/server/persistence/InboxRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/InboxRepository.kt) | 653 | Storage contract for immutable text records, expiry, counts and recipient pages. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgInboxRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgInboxRepository.kt) | 2692 | Account/device-scoped PostgreSQL text persistence and sequence queries. |
| [backend/src/main/resources/db/migration/V7__inbox_text.sql](../../backend/src/main/resources/db/migration/V7__inbox_text.sql) | 545 | Additive server delivery table, idempotence metadata and feed/expiry indexes. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/InboxText.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/InboxText.kt) | 574 | Serializable send/message/page contracts and shared wire size limit. |
| [kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Inbox.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Inbox.kt) | 721 | Transport-independent inbox items, delivery states and repository port. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlInbox.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlInbox.kt) | 7014 | Durable local queuing and validated immutable send/pull synchronization. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/12.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/12.sqm) | 666 | Additive SQLite inbox queue/history, recipient cache and independent cursor/notice tables. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Inbox.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Inbox.sq) | 1242 | Transactional cache, queue, cancellation, cursor and bounded history queries. |
| [kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/InboxPresenter.kt](../../kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/InboxPresenter.kt) | 3239 | Inbox state/intents, responsive draft ownership and session-scoped refresh. |
| [kmp/shared/presentation/src/commonTest/kotlin/app/ultima/presentation/InboxPresenterTest.kt](../../kmp/shared/presentation/src/commonTest/kotlin/app/ultima/presentation/InboxPresenterTest.kt) | 2635 | Failure-preserved drafts, explicit recipient/send and edit-during-commit regression checks. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/InboxScreen.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/InboxScreen.kt) | 7709 | Explicit recipient/text composer, queue controls and selectable received history. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/InboxScreenTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/InboxScreenTest.kt) | 3119 | Recipient-gated send interaction and fixture-only Inbox preview. |
| [docs/implementation/M6-text.md](../../docs/implementation/M6-text.md) | 6382 | Scope, architecture, validation, migration guidance and remaining M6 acceptance. |
| [docs/implementation/M6-text-files.md](../../docs/implementation/M6-text-files.md) | 3929 | Exact new-file sizes and responsibilities for this increment. |
