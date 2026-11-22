# M6 desktop file increment — new-file inventory

Paths are repository-relative; sizes are bytes. Generated build artifacts and temporary fixtures are excluded. Existing-file changes and checks are in [the implementation report](M6-desktop-files.md).

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FileTransfers.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FileTransfers.kt) | 1034 | Shared transfer states and commands; keeps presentation independent of persistence and desktop IO. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/13.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/13.sqm) | 750 | Additive schema-14 migration for durable file jobs and notices. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FileJobs.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FileJobs.sq) | 1637 | Account-scoped job queries, progress/cancellation updates and cache reservations. |
| [kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/TransferFiles.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/TransferFiles.kt) | 7618 | Private snapshot/partial IO, checksum verification, staging, publication and owned-file cleanup. |
| [kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopFileTransfers.kt](../../kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopFileTransfers.kt) | 21575 | Persistent desktop transfer engine; bounded chunks, recovery, authenticated transport and explicit Save. |
| [kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DesktopFileTransferTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DesktopFileTransferTest.kt) | 12125 | Real HTTP/PostgreSQL/SQLite recovery, checksum, cancellation and file-preservation integration tests. |
| [kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/FileTransferPresenter.kt](../../kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/FileTransferPresenter.kt) | 3146 | Transfer view/intent state and structured session-owned polling/worker lifecycle. |
| [kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/DesktopTransferPicker.kt](../../kmp/platform/desktop/src/main/kotlin/app/ultima/platform/desktop/DesktopTransferPicker.kt) | 1559 | Cancellable Swing open/save path selection on the event-dispatch thread. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FileTransferPanel.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/FileTransferPanel.kt) | 6805 | Inbox file controls/cards, progress and explicit Save/retry/cancel/revoke interaction. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/FileTransferUiTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/FileTransferUiTest.kt) | 3553 | Checks manual Save and confirmed revoke in the virtualized Inbox; generates fixture preview. |
| [docs/implementation/M6-desktop-files.md](../../docs/implementation/M6-desktop-files.md) | 5151 | Implementation behavior, architecture, verification and remaining M6 scope. |
| [docs/implementation/M6-desktop-files-inventory.md](../../docs/implementation/M6-desktop-files-inventory.md) | 3320 | Exact source-file byte sizes and responsibilities for this increment. |
