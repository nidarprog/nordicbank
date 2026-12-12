package no.nordicbank.portal.oidc

import com.nimbusds.jose.util.Base64URL
import java.security.MessageDigest
import java.security.SecureRandom

object RandomToken {
    private val random = SecureRandom()

    /** 256 random bits, base64url. Used for state, nonce, PKCE verifier and session ids. */
    fun next(): String = Base64URL.encode(ByteArray(TOKEN_BYTES).also { random.nextBytes(it) }).toString()

    private const val TOKEN_BYTES = 32
}

object Pkce {
    fun challenge(verifier: String): String =
        Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
            .toString()
}
