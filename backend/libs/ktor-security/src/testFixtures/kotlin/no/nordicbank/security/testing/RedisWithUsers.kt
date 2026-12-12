package no.nordicbank.security.testing

import no.nordicbank.security.redis.RedisConnection
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.MountableFile
import java.io.File
import java.nio.file.Files

val dockerAvailable: Boolean by lazy {
    runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false)
}

/**
 * Redis started with infra/redis/start.sh and certificates from infra/certs/make-certs.sh, so the tests get the
 * same TLS, users and ACLs as docker compose. Log in with [connection].
 */
class RedisWithUsers : AutoCloseable {
    private val certs = Files.createTempDirectory("redis-certs").toFile()
    private val container = GenericContainer(TestImages.REDIS).withExposedPorts(PORT)

    val url: String get() = "rediss://${container.host}:${container.getMappedPort(PORT)}"

    val caFile: String get() = File(certs, "ca.crt").path

    fun start() = apply {
        makeCerts(container.host)
        container
            .withCopyFileToContainer(MountableFile.forHostPath(repoFile("infra/redis/start.sh").path), "/start.sh")
            .withCopyToContainer(Transferable.of(File(certs, "redis.crt").readBytes()), "/certs/redis.crt")
            .withCopyToContainer(Transferable.of(File(certs, "redis.key").readBytes()), "/certs/redis.key")
            .withCopyToContainer(Transferable.of(File(certs, "ca.crt").readBytes()), "/certs/ca.crt")
            .withCommand("sh", "/start.sh")
            .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1))
            .start()
    }

    /** Logs in as [user] with its certificate. */
    fun connection(user: String) = RedisConnection(url, File(certs, "$user.pem").path, caFile)

    /** TLS, but no certificate, so no user. */
    fun withoutCertificate() = RedisConnection(url, caFile = caFile)

    override fun close() {
        container.close()
        certs.deleteRecursively()
    }

    private fun makeCerts(host: String) {
        val name = if (host.isIpAddress()) "IP:$host" else "DNS:$host"
        GenericContainer(TestImages.KAFKA)
            .withCreateContainerCmdModifier { it.withUser("0").withEntrypoint("sh") }
            .withCopyFileToContainer(MountableFile.forHostPath(repoFile("infra/certs/make-certs.sh").path), "/m.sh")
            .withEnv("EXTRA_SERVER_NAMES", name)
            .withEnv("TLS_STORE_PASSWORD", "test-store")
            .withCommand("-c", "sh /m.sh && sleep 600")
            .waitingFor(Wait.forLogMessage(".*certificates made.*", 1))
            .use { maker ->
                maker.start()
                fun copy(from: String, to: String) = maker.copyFileFromContainer(from, File(certs, to).path)
                copy("/out/redis/redis.crt", "redis.crt")
                copy("/out/redis/redis.key", "redis.key")
                copy("/out/redis/ca.crt", "ca.crt")
                USERS.forEach { copy("/out/$it/client.pem", "$it.pem") }
            }
    }

    private companion object {
        const val PORT = 6379
        val USERS = listOf("account-service", "ledger-service", "customer-portal", "e2e")

        fun String.isIpAddress() = all { it.isDigit() || it == '.' } || contains(':')

        // Tests run from the module's directory, so look upwards for the repository root.
        fun repoFile(path: String): File = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, path) }
            .first { it.isFile }
    }
}
