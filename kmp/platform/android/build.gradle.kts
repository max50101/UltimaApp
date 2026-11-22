plugins { alias(libs.plugins.kmp); alias(libs.plugins.android.kmp) }
kotlin {
 android { namespace = "app.ultima.platform.android"; compileSdk = 36; minSdk = 26 }
 jvmToolchain(21)
 sourceSets.commonMain.dependencies { implementation(project(":shared:domain")) }
}
