package no.nordicbank.portal.oidc

/**
 * What the portal asks Keycloak for. The login asks for both services, so the refresh token covers both. The
 * services only ever see tokens from a refresh narrowed down to one of them, so a token that leaks from one
 * service can't be used at the other.
 */
object Scopes {
    const val LOGIN = "openid payments account-service ledger-service consents"
    const val ACCOUNT_SERVICE = "openid payments account-service"

    // No payments here, the ledger only reads.
    const val LEDGER_SERVICE = "openid ledger-service"

    // Keycloak's account API, only for the customer's consents to other apps.
    const val CONSENTS = "openid consents"

    // Staff in the support app only use account-service, and can't pay.
    const val STAFF_LOGIN = "openid account-service"
}
