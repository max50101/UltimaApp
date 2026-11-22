# M6 — resumable-file backend and desktop transport

Desktop queue/UI is now implemented in the subsequent [desktop increment](M6-desktop-files.md); pending-work statements below describe this earlier protocol increment.

2026-11-20. Implemented and locally verified the file protocol, private blob storage and desktop HTTP transport. **The desktop file picker, durable file queue and progress/download UI are not implemented yet.** The Inbox UI still exposes text only. M6 also remains open for cross-user grants, receipts, scheduled cleanup and coordinated restore acceptance.

## Protocol and limits

All endpoints are under `/v1`, use the existing authenticated TLS transport and revalidate device credentials inside account transactions.

| Method/path | Responsibility |
| --- | --- |
| POST `/inbox/files` | Reserve immutable ID, recipient, display name, size and SHA-256; exact retry returns current offset/state. |
| GET `/inbox/files` | List up to 100 READY files addressed to this device. |
| GET `/inbox/files/{id}` | Source upload status, or addressed recipient status after READY. |
| POST `/inbox/files/{id}/chunks` | Supply a bounded base64 chunk at a decoded-byte offset. |
| POST `/inbox/files/{id}/finish` | Verify full size/SHA-256 and publish READY; idempotent on retry. |
| GET `/inbox/files/{id}/chunks?offset=…&count=…` | Authorize and return a bounded download range. |
| POST `/inbox/files/{id}/cancel` | Source-only cancellation/revocation and access-triggered physical cleanup. |

Files are limited to **64 MiB**, chunks to **256 KiB decoded bytes**, and unpurged reservations to **256 MiB and 100 files/account**. Full declared size is reserved before writing. Empty files are supported. New transfers target another active paired device in the same account; cross-account grants are not available. A display name must be nonblank, at most 255 UTF-8 bytes and contain no slash, backslash, control character or dot-directory name. It is never used in a filesystem path.

Upload IDs are immutable and account-scoped. Server-generated unique blob UUIDs are independent of client IDs, so identical upload IDs in different accounts cannot collide on disk. Reusing an ID with changed source/recipient/name/size/hash is rejected. Old committed upload ranges are accepted only when the bytes match; wrong offsets/data are rejected. A client resumes by fetching the acknowledged offset and continuing with the same immutable request. Downloads support new range requests after interruption; the consuming desktop engine must verify the advertised SHA-256 before publishing a saved file.

## Storage, cancellation and recovery

FileService owns authorization/state/quota. FileRepository/PgFileRepository own metadata SQL; BlobStore/DiskBlobStore own bytes. PostgreSQL migration `V8__inbox_files.sql` only adds the file table and indexes. No SQLite, UI, domain module or dependency change is needed for this protocol increment.

Opaque `.part`/`.blob` files use no-follow file channels. Newly created directories/files use 0700/0600; existing configured directories retain operator permissions. Chunk bytes and directory creation metadata are forced before SQL offsets commit. An uncommitted file tail is truncated on retry. Finish checks size and SHA-256, renames, and forces the directory before committing READY. If the rename succeeded but SQL rolled back, retry verifies the existing final blob and completes the state transition. Partial and checksum-failed files never enter recipient listings/downloads.

Delivery expires seven days after upload creation. Begin/list/cancel trigger account cleanup; there is no scheduled cleanup job yet. Cancellation commits before deletion, preventing new authorized ranges even if cleanup fails. Expired/cancelled files retain their reservation until deletion and directory metadata are durable; a failed purge cannot free quota for unlimited additional bytes. Terminal ID/hash/recipient metadata remains to prevent resurrection; metadata compaction is not implemented. Previously downloaded bytes cannot be retracted.

Every download chunk checks current authentication, addressed recipient, READY state and expiry. Unauthorized devices/accounts cannot read metadata/body through the recipient feed. No server/client route automatically opens a received file or touches the clipboard.

## Deployment and compatibility

`ULTIMA_BLOB_DIRECTORY` chooses a private blob root. Native default is `data/blobs` relative to the process working directory; use an explicit directory outside the checkout for deployment. Default native blob paths are excluded from Git and Docker build contexts. The Dockerfile prepares `/var/lib/ultima/blobs` for the existing non-root user; Compose adds the persistent `blob-data` volume. Source configuration was updated, but no running backend, application database or deployment was changed.

The normal backend main enables files with its configured root. Embedders/tests calling `foundation(store)` without a blob directory retain the earlier API surface; pass an explicit private root to enable file routes. New transport methods have compatibility failures by default, preserving existing adapters/fakes. Old desktop clients are unaffected by additive routes/tables.

Backups must quiesce backend writes and capture PostgreSQL plus the complete blob root, including partial uploads, as one matching dataset. Restore both before allowing traffic. Missing/truncated storage is reported rather than silently resetting offsets or fabricating bytes. This increment does not claim a coordinated restore rehearsal or safe destructive down migration; preserve data and use forward fixes.

## Verification

```sh
python3 backend/scripts/test-postgres.py --clients
bash gradlew :apps:desktop:jvmJar --no-daemon --no-parallel -Pkotlin.compiler.execution.strategy=in-process -Pkotlin.incremental=false
docker build -f backend/Dockerfile -t ultima-backend:m6-files .
```

| Affected suite | Passed | Skipped |
| --- | ---: | ---: |
| Backend, including disk and PostgreSQL file tests | 26 | 0 |
| Shared data, including actual HTTP transfer tests | 58 | 0 |
| Total | 84 | 0 |

Server distribution, desktop JAR and Docker image built. Compose configuration validation passed using a fixture-only password. A short-lived container running as uid/gid 999 (`ultima`) successfully wrote to a fresh anonymous blob volume; it never started the backend or connected to a database. Disposable PostgreSQL tests use fresh schemas/temporary file roots. No user payloads or production state were used.

Evidence covers acknowledged-offset resume, duplicate-prefix retries, out-of-order/conflicting data rejection, SHA-256 mismatch before publication, empty files, filename/path and symlink defenses, same-account non-recipient and cross-account denial, identical client IDs across accounts, per-chunk revocation, cancellation, expiry without resurrection, storage quota and chunk bounds, and retained reservations after failed purge. Fault injection tests exercise bytes written before SQL offset commit and rename before READY commit. A real HTTP test loses an upload acknowledgment, reconnects with a new transport, resumes upload/download and verifies the final checksum.

Initial compilation exposed a POSIX file-attribute type mismatch; permission sets were corrected before passing checks. Existing ScrollableTabRow deprecation remains. UI/presentation suites were not rerun because no screen/presenter logic changed. Hosted CI, physical multi-PC acceptance, disk power-loss rehearsal and cross-user/file-UI acceptance are not claimed.

## Review and next step

Compared affected wiring/configuration against pre-edit snapshots (Git is unavailable) and reviewed service/repository/storage boundaries, account locks, quota reservations, offset/buffer bounds, immutable retries, source-only mutation, recipient-only reads, directory durability, persistence volumes and path/content exposure. No new library, broker, module, privileged helper or secret logging was added.

Next: persistent desktop upload/download jobs, explicit picker/save destinations, progress/cancel/retry UI and local checksum-before-publish. Then cross-user grants/revocation, receipts, scheduled cleanup and backup/restore acceptance. This backend/transport increment does not complete M6.

Exact new-file sizes and responsibilities: [inventory](M6-files-files.md).
