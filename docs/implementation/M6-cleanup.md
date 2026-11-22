# M6 — scheduled inbox cleanup

Implemented 2026-11-20 using the feature-development workflow and architect → implementer → reviewer roles in one agent.

## Change

The backend now removes expired inbox text bodies and cancelled/expired file bytes without requiring a client request. A child coroutine starts an immediate sweep and then processes one bounded batch per minute. Each batch selects at most 50 due accounts in UUID key order. A cursor advances past failed accounts, so one unavailable blob cannot starve other accounts; later passes retry failures. With more than 50 due accounts, a complete pass takes multiple batches.

RetentionRepository/PgRetentionRepository own discovery SQL. InboxRetention coordinates existing account locks, expiry and deletion; InboxCleanupWorker owns application lifecycle/IO dispatch. No public maintenance route, device credential, cron job, dependency, module or schema migration was added. Existing partial expiry/reservation indexes support discovery. Existing access-triggered cleanup remains.

Text removal and file expiry commit independently of storage IO. Each file is reloaded under the account lock, checked for terminal state, deleted through the established durable BlobStore operation and then marked purged. A failed deletion or database commit leaves the reservation retryable; already-deleted bytes are safe to delete again. Terminal IDs and hashes remain to prevent retry resurrection. Active, unexpired transfers and client-saved files are untouched. With no blob store configured, only text cleanup runs.

ApplicationStopping cancels the worker; it also belongs to the Application coroutine scope. Cancellation is checked between accounts/files. In-flight synchronous JDBC/filesystem work can finish before cancellation completes. Database queries retain existing statement/lock timeouts; a stalled underlying filesystem still requires operator attention. Logs contain aggregate retry counts or exception class names, never payloads, credentials or local paths.

Restart/update the backend to enable the worker. No running deployment or application data was modified. Backups must still quiesce backend writes and capture matching PostgreSQL/blob datasets. Unknown filesystem files lacking metadata are deliberately not scanned/deleted; inconsistent restores require separate recovery review.

## Verification

```sh
python3 backend/scripts/test-postgres.py --clients
```

Passed: **29 backend + 61 shared-data tests = 90**, zero failures/errors/skips. Backend distribution built. Fixtures use disposable PostgreSQL schemas and temporary file roots, never the application database.

Three added tests verify:

- No-client-traffic cleanup of expired text, READY blobs and partial uploads; unexpired content is retained, tombstones prevent resurrection and repeated sweeps are safe.
- A failure after bytes were deleted retains quota while expiry/text cleanup commits; bounded pagination still reaches other accounts, and a fresh service retries missing bytes safely and releases the reservation.
- Immediate cleanup on application startup and cancellation/join after stopping a real embedded Netty application.

The existing real HTTP desktop transfer tests also passed with automatic cleanup enabled. No desktop UI code changed; UI suites and Docker image builds were not repeated for this backend-only increment.

## Review

Compared changed existing sources against pre-edit snapshots and inspected new sources directly because the directory has no Git metadata. Reviewed account lock ordering, request/worker concurrency, multi-worker idempotence, expiry-before-deletion, retry fairness, quota durability and lifecycle cancellation. No unresolved critical/high defect found in this scope. This is fixture verification, not a large-scale retention benchmark or filesystem power-loss rehearsal.

M6 still needs same-server cross-user grants/revocation, delivery receipts and remaining acceptance/restore checks. New-file sizes and responsibilities are in the [inventory](M6-cleanup-inventory.md).
