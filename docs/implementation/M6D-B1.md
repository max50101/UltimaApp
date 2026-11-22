# M6D step B1 — desktop packaging and startup

2026-11-21. Implements B1 of [remaining-plan.md](remaining-plan.md). **The package builds and the packaged app starts, but the B1 exit is not met: a real install, menu launch, upgrade and uninstall need root and were not run.**

## Format decision

The plan left “deb and/or AppImage” to be decided at entry. The owner asked to start packaging without naming a format, so **deb** was chosen: the development PC and the measured Steam setup are Ubuntu-based, and a deb gives a menu entry, upgrade in place and clean removal through the system package manager. AppImage is not built; adding it later is a second target format in the same block, but it would need its own answer for the menu entry and for open at login.

## What was added

- **Package:** `./gradlew :apps:desktop:packageDeb` produces `ultima_<version>_amd64.deb` (about 92 MB, 240 MB installed). It installs to `/opt/ultima` with its own Java runtime, so no system Java is needed. The menu entry is named Ultima, category Office.
- **Runtime requirements:** the system libraries the bundled runtime needs are hard dependencies, computed by the packaging tool. The tools the app calls are optional at run time, so they are declared as `Recommends`: `python3`, `libnotify-bin`, `libglib2.0-bin`, `libsecret-tools`. The packaging tool cannot express `Recommends`, so a small Gradle task amends the control file after packaging.
- **Icon:** used for the package, the menu entry and now the application window.
- **Open at login:** **Settings → Startup → Open Ultima at login**. Ticking it writes `~/.config/autostart/ultima.desktop` pointing at the installed launcher; unticking removes it. Nothing is written until the user ticks it. The option is disabled when the app was not started by the installed launcher (for example from Gradle), because there is no stable command to start.
- **CI:** the clients job also builds the package.

## Verified

| Check | Result |
| --- | --- |
| Package metadata | Name `ultima`, version, description, dependencies and the four recommended packages present. |
| Package contents | Only `/opt/ultima/**`; files owned by root; launcher executable. |
| Install and removal scripts | Only register and unregister the menu entry. They do not touch the home directory, so upgrade and removal leave workspaces alone. |
| Desktop entry | Name, command, icon and category correct. |
| Packaged app from an extracted copy | Started with the bundled runtime (Java 21), opened a new workspace in a temporary data directory, and reported the launcher path that open at login relies on. Stopped afterwards; temporary files removed. |
| Tests | Open-at-login adapter tests plus the presentation, platform, UI and desktop app suites pass. |

## Not verified

- `sudo apt install`, launch from the desktop menu, upgrade over a previous install, `sudo apt remove`, and the same on a clean user account. These need root.
- Opening an **existing** workspace with the packaged app (only a new temporary one was opened).
- Open at login end to end: ticking the box in the installed app, logging out and in.
- Any distribution other than the development PC's Ubuntu 24.04 base. The dependency names (for example `libasound2t64`) are those of this base; an older base will name some differently, which is B5 material.
- An upgrade needs two versions; every build is `0.1.0` today. The version comes from the Gradle project version.

## Owner steps to close B1

```sh
./gradlew :apps:desktop:packageDeb
sudo apt install ./kmp/apps/desktop/build/compose/binaries/main/deb/ultima_0.1.0_amd64.deb
```

Start Ultima from the desktop menu, open your workspace, tick **Open Ultima at login** and check after the next login. Then `sudo apt install` a rebuilt package over it, and finally `sudo apt remove ultima`; your workspace directory must be unchanged each time.

## Notes

- The package maintainer field reads “Unknown”: no contact address was put into the build file. Set `debMaintainer` when there is one to publish.
- The whole Java runtime is bundled rather than a trimmed module list. A missing module only fails at run time (TLS with elliptic-curve certificates, database driver, HTTP client), and the size cost was judged acceptable.

## New files

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| `kmp/apps/desktop/src/jvmMain/resources/ultima.png` | 16741 | Application icon for the package, the menu entry and the window. A generated placeholder (blue rounded square with a white U); replace it with final artwork at the same path. |
| `kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/LoginStartup.kt` | 336 | Port and state for the open-at-login setting. |
| `kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxLoginStartup.kt` | 2187 | XDG autostart adapter: writes or removes the user's `ultima.desktop` entry on request; available only when started by the installed launcher. |
| `kmp/platform/desktop/src/test/kotlin/app/ultima/platform/desktop/LoginStartupTest.kt` | 1853 | Tests for writing and removing the entry and for the unavailable cases. |
| `docs/implementation/M6D-B1.md` | — | This report. |
