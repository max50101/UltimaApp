# M6D step B3 — regression and security checks as one command

2026-11-21. Implements B3 of [remaining-plan.md](remaining-plan.md). **Exit met locally:** one command runs every check and passes. It has not run on hosted CI, because the repository does not exist yet (B0).

## The command

```sh
./release-checks.sh            # everything
./release-checks.sh clients    # desktop and shared client suites
./release-checks.sh backend    # server, storage, sync and restore suites
```

It needs Java 21, Python 3 and Docker. Databases are disposable containers with generated passwords; application data is never used. Both CI jobs in `.github/workflows/build.yml` now call the same script, so local and CI runs cannot drift. Compared with the previous workflow, CI additionally runs the desktop app tests and the restore rehearsal.

The server and storage suites skip themselves when no test database is configured. The script therefore fails if either suite ran no tests or skipped any, so a security test cannot pass by not running.

## Inventory

| Required check | Where it is proven | Status |
| --- | --- | --- |
| SQLite migration, every step | `DatabaseTest.everyHistoricalVersionUpgradesWithoutLosingRows` (new): for each version 2 to 15, builds that version, puts a row in every table that accepts one, upgrades, and checks no table lost rows. Purpose-written fixtures exist for versions 2, 3, 4, 9, 10, 11, 12, 13, 14 and 15. | Closed, see gap 1 |
| PostgreSQL migration, every step | `AccountSyncTest.everyMigrationStepKeepsExistingAccountsCredentialsAndTasks` (new): for each of V2 to V9, creates an account, device and task at that version, upgrades, and checks the credential still authenticates and the task is still served. Purpose-written fixtures exist for V4 (timer authority) and V9 (file receipts). | Closed, see gap 2 |
| Pairing expiry | `AccountSyncTest.confirmedPairingExpiryAndRevocation`; receive codes in `FileSharingServiceTest.receiveCodesExpire…` | Existing |
| Pairing rate limit | `AccountSyncTest.snapshotPaginationKeepsItsWatermarkAndPairingIsRateLimited` | Existing, see gap 3 |
| Revoked device | `AccountSyncTest.confirmedPairingExpiryAndRevocation` and the 401 checks after `revoke` in the sync and focus-history tests; client side in `ServerSyncTest.revokedReminderRecipient…` | Existing |
| Cross-account access | `AccountSyncTest` (focus history, text inbox), `TimeServiceTest` (outsider), `FileServiceTest`, `FileSharingServiceTest.grantsAuthorizeAnAccountPerChunk…`, `ServerSyncTest.separateAccountWorkspacesDoNotShareContentOrLogoutState` | Existing |
| Transfer quota | `FileServiceTest.boundsQuotaExpiryAndFailedPurgeRetainReservations`, `failedDeletionRetainsQuota…` | Existing |
| Path traversal | Server storage keys: `DiskBlobStoreTest.wrongHashDoesNotPublishAndNamesNeverResolveOutsideTheRoot` (including a symlink). Server file names: the rejected-name loop in `FileServiceTest.boundsQuota…` (`../outside`, `a/b`, `a\b`, `..`, control characters). | Existing, see gap 4 |
| Log scan for tokens and message bodies | `backend/scripts/test-restore.py` (new assertion): after two real server runs it reads both server logs and fails if they contain any device credential, pairing code, receive code, the message text, the database password, or a rejected bearer value. | Closed, see gap 5 |
| Backup and restore together | `backend/scripts/test-restore.py`, now part of the command and of CI. The Compose-level procedure was rehearsed by hand in [M6D-B2.md](M6D-B2.md). | Existing, newly wired |

## Gaps that remain

1. **SQLite synthetic rows are generic.** The new check proves that no step drops rows, not that each step transforms meaningful data correctly; versions 5 to 8 have no purpose-written fixture. Tables whose constraints reject the synthetic row are skipped for that version without failing the test.
2. **PostgreSQL per-step data is account, device and one task.** Timer, focus, inbox and file rows are covered only by the V4 and V9 fixtures and by the fact that every test migrates an empty schema through all ten steps. V10 has no fixture that starts from V9 with inbox data other than through the V9 receipt test.
3. **Rate limiting is tested at the store, not through HTTP.** No test sends repeated pairing attempts to the route and observes the 429.
4. **Client-side save paths have no traversal test.** `TransferFiles` resolves the user's chosen destination and its temporary file; no test feeds it a hostile received file name.
5. **Only server logs are scanned.** The desktop app ships without a logging backend, so it writes no log today; nothing guards that if one is added. The scan covers the flows the restore rehearsal exercises, not every endpoint.
6. **Not automated at all** (other release-checklist lines, outside B3): accessibility, packaging and upgrade, and the capability matrix. They are B1, B4 and B5.

## Result of the full run

`./release-checks.sh` on the development PC, exit code 0.

| Suite | Passed | Skipped | Failed |
| --- | ---: | ---: | ---: |
| Shared domain | 10 | 0 | 0 |
| Shared presentation | 18 | 0 | 0 |
| Shared UI | 41 | 0 | 0 |
| Desktop platform | 24 | 2 | 0 |
| Desktop app | 6 | 0 | 0 |
| Backend (disposable PostgreSQL) | 36 | 0 | 0 |
| Shared data, including two-client sync against a real server | 67 | 0 | 0 |

The skipped desktop-platform tests are the two that need opt-in environment variables (real notification service, installed Flatpak runtime). The restore rehearsal printed its pass line including the log scan.

One thing surfaced while writing the SQLite check: schema version 1 is the empty database, so the loop starts at version 2.

## Changes

- `kmp/shared/data/src/jvmTest/.../DatabaseTest.kt`: the every-version test and two small helpers.
- `backend/src/test/.../AccountSyncTest.kt`: the every-step test; the test database helper can stop at a target version and reuse a schema.
- `backend/scripts/test-restore.py`: log scan and one deliberately rejected request.
- `.github/workflows/build.yml`: both jobs call the script.
- No production code changed.

## New files

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| `release-checks.sh` | 1858 | The one command for all automated regression and security checks; also the entry point of both CI jobs and the no-silent-skip guard. |
| `docs/implementation/M6D-B3.md` | — | This inventory and report. |
