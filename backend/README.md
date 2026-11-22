# Backend development guide

The backend is an independently deployed Ktor application with PostgreSQL persistence. The Gradle project remains `:server`; its only project dependencies are shared domain and protocol contracts. Existing HTTP paths, JSON payloads, pairing commands and database migrations are unchanged by the readability refactor.

## Where code belongs

All Kotlin paths below are relative to `src/main/kotlin/app/ultima/server/`.

| Area | Responsibility |
| --- | --- |
| `Main.kt`, `ServerConfiguration.kt` | Read environment, migrate PostgreSQL, run a local administrative command or start HTTP/TLS. |
| `ApplicationModule.kt` | Configure JSON, safe exception responses and health; install product routes. |
| `AccountRoutes.kt` | Manually wire service and adapter dependencies once. |
| `http/` | Identity, sync and time endpoints; bearer extraction; one-MiB request limit; dispatch blocking work to IO. |
| `IdentityService.kt` | Pairing and account/device authorization rules. |
| `SyncService.kt` | Protocol validation, exact operation retries, revision checks, pull and snapshot orchestration. |
| `sync/` | Task validation/order allocation and reminder creator/recipient rules. |
| `TimeService.kt` | Transaction and retry orchestration for timer commands, uploads, reads and reviews. |
| `time/` | Timer ownership changes, source evidence validation, bounded timer events and overlap/totals review. |
| `persistence/` | Repository contracts, transaction-scoped session and PostgreSQL implementations. |
| `PgStore.kt` | Connection bounds, commit/rollback, account locking, credential revalidation, authentication and pairing attempt storage. |
| `ApiFailure.kt`, `Principal.kt`, `Credentials.kt`, `Validation.kt` | Safe failures, authenticated identity, credential primitives/authentication ports and input validation. |
| `JdbcQueries.kt` | Parameterized JDBC helpers; retained public access supports existing integration fixtures. |

HTTP adapters call application services. Services call `ServerDatabase.readWrite` and use typed repositories from the supplied `RepositorySession`. Services contain no JDBC types or SQL. PostgreSQL implementations translate repository operations into parameterized statements.

Interfaces describe actual adapter boundaries: database transactions, identity/sync/timer persistence, device authentication and pairing rate limiting. Small internal rule classes remain concrete. Manual construction keeps dependency wiring visible; no DI framework or new Gradle module is needed.

## Transaction invariants

Authenticated work locks the account row and rechecks the credential inside the transaction. A cached principal cannot bypass revocation. All repository instances in one session share the same connection; they do not commit or open nested transactions.

Mutation, exact-retry result, cursor increment and change-log append commit together. Sync push retains one transaction per operation, preserving existing partial-batch behavior. Pair redemption keeps account-before-pairing lock order, approval, expiry and one-use checks. Timer commands validate their target segment before closing an existing authoritative segment. Source-device evidence never replaces authoritative ownership boundaries.

When adding a feature, put its persistence operations behind the relevant repository contract and its rules in the relevant service/policy. Keep IO dispatch and HTTP status translation in the adapter. Do not introduce a generic base service/repository or an interface for every internal class.

## Run and verify

See the root [README](../README.md#backend) for Docker/environment setup and account pairing, and the [operator guide](OPERATIONS.md) for the LAN/TLS profile, backup and restore.

```sh
./gradlew -PbackendOnly=true :server:installDist
python3 backend/scripts/test-postgres.py --clients
docker build -f backend/Dockerfile -t ultima-backend:m4 .
```

The integration runner creates a disposable PostgreSQL 17.9 container with generated credentials and fresh schemas. It never uses the application's database. `--clients` also verifies independently stored desktop clients against real HTTP endpoints.

Refactor verification on 2026-11-18: 17 backend and 46 shared-data tests passed, with zero failures/errors/skips; backend distribution and Docker image built successfully. This includes device/account isolation, pairing recovery, ordering/retry, timer races/overlap, targeted reminder receipts, server shutdown and snapshot recovery. An initial compile caught missing imports after moving Ktor setup; those imports were corrected before the passing full run. No production data or running application container was changed. Hosted CI was not run.

Review compared the six original source files against a pre-edit snapshot and inspected new files directly because this workspace has no usable Git repository. No protocol/schema/dependency change was required. New-file sizes and responsibilities are recorded in the [refactor inventory](../docs/implementation/backend-refactor-files.md).

## File storage (M6 protocol increment)

`ULTIMA_BLOB_DIRECTORY` selects the private filesystem store (native default: `data/blobs` relative to the working directory). Newly created directories/files use 0700/0600; existing directories retain operator permissions. Provision an existing root privately and keep it outside a source checkout. Payload names are random UUID keys, never supplied file names. Compose adds `blob-data:/var/lib/ultima/blobs`; the image prepares that directory for its existing non-root user. No production deployment is performed by these source changes.

Apply migrations/start the updated backend normally; V8 adds file metadata and leaves text/task/time tables intact. Files are limited to 64 MiB with 256 KiB chunks, 256 MiB reserved bytes and 100 unpurged uploads/account. Delivery expires seven days after upload creation. A backend-owned cleanup worker runs immediately at startup and processes up to 50 due accounts per minute, including accounts with no connected devices. It removes expired text bodies and cancelled/expired file bytes; failed purges retain quota and retry on later sweeps. Existing request-triggered cleanup remains available. Terminal metadata is retained for idempotence. See [file-transfer protocol and checks](../docs/implementation/M6-files.md).

For backup/restore, quiesce all backend writes, capture a matching PostgreSQL backup and the complete blob root (including `.part` files), then restore both before serving traffic. Copying only PostgreSQL or only blobs can strand uploads; the API reports missing/inconsistent storage without inventing data or silently resetting progress. A subsequent disposable coordinated restore rehearsal is now available in scripts/test-restore.py; see the M6 completion report.

Cleanup uses the same account locks as uploads/downloads, commits expiry before deletion, and releases a reservation only after durable byte deletion. It retains terminal IDs/hashes to prevent delayed retries resurrecting deliveries. No cron, separate service, new configuration or schema migration is needed. Restart/update the backend to activate this worker; backups still require quiescing all backend writes. [Cleanup verification](../docs/implementation/M6-cleanup.md).

## File save receipts

V9 adds server-verification and recipient-save metadata without deleting file rows. Active addressed recipients may report a matching SHA-256 only after server verification; repeat reports retain the first server acknowledgment time. Reports for previously saved copies may arrive after delivery cancellation/expiry. Only the source device receives save timestamps from the bounded authenticated query endpoint. Unknown/unauthorized IDs expose no receipt data. Receipts do not grant download access, extend expiry, free quota, or prove that a file was opened/read. See [M6 receipt verification](../docs/implementation/M6-receipts.md).

## Completed M6 sharing and restore checks

V10 adds one-use receive code hashes, immutable account grants, per-device shared-save receipts and text receive acknowledgment timestamps. Recipient codes expire in ten minutes, with twenty outstanding codes/account. Active incoming/outgoing grants are bounded to 100 per account. Shared downloads require current account credentials plus an active recipient grant on every chunk; two-account locks are acquired in deterministic order. Revoking an already granted delivery is terminal; another upload is needed to grant that recipient a new delivery. Already saved copies are outside server control.

Build/update and restart to apply migrations normally. No production deployment is performed by the implementation task. To rehearse backup/restore safely:

```sh
bash gradlew -PbackendOnly=true :server:installDist --no-daemon
python3 backend/scripts/test-restore.py
```

The script starts disposable PostgreSQL 17.9 databases and temporary loopback backend processes, quiesces writes, captures `pg_dump -Fc` plus matching blobs, restores into another database/directory, and checks credentials, receipts, resumed bytes/checksum, revocation and retry tombstones. It also verifies truncated restored storage reports an error rather than resetting metadata. It never consumes application connection settings or user payloads. For an actual backup, stop all backend instances before dumping/copying and restore the matching database and complete blob root before reopening traffic. Keep credentials/secrets and backups private. [Completion evidence](../docs/implementation/M6-complete.md).
