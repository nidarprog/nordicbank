@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import com.nimbusds.jose.util.JSONArrayUtils
import com.nimbusds.jwt.SignedJWT
import no.nordicbank.kafka.KafkaConnection
import no.nordicbank.security.dpop.DpopKey
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.system.exitProcess

// End-to-end checks against a running stack. Run with: docker compose run --rm --use-aliases e2e

internal fun env(name: String, default: String) = System.getenv(name) ?: default

internal val keycloak = env("KEYCLOAK_URL", "https://localhost:8443")
internal val accounts = env("ACCOUNT_SERVICE_URL", "https://localhost:8081")
internal val accountsPublic = env("ACCOUNT_SERVICE_PUBLIC_URL", "https://localhost:8081")
internal val issuer = env("KEYCLOAK_ISSUER", "https://localhost:8443/realms/nordicbank")

// Must match jwks.url on the fintech client in the realm file.
private val fintechJwks = env("FINTECH_JWKS_URL", "https://e2e:8443/.well-known/jwks.json")
internal val tlsKeyStore = env("TLS_KEYSTORE", "/certs/server.p12")
internal val tlsStorePassword = env("TLS_STORE_PASSWORD", "tls-store-dev")

internal val ledger = env("LEDGER_SERVICE_URL", "https://localhost:8082")
internal val ledgerPublic = env("LEDGER_SERVICE_PUBLIC_URL", "https://localhost:8082")
internal val kafkaConnection = KafkaConnection.fromEnv("localhost:29092")
internal val redisAddress = env("REDIS_ADDRESS", "localhost:6379")
internal val redisCaFile = env("REDIS_CA_FILE", "ca.crt")
internal val postgresAddress = env("POSTGRES_ADDRESS", "localhost:5432")
internal val portal = env("PORTAL_URL", "https://localhost:3000")
internal val portalPublic = env("PORTAL_PUBLIC_URL", "https://localhost:3000")
internal val portalBackend = env("PORTAL_BACKEND_URL", "https://localhost:3000")
internal val support = env("SUPPORT_URL", "https://localhost:3003")
internal val supportPublic = env("SUPPORT_PUBLIC_URL", "https://localhost:3003")
internal val jaeger = env("JAEGER_URL", "https://localhost:16686")
internal val jaegerOtlp = env("JAEGER_OTLP_URL", "https://localhost:4318")
internal val prometheus = env("PROMETHEUS_URL", "https://localhost:9090")
internal val grafana = env("GRAFANA_URL", "https://localhost:3001")
internal val grafanaPassword = env("GRAFANA_ADMIN_PASSWORD", "grafana-dev")
internal val mailpit = env("MAILPIT_URL", "https://localhost:8025")

private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
private var failures = 0
private var number = 0

// The server for the fintech key keeps the JVM alive, so anything that goes wrong outside a check has to end
// the run itself, or "docker compose run tests" waits for e2e forever.
fun main() {
    try {
        runChecks()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        println("e2e stopped after $number checks: ${e.stackTraceToString()}")
        exitProcess(1)
    }
}

private fun runChecks() {
    val accountsUrl = "$accountsPublic/accounts"
    val fintech = FintechClient(keycloak, issuer)
    serveJwks(URI(fintechJwks).port, fintech.publicJwks(), File(tlsKeyStore), tlsStorePassword.toCharArray())
    // Keycloak finds this container by its service name only when it was started with --use-aliases.
    if (runCatching { get(fintechJwks).statusCode() }.getOrNull() != 200) {
        println("Keycloak can't reach the fintech key at $fintechJwks. Run: docker compose run --rm --use-aliases e2e")
        exitProcess(1)
    }
    fun login(username: String, key: DpopKey, scope: String = "openid") =
        fintech.login(username, passwordFor(username), key, scope)

    check("account-service is ready") { get("$accounts/health/ready").statusCode() == 200 }
    check("request without token is rejected") { get("$accounts/accounts").statusCode() == 401 }

    val kariKey = DpopKey()
    // Kari lets the fintech make payments for her. Ola only lets it read.
    val kariLogin = login("kari.nordmann", kariKey, "openid payments")
    val kari = kariLogin.accountService
    check("fintech login with PAR, PKCE and private_key_jwt gives a token bound to the client's key") {
        val jkt = SignedJWT.parse(kari).jwtClaimsSet.getJSONObjectClaim("cnf")?.get("jkt")
        jkt == kariKey.thumbprint
    }

    val proof = kariKey.proof("GET", accountsUrl, kari)
    check("kari sees her two accounts") {
        val response = get("$accounts/accounts", "DPoP $kari", proof)
        response.statusCode() == 200 && JSONArrayUtils.parse(response.body()).size == 2
    }
    check("replayed proof is rejected") { get("$accounts/accounts", "DPoP $kari", proof).statusCode() == 401 }
    check("bound token sent as Bearer is rejected") {
        get("$accounts/accounts", "Bearer $kari", kariKey.proof("GET", accountsUrl, kari)).statusCode() == 401
    }
    check("stolen token used with another key is rejected") {
        get("$accounts/accounts", "DPoP $kari", DpopKey().proof("GET", accountsUrl, kari)).statusCode() == 401
    }
    check("proof made for another URL is rejected") {
        val wrong = kariKey.proof("GET", "$accountsPublic/payments", kari)
        get("$accounts/accounts", "DPoP $kari", wrong).statusCode() == 401
    }

    val olaKey = DpopKey()
    val olaLogin = login("ola.nordmann", olaKey)
    val ola = olaLogin.accountService
    check("ola only sees his own account") {
        val response = get("$accounts/accounts", "DPoP $ola", olaKey.proof("GET", accountsUrl, ola))
        val ibans = JSONArrayUtils.parse(response.body()).map { (it as Map<*, *>)["iban"] }
        response.statusCode() == 200 && ibans == listOf("NO0300000000033")
    }
    check("a customer can't read every account's balance") {
        val url = "$accountsPublic/internal/balances"
        get("$accounts/internal/balances", "DPoP $ola", olaKey.proof("GET", url, ola)).statusCode() == 403
    }

    audienceChecks(kariLogin, kariKey)

    check("fintech client cannot start login without PAR") {
        val response = get(
            "$keycloak/realms/nordicbank/protocol/openid-connect/auth?client_id=fintech-simulator" +
                "&response_type=code&scope=openid&redirect_uri=" + encode("https://localhost:3002/callback") +
                "&code_challenge=E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM&code_challenge_method=S256",
        )
        response.statusCode() == 400 && response.body().contains("PAR request_uri not included")
    }

    check("PAR without client authentication is rejected") { fintech.parStatus(withAssertion = false) == 401 }
    check("PAR without a PKCE challenge is rejected") { fintech.parStatus(withChallenge = false) == 400 }

    kafkaChecks()
    redisChecks()
    postgresChecks()

    val kariCustomer = Customer(kari, kariKey, kariLogin.ledgerService)
    val olaCustomer = Customer(ola, olaKey, olaLogin.ledgerService)
    val freshKari = {
        val again = login("kari.nordmann", kariKey, "openid payments")
        Customer(again.accountService, kariKey, again.ledgerService)
    }
    val paymentEvent = paymentChecks(kariCustomer, olaCustomer, freshKari)
    ledgerChecks(kariCustomer, olaCustomer, paymentEvent)
    auditChecks(kariCustomer)
    rateLimitChecks(olaCustomer)
    tracingChecks(kariCustomer)
    metricsChecks()
    portalChecks(fintech, kariKey, kariLogin.refreshToken)
    supportChecks(kariCustomer)
    bankIdChecks()
    openBaoChecks()

    println(if (failures == 0) "all $number checks passed" else "$failures of $number checks failed")
    exitProcess(if (failures == 0) 0 else 1)
}

// Each token names one service as audience, and the other service turns it away.
private fun audienceChecks(login: Login, key: DpopKey) {
    fun audience(token: String) = SignedJWT.parse(token).jwtClaimsSet.audience
    check("the login itself gives a token for both services, which the client doesn't use") {
        audience(login.fromCodeExchange).toSet() == setOf("account-service", "ledger-service")
    }
    check("each service gets a token with only itself as audience") {
        audience(login.accountService) == listOf("account-service") &&
            audience(login.ledgerService) == listOf("ledger-service")
    }
    check("the ledger's token is refused by account-service") {
        val token = login.ledgerService
        val url = "$accountsPublic/accounts"
        get("$accounts/accounts", "DPoP $token", key.proof("GET", url, token)).statusCode() == 401
    }
    check("account-service's token is refused by the ledger") {
        val token = login.accountService
        val url = "$ledgerPublic/ledger/accounts"
        get("$ledger/ledger/accounts", "DPoP $token", key.proof("GET", url, token)).statusCode() == 401
    }
    check("the ledger's token can't make payments") {
        "payments" !in SignedJWT.parse(login.ledgerService).jwtClaimsSet.getStringClaim("scope").split(" ")
    }
}

internal fun check(name: String, block: () -> Boolean) {
    number++
    val passed = runCatching(block).getOrElse {
        println("  error: ${it.message}")
        false
    }
    if (!passed) failures++
    println("${if (passed) "ok" else "not ok"} $number - $name")
}

// The test users' passwords are in .env, the same place Keycloak gets them from when it imports the realm.
private val passwordVariables = mapOf(
    "kari.nordmann" to "KARI_PASSWORD",
    "ola.nordmann" to "OLA_PASSWORD",
    "drift.admin" to "DRIFT_ADMIN_PASSWORD",
    "stotte.per" to "STOTTE_PASSWORD",
    "tilsyn.anne" to "TILSYN_PASSWORD",
)

internal fun passwordFor(username: String): String {
    val variable = requireNotNull(passwordVariables[username]) { "no password variable for $username" }
    return requireNotNull(System.getenv(variable)) { "$variable isn't set" }
}

// The secrets behind the staff's one-time codes. Keycloak gets the same ones when it imports the realm.
private val otpVariables = mapOf("stotte.per" to "STOTTE_OTP", "tilsyn.anne" to "TILSYN_OTP")

internal fun otpFor(username: String): String {
    val variable = requireNotNull(otpVariables[username]) { "no one-time code for $username" }
    return requireNotNull(System.getenv(variable)) { "$variable isn't set" }
}

internal fun get(url: String, authorization: String? = null, dpop: String? = null): HttpResponse<String> {
    val request = HttpRequest.newBuilder(URI(url)).GET().apply {
        if (authorization != null) header("Authorization", authorization)
        if (dpop != null) header("DPoP", dpop)
    }.build()
    return http.send(request, HttpResponse.BodyHandlers.ofString())
}

private fun encode(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
