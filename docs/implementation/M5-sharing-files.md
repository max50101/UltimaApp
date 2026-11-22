# M5 focus sharing — new files

Paths are repository-relative; sizes are bytes. Existing-file changes and checks are described in [the report](M5-sharing.md). No dependency or module was added.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [backend/src/main/kotlin/app/ultima/server/sync/FocusProfileHandler.kt](../../backend/src/main/kotlin/app/ultima/server/sync/FocusProfileHandler.kt) | 3332 | Server source ownership, rule validation, canonical identity and account-local task checks. |
| [backend/src/main/resources/db/migration/V5__focus_profiles.sql](../../backend/src/main/resources/db/migration/V5__focus_profiles.sql) | 186 | Forward PostgreSQL migration extending the entity-kind constraint for focus publications. |
| [docs/implementation/M5-sharing-files.md](../../docs/implementation/M5-sharing-files.md) | 3113 | Exact new-file byte sizes and responsibilities for the sharing increment. |
| [docs/implementation/M5-sharing.md](../../docs/implementation/M5-sharing.md) | 7034 | Delivered account sharing, user flow, ownership/consent, migrations, tests and remaining M5 scope. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusProfileMapping.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusProfileMapping.kt) | 908 | Portable profile mapping and construction of disabled local policy copies. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusProfileSync.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/FocusProfileSync.kt) | 7142 | Frozen focus transport, authoritative inert cache and restore requeue handling. |
| [kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlFocusSharing.kt](../../kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlFocusSharing.kt) | 4662 | Atomic explicit publication and revision-checked disabled import with local audit. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/10.sqm](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/10.sqm) | 401 | Additive SQLite shared-profile cache, retained publication intent and notice tables. |
| [kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FocusSharing.sq](../../kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/FocusSharing.sq) | 832 | Account-scoped shared profile, publication intent, notice and pending-outbox queries. |
| [kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FocusSharing.kt](../../kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/FocusSharing.kt) | 980 | Domain publication/import port and inert shared-rule view models. |
| [kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FocusProfile.kt](../../kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/FocusProfile.kt) | 545 | Portable wire settings; excludes activation, overrides and executable paths. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/SharedFocusRules.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/SharedFocusRules.kt) | 4686 | Publication status, bounded rule list and version-retaining import review/confirmation. |
