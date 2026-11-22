# Connecting a device — one pasted link instead of a form

2026-11-21. Architect plan after the owner reported that connecting a device needs too much typed data. Decision record: ADR-030, accepted by the owner on 2026-11-21 with the approval step kept. Steps 1 to 5 are implemented; the timed two-PC pairing of step 6 is open. See "Implementation status".

## What connecting costs today

To add a second desktop over the LAN the user must:

1. On a paired device: open Server, create a pairing code.
2. On the new device type or paste four things into `ServerPairingForm`:
   - the server URL, for example `https://192.168.0.100:8443`;
   - the pairing code, which is 64 hexadecimal characters (`IdentityService` checks `[0-9a-f]{64}`);
   - the certificate fingerprint, another 64 hexadecimal characters, obtained separately from the server (`tls fingerprint`);
   - a device name.
3. Decide three checkboxes (HTTP on loopback, link local records, session-only credentials).
4. Press **Pair / check approval**.
5. Go back to the first device, refresh, confirm the request.
6. Go back to the new device and press **Pair / check approval** again.

The first device is similar: the code comes from the server command `bootstrap`, the fingerprint from a second command, and the URL from memory.

All of this is needed before a terminal can be shared, which is why the terminal feature feels heavy to set up.

## Design

### One connection link

A paired device already knows everything the new device needs: the server URL and the pinned fingerprint (its stored `ServerConnection`) and the fresh one-use code. It puts them into one text string:

```
ultima-pair:1:<base64url of {"u": url, "f": fingerprint, "c": code}>
```

- **Add a device** on a paired device shows this link with a **Copy** button and the expiry countdown.
- The new device has **one field**: "Paste the connection link". The device name is prefilled with the computer's host name and can be edited.
- The fingerprint travels with the link, so the user never sees or types it. The link is the trusted channel the operator guide asks for, because it is created by a device that already verified the server.
- The existing three checkboxes and the separate URL, code and fingerprint fields move behind **Advanced / enter details manually**, unchanged. Defaults stay as they are today.

No server change is needed for this part. The link is built and parsed on the clients; the server still receives the same pairing request.

### Approval without walking back and forth

The approval by a paired device stays, because a link can leak through a chat or clipboard history and the approval is what stops a stranger who got it. It becomes one click:

- While its link is on screen, the paired device watches for the pairing request (every 2 s, only during the five-minute life of the code) and shows **"Allow <device name> to join?"** with Allow and Decline by itself.
- The new device waits and checks by itself after submitting, showing "Waiting for approval on your other device", until it is approved, declined or the code expires. The second press of **Pair / check approval** disappears.

### First device and recovery

The server commands `bootstrap` and `recover-pairing` print the same kind of link instead of a bare code. For that the server must know two things it does not know today:

- its address as devices reach it: a new setting, proposed `ULTIMA_PUBLIC_URL`, set in the LAN profile next to the existing TLS settings;
- its certificate fingerprint: read from the certificate the LAN profile serves. The implementer must first confirm where TLS ends in the LAN profile and that the server process can read that certificate.

When either is missing, the commands print the bare code as today and the manual fields are used. The first device has no approval step, as today.

### Result

| | Today | Planned |
|---|---|---|
| Values typed or pasted on the new device | 4 | 1 |
| Clicks on the paired device | create, refresh, confirm | Add a device, Copy, Allow |
| Second press on the new device | yes | no |
| Separate fingerprint command on the server | yes | no |

## Not chosen

- **Finding the server automatically on the network.** It needs a new dependency and still cannot deliver the fingerprint safely, so the user would type it anyway. Presence on the LAN must never count as authorization (PROJECT.md).
- **Short codes of 6 to 8 characters.** Safe only with a different cryptographic exchange than the project has; a larger change than this problem justifies.
- **QR code.** Useful only when the new device has a camera. It belongs to the iOS and Android clients and carries the same link, so nothing here blocks it.
- **Dropping the approval.** Fewer clicks, but a leaked link would then be enough to join the account. The owner decided to keep the approval.

## Steps for the implementer

1. `:shared:domain`: link format, encode and parse with strict validation (scheme, version, URL form, both values exactly 64 hexadecimal characters, length limit). Unit tests including malformed and oversized input.
2. `:shared:presentation` and `:shared:data`: `CreateCode` returns the link; pairing accepts a link; waiting state with automatic checks on the new device; request watching on the paired device while a link is shown. Flows, not callbacks.
3. `:shared:ui`: one-field form with Advanced section; Add-a-device card with Copy, countdown and the Allow prompt. Design it in `docs/design/prototype.html` first, in the existing style.
4. `:apps:desktop`: host name as the default device name.
5. `:server`: `ULTIMA_PUBLIC_URL`, fingerprint reading, link output in both commands; `backend/OPERATIONS.md` and `README.md` updated.
6. Checks: existing pairing tests still pass through the manual path; new tests for the link path, expiry, decline, a tampered link and a link for another server. Then the two-PC pairing that M6D-B2 left open, timed from "Add a device" to "connected".

## Implementation status

2026-11-21: steps 1 to 4 (the client side). 2026-11-22: step 5 (server commands print the link). The timed two-PC pairing of step 6 is not done.

Done:

- `PairingLink` in `:shared:domain`: format, encoding and strict parsing.
- `ServerPresenter`: **Add a device** produces the link with a five-minute countdown; while it is shown the presenter looks for the request every 2 s and the prompt appears by itself; the joining device keeps checking every 2 s after submitting until it is approved, the link stops working, or the user cancels. Built on state flows.
- `ServerPairingForm`: one **Connection link** field plus the device name; URL, code, fingerprint and the HTTP checkbox are behind **Advanced: enter details manually**. `ServerScreen`: **Add a device** card with **Copy link**, countdown, and **Allow / Decline**.
- Device name is prefilled with the computer's host name.
- A wrong, used or expired code now says so instead of "Server unavailable or request rejected".

Server (step 5):

- TLS ends in the server process itself: `Main.kt` loads the PKCS12 key store named by `ULTIMA_TLS_KEYSTORE`, so the process that runs `bootstrap` and `recover-pairing` can read the certificate. The fingerprint is the SHA-256 of that certificate, the same value the desktop compares.
- New setting `ULTIMA_PUBLIC_URL`. The LAN profile fills it from `ULTIMA_LAN_ADDRESS` and `ULTIMA_HTTPS_PORT`, so an existing `backend/.env` needs no change; set it only when devices use a name.
- Both commands still print the bare code line, then the link. Without the setting or without a key store only the code is printed. An address that is not a plain `https://host:port` gives a notice on standard error and no link.
- No endpoint, table or protocol change.

Deviations from this plan, each with its reason:

- **The fingerprint may be empty in a link.** The plan asked for exactly 64 hexadecimal characters, but a server with a publicly trusted certificate and loopback HTTP development have no fingerprint, and the plan itself keeps loopback HTTP valid. A non-empty fingerprint must still be exactly 64 hexadecimal characters.
- **The two "Local data & credentials" checkboxes stay visible**, not behind Advanced. Pairing an unlinked workspace is refused unless "Link this workspace…" is ticked, and its default is off; hidden, every link pairing would fail until the user found it.
- **Decline is local.** There is no decline endpoint and ADR-030 keeps the endpoints unchanged, so Decline hides the request on this device; the other device keeps waiting until its link expires.
- **The link is not drawn on screen**, only copied. It contains the one-use code, and a 150-character string cannot be typed anyway.
- **Not designed in `docs/design/prototype.html` first.** The form and card were built directly in the application's current style. The prototype still shows the old pairing.

Tests: `PairingLinkTest` (round trip, malformed, oversized, wrong scheme, tampered), `ServerPresenterTest` (waiting, expiry, cancel, request watching, decline, allow, countdown), `ServerUiTest` (one-field form, masked link, waiting state, Add a device card), `PairingLinkFlowTest` (two clients against the real server: join after approval, reused link, unknown code, link for another server). The manual path is still covered by the existing pairing tests. Server: `ConnectionLinkTest` (link carries address, served fingerprint and code; no link without address or certificate; unusable address refused).

Not verified: the two commands in a running LAN deployment (the image must be rebuilt first), the flow in two running applications, the clipboard copy on a real desktop, and the host name default on macOS.

## Risks

- The link contains the one-use code. It must be treated like the code is today: never logged, hidden after use or expiry, not stored.
- A pasted link decides which server the device trusts. Validation must reject anything that is not HTTPS, except loopback HTTP behind the existing explicit checkbox.
- The server-side part depends on where TLS ends in the LAN profile, which was not checked for this plan.
