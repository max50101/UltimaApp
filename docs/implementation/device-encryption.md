# Encryption between the devices of an account (ADR-042)

## Implementation update · 2026-12-14

Steps 1–5 of the live-stream plan are implemented locally. The earlier notes below record development history. Deployment, real-device acceptance and independent cryptographic review are outstanding. Do not rely on this build for public hosting yet.

- The desktop and WebSocket endpoint require protocol 4. Coordinate server and desktop upgrades. Existing devices compare a number in Devices before sharing. No fallback to protocols 1–3. Existing local terminals still work without the relay.
- The viewer initiates [Noise NN](https://noiseprotocol.org/noise.html) with X25519, ChaChaPoly and SHA-256. Ultima adds Ed25519 signatures in the handshake payloads. The prologue binds account, ordered device identities and public keys, stream type and ID. An encrypted ready message proves possession before any stream key is sent. This custom authentication layer needs review.
- A fresh 32-byte group key encrypts one copy of each output or video frame. It travels separately to each viewer under its pairwise wrapping key. Membership and control changes rotate the group key. Input keys derive from the directional pairwise secret and group key. Input counters must be contiguous. Broadcast counters may skip dropped frames but cannot go backwards. Video authenticates the sequence and key-frame flag. Video overhead is 24 bytes per frame.
- The relay still sees publication metadata, including user labels, screen titles, device names, routing, dimensions and traffic patterns. A shell-generated title is never published. A confirmed viewer knows the group key. The design trusts those viewers and does not provide non-repudiation between them. Stored data remains outside this scope.
- Migration V17 stores signed removals with revocation in one transaction. Clients check the signer against their accepted keys and retire invalidated streams. A server may suppress a removal entirely. Old clients, self-revocation and devices without a locally accepted signing key use ordinary revocation. No key counter was introduced.
- Local JDK 21 microbenchmark, 100 warmup and 400 measured iterations per size, one ChaCha20-Poly1305 seal plus open averaged 0.29 ms for 64 KiB and 1.60 ms for 400 KiB. This excludes capture, serialization, delivery, rendering and competing viewers.

Local checks passed on 2026-12-14 with `bash release-checks.sh clients` and `python3 backend/scripts/test-postgres.py --clients`. The server suite was repeated after bounding removal storage to one statement per signer and subject. Review fixes cover duplicate reconnect handshakes, permission changes during queued input, and substituted directory keys at removal.

Before deployment, test Linux keyring and Mac Keychain persistence, re-pairing, loss of a device, live control changes and concurrent emulator viewers on two physical computers. Arrange an outside review of key confirmation, signed removals, signed NN payloads, group rekeying and downgrade behavior. To roll back, stop remote sharing and restore matching builds together. Keep additive migrations in place.

## Original plan and review history

## Why

The owner intends to move the server to a hosted machine so that the devices work from anywhere (ADR-031), and is worried about that machine being broken into. Today whoever controls the server can read what a shared terminal shows, read what is typed, type into a terminal that allows typing, and watch and control a shared emulator. ADR-033 and ADR-039 accepted this only because the server is a container on the owner's own PC.

## Aim

Whoever controls the server can do none of that. The server still passes the stream on and still decides which devices belong to one account, but what it passes is unreadable to it, and a device acts only on what another device of the account provably sent.

## What is protected, in two stages

1. **The live stream** (this plan): terminal output, typing, emulator video and input, and any request that makes a computer do something (ADR-041). This is where a broken server could take over a computer, so it comes first.
2. **Stored and synchronized content** (later, own decision): tasks, messages, files, reminders. A broken server can read these today and still could after stage 1. It cannot use them to run anything on a computer.

## Design of stage 1

### Keys

- Every device makes a signing key pair and an agreement key pair when it joins. The private halves live where the device credential lives now: the Linux keyring, the Mac Keychain (ADR-036), the system stores on iOS and Android.
- The server stores and hands out the public halves, as a directory. It is **not trusted** for them: a device uses another device's key only when that key is confirmed by one of the ways below.

### How a key is confirmed without trusting the server

- **Joining by a pasted link (ADR-030).** The link gains a part the server never sees. The new device uses it to prove its key to the device that made the link, and to check that device's key. The device that made the link then signs the new device's key.
- **Joining by account ID (ADR-032, ADR-031).** The device that approves shows a short number, the new device shows one too; the user sees that they match before approving. The approving device then signs the new key.
- **A signed key is accepted by the other devices** when the signature comes from a device they already accept. The first device of an account is its own root.
- **Joining again (ADR-034)** replaces the key and needs the same confirmation again; until then the device gets no stream.
- **Devices paired before this exists** are confirmed once, by the matching number, from Settings.

### The stream

- Two devices that exchange anything first agree on a session key, from fresh keys signed with their device keys. A recorded stream cannot be read later even if a device key leaks.
- Every frame's content is encrypted and authenticated with that key and numbered, so the server cannot read, change, repeat or reorder it.
- What stays readable to the server: which device talks to which, which session or screen a frame belongs to, its size, and for video whether it is a key frame (the relay needs that to drop frames for a slow viewer).
- A screen or terminal watched by several devices is encrypted once with a key of its own, which the source gives to each viewer under their pairwise key and changes when a viewer leaves.

### What the server loses

It can no longer check the content of input (today it normalizes emulator input and checks typing). The source already checks everything again and stays the only judge. The server keeps the limits it can still count: sizes, rates, viewers per screen, account membership.

### Building blocks

X25519, Ed25519, HKDF over HMAC-SHA-256 and ChaCha20-Poly1305 are in the JDK the desktop application runs on, and in the system libraries of iOS and Android. No new dependency is expected; to be confirmed in step 1. The handshake follows a published pattern (Noise) instead of an invention of ours, and gets an outside review before a public server depends on it.

## Steps

1. Keys on the device, the directory on the server (a server migration), the cryptographic code with test vectors.
2. Confirmation: the link's hidden part, the matching number, signing, the one-time confirmation of existing devices.
3. Protocol 4: session agreement and encrypted frames for terminals and typing. A device of protocol 4 refuses to type into, or accept typing from, an unconfirmed device.
4. The emulator: video and input, the per-screen key.
5. Switching the old protocols off for anything that controls a computer, once all the owner's devices are updated.

## Risks and limits

- **A stolen or infected device of the account** is a full member. Encryption does nothing against it; revoking the device does, and a password for starting a terminal (ADR-041) adds a barrier.
- **The server can still refuse service**, delay, or drop the stream, and sees who talks to whom and how much.
- **A user who approves a number without looking** confirms a key the server swapped. The texts must make the comparison hard to skip.
- **Losing every device** means the keys are gone; for stage 1 that costs nothing, because nothing is stored encrypted.
- **Cost:** encrypting video per frame; measured in step 4.
- **Review:** self-made use of cryptography is the usual place for mistakes; the outside review is part of the plan, not optional.

## Done: step 1 (2026-12-07)

Branch `feature/device-encryption`, commits `9783968`, `7485acc`, `cac6cd3`, from `c62ec66`. Not merged, not pushed.

- **Primitives.** `DeviceCrypto` (domain) and `JdkDeviceCrypto` (JVM): X25519, Ed25519, ChaCha20-Poly1305 from JDK 21; HKDF is written over the JDK's HMAC-SHA-256, because the JDK has HKDF only from version 24. No dependency was added. Sealing takes an explicit counter; the nonce is four zero bytes and the counter as eight bytes, lowest first. Who counts is decided in step 3.
- **The device's keys.** `DeviceKeys`: two private keys as two more entries of the system key store, beside the credential. When the store refuses, they last until the application closes; nothing is written to a file or the local database. Made at the next connection of a device paired earlier, and made anew whenever the server admits the device (pairing, joining, joining again).
- **The directory.** Server migration V14, table `device_key`; `POST /v1/devices/{id}/keys` for a device's own keys and `GET /v1/devices/keys` for the keys of its account. A revoked device's keys are not served; admitting a device again clears its entry. Nothing on a client reads the directory yet.
- **Tests.** Published vectors (RFC 7748, 8032, 5869, 8439) and the negatives; server tests for account isolation, another device's upload, malformed keys, revocation and the migration. `./release-checks.sh clients` and `python3 backend/scripts/test-postgres.py --clients` pass on the branch.

What the application does differently after step 1: at connecting it makes its keys, writes two entries to the key store and sends one more request. A failure there never ends the connection.

Not verified: the Mac Keychain with two more entries (whether macOS asks for them); the real Linux keyring (the tests use a stand-in).

Open, with the working answer used for step 2:

1. **Android.** The project's lowest Android version (26) has no X25519 or Ed25519 of its own; that client will probably need a library, against "no new dependency". Not decided.
2. **A device without a lasting key store** gets new keys at every start, so it is unconfirmed again each time. Working answer: accept that and say so in the text.
3. **A device may replace its own keys on the server at any time.** Working answer: leave it; a changed key makes the device unconfirmed on every other device.
4. The server has to be updated before the clients for the directory to fill; an older server is tolerated.

## Done: step 2 (2026-12-08), under independent review

Same branch, commits `1d5adf3`, `a52ceea`, `25d6d36`, `813c9cb`. Not merged, not pushed. The application was not run; the texts were seen only through tests.

- **By link.** A link of version 2 carries a secret of 32 bytes that is never sent to the server (a test records every request through a proxy). The new device proves its keys with it, the device that made the link proves its own back; each then signs the other. The secret is kept in memory for 15 minutes and used once. A link of version 1 still pairs and leaves the device unconfirmed; an older application cannot read a version 2 link.
- **By number.** The six digits of ADR-032 now stand for the two devices' keys: each side's value in the exchange is a commitment to its keys. The user allows on the approving device; the joining device asks its own user whether the other device showed the same number, and trusts nothing before the answer is yes. The same comparison can be started from the device list between two devices that are already connected; it issues no credential.
- **Signatures.** A device signs the keys it confirmed itself. A key is accepted when it is this device's own, was confirmed here, or is signed by an accepted device. A device whose keys changed is shown as changed. Local table `device_trust` (local migration 22), never synchronized; server migration V15 for signatures and proofs.
- **In the device list:** confirmed, confirmed by another of your devices, not confirmed, changed.
- **A weakness of ADR-032 found and closed on the way:** the approving device compared against whatever commitment the server showed at that moment instead of the one it had answered, so the server could fit a value to the number afterwards. The approver now keeps to the commitment it answered.
- **Tests.** `python3 backend/scripts/test-postgres.py --clients` (server 83, data 125) and `./release-checks.sh clients` pass on the branch, with the negatives: a swapped key, an old signature beside new keys, a signature for another account or device, a link without or with a wrong, expired or reused secret, a number answered "no" or too late.

Limits known before the review:

- The server can serve a device's old keys with their old signatures; a device that had recorded those keys still shows them as confirmed. Without the old private key that only breaks the connection, and nothing detects it.
- A revocation is the server's word; one it hides keeps that device's keys and signatures in circulation.
- The number needs the server's pinned certificate. With a publicly trusted certificate (ADR-031) only the link confirms, until decided otherwise.
- The secrets of an exchange live in memory; a restart within the 15 minutes means doing it again.
- A user who allows or answers "yes" without comparing confirms whatever the server arranged.

For the owner, before step 3:

1. Is the second question on the joining device acceptable? Without it that device could trust others only by link.
2. Should the number work on a server with a publicly trusted certificate?
3. Should a device also sign devices it accepts only through others, so that removing the device in the middle does not undo them?
4. Should revocations be signed, and keys carry a counter against old keys being served again?

## Owner's answers, 2026-12-08

1. **The second question on the joining device stays.** That device trusts the others only after its own user said the number was the same.
2. **The number must also work on a server with a publicly trusted certificate.** Not built yet: today the number includes the pinned certificate's fingerprint, and without a pin only the link confirms. To do before the server moves: leave the fingerprint out on both sides when there is no pin, and check that nothing else in the exchange relied on it.
3. **A device also signs the devices it accepts through others,** so that removing the device in the middle does not undo them. Not built yet: today a device signs only what it confirmed itself.
4. **No signed revocations and no counter on keys** before step 3. The two limits stay as written above: old keys served again are not detected, and a revocation is the server's word.

Points 2 and 3 are changes to step 2 and are made on the branch together with whatever the independent review finds.

## Two independent reviews of step 2 and what changed (2026-12-08 and 2026-12-09)

Commits `691aea6`, `afd1ad1`, `bb4a9fe` on the branch. Not merged. The last round has not been reviewed again.

**First review, critical, fixed.** The approving device answered every request the server listed, unasked and without limit. A server could collect tens of thousands of numbers from invented requests and bring forward the one that matched when the user really compared: a chance of one to ten in a hundred instead of one in a million. Now the device answers only when the user presses "Show the number" for the request on screen, one at a time.

**Second review, no critical finding; fixed:**

- **A removed device went on vouching** (high). A device removed here, or reported removed by the server, is denied for good on this device, with every signing key known for it; what rested on its word alone is no longer accepted. Local table `device_denied`.
- **Every attempt of the joining device was a draw too.** Attempts are limited like answers.
- **The number stayed on screen** when the server stopped answering. It is taken off after 3 minutes by the device's own timer.
- **The limits were lost at a restart.** They are kept in the local database. Two exchanges that end in a way the user did not cause lock number comparison on the device for the rest of the hour, with the reason shown.
- **A device with a pinned certificate and one without** always showed different numbers on an honest server. The request now says which form it uses, and a device that would use the other refuses with a clear text.
- **Old keys with old signatures were accepted again** on devices that had not confirmed them themselves. A device remembers the keys it accepted on others' word; other keys mean "changed" until it confirms that device itself.

**The bound now:** at most 6 answers and 6 attempts an hour per device, so at most 11 chances of one in a million per hour and pair of devices; discarding a miss unseen is limited to about 5 an hour by the lock.

**What these fixes cost, to be known:**

- After a device signs in again, every device that had accepted it has to compare with it again; signatures carry no order, and the owner declined a counter.
- Removing a device un-confirms the devices that only it had confirmed. This narrows the owner's answer 3.
- An approver without a pinned certificate no longer shows requests to join by account ID. If no connected device has a pin, a new device joins by link only.
- Local migration 23 (three tables), server migration V16 (one column).

**Open: a signed removal.** A device that did not do the removal itself learns of it from the server only. A server that hides it keeps the removed device's key and signatures accepted there. Closing it needs a statement of removal signed by the removing device (103 bytes: label, account, removed device, its signing key, signer), a server table and route, and the client honouring it where it honours the server's word today. The owner said no to signed revocations on 2026-12-08, before this was shown as an attack; asked again.

Still weak: a stolen device that is not removed yet is a full member; a user who allows or says "yes" without comparing; the keys this device confirmed directly can be served again after that device got new ones.

## Files added to the main workspace

Includes the earlier device-encryption branch and the live-stream work. Sizes are in bytes.

| File | Bytes | Responsibility |
|---|---:|---|
| [V14__device_keys.sql](../../backend/src/main/resources/db/migration/V14__device_keys.sql) | 819 | Store each device’s public signing and agreement keys |
| [V15__device_key_signatures.sql](../../backend/src/main/resources/db/migration/V15__device_key_signatures.sql) | 1433 | Store signatures and key confirmation exchanges |
| [V16__account_join_form.sql](../../backend/src/main/resources/db/migration/V16__account_join_form.sql) | 428 | Record which certificate form a joining client compares |
| [V17__device_removal.sql](../../backend/src/main/resources/db/migration/V17__device_removal.sql) | 435 | Persist signed device removal statements |
| [DeviceKeyDirectoryTest.kt](../../backend/src/test/kotlin/app/ultima/server/DeviceKeyDirectoryTest.kt) | 26660 | Exercise directory access, verification records, and revocation |
| [DeviceKeys.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/DeviceKeys.kt) | 8390 | Manage private keys through the platform credential store |
| [DeviceTrust.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/DeviceTrust.kt) | 27402 | Resolve trusted keys and invalidate retired stream identities |
| [NumberExchangeLog.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/NumberExchangeLog.kt) | 2587 | Persist comparison attempts and lockouts |
| [22.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/22.sqm) | 675 | Migrate existing SQLite workspaces to device trust storage |
| [23.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/23.sqm) | 2048 | Add denial, comparison and trust history to SQLite |
| [DeviceTrust.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/DeviceTrust.sq) | 1179 | Define SQLDelight queries for device trust |
| [JdkDeviceCrypto.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/JdkDeviceCrypto.kt) | 9659 | Implement signing, agreement, key derivation and authenticated encryption on JDK 21 |
| [SecureHandshake.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/SecureHandshake.kt) | 4454 | Authenticate ephemeral session keys with signed Noise NN payloads |
| [SecureRelay.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/SecureRelay.kt) | 16721 | Protect live frames, manage viewer keys and reject replays |
| [AccountJoinExchangeTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/AccountJoinExchangeTest.kt) | 36628 | Test account ID joins and malicious exchanges |
| [DeviceKeysTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DeviceKeysTest.kt) | 18499 | Verify key persistence, loss and replacement |
| [DeviceTrustTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DeviceTrustTest.kt) | 38728 | Exercise trust propagation, changes and signed removals |
| [JdkDeviceCryptoTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/JdkDeviceCryptoTest.kt) | 15057 | Check cryptographic primitives against published vectors |
| [KeyConfirmationFlowTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/KeyConfirmationFlowTest.kt) | 20744 | Test link and number confirmation across devices |
| [KeyConfirmationTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/KeyConfirmationTest.kt) | 6967 | Check confirmation messages, signatures and number comparisons |
| [SecureHandshakeTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/SecureHandshakeTest.kt) | 3600 | Verify handshake vectors, transcript tampering and replay rejection |
| [SecureRelayTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/SecureRelayTest.kt) | 7580 | Check key rotation, input ordering, revocation and video integrity |
| [DeviceCrypto.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/DeviceCrypto.kt) | 2759 | Define the cross-platform cryptographic interface |
| [KeyConfirmation.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/KeyConfirmation.kt) | 8961 | Encode signed statements and derive confirmation values |
| [KeyConfirmationCards.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/KeyConfirmationCards.kt) | 9107 | Present key status and number comparison controls |
| [KeyConfirmationUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/KeyConfirmationUiTest.kt) | 11517 | Verify confirmation prompts and key status displays |
