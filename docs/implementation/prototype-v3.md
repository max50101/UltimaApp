# Prototype v3 — native desktop implementation

Implemented 2026-11-21 from the owner's `docs/design/prototype.html` reference. The HTML remains a design reference; the desktop remains a native Compose application.

## Changes

The application now follows the prototype's light gradient sidebar, small colored navigation icons, white selected rows, workspace card/menu, breadcrumb header, blue accent, softer panels, compact typography, area tags/status dots and rounded task cards. Task counts, completion progress, connection/account labels and the running-task indicator use current application state. The bottom timer dock stays visible across routes and reserves layout space rather than covering keyboard or scroll targets. Existing pause/resume/stop/history actions remain functional.

Today and Settings are real presentation routes. Today summarizes existing tasks, pending reminders, recent recorded sessions and the current timer; its completion, Track and navigation controls use existing intents. Settings exposes real notification/connection status and existing reminder/device/focus management routes. The initial destination remains Tasks. The workspace menu stays accessible in the sidebar on wide windows and the header on narrow windows.

Tasks preserve completion checkboxes, drag-and-drop, lazy columns, keyboard/menu Move controls, edit, Undo, timer and reminder actions. Focus uses the prototype's two-column rule/status presentation while retaining actual enforcement capability, fixed membership, explicit activation/override confirmation and service errors. Devices retain the existing server/pairing/conflict/recovery controls. Time uses a two-column panel layout and an accessible chart of actual recent completed local sessions. It is labelled as session durations, not fabricated daily/weekly/confirmed data.

Inbox defaults to transfer/text history with a Send something control opening its send/share forms. Refresh, explicit Save, retry, cancellation, account grants and confirmed revocation remain available; presenter-owned drafts and persistent queues are unchanged. Shared controls, pairing forms and dialogs use the same native button styling. Root desktop dialogs/loading states receive the application theme too.

No prototype sample account/profile, fake connected phones, fixed totals, public sharing shortcut, reset-demo action or unsupported startup/theme toggle was added. Timer handoff remains available through the existing account-time controls; no inert Move to device button was introduced. Existing reminders remain directly navigable alongside the prototype destinations. Smaller windows retain the native app's accessible status tabs and wrapped navigation rather than introducing a new mobile implementation.

## Boundaries

Affected modules: shared UI, presentation's route enum and the desktop theme composition root. Backend, domain persistence, SQL migrations, transfer authorization, credentials, focus/process control and session lifetimes were not changed. No new module, runtime library, web view, network font or raster asset is required. Fonts use native sans-serif fallback; platform text metrics can differ from the browser prototype.

WorkspaceTheme centralizes palette/type/shape tokens and native primary/outlined button wrappers. WorkspaceIcons contains decorative code-native stroke icons beside labelled controls. WorkspaceOverviewScreens owns the two new state-driven views. Existing view/presenter/domain boundaries are retained. The source prototype remains unchanged.

## Verification

```sh
bash gradlew :apps:desktop:jvmJar :shared:ui:jvmTest :apps:desktop:jvmTest :shared:presentation:jvmTest --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
```

Passed: **40 shared UI + 6 desktop + 16 presentation = 62 tests**, zero failures/errors/skips. Desktop JAR built. Checks cover task drag cancellation/drop/reorder alternatives, large lazy boards, completion prompts, timer controls across navigation, locked workspace privacy, pairing/recovery/revocation confirmations, focus consent/task selection, Inbox send/save/revoke controls, workspace actions, and narrow/large-text layouts. New fixtures exercise Today/Settings navigation and the bottom dock's placement. The previous combined timer-label assertion was updated to target the dock's separate elapsed display; Inbox tests now explicitly open the composer.

Visual fixtures were rendered and inspected:

- `kmp/shared/ui/build/reports/prototype-tasks.png`
- `kmp/shared/ui/build/reports/prototype-today.png`
- `kmp/shared/ui/build/reports/prototype-settings.png`
- `kmp/shared/ui/build/reports/prototype-narrow.png`
- `kmp/shared/ui/build/reports/screens-time.png`
- `kmp/shared/ui/build/reports/screens-focus.png`

Compared desktop layout with the supplied `docs/design/apple-desktop.png` and the HTML's tokens/layout rules. Fixtures include actual-state test data only; production screens have no sample seed data. The UI/UX skill's compact-control semantics, keyboard focus and unobscured-focus guidance informed the implementation. Existing ScrollableTabRow deprecation remains.

Backend/database/Docker suites were not repeated for this presentation-only change. Native hardware, screen-reader matrix, hosted CI and a pixel-identical browser/native font match are not claimed. No user's workspace, server deployment or Steam state was modified, and M5 enforcement testing was not started.

## Review

Git metadata is unavailable. Reviewed the source changes against pre-edit snapshots and inspected new files directly, checking scope, route dispatch, button intent retention, locked-state guards, timer/dock placement, form state, data-vs-preview labels and lack of new dependencies or secrets. Final visual review remains available to the owner after restarting desktop.

Exact new-file sizes and responsibilities: [inventory](prototype-v3-inventory.md).
