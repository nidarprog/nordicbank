@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.SignedJWT
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

private val http = HttpClient.newHttpClient()

// Customer support asks in the support app to see Kari's accounts, sees nothing until she says yes in the bank's
// own app, then sees them for a while with the numbers cut down, and nothing again once she ends it. Staff log in
// with a password and a one-time code. [kari] is Kari's token from the fintech app.
internal fun supportChecks(kari: Customer) {
    val requestJson = """{"iban":"$KARI_CHECKING","reason":"Kunden ringte om en betaling","caseRef":"SAK-2001"}"""
    check("a customer can't ask for access to someone's accounts") {
        call("POST", "/support/access", kari, requestJson).statusCode() == 403
    }
    check("the support app serves its own page") {
        val page = get("$support/")
        page.statusCode() == 200 && "kundestøtte" in page.body()
    }
    check("the right password without the one-time code doesn't get into the support app") {
        runCatching { PortalBrowser(support, supportPublic).logIn("stotte.per") }.isFailure
    }

    val per = PortalBrowser(support, supportPublic).apply { logIn("stotte.per", otpFor("stotte.per")) }
    check("support logs in to the support app with password and one-time code") {
        per.get("/api/me").body() == """{"name":"Per Hansen"}"""
    }
    check("the support app has none of the customer's pages") { per.get("/api/accounts").statusCode() == 404 }

    val asked = per.post("/api/support/access", requestJson)
    val id = runCatching { JSONObjectUtils.parse(asked.body())["id"] as String }.getOrNull()
    check("support asks with an account number, a reason and a case number") { asked.statusCode() == 201 && id != null }
    check("support sees nothing before the customer says yes") {
        per.get("/api/support/access/$id/accounts").statusCode() == 403
    }

    val browser = PortalBrowser(portal).apply { logIn("kari.nordmann") }
    check("kari sees the request in the bank's app, with who asked and why") {
        val body = browser.get("/api/support-requests").body()
        id != null && id in body && "Per Hansen" in body && "SAK-2001" in body && "\"requested\"" in body
    }
    check("kari says yes in the bank's app") { browser.post("/api/support-requests/$id/grant").statusCode() == 200 }
    grantedChecks(per, id, browser)
    supervisionChecks(per, SignedJWT.parse(kari.token).jwtClaimsSet.subject)
}

// What support sees while Kari's yes holds, and that it stops when she ends it.
private fun grantedChecks(per: PortalBrowser, id: String?, browser: PortalBrowser) {
    check("support now sees kari's two accounts, with only the last four digits of each number") {
        val response = per.get("/api/support/access/$id/accounts")
        val ibans = JSONArrayUtils.parse(response.body()).map { (it as Map<*, *>)["iban"] as String }
        response.statusCode() == 200 &&
            ibans.size == 2 &&
            ibans.all { it.startsWith("*") } &&
            ibans.map { it.takeLast(4) }.toSet() == setOf(KARI_CHECKING.takeLast(4), KARI_SAVINGS.takeLast(4))
    }
    check("support sees her payments without messages and with the other account cut down") {
        val accountId = JSONArrayUtils.parse(per.get("/api/support/access/$id/accounts").body())
            .map { it as Map<*, *> }
            .first { (it["iban"] as String).endsWith(KARI_CHECKING.takeLast(4)) }["id"]
        val response = per.get("/api/support/access/$id/accounts/$accountId/payments")
        val payments = (JSONObjectUtils.parse(response.body())["payments"] as List<*>).map { it as Map<*, *> }
        response.statusCode() == 200 &&
            payments.isNotEmpty() &&
            payments.all { it["message"] == null && (it["counterpartIban"] as String).startsWith("*") }
    }
    check("kari's activity shows who in support looked, and at what") {
        val body = browser.get("/api/activity").body()
        "support_data_viewed" in body && "Per Hansen" in body && """"what":"payments"""" in body
    }
    check("when kari ends it, support sees nothing again, and that is logged too") {
        val ended = browser.post("/api/support-requests/$id/end").statusCode() == 200
        val after = per.get("/api/support/access/$id/accounts").statusCode()
        ended && after == 403 && "support_access_ended" in browser.get("/api/activity").body()
    }
    check("the audit chain still holds with support's entries in it") {
        get("$accounts/health/audit").body().contains(""""OK"""")
    }
}

// Supervision reads the whole log, including what support did, and checks the chain. Support can't.
private fun supervisionChecks(per: PortalBrowser, kariId: String) {
    val anne = PortalBrowser(support, supportPublic).apply { logIn("tilsyn.anne", otpFor("tilsyn.anne")) }
    check("supervision sees what support did with kari's data, with the hashes to check it") {
        val response = anne.get("/api/audit?person=$kariId")
        val entries = JSONArrayUtils.parse(response.body()).map { it as Map<*, *> }
        val actions = entries.map { it["action"] }.toSet()
        response.statusCode() == 200 &&
            "support_access_requested" in actions &&
            "support_data_viewed" in actions &&
            entries.all { (it["hash"] as String).length == 64 }
    }
    check("supervision checks the chain itself") { """"OK"""" in anne.get("/api/audit/check").body() }
    check("supervision can't ask for access to customers") {
        anne.post("/api/support/access", """{"iban":"$KARI_CHECKING","reason":"Bare for å se","caseRef":"SAK-3"}""")
            .statusCode() == 403
    }
    check("support can't read the audit log") { per.get("/api/audit").statusCode() == 403 }
}

private fun call(method: String, path: String, who: Customer, json: String? = null): HttpResponse<String> {
    val body = json?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
    val request = HttpRequest.newBuilder(URI(accounts + path))
        .header("Authorization", "DPoP ${who.token}")
        .header("DPoP", who.key.proof(method, accountsPublic + path, who.token))
        .apply { if (json != null) header("Content-Type", "application/json") }
        .method(method, body)
        .build()
    return http.send(request, HttpResponse.BodyHandlers.ofString())
}
