plugins { alias(libs.plugins.jvm); application
}
kotlin { jvmToolchain(21)
}
application { mainClass = "app.ultima.server.MainKt" }
dependencies {
 implementation(project(":shared:protocol")); implementation(project(":shared:domain"))
 implementation(libs.ktor.netty)
 implementation(libs.ktor.content)
 implementation(libs.ktor.json)
 implementation(libs.ktor.errors)
 implementation(libs.ktor.server.websockets)
 implementation(libs.logback)
 implementation(libs.flyway)
 implementation(libs.flyway.postgres)
 implementation(libs.postgres)
 testImplementation(kotlin("test"))
 testImplementation(libs.ktor.test)
 testImplementation(libs.ktor.client.websockets)
    implementation(kotlin("stdlib-jdk8"))
}
repositories {
    mavenCentral()
}
// Database-backed checks must run whenever explicitly requested, even after a health-only run.
tasks.test {
    if (System.getenv("ULTIMA_TEST_DATABASE_URL") != null) outputs.upToDateWhen { false }
}
