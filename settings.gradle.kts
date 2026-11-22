pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() }
    plugins {
        kotlin("jvm") version "2.3.10"
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositories {
        google(); mavenCentral()
        // JediTerm is not on Maven Central; nothing else may resolve from this repository.
        maven("https://packages.jetbrains.team/maven/p/ij/intellij-dependencies") {
            content { includeGroup("org.jetbrains.jediterm") }
        }
    }
}
rootProject.name = "Ultima"
include(":server")
project(":server").projectDir = file("backend")
val clientModules = listOf("shared:domain", "shared:protocol", "shared:data", "shared:presentation", "shared:ui", "shared:ios", "platform:desktop", "platform:android", "apps:desktop", "apps:android")
val selectedModules = if (providers.gradleProperty("backendOnly").orNull == "true") clientModules.filter { it in setOf("shared:domain", "shared:protocol") } else if (providers.gradleProperty("desktopOnly").orNull == "true") clientModules.filterNot { it in setOf("platform:android", "apps:android") } else clientModules
selectedModules.forEach {
    include(":$it")
    project(":$it").projectDir = file("kmp/${it.replace(':', '/')}")
}
listOf("shared", "platform", "apps").forEach { name ->
    findProject(":$name")?.projectDir = file("kmp/$name")
}
