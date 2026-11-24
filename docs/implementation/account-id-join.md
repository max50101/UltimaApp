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

2026-11-24: step 1 (domain) is implemented. Steps 2 to 8 are not started.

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
