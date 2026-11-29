Ultima for macOS, test bundle
=============================

This is not an installer. It is the Ultima desktop application with the macOS
graphics runtime, for Apple silicon and Intel Macs. It needs Java 21 or newer.

1. Install Java 21 if "java -version" does not show 21 or newer:
     brew install --cask temurin@21
2. Unpack the zip anywhere, for example your home folder.
3. If macOS refuses to run downloaded files, clear the download mark once:
     xattr -dr com.apple.quarantine ultima-mac
4. Start it: double-click ultima.command, or run ./ultima.command in Terminal.

Data is stored in ~/.local/share/ultima.

What works on macOS: tasks, time tracking, pairing and sync, shared inbox and
files, terminals and terminal sharing. The sign-in is kept in your login
Keychain (item "Ultima"), so the Mac is connected again after a restart; macOS
may ask you to unlock the Keychain. If the Keychain cannot be used, choose
"this session only" when pairing.
Focus on a Mac blocks websites only (Twitch, YouTube, your own domains), in
browsers that follow the system proxy setting. Ultima switches on "Automatic
proxy configuration" for your network connections while a rule blocks and
switches it off on release. It does this only when no proxy is configured, and
never asks for a password: if macOS refuses, Focus shows "unavailable". The
setting belongs to the Mac, so other users of this Mac get the same block. If
Ultima is closed while blocking, the block stays until Ultima is opened again;
to remove it by hand: System Settings, Network, the connection's Details,
Proxies, Automatic proxy configuration off.
Reminders appear as macOS notifications. macOS lists them under "Script
Editor": if none appear, open Script Editor once, then allow it under System
Settings, Notifications.
Settings, Startup, "Open Ultima at login" starts Ultima when you log in. It
adds the file ~/Library/LaunchAgents/app.ultima.desktop.plist and removes it
when you switch it off. It is not offered while this folder is in Downloads,
Documents or Desktop: macOS would not start it from there. If you move this
folder, switch it on again.
What does not: closing applications for focus. It is Linux-only.

Third-party software and its licences are listed in licenses/THIRD-PARTY-NOTICES.txt.

This bundle has not been run on a Mac by its author.
