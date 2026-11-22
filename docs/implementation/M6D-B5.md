# M6D step B5 — supported configurations and capability matrix

2026-11-21. Implements B5 of [remaining-plan.md](remaining-plan.md). **Exit met:** the matrix is in [README](../../README.md#supported-configurations) and unsupported configurations report "unavailable". No production code changed: the guards already existed and are covered by tests. The distribution list is a proposal until the owner confirms it (plan decision 5).

## Tested machine

| Item | Value |
| --- | --- |
| Distribution | elementary OS 8.1 (Ubuntu 24.04 base), x86-64 |
| Session | Pantheon (Gala 8.5.1) on X11 |
| Kernel | 6.17.0 |
| Python | 3.12.3 at `/usr/bin/python3` |
| Flatpak | 1.14.6 |
| Steam | Flatpak `com.valvesoftware.Steam` 1.0.0.87 |
| Browser for website blocking | Chrome 148 |

Nothing else has been run on real hardware.

## Pinned minimums and where they come from

| Minimum | Reason |
| --- | --- |
| Ubuntu 24.04 base, x86-64 | The deb depends on that release's library package names (`libasound2t64`, `libglib2.0-0t64`, `libpng16-16t64`). It will not install on 22.04. |
| Kernel 5.3 | `pidfd_open`, used for every signal so a reused process number can never be signalled. |
| Python 3.9 at `/usr/bin/python3` | `os.pidfd_open` and `signal.pidfd_send_signal`. The adapter probes both and reports unavailable if either is missing. |
| X11 session for closing Steam | The only session with a live run. |
| GNOME or Pantheon for website blocking | The block is the desktop proxy setting read and written through `gsettings`. |

## Wayland decision

Kept unavailable. The close mechanism reads `/proc` and sends signals; it uses no display-server call, so there is no known technical obstacle. But the project rule is that a capability is advertised only after it is demonstrated, and no Wayland run exists: this session is X11 and switching needs the owner to log out.

The machine has a "Pantheon (Wayland)" session installed. An owner trial needs no code change, because the guard reads the session type from the environment:

1. Log in to the Wayland session and start Steam.
2. Start Ultima with `XDG_SESSION_TYPE=x11` set for that one process.
3. Repeat the M5 checks: activate, Steam closes, reopening closes it again, disable stops it, activation is refused while a game runs.

If that passes, allowing `wayland` in the guard is a one-line change plus its test.

## Snap decision

Kept unsupported. Snap is not installed here, the Steam catalog contains no Snap location, so Snap Steam is never detected and never signalled. The Focus screen says "Snap is not covered". Ultima running inside Snap or Flatpak reports all focus protection unavailable.

## Guards that make "unavailable" true

| Configuration | Result | Proof |
| --- | --- | --- |
| Wayland, unknown session, sandboxed Ultima, missing pidfd support | Capability false, `apply` refuses, no signal sent to an exactly matching process | `LinuxFocusTest.unavailableConfigurationsNeverCloseEvenAnExactMatchingProcess` |
| Unreadable `/proc`, unknown application id | Never reaches scanning or signalling | `LinuxFocusTest.unreadableProcAndUnknownApplicationCannotReachSignalOperations` |
| Desktop other than GNOME or Pantheon; a proxy already configured | Website targets unavailable with the reason; the user's proxy is never overwritten | `SiteBlockerTest` |
| No installed launcher | Open at login disabled | `LoginStartupTest` |
| No `secret-tool` | Credential not stored, no plain-file fallback | `LinuxCredentials` returns nothing; no live run with the keyring absent (B4) |

The platform suite was re-run for this step and passes.

## Not verified

- Ubuntu 24.04 itself, GNOME, any Wayland session, native (non-Flatpak) Steam on a real install, Snap Steam.
- Website blocking in Firefox or any browser other than Chrome.
- Keyring absent and notification service absent on a real session (B4).
- The website guard does not check the session type, so on GNOME/Wayland it reports available without ever having been run there. The matrix marks it untested.

## Owner decision still open

Confirm or change the supported list: "Ubuntu 24.04-based distributions, x86-64; focus on X11 only". Anything added to the list needs one real run first.
