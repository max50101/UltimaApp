# Ultima for iPhone · Mac handoff

The owner approved the [interactive prototype](../design/ultima-ios.html), [six design sheets](../design/ultima-ios.pdf) and [native client decision](../../.ai/context/DECISIONS.md#adr-043--independent-native-iphone-client) on 2026-12-15. All 18 screens use sample data. Pairing, permission indicators, remote commands and disconnection are simulations. The Xcode project is the first deliverable on Mac.

## Start on the MacBook

From the repository root, check for local work before switching branches. Preserve any edits. With a clean checkout run

```sh
git status -sb
git switch main
git pull --ff-only origin main
xcode-select -p
xcodebuild -version
xcrun simctl list devices available
open docs/design/ultima-ios.html
```

If only Command Line Tools are selected, open Xcode and select the installed Xcode toolchain. Install an iOS Simulator runtime if the list has no iPhone. Choose an available model. Record the Xcode version, runtime and deployment target with the first build. Keep personal signing credentials and local configuration out of Git.

### First prompt for Codex on Mac

> Read AGENTS.md, ADR-043 and docs/implementation/ios-native.md. Inspect the checkout first. Implement milestone 1 in ios/ using Swift and SwiftUI only. Follow the approved prototype, including both appearances. Run tests and launch the app in an available iPhone Simulator. Show Home, Remote and Terminal screenshots and report the exact build commands. Keep all data local to the demo. Leave desktop, backend and Gradle untouched.

## Architecture

Create `ios/Ultima.xcodeproj`, a shared Ultima scheme, `ios/Ultima/` and `ios/UltimaTests/` on Mac. Start with one app target and one test target. No Kotlin framework, Gradle invocation or WebView. Use Apple frameworks first. Validate the minimum OS against the owner's iPhone before choosing deployment settings.

- **App** owns navigation, scene transitions, dependencies and the selected device. Keep separate navigation paths for Home, Tasks, Remote and Inbox. Key remote routes by device and stream IDs. Two devices may share a display name.
- **DesignSystem** owns semantic colors, typography, device cards, status labels and controls. Use native navigation, sheets, Dynamic Type and accessibility labels. The HTML phone frame, chapter picker and simulated status bar belong only to the design preview.
- **Features** use SwiftUI views with main-actor observable models. Inject demo services in previews and the explicit demo build. Never silently substitute sample data after a network error.
- **Core** owns Swift concurrency, URLSession HTTP and WebSocket transport, protocol codecs, trust and storage. Isolate per-connection state in an actor. Keep credentials and device keys in Keychain. Evaluate SwiftData for nonsecret task and inbox state when needed. Keep terminal output and video ephemeral.
- Evaluate CryptoKit against existing vectors and VideoToolbox/AVFoundation against captured test streams. Library choice remains conditional on compatibility. No new server or account format.

## Delivery and acceptance

1. **Simulator foundation.** Build Home → Workstation → Remote → UltimaApp and resume the same demo terminal from Home. Support switching computers, returning to the right tab, offline and empty states. Show Shared Apps as soon as a share appears and remove it on withdrawal, even with two emulator sessions. Include Esc, Ctrl, Tab and arrows above the keyboard. Test navigation, state isolation, keyboard insets, rotation, light/dark mode and large text. Label unfinished tabs and simulated actions clearly.
2. **Pair and verify.** Connect to a test server using the desktop trust model. Handle link import and manual confirmation before camera scanning. Test successful pairing, expired/reused links, wrong peer, changed identity, revoked device, relaunch and logout. Never log links, keys, tokens or private payloads. Validate peer encryption before exposing live actions.
3. **First usable build.** List confirmed hosts, watch a real shared terminal, then enable input only when granted. Verify ANSI colors, Unicode, cursor movement, Codex redraws, resize and reconnect on Linux and macOS. Test Enter exactly once. Never replay pending input after reconnect. Treat starting a new shell as a separate host permission.
4. **Apps and emulators.** Decode a single authorized stream first. Check aspect fit, touch coordinates, keyboard and control loss. Then test switching Telegram and two emulators, listing saved devices, starting and stopping the selected emulator. Clearly distinguish closing a viewer from stopping the host process.
5. **Files and productivity.** Separate host browsing from Inbox transfers. Test permitted roots, cancellation, progress, integrity and explicit export. Add task sync, timers and reminders with offline/reconnect tests. Track Screen Time and extension eligibility separately.
6. **Session controls and beta.** Validate scope of history and Disconnect All against the actual host contract. Hide unsupported remote actions. Verify revocation while connected, background/foreground transitions, Wi-Fi changes, VoiceOver and battery use on a physical iPhone before TestFlight. Record remaining M6D and M8 checks in the [roadmap](../../.ai/context/ROADMAP.md).

## Compatibility checklist

Use Kotlin as a reference only. Resolve any discrepancy against the checked-out implementation and tests before writing Swift codecs.

| Contract | Repository reference | Check |
| --- | --- | --- |
| Pairing | [PairingLink.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/PairingLink.kt), [pairing flow tests](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/PairingLinkFlowTest.kt) | Parsing, server trust, confirmation and rejection paths |
| Live stream | [Terminals.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/Terminals.kt), [server relay](../../backend/src/main/kotlin/app/ultima/server/TerminalRelay.kt) | Device authentication on the WebSocket handshake at `/v1/terminals/stream`, secure protocol 4, JSON messages and binary video |
| Peer protection | [SecureRelay.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/SecureRelay.kt), [device crypto](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/JdkDeviceCrypto.kt), [relay tests](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/SecureRelayTest.kt) | Compare synthetic JVM/Swift vectors in both directions for key encoding, signatures, key derivation, counters, authenticated bytes and ciphertext. Reject replay, tampering and downgrade. Routing metadata remains visible to the relay. |
| Files and sync | [Protocol sources](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/) | Check each operation's authorization, limits and transport separately. Do not infer file or task encryption from stream encryption. |

After creating the project, substitute an available simulator UUID and run from the repository root

```sh
xcodebuild -list -project ios/Ultima.xcodeproj
xcodebuild -project ios/Ultima.xcodeproj -scheme Ultima \
  -destination "platform=iOS Simulator,id=$SIMULATOR_UDID" test
```

Launch the same scheme in Xcode. For milestone 1 the demo must work with the server stopped.

## Beta checks

As of 2026-12-19 the native iOS 18 app and Share extension build together in a development-signed Release archive. The app keeps its existing bundle identifier and shared Keychain group. Both targets inherit the project marketing version and build number. The archive includes the app icon, privacy manifest and both symbol bundles.

- **M6D** remains open. Use the intended server and a test account to rehearse restore, verify device revocation during a live stream, and confirm the desktop keeps other viewers and shells alive when the phone disconnects. Check delayed and duplicate task, timer and Inbox acknowledgements after a network interruption.
- **M8** remains open. On a paired iPhone, compare task order after an offline edit, hand a running timer between devices, lock the phone for a scheduled reminder, and share a file in each direction. Verify VoiceOver actions, keyboard access, safe areas and large text in both orientations. Check Wi-Fi to cellular recovery and require a new Enable control gesture after backgrounding. Record approval and real-device coverage separately for Screen Time.
- **Performance**. Use the same device, brightness, network and desktop workload for each comparison. Measure idle Home, Tasks, a streaming terminal and a shared app in Instruments. Repeat in Low Power Mode. Record duration, CPU, wakeups and energy impact. An idle hidden board waits 60 seconds between syncs, or 120 in Low Power Mode. Active local timers and pending edits retain a 15-second retry interval. Terminal trust checks are independent.
- **Distribution**. Increment the project build number for each upload. Use the intended distribution team for both identifiers and the Keychain group. Confirm pairing and task data survive an upgrade. Review App Store privacy answers, encryption export compliance and beta instructions with the owner. Validate the distribution archive in Organizer before sending to TestFlight. The local development archive alone does not establish distribution readiness.
