# Settings redesign with per-device feature visibility

2026-11-21. Implements C3 of [remaining-plan.md](remaining-plan.md) on desktop, in the visual style of that date (the v3 Compose port, C2, was done later, on 2026-11-23).

## What it does

- **Settings** follows the approved layout: a searchable section list beside grouped rows. Sections: General, Features, Notifications, Appearance, Privacy.
- Only real settings. Open at login is the existing switch; the other rows state real facts (notification availability, light theme, privacy rules). The prototype's Design playground, Reduce motion and notification demo switch are left out.
- **Features** has one switch per destination: Today, Time, Focus, Shared inbox, Terminals, Reminders, Devices. Tasks and Settings have no switch. **Show all** restores everything.
- A hidden destination leaves the sidebar, the narrow navigation and the Today shortcuts. Navigating to it, or having it open when it is hidden, leads to Settings.
- Side effects, as designed: the timer bar stays; an active focus rule keeps working; inbox deliveries and reminders continue; hiding Terminals switches sharing off for every shared terminal on this device (local shells keep running).

## Storage

Device-local, by owner decision of 2026-11-21. New table `hidden_feature(name)` in the workspace's local SQLite (migration `16.sqm`, schema version 17). No existing table fitted: the local tables are singletons for identity and device state or per-feature caches. It is not synchronized, has no outbox entry and no server or protocol change. A workspace opened by a build older than this one is refused with the existing "newer version" message, as for every schema change.

## Where the code is

| Module | Part |
|---|---|
| `:shared:domain` | `Features.kt`: `FeatureVisibility` port. |
| `:shared:data` | `16.sqm`, `Features.sq`, `SqlFeatureVisibility`. |
| `:shared:presentation` | `ActivityState.hidden`, `ShowFeature` and `ShowAllFeatures` intents, redirect of hidden destinations in `ActivityPresenter`; `WorkspaceDestination.canHide`. |
| `:shared:ui` | New `SettingsScreen.kt` (replaces the old settings list); navigation and Today filter by `hidden`. |
| `:apps:desktop` | Wiring; hiding Terminals stops sharing in `DesktopSession`. |

## Checks

- `ActivityPresenterTest.hiddenFeaturesLeaveTheMenuLeadToSettingsAndCanBeRestored`.
- `FeatureVisibilityTest`: survives reopening, never enters the outbox. `DatabaseTest.everyHistoricalVersionUpgradesWithoutLosingRows` covers the new migration step.
- `SettingsScreenTest`: switches remove and restore menu entries, no switch for Tasks or Settings, search, Open at login states. Two older settings tests were updated to the new layout.
- `./release-checks.sh clients` and `./release-checks.sh backend` pass.

## Not verified

- The screen has not been looked at in the running application.
- "Hiding Terminals stops sharing" is wired in the desktop session and not covered by an automated test.
- Phone layout (bottom bar with the first five visible features) is not implemented; there is no phone client yet.
