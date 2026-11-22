# M6 file protocol — new files

Paths are repository-relative; sizes are bytes. Existing-file changes and checks are described in [the report](M6-files.md).

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/InboxFile.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/InboxFile.kt) | 1072 | Bounded upload/file/chunk/list/acknowledgment wire contracts and limits. |
| [backend/src/main/resources/db/migration/V8__inbox_files.sql](../../backend/src/main/resources/db/migration/V8__inbox_files.sql) | 930 | Additive file metadata, quota reservations, immutable blob keys and lookup indexes. |
| [backend/src/main/kotlin/app/ultima/server/persistence/FileRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/FileRepository.kt) | 928 | Metadata persistence port for offsets, states, quota and recipient listings. |
| [backend/src/main/kotlin/app/ultima/server/persistence/PgFileRepository.kt](../../backend/src/main/kotlin/app/ultima/server/persistence/PgFileRepository.kt) | 4151 | Account/device-scoped PostgreSQL implementation of the file metadata port. |
| [backend/src/main/kotlin/app/ultima/server/files/BlobStore.kt](../../backend/src/main/kotlin/app/ultima/server/files/BlobStore.kt) | 541 | Opaque-key bounded storage port and typed integrity failure. |
| [backend/src/main/kotlin/app/ultima/server/files/DiskBlobStore.kt](../../backend/src/main/kotlin/app/ultima/server/files/DiskBlobStore.kt) | 4798 | Private no-follow disk chunks, checksum finalization, durable rename/delete and replay. |
| [backend/src/main/kotlin/app/ultima/server/FileService.kt](../../backend/src/main/kotlin/app/ultima/server/FileService.kt) | 10312 | Authorize and coordinate immutable upload, quota, resume, publication, download and cancellation. |
| [backend/src/main/kotlin/app/ultima/server/http/FileRoutes.kt](../../backend/src/main/kotlin/app/ultima/server/http/FileRoutes.kt) | 2276 | Authenticated bounded HTTP adapters for the file protocol. |
| [backend/src/test/kotlin/app/ultima/server/DiskBlobStoreTest.kt](../../backend/src/test/kotlin/app/ultima/server/DiskBlobStoreTest.kt) | 2792 | Disk replay, checksum, empty-file and symlink/path safety regression checks. |
| [backend/src/test/kotlin/app/ultima/server/FileServiceTest.kt](../../backend/src/test/kotlin/app/ultima/server/FileServiceTest.kt) | 15411 | PostgreSQL-backed authorization, resume, crash-window, quota, expiry and cleanup-failure checks. |
| [kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/FileTransportTest.kt](../../kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/FileTransportTest.kt) | 9551 | Actual HTTP interrupted upload/download and recipient authorization acceptance. |
| [docs/implementation/M6-files.md](../../docs/implementation/M6-files.md) | 8248 | Protocol, durability, deployment, verification and remaining desktop/M6 scope. |
| [docs/implementation/M6-files-files.md](../../docs/implementation/M6-files-files.md) | 3116 | Exact new-file names, byte sizes and responsibilities for this increment. |
