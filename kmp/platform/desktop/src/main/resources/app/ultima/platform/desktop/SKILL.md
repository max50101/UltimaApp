---
name: ultima-results
description: Publish requested screenshots and files to Ultima Results from an Ultima terminal or from a registered project in any local terminal, including when Ultima is closed.
---

Use the computer where the files were created. Work from the requested project's folder or a subfolder. Never publish secrets, credentials or unrelated files. Review screenshots for sensitive content and use exact filenames without globs.

1. If the user pasted a session-specific instruction from Copy for Codex, use its exact publish-session command for this request. If it fails, stop and report the problem. Do not silently switch destinations.
2. Otherwise check the destination with `ultima status`. If the command is missing, try `~/.local/bin/ultima status`. A terminal destination belongs to the current Ultima session. A project destination uses the nearest registered project and works with Ultima closed. If the terminal environment is missing, stale or belongs to another project, use `~/.local/bin/ultima status` and confirm the project matches before using that executable. Do not guess a Results directory.
3. Save requested artifacts locally with descriptive names. For Android screenshots, select the intended device before capture. Run the same executable that reported the intended destination, for example `ultima publish "01-login.png" "02-settings.png"`. Check the exit status and reported filenames. If the sandbox requires approval to write Results, request it for this specific publication.
4. Report the names, count and destination. Project publications appear in Projects → Results when the host is running and connected. If publication fails, retain the originals and explain where they are. Never send them through Inbox as a fallback.
