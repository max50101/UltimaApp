---
name: ultima-results
description: Publish test screenshots and requested output files to the Results gallery of the current Ultima terminal. Use when someone asks to see or download test artifacts in Ultima.
---

Check that ULTIMA_OUTPUT_DIR names an existing directory and that the task is running in an Ultima terminal. Otherwise keep files local and explain where they were saved.

For requested screenshots, save each finished PNG or JPEG with a short descriptive name in the session directory, for example `adb exec-out screencap -p > "$ULTIMA_OUTPUT_DIR/01-login.png"`. Select the correct test device before capturing. Prefer unique file names for repeated runs.

For files already created elsewhere, run `ultima publish "path/to/01-login.png" "path/to/02-settings.png"`. Check the exit status. Publish only files the user requested. Never publish secrets, credentials or unrelated files. Avoid broad globs and remove sensitive information before publishing. Project outputs remain on this host and can be retrieved by authorized project viewers.

Report the names and count in Results. If publishing fails, keep the originals and explain the issue. Do not send through Inbox as a fallback.
