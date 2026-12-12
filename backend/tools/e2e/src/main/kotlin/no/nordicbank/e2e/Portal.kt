@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jose.util.JSONObjectUtils
import no.nordicbank.security.dpop.DpopKey
import java.math.BigDecimal
import java.net.HttpCookie
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val SESSION = "nb_session"
private const val LOGIN = "nb_login"

// The customer portal, or the support app with [public] set to its address, as a browser sees it. Cookies are
// kept by hand so the checks can look at them.
internal class PortalBrowser(private val portal: String, private val public: String = portalPublic) {
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
    val cookies = mutableMapOf<String, String>()

    fun get(path: String, csrf: Boolean = true, cookieOverride: Map<String, String>? = null) =
        send("GET", path, csrf, cookieOverride)

    fun post(path: String, cookieOverride: Map<String, String>? = null) = send("POST", path, true, cookieOverride)

    fun post(path: String, json: String) = send("POST", path, true, null) {
        header("Content-Type", "application/json")
        POST(HttpRequest.BodyPublishers.ofString(json))
    }

    fun delete(path: String) = send("DELETE", path, true, null)

    fun pay(json: String, idempotencyKey: String, csrf: Boolean = true) = send("POST", "/api/payments", csrf, null) {
        header("Idempotency-Key", idempotencyKey)
        header("Content-Type", "application/json")
        POST(HttpRequest.BodyPublishers.ofString(json))
    }

    fun put(path: String, json: String) = send("PUT", path, true, null) {
        header("Content-Type", "application/json")
        PUT(HttpRequest.BodyPublishers.ofString(json))
    }

    // A full login as [user], for a second customer next to the one the checks follow step by step. Staff also
    // type the one-time code made from [otpSecret].
    fun logIn(user: String, otpSecret: String? = null) {
        val authorize = get("/login", csrf = false).location()
        val callback = KeycloakBrowser(keycloak, issuer)
            .signIn(authorize, user, passwordFor(user), "$public/callback", otpSecret)
            .removePrefix(public)
        get(callback, csrf = false)
    }

    // Opens /api/events and reads its lines into a queue on a thread of their own.
    fun events(): EventStream {
        val request = HttpRequest.newBuilder(URI("$portal/api/events"))
            .header("X-CSRF", "1")
            .header("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofLines())
        val lines = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { runCatching { response.body().forEach { lines.add(it) } } }
        return EventStream(response.statusCode(), lines)
    }

    private fun send(
        method: String,
        path: String,
        csrf: Boolean,
        cookieOverride: Map<String, String>?,
        customize: HttpRequest.Builder.() -> Unit = {},
    ): HttpResponse<String> {
        val sent = cookieOverride ?: cookies
        val request = HttpRequest.newBuilder(URI(portal + path))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .apply {
                if (csrf) header("X-CSRF", "1")
                if (sent.isNotEmpty()) header("Cookie", sent.entries.joinToString("; ") { "${it.key}=${it.value}" })
                customize()
            }
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        // A request made with other cookies is a different browser, so its answer doesn't touch ours.
        if (cookieOverride == null) {
            response.headers().allValues("Set-Cookie").flatMap { HttpCookie.parse(it) }.forEach {
                if (it.maxAge == 0L) cookies.remove(it.name) else cookies[it.name] = it.value
            }
        }
        return response
    }
}

internal class EventStream(val status: Int, private val lines: LinkedBlockingQueue<String>) {
    // The next line that starts with [prefix], skipping the others, or null if none comes within [seconds].
    fun next(prefix: String, seconds: Long): String? {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val left = until - System.nanoTime()
            val line = if (left > 0) lines.poll(left, TimeUnit.NANOSECONDS) else null
            if (line == null || line.startsWith(prefix)) return line
        }
    }
}

private fun HttpResponse<String>.location() = headers().firstValue("Location").orElse("")

private fun HttpResponse<String>.setCookie(name: String) =
    headers().allValues("Set-Cookie").firstOrNull { it.startsWith("$name=") }.orEmpty()

internal fun portalChecks(fintech: FintechClient, fintechKey: DpopKey, fintechRefreshToken: String) {
    val browser = PortalBrowser(portal)
    check("the web container serves the page, with a strict content security policy") {
        val page = get("$portal/")
        val csp = page.headers().firstValue("Content-Security-Policy").orElse("")
        page.statusCode() == 200 && "<div id=\"root\">" in page.body() && "frame-ancestors 'none'" in csp
    }
    check("the portal backend serves no page, only its API") { get("$portalBackend/").statusCode() == 404 }
    check("portal api needs a login") { browser.get("/api/accounts").statusCode() == 401 }

    val login = browser.get("/login", csrf = false)
    val authorize = login.location()
    check("portal login uses PAR, the browser only sees client_id and request_uri") {
        val params = URI(authorize).query.orEmpty().split("&").map { it.substringBefore("=") }.toSet()
        login.statusCode() == 302 &&
            authorize.startsWith("$issuer/protocol/openid-connect/auth?") &&
            params == setOf("client_id", "request_uri")
    }

    val loginCookie = browser.cookies[LOGIN].orEmpty()
    val keycloakBrowser = KeycloakBrowser(keycloak, issuer)
    val callback = keycloakBrowser
        .signIn(authorize, "kari.nordmann", passwordFor("kari.nordmann"), "$portalPublic/callback")
        .removePrefix(portalPublic)
    val finished = browser.get(callback, csrf = false)
    val session = browser.cookies[SESSION].orEmpty()
    check("portal callback starts a session with an HttpOnly, Secure, SameSite cookie") {
        val cookie = finished.setCookie(SESSION)
        finished.statusCode() == 302 &&
            finished.location() == "/" &&
            session.isNotEmpty() &&
            cookie.contains("HttpOnly") &&
            cookie.contains("Secure") &&
            cookie.contains("SameSite=Lax")
    }

    check("kari's balances in the portal match the ledger, and no token reaches the browser") {
        val response = browser.get("/api/accounts")
        val accounts = JSONArrayUtils.parse(response.body()).map { it as Map<*, *> }
        response.statusCode() == 200 &&
            accounts.size == 2 &&
            accounts.all { it["balance"] == it["ledgerBalance"] } &&
            !response.body().contains("eyJ")
    }
    val ola = portalIncomingChecks(browser)
    portalPayeeChecks(browser, ola)
    val stepUp: () -> Unit = { stepUpLogin(browser, keycloakBrowser, "/login?step_up=1") }
    portalPaymentChecks(browser, stepUp)
    portalStepUpChecks(browser, keycloakBrowser)
    portalLimitChecks(browser, stepUp)

    portalAppChecks(browser, fintech, fintechKey, fintechRefreshToken)

    check("portal api refuses calls without the CSRF header") {
        browser.get("/api/accounts", csrf = false).statusCode() == 403
    }
    check("the same login callback can't be used twice") {
        browser.get(callback, csrf = false, mapOf(LOGIN to loginCookie)).location() == "/?login=failed"
    }
    check("after logout the old session cookie is worth nothing") {
        val current = browser.cookies[SESSION].orEmpty()
        browser.post("/logout").statusCode() == 204 &&
            browser.get("/api/accounts", cookieOverride = mapOf(SESSION to current)).statusCode() == 401
    }
}

private fun PortalBrowser.accounts() =
    JSONArrayUtils.parse(get("/api/accounts").body()).map { it as Map<*, *> }.associateBy { it["iban"] as String }

private fun Map<String, Map<*, *>>.amount(iban: String) =
    BigDecimal((getValue(iban)["balance"] as Map<*, *>)["amount"] as String)

// Payments above the limit need a recent login, and STEP_UP_MAX_AGE_SECONDS can be as short as 30, so the
// checks that pay that much log in again first.
private fun portalPaymentChecks(browser: PortalBrowser, stepUp: () -> Unit) {
    val payment = """{"fromIban":"$KARI_CHECKING","toIban":"$OLA_CHECKING","amount":"100.00","currency":"NOK",""" +
        """"message":"Fra portalen"}"""
    val key = UUID.randomUUID().toString()
    val before = browser.accounts()

    check("kari pays 100.00 to ola from the portal") { browser.pay(payment, key).statusCode() == 201 }
    check("the portal sends the same key again as a replay, and the money moves once") {
        val retry = browser.pay(payment, key)
        val after = browser.accounts()
        retry.statusCode() == 201 &&
            retry.headers().firstValue("Idempotent-Replayed").orElse("") == "true" &&
            before.amount(KARI_CHECKING) - after.amount(KARI_CHECKING) == BigDecimal("100.00")
    }
    check("a portal payment without the CSRF header is refused") {
        browser.pay(payment, UUID.randomUUID().toString(), csrf = false).statusCode() == 403
    }
    check("a refused payment comes back to the portal with the reason") {
        stepUp()
        val tooMuch = browser.pay(payment.replace("100.00", "99999999.00"), UUID.randomUUID().toString())
        tooMuch.statusCode() == 422 && tooMuch.body().contains("insufficient_funds")
    }
    check("the portal payment is the newest in kari's history, with its message") {
        val page = JSONObjectUtils.parse(browser.get("/api/accounts/$KARI_CHECKING/payments").body())
        val newest = (page["payments"] as List<*>).firstOrNull() as Map<*, *>?
        newest != null && newest["message"] == "Fra portalen" && newest["direction"] == "OUT"
    }
    check("the portal won't ask for the history of an account that isn't kari's") {
        browser.get("/api/accounts/$OLA_CHECKING/payments").statusCode() == 404
    }
    check("the ledger catches up with the portal payment") {
        (1..40).any {
            val inSync = browser.accounts().values.all { it["balance"] == it["ledgerBalance"] }
            if (!inSync) Thread.sleep(500)
            inSync
        }
    }
}

// Logs kari in to the portal through Keycloak, starting at path, and returns what Keycloak did.
private fun stepUpLogin(browser: PortalBrowser, keycloakBrowser: KeycloakBrowser, path: String): KeycloakBrowser.Login {
    val authorize = browser.get(path, csrf = false).location()
    val password = passwordFor("kari.nordmann")
    val login = keycloakBrowser.login(authorize, "kari.nordmann", password, "$portalPublic/callback")
    browser.get(login.callback.removePrefix(portalPublic), csrf = false)
    return login
}

// Kari still has a Keycloak session from the first login, so a normal login goes straight through.
// A step-up login (max_age=0) must ask for the password anyway.
private fun portalStepUpChecks(browser: PortalBrowser, keycloakBrowser: KeycloakBrowser) {
    fun logIn(path: String) = stepUpLogin(browser, keycloakBrowser, path)

    check("a normal portal login reuses the Keycloak session without asking for the password") {
        !logIn("/login").askedForPassword
    }
    val before = browser.cookies[SESSION].orEmpty()
    check("a step-up login asks for the password again even with a Keycloak session") {
        logIn("/login?step_up=1").askedForPassword
    }
    check("the step-up login replaces the old portal session") {
        val after = browser.cookies[SESSION].orEmpty()
        after.isNotEmpty() &&
            after != before &&
            browser.get("/api/accounts", cookieOverride = mapOf(SESSION to before)).statusCode() == 401
    }
    check("right after the new login kari can pay more than 10 000.00") {
        val payment = """{"fromIban":"$KARI_SAVINGS","toIban":"$OLA_CHECKING",""" +
            """"amount":"10000.01","currency":"NOK"}"""
        browser.pay(payment, UUID.randomUUID().toString()).statusCode() == 201
    }
}

// Raising the limit needs a recent login too, so it logs in again first. It ends where it started, at the
// bank's limit, so the next run starts the same way.
private fun portalLimitChecks(browser: PortalBrowser, stepUp: () -> Unit) {
    fun limit(amount: String) = browser.put("/api/payment-limit", """{"amount":"$amount"}""")

    check("kari can't set her payment limit above the bank's") {
        limit("10000.01").let { it.statusCode() == 422 && "above_bank_limit" in it.body() }
    }
    check("kari lowers her payment limit to 100.00 and the portal shows it") {
        limit("100.00").statusCode() == 200 &&
            """"limit":{"amount":"100.00"""" in browser.get("/api/payment-limit").body()
    }
    check("right after a login kari can raise it back to the bank's limit") {
        stepUp()
        limit("10000.00").statusCode() == 200
    }
}
