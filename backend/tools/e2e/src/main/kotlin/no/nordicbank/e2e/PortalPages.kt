@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONObjectUtils
import no.nordicbank.security.dpop.DpopKey
import java.util.UUID

// The portal's newer pages: the notice when money comes in, saved payees and the apps with access.

// Kari has the portal open while Ola pays her from his. Moving money between her own accounts is no news.
internal fun portalIncomingChecks(kari: PortalBrowser): PortalBrowser {
    fun payment(from: String, amount: String) =
        """{"fromIban":"$from","toIban":"$KARI_CHECKING","amount":"$amount","currency":"NOK"}"""

    val ola = PortalBrowser(portal).apply { logIn("ola.nordmann") }
    val stream = kari.events()
    check("the portal opens an event stream for kari") {
        stream.status == 200 && stream.next(": open", 5) != null
    }
    check("money from ola shows up in kari's open portal within seconds") {
        val paid = ola.payWhenAllowed(payment(OLA_CHECKING, "3.00")) == 201
        val data = stream.next("data:", 15).orEmpty()
        paid &&
            """"fromIban":"$OLA_CHECKING"""" in data &&
            """"toIban":"$KARI_CHECKING"""" in data &&
            """"amount":{"amount":"3.00","currency":"NOK"}""" in data
    }
    check("kari moving money between her own accounts gives no notice, the next one is ola's") {
        val paid = kari.pay(payment(KARI_SAVINGS, "1.00"), UUID.randomUUID().toString()).statusCode() == 201 &&
            ola.payWhenAllowed(payment(OLA_CHECKING, "2.00")) == 201
        val data = stream.next("data:", 15).orEmpty()
        paid && """"amount":"2.00"""" in data && stream.next("data:", 3) == null
    }
    check("ola's portal can't open a stream without the CSRF header") {
        ola.get("/api/events", csrf = false).statusCode() == 403
    }
    return ola
}

// The rate limit checks used up Ola's writes a moment ago. Wait out the window instead of failing on it.
private fun PortalBrowser.payWhenAllowed(json: String): Int {
    val first = pay(json, UUID.randomUUID().toString())
    if (first.statusCode() != 429) return first.statusCode()
    val wait = first.headers().firstValue("Retry-After").orElse("60").toLong()
    Thread.sleep((wait + 1) * 1000)
    return pay(json, UUID.randomUUID().toString()).statusCode()
}

// Kari let the fintech in at the start of the run. She sees that in the portal and takes it back, and then the
// fintech's refresh token is worth nothing.
internal fun portalAppChecks(
    browser: PortalBrowser,
    fintech: FintechClient,
    fintechKey: DpopKey,
    refreshToken: String,
) {
    check("kari sees the fintech among the apps she has let in, with what it may do") {
        val apps = browser.get("/api/apps").body()
        """"clientId":"fintech-simulator"""" in apps && "Make payments from your accounts" in apps
    }
    check("the fintech can still refresh kari's tokens before she withdraws its access") {
        fintech.refreshStatus(fintechKey, refreshToken) == 200
    }
    check("kari withdraws the fintech's access in the portal") {
        browser.delete("/api/apps/fintech-simulator").statusCode() == 204 &&
            "fintech-simulator" !in browser.get("/api/apps").body()
    }
    check("after that keycloak refuses the fintech's refresh token") {
        fintech.refreshStatus(fintechKey, refreshToken) == 400
    }
}

// Kari saves Ola as a payee. Ola can't touch it, and the change is in Kari's activity log.
internal fun portalPayeeChecks(kari: PortalBrowser, ola: PortalBrowser) {
    val olaPayee = """{"name":"Ola Nordmann","iban":"$OLA_CHECKING"}"""
    val added = kari.post("/api/payees", olaPayee)
    val id = runCatching { JSONObjectUtils.parse(added.body())["id"] as String }.getOrNull().orEmpty()
    check("kari saves ola as a payee in the portal, once") {
        added.statusCode() == 201 && id.isNotEmpty() && kari.post("/api/payees", olaPayee).statusCode() == 409
    }
    check("kari sees the payee, and ola doesn't") {
        """"iban":"$OLA_CHECKING"""" in kari.get("/api/payees").body() &&
            ola.get("/api/payees").body() == "[]"
    }
    check("ola can't remove kari's payee") { ola.delete("/api/payees/$id").statusCode() == 404 }
    check("kari removes the payee, and both changes are in her activity log") {
        val removed = kari.delete("/api/payees/$id").statusCode() == 204
        val activity = kari.get("/api/activity").body()
        removed &&
            kari.get("/api/payees").body() == "[]" &&
            """"action":"payee_added"""" in activity &&
            """"action":"payee_removed"""" in activity
    }
}
