# Backend refactor — new files

Sizes are current bytes; paths are repository-relative. Existing root service/store/route/startup files were refactored in place. No module, dependency or migration was added.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [backend/src/main/kotlin/app/ultima/server/ApiFailure.kt](../../backend/src/main/kotlin/app/ultima/server/ApiFailure.kt) | 212 | Safe application failure mapped by the HTTP adapter. |
| [backend/src/main/kotlin/app/ultima/server/ApplicationModule.kt](../../backend/src/main/kotlin/app/ultima/server/ApplicationModule.kt) | 2125 | JSON, error-response and health configuration extracted from process startup. |
| [backend/src/main/kotlin/app/ultima/server/Credentials.kt](../../backend/src/main/kotlin/app/ultima/server/Credentials.kt) | 543 | Credential primitives plus device authentication and pairing-limit ports. |
| [backend/src/main/kotlin/app/ultima/server/JdbcQueries.kt](../../backend/src/main/kotlin/app/ultima/server/JdbcQueries.kt) | 756 | Parameterized, timeout-bounded JDBC helpers extracted from PgStore. |
| [backend/src/main/kotlin/app/ultima/server/Principal.kt](../../backend/src/main/kotlin/app/ultima/server/Principal.kt) | 223 | Authenticated account/device identity used by services and persistence. |
| [backend/src/main/kotlin/app/ultima/server/ServerConfiguration.kt](../../backend/src/main/kotlin/app/ultima/server/ServerConfiguration.kt) | 1426 | Environment parsing for database and HTTP/TLS startup. |
| [backend/src/main/kotlin/app/ultima/server/Validation.kt](../../backend/src/main/kotlin/app/ultima/server/Validation.kt) | 492 | Canonical UUID and display-name validation. |
| [backend/src/main/kotlin/app/ultima/server/http/IdentityRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/IdentityRoutes.kt) | 1745 | Thin identity, device and pairing HTTP endpoints. |
| [backend/src/main/kotlin/app/ultima/server/http/RequestContext.kt](../../backend/src/main/kotlin/app/ultima/server/http/RequestContext.kt) | 1628 | Bearer authentication, bounded JSON reads and blocking IO dispatch. |
| [backend/src/main/kotlin/app/ultima/server/http/SyncRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/SyncRoutes.kt) | 1160 | Thin task/reminder push, pull and snapshot HTTP endpoints. |
| [backend/src/main/kotlin/app/ultima/server/http/TimeRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/TimeRoutes.kt) | 1335 | Thin timer command, upload, paused-session and review HTTP endpoints. |
| [backend/src/main/kotlin/app/ultima/server/persistence/IdentityRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/IdentityRepository.kt) | 1336 | Typed account/device/pairing persistence contract and pairing row model. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgIdentityRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgIdentityRepository.kt) | 4737 | Parameterized PostgreSQL account/device/pairing operations. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgRepositorySession.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgRepositorySession.kt) | 517 | Shares one transaction connection across repository implementations. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgSyncRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgSyncRepository.kt) | 5346 | Atomic entity/change-log writes, retry storage and bounded sync reads. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgTimerRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgTimerRepository.kt) | 9394 | PostgreSQL timer ownership, segment evidence and review persistence. |
| [backend/src/main/kotlin/app/ultima/server/persistence/ServerDatabase.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/ServerDatabase.kt) | 473 | Service-owned transaction boundary and typed repository session contract. |
| [backend/src/main/kotlin/app/ultima/server/persistence/SyncRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/SyncRepository.kt) | 1210 | Entity, ordering, occurrence, retry and cursor persistence contract. |
| [backend/src/main/kotlin/app/ultima/server/persistence/TimerRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/TimerRepository.kt) | 1985 | Timer ownership/evidence persistence contract and typed stored records. |
| [backend/src/main/kotlin/app/ultima/server/sync/ReminderSyncHandler.kt](../../backend/src/main/kotlin/app/ultima/server/sync/ReminderSyncHandler.kt) | 4565 | Reminder validation, immutable occurrence and recipient authority rules. |
| [backend/src/main/kotlin/app/ultima/server/sync/TaskSyncHandler.kt](../../backend/src/main/kotlin/app/ultima/server/sync/TaskSyncHandler.kt) | 3995 | Task validation, anchor ordering and transactional rank allocation. |
| [backend/src/main/kotlin/app/ultima/server/time/TimeEvidenceReview.kt](../../backend/src/main/kotlin/app/ultima/server/time/TimeEvidenceReview.kt) | 4300 | SQL-free overlap detection, review fingerprint and account time totals. |
| [backend/src/main/kotlin/app/ultima/server/time/TimerCommands.kt](../../backend/src/main/kotlin/app/ultima/server/time/TimerCommands.kt) | 5320 | Authoritative ownership/generation preconditions and transitions. |
| [backend/src/main/kotlin/app/ultima/server/time/TimerEvents.kt](../../backend/src/main/kotlin/app/ultima/server/time/TimerEvents.kt) | 598 | Bounded session metadata publication within the caller transaction. |
| [backend/src/main/kotlin/app/ultima/server/time/TimerEvidenceUpload.kt](../../backend/src/main/kotlin/app/ultima/server/time/TimerEvidenceUpload.kt) | 3640 | Source-device evidence validation, immutability and monotonicity rules. |
| [backend/README.md](../../backend/README.md) | 6462 | Backend navigation guide, dependency/transaction invariants and refactor verification. |
| [docs/implementation/backend-refactor-files.md](../../docs/implementation/backend-refactor-files.md) | 6137 | Exact new-file byte sizes and responsibilities for the backend refactor. |
