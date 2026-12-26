plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":shared:domain")); implementation(libs.coroutines); testImplementation(kotlin("test"))
    implementation(libs.serialization) // Codex app-server JSON-RPC and the workspace project index.
    // Terminals (ADR-026): PTY sessions and the Swing terminal widget stay inside this module.
    implementation(libs.pty4j); implementation(libs.jediterm.core); implementation(libs.jediterm.ui)
    // Server discovery (ADR-032).
    implementation(libs.jmdns)
    // Emulator video (ADR-039): FFmpeg decodes the H.264 the emulator records. The Java part is
    // the same everywhere; the native part is one jar per platform. Linux is added here, where
    // the application is built and tested; the Mac bundle swaps in the macOS ones.
    implementation(libs.javacpp); implementation(libs.ffmpeg)
    runtimeOnly("org.bytedeco:javacpp:${libs.versions.javacpp.get()}:linux-x86_64")
    runtimeOnly("org.bytedeco:ffmpeg:${libs.versions.ffmpeg.get()}:linux-x86_64")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val nativeCheck = providers.environmentVariable("ULTIMA_NATIVE_NOTIFICATION_TEST").orElse("false")
    inputs.property("nativeNotificationCheck", nativeCheck)
    environment("ULTIMA_NATIVE_NOTIFICATION_TEST", nativeCheck.get())
    val flatpakCheck = providers.environmentVariable("ULTIMA_FLATPAK_FOCUS_TEST").orElse("false")
    inputs.property("flatpakFocusCheck", flatpakCheck)
    environment("ULTIMA_FLATPAK_FOCUS_TEST", flatpakCheck.get())
    val emulatorCheck = providers.environmentVariable("ULTIMA_EMULATOR_TEST").orElse("false")
    inputs.property("emulatorCheck", emulatorCheck)
    environment("ULTIMA_EMULATOR_TEST", emulatorCheck.get())
    outputs.upToDateWhen { emulatorCheck.get() != "true" }
    outputs.upToDateWhen { flatpakCheck.get() != "true" }
    outputs.upToDateWhen { nativeCheck.get() != "true" }
    val codexCheck = providers.gradleProperty("codexCheck").orElse("false")
    inputs.property("codexCheck", codexCheck)
    systemProperty("ultima.codexCheck", codexCheck.get())
    outputs.upToDateWhen { codexCheck.get() != "true" }
    val liveCheck = providers.gradleProperty("codexLiveCheck").orElse("false")
    inputs.property("codexLiveCheck", liveCheck)
    systemProperty("ultima.codexLiveCheck", liveCheck.get())
    outputs.upToDateWhen { liveCheck.get() != "true" }
}
