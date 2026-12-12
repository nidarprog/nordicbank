package no.nordicbank.portal.web

import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.response.header
import io.ktor.server.response.respond
import java.time.Duration

const val SESSION_COOKIE = "nb_session"
const val LOGIN_COOKIE = "nb_login"
const val STAFF_SESSION_COOKIE = "nb_staff_session"
const val STAFF_LOGIN_COOKIE = "nb_staff_login"
const val CSRF_HEADER = "X-CSRF"

// The page only loads its own script and styles and only talks to its own origin.
private const val CSP = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; " +
    "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'"

val SecurityHeaders = createApplicationPlugin("SecurityHeaders") {
    onCall { call ->
        call.response.header("Content-Security-Policy", CSP)
        call.response.header("X-Frame-Options", "DENY")
    }
}

/**
 * HttpOnly so scripts on the page can't read it. SameSite=Lax so it still comes along when Keycloak sends the
 * browser back to /callback. [maxAge] null makes it a browser session cookie.
 */
fun ApplicationCall.setCookie(name: String, value: String, secure: Boolean, maxAge: Duration? = null) {
    response.cookies.append(
        Cookie(
            name = name,
            value = value,
            encoding = CookieEncoding.RAW,
            maxAge = maxAge?.seconds?.toInt(),
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

fun ApplicationCall.clearCookie(name: String) {
    response.cookies.append(
        Cookie(name, "", maxAge = 0, path = "/", httpOnly = true, extensions = mapOf("SameSite" to "Lax")),
    )
}

/**
 * Guards everything that uses the session cookie except the login redirects. A form or link on another site
 * can't add a custom header, and a script on another origin that tries needs a CORS preflight, which the portal
 * never answers. Sec-Fetch-Site is checked too when the browser sends it.
 */
suspend fun ApplicationCall.requireSameOrigin(): Boolean {
    val site = request.headers["Sec-Fetch-Site"]
    val allowed = request.headers[CSRF_HEADER] == "1" && (site == null || site == "same-origin")
    if (!allowed) respond(HttpStatusCode.Forbidden, mapOf("error" to "forbidden"))
    return allowed
}
