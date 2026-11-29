# Reminder notifications and open at login on macOS

2026-11-29. Chosen by the owner as the next part after the Keychain (ADR-036) and website focus (ADR-037) on the Mac. Follows ADR-038. The owner's earlier word for the two Mac parts was to write the code before a check on the Mac; the same was done here. Steps 1 and 2 are implemented; nothing was run on a Mac.

## What the user sees

- **Reminders.** A due reminder appears as a macOS notification with the task title. macOS lists the sender as **Script Editor**; if nothing appears, it has to be allowed under System Settings → Notifications → Script Editor. The Reminders screen says this.
- **Open at login.** Settings → Startup → **Open Ultima at login** is offered when Ultima was started with `ultima.command`. Switching it on makes Ultima start when the user logs in; switching it off removes that. macOS may show its own note that a background item was added.

## What exists already

- Ports in `:shared:domain`: `DesktopNotifications` (`availability`, `submit`) and `LoginStartup` (`state`, `set`). Linux adapters: `LinuxNotifications` (`notify-send`, `gdbus`) and `LinuxLoginStartup` (an XDG autostart entry, offered only when the packaged launcher is known).
- `DesktopSessionFactory` constructed the Linux adapters on every platform, so on a Mac both reported "unavailable".
- The Mac build is an unsigned bundle started by `ultima.command` with the installed Java. It has no application identity of its own, which rules out the notification and login-item interfaces macOS offers to signed applications.

## Decision in short (ADR-038)

- **Notifications:** `/usr/bin/osascript` with a fixed three-line script that shows a notification. The time line and the task title are passed as arguments of the script, never as part of the script text, so nothing in a title can run as AppleScript. The time line goes first, so a title that starts with a dash is not read as an option.
- **Open at login:** a launch agent, the file `~/Library/LaunchAgents/app.ultima.desktop.plist`, that runs `ultima.command` once at login in the graphical session. Written and removed only by the user's switch. `ultima.command` tells the application its own path (`-Dultima.launcher`), as the Linux package does with its launcher.
- No new dependency, no change to the domain, the screens, the server or the database.

## Steps

### Step 1. Adapters (`:platform:desktop`)

- `MacNotifications.kt`: the adapter and `desktopNotifications()`.
- `MacLoginStartup.kt`: the adapter and `desktopLoginStartup()`.
- `DesktopSessionFactory.kt`: uses the two functions. `ultima.command`: passes its path.
- Tests (`MacDesktopTest`, 4): the title reaches the tool as one argument after the separator, also when it looks like an option or script text; a refusing, hanging or missing tool is "not submitted"; the launch agent holds the launcher path with spaces and reserved characters escaped, parses as XML, and is removed on request; no launcher means unavailable.

### Step 2. Texts

`README.md` (two capability rows and the macOS paragraph) and the Mac bundle's `README.txt`.

### Step 3. Review, then acceptance on the Mac

Independent review. Then on the Mac with a new bundle: a reminder due in a minute appears; a title with quotes shows unchanged; switch **Open at login** on, log out and in, Ultima starts; switch it off, log out and in, it does not; the file appears and disappears in `~/Library/LaunchAgents`.

## Limits and risks

- **Nothing is verified on a Mac.**
- **Script Editor as the sender.** The adapter cannot read whether its notifications are allowed. "Submitted" means handed to macOS, as on Linux. Clicking the notification opens Script Editor, not Ultima.
- **A login item switched off in System Settings** leaves the file in place, so Ultima still shows the switch as on.
- **A moved or deleted bundle** leaves a launch agent that points nowhere; macOS then starts nothing. The moved copy shows the switch as off and says it is set for another copy; switching it on rewrites the file.
- **Downloads, Documents and Desktop.** macOS does not let a program started at login read these folders; the setting is not offered for a bundle kept there.
- **Java at login.** `ultima.command` finds Java through `/usr/libexec/java_home` when no `JAVA_HOME` is set, which is the case at login. Not verified.
- **The reminder title is a process argument** for the moment the tool runs, visible to other processes of the Mac, as with `notify-send` on Linux.

## Not in this work

A signed application with its own notification identity and icon; notification actions; starting hidden or minimised at login.

## New files

| File | Purpose |
|---|---|
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/MacNotifications.kt` | Reminder notifications on macOS and the choice of adapter by platform |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/MacLoginStartup.kt` | The launch agent for open at login on macOS and the choice of adapter by platform |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/MacDesktopTest.kt` | What both adapters hand to the system |

## Done

### Steps 1 and 2 (2026-11-29)

Implemented as described above. Checks: `MacDesktopTest` (4), `./release-checks.sh clients` passes. Not checked: anything on a Mac.

### Review (2026-11-29)

Independent review, no high finding and no injection path. Found right: the script is fixed and its arguments are data; `&`, `<`, `>` are enough to escape in the file; the launch agent is picked up at the next login without another command and deleting it is enough; cancellation and timeouts map to "not submitted".

| # | Finding | Fix |
|---|---|---|
| 1 | A bundle in Downloads, Documents or Desktop would not start at login, and the switch would still say it does | Not offered there, with the reason |
| 2 | "Allow Script Editor" may not be possible before Script Editor has run once | The text says to open Script Editor once |
| 3 | Whether the tool accepts `--` could not be proven | No `--`: the time line goes first, the title last |
| 4 | "On" meant only that the file exists, also for a moved or second copy | On only when the file starts this copy; another copy is named as such |
| 5 | macOS ignores a launch agent others may write to | The file is written `rw-r--r--` |

Left as is: at login Java is found only where `/usr/libexec/java_home` looks (for example Temurin installed system-wide), not one installed through SDKMAN; a first notification slower than 5 seconds is recorded as failed and may be shown twice after the retry; a failed write of the file is an error on the Settings screen as on Linux.

### Owner report (2026-11-29)

The owner built the Mac bundle with this work, ran it on the Mac and reported that everything works. The report was one sentence; which of the acceptance points were tried was not recorded.
