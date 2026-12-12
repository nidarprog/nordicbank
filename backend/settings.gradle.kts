rootProject.name = "nordicbank-platform"

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

include(
    "libs:kafka-kit",
    "libs:ktor-security",
    "libs:service-kit",
    "services:account-service",
    "services:ledger-service",
    "services:customer-portal",
    "tools:e2e",
    "tools:dlt-replay",
)
