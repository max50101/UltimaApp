plugins {
alias(libs.plugins.kmp)
alias(libs.plugins.android.kmp) apply false
alias(libs.plugins.serialization)
}
if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") apply(plugin = "com.android.kotlin.multiplatform.library")
kotlin {
 jvm()
 jvmToolchain(21)
 if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>("android") { namespace = "app.ultima.protocol"; compileSdk = 36; minSdk = 26 }
 if (providers.gradleProperty("enableIos").orNull == "true") { iosArm64(); iosSimulatorArm64() }
 sourceSets {
 commonMain.dependencies { 
implementation(libs.serialization)
 }
 commonTest.dependencies { implementation(kotlin("test")) }
 }
}
