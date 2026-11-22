# M6 — shared inbox implementation complete

Completed and locally verified 2026-11-21. M5 real-Steam acceptance is the next activity requested by the owner. This report supersedes unfinished-feature statements in the earlier M6 increment reports.

## Delivered behavior

The desktop/backend shared inbox now implements explicit paired-device text delivery, durable queues and receipts; bounded resumable file uploads/downloads; checksums before final Save; cancellation/retry/expiry/quota; same-server account grants and revocation; scheduled cleanup; and a matching database/blob restore rehearsal. Clipboard contents are never read/replaced automatically, and received files are never opened automatically. Android remains deferred until desktop/backend readiness.

Cross-user sharing follows an explicit sequence:

1. Recipient generates a one-use receive code in Inbox and gives it to the intended sender. The 256-bit code expires after ten minutes; only its hash is stored on the backend. It selects the recipient account without a public account directory or anonymous file link.
2. Sender chooses a file to share. A private, bounded snapshot uploads into a source-owned staging delivery. After verification, the sender selects that source and grants the recipient account access using the code.
3. Active paired devices in that account discover the grant and explicitly choose Save as. The existing private partial-file cache, size/SHA-256 verification, safe destination handling and restart recovery apply to shared bytes too.
4. Sender confirms Revoke account access. Offline revocations persist across database reopen and retry until acknowledged. Every subsequent chunk rechecks current credentials, grant state and file expiry. Saved copies cannot be retracted. Used-code retries resolve the same grant; a revoked delivery/recipient grant cannot be silently recreated with a new code. A new upload is required for a new delivery.

Each shared recipient device has an immutable save acknowledgment, with the first account acknowledgment summarized for the sender. Receipts remain reports of a saved, verified copy, not reading or current possession. Codes are not persisted in client grant caches; displayed code/form values are ephemeral. The existing server limits (64 MiB/file, 256 MiB/100 unpurged uploads/account, seven-day expiry) and local cache reservation limits remain. Additional bounds are twenty outstanding receive codes/account, 100 active incoming/outgoing grants per account, 100 items per server feed and 200 locally displayed grant records. Revoked grant payloads remain source-owned until source cancellation/expiry; revoking one grant does not delete bytes needed by another grant.

Text delivery now distinguishes server acceptance from “Recipient device reports received.” Incoming message insertion, cursor advancement and queued acknowledgment commit in one SQLite transaction. Reports retry after lost replies/restarts and are idempotent. Explicit Refresh inbox also refreshes receipt backoff. Receipt metadata never exposes message bodies to unrelated devices/accounts, extends delivery expiry or claims reading.

## Architecture and migrations

FileSharingService owns invitation/grant/access policy; FileSharingRepository/PgFileSharingRepository own SQL. Discovery transactions are released before two-account access. ServerDatabase.readFileAccess locks sender/recipient account rows in deterministic UUID-string order, then revalidates current device credentials. Shared chunks, grants and save acknowledgments recheck permissions under these locks, compatible with existing source cancellation, identity revocation and retention locking. Reciprocal account downloads are regression tested.

DesktopFileSharing owns grant caching, ephemeral receive codes and persisted revocation commands. DesktopFileTransfers reuses the existing snapshot/download/publication engine and marks shared downloads separately to route requests by grant ID. FileTransferPresenter extends the existing session-owned state/intent workflow. FileSharingPanel contains only form/selection/confirmation UI. SqlTextReceipts reuses the existing account connection gate and serialized SQLite dispatcher. No new module, runtime dependency, broker, privileged helper or standalone daemon was introduced.

PostgreSQL `V10__shared_inbox.sql` adds code/grant/per-device receipt tables and nullable text acknowledgment metadata. SQLite `15.sqm` upgrades schema 15 → 16 with shared routing/cache/revoke and text receipt tables; existing persisted incoming messages become pending receive acknowledgments. Existing text, tasks, file jobs and saved-file receipts remain intact. Applied older migrations were not modified. Old clients retain their existing paired-device operations; new sharing requires the updated backend. Older desktop binaries reject a newer workspace schema. Preserve backups and use forward fixes rather than destructive downgrade.

Terminal grant, code-binding and receipt metadata is retained for replay safety; metadata compaction and large-scale retention/performance benchmarking are later hardening concerns. Blob expiry/cancellation cleanup remains lifecycle-owned scheduled work. Public links, federation and end-to-end encryption remain outside generation 1 scope.

## Verification

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:ui:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
bash gradlew :shared:presentation:jvmTest :shared:domain:jvmTest :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
python3 backend/scripts/test-restore.py
```

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 35 | 0 |
| Shared data | 66 | 0 |
| Shared UI | 38 | 0 |
| Desktop application | 6 | 0 |
| Shared domain | 10 | 0 |
| Shared presentation | 16 | 0 |
| Total | 171 | 0 |

All passed with zero failures/errors. Desktop JAR and backend distribution built. Existing ScrollableTabRow deprecation remains. Hosted CI and a new Docker image build were not run in this increment; Docker configuration did not change apart from excluding generated Python cache directories.

New tests exercise account-level receipt-code authorization, code expiry/issuer revocation/one-use binding, unfinished-upload denial, current credential revocation, per-chunk grant revocation, no grant resurrection, per-device shared receipts, reciprocal account lock ordering, durable text receipt scope/retry, and SQLite migration preservation. Actual HTTP desktop-engine tests use independent SQLite directories for separate accounts, verify shared Save bytes, retain a completed copy while preventing a revoked partial from publishing, and reopen the database with an offline revoke queued. UI tests require explicit upload selection/code entry/Grant and confirmed revoke. The sharing fixture screenshot was visually inspected at `kmp/shared/ui/build/reports/m6-sharing.png`.

## Backup/restore evidence

`backend/scripts/test-restore.py` uses only generated credentials, a disposable PostgreSQL 17.9 container, separate source/target databases, temporary loopback backend processes and fixture payloads. It ignores deployment ULTIMA settings. The source backend is stopped before a custom-format pg_dump and matching blob copy are captured; restore uses a different database and blob directory before starting the target backend.

The rehearsal passed: account/device credentials survive, text bodies/receipts remain, committed partial-upload offsets resume, a shared interrupted download reconstructs the expected checksum, revoked permissions and terminal retry tombstones remain effective, and save reports work after restore. A deliberately truncated restored blob returns a storage error without resetting committed metadata. The fixture is repaired from its matching backup before continuing. This is an executable local restore rehearsal, not a production backup or physical power-loss claim.

Initial UI checks selected a non-interactive duplicate filename and assumed offscreen lazy-list children existed; selectors/scrolling were corrected. Restore fixture checks initially selected the wrong identical-content blob and observed PostgreSQL's temporary initialization socket; they now use the recorded backup manifest and final TCP readiness. These were fixture issues, not ignored failures. Final corrected checks passed. No running deployment, user application data, actual Steam state or unrelated projects were modified.

## Review and next work

Git metadata is unavailable, and original temporary snapshots did not survive the interrupted session. Reviewed the completed sources, affected callers and persisted contracts directly for account lock ordering, credential revalidation, authorization on every chunk, irreversible grant revocation, transaction/publication ordering, retry identity, cache bounds, migration preservation, path handling, secrets and coroutine cancellation. No unresolved critical/high issue was identified in the delivered scope. Every new file has a focused responsibility recorded in the [inventory](M6-complete-inventory.md).

M6 implementation and local acceptance are complete. Physical multi-PC/network/native file-dialog acceptance, the full supported OS/accessibility matrix, hosted CI, install/upgrade and an operator-specific deployment rehearsal remain M6D/release readiness checks. M5 real-Steam/session/package acceptance is still open and is next at the owner's request. No M5 process-control test was started by this task.
