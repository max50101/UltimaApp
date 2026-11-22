# M1 new-file inventory

Sizes are bytes at final review.

| File | Bytes | Responsibility |
|---|---:|---|
| `.dockerignore` | 77 | Exclude local/generated content from Docker context |
| `.github/workflows/build.yml` | 870 | Linux/Android and independent backend CI checks |
| `.gitignore` | 80 | Exclude generated artifacts and local configuration |
| `README.md` | 3360 | Build, run, storage and deployment instructions |
| `backend/Dockerfile` | 483 | SDK-free server build and unprivileged runtime image |
| `backend/build.gradle.kts` | 571 | Gradle configuration and dependencies for backend |
| `backend/compose.yaml` | 889 | Local server/PostgreSQL services and durable database volume |
| `backend/src/main/kotlin/app/ultima/server/Main.kt` | 1396 | Application root and dependency wiring |
| `backend/src/main/resources/db/migration/V1__foundation.sql` | 148 | Foundation configuration |
| `backend/src/test/kotlin/app/ultima/server/HealthTest.kt` | 612 | HTTP health contract and unavailable product-route checks |
| `build.gradle.kts` | 488 | Gradle configuration and dependencies for . |
| `docs/implementation/M1.md` | 5374 | M1 implementation evidence, dependency rationale and remaining gates |
| `gradle/libs.versions.toml` | 2443 | Pinned plugin and library versions |
| `gradle/wrapper/gradle-wrapper.jar` | 48966 | Gradle wrapper bootstrap binary |
| `gradle/wrapper/gradle-wrapper.properties` | 252 | Pinned Gradle distribution and download configuration |
| `gradle.properties` | 125 | Shared JVM, Android and Kotlin build settings |
| `gradlew` | 8654 | Unix Gradle wrapper entry point |
| `gradlew.bat` | 2896 | Windows Gradle wrapper entry point |
| `kmp/apps/android/build.gradle.kts` | 854 | Gradle configuration and dependencies for kmp/apps/android |
| `kmp/apps/android/src/main/AndroidManifest.xml` | 618 | Android launcher and application security configuration |
| `kmp/apps/android/src/main/kotlin/app/ultima/android/MainActivity.kt` | 1948 | Android lifecycle ownership and application dependency wiring |
| `kmp/apps/android/src/main/res/xml/data_extraction_rules.xml` | 591 | Exclude app state from automatic backup and device transfer |
| `kmp/apps/desktop/build.gradle.kts` | 576 | Gradle configuration and dependencies for kmp/apps/desktop |
| `kmp/apps/desktop/src/jvmMain/kotlin/app/ultima/desktop/Main.kt` | 1778 | Application root and dependency wiring |
| `kmp/platform/android/build.gradle.kts` | 265 | Gradle configuration and dependencies for kmp/platform/android |
| `kmp/platform/desktop/build.gradle.kts` | 123 | Gradle configuration and dependencies for kmp/platform/desktop |
| `kmp/shared/data/build.gradle.kts` | 815 | Gradle configuration and dependencies for kmp/shared/data |
| `kmp/shared/data/src/androidMain/kotlin/app/ultima/data/AndroidDatabase.kt` | 526 | Private Android database driver and seeded schema initialization |
| `kmp/shared/data/src/commonMain/kotlin/app/ultima/data/SqlWorkspaceRepository.kt` | 593 | SQLite-backed workspace repository with dispatcher ownership |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/1.sqm` | 153 | Forward SQLite schema migration 1 |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/2.sqm` | 77 | Forward SQLite schema migration 2 |
| `kmp/shared/data/src/commonMain/sqldelight/app/ultima/data/db/Workspace.sq` | 58 | Typed workspace read query |
| `kmp/shared/data/src/jvmMain/kotlin/app/ultima/data/DesktopDatabase.kt` | 1196 | Transactional SQLite creation and migration with version guards |
| `kmp/shared/data/src/jvmTest/kotlin/app/ultima/data/DatabaseTest.kt` | 1568 | SQLite restart, upgrade fixture and newer-schema preservation tests |
| `kmp/shared/domain/build.gradle.kts` | 670 | Gradle configuration and dependencies for kmp/shared/domain |
| `kmp/shared/domain/src/commonMain/kotlin/app/ultima/domain/Workspace.kt` | 357 | Workspace domain model, repository port, failure and opening operation |
| `kmp/shared/ios/build.gradle.kts` | 510 | Gradle configuration and dependencies for kmp/shared/ios |
| `kmp/shared/presentation/build.gradle.kts` | 463 | Gradle configuration and dependencies for kmp/shared/presentation |
| `kmp/shared/presentation/src/commonMain/kotlin/app/ultima/presentation/WorkspacePresenter.kt` | 1028 | Shared loading, ready and failure presentation states |
| `kmp/shared/protocol/build.gradle.kts` | 741 | Gradle configuration and dependencies for kmp/shared/protocol |
| `kmp/shared/protocol/src/commonMain/kotlin/app/ultima/protocol/Health.kt` | 278 | Versioned serializable health and error contracts |
| `kmp/shared/ui/build.gradle.kts` | 635 | Gradle configuration and dependencies for kmp/shared/ui |
| `kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceScreen.kt` | 1288 | Accessible offline workspace loading/content/retry UI |
| `settings.gradle.kts` | 865 | Module-to-directory mapping and backend-only selection |
| `docs/implementation/M1-files.md` | 4999 | Per-file size and responsibility report |
