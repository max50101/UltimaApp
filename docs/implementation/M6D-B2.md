# M6D step B2 — server deployment, backup and restore

2026-11-21. Implements B2 of [remaining-plan.md](remaining-plan.md), plus the ignore-file part of B0. **The B2 exit is only partly met: pairing from a second physical machine was not done.**

## What was added

- **LAN profile** `backend/compose.lan.yaml`, used together with `compose.yaml`. It turns on the server's existing TLS mode, mounts the key store read-only, and replaces the loopback HTTP port with one HTTPS port on a chosen LAN address.
- **Certificate helper** `backend/scripts/lan-certificate.sh`, shipped in the image as `bin/lan-certificate` and run through the `tls` setup service. `create` makes a self-signed EC certificate with the names given in `ULTIMA_TLS_NAMES` and refuses to overwrite one; `fingerprint` prints the SHA-256 fingerprint, names and validity. The key is created inside a Docker volume and never written to the host.
- **Operator guide** `backend/OPERATIONS.md`: first setup, fingerprint handling, bootstrap and pairing, recovery pairing, upgrade, certificate replacement, backup, restore, and limits.
- **Image:** the Dockerfile creates `/run/ultima/tls` for the server user, copies the helper and exposes 8443. No server code changed.
- **Ignore rules (B0 prep):** `.gitignore` and `.dockerignore` now exclude `backup/`, dumps and key-store files. A scan of the tree found no key store, dump, `.env` or database file; `local.properties`, build output and blob directories were already ignored.

## Decisions taken at implementation

- **Key store in a named volume, not a host file.** The server runs as an unprivileged user inside the container; a host file would need to be world-readable or owned by a matching numeric user. Creating it in a volume with the image's own `keytool` gives correct ownership with no host steps and keeps the private key off the host file system. It is still mounted read-only into the server, as the plan requires.
- **Ten-year validity.** Devices pin the certificate itself and cannot change the pin while paired, so every replacement means re-pairing all devices. The guide documents that procedure.
- **No new dependency or service.** `keytool` comes with the Java runtime already in the image.

## Rehearsal

Run in a disposable Compose project on loopback with generated passwords; the project, its volumes and the backup files were removed afterwards. No application data or existing container was touched. The local image tag `ultima-backend:m1` was rebuilt.

| Check | Result |
| --- | --- |
| Merged Compose config | Only the HTTPS port is published; the loopback HTTP mapping is gone. |
| `tls create`, second `tls create` | Certificate created; second run refused without change. |
| Fingerprint from the helper vs. from the wire (`openssl s_client`) | Identical. |
| `GET /health` over HTTPS with name verification | `{"status":"ok","protocolVersion":1}` |
| Plain HTTP to the HTTPS port, and port 8080 | No response; not published. |
| Key store permissions | `0600`, owned by the server user, volume read-only in the server. |
| `bootstrap` | Pairing code issued. |
| Backup exactly as in guide section 7 | Database dump, file-store archive with a marker file, key-store archive. |
| Wipe of all project volumes, then restore exactly as in section 8 | Same fingerprint, same account id, marker file present, schema reported up to date, `recover-pairing` for the restored account worked. |

One correction came out of the rehearsal: Compose reads `.env` from `backend/`, not from the repository root; the guide says so.

## Not verified

- **A second machine pairing over the LAN with the pinned certificate.** Needs a second physical PC; it belongs with B4. The client's pin check (leaf SHA-256, name and validity) was not exercised against this server in this step.
- **Restore on a genuinely different host.** The rehearsal emptied every volume on the same machine.
- The existing `backend/scripts/test-restore.py` rehearsal (data-level consistency of files, receipts and retries) was not rerun; it does not use Compose and is unaffected.

## New files

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| `backend/compose.lan.yaml` | 1201 | LAN profile overlay: TLS settings, read-only key-store volume, single HTTPS port, and the one-off `tls` setup service. |
| `backend/scripts/lan-certificate.sh` | 1124 | Creates the self-signed LAN certificate once and prints its fingerprint; runs inside the backend image. |
| `backend/OPERATIONS.md` | 7484 | Operator guide for setup, pairing, upgrade, certificate replacement, backup and restore. |
| `docs/implementation/M6D-B2.md` | — | This report. |
