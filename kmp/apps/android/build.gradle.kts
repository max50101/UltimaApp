plugins { alias(libs.plugins.android.app); alias(libs.plugins.compose.compiler) }
android {
 namespace = "app.ultima.android"; compileSdk = 36
 defaultConfig { applicationId = "app.ultima.android"; minSdk = 26; targetSdk = 36; versionCode = 1; versionName = "0.1.0" }
 buildFeatures { compose = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_21; targetCompatibility = JavaVersion.VERSION_21 }
}
dependencies {
 implementation(project(":shared:domain")); implementation(project(":shared:data")); implementation(project(":shared:presentation")); implementation(project(":shared:ui")); implementation(project(":platform:android"))
 implementation(libs.activity.compose)
 implementation(libs.lifecycle.runtime.compose)
 implementation(libs.lifecycle.viewmodel.compose)
 implementation(libs.coroutines); implementation(libs.sql.android)
}
