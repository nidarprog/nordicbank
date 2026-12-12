plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// What every Ktor service here sets up the same way: HTTP headers, request ids, error handling,
// health endpoints, the database pool, Flyway and our own metrics.
dependencies {
    api(libs.ktor.server.core)
    api(libs.ktor.server.content.negotiation)
    api(libs.ktor.server.status.pages)
    api(libs.ktor.server.call.logging)
    api(libs.ktor.server.call.id)
    api(libs.ktor.server.default.headers)
    api(libs.ktor.serialization.kotlinx.json)
    api(libs.hikari)
    api(libs.opentelemetry.api)
    implementation(libs.postgresql)
    implementation(libs.flyway.core)
    implementation(libs.flyway.postgresql)

    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
}
