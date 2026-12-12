plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// How the services and tools log in to Kafka.
dependencies {
    api(libs.kafka.clients)

    testImplementation(libs.kotest.runner)
    testImplementation(libs.kotest.assertions)
}
