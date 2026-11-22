# M4 — desktop task synchronization increment

> Historical increment report. Subsequent M4 work is complete locally; see [M4 completion](M4-complete.md) for current scope, acceptance and limits. Pending statements below describe the earlier increment.
Desktop/backend first; Android remains deferred. M4 is still in progress.

## Implemented behavior

The desktop now has a **Server** destination. It pairs a workspace with the backend,
shows account/device identity, creates pairing codes, lists/approves incoming device
requests, revokes devices after confirmation, and synchronizes tasks automatically
with a manual Sync now action. Last-sync age, queued tasks and conflicts are visible.
Timers and reminders remain local in this increment; the screen says so explicitly.

Pairing an existing guest workspace requires consent. Local owner references change
atomically across tasks, sessions, segments, reminders and outbox metadata while task,
session, segment and device IDs are preserved. Existing task outbox rows/payloads are
archived with a superseded marker, not deleted or falsely acknowledged. Current task
snapshots are queued in anchor-safe order. Non-task operations remain stored for the
later timer/reminder synchronization work.

SQLite migrations 5 and 6 add non-secret connection metadata, independent server
base revisions, frozen retry envelopes, conflict records, and persistent reconnect
control. Older migrations are unchanged. Local task revisions remain independent
from server revisions. Dense local rank normalization updates local revisions, but
only the moved/edited task's placement intent is transmitted. After a sync cycle,
canonical server ranks are restored for rows without pending drafts so local rank
normalization cannot reorder untouched synchronized cards.

Network requests run outside SQLite transactions. The client pulls retained changes
before pushing, freezes each operation's exact UUID/revision/body before transmission,
then pulls again. The outbox and cursor survive restart. An accepted operation found
in the change log can recover a lost HTTP acknowledgment without duplicate creation.
Each cycle bounds uploads to 100 and pull pages to 100; pending work continues on a
later cycle. Automatic retry uses bounded exponential delay with jitter.

Conflicts preserve the current local draft and authoritative server record. Compare
shows title, notes, status, area, planned date and estimate. Use server version discards
the local draft explicitly; Apply my draft sends a new operation based on the reviewed
server revision and appends at its destination column end. A deleted server task can
only be retained as a **new task ID**, never silently resurrected. Original rejected
operations remain archived. Tasks not accepted by the server can be explicitly discarded.

## Transport and credentials

Ktor client core/Java engine 3.6.0 reuse the established Ktor version; the JVM engine
is isolated in data/jvmMain. Shared coordination stays platform independent. There
are no new modules. Test-only data dependencies on the server, Netty, Flyway and
PostgreSQL exercise the actual APIs; production clients do not depend on server code.

HTTPS uses normal public certificate trust when no pin is supplied. An explicit
SHA-256 leaf certificate fingerprint supports a privately trusted/self-signed server;
certificate validity and HTTPS hostname checks are retained. Redirects are disabled.
Plain HTTP requires explicit consent and a literal 127.0.0.1/::1 URL; LAN HTTP and
localhost-name exceptions are rejected before a code is sent. URLs may not contain
userinfo, paths, query parameters or fragments. Requests have timeouts and streamed
response bodies have a 16 MiB bound.

Device credentials go to Linux Secret Service through `/usr/bin/secret-tool`, with
the secret passed on stdin. No device credential is persisted in SQLite or exposed through general UI
state. The separate pairing-code display is intentional, temporary and hideable.
If the keyring is unavailable or locked, pairing requires explicit session-only
consent; a redeemed credential is kept privately in memory while the user completes
that choice. Session-only credentials require re-pairing after restart.

Disconnect disables automatic reconnect in SQLite **before** clearing the in-memory
credential and attempting OS keyring removal. It remains disconnected after restart
even if the keyring could not be cleared. This is disconnect-with-local-data-retained,
not an account-data wipe or OS access-control boundary. A workspace cannot be linked
in place to a different server/account. `ULTIMA_DATA_DIR` selects a separate workspace.

## Try it

1. Start the backend and desktop using the README commands.
2. With the backend database environment set, create the initial code locally:
   `backend/build/install/server/bin/server bootstrap 'Personal'`.
3. Open **Server** in the desktop. Use HTTPS normally. For the existing local-only
   Compose development listener, enter `http://127.0.0.1:8080` and explicitly allow
   loopback HTTP. Confirm linking existing records and enter the code/device name.
4. If `secret-tool` is unavailable, choose session-only credentials. No package is
   installed automatically. Use Pair/check approval again if storage failed after
   redeeming a code; that credential stays in memory until disconnect/app exit.
5. For a second instance, use a different `ULTIMA_DATA_DIR`. Create a code on the
   connected desktop, enter it on the second, approve the request on the first,
   then press Pair/check approval again on the second.
6. Change tasks and sync. During an outage, keep working locally; review conflicts
   on reconnect rather than discarding drafts automatically.

## Verification and review

Run `python3 backend/scripts/test-postgres.py --clients` for disposable PostgreSQL,
backend API tests and two independent real SQLite clients over HTTP. The runner
creates generated test credentials, binds a random loopback port, and removes only
its own container. The CI backend job now runs this combined check.

Verified scenarios cover guest-data linking with active timer/reminder records,
confirmed second-device pairing, status and anchored order exchange, offline edits,
lost-response/restart recovery, revocation, tombstone-versus-draft copy resolution,
explicit session consent, different-server rejection, disconnect with a locked
keyring, and rejected LAN/plain-host HTTP. Real TLS tests cover a matching leaf pin,
a wrong pin, hostname mismatch and default rejection of an untrusted self-signed
certificate. The test keyring is fake; successful native Secret Service persistence
has not been exercised on this PC, where secret-tool is absent.

Compose checks cover pairing consents, draft details and revocation confirmation;
the rendered conflict screen was inspected. Existing task/time/reminder, presentation,
domain and platform regressions and desktop packaging are included in local checks.
Local results: **70 tests passed**, with the opt-in native desktop notification
smoke test skipped (unrelated to this sync increment). This comprises 7 backend,
32 data/TLS/two-client, 6 domain, 10 presentation, 12 UI and 3 platform tests.
Desktop JAR and backend installDist builds passed. One overlapping desktop build
was interrupted (exit 143); the subsequent sequential desktop checks passed.
Hosted CI has not been run. Source review uses the pre-increment snapshot because
this workspace is not a Git repository.

## Subsequent timer increment

Active timer handoff and whole-interval overlap review were implemented on 2026-11-18;
see [M4-timers.md](M4-timers.md). The local-only timer statements above describe the
original desktop task-sync increment.

## Remaining M4 work

- Paused-session browsing/resume are implemented in [M4-resume.md](M4-resume.md); remaining lifecycle acceptance is pending.
- Target-device reminder sync/reconciliation without duplicate delivery.
- Account logout/workspace-switch UX beyond explicit disconnect and separate data paths.
- Client snapshot rebootstrap after a server restore/cursor reset. Currently it stops
  visibly and preserves local data; automatic destructive reset is not implemented.
- Broader two-desktop OS/lifecycle acceptance and native keyring verification.

See [M4-desktop-files.md](M4-desktop-files.md) for each new file's size/responsibility.

Final review resolved disconnect-on-locked-keyring and mixed local/server rank
issues with regression coverage. No unrelated source changes, new modules, modified
prior migrations or embedded credentials were found. The outstanding M4 work above
is not represented as completed behavior.
