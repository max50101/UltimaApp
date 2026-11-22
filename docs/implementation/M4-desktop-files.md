# M4 desktop increment — new files

Sizes in bytes. Existing modified files are described in [M4-desktop.md](M4-desktop.md).

| File | Bytes | Purpose / responsibility |
|---|---:|---|
| [kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxCredentials.kt](../../kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/LinuxCredentials.kt) | 2476 | Linux Secret Service adapter; passes credentials on stdin and reports unavailable or locked storage without plaintext fallback. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlServerSync.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlServerSync.kt) | 19432 | Transactional account linking, durable task retries, server revision/cursor mapping and explicit conflict resolution. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SyncTransport.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SyncTransport.kt) | 3611 | Platform transport contract used by the shared synchronization coordinator. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/5.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/5.sqm) | 709 | Additive sync binding, base revision, conflict and frozen-outbox schema migration. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/6.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/6.sqm) | 159 | Persist automatic reconnect control so failed keyring deletion cannot undo disconnect. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Sync.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Sync.sq) | 2721 | SQLDelight queries for account migration, queue selection, rank reconciliation and synchronization persistence. |
| [kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopSyncTransport.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopSyncTransport.kt) | 11046 | JVM Ktor Java transport with HTTPS/public trust or explicit leaf pin, origin checks and bounded responses. |
| [kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DesktopTlsTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DesktopTlsTest.kt) | 2633 | Real TLS trust/pin and hostname rejection regression checks. |
| [kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/ServerSyncTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/ServerSyncTest.kt) | 55900 | Two independent SQLite clients using real HTTP/PostgreSQL APIs, with outage/retry/conflict/lifecycle checks. |
| [kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Sync.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Sync.kt) | 3218 | Platform-independent connection, synchronization state and credential/service ports. |
| [kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/ServerPresenter.kt](../../kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/ServerPresenter.kt) | 5908 | Lifecycle-owned sync polling/backoff, public Server state and device/conflict intents. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/ServerScreen.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/ServerScreen.kt) | 10997 | Accessible desktop connection form, pairing/device controls, sync status and draft review. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/ServerUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/ServerUiTest.kt) | 3374 | Compose consent, conflict-comparison and revocation-confirmation interaction checks. |
| [docs/implementation/M4-desktop.md](../../docs/implementation/M4-desktop.md) | 8672 | Delivered behavior, run steps, design decisions, verification and remaining scope. |
| [docs/implementation/M4-desktop-files.md](../../docs/implementation/M4-desktop-files.md) | 3896 | Per-file size and responsibility inventory for this increment. |
