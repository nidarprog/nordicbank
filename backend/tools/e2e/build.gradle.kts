plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application {
    mainClass.set("no.nordicbank.e2e.MainKt")
    applicationName = "service"
}

dependencies {
    implementation(project(":libs:ktor-security"))
    implementation(project(":tools:dlt-replay"))
    implementation(libs.kafka.clients)
    implementation(libs.postgresql)
}
