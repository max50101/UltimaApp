plugins {
alias(libs.plugins.kmp)
alias(libs.plugins.android.kmp) apply false
alias(libs.plugins.compose)
alias(libs.plugins.compose.compiler)
}
if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") apply(plugin = "com.android.kotlin.multiplatform.library")
kotlin {
 jvm()
 jvmToolchain(21)
 if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>("android") { namespace = "app.ultima.ui"; compileSdk = 36; minSdk = 26 }
 if (providers.gradleProperty("enableIos").orNull == "true") { iosArm64(); iosSimulatorArm64() }
 sourceSets {
 commonMain.dependencies { implementation(project(":shared:presentation"))
implementation(project(":shared:domain"))
implementation(libs.coroutines)
implementation(compose.material3)
implementation(compose.foundation)
 }
 commonTest.dependencies { implementation(kotlin("test")) }
 jvmTest.dependencies { implementation(compose.desktop.uiTestJUnit4); implementation(compose.desktop.currentOs) }
 }
}
