plugins {
    alias(libs.plugins.kmp)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
}

kotlin {
    jvm()
    jvmToolchain(21)
    sourceSets.jvmMain.dependencies {
        implementation(project(":shared:domain"))
        implementation(project(":shared:data"))
        implementation(project(":shared:presentation"))
        implementation(project(":shared:ui"))
        implementation(project(":platform:desktop"))
        implementation(compose.desktop.currentOs)
        implementation(compose.material3)
        implementation(libs.coroutines)
        implementation(libs.serialization)
        implementation(libs.sql.jvm)
    }
    sourceSets.jvmTest.dependencies {
        implementation(kotlin("test"))
        implementation(compose.desktop.uiTestJUnit4)
    }
}

compose.desktop {
    application {
        mainClass = "app.ultima.desktop.MainKt"
        nativeDistributions {
            // Linux package for Debian/Ubuntu-based systems: ./gradlew :apps:desktop:packageDeb
            // The dmg can only be built on a Mac: ./gradlew :apps:desktop:packageDmg
            targetFormats(
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Deb,
                org.jetbrains.compose.desktop.application.dsl.TargetFormat.Dmg,
            )
            packageName = "Ultima"
            packageVersion = project.version.toString()
            description = "Local-first tasks, time tracking, focus and a shared device inbox"
            vendor = "Ultima"
            // The whole runtime is bundled: TLS with EC certificates, JDBC and the HTTP client
            // live in separate JDK modules, and a missing one only fails at run time.
            includeAllModules = true
            // Third-party licence texts (LGPL, EPL and the others) travel with every package:
            // distribution/common/** is installed as the application's resources directory.
            appResourcesRootDir.set(project.layout.projectDirectory.dir("distribution"))
            linux {
                packageName = "ultima"
                iconFile.set(project.file("src/jvmMain/resources/ultima.png"))
                menuGroup = "Office"
                appCategory = "utils"
                shortcut = true
            }
            macOS {
                bundleID = "app.ultima.desktop"
                // macOS package versions must start with a number above zero.
                packageVersion = "1.0.0"
            }
        }
    }
}

// jpackage can only declare hard dependencies. The tools below are optional at run time (the app
// reports the missing capability instead of failing), so they are added as Recommends afterwards.
val debRecommends = "python3, libnotify-bin, libglib2.0-bin, libsecret-tools"
val addDebRecommends =
    tasks.register<Exec>("addDebRecommends") {
        val directory = layout.buildDirectory.dir("compose/binaries/main/deb")
        commandLine(
            "sh",
            "-ec",
            """
            deb=$(ls "$1"/*.deb)
            if dpkg-deb -f "${'$'}deb" Recommends | grep -q .; then exit 0; fi
            work=$(mktemp -d)
            trap 'rm -rf "${'$'}work"' EXIT
            dpkg-deb -R "${'$'}deb" "${'$'}work"
            sed -i "/^Depends:/a Recommends: $2" "${'$'}work/DEBIAN/control"
            dpkg-deb --root-owner-group -b "${'$'}work" "${'$'}deb" >/dev/null
            """
                .trimIndent(),
            "sh",
            directory.get().asFile.path,
            debRecommends,
        )
    }
tasks.matching { it.name == "packageDeb" }.configureEach { finalizedBy(addDebRecommends) }

// A Mac installer cannot be produced on Linux. This bundle can: the same application jars with
// the macOS graphics runtime for both Apple silicon and Intel, started with an installed Java 21.
// Unpack on the Mac and run ultima.command. Build: ./gradlew :apps:desktop:macBundle
val macRuntime by configurations.creating
dependencies {
    macRuntime(compose.desktop.macos_arm64)
    macRuntime(compose.desktop.macos_x64)
    // The native part of the video decoder (ADR-039) for both kinds of Mac.
    for (platform in listOf("macosx-arm64", "macosx-x86_64")) {
        macRuntime("org.bytedeco:javacpp:${libs.versions.javacpp.get()}:$platform")
        macRuntime("org.bytedeco:ffmpeg:${libs.versions.ffmpeg.get()}:$platform")
    }
}
tasks.register<Zip>("macBundle") {
    archiveFileName.set("ultima-mac-${project.version}.zip")
    destinationDirectory.set(layout.buildDirectory.dir("mac"))
    into("ultima-mac") {
        into("lib") {
            from(tasks.named("jvmJar"))
            from(configurations.named("jvmRuntimeClasspath")) {
                // Native parts built for Linux have no use on a Mac.
                exclude { "skiko-awt-runtime-" in it.name || it.name.endsWith("-linux-x86_64.jar") }
            }
            from(macRuntime) {
                include { "skiko-awt-runtime-macos-" in it.name || "-macosx-" in it.name }
            }
        }
        from(file("src/mac/ultima.command")) { filePermissions { unix("rwxr-xr-x") } }
        from(file("src/mac/README.txt"))
        from(file("distribution/common"))
    }
}
