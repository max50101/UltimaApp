# Ultima — Apple-inspired workspace v3

Status: redesigned HTML concept ready for owner review, 2026-11-21. Visual approval remains pending; the approved product architecture is unchanged.

## Open the design

- [Interactive HTML prototype](prototype.html): open directly in a browser. Self-contained; no install, server, external font or network dependency.
- [Desktop preview](apple-desktop.png).
- [Phone preview](apple-mobile.png).
- Added 2026-11-21: [Terminals, desktop](terminals-desktop.png), [Terminals, phone](terminals-mobile.png), [Settings → Features, desktop](settings-features-desktop.png).
- [Delivery roadmap](../../.ai/context/ROADMAP.md).

The owner requested a new Apple-inspired direction after rejecting the previous appearance. This revision updates the established HTML review artifact. The production Compose application has since been implemented and is not changed by this design pass. The original [Figma concept](https://www.figma.com/design/zxboFVLx1UkhhwSNICMoAt) and the earlier task-board.png, desktop-overview.png and mobile-overview.png represent previous revisions, not v3.

## Direction

A light, softly tinted sidebar replaces the dark navigation. Distinct colored icon tiles and a raised selected navigation button make destinations easy to scan. System typography, restrained blue actions, subtle borders, translucent utility surfaces and rounded grouped panels borrow from Apple desktop and phone interface conventions without simulating macOS window controls on Linux.

The status board remains the primary screen. Twelve sample tasks stay organized into To do, In progress, Review and Done. A compact summary shows outstanding tasks, work in progress and completion. Cards retain notes, area, planned-day sample, estimate and running timer state. The floating timer remains available across screens.

## Screens and interactions

| Screen | Responsibility |
|---|---|
| Today | Current session, upcoming tasks, daily schedule, focus setup and links to devices/settings |
| Tasks | Four status columns, completion summary, search/area filter, draggable cards, add/edit and Undo |
| Time | Confirmed totals, illustrative weekly chart, current timer, history and overlap review explanation |
| Focus | Rule name, applications/tasks, ANY/ALL condition, release time and device setup status |
| Shared inbox | Sample text/files, explicit recipient selection, in-memory send queue and transfer explanations |
| Terminals | Planned feature (ADR-026). Up to six sample sessions started inside Ultima, a per-session “Show on my devices” switch, enlarge/close, a viewer preview of what a paired desktop sees, and view-only/privacy explanations |
| Devices | Sample device inventory, capabilities, personal-server explanation and pairing flow preview |
| Settings | macOS System Settings layout: searchable section list (General, Features, Notifications, Appearance, Privacy, Design playground) beside grouped rows with switches. Features decides which destinations appear in the menu |

Task creation/editing, cross-column dragging, within-column ordering, Undo, search and area filtering remain interactive. Task details provide a Move to selector as a keyboard/touch alternative to dragging. The timer pauses/resumes; Today can start a task session. Focus rules can be edited and sample notes composed. Inbox navigation counts now reflect newly queued sample notes.

Phones use five bottom destinations and a status selector rather than four narrow columns. Terminals, Devices and Settings remain accessible through Today, and a gear button in the phone header always opens Settings. Selection is exposed through aria-current and aria-pressed. Native buttons, labeled controls, modal dialogs, focus outlines, a skip link, reduced-motion support and bottom safe-area spacing are included. Native implementation must use platform text scaling, safe areas and actual capability states.

## Terminals and feature visibility (added 2026-11-21)

Both additions reuse the v3 tokens, panels, badges, switches and icon tiles; no color, font or radius was changed.

Terminals is its own menu destination between Shared inbox and Devices. Each session is a card with name, working directory, Shared/Private label, a dark output area using the existing dark token, and one switch. New sessions start private. The menu count shows how many sessions are shared. The viewer preview lists only shared sessions and has no switch, close button or input. The design is view-only, matching ADR-026; typing from another device is a later, separately decided step and has no control here. Android appears as “Later” because the viewer depends on M7.

Settings → Features has one switch per destination: Today, Time, Focus, Shared inbox, Terminals, Devices. Tasks and Settings cannot be hidden. A switch only changes visibility in the sidebar, the phone bottom bar and Today shortcuts; data is kept. Stated side effects: the timer bar stays while a session runs even if Time is hidden, an active focus rule keeps working, inbox deliveries continue, and hiding Terminals stops sharing from this device so nothing is shared from a screen the user cannot see. Opening a hidden destination leads to Settings. Show all restores every destination. On phones the bottom bar shows the first five visible destinations.

Owner decided on 2026-11-21 that feature visibility is stored per device: each device keeps its own menu, and the setting is not synchronized through the account. Implemented on desktop on 2026-11-21 (docs/implementation/settings-features.md): Settings has the section list with General, Features, Notifications, Appearance and Privacy, and the listed side effects hold. Differences from this prototype: there is no Design playground and no demonstration switch (Reduce motion, the notifications switch); Reminders, which production has as its own destination, is one more hideable feature.

## Visual foundation

- Canvas: #F7F8FB; surface: #FFFFFF; ink: #20212A; secondary text: #656773.
- Primary action: #0068DC; soft blue: #EAF2FF; completion green: #23724D.
- System font stack begins with Apple system fonts and falls back to Segoe UI/sans-serif. No font download is needed.
- Controls use 8–12px rounding; grouped panels use 16–20px. Shadows remain subtle; sidebar and timer use translucency with opaque fallbacks.
- Area/status labels accompany color. Desktop typography remains compact; phone task titles and action targets are larger.
- Light appearance only. A dark design is not specified by this revision.

## Implementation semantics

Only Done satisfies task completion rules. Moving a task does not stop its timer. Production completion should retain the existing explicit timer follow-up. Status/order mutations must stay atomic, revisioned and synchronized; Undo remains a compensating mutation. Reopening a selected task reevaluates focus conditions. Native keyboard reorder should retain Move up/down alternatives; the HTML provides pointer reorder and menu-based status changes.

This prototype retains the earlier seven-destination information architecture for visual comparison and adds Terminals as an eighth. Current production also has a dedicated Reminders destination and Server configuration. Those flows need a separate implementation mapping before porting the design; Devices in this concept is not a replacement for all current Server controls.

## Verification

For the 2026-11-21 additions, a headless Chrome script checked all eight screens, every Settings section, the viewer preview and an enlarged session at 320, 375, 390, 650, 768, 1024 and 1440px with no document horizontal overflow and no JavaScript errors. It also exercised sharing switches, new/close/enlarge, the viewer preview, hiding and restoring features, redirect from a hidden destination, settings search, reduce motion and reset. Screen-reader and real-device checks were not run.

Earlier v3 verification: Chrome/Playwright checks passed for all seven screens at 320, 375, 390, 650, 768, 1024 and 1440px without document horizontal overflow or JavaScript runtime errors. Interaction checks covered task creation, search, cross-column drag, Undo, menu-based status changes, timer pause and phone status selection. Desktop and phone screenshots were rendered and visually inspected. Additional checks cover Escape-to-close, reduced-motion preference, landscape layout and enlarged task text.

Git diff is unavailable in the provided workspace because the mounted .git directory has no repository metadata. Changes were reviewed against temporary copies of the previous HTML/design document. No native build or backend tests apply to this HTML-only presentation pass. Full screen-reader, native Dynamic Type and OS integration checks remain implementation work.

## Prototype limits

Sample data resets on reload; nothing is transmitted or persisted. Timer, history, transfers and device inventory are illustrative. This does not perform server synchronization, clipboard/file transfer, real pairing, notifications, OS blocking, secure credential storage or native timer recovery. Remote actions and file downloads show explanation dialogs. This is a local design artifact, not a new production web client or module.
