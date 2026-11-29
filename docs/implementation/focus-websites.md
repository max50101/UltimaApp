# Focus — website blocking (Twitch, YouTube, own domains), ADR-029

2026-11-21. Requested by the owner outside [remaining-plan.md](remaining-plan.md). Implemented for Linux desktop. Owner trial on 2026-11-21: reported blocked in the real browser.

## What it does

Under **Focus → Distractions** the list now offers **Twitch (website)** next to Steam. A rule may select either or both. While the rule is unfinished, Ultima sets the current user's desktop proxy to an auto-config script that sends `twitch.tv`, `ttvnw.net` and `jtvnw.net` to a dead local proxy and everything else direct. Release, override, disable, normal close and workspace switch restore “no proxy”.

## Mechanism evidence

Host: elementary OS (Pantheon), Chrome 148, headless with a throwaway profile. The setting was restored after each try.

| Setting | twitch.tv | example.com |
| --- | --- | --- |
| No proxy | Loaded | Loaded |
| Auto-config, `data:` script | `ERR_PROXY_CONNECTION_FAILED` | Loaded |
| Auto-config, `file://` script | Loaded (script ignored) | Loaded |

Owner trial, same day: a rule with Steam and Twitch selected was activated at 15:14:10 and disabled at 15:14:33. The owner reported Twitch blocked in the real browser (not instrumented). Recorded evidence: the saved rule holds both targets, the proxy setting was back to “none” five seconds after disable, and Steam was closed twice in that window with one history row per close, which also confirms the duplicate-row fix live. Release by override, task and time, and the kill case were not tried for the website block.

Blocking by IP was not pursued: the addresses are shared and change. Hosts-file and firewall rules need root.

## Limits

macOS uses the same script through `networksetup`; see [mac-focus.md](mac-focus.md) (ADR-037).


- Covers browsers that follow the system proxy setting. Other applications, a browser with its own proxy configuration, a VPN and other devices are not covered.
- Unavailable when a proxy is already configured; Ultima never changes or removes a user's proxy.
- Offered only on GNOME or Pantheon sessions outside Flatpak/Snap.
- If Ultima is killed, the block stays until Ultima starts again or the system network proxy is set to None.
- Whether an already-open browser applies the change without a restart was not measured.
- Blocking YouTube also breaks embedded YouTube players on other sites.
- A backend older than this change rejects a published rule that contains a website target.

## Extension: YouTube and own domains

Added the same day at the owner's request.

- **YouTube** is a catalog entry covering `youtube.com`, `youtu.be`, `youtube-nocookie.com`, `googlevideo.com`, `ytimg.com` and `youtubei.googleapis.com`.
- **Own domains:** under Distractions, **Website to block** accepts a domain or a pasted address, normalizes it (`https://www.Example.com/watch` becomes `example.com`) and adds it to the rule; each added domain has a remove button. The domain and all its subdomains are blocked.
- **Storage:** an own domain is the target id `site:example.com` in the existing id list. No migration and no protocol change. The domain layer accepts only lowercase host names with a letter suffix, no addresses, and at most 50 targets per rule; the adapter validates again before a domain reaches the generated script.
- **Other devices:** a rule imported on a device without website blocking lists the domains and says they are not blocked there.

Headless Chrome check of the extension (script passed by flag, no setting changed): `www.youtube.com`, `youtu.be` and a sample own domain with a subdomain (`en.wikipedia.org` for `wikipedia.org`) failed with a proxy error, while `www.google.com` and `example.com` loaded.

Owner trial of the extension, 2026-11-21: a rule with Steam, Twitch, YouTube and one own domain was saved, activated at 15:25:00 and disabled at 15:25:17. The owner reported YouTube and the own domain blocked in the real browser (not instrumented). Recorded evidence: the saved rule holds all four targets, and the proxy setting was back to “none” after disable.

## Changes

- `Focus.kt`: the target catalog is `steam`, `twitch` and `youtube`, plus validated `site:` ids; `FocusCapability.websites` tells the editor whether own domains can be blocked. `FocusRuleEditor.kt` gained the website field. No storage, protocol or migration change; targets reuse the application-id list.
- `LinuxFocusEnforcer`: unchanged behaviour; its unavailable message now names Steam.
- `FocusScreen`: neutral blocking title, consent text per selected target.
- `DesktopSessionFactory`: wires `DesktopFocusEnforcer`.

## Verification

Domain, presentation, desktop platform, desktop app, shared UI and backend suites pass. New tests use a fake proxy setting; no test changes the real one.

## New files

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxSiteBlocker.kt` | 7335 | Proxy-setting port, its gsettings implementation, and the blocker that writes and restores the generated auto-config script. |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/DesktopFocusEnforcer.kt` | 2940 | The focus adapter the app wires; routes selected ids to the application closer or the website blocker and merges their status. |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/SiteBlockerTest.kt` | 5391 | Tests for taking over only a free setting, restoring only its own, crash cleanup, unsupported desktops and routing. |
| `docs/implementation/focus-websites.md` | — | This report. |
