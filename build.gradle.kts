plugins {
    alias(libs.plugins.kmp) apply false
    alias(libs.plugins.jvm) apply false
    alias(libs.plugins.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.android.kmp) apply false
    alias(libs.plugins.android.app) apply false
    alias(libs.plugins.sqldelight) apply false
}
allprojects { group = "app.ultima" + path.substringBeforeLast(':').replace(':', '.'); version = "0.1.0" }
