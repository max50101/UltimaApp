# M5 — shared focus-rule settings

> Subsequent account activity replication is now implemented; see [focus activity](M5-audit.md). Earlier audit-pending statements describe this increment.

2026-11-18. This increment adds account-scoped publication and explicit import of focus settings. **M5 remains in progress** while actual Steam behavior, the broader OS/package matrix and remaining hardening gates are open. The [first increment](M5.md) records the native adapter and its limits.

## User flow

1. Pair both desktop workspaces with the same account.
2. Save focus settings on the source desktop, then select **Publish saved focus rule**. This queues the saved version; unsaved editor fields are not published.
3. Wait for automatic synchronization or select **Sync now** in Server on each desktop.
4. On the receiving desktop, open Focus and select **Review shared rule**. Review the conditions, task selection, application groups, time and timezone.
5. Confirm **Import disabled rule**. This replaces saved local settings and leaves focus disabled. Local capability checks and a separate activation confirmation are still required.

Each source device owns one publication. Publishing again creates a new authoritative revision of that device's publication. The UI shows up to 50 cached device publications. Import is a local copy, not a live subscription: future source updates never rewrite an imported or active local policy. Active focus must be disabled before import.

## Ownership and consent

The wire DTO carries logical settings only. It has no activation flag, daily override, executable path, process ID or local capability setting. The backend accepts only the authenticated source device's publication ID, canonicalizes account/device names and validates rules, timezone, allowed application groups, up to 500 distinct task IDs, and account-local task references. Peers cannot edit another device's publication. Unknown fields such as `enabled` are rejected.

The local adapter still resolves native executables from its closed catalog. Unsupported configurations cannot activate imported settings. Device revocation prevents new publishing/sync with the old credential; existing local settings and previously downloaded account data remain retained, as with tasks.

Import confirmation retains both the shared and local revisions that were reviewed. The repository checks both again in one transaction, refuses import while active, clears any imported activation/override state, and records a local audit event. A newer shared publication or local edit causes rejection rather than overwriting unreviewed settings.

## Transport and recovery

Publications use the existing transactional outbox, frozen operation envelope, account revision/cursor and exact retry path. One source device cannot author another source's profile. Lost replies reuse the same operation UUID/request and do not duplicate the publication. A publication conflict or permanent validation rejection archives the original pending requests in place and leaves a visible notice; settings remain unchanged and explicit re-publication is available. Authentication failures retain pending requests until re-pairing.

Normal pull and paginated snapshots cache inert profile records without touching local focus policy. Restore installation rebuilds the profile cache atomically with sync bases, keeps the last explicitly requested publication, and requeues it when it differs from or is absent from the restored server. Local activation, override and revision remain unchanged. Source operation IDs/payloads are retained in the existing outbox history.

Forward migrations:

- PostgreSQL `V5__focus_profiles.sql` extends the existing entity-kind constraint. It does not replace account, task or timer data.
- SQLite `10.sqm` adds profile cache, last-publication intent and publication notice tables. Existing M5 policy/audit data is untouched.

There is no new endpoint family, module, library or runtime requirement. The optional `focus` entity kind uses the existing versioned operation envelope. Older clients continue their supported task/time/reminder flow; an older client unable to recover a snapshot containing this new kind must upgrade, as its existing recovery error instructs. An older backend rejects publication with an actionable retained-request notice. Update backend and desktop together for this feature.

## Verification

Passing commands on final sources:

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar :apps:desktop:jvmTest :shared:presentation:jvmTest :shared:ui:jvmTest :shared:domain:jvmTest :platform:desktop:test --no-daemon
docker build -f backend/Dockerfile -t ultima-backend:m5 .
```

A final focused UI run verified retaining the reviewed local revision even if UI state changes while the dialog is open. PostgreSQL checks use a disposable database and isolated schemas, never application/production data.

| Suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend | 18 | 0 |
| Shared data | 51 | 0 |
| UI | 25 | 0 |
| Presentation | 13 | 0 |
| Domain | 10 | 0 |
| Desktop platform | 9 | 1 |
| Desktop application | 6 | 0 |
| Total | 132 | 1 |

New coverage includes backend source/account ownership, canonical names, invalid app/timezone rejection, rejected remote activation fields, exact retry, revocation, two independent SQLite clients, inert import, active-policy preservation after source update, stale import rejection, existing-M5-policy migration and restored-server publication recovery. Existing native pause/recovery tests also pass; no real user application was paused during this work.

The skipped test is the optional native notification smoke. An initial compile exposed a SQLDelight query result inferred instead of `Unit` in the publishing adapter; it was corrected before passing verification. Existing ScrollableTabRow deprecation remains a warning. Hosted CI and actual Steam/manual OS-matrix checks were not run. No running production container was restarted.

## Review and remaining scope

Reviewed authorization, canonical identity, rule validation, frozen request replay, acknowledgment identity, single-transaction import, stale-review rejection, cache recovery and activation separation against pre-edit source snapshots. Existing applied migrations were not modified. This workspace has no usable Git repository, so no Git diff or commit is claimed.

The native adapter's first-increment limits remain: best-effort X11 native launcher pause monitoring, no game/Flatpak/Snap/Wayland protection claim, and crash recovery by reopening the same workspace. Actual Steam functional testing, broader application/package feasibility, account audit-event synchronization and larger UI/accessibility acceptance remain open M5/readiness work. A stronger/autonomous or privileged system helper still requires separate approval; none was installed here.

New file names, byte sizes and responsibilities: [sharing inventory](M5-sharing-files.md).
