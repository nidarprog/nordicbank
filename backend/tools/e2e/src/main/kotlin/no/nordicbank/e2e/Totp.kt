package no.nordicbank.e2e

import java.nio.ByteBuffer
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// The one-time code an authenticator app would show (RFC 6238): HMAC-SHA1 over the 30 second step, six digits.
// Keycloak keeps the secret as text and uses its bytes as the key, so that is what this does too.
internal object Totp {
    private const val STEP_SECONDS = 30L
    private const val DIGITS = 6
    private const val MODULO = 1_000_000

    fun now(secret: String, at: Instant = Instant.now()): String {
        val step = at.epochSecond / STEP_SECONDS
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA1")) }
        val hash = mac.doFinal(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(step).array())
        val offset = hash.last().toInt() and 0x0f
        val binary = ByteBuffer.wrap(hash, offset, Int.SIZE_BYTES).int and 0x7fffffff
        return (binary % MODULO).toString().padStart(DIGITS, '0')
    }
}
