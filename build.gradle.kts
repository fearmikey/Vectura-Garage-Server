plugins {
    kotlin("jvm") version "2.4.21"
    application
}

group = "com.fearmikey.garageserver"
// The one place the server version lives: shown in the page footer and sent as serverVersion by
// /api/sync/v1/info (written to version.properties below). Keep it equal to the release tag.
version = "1.0.0"

repositories {
    mavenCentral()
}

val ktor = "3.6.2"

dependencies {
    implementation("io.ktor:ktor-server-core-jvm:$ktor")
    implementation("io.ktor:ktor-server-netty-jvm:$ktor")
    implementation("io.ktor:ktor-server-html-builder-jvm:$ktor")
    implementation("io.ktor:ktor-server-sessions-jvm:$ktor")
    implementation("io.ktor:ktor-server-status-pages-jvm:$ktor")
    implementation("io.ktor:ktor-server-default-headers-jvm:$ktor")
    implementation("io.ktor:ktor-server-forwarded-header-jvm:$ktor")
    implementation("io.ktor:ktor-server-call-logging-jvm:$ktor")
    implementation("io.ktor:ktor-server-auto-head-response-jvm:$ktor")
    implementation("org.xerial:sqlite-jdbc:3.54.1.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("ch.qos.logback:logback-classic:1.6.8")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktor")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("com.fearmikey.garageserver.MainKt")
    // Photo thumbnails use java.awt without a display (ImageVariants).
    applicationDefaultJvmArgs = listOf("-Djava.awt.headless=true")
}

// Room schema exports, read at runtime to build the dashboard database from the sync store.
tasks.processResources {
    from("schema") { into("schema") }
    val serverVersion = project.version.toString()
    inputs.property("serverVersion", serverVersion)
    filesMatching("version.properties") { expand("serverVersion" to serverVersion) }
}

tasks.test {
    useJUnitPlatform()
}
