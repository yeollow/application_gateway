plugins {
    kotlin("jvm") version "2.2.21"
    application
}

group = "kop.project"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.0")

    implementation("ch.qos.logback:logback-classic:1.5.3")
    implementation("org.slf4j:slf4j-api:2.0.12")

    // Prometheus metrics
    implementation("io.prometheus:prometheus-metrics-core:1.3.6")
    implementation("io.prometheus:prometheus-metrics-instrumentation-jvm:1.3.6")
    implementation("io.prometheus:prometheus-metrics-exporter-httpserver:1.3.6")


}

application {
    mainClass.set("gateway.GatewayApplicationKt")
}

kotlin {
    jvmToolchain(21)
}

tasks.test {
    useJUnitPlatform()
}