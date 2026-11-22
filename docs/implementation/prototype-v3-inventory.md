# Prototype v3 — new-file inventory

Paths are repository-relative; sizes are bytes. Existing-file changes and verification are in [the report](prototype-v3.md). Generated build/visual fixtures are excluded.

| File | Bytes | Purpose and responsibility |
| --- | ---: | --- |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceTheme.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceTheme.kt) | 5574 | Prototype palette, typography, shapes and native primary/outlined button styles; shared by desktop root and screens. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceIcons.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceIcons.kt) | 5051 | Decorative code-native navigation icons beside accessible text labels, without an icon dependency. |
| [kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceOverviewScreens.kt](../../kmp/shared/ui/src/commonMain/kotlin/app/ultima/ui/WorkspaceOverviewScreens.kt) | 13283 | Today and Settings views over existing workspace state and existing action/navigation intents. |
| [kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/PrototypeDesignTest.kt](../../kmp/shared/ui/src/jvmTest/kotlin/app/ultima/ui/PrototypeDesignTest.kt) | 5282 | Desktop/narrow visual fixtures and navigation/dock regression checks for the new design. |
| [docs/implementation/prototype-v3.md](../../docs/implementation/prototype-v3.md) | 5946 | Implementation scope, native adaptations, verification evidence and remaining review limits. |
| [docs/implementation/prototype-v3-inventory.md](../../docs/implementation/prototype-v3-inventory.md) | 1717 | Exact new-file byte sizes and responsibilities for the prototype implementation. |
