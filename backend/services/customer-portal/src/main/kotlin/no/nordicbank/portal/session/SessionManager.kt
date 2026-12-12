package no.nordicbank.portal.session

import no.nordicbank.portal.oidc.IdClaims
import no.nordicbank.portal.oidc.IdentityProvider
import no.nordicbank.portal.oidc.OidcException
import no.nordicbank.portal.oidc.Scopes
import no.nordicbank.portal.oidc.Tokens
import org.slf4j.LoggerFactory
import java.time.Clock

/**
 * Looks up the caller's session and makes sure the access token in it can be used: not about to expire, and
 * bound to the key the portal has now. Otherwise they are refreshed. If that fails the session is ended.
 */
class SessionManager(
    private val sessions: Sessions,
    private val identity: IdentityProvider,
    private val dpopThumbprint: String,
    private val clock: Clock = Clock.systemUTC(),
    private val staff: Boolean = false,
) {
    private val log = LoggerFactory.getLogger(SessionManager::class.java)

    suspend fun current(id: String?): Session? {
        val session = id?.let { sessions.find(it) }
        return when {
            id == null || session == null -> null
            session.boundTo == dpopThumbprint && session.accessExpiresAt > clock.instant().epochSecond + MARGIN ->
                session
            else -> refreshed(id, session)
        }
    }

    /**
     * The token from the code exchange has both services as audience. It is never sent anywhere. The session
     * gets one token per service from narrowed refreshes. Throws [OidcException] if Keycloak refuses.
     */
    suspend fun newSession(claims: IdClaims, tokens: Tokens): Session {
        val narrowed = narrowed(tokens.refreshToken)
        return Session(
            subject = claims.subject,
            name = claims.name,
            accountToken = narrowed.account.accessToken,
            ledgerToken = narrowed.ledger.accessToken,
            refreshToken = narrowed.apps.refreshToken,
            accessExpiresAt = narrowed.expiresAt,
            boundTo = dpopThumbprint,
            appsToken = narrowed.apps.accessToken,
        )
    }

    private suspend fun refreshed(id: String, session: Session): Session? {
        val narrowed = try {
            narrowed(session.refreshToken)
        } catch (e: OidcException) {
            log.info("Refresh failed, ending session: {}", e.message)
            null
        }
        if (narrowed == null) {
            sessions.end(id)
            return null
        }
        val updated = session.copy(
            accountToken = narrowed.account.accessToken,
            ledgerToken = narrowed.ledger.accessToken,
            refreshToken = narrowed.apps.refreshToken,
            accessExpiresAt = narrowed.expiresAt,
            boundTo = dpopThumbprint,
            appsToken = narrowed.apps.accessToken,
        )
        sessions.save(id, updated)
        return updated
    }

    // The refresh token keeps the login's full scope, so the second refresh can use the one from the first.
    // That way it also works if Keycloak is set to allow each refresh token only once.
    private suspend fun narrowed(refreshToken: String): Narrowed {
        // Staff only have account-service. The other tokens stay empty and are never sent.
        if (staff) {
            val account = identity.refresh(refreshToken, Scopes.STAFF_LOGIN)
            val none =
                Tokens(
                    accessToken = "",
                    refreshToken = account.refreshToken,
                    idToken = null,
                    expiresInSeconds = account.expiresInSeconds,
                )
            return Narrowed(account, none, none, clock.instant().epochSecond + account.expiresInSeconds)
        }
        val account = identity.refresh(refreshToken, Scopes.ACCOUNT_SERVICE)
        val ledger = identity.refresh(account.refreshToken, Scopes.LEDGER_SERVICE)
        val apps = identity.refresh(ledger.refreshToken, Scopes.CONSENTS)
        val lifetime = minOf(account.expiresInSeconds, ledger.expiresInSeconds, apps.expiresInSeconds)
        return Narrowed(account, ledger, apps, clock.instant().epochSecond + lifetime)
    }

    private class Narrowed(val account: Tokens, val ledger: Tokens, val apps: Tokens, val expiresAt: Long)

    private companion object {
        // Refresh a little early so a token doesn't expire on its way to a service.
        const val MARGIN = 30L
    }
}
