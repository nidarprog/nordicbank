package no.nordicbank.security.testing

import org.testcontainers.utility.DockerImageName

/**
 * The images the Testcontainers tests start, pinned by digest like the ones in compose.yaml. Keep the two in
 * step when Dependabot moves compose.yaml. Testcontainers doesn't recognise an image with a digest by itself,
 * so each one says what it is.
 */
object TestImages {
    val POSTGRES: DockerImageName =
        pinned("postgres:18.7", "64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328")
    val KAFKA: DockerImageName =
        pinned("apache/kafka:4.3.2", "852a0d49fc4e656b022e7f23785411802c9a088c78a7c5e39f33969de9c227a7")
    val REDIS: DockerImageName =
        pinned("redis:8.12.0", "56a1737794e36c3ebe8a4544a8ab421af3ab1a6488fb2238aec228c404933fed")

    private fun pinned(image: String, digest: String): DockerImageName =
        DockerImageName.parse("$image@sha256:$digest").asCompatibleSubstituteFor(image.substringBefore(':'))
}
