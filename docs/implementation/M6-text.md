# M6 — first shared text inbox increment

2026-11-19. Explicit text delivery between paired desktop devices is implemented and locally verified. **M6 remains in progress** for resumable files, cross-user grants, delivery receipts and scheduled cleanup. M5 actual Steam acceptance remains separately open; this increment does not claim to close it.

## Delivered behavior

Open Inbox in an account-linked workspace, refresh available devices, choose a recipient and Queue text. The draft clears only after a durable local queue write; typing a new draft during a commit preserves the new text. Automatic sync or Refresh inbox sends/receives; queued work survives restart. Session-only credentials still require re-pairing after restart. Retry failed sends requeues retained requests; Cancel queued send affects local unsent work only. Accepted sends cannot be retracted here.

Only the selected same-account device can poll a message. Text is not broadcast through account-wide task sync, and only the authenticated source can retry its immutable ID. Reusing the ID with changed text/recipient/source is rejected. Received cache insertion and cursor advance are atomic and deduplicate receipt across retry/restart. Received text is selectable for explicit copying; clipboard contents are neither read nor overwritten automatically. Links are plain text and never opened automatically.

Sent to server means server acceptance, not delivery/read confirmation. First-phase limits are 16 KiB UTF-8 per message, 100 queued/failed local sends and 1,000 live server messages per account. Pending/failed sends stay ahead of recent history in the local view, which shows up to 200 rows. Server delivery expires after seven days. Access-triggered cleanup nulls expired server bodies; expired ID/hash metadata remains so delayed retries cannot recreate delivery. This is not a scheduled erasure guarantee. Cached received text and outgoing history remain in the local workspace.

## Implementation and compatibility

Dedicated authenticated POST/GET `/v1/inbox/text` routes reuse strict TLS/authentication and bounded request/response handling. InboxService handles validation/authorization/idempotence/quota under the existing account transaction; InboxRepository/PgInboxRepository own SQL. The account/device scopes are enforced on every poll and recipient check; revoked credentials are revalidated inside transactions.

Protocol DTOs are separate from domain models. The domain InboxRepository port is implemented by SqlServerSync delegating to SqlInbox. Token ownership and connection serialization remain in the existing coordinator. Queue writes/cached reads use the serialized SQLite dispatcher independently of network waits. InboxPresenter uses the existing state/intent and session lifecycle, with responsive draft edits. InboxScreen reuses utility-screen styling; other screen workflows and the top header remain intact, with Inbox added after Focus in navigation.

Forward-only additions: PostgreSQL `V7__inbox_text.sql`; SQLite `12.sqm`. Existing migrations/tables are unchanged. SQLite migration from the previous M5 schema preserves a seeded task. New backend endpoints are additive; older backends produce an inbox compatibility notice without discarding the queue or breaking task sync. No new module, library, broker, privileged helper, deployment or production-data change is included.

Update/restart backend and desktop together to use this feature. Existing application credentials and pairing flow are retained. If deployment fails, preserve databases/backups and use a forward fix; older desktop versions already refuse newer SQLite schemas. No destructive down migration is provided.

## Verification

```sh
bash gradlew :apps:desktop:jvmJar :shared:ui:jvmTest :apps:desktop:jvmTest :shared:presentation:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
python3 backend/scripts/test-postgres.py --clients
```

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 21 | 0 |
| Shared data / real two-client integration | 57 | 0 |
| Presentation | 16 | 0 |
| UI | 35 | 0 |
| Desktop application | 6 | 0 |
| Total | 135 | 0 |

Desktop JAR and server distribution built. PostgreSQL tests use disposable containers/fresh schemas. Evidence covers same-account non-recipient and cross-account isolation, revoked recipients/credentials, immutable exact retries, UTF-8 byte limits, seven-day expiry without ID resurrection, quota/page bounds, offline queuing, lost HTTP acknowledgment, reconstructed sender coordinator, exactly one received copy, cancellation and retained rejected text. Migration, explicit recipient selection, draft-save failure and edit-during-commit tests pass. The existing ScrollableTabRow warning remains.

The first compile exposed inferred return types in queue actions; explicit Unit contracts corrected them. One integration harness run passed Gradle checks but was interrupted during cleanup; its identified disposable container was removed separately. The final rerun completed with exit 0 and verified cleanup; the existing application PostgreSQL container was untouched.

Rendered Inbox preview was inspected at `kmp/shared/ui/build/reports/m6-inbox.png`. Hosted CI, physical two-PC acceptance, Android and file-transfer checks were not performed. No application workspace, clipboard or actual Steam process was changed.

## Review and next M6 work

Reviewed account/recipient scoping, source/hash retry checks, account-lock quota serialization, expiry/tombstone semantics, network-outside-transaction boundaries, queue/cancel races, cursor validation, draft concurrency, logout/workspace lifecycle and masked credentials. Git diff is unavailable; affected code and migration/query paths were reviewed directly. No new dependency or unrelated refactor was introduced.

Next: resumable blob/file uploads and authorized downloads, checksums, cancellation, per-user storage quotas, same-server cross-user grants/revocation, delivery receipts and scheduled cleanup. Explicit restore resets the text cursor and retains local history; it does not automatically resend previously accepted text lost in a server restore. File/blob backup-restore acceptance belongs to the file-transfer increment.

Exact new-file names, byte sizes and responsibilities: [inventory](M6-text-files.md).
