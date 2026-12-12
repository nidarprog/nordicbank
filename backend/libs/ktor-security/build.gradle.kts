plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(libs.ktor.server.core)
    api(libs.ktor.server.auth)
    api(libs.ktor.server.auth.jwt)
    api(libs.nimbus.jose)
    implementation(libs.lettuce)
    implementation(project(":libs:service-kit"))

    testFixturesImplementation(libs.testcontainers.core)

    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.opentelemetry.sdk.testing)
}
