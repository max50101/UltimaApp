# Ultima

Offline-first personal productivity app. M4 provides a Linux desktop task board, persisted timers/history, targeted reminders, and authenticated desktop/server synchronization. Desktop and backend readiness take priority; Native iOS is the next client, followed by Android.

## Layout

- `backend/`: independently runnable Ktor server (`:server`).
- `kmp/`: shared domain/protocol/data/presentation/UI, platform boundaries and Linux/Android app roots.
- `gradle/`: common version catalog and Gradle wrapper.
- `.ai/context/`: architecture, decisions and delivery roadmap.

The server imports only shared domain/protocol contracts. Physical co-location does not require deploying the clients with it. Every project has a distinct artifact group to avoid duplicate desktop/Android names colliding.

## Prerequisites

JDK 21 and a Linux x86-64 graphical session. First build needs internet. Default builds use `desktopOnly=true` and require no Android SDK. Linux reminders use installed `notify-send` and `gdbus` plus a desktop notification service; absent or muted notifications do not prevent task/time use. Android remains deferred; its retained scaffold is explicitly opt-in with `-PdesktopOnly=false` and requires SDK 36 when mobile work resumes.

The Linux target is an Ubuntu 24.04-based x86-64 desktop; see [Supported configurations](#supported-configurations) for what is tested and what reports unavailable. The [native iPhone plan and Mac setup](docs/implementation/ios-native.md) cover the approved design. The Xcode app is planned. The legacy Kotlin iOS scaffold is outside its build.

## Supported configurations

Stated 2026-11-21. "Tested" means run on a real machine; everything else is named as untested. The one tested machine is elementary OS 8.1 (Ubuntu 24.04 base), Pantheon on X11, kernel 6.17, Python 3.12, Flatpak Steam 1.0.0.87, Chrome 148. Details and evidence: [M6D-B5](docs/implementation/M6D-B5.md).

Minimum: x86-64, an Ubuntu 24.04-based distribution (the package depends on that release's library names), a graphical session. Focus additionally needs kernel 5.3+ and Python 3.9+ at `/usr/bin/python3`. Ubuntu 24.04 itself and other derivatives are expected to work and are untested.

| Capability | Works when | Otherwise | Status |
| --- | --- | --- | --- |
| Tasks, time, sync, inbox, files | Any graphical session | — | Tested on Pantheon/X11; Wayland and GNOME untested |
| Reminders | Linux: `notify-send`, `gdbus` and a notification service. macOS: `osascript`; shown under Script Editor, which must be allowed to notify (ADR-038) | "Notifications unavailable in this session"; tasks and time keep working | Tested on Pantheon/X11. macOS: covered by tests with a stand-in tool only, not run on a Mac |
| Keeping the device signed in | Linux: `secret-tool` and an unlocked Secret Service keyring. macOS: the login Keychain through `/usr/bin/security` (ADR-036) | The credential is not stored; never written to a plain file | Linux: present case tested; absent case covered by tests only. macOS: covered by tests with a stand-in tool only, not run on a Mac |
| Focus: close Steam | X11 session; Ultima running on the host; native or Flatpak Steam | "Steam protection unavailable", activation stays off | Flatpak Steam tested live; native Steam covered by fixture tests only |
| Focus: close Steam on Wayland | — | Unavailable | Not supported: no Wayland run exists yet |
| Focus: Snap Steam | — | Not detected, never closed | Not supported |
| Focus: block websites | Linux: GNOME or Pantheon. macOS: `networksetup` may change the automatic proxy configuration without a password (ADR-037). Both: no proxy already configured; a browser that follows the system proxy | "Unavailable", with the reason | Tested on Pantheon/X11 with Chrome; GNOME, Wayland and other browsers untested. macOS: covered by tests with a stand-in tool only, not run on a Mac |
| Ultima itself inside Flatpak or Snap | — | All focus protection unavailable | Not packaged that way |
| Open at login | Linux: installed from the deb package. macOS: started with `ultima.command` (a launch agent, ADR-038) | Checkbox disabled | Entry writing tested on both; a real login not yet run on either |
| Server on the LAN | Docker with Compose, see [operations](backend/OPERATIONS.md) | — | Rehearsed on one host; second machine not yet run |

**macOS (test only, not a supported platform):** `./gradlew :apps:desktop:macBundle` builds `kmp/apps/desktop/build/mac/ultima-mac-0.1.0.zip` on Linux, a bundle for Apple silicon and Intel Macs that needs Java 21 on the Mac; a real installer needs a Mac (`./gradlew :apps:desktop:packageDmg`). Tasks, time, sync, inbox, terminals, keeping the sign-in in the Keychain, focus for websites, reminder notifications and open at login are expected to work; closing applications for focus is Linux-only. The owner ran the bundle on a Mac on 2026-11-29 and reported it working; reminder notifications and open at login were added after that run and reported working the same day. Details of these runs were not recorded, and the installer has not been built.

Focus is a voluntary aid: the device owner can always stop Ultima, and a short moment between starting Steam and its close remains.

## Desktop

```sh
./gradlew :apps:desktop:run
./gradlew :shared:domain:jvmTest :shared:data:jvmTest :shared:presentation:jvmTest :shared:ui:jvmTest :platform:desktop:test :apps:desktop:jvmJar
```

### Install on Debian/Ubuntu-based Linux

```sh
./gradlew :apps:desktop:packageDeb
sudo apt install ./kmp/apps/desktop/build/compose/binaries/main/deb/ultima_0.1.0_amd64.deb
```

The package installs to `/opt/ultima`, adds **Ultima** to the desktop menu and brings its own Java runtime. Installing a newer package over an older one upgrades in place; `sudo apt remove ultima` uninstalls. Neither touches your workspaces in `~/.local/share/ultima` or any directory you opened. Optional tools are listed as recommended packages; without them the app reports the missing capability instead of failing: `python3` (closing Steam for focus), `libnotify-bin` and `libglib2.0-bin` (notifications, website blocking), `libsecret-tools` (keyring; otherwise credentials last for the session only). **Settings → Startup → Open Ultima at login** adds or removes a per-user autostart entry and is offered only in the installed app. See [packaging](docs/implementation/M6D-B1.md) for what has and has not been verified.

The desktop opens local SQLite without a server. Linux data is in `$XDG_DATA_HOME/ultima/ultima.db`, falling back to `~/.local/share/ultima/ultima.db`. `ULTIMA_DATA_DIR=/absolute/directory` selects an isolated workspace for testing; one desktop process may own each directory at a time. The Android scaffold retains private app storage but is outside current implementation/verification scope. Failed migrations preserve the database; recovery never silently resets it. Tasks support create/edit/details, four statuses, per-column ordering, search, area filters and a single-session last-change Undo. Hold a card’s Drag handle to move it; Actions provides Move to and Move up/down for touch and keyboard users. Desktop shows four columns at wide widths; phones use status tabs. Saved tasks and their ordering survive restart. Pending operations synchronize after explicit account pairing. Local workspace content is not credential storage.

## Time and reminders

Open a task's **Actions → Start timer**, or go to **Time** and enter a standalone activity. Pause/resume/stop are explicit; task status changes never stop time automatically. Completing the currently timed task offers a Stop/Keep tracking choice. The timer stays visible across Tasks, Time and Reminders. History and reminder lists load more records on demand; totals include all stored time.

Linux `/proc/uptime` and boot ID provide elapsed time that includes suspend. A restart within the same boot preserves exact continuity. Lost boot/clock continuity recovers a marked estimated interval. Clock jumps are surfaced; finalized segments and prior history are retained.

Use **Actions → Set reminder** to choose a local date/time and timezone. DST gaps resolve to the next valid instant and overlaps to the first occurrence, with a visible explanation before save. Cancel reminders from the Reminders screen.

**Reminders require Ultima to stay open or minimized.** Closing warns when a timer/pending reminder exists. On reopening, overdue reminders are reconciled. Submitted means handed to the desktop notification service; OS mute settings can still suppress an alert. Failed submissions are retryable. An interrupted submission is marked uncertain and requires explicit retry to avoid automatic duplicates.

Optional real-session transport check (submits one test alert):

```sh
ULTIMA_NATIVE_NOTIFICATION_TEST=true ./gradlew :platform:desktop:test
```

Normal CI skips that manual integration case.

## Backend

```sh
./gradlew -PbackendOnly=true :server:test :server:installDist
```

To run directly, provide `ULTIMA_DATABASE_URL` (JDBC PostgreSQL URL), `ULTIMA_DATABASE_USER`, and `ULTIMA_DATABASE_PASSWORD`, then run `./gradlew -PbackendOnly=true :server:run`. Host defaults to loopback; port defaults to 8080. Flyway applies forward migrations before listening. `/health` reports process health and protocol version, not continuous database readiness. Authenticated account, task, timer and reminder APIs are implemented; administrative pairing remains a local server command.

For local Docker development, set `ULTIMA_DATABASE_PASSWORD` in your shell or an ignored environment file, then:

```sh
docker compose -f backend/compose.yaml up --build
curl http://127.0.0.1:8080/health
```

The Docker build context is the repository root because the server uses shared contracts. Only the server distribution enters the runtime image, which runs as an unprivileged user. PostgreSQL has a named persistent volume and no published port. The backend port is bound to loopback for local development. Do not remove the database volume to upgrade.

`backend/compose.yaml` alone is a local development configuration. To serve other devices on your network, add the LAN profile `backend/compose.lan.yaml` (HTTPS with a pinned self-signed certificate) and follow the [server operator guide](backend/OPERATIONS.md) for setup, pairing, upgrade, backup and restore. Hosting on the internet is out of scope for that profile. File bytes persist in the separate `blob-data` volume. Configure the server URL explicitly in the desktop Server screen; use HTTPS outside literal loopback.

## Verification

`./release-checks.sh` runs every automated regression and security check locally (needs Java 21, Python 3 and Docker); see the [inventory](docs/implementation/M6D-B3.md). CI calls the same script: it builds the Linux desktop and independent backend and runs shared business/storage/presentation/UI tests, Linux adapter tests, backend HTTP tests and a backend image build. Android builds/lint are deferred. See `docs/implementation/M4-complete.md` for current verification and remaining release gates; earlier reports preserve historical milestone evidence. Headless Linux CI wraps the client checks with `xvfb-run -a`.

M4 is implemented and locally verified for desktop/backend: pairing, task sync/conflicts, active and paused timer continuity, overlap review, targeted reminders, workspace/logout isolation and explicit snapshot recovery. See [M4 completion and operating instructions](docs/implementation/M4-complete.md).

Desktop connection steps and current limitations: [M4 desktop task sync](docs/implementation/M4-desktop.md).

Timer continuity and current limits: [M4 timer increment](docs/implementation/M4-timers.md).

## Accounts, workspaces and recovery

Use the desktop toolbar to **Open workspace**, create a **New local workspace**, or **Log out**. Each directory has its own SQLite database and account binding. Switching stops the previous workspace's background jobs before closing it. Logout locks its application view until it is paired again; local records are retained. This view lock does not encrypt SQLite. The selected directory is remembered; `ULTIMA_DATA_DIR` overrides it on the next launch.

Create the first account on the server, using its configured database environment:

```sh
backend/build/install/server/bin/server bootstrap "Personal"
```

With the LAN profile the command also prints a connection link; for the first device, open **Devices**, paste it into **Connection link** and press **Connect**. Without a link (plain development server), choose **Advanced: enter details manually** and enter the server URL, the certificate fingerprint and the five-minute, one-use code. For every further device, choose **Add a device** on a connected device, **Copy link**, and paste it into **Connection link** on the new device: the link carries the address, fingerprint and code. Press **Connect** there, then **Allow** on the first device when it asks; the new device finishes by itself. The link works once, expires after five minutes and must be sent privately. Credentials use the Linux keyring or the macOS Keychain when available, or an explicitly selected session-only fallback.

If no paired device remains, read the account UUID on the locked desktop screen and run this local administrative command on the server:

```sh
backend/build/install/server/bin/server recover-pairing <account-UUID>
```

Use the resulting code to reconnect the original workspace to its original account. With Compose, run `docker compose -f backend/compose.yaml exec backend bin/server recover-pairing <account-UUID>`. Treat pairing codes as secrets; do not paste them in logs or tickets. No administrative bootstrap/recovery HTTP route exists.

Select a paired recipient when scheduling a reminder. Only that recipient submits the alert, while online peers see delivery state. Offline cancellation is best effort; the recipient must have Ultima open/minimized.

After restoring an older server database, select **Recover server snapshot** on the Server screen and confirm. Interrupted downloads resume with **Sync now**. Local drafts, raw timer evidence and reminder receipts survive; conflicting task versions remain available for explicit review. Never delete the local database to repair a cursor.

Developer code guides: [backend](backend/README.md) · [desktop](kmp/apps/desktop/README.md).

## Projects and Codex

Register a folder once from an Ultima terminal on the computer that owns it. This also works when typing into that terminal from an iPhone.

```sh
cd ~/IdeaProjects/UltimaApp
ultima initialize project
```

The current directory is the project root. Repeating the command keeps the original project ID. The host stores a private `projects.json` in the Ultima workspace. It does not write into the repository or upload its contents.

- **Desktop** — open **Projects** from the sidebar or terminal toolbar. Choose **This computer** or a connected computer. Enter an absolute local path for **Import** or **Create**, or use a folder name under `~/Projects`.
- **iPhone** — choose **Home → Projects** beside the verified computer, or **Remote → Projects**. Remote creation and import accept one folder name under the host's `~/Projects`. Register other paths from the terminal.
- **Start in Terminal** opens a shell in the registered directory. **New Codex chat** starts the installed CLI. **Continue latest** resumes the most recently updated saved chat. **Load chats** lists non-archived Codex threads whose working directory matches the registered folder exactly. Select one to resume by ID. Subfolders and separate Git worktrees have their own histories.

Use updated clients on both ends. Enable the three host permissions under **Settings → Privacy** described in the remote terminal section. Project discovery and launch use the same confirmed-device, password and lockout checks. Requests are spaced by at least five seconds. The host uses the local Codex installation and account. Sign in there first. Existing permissions to view a terminal alone do not authorize a new session.

Opening or refreshing Projects fetches names and branch labels from that computer through the encrypted connection. Other devices keep the last viewed names in memory. The host must be online to fetch chat titles or launch a session. Launches use project IDs and fixed argument lists. The host checks a requested chat against its project before resuming. An existing resumed session can reopen if the requester still has typing access. A manually started Codex process or a fresh chat whose ID is unknown to Ultima can still open twice.

## Terminals

**Encrypted sharing requires protocol 4.** Update the server and every participating desktop together. Older clients cannot use the new relay, and new clients refuse older relays. In **Devices**, confirm previously paired devices by comparing the number on both screens. If the numbers differ, stop. A changed key requires confirmation again. Keep TLS enabled. Terminal output, typing, emulator video and controls are encrypted between devices. The server sees device names, session labels, screen titles, sizes and traffic patterns. Synchronized data such as tasks and files remains readable by the server. Keep the relay private pending an independent [security review](docs/implementation/device-encryption.md).

**Start a terminal on another computer.** On the host, open **Settings → Privacy** and enable **Share new terminals with my devices** and **Also allow typing from my devices**. Set a remote-start password if desired, then enable **Let my devices start terminals on this computer**. On a confirmed device, choose **Terminals → New terminal on <name>**. The host must be connected and running Ultima. This grants an interactive shell with the host user's permissions. Turning the switch off prevents future starts. Stop sharing or close an existing tab separately. See [remote starts and lockout](docs/implementation/terminal-remote-start.md).

Use **Copy** for selected text and **Paste** when typing is allowed. Press F11 to toggle fullscreen with the terminal focused. On Mac, Control+Command+F also toggles fullscreen and Command with +, − or 0 controls zoom.

**Terminal workspace.** Use Ultima’s navigation to switch sections. **Sidebar** lists local and remote shells and detached screens. Choose **Detach** to work in a separate terminal window alongside Tasks or Inbox. **Dock** or closing that window brings the sessions back into Ultima. The layout is remembered locally. In compact windows, look under **•••** for Detach or Dock. The toolbar identifies the computer receiving input. Open **Apps** to share a local window or open a remote one. Open **Emulators** beside the shell. Choose **Device view** to give one or two emulators the full terminal area. **Split** restores the shell next to one device. Use **•••** for Copy and Paste, and for Apps and Files in compact windows.

**Start a saved Android emulator.** Install Android CLI and the Android SDK on the host. Check that `android emulator list --long` lists the saved virtual devices. In **Terminals → Emulators**, choose **Saved devices** (opens automatically when no screens are listed). Choose the host under **Run on**. **Start** opens an emulator window on that computer. **••• → Start headless** runs it without a host window. Ultima waits for Android CLI to report boot completion and selects the matching ADB display. Closing the pane leaves the emulator running. To stop a headless device on its host, use `android emulator stop <AVD_ID>`.

Remote starts require updated desktop clients and relay, and a confirmed device pair. On the host, in **Settings → Privacy → Emulator access**, enable showing emulators, then **Allow remote emulator starts** for this workspace session. This lets confirmed peers list and start existing virtual devices. Control is a separate choice. Turning off sharing also disables remote starts. Allow up to five minutes for a cold boot. Refresh the list before retrying after a connection loss.

**Use files in a remote terminal (Linux or Mac host).** On the computer that owns the files, open **Terminals → gear → Terminal file access**. Enter an existing absolute folder path, such as a project directory, and apply for this workspace session. To receive files or make changes, also enable **Allow uploads and file changes**. Turn off the grant in the same dialog. Hiding Terminals or leaving the workspace clears it. These controls cover the helper only. A person with shell access can still run commands with your OS permissions.

Open a fresh terminal on that host through Ultima from one trusted device with typing allowed. The helper requires Python 3 at `/usr/bin/python3` (on Mac, install the Command Line Tools if needed). Run `ultima files` for the approved folder or `ultima files .` inside it. Enter a number to browse or preview, `..` to go up, `[` and `]` for pages, and `q` to exit. The list shows up to 1,001 visible entries. Links and hidden entries are excluded. Use `ultima preview "file name"` for a text excerpt or a color PNG/JPEG thumbnail. Download other formats to view locally.

- Use `d 3` to send item 3, or run `ultima download "file name"` or `ultima send "file name"` in the shell. On your viewing device choose **Inbox → Save as**. Transfers use the existing server-readable Inbox storage with a 64 MiB limit per file. Terminal output uses the encrypted terminal connection.
- For the opposite direction, send a file to the host from your viewing device’s Inbox. In the remote browser enter `u` and choose the incoming file to save in the displayed folder. Press Enter to refresh.
- Use `n` to create a folder, `m 3` to rename or move item 3, or `x 3` to permanently delete a file or empty folder. Moves and deletions require typing `yes`. Existing destinations are refused.

**Browse desktop files on iPhone.** After enabling Terminal file access on the desktop, open a fresh writable shell from the verified computer in Ultima. From the terminal menu choose **Desktop files → Run ultima files**. Confirm only at an empty shell prompt. The iPhone displays the current page of the desktop helper. Tap a folder to open it or a file to preview it. **Done** returns to the terminal with the helper still running. **Quit file browser** exits the helper.

- Tap the download arrow and confirm. Open **Transfers** and refresh until the file appears, then select it to verify and save a copy in Files.
- To upload, select a file under **Transfers** and send it to the computer. Alternatively, share a single file or photo with **Ultima** from the iOS share sheet and choose a verified computer. Both routes deliver to Inbox. To place the file in an approved writable folder, open that folder and choose **Receive upload here** once the desktop has synced.
- Inbox files are limited to 64 MiB. The server can read them and retains them for up to seven days. The Share extension uses the app’s Keychain access group to verify the existing pairing.

**Remote sessions on iPhone.** Home → Recent sessions lists open terminal tabs and the latest app shortcut in memory. Swipe to remove one or clear the list. Disconnect (power icon) leaves Remote on this iPhone while desktop processes and other viewers continue. Back returns to the share list. Use End session only to close a desktop shell. After switching apps or locking the phone, exit full screen if needed and tap Enable control again to resume app input. Use Disconnect all on the desktop to stop sharing with every viewer.

**Tasks on iPhone.** Paired devices share the desktop board. Use + to add a task, tap its title to edit, or use the row menu to change status. Edit reorders rows within a column. Home shows up to three upcoming tasks. Pull down to refresh. Offline edits are saved under this enrollment and retried on reconnect. If the desktop changed the same task, resolve the conflict by keeping a new copy or discarding the local edit. The unpaired demo is temporary.

**Time and reminders on iPhone.** Choose Start timer from a task menu. Pause or stop locally, including offline. Reconnect to sync the interval, resume or finish paused sessions, or explicitly continue a running desktop session on iPhone. The server confirms ownership before a handoff starts timing locally. Review overlapping or estimated intervals on the desktop. Add reminder schedules a notification for this iPhone when enabled. Open Tasks to sync desktop reminders, review due times or cancel a reminder. Up to 60 upcoming alerts are scheduled locally. New remote reminders and cancellations need a sync before they take effect.

**Notifications on iPhone.** Open Home → bell → Enable notifications, then use Send test notification. Choose alerts for verified desktop availability, incoming files and in-app transfers, or watched commands. The first successful desktop and Inbox checks set a silent baseline. Background checks depend on iOS scheduling and can be delayed. These are local notifications without server push.

In a writable terminal, switch to **Draft command**, type one line and choose **Run & notify** from the keyboard menu. Confirm only at an empty prompt matching your shell (PowerShell or a POSIX shell with `sh`). The command runs in a separate scope and prints a completion marker. Keep the viewer open to receive the result. **Stop watching** leaves the command running. Normal Enter does not track completion.

**Share a Mac application with a PC (macOS 14 or newer).** Install the Xcode Command Line Tools on the Mac (`xcode-select --install` if missing). Ultima compiles its bundled window helper with the local Mac SDK on first use and caches it in `~/Library/Caches/Ultima/WindowHelper`. The first run may require local approval. In System Settings → Privacy & Security, grant Screen & System Audio Recording (Screen Recording on some versions) to the app macOS identifies. Grant Accessibility only for control. Restart Ultima if macOS asks.

1. On the Mac choose **Terminals → Apps → Share app window…**. Select a visible window, optionally enable **Allow clicks and typing while frontmost**, then choose **Share window**. If an app is running without a visible window, select its **Show…** entry and choose **Show app** to bring it forward. This only refreshes the picker. Choose the exact window separately. If needed, restore it from the Dock and click **Refresh**. All confirmed devices can watch, and all can send input when control is enabled. Tabs, chats and other content within the window are visible.
2. On the PC go to **Terminals** and click **Open [app] · [Mac name]**. Control supports clicks, drags, scrolling, printable ASCII, arrows, Enter, Backspace and Escape. Keep the chosen window frontmost for control. If another window takes focus, input pauses. Some applications may ignore synthetic input. Closing, minimizing or resizing the window can end the share. Select it again to resume.
3. For remote launch, first approve **Terminals → gear → Terminal app access** on the Mac. From an Ultima Mac shell on the PC use `ultima apps`, then `ultima open telegram`, `ultima open chrome`, `ultima open chromium` or `ultima open studio`. This opens the installed app and selects its frontmost visible window. Use `ultima stop` for terminal-launched sharing or **Stop sharing** on the Mac. Finder and other visible applications can be selected locally in the Mac picker.

**Launch an app from a remote PC shell (Linux X11 host).** On the PC, go to **Terminals → gear → Terminal app access**. Choose **View** or **Control** for each permitted app and apply for this workspace session. Everything starts off. The permission covers commands from any shell in this workspace. The launcher uses a local Unix socket in a private temporary directory. No additional network service is required.

On the Mac, open a PC terminal in Ultima and run `ultima apps` to see access levels. Use `ultima open telegram`, `ultima open chrome`, `ultima open chromium` or `ultima open studio`. The topmost matching window is shared. If none exists the PC tries the configured desktop executable. The PC may bring the app forward for control. All confirmed devices can watch and, when allowed, control the shared window. Click the app button on the receiving device. Run `ultima stop` before switching apps. This ends the terminal-launched share and leaves the program running. Changing its permission also stops that share. Hiding Terminals or leaving the workspace clears the grants.

**Share an application window (Linux X11 host).** On the PC, choose **Terminals → Apps → Share app window…**. Open Telegram Desktop, Chrome, Chromium or Android Studio, refresh the list, select a running window and confirm. The optional launch buttons appear for recognized local installations. You can also launch an app from your existing PC shell. Launching does not grant access.

On a confirmed device, use **Terminals → Open Telegram · PC** (or the matching app and device), or use **Screens** for the split pane. The existing encrypted screen relay carries one app window and up to one emulator at a time. While an app is shared it takes priority over a second emulator. All confirmed devices on this account may watch. Only the app name is advertised, but the picture includes everything shown inside that window as tabs or chats change. Separate dialogs, audio, clipboard and system shortcuts are outside this feature. View-only is the default. Optional X11 pointer, scrolling and keyboard events go directly to the chosen window. For Russian text, add a Russian keyboard layout on the sharing computer. Ultima checks the configured layouts without changing the active one. Characters missing from those layouts may be skipped, and some apps ignore synthetic keys.

Stop sharing from the picker or Ultima, or close or minimize the source window. Closing the viewer alone stops its video but leaves the offer available. Shares are session-only. The source requires an X11 compositor with XComposite, system Python 3, PyGObject, GTK 3, Wnck 3 and GStreamer with appsrc, appsink and x264enc. No source-side packages are required on the Mac.

For large emulator windows, enable **Terminals → gear → Adaptive 1080p** for this session. The default is 720 pixels on the shorter side. Higher resolution can reduce frame rate. Remote HD requires updated apps and relay.

Open **Terminals** and choose **New terminal** to start your login shell in your home directory inside Ultima; up to six can be open, one shown at a time, and each keeps its scrollback and screen while you look at another tab or another screen. Use the gear at the top of **Terminals** to adjust font size or reset to 14 pt. This affects only the viewing device. New shells advertise true color and do not inherit the launcher’s `NO_COLOR` flag. With the keyboard in a terminal, Ctrl+Shift+T opens a new one, Ctrl+Shift+W closes it, Ctrl+Shift+Right and Left move between tabs, and Ctrl+Plus, Ctrl+Minus and Ctrl+0 change the text size, which is remembered on this device. A tab shows the title its shell sets; click a tab twice to give it your own name, and clear the name to return to the shell title. They are private until you press the share button (**Show … on my devices**) next to the tabs for a terminal, which shares it view-only with the other devices paired to your account through your server, including devices you pair later (**Settings → Privacy → Share new terminals with my devices** does this for every new terminal; it is off unless you switch it on); output is sent encrypted only while a confirmed device watches. On the other device, open **Terminals**: the shared terminal appears as a tab named after the sharing device and starts view-only unless the source allows typing. Both devices must be connected to the server; when the connection is lost the screen says so, offers **Reconnect**, keeps the watched terminal on screen and continues by itself when the connection returns. The viewer shows the same number of columns and rows as the sharing device and automatically fits text between 11 and 22 pt at normal zoom as the emulator pane opens or closes. Use Ctrl+Plus to enlarge the text and scroll, or Ctrl+0 to fit again. The viewer starts from a clean copy of the current screen, and when output is faster than the connection it skips ahead to the current screen instead of replaying a backlog. Nothing is written to disk. Terminals and the programs running in them close when you close a terminal, switch or log out of the workspace, or close Ultima. While a menu or dialog is open the terminal is replaced by a notice and keeps running. Tested on X11 only. See [local terminals](docs/implementation/terminals-local.md).

## Focus (M5)

Open **Focus**, choose task/time release conditions and ANY/ALL, then **Save focus settings**. On a supported X11 configuration with native or Flatpak Steam and `/usr/bin/python3` pidfd support, **Activate focus** asks for consent before closing Steam. While the rule is unfinished, Ultima closes Steam and closes it again whenever it is started; activation is refused while a game started from Steam is running, and Steam is never closed under a running game (it is closed when the game ends). This is voluntary and best effort, not launch prevention: a short moment between start and close remains, and Snap is not covered. Unsupported configurations keep activation unavailable.

Release, override, disable, normal close and workspace switch stop the closing; nothing is reopened automatically. No process is left suspended, so an Ultima crash needs no recovery (a launcher paused by an older build is resumed when the workspace opens). Policies are currently local to this device; task completion on another desktop takes effect after sync. See [M5 behavior, evidence and remaining work](docs/implementation/M5.md).

In **Focus → Shared focus rules**, use **Publish saved focus rule** to send settings to your paired account. After sync, another desktop can **Review shared rule → Import disabled rule**, then activate separately if supported. Source updates never automatically change its active local rule. See [M5 sharing](docs/implementation/M5-sharing.md) for ownership, retry and restore behavior. Update backend and desktop together for this feature.

Focus also shows **Recent synced focus activity** from paired desktops. History reports saves, activation, overrides, each time focus closed Steam and other explicit changes; it never changes another desktop's active rule. If reporting was rejected by an older backend, update it, select **Retry activity uploads**, then sync. Existing local focus history joins the account after workspace linking. See [M5 activity synchronization](docs/implementation/M5-audit.md).

Focus capability and native/Flatpak Steam discovery refresh periodically. After installing or repairing a dependency, **Retry focus services** forces a fresh check without activating focus. Recovery records exist only for launchers paused by an older build; if resuming one fails, restore the dependency and retry/reopen the workspace. See [M5 native reliability](docs/implementation/M5-native-reliability.md).

**Twitch (website)** and **YouTube (website)** can be selected under Distractions next to Steam, and **Website to block** adds your own domains (the domain and all its subdomains, at most 50 distractions per rule). While the rule is unfinished, Ultima points your desktop proxy setting at a script that blocks those domains and restores the setting on release. This needs no root, works in browsers that follow the system proxy setting on GNOME or Pantheon, and is unavailable if you already use a proxy. If Ultima is killed the block stays until Ultima is opened again, or until you set the system network proxy to None. See [website blocking](docs/implementation/focus-websites.md).

Focus task selection supports search and a selected-only view; filtering keeps hidden selections. See [M5 acceptance](docs/implementation/M5-acceptance.md) for what was verified live and what was accepted on tests.

Flatpak Steam launcher discovery and host-side closing are implemented. The close method was chosen on the real Flatpak client and the owner accepted M5 on 2026-11-21; some release paths were accepted on automated tests without a live run. See [close-and-keep-closed](docs/implementation/M5-close.md) and [Flatpak Steam support](docs/implementation/M5-flatpak.md).

### Shared text inbox (M6 first increment)

Update/restart both backend and desktop to use the new inbox endpoints and additive migrations. Pair two desktop workspaces with the same backend/account. Open **Inbox → Refresh inbox**, explicitly choose the other device, enter text and choose **Queue text**. Automatic sync sends queued text; **Refresh inbox** receives it immediately on the other desktop. Select received text to copy; nothing reads or replaces the clipboard automatically.

Queued text survives restart; session-only credentials still require re-pairing after restart. **Sent to server** confirms acceptance, not recipient receipt/read. Send at most 16 KiB UTF-8; server delivery expires after seven days, with up to 1,000 live messages/account. Local queued/failed sends are limited to 100. Cancel/retry applies to unsent local work; accepted sends cannot be retracted here. Received text remains in the local workspace. Account grants and durable delivery receipts are implemented; see the completed M6 flow below. See [M6 text delivery](docs/implementation/M6-text.md).

### Desktop file transfers (M6)

Update/restart backend and desktop. In **Inbox**, refresh available devices, choose a recipient above, then **Choose file to send**. Ultima queues a private snapshot, so later edits to the original do not change the upload. The recipient chooses **Save as…** and a new destination name. Files are verified before publication; existing files are never replaced or opened automatically.

Progress survives workspace/app restarts and reconnects. **Retry transfer** retries failures; **Cancel transfer** stops unfinished work. **Revoke file** blocks future server downloads after confirmation, but cannot retract copies already downloaded. Server acceptance does not confirm the recipient saved a copy. Files are limited to 64 MiB; the private local cache holds at most 8 retained transfers / 256 MiB per account, alongside the server quota. Expiry is seven days. Interrupted source preparation requires choosing the source again. Keep the workspace directory, including its private cache, together when moving it. See [desktop implementation and checks](docs/implementation/M6-desktop-files.md) and [backend protocol](docs/implementation/M6-files.md).

Native backend runs store bytes under `ULTIMA_BLOB_DIRECTORY`, defaulting to `data/blobs` relative to their working directory. Use a private directory outside the source tree for deployment. Compose now includes a separate `blob-data` volume; this source update does not migrate or restart a running deployment. Back up PostgreSQL and the entire blob directory together while writes are quiesced. Rebuilding/restarting the backend is required to expose the file endpoints.

The backend now runs inbox cleanup at startup and in bounded minute batches even while clients are offline. Expired text and cancelled/expired file bytes are removed; failed deletion retains quota until retry succeeds. Terminal metadata remains to prevent retry resurrection. Restart the updated backend to activate this behavior. See [M6 cleanup](docs/implementation/M6-cleanup.md).

### File save receipts (M6)

After the recipient explicitly saves a file and its checksum is verified, the desktop queues a durable save receipt. It retries after reconnect/restart without downloading or opening the saved file again. The sender sees **Recipient reports saved and verified** after synchronization; **No save receipt yet** does not prove non-delivery. A receipt is a device report, not evidence the file was read or remains on disk. **Refresh files** requests an immediate receipt refresh; normal pending-source polling uses minute backoff.

Update/restart backend and desktop to apply additive PostgreSQL V9 and SQLite schema 15. Receipt synchronization failures never undo a successful local Save. Receipts can arrive after delivery expiry or sender cancellation for copies saved earlier. The completed M6 flow below also includes text receipt acknowledgments and account grants. [Implementation and verification](docs/implementation/M6-receipts.md).

### M6: share a file with another account

Restart the updated backend and desktop to apply PostgreSQL V10 and SQLite schema 16. Both users must have paired accounts on the **same backend**.

1. Recipient: open **Inbox → Receive from another user → Create receive code**, then share that one-use code with the intended sender. It expires in ten minutes.
2. Sender: choose **Choose file to share**. After upload, select it in **Choose uploaded sharing source**, paste the recipient's code and choose **Grant account access**.
3. Recipient: refresh files and choose **Save as…** on the offered file. Any active paired device in that recipient account can save a copy; bytes resume and verify through the existing file engine.
4. Sender: **Revoke account access** requires confirmation. Offline revocations persist and take effect when the server confirms. Already downloaded copies remain available to their owner.

Text now distinguishes server acceptance from **Recipient device reports received**. That receipt follows local persistence and survives retries/restarts; it does not mean the message was read. **Refresh inbox** requests receipt refresh as well. Shared-file save reports are retained per recipient device. One-use code retries cannot recreate a revoked grant; use a new upload for a new delivery.

After building the backend distribution, `python3 backend/scripts/test-restore.py` rehearses matching database/blob backup and restore using temporary processes, credentials, databases and payloads only. See [M6 completion and verification](docs/implementation/M6-complete.md). M5 real-Steam testing is next; physical/native-platform acceptance remains a readiness check.
