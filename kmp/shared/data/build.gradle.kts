plugins {
alias(libs.plugins.kmp)
alias(libs.plugins.android.kmp) apply false
alias(libs.plugins.sqldelight)
}
if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") apply(plugin = "com.android.kotlin.multiplatform.library")
kotlin {
 jvm()
 jvmToolchain(21)
 if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") extensions.configure<com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget>("android") { namespace = "app.ultima.data"; compileSdk = 36; minSdk = 26 }
 if (providers.gradleProperty("enableIos").orNull == "true") { iosArm64(); iosSimulatorArm64() }
 sourceSets {
 commonMain.dependencies { implementation(project(":shared:domain"))
implementation(project(":shared:protocol"))
implementation(libs.coroutines)
implementation(libs.serialization)
implementation(libs.sql.runtime)
 }
 commonTest.dependencies { implementation(kotlin("test")) }
 jvmTest.dependencies { implementation(project(":server")); implementation(libs.ktor.netty); implementation(libs.flyway); implementation(libs.flyway.postgres); implementation(libs.postgres) }
 jvmMain.dependencies { implementation(libs.sql.jvm); implementation(libs.ktor.client.core); implementation(libs.ktor.client.java); implementation(libs.ktor.client.websockets) }
 if (providers.gradleProperty("backendOnly").orNull != "true" && providers.gradleProperty("desktopOnly").orNull != "true") getByName("androidMain").dependencies { implementation(libs.sql.android) }
 }
}
sqldelight { databases { create("UltimaDatabase") { packageName.set("app.ultima.data.db"); deriveSchemaFromMigrations.set(true) } } }

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    if (System.getenv("ULTIMA_TEST_DATABASE_URL") != null) outputs.upToDateWhen { false }
}
