plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass.set("no.nordicbank.dlt.MainKt")
    applicationName = "service"
}

dependencies {
    api(project(":libs:kafka-kit"))
    implementation(libs.logback.classic)

    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(testFixtures(project(":libs:ktor-security")))
}
