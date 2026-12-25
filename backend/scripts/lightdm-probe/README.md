# LightDM and Ultima Apps login probe

This is a disposable Linux integration test. It has no network listener, user input,
host mounts, or connection to a running Ultima instance. Never install this test
greeter on a workstation. Run both commands from the repository root with Docker
BuildKit. The build downloads Ubuntu packages. The test runs offline.

```sh
docker build -t ultima-lightdm-probe:local -f backend/scripts/lightdm-probe/Dockerfile .
docker run --network none --rm --tmpfs /run:rw,nosuid,nodev,size=16m --ulimit core=0:0 --pids-limit 128 --memory 384m ultima-lightdm-probe:local
```

Look for `PASS` and exit code 0. No physical virtual terminal or systemd login
manager is attached, so warnings about tty0, logind or ConsoleKit are expected.

## What passes

1. LightDM starts the test greeter on a private Xvfb display. The greeter only
   accepts a single secret prompt for the disposable account per attempt.
2. The greeter cancels the first attempt and starts a fresh conversation.
   LightDM 1.30 drops the cancelled conversation without a completion callback.
   PAM rejects an unrelated random answer on the second attempt.
3. On the third attempt, the greeter reads a random, per-run test answer from
   a local FIFO. Only a successful result for the expected user triggers the
   X11 session. The container uses Ubuntu's stock LightDM PAM configuration.
4. The session verifies its user ID and display access. It runs the repository's
   unchanged Linux Apps helper in control mode. A small X11 fixture takes the
   place of Telegram at its launcher path inside the container.
5. The helper opens the fixture and emits a keyframe with an H.264 start code.
   The fixture verifies receipt of a left press and release at its center.
   No real Telegram account, desktop data or user password is involved.

## Separate elementary OS check

On 2026-12-25 a separate disposable image used the unmodified elementary 8.1.2
GTK greeter and its GSettings schemas on the private X11 display. A simulated
local sign-in with a generated account password reached the Apps keyframe
and click checks above. This extra experiment used the distribution's greeter
binary and is outside the portable Docker test. It did not run the elementary
Wayland greeter compositor or systemd-logind. The greeter logged GLib variant
and login1 errors in this minimal environment. This only tests the local login
path. It does not establish remote login or unlocking a locked session.

## Remaining integration

The test greeter receives LightDM's own connection at launch. Ultima's boot
terminal service does not have this connection. The test does not implement a
remote sign-in endpoint, modify elementary's greeter, or enable automatic login.

Validate the next step on a disposable elementary OS installation with its real
greeter, PAM, logind and Pantheon Classic (X11). Preserve local sign-in and
cancellation. Test initial sign-in separately from unlocking an existing session.
Check session identity, keyring access, boot-host handoff, the desktop autostart,
real app control, and re-locking. A physical desktop is visible to anyone near
the PC after login. Remote Start approval alone must never authorize OS login.
