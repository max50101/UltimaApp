# Focus on macOS: websites only

2026-11-29. Plan for item H3 of [remaining-plan.md](remaining-plan.md), following ADR-037 (proposed). Steps 2 to 4 are implemented, see Done; the owner said on 2026-11-29 to write the code before the check on the Mac. Step 1 (the check on the owner's Mac) is still open; the mechanism is not chosen for good until it is done.

## What the user sees

On a Mac, **Focus → Distractions** offers websites only: Twitch, YouTube and the user's own domains. Steam and other applications are not listed, and the screen says that this Mac blocks websites and does not close applications.

- A rule made on the Mac works as on Linux: while it is unfinished, the chosen websites do not open in browsers that follow the system proxy setting.
- A rule that came from the Linux PC and names Steam and websites: on the Mac the websites are blocked, and the status says applications are not closed on this Mac.
- A rule that names only applications: the Mac shows "unavailable", not "protected".
- When Ultima cannot change the setting (a proxy is already set, or macOS refuses), the screen says so and nothing is changed.

## What exists already

- `LinuxSiteBlocker` (`:platform:desktop`) holds everything that is not Linux-specific: the catalog, the generated auto-config script, the rule "never touch a proxy the user configured", the mark by which Ultima recognises its own setting, release, and removal on the next start after a crash. It reaches the system through a small interface, `ProxySettings` (`read`, `write`), implemented by `GnomeProxySettings`.
- Two things in it are Linux-specific: the check for a GNOME or Pantheon session, and the words "gsettings" and "GNOME" in the messages.
- `DesktopFocusEnforcer` joins the application adapter (`LinuxFocusEnforcer`) and the site blocker. Today, when a rule names an application and the application adapter is unavailable, it releases the websites too. On a Mac that would make every rule shared from the PC block nothing.
- `FocusCapability` (`:shared:domain`) carries `websites: Boolean`. The Focus screen has two fixed texts that describe closing Steam (`FocusScreen.kt`).
- Policy storage, sync and the server already carry website targets (ADR-029). Nothing changes there.

## Decision in short (ADR-037)

The same mechanism as on Linux, through the tool macOS ships: `/usr/sbin/networksetup` sets the automatic proxy configuration URL of each active network service to the generated script, which sends the chosen domains to a dead local proxy and everything else direct.

- **No administrator password from Ultima.** If macOS refuses the change for this user, website blocking reports "unavailable". Ultima never runs `sudo` and never asks for a password.
- **Never over a user's proxy.** If any active service has a web, secure web or SOCKS proxy, automatic discovery, or an automatic configuration URL that is not Ultima's, blocking is unavailable and nothing is changed.
- **All active services.** Wi-Fi, Ethernet and the others that are switched on get the setting, so changing network does not lift the block. A service that appears later is covered at a later check (within about 15 seconds while a rule blocks).
- **The setting belongs to the Mac, not to one user.** Other users of the same Mac get the same block while it is on.
- **Release** switches the automatic configuration off on every service whose URL is Ultima's, also when a proxy of the user appeared meanwhile or the service was disabled. As on Linux the setting outlives a crash and is removed at the next start.
- **Applications are not closed on a Mac.** Application targets in a rule are ignored there and the status says so.

### What step 1 can change

1. `data:` script not accepted by Safari or by `networksetup`: Ultima serves the script itself from `http://127.0.0.1:<port>/` with the JDK's built-in HTTP server (no new dependency). Difference to state: when Ultima is not running, the script cannot be fetched and browsers go direct, so a crash lifts the block instead of keeping it.
2. Administrator password required for every change: the feature stays "unavailable" on that account, and the alternative (a privileged helper) needs its own approval, as for Linux.

## Step 1. Check on the Mac (owner, about 10 minutes)

Run in Terminal on the Mac. The first block only reads.

```bash
sw_vers; networksetup -listallnetworkservices
```

Take the name of the service in use from the list (usually `Wi-Fi`) and use it below.

```bash
for q in getautoproxyurl getproxyautodiscovery getwebproxy getsecurewebproxy getsocksfirewallproxy; do echo "== $q"; networksetup -$q Wi-Fi; done
```

The next command changes the setting: it blocks `example.org` only. The last command undoes it.

```bash
networksetup -setautoproxyurl Wi-Fi 'data:application/x-ns-proxy-autoconfig;base64,Ly8gVWx0aW1hIGZvY3VzCmZ1bmN0aW9uIEZpbmRQcm94eUZvclVSTCh1cmwsIGhvc3QpIHsKICB2YXIgYmxvY2tlZCA9IFsiZXhhbXBsZS5vcmciXTsKICBmb3IgKHZhciBpID0gMDsgaSA8IGJsb2NrZWQubGVuZ3RoOyBpKyspCiAgICBpZiAoaG9zdCA9PSBibG9ja2VkW2ldIHx8IGRuc0RvbWFpbklzKGhvc3QsICIuIiArIGJsb2NrZWRbaV0pKSByZXR1cm4gIlBST1hZIDEyNy4wLjAuMTo5IjsKICByZXR1cm4gIkRJUkVDVCI7Cn0K'; echo "set exit=$?"; networksetup -getautoproxyurl Wi-Fi
```

Now open `https://example.org` and `https://example.com` in each browser you use, in a new tab of a browser that was already open and after restarting the browser.

```bash
networksetup -setautoproxystate Wi-Fi off; echo "off exit=$?"; networksetup -getautoproxyurl Wi-Fi
```

To report back:

1. The output of all commands.
2. Whether macOS asked for a password or showed any dialog, and whether the account is an administrator.
3. Per browser: did `example.org` fail and `example.com` load; was a browser restart needed; did `example.org` load again after the last command.
4. Whether iCloud Private Relay or a VPN was on.

## Step 2. Platform (`:platform:desktop`)

- `LinuxSiteBlocker.kt` becomes `SiteBlocker.kt`, class `SiteBlocker`: the logic is unchanged. The session check and the three platform-specific messages move out of it into its constructor arguments, so each platform says what it requires in its own words. `GnomeProxySettings` stays in the file.
- New `MacProxySettings.kt`: `ProxySettings` over `networksetup`, with the tool path injectable.
  - `read`: lists the active services and reads the five settings of each. All free: "none". All Ultima's with one URL: "auto" with that URL. Some free and some Ultima's: a third state that the blocker treats as its own and writes again, so a new network service is covered and release still restores. Anything else: "a proxy is configured". Any failure of the tool: unreadable.
  - `write`: sets the URL (which also switches it on) or switches it off, on every active service. A URL that Ultima left switched off is only overwritten or kept; it is never treated as the user's.
  - Bounded wait, error output discarded, as in `GnomeProxySettings`.
- `DesktopFocusEnforcer`: on macOS it is built with the site blocker over `MacProxySettings` and with a small application adapter that offers nothing and reports unavailable. A flag tells it that this platform closes no applications; with it, application targets do not release the websites, and the status gains "Applications are not closed on this Mac." A rule with no website target stays unavailable. The Linux path does not change.
- Tests: `SiteBlockerTest` keeps its cases under the new name. New `MacProxySettingsTest` with a script standing in for `networksetup`: free, Ultima's, mixed, user proxy of each kind, a disabled service is skipped, a service name with spaces, tool failure. New cases for `DesktopFocusEnforcer`: a mixed rule on a Mac blocks the websites and says so; an applications-only rule is unavailable; Linux behaviour unchanged.

## Step 3. Domain and screen

- `FocusCapability` gains `closesApplications: Boolean = true`. The default keeps every other caller as it is.
- `FocusScreen.kt`: the explanation and the activation dialog use a websites-only text when the capability closes no applications. `FocusRuleEditor.kt` needs no change: it lists what the capability offers.
- Tests: Focus UI tests for the two texts; presenter test that a mixed rule on a websites-only device reports blocking with the note.

## Step 4. Texts

`README.md` (capability matrix and the macOS paragraph), the Mac bundle's `README.txt`, `docs/implementation/focus-websites.md` (a pointer to this plan).

## Step 5. Review, then acceptance on the Mac

Independent review of steps 2 to 4. Then on the Mac: a rule with YouTube and an own domain; activate, both fail in Safari and Chrome, another site loads; disable, both load; a rule shared from the PC with Steam and a website; quit Ultima while blocking, the block stays, start again and release removes it; switch from Wi-Fi to another network while blocking; a manually set proxy makes the feature unavailable and stays untouched.

## Risks

- **Nothing is verified on a Mac.** The author knows `networksetup` from its documentation only. Whether it needs a password, whether a `data:` script is accepted, and which browsers follow it are the three open facts; step 1 answers them.
- **Safari.** It may not accept a `data:` script; the local-server variant above is the answer and changes what a crash does.
- **iCloud Private Relay and VPNs** may bypass the setting. As on Linux this is stated as a limit, not fixed.
- **Leaving a user's Mac with a changed network setting** after a crash. Same as Linux; the setting carries Ultima's mark, is removed at the next start, and the screen tells the user how to remove it by hand (System Settings → Network → service → Proxies → Automatic proxy configuration off).
- **Rename of `LinuxSiteBlocker`.** A file rename plus two users; no behaviour change, covered by the existing tests.

## Not in this work

Closing applications on macOS (ADR-027 stays Linux-only); a privileged helper; Screen Time on macOS; notifications and open at login on macOS.

## New files expected

| File | Purpose |
|---|---|
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/MacProxySettings.kt` | Reads and changes the automatic proxy configuration of the active network services on macOS |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/MacProxySettingsTest.kt` | What the adapter asks of the tool and how it reads each state |

## Done

### Steps 2 to 4 (2026-11-29)

- `LinuxSiteBlocker` is now `SiteBlocker` (`SiteBlocker.kt`); the session check (`gnomeSession`) and three messages (`SiteBlockerTexts`) come from outside. Linux behaviour is unchanged.
- `MacProxySettings.kt`: reads every network service; blocks on the active ones; removes the block wherever it is on. The last answer is kept 30 seconds while nothing is blocked and 10 seconds while blocking, because the focus loop asks every second and a read starts several processes. After a block that did not take, blocking is not tried again for 60 seconds; removal is never held back.
- `DesktopFocusEnforcer`: on macOS, websites only. Application targets are ignored; a rule without a website is unavailable.
- `FocusCapability.closesApplications`; `FocusScreen.kt` uses it for its texts.
- Texts: `README.md`, the Mac bundle's `README.txt`, a pointer in `focus-websites.md`.
- Tests: `MacProxySettingsTest` (8), one new case in `SiteBlockerTest`, one in `FocusScreenTest`; `./release-checks.sh clients` passes.
- Not checked: anything on a Mac. Step 1 and step 5 (acceptance) are open.

### Review of steps 2 to 4 (2026-11-29)

Independent review. Found right: the Linux path is identical; a proxy present before blocking is never written; an applications-only rule is never shown as protected; no deadlock on the tool's output.

| # | Severity | Finding | Fix |
|---|---|---|---|
| 1 | High | With the block on, a proxy of the user on any service made the whole setting read as the user's: release wrote nothing and reported success, so the block stayed | Ultima's block is recognised on any service whatever the others have; release removes it per service and succeeds only when none is left |
| 2 | High | The pause after a failed try also held back the removal, leaving a partial block for up to a minute and on quit | The pause applies to blocking only |
| 3 | Medium | A full read every 3 seconds, also with focus off | The answer is kept 30 seconds idle, 10 seconds while blocking |
| 4 | Medium | If macOS answers a change with a dialog, each service produced one | Blocking stops at the first service that does not change |
| 5 | Medium | A service disabled while blocked kept the block | Removal covers disabled services too |
| 7 | Low | A proxy entered within the kept answer could be overwritten | Each service is looked at again before it is changed |
| 8 | Low | "Selected apps released", "Release selected apps?" and an empty activation text on a websites-only device | Website wording; the activation text says nothing will be blocked when the rule names no website |
| 9 | Low | Documents called the setting per-user; on macOS it belongs to the Mac | Corrected in code comments, this plan, ADR-037 and the Mac readme |

Left as is:
- One service whose settings cannot be read makes website blocking unavailable (finding 6).
- A saved, switched-off proxy URL of the user makes it unavailable with the words "a system proxy is already configured" (finding 10).
- A shared rule on a websites-only device lists its targets as "apps: steam, …" in the shared-rules list.
- If macOS stores the URL in another form than it was given, blocking reports failure and removes itself; it does not block silently.
- No test with a hanging tool.

The reviewer is sure of the output formats the adapter parses, fairly sure an administrator changes these settings without a dialog and a standard user gets one, and not sure whether Safari accepts a `data:` script. Step 1 stays the proof.


### Owner report (2026-11-29)

The owner built the Mac bundle, ran it on the Mac and reported that everything works. The report was given in one sentence: which browsers were tried, whether macOS showed a dialog and the output of the step 1 commands were not recorded.
