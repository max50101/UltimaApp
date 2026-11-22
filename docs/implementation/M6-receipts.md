# M6 — file save receipts

Implemented 2026-11-20. This increment covers file Save reports between paired desktop devices, not all M6 delivery semantics.

## Behavior and boundaries

The recipient queues a receipt only after size/SHA-256 verification and successful final publication. The pending report commits with the local DOWNLOADED phase. Offline reports survive database/app restart; retries after a lost server reply preserve the first acknowledged report. Receipt failures do not alter successful transfer phases, delete a saved copy, repeat a download or open a file. Saving another copy does not renew an already confirmed receipt.

The sender sees “Recipient reports saved and verified” after synchronization, or “No save receipt yet.” The recipient can see “Saved locally · receipt waiting to send.” These are device reports: no claim is made that a file was opened, read or still exists. The persisted server timestamp is the first receipt acknowledgment time, not a trusted remote save time. No destination/source path is transmitted.

`POST /v1/inbox/files/{id}/saved` requires current addressed-device credentials, a matching checksum and a persisted server-verification marker. Sender/other-device/cross-account reporting is denied, and revoked credentials fail transaction revalidation. A valid previously saved copy may be reported after expiry/cancellation; this never restores download access or affects retention/quota.

`POST /v1/inbox/files/receipts/query` accepts at most 100 unique valid UUIDs. Only the source device sees receipt timestamps. Missing or unauthorized IDs return no timestamp, with the same shape, so neither existence nor another source's receipts leak; one missing ID does not prevent valid rows synchronizing.

SqlFileReceipts owns bounded receipt network work using the established account connection gate. Incoming reports retry with 30-second backoff. Outgoing unconfirmed watches use 60-second backoff, at most 100 IDs/request and only the 200 most recent jobs. Transfer byte work and owned-cache cleanup run first; receipt sync can wait while these are busy. Refresh files resets receipt backoff. This uses the existing session worker and does not add another coroutine scope or dependency.

## Migrations and compatibility

PostgreSQL `V9__file_saved_receipts.sql` adds `verified` and nullable `recipient_saved_at` to inbox_file. Existing READY rows have passed the checksum gate and are backfilled; older CANCELLED/EXPIRED rows have no durable proof of previous verification and cannot produce first receipts. Future terminal rows preserve the verification marker. The backfill runs in the migration transaction and can briefly lock/update READY records; deployment-scale timing has not been benchmarked.

SQLite `14.sqm` upgrades schema 14 → 15 with a separate file_receipt table. Existing DOWNLOADED incoming jobs queue reports; existing published/terminal outgoing jobs become watches. Partial/failed incoming downloads do not become receipts. Tasks, text, transfer phases and file paths remain intact. Older desktop binaries reject the newer schema rather than silently mutating it. Keep backups and use forward fixes; destructive rollback is not provided.

Wire endpoints are additive, old clients remain usable, and default transport methods preserve existing fakes/adapters. An older backend returns a receipt-only compatibility notice while saved files remain successful. Running an older backend after V9 is not claimed to preserve verification markers for uploads it finalizes; upgrade the backend consistently before using receipts. No running application database/deployment was migrated in this task.

## Verification

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:ui:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

Passed: **31 backend + 63 shared data + 37 shared UI + 6 desktop = 137 tests**, zero failures/errors/skips. Backend distribution and desktop JAR built. The final backend/client run includes the reviewed batch-isolation fix; UI/desktop suites passed with the completed client code. The Inbox fixture screenshot was visually inspected at `kmp/shared/ui/build/reports/m6-files-desktop.png`.

Coverage includes:

- Recipient/source/cross-account authorization, revoked credentials, checksum and unfinished-upload denial, duplicate immutable timestamps and late reports after cancellation/expiry.
- Batch bounds/duplicates and missing/unauthorized IDs that do not suppress valid receipts.
- Real HTTP desktop Save with an offline report, actual database reopen, lost acknowledgment, receipt retry and sender polling after reopen; final bytes remain unchanged.
- No pending/confirmed receipt after a failed download checksum.
- PostgreSQL V8 → V9 legacy READY/terminal preservation and SQLite 14 → 15 receipt backfill without turning partial downloads into saves.
- Inbox labels distinguish the recipient's saved state from a pending report and avoid claiming reading.

Initial compilation caught Kotlin's cross-module nullable smart-cast restriction; the validation was corrected. Restoring the temporary formatter after the daemon restart required resolving its executable artifact path. The existing ScrollableTabRow deprecation remains. Checks use disposable PostgreSQL/SQLite/payload fixtures, not application data. Desktop JAR and server distribution are built by the commands above. Physical multi-PC acceptance, power-loss/restore rehearsal and hosted CI are not claimed.

## Review and remaining work

Reviewed the existing-file diffs against pre-edit snapshots and new files directly; this directory has no Git metadata. Checked publication/receipt transaction ordering, credential ownership, immutable retry semantics, receipt query isolation, bounded polling, cancellation propagation and compatibility. Review corrected whole-batch failure on a missing/unauthorized ID. No dependency/module or automatic file opening was added.

M6 still needs same-server cross-user grants/revocation, text delivery receipts and remaining acceptance/restore checks. [New-file inventory](M6-receipts-inventory.md).
