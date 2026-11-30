plugins { alias(libs.plugins.jvm) }
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":shared:domain")); implementation(libs.coroutines); testImplementation(kotlin("test"))
    // Terminals (ADR-026): PTY sessions and the Swing terminal widget stay inside this module.
    implementation(libs.pty4j); implementation(libs.jediterm.core); implementation(libs.jediterm.ui)
    // Server discovery (ADR-032).
    implementation(libs.jmdns)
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
}
