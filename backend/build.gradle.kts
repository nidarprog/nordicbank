import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.distribution.DistributionContainer
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.ktlint) apply false
}

val tracedServices = setOf(":services:account-service", ":services:ledger-service", ":services:customer-portal")

subprojects {
    group = "no.nordicbank"
    version = "0.1.0-SNAPSHOT"

    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    apply(plugin = "dev.detekt")

    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(21)
            compilerOptions {
                allWarningsAsErrors.set(true)
                freeCompilerArgs.add("-Xjsr305=strict")
            }
        }
    }

    extensions.configure<DetektExtension> {
        buildUponDefaultConfig.set(true)
        config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    }

    // Compose runs the services with the OpenTelemetry agent. The jar goes into the distribution, checked
    // against verification-metadata.xml like every other jar, instead of being downloaded in the Dockerfile.
    if (path in tracedServices) {
        plugins.withId("application") {
            val agent = configurations.create("openTelemetryAgent") { isTransitive = false }
            dependencies.add(agent.name, rootProject.libs.opentelemetry.javaagent)
            extensions.configure<DistributionContainer> {
                named("main") {
                    contents {
                        from(agent) {
                            into("agent")
                            rename { "opentelemetry-javaagent.jar" }
                        }
                    }
                }
            }
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("passed", "skipped", "failed")
            exceptionFormat = TestExceptionFormat.FULL
        }
    }
}
