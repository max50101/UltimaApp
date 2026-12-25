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

The service starts with the user manager and checks the VPN interface every
two seconds. If the interface disappears or its index changes, the bridge
closes the old tunnels and binds again only on the configured VPN address
and interface. A running service alone does not confirm the listener is ready.
Keep the PC awake, the VPN connected and the LAN backend running. To share terminals,
also keep the host desktop app running. Leave its route set to direct.

On a paired desktop, open **Devices → Connection status → Set up VPN route**.
On iPhone, open **Home → + → VPN route**. Enter the host's VPN IPv4 address
without a port, then choose **Verify and enable auto-switching**. Ultima verifies the
bridge against the paired HTTPS server before saving it. Existing saved bridges
also enable automatic switching. The client first checks the direct LAN endpoint,
then the bridge, with the same hostname and certificate pin. Only a public `/health`
probe is used for selection. The decision is cached for ten seconds. An open
terminal stream checks again approximately every twelve seconds and reconnects
on a route change. A brief interruption is expected. Check the result of a command
or file transfer before retrying it. The desktop sidebar shows the last successful
probe duration. On iPhone the viewer shows the relay round trip.

To disable automatic switching, select **Use direct connection** on each client,
even while offline. Disable the bridge with `systemctl --user disable --now ultima-vpn.service`.
After changing VPN providers or servers, update any changed values in the config,
run `systemctl --user restart ultima-vpn.service` and verify the new VPN address
on each client. Changing the LAN server address itself may require a new certificate
and pairing as described above.

### Optional Linux VPN watchdog

This user timer starts at login and samples every 30 seconds. It sends a single
ICMP request through the selected VPN interface to a stable internal address on
your VPN server. First verify that address answers ping. Avoid a client that
can sleep. The check also looks for the bridge listener bound to the configured
address and interface and queries the local HTTPS `/health` using the server's
public certificate. It sends no device credentials.

Use the bridge config above, Python 3.11+, iproute2 and iputils-ping. From the
repository root, replace the example probe address and container name as needed.
Only the initial certificate export needs Docker access. Repeat the export
after intentionally replacing the server certificate.

```sh
umask 077
printf 'VPN_PROBE=10.10.0.1\n' > ~/.config/ultima/vpn-watchdog.conf
docker exec backend-backend-1 keytool -exportcert -alias ultima -rfc \
  -keystore /run/ultima/tls/server.p12 -storetype PKCS12 \
  -storepass:env ULTIMA_TLS_PASSWORD > ~/.config/ultima/vpn-watchdog.crt
install -Dm700 backend/scripts/vpn-watchdog.py ~/.local/lib/ultima/vpn-watchdog.py
install -Dm600 backend/scripts/ultima-vpn-watchdog.service ~/.config/systemd/user/
install -Dm600 backend/scripts/ultima-vpn-watchdog.timer ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now ultima-vpn-watchdog.timer
```

Check the timestamp as well as the results. A stopped timer leaves the last
sample in the runtime directory. A successful service exit means the sample
completed. Each component enters `down` after 90 seconds of observed failures.
Changes and recovery appear in the user journal.

```sh
systemctl --user list-timers ultima-vpn-watchdog.timer
cat "$XDG_RUNTIME_DIR/ultima-vpn-watchdog.json"
journalctl --user -u ultima-vpn-watchdog.service -g 'observe ' -n 20
```

A missing reply may mean an internet outage, blocked ICMP, VPN client failure
or server downtime. A local listener does not prove a remote client can connect.
By default the timer only records these signals. To test failures offline, run
`python3 -I backend/scripts/test-vpn-watchdog.py`.

#### Linux computer status and optional recovery

Use a registered local Docker host (`~/.config/ultima/lan-host`), the updated
watchdog script above and a rebuilt Ultima. The desktop needs the existing
`ultima.service` user unit for heartbeat recovery. The watchdog needs permission
to inspect the two local containers. The optional VPN client recovery below uses
NetworkManager's `nmcli` to defer restarts on a disconnected network or portal.
Limited connectivity can also be caused by a broken tunnel.

Each line of `~/.config/ultima/host-access` enables a separate capability.
Keep it private to the local user. To start with monitoring only on a new host:

```sh
umask 077
printf 'monitor\n' > ~/.config/ultima/host-access
python3 -I ~/.local/lib/ultima/vpn-watchdog.py --host-report
```

- `monitor` enables desktop and PostgreSQL sampling and allows computer status
  over password-protected Remote Start. Samples older than 75 seconds are stale.
  The terminal host is reachable if it can answer the encrypted request. The
  report includes uptime, a short CPU sample, memory, home disk space and service
  checks. The PC must be reachable through the relay. The desktop row shows the
  local LightDM seat at the time of the request. Signed in and Locked are based
  on the user's logind session and its LockedHint. Sign-in screen means the
  greeter is active without a confirmed locked session. Unknown includes older
  hosts, another active user, missing logind and session transitions. Offline
  indicates lost connectivity, which does not establish whether the PC is on.
- Add `desktop-lock` to allow a lock request for the user's active local
  graphical LightDM session. This is separate from restart and power controls.
  The host checks the active session again and immediately asks logind to lock
  that session. Refresh to see the reported state. The desktop must handle the
  lock signal. Locking does not revoke Ultima access or close shared apps.
  There is no unlock or password submission command in this channel.
- Add `recovery` for automatic local recovery. After 90 seconds of API failures
  a running registered backend can be restarted if PostgreSQL is healthy and
  the failure is confirmed again. TLS errors and missing LAN addresses are excluded.
  PostgreSQL faults trigger a desktop notification when possible. The watchdog
  never restarts PostgreSQL. A stale desktop worker heartbeat can trigger a
  restart only for the matching PID with zero recorded running terminals and
  no detected children. The watchdog rechecks before restarting, waits five
  minutes between attempts and limits each persistent failure to two attempts.
- Add `controls` to expose manual Ultima and server restart. Add `power` separately
  for reboot and shutdown when logind permits them without elevation. A manual
  restart can close live sessions. No extra sudo or polkit grant is required by
  Ultima. Remove the respective lines to revoke access, or remove the file to
  disable this extension. Commands already scheduled can still execute.

Open **Terminals → Computer status** on a confirmed Mac or iPhone, with Remote
Start and its password enabled on the PC. A status response grants a one-use
token for at most 60 seconds on the same connection. For each action the client
requires confirmation and another password entry. Refresh if the grant expires.
The reply acknowledges the request. The user manager attempts restart and power
actions after five seconds. Verify recovery by reconnecting. A host whose relay
or terminal service is already down requires local recovery or another access path.

#### Update or roll back desktop status and locking

On an existing monitored PC, build the desktop packages first. The boot host
uses the local distributable through its existing symlink. Start the new desktop
build when you can close your current terminals. Upgrade the helper as the
desktop user from the repository root. Keep a backup for rollback.

```sh
(
  set -eu
  umask 077
  helper="$HOME/.local/lib/ultima/vpn-watchdog.py"
  access="$HOME/.config/ultima/host-access"
  grep -qx monitor "$access"
  test ! -e "$helper.before-desktop"
  install -m 700 "$helper" "$helper.before-desktop"
  install -m 700 backend/scripts/vpn-watchdog.py "$helper.new"
  python3 -I "$helper.new" --host-report
  mv -T "$helper.new" "$helper"
)
```

For status alone stop here. To enable locking, add a separate line
`desktop-lock` to `~/.config/ultima/host-access`. Remove that line to revoke it.
No elevated permissions or display manager restart are needed. To restore
the previous helper after revoking the option, run the following.

```sh
helper="$HOME/.local/lib/ultima/vpn-watchdog.py"
install -m 700 "$helper.before-desktop" "$helper.new" && mv -T "$helper.new" "$helper"
```

#### Optional physical sign-in through RustDesk

This option gives RustDesk independent access to the whole computer, including
the login screen. Its default network can work outside the Ultima VPN. Ultima
device revocation, Disconnect all, lock and app permissions do not revoke this
access. Skip it if the PC must only be accessible through the VPN.

1. With the owner present and consenting, use the [official Linux package](https://rustdesk.com/docs/en/client/linux/)
   and enable the system service. The Debian installer can start it immediately.
   Configure unattended access locally in RustDesk with a separate strong
   password. Disable unneeded permissions, including file transfer and clipboard
   sharing. Keep automatic login off. Do not put passwords in links or host files.
2. Verify RustDesk access from the intended client while still at the PC.
   Check its numeric ID against the PC. Add one line of the form
   `rustdesk-id=123456789` to the PC's private `~/.config/ultima/host-access`,
   replacing the example with the actual ID (6 to 12 ASCII digits without spaces).
   Keep `monitor` enabled. The updated helper must be installed as described above.
3. On a confirmed Mac or iPhone with RustDesk installed open **Terminals →
   Computer status → Open RustDesk**. Check the ID before connecting. Only the ID
   is passed to the OS URL handler. Authenticate in RustDesk, then sign in at
   the physical Linux login screen. Choose Pantheon Classic (X11) for Apps.
   The monitor is visible locally. The login may close boot terminals.
4. Disconnect the console, return to Ultima and wait for desktop startup and
   reconnection. Refresh the status and test Apps. Validate locking and a cold
   boot separately while still at the PC. Wayland login screens may require
   DRM support and compatible graphics drivers per the Linux guide.

Remove the ID line and refresh to hide the shortcut. To revoke remote access,
end sessions in RustDesk and disable unattended access and its system service
on the PC, or uninstall it. Removing the shortcut alone leaves RustDesk running.

#### Opt in to recovery of a stalled AmneziaVPN desktop client

Tested with the official AmneziaVPN 5.0.3.0 Linux client in `/opt/AmneziaVPN`,
a graphical systemd user session, procps, user journal access and Linux 6.9+
for thread-specific signals. Verify that the selected profile, private VPN
address and probe work before opting in. The profile entry stores the selected
index and a digest of the server identifier. Keep this configuration local.

```sh
install -Dm600 backend/scripts/ultima-amnezia.service ~/.config/systemd/user/
systemctl --user daemon-reload
python3 -I ~/.local/lib/ultima/vpn-watchdog.py --profile >> ~/.config/ultima/vpn-watchdog.conf
systemctl --user start ultima-vpn-watchdog.service
```

Add the profile entry once. To change it, remove the old `AMNEZIA_PROFILE`
line first. Removing that line alone returns to monitoring on the next sample.
The client service only starts on demand. Leave it disabled at login.

After 90 seconds of failed VPN samples and no incoming bytes, the watchdog
rechecks the probe, selected profile, client process and journal. If the VPN
was healthy immediately before suspend and its address is missing on wake,
the first attempt requires 30 seconds of failed samples and no incoming bytes.
Sleep time never counts towards this delay. An idle interface without an IPv4
address, or a down interface with the expected address, can be recovered.
A different IPv4 address on that interface blocks the restart. It skips
recovery if the desktop is unavailable, the LAN address is missing, the client
is closed, or the latest relevant event indicates disconnect or unknown intent.
It queues a launch 12 seconds ahead, then signals the client's main thread to
exit normally. It checks the profile again at launch. Retry intervals are 2, 5,
10 and then 30 minutes while the outage persists. A good probe clears the count.
A server or bridge fault alone never triggers a VPN restart. With recovery
enabled, if VPN and API checks pass but the bridge listener is missing for
two consecutive samples at least 15 seconds apart, the watchdog checks again
and requests a restart of the active bridge only. It respects a manual stop
and waits at least two minutes between attempts while the failure persists.

This can interrupt every app using the VPN. The monitor cannot distinguish every
manual action from network failure. Before intentionally disconnecting, pause
with `systemctl --user stop ultima-vpn-watchdog.timer` and let any in-progress
recovery finish. Resume with `systemctl --user start ultima-vpn-watchdog.timer`.
Use `systemctl --user disable --now ultima-vpn-watchdog.timer` to stay paused
across logins. The watchdog never kills a hung client forcibly, restarts the
privileged VPN daemon or reboots the PC. A frozen event loop, unavailable VPS,
changed profile or lost journal history can require manual intervention.

#### Optional VPN startup before Linux login

For a personal Linux host, verify system Wi-Fi or Ethernet can connect before
login, DHCP reliably assigns the configured LAN IP, Docker starts at boot,
and AmneziaVPN.service is enabled. The Amnezia 5.0.3.0 desktop client requires
X11. Install Ubuntu's `xvfb` and `xauth` packages. The unit also searches
`~/.local/lib/ultima/xvfb` for the distribution's Xvfb and xvfb-run binaries.
User-local copies need manual updates. The private display uses X authority
and disables TCP listening. No desktop password is saved.

After validating the normal graphical connection and opting into recovery,
install the boot unit. Enable lingering only if the other enabled services in
this user manager can also run before login and after logout. Note the prior
linger setting for rollback.

```sh
loginctl show-user "$USER" -p Linger
loginctl enable-linger "$USER"
install -Dm600 backend/scripts/ultima-amnezia-boot.service ~/.config/systemd/user/
install -Dm600 backend/scripts/ultima-vpn-login.timer ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable ultima-vpn-login.timer
printf 'AMNEZIA_BOOT=1\n' >> ~/.config/ultima/vpn-watchdog.conf
systemctl --user start ultima-vpn-watchdog.service
```

The watchdog waits for the configured LAN address and Amnezia daemon. It
starts the client on a private display when no desktop is active. The first
graphical login triggers an extra watchdog check after one second. For the
managed private client, the watchdog schedules the desktop client two seconds
ahead and requests a clean shutdown of the private client. Normal stalled VPN
recovery keeps its longer delay. Expect a short VPN interruption at handoff.
A fast login can go directly to
the desktop client. Once the desktop takes over, manual exits are respected
until the next boot. This mode does not restore access after a subsequent
logout. Lock the desktop instead to keep running terminals.

After reboot, before signing in, use a paired device outside the LAN to verify
the VPN route and sync. This tests the bridge and backend. By default, hosting
terminals requires the desktop session and unlocked Secret Service. The
optional terminal host below can serve the period before graphical login.
Use Open at login for the desktop app. On hosts already managed by a user
service, the XDG autostart entry may start that service instead of launching
a second copy of the app.

To disable pre-login startup remove the AMNEZIA_BOOT line on the desktop
and run `systemctl --user disable --now ultima-vpn-login.timer`.
If lingering was previously off and no other user service depends on it,
restore that setting with `loginctl disable-linger "$USER"`.

#### Optional Linux terminals before graphical login

This is a separate opt-in after VPN startup works. It allows **full shell access
as the desktop user** before local login. Only enable it on a PC whose home
directory, selected workspace, application build and server are available
at boot. Disk encryption that needs a local passphrase still blocks startup.

Use a confirmed device, persistent HTTPS pairing with a pinned certificate,
and password-protected Remote Start. Verify the normal desktop flow first.
Enrollment uses the unlocked Secret Service once. It seals a second copy of
the Ultima account token, two device private keys and password verifier in a
systemd credential bound to the host and TPM2 PCR 7. The Linux password is
never stored by Ultima. The decrypted credential is available to the service
while it runs. Treat every shell under that user as trusted. No SSH listener
or automatic desktop login is configured.

On the Ubuntu 24.04 host check `systemd-creds has-tpm2`. If the missing
library is `libtss2-rc.so.0`, install `libtss2-rc0t64`. Require full TPM
support. Build with `bash gradlew :apps:desktop:createDistributable`. Save
work and quit Ultima. Run from a separate local terminal in the repository
as your normal user with sudo access.

```bash
bash backend/scripts/boot-terminals.sh --enable
systemctl is-enabled "ultima-terminal@$UID.service"
```

The installer verifies credential loading and enables the service for the
next boot. The service runs the local build through a symlink. Keep the
checkout and build writable only by trusted users. Rebuild after a clean.
After a planned reboot, leave the login screen open. From a confirmed device
on the VPN, select the same computer, start a terminal with the Remote Start
password and check `whoami`. The service uses the encrypted terminal relay,
including the existing project commands and connection history. Window and
emulator streaming and the GUI inbox worker stay off.

**The first graphical login ends boot shells and their processes.** Finish work
before signing in. The desktop takes the workspace lock and can start its own
terminals. Logging out does not restart the boot host.

Check `journalctl -b -u "ultima-terminal@$UID.service"` after login. Re-enroll
after changing the password, disabling starts or password protection, hiding
Terminals, five failed passwords, disconnecting, signing out or re-pairing.
A changed TPM or Secure Boot policy can also require enrollment. To stop the
host, disable startup and remove the encrypted credential, run
`bash backend/scripts/boot-terminals.sh --disable`. This leaves VPN startup
and the desktop keyring unchanged.
