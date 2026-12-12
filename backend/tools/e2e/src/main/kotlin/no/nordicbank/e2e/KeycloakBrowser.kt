@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

// Does what a browser does on Keycloak's pages: keeps cookies, follows Keycloak's redirects to itself,
// fills in the login form and accepts the consent screen when there is one.
class KeycloakBrowser(private val keycloak: String, issuer: String) {
    private val publicKeycloak = URI(issuer).let { "${it.scheme}://${it.authority}" }
    private val http = HttpClient.newBuilder()
        .cookieHandler(CookieManager(null, CookiePolicy.ACCEPT_ALL))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    /** Where Keycloak sent the browser back to the client, and whether it asked for the password on the way. */
    data class Login(val callback: String, val askedForPassword: Boolean)

    /** Opens [authorizeUrl], logs in and returns the redirect back to the client, with code, state and iss. */
    fun signIn(
        authorizeUrl: String,
        username: String,
        password: String,
        redirectUri: String,
        otpSecret: String? = null,
    ): String = login(authorizeUrl, username, password, redirectUri, otpSecret).callback

    // Like signIn, but Keycloak may send the browser straight back if it still has a session for this user. Staff
    // also get a page for the one-time code after the password, which is made from [otpSecret].
    fun login(
        authorizeUrl: String,
        username: String,
        password: String,
        redirectUri: String,
        otpSecret: String? = null,
    ): Login {
        val first = visit(authorizeUrl, redirectUri)
        if (first.callback != null) return Login(first.callback, askedForPassword = false)
        val credentials = form("username" to username, "password" to password, "credentialId" to "")
        var response = post(requireNotNull(first.page), credentials)
        if (response.statusCode() == 200 && OTP_FIELD in response.body()) {
            val secret = requireNotNull(otpSecret) { "Keycloak asked $username for a one-time code" }
            val page = response.body()
            val credential = Regex(
                """name="selectedCredentialId"[^>]*value="([^"]+)"""",
            ).find(page)?.groupValues?.get(1)
            val fields =
                listOf("otp" to Totp.now(secret)) + listOfNotNull(credential?.let { "selectedCredentialId" to it })
            response = post(page, form(*fields.toTypedArray()))
        }
        require(response.statusCode() == 302) { "form post failed: ${response.statusCode()}" }
        var location = response.headers().firstValue("Location").orElseThrow()

        if (!location.startsWith(redirectUri)) {
            val consentPage = open(location)
            val consentCode = Regex("""name="code" value="([^"]+)"""").find(consentPage)?.groupValues?.get(1).orEmpty()
            location = submit(consentPage, form("code" to consentCode, "accept" to "Yes"))
        }
        require(location.startsWith(redirectUri)) { "unexpected redirect to $location" }
        return Login(location, askedForPassword = true)
    }

    /**
     * A login through the BankID button: the redirect to BankID, and where it ended. That is the redirect back to
     * the client when the person is a customer, and otherwise the page Keycloak stopped on.
     */
    data class BankIdLogin(val toBankId: String, val callback: String?, val page: String?)

    /** Opens [authorizeUrl], picks BankID on the login page and logs in there as [nnin]. */
    fun bankIdLogin(authorizeUrl: String, nnin: String, password: String, redirectUri: String): BankIdLogin {
        val loginPage = requireNotNull(visit(authorizeUrl, redirectUri).page) { "no login page" }
        val button = Regex("""href="([^"]*/broker/bankid/login[^"]*)"""").find(loginPage)?.groupValues?.get(1)
            ?: error("no BankID button on the login page")
        val toBankId = get(internal(button.replace("&amp;", "&"))).headers().firstValue("Location").orElseThrow()
        val bankIdPage = open(toBankId)
        var location = submit(bankIdPage, form("username" to nnin, "password" to password, "credentialId" to ""))
        repeat(MAX_BROKER_REDIRECTS) {
            if (location.startsWith(redirectUri)) return BankIdLogin(toBankId, location, null)
            val response = get(internal(location))
            if (response.statusCode() != 302) return BankIdLogin(toBankId, null, response.body())
            location = response.headers().firstValue("Location").orElseThrow()
        }
        error("too many redirects after the BankID login")
    }

    private class Stop(val page: String?, val callback: String?)

    // Follows Keycloak's redirects to itself. Stops at a page, or at the redirect back to the client.
    private fun visit(start: String, redirectUri: String): Stop {
        var response = get(internal(start))
        repeat(MAX_REDIRECTS) {
            val location = response.headers().firstValue("Location").orElse("")
            if (response.statusCode() == 302) {
                if (location.startsWith(redirectUri)) return Stop(null, location)
                response = get(internal(location))
            }
        }
        require(response.statusCode() == 200) { "could not open $start: ${response.statusCode()}" }
        return Stop(response.body(), null)
    }

    // GET that follows Keycloak's redirects to itself (it sets cookies on the way) and returns the HTML.
    private fun open(start: String): String {
        var response = get(internal(start))
        repeat(MAX_REDIRECTS) {
            if (response.statusCode() == 302) {
                response = get(internal(response.headers().firstValue("Location").orElseThrow()))
            }
        }
        require(response.statusCode() == 200) { "could not open $start: ${response.statusCode()}" }
        return response.body()
    }

    // Posts the page's form back to Keycloak (login or consent) and returns where it redirects to.
    // Other forms on the page, like the language picker, don't post to login-actions and are skipped.
    private fun submit(page: String, body: String): String {
        val response = post(page, body)
        require(response.statusCode() == 302) { "form post failed: ${response.statusCode()}" }
        return response.headers().firstValue("Location").orElseThrow()
    }

    private fun post(page: String, body: String): HttpResponse<String> {
        val action = Regex("""<form[^>]*action="([^"]*/login-actions/[^"]*)"""").find(page)?.groupValues?.get(1)
            ?: error("no Keycloak form on the page")
        val request = HttpRequest.newBuilder(URI(internal(action.replace("&amp;", "&"))))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun get(url: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI(url)).GET().build(), HttpResponse.BodyHandlers.ofString())

    // Keycloak puts its public address in pages and redirects. Inside Docker we have to use the internal one.
    private fun internal(url: String) =
        if (url.startsWith("/")) "$keycloak$url" else url.replace(publicKeycloak, keycloak)

    private fun form(vararg fields: Pair<String, String>) =
        fields.joinToString("&") { "${it.first}=${URLEncoder.encode(it.second, Charsets.UTF_8)}" }

    private companion object {
        const val MAX_REDIRECTS = 3
        const val MAX_BROKER_REDIRECTS = 6
        const val OTP_FIELD = """name="otp""""
    }
}
