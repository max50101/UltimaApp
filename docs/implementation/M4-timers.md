# M4 — connected timer handoff and offline evidence

> Historical increment report. Subsequent M4 work is complete locally; see [M4 completion](M4-complete.md) for current scope, acceptance and limits. Pending statements below describe the earlier increment.
2026-11-18. Implemented as the next M4 increment. M4 remains in progress; this does
not claim target-device reminders, full account lifecycle or mobile readiness.

## Behavior

A connected desktop uploads its own native time intervals and claims an idle account
timer. When another device owns an active timer, local work remains provisional;
Ultima does not silently take ownership. **Take timer here** is explicit and requires
pausing any different local timer first. It is available in the persistent remote
owner banner and the Account time panel in Time/Server.

The backend serializes account operations and checks the expected generation for
claim/take/pause/stop. A handoff closes the previous authoritative interval and opens
the new one at one server timestamp, increments generation, and emits change events.
Stale stop/pause commands cannot replace newer ownership. Pausing/stopping natively
is immediate offline; the owning desktop releases server ownership when it reconnects.
Rapid pause/resume before synchronization releases the old segment before claiming
the resumed one in a subsequent cycle.

The previous device pauses its native clock on discovering that its claimed segment
lost authority. Any extra time measured before that discovery is retained as raw
local and server evidence, including offline continuation beyond a handoff boundary.
Raw device intervals and authoritative boundaries are separate. Finalized raw
intervals cannot be rewritten, reassigned to another session/device, or reduced.
Only the authenticated source device can upload its raw evidence.

Native history continues to describe this device's records. Remote session metadata
never enters the native monotonic clock tables. Taking a timer creates a new local
segment under the same account session ID. Account totals are a downloaded snapshot,
not a live extrapolation of another device's clock. The UI shows owner and last sync.

## Durable transport and recovery

PostgreSQL V3 adds sessions, raw segment evidence, authoritative generation and exact
request-result deduplication. Prior migrations are unchanged. SQLite migration 7
adds cached account time, segment/generation claims and a durable pending command.
No new module or dependency is introduced.

Timer snapshots reuse the existing transactional outbox. Unsent older snapshots for
one session are marked superseded only when a complete newer snapshot is frozen;
all original operation IDs/payloads remain stored. Frozen requests are retried exactly
and acknowledged after matching server results. Later local changes remain queued.
Network calls occur outside database transactions.

Commands persist before HTTP. After a lost response, replay uses the same command
ID/body. A cached success is checked against current server ownership before a
native segment is opened. A stale cached success never restarts a timer after a
later handoff; the client still remembers earlier ownership so an existing native
clock can be reconciled. Server revocation and account checks apply to every endpoint.

API additions (authenticated):

- GET `/v1/time/state`: authority, confirmed/provisional totals, first 100 review
  intervals, and a fingerprint of the reviewed evidence.
- POST `/v1/time/upload`: retry-safe source-device snapshot; native elapsed evidence
  can only advance while open, and finalized evidence is immutable.
- POST `/v1/time/command`: generation-checked claim/take/pause/stop.
- POST `/v1/time/resolve`: explicit interval retention against the displayed evidence
  fingerprint. Changed evidence rejects the choice and refreshes the client.

The earlier generic `/v1/sync/push` timer envelope remains unsupported; the native
snapshot and authority-command routes enforce different invariants. Timer session
change events still share the account cursor, while raw evidence is queried through
the time API. Client builds without a native TimerClock retain task-only behavior.

## Totals and review

Open intervals, overlaps, clock/boot estimates and continuation beyond handoff remain
provisional. Confirmed totals exclude unresolved overlaps. Provisional totals sum raw
evidence and may overlap; they are not an additional confirmed total.

The user can retain a closed interval and exclude whole overlapping intervals after
confirmation. Raw records are retained. Running overlaps must stop first. Estimated
closed intervals can be approved explicitly. The first implementation retains whole
intervals; arbitrary manual trimming and restoration of excluded choices are not
implemented. A fingerprint prevents a choice based on an old screen from silently
excluding newly arrived evidence. Later source updates invalidate prior approval;
whole-interval exclusions remain explicit exclusions.

If an owning device is offline at handoff, its authoritative boundary provides an
estimated closed view without rewriting raw evidence. Reconnection can reveal more
raw time, which becomes reviewable again. An unclaimed, still-open provisional
interval requires its source device to close it before review.

## Verification

`python3 backend/scripts/test-postgres.py --clients` runs backend and two independent
SQLite clients over actual HTTP and disposable PostgreSQL. Coverage includes:

- Single winner for concurrent claims; stale generations rejected; exact command
  replay has no duplicate mutation.
- Finalized/foreign-device evidence rejected, account isolation and revoked-device
  denial, open-overlap rejection and non-destructive whole-interval selection.
- Review evidence changed after display is rejected before any exclusion.
- Two-device takeover, native clock reconciliation, retained offline excess,
  separate confirmed/provisional totals, and resolved totals visible on both clients.
- Lost claim/take responses, stale replay after another handoff, and rapid pause/resume.

Desktop Compose checks cover the remote ownership banner, explicit takeover,
unchanged local clock display, disabled running-interval review and confirmation
before overlap exclusion. Existing task sync, TLS, local time/reminder and UI tests
remain in the affected verification set. UI rendering is inspected separately.

Local verification: **80 tests passed** (11 backend, 36 data/TLS/two-client,
6 domain, 10 presentation, 14 UI and 3 platform), with one opt-in native notification
smoke test skipped. Desktop JAR, backend installDist and Docker image
`ultima-backend:m4-timers` builds passed. The interval confirmation screenshot was
inspected. Compilation/test-selector failures discovered during implementation were
corrected and rerun. The test-only PostgreSQL stop grace period is now one second;
an interrupted wrapper’s disposable container was explicitly cleaned up.

Source review used `/tmp/ultima-m4-timer-before` because this workspace has no Git
repository. Prior SQLite/PostgreSQL migrations are byte-for-byte unchanged. Review
corrections cover stale cached command recovery, rapid pause/resume, changed-evidence
review rejection, and last-known ownership labeling. No new runtime dependency,
module, embedded credential or unrelated source change was introduced.

## Remaining M4 work / practical limits

- Target-device reminder synchronization and reconciliation.
- Full account logout/workspace-switch UI and snapshot rebootstrap after restore.
- Paused-session browsing/resume/finish were subsequently implemented; see [M4-resume.md](M4-resume.md).
- Interval trimming, reversible exclusion management, and recovery of permanently
  abandoned unclaimed open evidence.
- Native keyring acceptance and broader real OS lifecycle/device matrix.
- Retention/compaction for evidence, source snapshots, request results and changes.

Uploads are bounded by the existing one-MiB HTTP ingestion limit, 1,000 segments per
session snapshot, and one year of elapsed duration per raw segment. Oversized evidence
is rejected, not erased locally; larger-session/chunked uploads require later work.
Review responses show at most 100 intervals at once; resolving them exposes later
items. Native reminders still require the app to be open/minimized. Android remains
deferred. Hosted CI and a forced operating-system reboot were not exercised here.

See [M4-timers-files.md](M4-timers-files.md) for new-file responsibilities and sizes.
