# Desktop header redesign

2026-11-19. Replaced the separate workspace toolbar and oversized idle-timer strip with one compact header beside the full-height sidebar. Workspace commands are grouped in a labelled dropdown; idle time has a short status and Track time action. Active timers retain elapsed/status, pause/resume, stop, history and continuity warnings. Narrow widths stack controls instead of clipping them; long workspace names truncate visually while their accessible name remains complete.

The desktop root still owns directory selection, switching, logout and all confirmations. WorkspaceMenu owns only menu expansion; the shared workspace accepts a composable action slot. Loading/locked workspaces retain access to workspace commands. No repository, persistence, server, native title-bar or dependency changes were made.

## Verification and review

`bash gradlew :shared:ui:jvmTest :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false`

31 UI tests passed and the desktop JAR built. New checks cover idle navigation, grouped workspace actions, logout visibility, menu dismissal, active pause/stop dispatch, keyboard menu activation and narrow layout at 160% text sizing. Existing cross-screen timer and continuity-warning tests pass. An initial new-test Kotlin generic type-inference error was corrected before the successful run. Existing ScrollableTabRow deprecation remains unchanged.

Rendered previews were visually inspected at 1440px and 480px widths. Generated build artifacts: `kmp/shared/ui/build/reports/workspace-header.png` and `workspace-header-narrow.png`. These show Compose content; the native window decoration remains OS-managed. Restart the running desktop app to load the updated code. Physical screen-reader validation was not performed.

Reviewed the source against a pre-edit snapshot (no usable Git repository), callback ownership, locked/loading access, confirmation preservation, active-state controls, wrapping and semantics. No unrelated code, sensitive logging or new dependency was introduced.

## New files

Paths are repository-relative; sizes are bytes.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceMenu.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceMenu.kt) | 2549 | Workspace command dropdown with accessible naming; dispatches root-owned actions. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/WorkspaceHeaderTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/WorkspaceHeaderTest.kt) | 4871 | Header action, keyboard, responsive-layout checks and rendered previews. |
| [docs/implementation/desktop-header.md](../../docs/implementation/desktop-header.md) | 2881 | Delivered design, validation, limits and exact new-file inventory. |
