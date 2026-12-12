plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

application {
    mainClass.set("io.ktor.server.netty.EngineMain")
    applicationName = "service"
}

// The React app in web/ is built by npm in docker/portal.Dockerfile, not by Gradle.
dependencies {
    implementation(project(":libs:ktor-security"))
    implementation(project(":libs:service-kit"))
    implementation(project(":libs:kafka-kit"))
    implementation(libs.ktor.server.netty)
    implementation(libs.logback.classic)
    implementation(libs.lettuce)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
    testImplementation(testFixtures(project(":libs:ktor-security")))
}
