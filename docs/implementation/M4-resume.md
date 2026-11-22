# M4 — paused account sessions

> Historical increment report. Subsequent M4 work is complete locally; see [M4 completion](M4-complete.md) for current scope, acceptance and limits. Pending statements below describe the earlier increment.
2026-11-18. This increment completes direct resume of a paused account session on
another desktop. M4 remains in progress; reminder sync and account lifecycle work
are not included here.

## Delivered

The Account time panel in Time/Server now offers **Refresh paused sessions**, bounded
pages of 50 sessions, **Load more**, **Resume … here**, and a confirmed **Finish …
account session** action. The session list is virtualized and labels raw recorded
history separately from confirmed account totals. It is an explicitly refreshed
snapshot; background synchronization does not collapse an expanded list.

Resume uses the existing generation-checked, persisted command/replay path and opens
a new native segment under the same account session ID. An active account timer or
local running timer blocks resume; it is never silently replaced. Concurrent resumes
have one winner. A lost response can be replayed after restart without duplicating
the new segment. A stale response is still checked against current authority.

Finishing a paused account session requires confirmation and an idle account timer.
It retains raw history, records a terminal account status and advances generation.
Already-paused local history receives terminal status through account change events;
this does not rewrite intervals or stop a different running native clock. A native
interval running provisionally against a finished account session remains preserved,
but cannot claim that finished session; start a new activity instead. Local-history
operations and authoritative account controls have distinct scope.

PostgreSQL V4 adds a controlled-session marker and an index for paused-session pages.
Existing sessions with current authority or a closed authoritative boundary are
marked controlled. Raw records and prior migration files are unchanged. Once a
session has authoritative status, late source snapshots cannot turn a finished
session back into paused/running. Ordinary claims also reject controlled finished
sessions, closing an alternative reopening path.

The paused-session query excludes sessions with unresolved open source intervals
without an authoritative boundary. It uses descending start-time/UUID keyset pages,
account-scoped authorization and bounded/validated cursors. Resume/finish revalidate
status under the account transaction lock, so an old displayed list is not authority.

## API / modules

- GET `/v1/time/paused?cursor=…`: up to 50 paused sessions and the next cursor.
- POST `/v1/time/command`: adds `resume` and `finish` to the existing durable command
  contract, preserving command UUID deduplication and generation checks.
- Existing `shared:protocol`, `shared:data`, `shared:domain`, `shared:presentation`,
  `shared:ui` and server boundaries are reused. No module or dependency was added.
- The client paused-session browser is session memory, not credential storage. It
  reloads after app restart; the existing pending-command table provides recovery.

## Verification

The isolated PostgreSQL/two-SQLite-client runner checks account-scoped paging,
competing resumes, expired display state, finished-session guards, migration from
V3, late uploads, remote resume, lost-response replay and finish propagation.
Existing task, timer overlap, TLS, credential, revocation and local data tests remain
in the verification set. Compose checks cover refresh/paging/resume controls,
disabling resume while another account timer is active, and finish confirmation.

Run:

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :shared:ui:jvmTest :shared:presentation:jvmTest :shared:domain:jvmTest :platform:desktop:test --no-daemon
```

Hosted CI, native keyring persistence and the full OS/device lifecycle matrix remain
unverified. The workspace has no Git repository, and its temporary pre-increment snapshot was
no longer available after the runtime reset. Final review therefore inspected the
changed sources directly, together with the recorded edits and migration tests.

Final local results: **89 tests passed**, with 1 opt-in native notification
smoke test skipped. Desktop JAR, backend installDist and `ultima-backend:m4-resume`
Docker builds passed. The paused-session panel render was inspected. No new module
or dependency was added, and no previous migration file was edited. The V3-to-V4
fixture verifies that authoritative session markers are backfilled without changing
raw interval records. No credential literals or unrelated implementation changes
were found in the final source review.

## Remaining M4

Target-device reminder synchronization, logout/workspace-switch UX, snapshot
rebootstrap after restore, interval trimming/reversible exclusions and the remaining
acceptance matrix. Steam/app enforcement remains M5 after M4 and the Linux feasibility
gate. Android remains deferred.

## New files

Only the additive PostgreSQL migration and this report are new in this increment.
Their byte sizes and responsibilities are listed in [M4-resume-files.md](M4-resume-files.md).
