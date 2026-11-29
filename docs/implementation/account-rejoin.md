# Joining again with the account ID

2026-11-28. Plan for ADR-034. Steps 1 (server), 2 (client) and 3 (screens) are implemented, see Done. It builds on [account-id-join.md](account-id-join.md) (ADR-032).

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

### Step 2, client (2026-11-28)

- Local migration `19.sqm`: `sync_binding.account_number`. It is written whenever the server confirms the identity (connect, pairing, join) and read for `ServerStatus.accountNumber`, which is now set for every linked workspace, also offline. An older server sends no number and nothing is stored.
- `AccountJoinExchange`:
  - `start` takes the certificate a linked workspace already trusts; when the server shows another one the attempt ends before anything is kept, with "The server presented a different certificate…";
  - a request declined with `device_removed` ends as a failure that says to use a connection link;
  - the approving side gives each request a `JoinKind`: `NEW`, `AGAIN`, `REMOVED` or `THIS_DEVICE` (its own device ID), shows a known device under its name on record, and refuses to allow `REMOVED` and `THIS_DEVICE` itself, before the server would.
- `SqlServerSync.startJoin` passes the pinned certificate of the link. The consent to link local records was already asked only of an unlinked workspace.
- Domain: `JoinKind` and `JoinApproval.kind`.
- Server, a small addition to step 1: a device that signs in again keeps its name on record; the name its request claims is not taken, since the approver was shown the recorded one.

Deviation from the plan: the plan said a linked workspace joins "over its pinned certificate, not the record-only mode". The first call still records the certificate, and it is compared with the pinned one at once; every later call uses the pinned connection as before. The effect is the same, and the transport keeps one way of starting a join. The request itself (account number, device ID, name, commitment) reaches a false server before the comparison; none of it is secret.

Not done from the plan's test list: "terminal shares with chosen devices keep reaching it" is not tested with a terminal; the test checks what that depends on, the unchanged device ID and the single device record.

Tests:
- `AccountJoinFlowTest.aLinkedWorkspaceThatLostItsKeySignsInAgainAsTheSameDevice`, real clients and server over TLS on PostgreSQL: a laptop joins keeping its key only for the session; started again on the same workspace file it is linked, offline and knows the account number; it joins again without the link consent, the approver sees `AGAIN` and the recorded name, the device ID is unchanged and the account has one laptop under its name; a request with the approver's own device ID is `THIS_DEVICE` and cannot be allowed; after removal the laptop's request is `REMOVED`, the approver refuses, an Allow sent past the client is refused by the server and the laptop is told to use a link; with another certificate on the same address the linked workspace stops at once.
- `AccountJoinServiceTest`: the rejoin test now asks with another name and checks the recorded one stays.

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 57 server and 80 client storage tests, none skipped (`DatabaseTest` upgrades every older local version to 19).

### Step 3, screens (2026-11-28)

- `ServerScreen`: the join card is shown on every workspace that is not connected and not locked, linked or not. The **Account ID** row with Copy and the hint for adding a device are shown only while connected, because only a connected device can allow a join.
- `AccountJoinCard` on a linked workspace: **Sign in again with your account ID**. It names the device and the server, shows the stored account ID, offers "Keep credentials only until the app closes" and one button, **Sign in again**. No search, no server choice, no consent to link records. A workspace linked before the number was stored gets an Account ID field. After a failure, **Try again** returns to this first step.
- `JoinApprovalDialog` by kind of request:
  - a device signing in again: "<name> is signing in again", "Allowing gives <name> a new sign-in. Its previous sign-in stops working."; the code is compared as before;
  - a removed device: "<name> was removed from this account", no code and no Allow, only Decline, with the way back through a connection link;
  - a request with this device's own ID: "A request uses this device's identity", only Decline.
- The presenter is unchanged: the card sends the existing `StartJoin` with the linked server, the stored ID and the device name.

Deviation from the plan: `JoinApproval.kind` replaces the planned "shows rejoin" flag and also covers the removed and own-device cases; `joinAvailable` did not need to change, the screen decides.

Tests, `ServerUiTest`: a linked offline workspace shows the card with its account ID, searches for nothing, does not ask the link consent and sends `StartJoin` with the linked server, ID and name; a failure returns to the first step; without a stored number the ID is typed; a locked workspace offers no join; the add-device hint is absent offline. The approval dialog names a rejoin and still needs the code and the tick; a removed device and the own-device request have no Allow and no code, and Decline works. Screenshots: `build/reports/screens-account-rejoin.png`, `screens-join-again.png`.

Checks: `./release-checks.sh clients` passes. Not run in the real application yet.

### Step 4, review (2026-11-28)

An independent read-only review of `c34eaca..f504a5e` by the `reviewer` role with the security rules; findings 1, 3 and 4 were then checked against the code, 2 and 5 follow from code read in step 3.

No Critical or High issue. Confirmed as correct: a key is replaced only after Allow on a connected device of the same account; the server refuses the caller's own ID; revocation is checked at Allow and again under the account lock at collection, and no join-by-ID path re-activates a device; requests look the same to the requester for known, unknown and removed IDs until a connected device acts; a linked workspace never rewrites its server or certificate; both migrations only add a nullable column.

Findings, all fixed (see "Review fixes" below):

1. **Medium.** A workspace linked to a server without a pinned certificate (a publicly trusted one) passes `pinned = null` to the join, so nothing is compared at the start; after Allow the server has already replaced the key, and `advanceJoin` then fails its own comparison of the empty pin with the recorded one and drops the key. Every retry repeats this. Older code, made reachable by showing the card on linked workspaces. Direction: refuse before sending anything when the link has no pin, and never drop a key that was collected.
2. **Low/Medium.** The message "This device was removed from your account. Use a connection link." cannot appear in the shipped flow: for a removed device the prompt offers only Decline, and a decline stores no reason, so the device reads "declined on your other device". Direction: let Decline on a removed device's request record the reason, or correct ADR-034.
3. **Low.** `allow` does not require that the caller is the device that sent the challenge; `approver_device` is written and never read. Only the client's own bookkeeping ties Allow to a compared code. Not an escalation among devices of one account today. Direction: require `approver_device == caller` in `allow`.
4. **Low.** "The old key stops working at once" does not cover an open terminal stream: revocation drops the device's stream, a key replacement does not, so a stream opened with the old key lives until the relay's revalidation within a minute. Direction: drop the stream when a rejoin is collected.
5. **Low.** A request with a connected device's own ID is still answered by that device; other devices then say "Another of your devices shows the check code… Allow it there", though that device shows none. Fails safe. Direction: do not answer barred requests, or change the text.

Risks noted: with a newer client and an older server a rejoin shows as a new device and the old server would also re-activate a removed one, so the server is deployed first; a device ID of another account shows as new and fails only after Allow; a device whose key was replaced elsewhere shows connected until its next call. Documents to correct: ADR-034 still says "Not implemented" and "two optional fields".

Tests missing: the no-pin rejoin; a rejoin approved by a third device while the device is connected; Allow by a device that did not send the challenge.

### Review fixes (2026-11-28)

1. **No pinned certificate.** `SqlServerSync.startJoin` refuses a linked workspace whose link has no pinned certificate before anything is sent: "Signing in again with the account ID needs a server whose certificate this workspace pins. Use a connection link." No request exists that an Allow could turn into a replaced and then dropped key.
2. **Removed device is told why.** Declining the request of a removed device ends it with `device_removed`, so the device shows the message about the connection link. Any other decline carries no reason. This reverses the choice of step 1 not to give a reason on a decline by hand: a device ID is a random identifier that only the device and its account know, so the reason tells a stranger nothing.
3. **Only the answering device allows.** `allow` requires that the caller is the device that sent the approver's value, else `409 not_approver`.
4. **Open terminal stream.** When a key is handed out, the join route ends that device's terminal stream through the same hook as revocation.
5. **Barred requests are not answered.** A device does not send its value for a request it may not allow (its own ID, or a removed device). No other device then says that it shows a code, and a removed device's request stays unanswered until it is declined or expires.

ADR-034 was corrected: implemented status, three pending fields, the two new protections and the deployment order.

Tests:
- `AccountJoinServiceTest.onlyTheAnsweringDeviceAllowsAndADeclinedRemovedDeviceIsToldWhy`: a second device of the account cannot allow a request the owner answered; a declined removed device gets `device_removed`, another declined request gets no reason.
- `AccountJoinFlowTest`: the rejoin test now keeps a terminal stream open under the old key and checks it ends within seconds of the rejoin; the own-ID request stays unanswered; the removed laptop's request is neither answered nor allowed and, once declined, the laptop is told to use a link. New `aWorkspaceLinkedWithoutAPinnedCertificateSendsNoRejoinRequest`: the refusal, and no request row on the server.

Still not tested: a rejoin approved by a third device while the device itself is connected.

Checks: `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 58 server and 81 client storage tests, none skipped.

### Acceptance status (2026-11-30)

Step 5 was not reported by the owner yet. The Mac now keeps its key (ADR-036), so the steps changed: see list 1 in [M6D-B4.md](M6D-B4.md).
