# Joining again with the account ID

2026-11-28. Plan for ADR-034. Step 1 (server) is implemented, see Done. It builds on [account-id-join.md](account-id-join.md) (ADR-032).

## What the user does

1. The Mac was connected, then lost its key: after a restart it shows **Offline**. Under Server & devices it now also shows **Join my account**, with the server and the account ID already filled in.
2. The user presses **Join my account**. The Mac shows the six-digit check code.
3. On the PC: **Mac is signing in again.** *Its previous sign-in stops working.* The user compares the code, ticks that it matches, presses **Allow**.
4. The Mac connects. The device list still has one Mac, and terminals shared with the Mac keep showing on it.

A workspace that was never linked sees the same card as today (ADR-032).

## What exists already

- The client always joins with the workspace's own device ID (`localDevice()`), the same one it had before.
- `admitDevice` writes the device with `INSERT … ON CONFLICT(id) DO UPDATE` of the name and key, so a known device of the same account already keeps its record and gets a new key; the old key stops working because only its hash was stored.
- The same update sets `revoked = FALSE`, and nothing stops a request with the approving device's own ID. These two are what the protection changes.
- `SqlServerSync.startJoin` already accepts a linked workspace on the same server and checks that the account does not change.
- The account number lives only in memory on the client.

## Server

- `AccountJoinPending` gains `rejoin: Boolean` and `knownName: String?`: whether the request's device ID is a device of this account, and its name on record. Computed when the pending list is read; not shown to the new device.
- `allow`: refused (`409 own_device`) when the request's device ID is the caller's own.
- The request ends as `DECLINED` with an optional `reason = "device_removed"` in the status when its device ID is a revoked device of this account; this is decided when the approving device allows, so before that the request looks like any other. No new state, so older clients still read the status. Join by account ID never sets `revoked = FALSE`. Link pairing keeps its current behaviour; it is outside this work.
- No change to what an unknown or a known device ID looks like to the requester before approval.
- Logged: nothing new; device IDs and names stay out of the logs as now.

## Client

- `:shared:data`:
  - the account number is stored with the binding (one local migration), filled from `DeviceIdentity.accountNumber` on every verify and admit, cleared with the binding;
  - `startJoin` for a linked workspace uses the binding's connection with its pinned certificate, not the record-only mode, and does not need the link consent; the check code is computed from the pinned fingerprint;
  - the pending list carries `rejoin` and `knownName`;
  - a request declined with `device_removed` maps to a clear failure: "This device was removed from your account. Use a connection link."
- `:shared:presentation`: `joinAvailable` also when linked and not connected; the join view of a linked workspace starts with the server and the account number filled in and no search; `JoinApproval` shows rejoin.
- `:shared:ui`:
  - `AccountJoinCard` on a linked, offline workspace: "Sign in again with your account ID", server and ID prefilled, no consent box;
  - `JoinApprovalDialog`: for a rejoin, the title "<name on record> is signing in again" and the line "Its previous sign-in stops working."; the name on record, not the requested name; for the approver's own ID, no Allow.

## Steps

Each step is implemented, tested and reported before the next.

1. **Server.** Pending fields, own-device refusal, revoked-device refusal. Tests: a known device joins again and keeps its ID, the old key is refused and the new one works, the device list has one entry; the approver cannot allow its own ID; a revoked device is refused and stays revoked; an unknown ID looks the same as before to the requester; another account sees nothing.
2. **Client.** Stored account number (migration), rejoin over the pinned connection without consent, the new pending fields, the refused mapping. Tests against the real server on PostgreSQL: a linked workspace loses its key and joins again; terminal shares with chosen devices keep reaching it; a changed server certificate fails the join.
3. **Screens.** Card on a linked offline workspace, approval prompt for a rejoin. Presenter and UI tests.
4. **Review** by the `reviewer` role with the security rules.
5. **Acceptance PC ↔ Mac:** start the Mac app again so its key is gone, join again, check one Mac in the list and that a terminal shared with the Mac still shows; revoke the Mac and check that joining by ID is refused.

## Not in this work

- A key store on macOS (the Keychain), so the Mac keeps its key between launches. Until then the Mac has to join again after each start, with an Allow on the PC each time.
- Changing link pairing so it no longer re-activates a revoked device.

## Risks and assumptions

- A device ID is not a secret: any device of the account sees the others' IDs. Someone on the network who knows the account number and a device ID can ask to join as that device; the approval with the check code is what stops it, as for a new device.
- Allowing a rejoin signs out the old key of that device at once, even if it was still in use somewhere. The prompt says so.
- Assumed from the code, not yet tested: the server refuses the old key immediately after the update (only its hash was stored).

## Done

### Step 1, server (2026-11-28)

- Migration `V12__account_join_reason.sql`: `account_join.decline_reason`, empty or `device_removed`.
- Protocol: `AccountJoinPending` gains `rejoin`, `removed` and `knownName`; `AccountJoinStatus` gains `reason`. All optional with defaults, so older clients and servers read each other's messages.
- `AccountJoinService`:
  - the pending list says, per request, whether its device ID is an active device of the account (`rejoin`) or a removed one (`removed`), with the name on record;
  - `allow` answers `409 own_device` for the caller's own device ID and leaves the request as it was, to be declined;
  - `allow` for a removed device ends the request as declined with `device_removed` instead of allowing it;
  - collecting the key checks again: a device removed between Allow and collection gets no key and the same reason;
  - the reason is shown to the new device only in a declined status.
- Nothing else changed in admitting a device: a known active device keeps its record and gets a new key, which is what makes the old key invalid.

Deviation from the plan: the plan had two new pending fields; `removed` is a third, so the approving device can say that the request cannot be allowed, instead of learning it only after pressing Allow. A decline reason is stored in a new column rather than derived from the device list when the status is read, so a request that a user declined by hand never tells the requester that its device ID belongs to a removed device.

Tests, `AccountJoinServiceTest` on PostgreSQL:
- `aKnownDeviceSignsInAgainAsItselfWithANewKey`: first join is reported as new; the second with the same ID as a rejoin with the name on record, and looks like a first request to the requester; the old key works until Allow; afterwards one device record, the new key works, the old one is refused.
- `theApproverCannotAllowItsOwnIdentityAndARemovedDeviceStaysRemoved`: own ID refused with `own_device` and the approver's key keeps working; a removed device's request looks ordinary until acted on, then ends as `device_removed` with no key and the device still removed; removal between Allow and collection gives no key either; a hand-declined request carries no reason.

Checks: `python3 backend/scripts/test-postgres.py --clients`: 57 server and 79 client storage tests, none skipped (the migration test upgrades every older schema through V12). `python3 backend/scripts/test-restore.py` passes.

Assumption now tested: the old key is refused immediately after a rejoin.

