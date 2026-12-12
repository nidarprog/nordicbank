package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils

// The simulator's test persons. Kari and Ola are linked to their customers in the realm file, the third one
// has BankID but no account in the bank.
private const val KARI_NNIN = "14838540296"
private const val NOT_A_CUSTOMER_NNIN = "02869262571"

private val bankIdPassword = env("BANKID_TEST_PASSWORD", "")

// Logging in to the portal with BankID, through the simulator realm. Keycloak sits between them as broker,
// so the portal and the FAPI flow are the same as with a password.
internal fun bankIdChecks() {
    val kari = PortalBrowser(portal)
    val authorize = kari.get("/login", csrf = false).headers().firstValue("Location").orElseThrow()
    val login = KeycloakBrowser(keycloak, issuer)
        .bankIdLogin(authorize, KARI_NNIN, bankIdPassword, "$portalPublic/callback")

    check("the login page sends kari to BankID with PKCE, and asks BankID for a new login every time") {
        login.toBankId.contains("code_challenge_method=S256") && login.toBankId.contains("prompt=login")
    }
    check("kari logs in to the portal with BankID and sees her own accounts, not ola's") {
        val callback = requireNotNull(login.callback) { "BankID didn't lead back to the portal" }
        kari.get(callback.removePrefix(portalPublic), csrf = false)
        val ibans = JSONArrayUtils.parse(kari.get("/api/accounts").body()).map { (it as Map<*, *>)["iban"] }
        KARI_CHECKING in ibans && OLA_CHECKING !in ibans
    }
    check("someone with BankID who isn't a customer is turned away") {
        val stranger = PortalBrowser(portal)
        val start = stranger.get("/login", csrf = false).headers().firstValue("Location").orElseThrow()
        val refused = KeycloakBrowser(keycloak, issuer)
            .bankIdLogin(start, NOT_A_CUSTOMER_NNIN, bankIdPassword, "$portalPublic/callback")
        refused.callback == null && refused.page.orEmpty().contains("Access denied", ignoreCase = true)
    }
}
