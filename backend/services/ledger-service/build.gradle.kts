plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

application {
    mainClass.set("io.ktor.server.netty.EngineMain")
    applicationName = "service"
}

dependencies {
    implementation(project(":libs:ktor-security"))
    implementation(project(":libs:service-kit"))
    implementation(libs.ktor.server.netty)
    implementation(libs.logback.classic)
    implementation(libs.jooq)
    implementation(project(":libs:kafka-kit"))

    testImplementation(testFixtures(project(":libs:ktor-security")))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
    testImplementation(libs.mockk)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
}
