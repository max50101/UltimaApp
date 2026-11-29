# Joining an account with an account ID on the local network

2026-11-24. Architect plan for ADR-032. Nothing in this file is implemented. It builds on the link pairing of [pairing-comfort.md](pairing-comfort.md) (ADR-030), which stays as the fallback.

## What the user does

1. On a connected device, Settings or Devices shows **Account ID**, for example `482 119 034`.
2. On the new device: open Ultima, choose **Join my account**. The device name is prefilled.
3. The new device finds the server on the network by itself. The user types the account ID.
4. Both devices show the same six-digit check code. The connected device asks "Allow <name> to join?".
5. The user compares the codes and presses **Allow**. The new device is in the account and starts synchronising.

If nothing is found within a few seconds the new device says so and offers the connection link field.

## Parts

### 1. Account ID

- Nine random decimal digits, unique per server, created with the account and for existing accounts by a migration. Shown grouped in threes.
- It selects the account. It is not a secret and gives no access by itself.
- Returned by the existing identity call so every connected device can show it.

### 2. Finding the server

- A connected desktop application announces a DNS-SD service (proposed type `_ultima._tcp`) while its workspace is linked and unlocked. The announcement holds the server address it uses and a format version. Nothing else: no account ID, no fingerprint, no device name.
- The new device browses for that service for a few seconds and collects the distinct addresses. With several servers on one network it tries the account ID against each.
- Desktop implementation, to be chosen by the implementer with a written justification (AGENTS.md dependency rule):
  - a JVM discovery library, which also covers a later macOS desktop; or
  - the system's discovery service through its command-line tools, like the existing use of `secret-tool`; no new dependency, Linux only, and absent on some systems.
- The server does not announce: it runs in a container that publishes a single port on one address.
- Announcements are untrusted input. Accept only an `https://host:port` address on a private or link-local range, apply a length limit, and never send anything secret to it before step 3 completes.

### 3. The exchange that replaces the fingerprint

Names: N is the new device, A the approving device, F the certificate fingerprint. All messages pass through the server.

| Step | Who | What |
|---|---|---|
| 1 | N | Connects by TLS and records the fingerprint it was shown, `F_N`, without trusting it. Creates a random 32-byte value `r_N`. |
| 2 | N → server | Join request: account ID, device name, device ID, and the commitment `SHA-256(r_N)`. Receives a request ID and a request secret for later calls. |
| 3 | A | Sees the pending request, creates a random 32-byte `r_A`, sends it. |
| 4 | N | Receives `r_A`, then reveals `r_N`. |
| 5 | A | Receives `r_N`, checks it against the commitment, and refuses on mismatch. |
| 6 | N and A | Each shows `code = first six decimal digits of SHA-256("ultima-join-1" ‖ F ‖ request ID ‖ r_N ‖ r_A)`. N uses `F_N`; A uses the fingerprint it pins. |
| 7 | A | The user compares and presses Allow or Decline. |
| 8 | N | On Allow, receives its device credential on the same connection and pins `F_N`. |

Why this holds: a false server has another certificate, so it must make two different inputs give the same six digits. N's value is fixed by the commitment before `r_A` is known, and `r_A` is fixed before `r_N` is revealed, so the false server cannot search for a match. It succeeds once in a million tries, and every try needs the user to press Allow on a request they started themselves.

Rules that must not be relaxed:

- N sends the reveal only after it has `r_A`; A shows no code before it has verified the reveal.
- The code is computed on the devices. The server never supplies it.
- The credential is issued only after Allow, only to the holder of the request secret, once.
- Requests expire after five minutes. At most three pending requests per account; a new one beyond that is refused.
- Join calls are rate limited per source address like `/pair/join` today, and an unknown account ID is answered exactly like a known one, so IDs cannot be probed.
- Nothing from the exchange is logged.

### 4. Server

- Migration: account ID column, unique, filled for existing accounts. Table for join requests (request ID, account, device ID and name, commitment, both values, state, expiry, hash of the request secret).
- Unauthenticated, rate limited: create request; poll and reveal with the request secret.
- Authenticated: pending requests appear with the existing pending list; send `r_A`; allow; decline. Decline becomes a real server call here, unlike the local-only decline of ADR-030.
- The credential and device record are created by the same code path as confirmed link pairing.

### 5. Clients

- `:shared:domain`: account ID format, check-code computation, request states. Pure, unit tested with fixed vectors that the iOS client will reuse.
- `:shared:data`: transport mode "record the certificate, do not trust it" restricted to the join calls; the existing pinned mode after success. Discovery behind a small port so the desktop adapter and the later iOS adapter are separate.
- `:platform:desktop`: discovery announce and browse.
- `:shared:presentation`: join flow as a state machine on flows (searching, enter ID, waiting, compare, joined, failed); approval side extends the existing request watching.
- `:shared:ui`: **Join my account** as the first choice on an unlinked workspace, the link field second, manual details third. Account ID display with Copy. Approval prompt with the check code. Design it in `docs/design/prototype.html` first.
- Existing consent stays: linking local records to the account is still an explicit choice.

### 6. Later, not in this work

- iOS client (M8): system discovery with its local-network permission, the same exchange, plus scanning a QR code that carries the ADR-030 link.
- Public server (ADR-031): the app knows the address in advance, discovery is skipped, the same account ID and exchange are used.

## Order of work

1. Domain: ID format, check code, test vectors.
2. Server: migration, endpoints, limits, tests including probing and replay.
3. Transport mode and the join state machine, tested with two clients against the real server.
4. A test that puts a false server between the two clients and asserts the codes differ and no credential is issued.
5. Discovery on the desktop, behind its port; decision note on library versus system tool.
6. Screens, after the prototype update.
7. Review of the exchange by someone other than its implementer (the `reviewer` role with the security rules), before release.
8. Acceptance on two PCs in one network: time from opening the new device to "connected"; then with the connected application closed, on a guest network, and with two servers on the network.

## Risks and assumptions

- **The exchange is the security of the feature.** A shortcut in step order silently removes the protection. Hence the false-server test and the separate review.
- **Discovery depends on the network.** Routers with client isolation, some VPNs and firewalls block it. The link fallback must be one click away, not hidden.
- **A connected desktop application must be running** for both discovery and approval. A phone as the only other device cannot announce in this plan.
- **Not verified for this plan:** whether the Linux discovery service is present on the supported distributions, and the current number of the next server migration (V10 exists; check before numbering).
- **User comparison.** People press Allow without reading. The prompt shows the code large and names the device; the request only exists because the user started it on the other device a moment ago.

## Implementation status

2026-11-24: step 1 (domain) and step 2 (server) are implemented. 2026-11-25: step 3 (client exchange) and step 4 (false-server test) are implemented, and step 5 (discovery). Steps 6 to 8 are not started.

Done, in `:shared:domain`:

- `AccountId` (`AccountJoin.kt`): nine digits, shown as `482 119 034`; parsing accepts spaces, hyphens and dots between digits and refuses everything else with a message for the user. Generating IDs is left to the server (step 2).
- `JoinCheck` (`AccountJoin.kt`): the commitment `SHA-256(r_N)`, a constant-time check of the reveal against it, the six-digit check code and its grouped display.
- `JoinRequestState`: the states the server will keep (step 2).
- `Sha256.kt`: SHA-256 in plain Kotlin, internal to the module.

Precise definitions this step had to choose, now the contract for every client:

- **Check code input:** the ASCII text `ultima-join-1`, the certificate fingerprint as its 32 raw bytes, the request ID as ASCII (`[A-Za-z0-9-]{1,64}`), `r_N`, `r_A` (32 bytes each), with no separators. Only the request ID has a variable length, so the input cannot be read two ways.
- **"First six decimal digits"** is defined as: the first eight bytes of the hash as an unsigned big-endian number, modulo 1 000 000, padded with leading zeros. The bias of the modulo is below one in ten million per code.
- The fingerprint is accepted with colons and in upper case and must be 64 hexadecimal digits; there is no code without a fingerprint, so a future public server (ADR-031) must still supply one.

Deviations from this plan, each with its reason:

- **SHA-256 is written in Kotlin instead of taken from the platform.** The domain module has no crypto dependency and is meant to be reused by the iOS client; a platform binding would need separate code per platform. It is checked against the FIPS 180-4 test vectors, including the million-character one. It hashes a few hundred bytes per join, so speed does not matter.

Tests: `AccountJoinTest` (standard SHA-256 vectors; check-code vectors computed independently with Python's `hashlib`; leading zeros; a different certificate gives a different code; every input changes the code; commitment and reveal; malformed fingerprint, request ID and values; account ID parsing and display).

### Step 2, server (2026-11-24)

- Migration `V11__account_join.sql`: `account.number`, nine digits, unique, filled for existing accounts; table `account_join`. New accounts get their number from `SecureRandom` in `IdentityService.bootstrap`.
- `GET /v1/me` and the pairing reply now include `accountNumber` in `DeviceIdentity` (an optional field; older clients ignore it).
- `AccountJoinService` with `AccountJoinRoutes`:

| Call | Who | Does |
|---|---|---|
| `POST /v1/join/request` | new device, no credential, 20 per minute per address | account number, device ID and name, commitment; returns request ID, request secret, expiry |
| `POST /v1/join/status` | new device with the request secret, 60 per minute per address | state, the approver's value once sent, and on the first call after Allow the identity and credential |
| `POST /v1/join/reveal` | new device with the request secret, same limit | its value; accepted only after the approver's value |
| `GET /v1/join/pending` | connected device | live requests of its account with commitment and both values |
| `POST /v1/join/{id}/challenge` | connected device | its value; once, before the reveal |
| `POST /v1/join/{id}/allow` | connected device | only after the reveal |
| `POST /v1/join/{id}/decline` | connected device | ends the request; a real server call now |

- The device record and credential come from the same function as link pairing (`admitDevice`), with the same refusal for a device of another account.
- The request secret is stored as its SHA-256 and is sent only in bodies. Nothing of the exchange is logged; the restore rehearsal's log scan passes.

Deviations from this plan, each with its reason:

- **Requests are kept by account number, not by account, and the limit of three live requests counts per number.** Counting only real accounts would let anyone find a real number by starting four requests and seeing the fourth refused. The cost: someone who knows a number can occupy its three places for five minutes and make the connected devices show strangers' requests. Decline frees a place.
- **The server also checks the reveal against the commitment** and ends the request on a mismatch. The approving device must still check it itself; the server check only stops a broken request early.
- **Separate `GET /v1/join/pending`** instead of extending `/pair/pending`: the two lists carry different fields and the link pairing list stays unchanged for current clients.
- **The status check is limited to 60 calls a minute per address,** not 20 like `/pair/join`: the new device checks every two seconds, and these calls need the 256-bit request secret, so the limit only protects resources.
- **Migration tests on older schemas** now create their account directly in SQL (`LegacyFixtures.kt`), because the current `bootstrap` writes the number column that older schemas do not have.

Tests: `AccountJoinServiceTest` (full exchange with both sides computing the same code; one credential only; a number without an account answered exactly like a real one, including the limit and expiry; wrong or missing secret; another account sees and changes nothing; a reveal that does not match ends the request; decline and expiry issue nothing; a device of another account cannot move; malformed input refused; the routes over HTTP, including the per-address limit). The migration test now upgrades every schema from V2 to V10 and checks the account got a number. `./release-checks.sh backend`: 52 server tests and 73 client storage tests, none skipped, and the restore rehearsal pass.

Not done in this step: the false-server test (step 4) needs the client side of step 3.

### Step 3, client exchange (2026-11-25)

- `SyncTransport` has the seven join calls. `DesktopSyncTransport.requestAccountJoin` is the only call that accepts a certificate it does not trust yet: it runs on its own short-lived client, accepts any unexpired leaf certificate, keeps the hostname check and returns the SHA-256 of the certificate with the ticket. Every later call of the request pins that fingerprint, so the whole exchange runs against one certificate. Plain HTTP is refused, because there is no certificate to put into the code.
- `AccountJoinExchange` (`:shared:data`) holds the order for both sides:
  - new device: commitment first; reveal only after it holds the approving device's value; the code from the recorded certificate; it refuses an approving value that changes, and an identity for another device or account number;
  - approving device: answers each new request with its own value once, keeps it in memory, checks the reveal against the commitment and its own value itself, computes the code from the certificate it pins, and refuses Allow for any request whose code it did not compute. A reveal that does not fit is declined from this device as well.
- `SqlServerSync` implements the new domain interface `AccountJoining` (`startJoin`, `advanceJoin`, `cancelJoin`, `joinRequests`, `allowJoin`, `declineJoin`). The credential is saved and the workspace linked by the same code as link pairing (`admit`, extracted from `pair`), with the same consent to link local records. The workspace then pins the certificate the request was sent over.
- The desktop application passes `SecureRandom` for the values (`joinRandom`).

Deviations from this plan, each with its reason:

- **The protocol state machine is in `:shared:data`, not `:shared:presentation`.** The order of the exchange is the security of the feature and belongs next to the transport, where it is tested against the real server. The screen states (searching, enter ID, waiting, compare, joined, failed) need discovery and the screens and come with steps 5 and 6, on top of `AccountJoining`.
- **Random bytes are passed to `SqlServerSync`** (`joinRandom`) instead of an `expect` function: the data module has no secure random source in common code, and the optional iOS targets would need their own one now. Without it, joining by account ID says it is unavailable.
- **The approving device needs a pinned certificate.** It has no other fingerprint to put into the code. Every workspace linked by a link or by this join has one; a later public server with a CA certificate (ADR-031) must also provide its fingerprint.
- **With several connected devices, the first to answer is the one that shows the code.** The others list the request without a code and can only decline it. The values live only in memory: after a restart of either device the attempt must start again.
- **A credential that could not be saved** (keyring locked) is kept in memory, as with link pairing; starting the join again with session-only credentials uses it instead of asking the server again.

Tests: `AccountJoinFlowTest` (`:shared:data`, real server over TLS with a self-signed certificate for `localhost`, two and three clients): nothing is sent without consent to link local records; plain HTTP refused; no reveal before the answer; Allow refused before the approving device computed the code; both devices show the same six digits; after Allow the new device is connected, in the same account and pins the certificate; the credential is collected once; a declined request ends and issues nothing; a number without an account waits and never shows up on the connected device; cancel forgets the attempt. `python3 backend/scripts/test-postgres.py --clients`: 52 server tests and 74 client storage tests, none skipped. `./release-checks.sh clients` passes.

Not done in this step: discovery (step 5), screens (step 6).

### Step 4, false-server test (2026-11-25)

Two tests in `AccountJoinFlowTest` put a false server between the new device and the real server. The false server has its own self-signed certificate for the same name, `localhost`, and relays to the real server; the connected device talks to the real server directly. Each test runs the exchange to the point where both devices show a code, declines on the connected device, and asserts: the codes differ, the new device ends with Declined, is not linked and not connected, no device was added to the account, and no credential passed the false server.

- **Relay:** every call passes unchanged. The codes differ only because the new device puts the certificate it was shown into its code.
- **Invented answer first:** the false server tries to learn the new device's value before the connected device answers. It shows the new device an answer it made up, keeps the reveal, passes it to the real server once the real answer exists, and keeps showing its own answer so the new device notices no change. The connected device accepts the reveal, which does fit the commitment, and still shows another code: the false server learned the value only after its answer was fixed.

The test is shown to catch the fault it is meant for: with the false server given the real certificate, the relay test fails because both codes are equal.

What the tests do not cover, by the nature of the exchange: a user who presses Allow although the codes differ lets the false server in. The prompt (step 6) must make the comparison hard to skip. Equal codes by chance happen once in a million attempts.

Tests: `python3 backend/scripts/test-postgres.py --clients`: 52 server tests and 76 client storage tests, none skipped.

### Step 5, discovery on the desktop (2026-11-25)

Decision: **JmDNS 3.6.4** (`org.jmdns:jmdns`, Apache License 2.0), not the system's command-line tools.

- The system tools are not there to call. On the development machine (Ubuntu) the Avahi daemon runs, but `avahi-browse` and `avahi-publish` are not installed: they come in a separate package. macOS has no Avahi; it has `dns-sd`, whose output is a different text format. Two parsers for two text formats would break silently with a tool update.
- An announcement must live as long as the application announces. With the tools that is a child process per announcement; Avahi's D-Bus interface keeps a published entry only while the publishing connection stays open, which the command-line D-Bus tools do not do.
- JmDNS is plain Java, works the same on Linux and macOS, needs no native code and brings only `slf4j-api`, which the application already ships (the resolved version stays 2.0.19). It runs next to the Avahi daemon on the same port.
- Version 3.6.4 (October 2026) rather than 3.6.5: 3.6.5 was published four weeks ago; 3.6.4 has been out longer. The jar was checked against the SHA-1 Maven Central publishes; it has no NOTICE file, so `THIRD-PARTY-NOTICES.txt` lists it with the Apache 2.0 text already shipped.
- No other library in the project does DNS-SD.

What is implemented:

- `:shared:domain`, `ServerDiscovery.kt`: the port `ServerDiscovery` (`announce` until cancelled, `browse` for a time) and `ServerAnnouncement`, the shared format: type `_ultima._tcp.local.`, instance `Ultima`, TXT `v=1` and `url=<server address>`. `ServerAnnouncement.accept` is the check every announced address passes: `https://` with a port and no path, on an IPv4 address in 10/8, 172.16/12, 192.168/16 or 169.254/16, or an IPv6 unique local address (fc00::/7); at most 64 characters; returned in one normal form. Host names are refused: whether they stay on the local network cannot be checked.
- `:platform:desktop`, `LanServerDiscovery`: one JmDNS responder per private IPv4 address of interfaces that are up (not loopback, not VPN point-to-point), opened only while announcing or browsing. Announcing follows address changes (checked every 30 seconds) and withdraws the announcement when it ends. Browsing collects from all addresses in parallel, drops announcements of another format version and returns the distinct accepted addresses.
- `SqlServerSync.announce(discovery)`: announces while the workspace is connected and unlocked, only an address a new device would accept and only with a pinned certificate, which the approving side needs (step 3). A network failure is retried after a minute and never ends the workspace session. `DesktopSession` runs it next to the other workers.

Deviations from this plan, each with its reason:

- **Only IP addresses are announced.** A workspace connected through a host name (for example `https://server.local:8443`) is not announced; joining from a new device then needs the connection link. The plan asked to accept only private or link-local ranges, which a host name cannot show without resolving it.
- **IPv6 link-local addresses (fe80::/10) are refused:** they need the name of the local interface, which differs between the two computers.
- **Browsing is not wired into a screen yet.** The new device's search comes with the screens of step 6, on top of `ServerDiscovery.browse` and `AccountJoining.startJoin`.

Tests: `ServerAnnouncementTest` (accepted private addresses and their normal form; refused: HTTP, missing port, path, query, user, public, loopback and out-of-range addresses, leading zeros, ports 0 and 65536, host names, global, link-local and malformed IPv6, overlong text). `LanServerDiscoveryTest` (on this computer's network through real multicast: an announced server is found once, and forged announcements with a public address, a host name or another format version are dropped; an address a new device would refuse is never announced; skipped on a machine without a private IPv4 address). `./release-checks.sh clients` passes, with the discovery test run, not skipped; `python3 backend/scripts/test-postgres.py --clients`: 52 server and 76 client storage tests, none skipped.

Not verified: discovery between two computers, through a router with client isolation and on macOS (step 8).


### Step 6, screens (2026-11-26)

Built in the existing style of the Server & devices screen, without the prototype update the plan asked for first (the user chose to go ahead without it).

- **Account ID on a connected device.** The server already returned the number with the identity answer (step 2); `SqlServerSync` now keeps it in memory from that answer and `ServerStatus.accountNumber` carries it while connected. The Connection status section shows it grouped in threes with Copy. The UUID shown on a locked workspace for `recover-pairing` is now labelled **Account UUID**, so the two are not confused.
- **New device, `AccountJoinCard`.** On an unlinked, offline workspace **Join my account** comes first and the link form follows as **Or connect with a link**. The card looks for the server by itself (three seconds of `ServerDiscovery.browse`), then asks for the account ID, the device name and the same consents as pairing; linking local records must be ticked. One server found is shown; several are offered to choose from; none opens a field for the address. Then it waits, shows the check code, and ends joined, declined, expired or failed with its reason.
- **Connected device, `JoinApprovalDialog`.** Shown over every screen of an unlocked workspace while a request is open. Allow needs the code this device computed and a ticked "<device> shows the same code"; Decline is always possible; clicking outside does nothing. A request answered by another device of the account says so and offers only Decline.
- **`ServerPresenter`** takes `AccountJoining` and `ServerDiscovery` (optional; without them only links are offered). The new device checks its request every two seconds while waiting or comparing; a SyncFailure ends the attempt with its message, a network failure keeps waiting until thirty seconds after expiry. The connected device lists join requests every five seconds while connected, every two while one is open. Browsing does not hold the presenter's lock.

Deviations from the plan:

- **Several servers: the user chooses** instead of the account ID being tried against each. An unknown ID is answered like a known one, so trying all of them would leave a waiting request on every other server.
- **No system notification** for a join request yet; the dialog appears when the application window is open.
- **Joining is offered only on an unlinked workspace.** A locked workspace re-pairs with a link as before.

Tests: `ServerPresenterTest` (found server, mistyped ID never sent, waiting, code, allowed, declined, failed, nothing found, cancel; connected side lists only open requests and allows or declines them), `ServerUiTest` (join form with the found server and the required consent, the code on the new device, Allow disabled until the code is shown and compared, Account ID with Copy), `AccountJoinFlowTest` now also asserts the account number on both devices against the real server. `./release-checks.sh clients` passes; `python3 backend/scripts/test-postgres.py --clients`: 52 server and 76 client storage tests, none skipped.

Not verified: the flow between this PC and the Mac in the running application (step 8).

### Owner report (2026-11-30)

The owner reported that this works between the PC and the Mac. The points of the acceptance list were not recorded one by one; see [M6D-B4.md](M6D-B4.md).
