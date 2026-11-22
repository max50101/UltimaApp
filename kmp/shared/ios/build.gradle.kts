plugins {
alias(libs.plugins.kmp)
alias(libs.plugins.android.kmp) apply false
}
if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") apply(plugin = "com.android.kotlin.multiplatform.library")
kotlin {
 jvm()
 jvmToolchain(21)
 if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>("android") { namespace = "app.ultima.ios"; compileSdk = 36; minSdk = 26 }
 if (providers.gradleProperty("enableIos").orNull == "true") { iosArm64(); iosSimulatorArm64() }
 sourceSets {
 commonMain.dependencies { implementation(project(":shared:domain"))
implementation(project(":shared:presentation"))
implementation(project(":shared:data"))
 }
 commonTest.dependencies { implementation(kotlin("test")) }
 }
}
