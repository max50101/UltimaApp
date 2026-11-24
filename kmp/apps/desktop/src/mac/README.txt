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
files, terminals and terminal sharing.
What does not: focus blocking, reminder notifications, saving the sign-in in
the keychain (choose "this session only" when pairing; you pair again after a
restart), and open at login. These are Linux-only and show as unavailable.

Third-party software and its licences are listed in licenses/THIRD-PARTY-NOTICES.txt.

This bundle has not been run on a Mac by its author.
