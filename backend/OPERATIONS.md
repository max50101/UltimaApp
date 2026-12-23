# Server operator guide

How to run the Ultima server for your own devices on a home or office network, pair devices, upgrade, and back up and restore. Everything here uses Docker Compose from the repository root. Commands were rehearsed end to end on 2026-11-21 in a disposable Compose project; see [M6D-B2.md](../docs/implementation/M6D-B2.md).

Two Compose files exist:

- `backend/compose.yaml` alone is for development: plain HTTP on `127.0.0.1:8080`, reachable only from the same machine.
- `backend/compose.yaml` plus `backend/compose.lan.yaml` is the LAN profile: HTTPS on one LAN address with a self-signed certificate that each device pins by fingerprint. Plain HTTP is not published.

To keep commands short, define once per shell:

```sh
alias ultima='docker compose -f backend/compose.yaml -f backend/compose.lan.yaml'
```

## 1. First setup

Put the settings in `backend/.env` (Compose reads it from the directory of the first Compose file, not from the repository root; it is ignored by Git) or export them in the shell. Choose two long random passwords and keep them in a password manager; the TLS password is needed for every start and for restore.

| Setting | Meaning | Example |
| --- | --- | --- |
| `ULTIMA_DATABASE_PASSWORD` | PostgreSQL password | long random string |
| `ULTIMA_TLS_PASSWORD` | Password of the certificate key store, at least 6 characters | long random string |
| `ULTIMA_LAN_ADDRESS` | LAN IP of this host that devices connect to | `192.168.0.100` |
| `ULTIMA_HTTPS_PORT` | Published port, default `8443` | `8443` |
| `ULTIMA_TLS_NAMES` | Names in the certificate; only needed when creating it | `ip:192.168.0.100,dns:ultima.lan` |
| `ULTIMA_PUBLIC_URL` | Address written into connection links (section 3). Default: `https://` plus `ULTIMA_LAN_ADDRESS` and the port. Set it only when devices use a name | `https://ultima.lan:8443` |

Devices check that the address they connect to is one of `ULTIMA_TLS_NAMES`. List every IP address or name a device will type. Give the host a fixed address in your router, because a changed address means a new certificate (section 6).

```sh
ultima build
ultima --profile setup run --rm tls create
ultima up -d
```

`tls create` prints the certificate validity, its names and a line starting with `SHA256:`. That value is the fingerprint devices pin. It refuses to run when a certificate already exists.

Check from the server host:

```sh
ultima ps
ultima logs --tail 20 backend
```

## 2. The fingerprint

Print it again at any time on the server host:

```sh
ultima --profile setup run --rm tls fingerprint
```

Carry it to each device over a channel you trust: read it from the server's own screen, or copy it through your password manager. Do not take it from a network connection to the server, because the fingerprint is what proves the connection is genuine. On another machine you can compare, never obtain, with:

```sh
echo | openssl s_client -connect 192.168.0.100:8443 2>/dev/null | openssl x509 -noout -fingerprint -sha256
```

## 3. Create the account and pair devices

Create the first account once:

```sh
ultima exec backend bin/server bootstrap "Personal"
```

It prints a one-use pairing code and, on a second line, a **connection link**. Both expire in five minutes. The link holds the server address (`ULTIMA_PUBLIC_URL`), the certificate fingerprint read from the server's own key store, and the same code. On the first desktop open **Devices**, paste the link into **Connection link** and press **Connect**. Nothing else is typed, and the fingerprint command of section 2 is not needed.

Copy the link from the server's own terminal, or carry it through your password manager. Because it comes from the server host itself, it is the trusted channel for the fingerprint.

If no link is printed, the server does not know its address or serves no certificate of its own (the development profile). Then use **Advanced: enter details manually** on the desktop: enter `https://192.168.0.100:8443`, the fingerprint and the code. Colons in the fingerprint are accepted.

For every further device, choose **Add a device** on an already paired device, copy the link, paste it on the new device, and press **Allow** on the first device when it asks.

Treat pairing codes and connection links as secrets and do not paste them into logs or tickets.

## 4. Recovery pairing

If no paired device is left, read the account UUID from the locked desktop screen and run:

```sh
ultima exec backend bin/server recover-pairing <account-UUID>
```

Use the printed connection link (or the code) to reconnect that workspace to its original account.

## 5. Upgrade

Take a backup first (section 7). Then:

```sh
git pull
ultima build
ultima up -d
ultima logs --tail 30 backend
```

Database migrations run forward automatically at start; the log shows the schema version. Upgrading to schema 11 gives every existing account a nine-digit account number for joining devices (ADR-032); nothing else changes for existing devices. Never remove volumes to upgrade. Update the server before or together with the desktop apps: a newer desktop may send data an older server rejects.

## 6. Replacing the certificate

A new certificate is needed when the server address or name changes, or before the current one expires (ten years after creation; the date is printed with the fingerprint). Devices pin the old fingerprint and cannot change it while paired, so plan this as a re-pairing of every device:

1. Take a backup (section 7).
2. `ultima down`, then remove only the TLS volume: `docker volume rm <project>_tls-data` (`docker volume ls` shows the exact name).
3. Set the new `ULTIMA_TLS_NAMES`, run `ultima --profile setup run --rm tls create`, then `ultima up -d`.
4. On each device log out, then pair again with the new address and fingerprint, using recovery pairing for the first device.

## 7. Backup

A backup is three parts that belong together: the database, the file store, and the certificate key store. A database without its matching files, or the reverse, leaves uploads stranded. Stop the server first so nothing changes between the parts.

```sh
umask 077
mkdir -p backup
ultima stop backend
ultima exec -T database pg_dump -U ultima -Fc ultima > backup/ultima.dump
ultima run --rm --no-deps -T --entrypoint tar backend -C /var/lib/ultima/blobs -cf - . > backup/blobs.tar
ultima --profile setup run --rm -T --entrypoint tar tls -C /run/ultima/tls -cf - . > backup/tls.tar
ultima start backend
```

Check that all three files exist and are not empty, then move the `backup` directory off this machine. It contains everything, including the server's private key; store it as carefully as the passwords. `backup/` is ignored by Git.

## 8. Restore onto a fresh host

You need: this repository at the same or a newer version, the three backup files in `backup/`, and the same `ULTIMA_DATABASE_PASSWORD` and `ULTIMA_TLS_PASSWORD`. If the new host has a different address than the certificate names, restore first and then follow section 6.

Restore into empty volumes only. On a host that already ran Ultima, stop and decide deliberately before removing anything.

```sh
ultima build
ultima up -d --wait database
ultima exec -T database pg_restore -U ultima -d ultima --no-owner --exit-on-error < backup/ultima.dump
ultima run --rm --no-deps -T --entrypoint tar backend -C /var/lib/ultima/blobs -xf - < backup/blobs.tar
ultima --profile setup run --rm -T --entrypoint tar tls -C /run/ultima/tls -xf - < backup/tls.tar
ultima up -d
```

Verify:

```sh
ultima --profile setup run --rm tls fingerprint
ultima logs --tail 30 backend
```

The fingerprint must equal the one your devices pinned, and the log must show the schema as up to date with no error. Paired devices then reconnect without pairing again.

If the restored backup is older than what a desktop last saw, open **Server** on that desktop and choose **Recover server snapshot**. Local drafts, timer evidence and reminder receipts are kept. Never delete a desktop's local database to repair it.

## 9. What this setup does not do

- It is for a trusted local network. Do not forward the port to the internet; that needs a publicly trusted certificate, a reverse proxy and hardening that this profile does not provide.
- There is no automatic backup. Run section 7 on a schedule you choose.
- `/health` reports that the process is up and the protocol version, not database health.
- The containers have no restart policy. After a host reboot run `ultima up -d`.

## Desktop host controls on Linux

The LAN profile sets both services to `unless-stopped`. Enable Docker at boot and keep the configured LAN address available. An explicit stop keeps the server off across reboots. Starting the server again restores automatic restarts. The loopback development profile is unchanged. Updating a restart policy from the app affects the current containers. Recreating them reapplies the LAN profile.

To enable **Settings → General → Manage server and devices** on the operator's PC, register the local deployment in a private file at `~/.config/ultima/lan-host` (mode 0600). Use exactly three lines.

1. The HTTPS origin saved by the paired desktop, including the port.
2. The verified leaf certificate SHA-256 fingerprint, lowercase hexadecimal without separators.
3. The absolute Compose working directory ending in `/backend`.

The app uses the local Docker socket and the default Compose names `backend-backend-1` and `backend-database-1`. It checks the service and working directory before targeting the inspected container IDs. No management API is exposed over the LAN. The operator must already have local Docker access. Recheck the registration after a certificate or address change. Remove the registration to hide controls. The log view only displays timestamps and event categories from recent output.

The backup action stops a running backend, saves the three archives from section 7 under `~/Ultima-backups`, and attempts to restart it even if a copy fails. Incomplete directories start with `.partial-`. Keep the backups private and retain the passwords separately. Follow section 8 for restoration.

Device activity is an estimate based on authenticated requests within 45 seconds. The server keeps a bounded in-memory list and forgets it on restart. The desktop checks the list every 15 seconds while the server screen is open. Activity does not grant remote access or indicate that a specific terminal is shared.

## Optional private VPN access to the Linux LAN host

Use this with a working LAN installation and devices already paired to its pinned HTTPS
IPv4 address. Keep the LAN address, certificate, port and pairing unchanged. Each VPN
device should have its own profile. The VPN must allow traffic between peers.

The bridge accepts HTTP CONNECT only for the local LAN endpoint on the same port.
It forwards encrypted TLS traffic without reading the session. Every reachable peer in
the configured subnet can contact the service. Ultima still checks credentials and
device permissions. Connections through the bridge share a source address in server
logs and IP-based rate limits. Keep the port closed on the public internet.

On the Linux host, use Python 3.11+ and a systemd user session. Create
`~/.config/ultima/vpn-bridge.conf` with the actual interface, assigned private VPN
address, allowed subnet, LAN server address and HTTPS port. Example values follow.

```ini
VPN_INTERFACE=amn0
VPN_IP=10.10.0.2
VPN_SUBNET=10.10.0.0/24
LAN_IP=192.168.1.10
HTTPS_PORT=8443
```

From the repository root, install as the desktop user.

```sh
install -Dm700 backend/scripts/vpn-bridge.py ~/.local/lib/ultima/vpn-bridge.py
install -Dm600 backend/scripts/ultima-vpn.service ~/.config/systemd/user/ultima-vpn.service
systemctl --user daemon-reload
systemctl --user enable --now ultima-vpn.service
systemctl --user status ultima-vpn.service
```

The service starts at user login and retries when the VPN interface is unavailable.
Keep the PC awake, the VPN connected and the LAN backend running. To share terminals,
also keep the host desktop app running. Leave its route set to direct.

On a paired desktop, open **Devices → Connection status → Set up VPN route**.
On iPhone, open **Home → + → VPN route**. Enter the host's VPN IPv4 address
without a port, then choose **Verify and use VPN**. This checks the pinned server's
`/health` before saving the route on that device. Reconnect any existing streams.
Test away from the LAN by opening a shared terminal.

To return to the LAN, select **Use direct connection** on each client, even while
offline. Disable the bridge with `systemctl --user disable --now ultima-vpn.service`.
After changing VPN providers or servers, update any changed values in the config,
run `systemctl --user restart ultima-vpn.service` and verify the new VPN address
on each client. Changing the LAN server address itself may require a new certificate
and pairing as described above.
