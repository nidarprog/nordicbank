package no.nordicbank.portal

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parseServerSetCookieHeader
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.withTimeout
import no.nordicbank.portal.events.IncomingPayments
import no.nordicbank.portal.events.PAYMENT_COMPLETED
import no.nordicbank.portal.oidc.Scopes
import no.nordicbank.portal.session.InMemorySessionStore
import no.nordicbank.portal.session.Sessions
import no.nordicbank.portal.web.CSRF_HEADER
import no.nordicbank.portal.web.IDEMPOTENCY_KEY
import no.nordicbank.portal.web.LOGIN_COOKIE
import no.nordicbank.portal.web.SESSION_COOKIE
import no.nordicbank.portal.web.STAFF_LOGIN_COOKIE
import no.nordicbank.portal.web.STAFF_SESSION_COOKIE
import no.nordicbank.security.client.ClientKeys
import no.nordicbank.security.redis.RedisConnection

class PortalRoutesTest :
    FunSpec({
        val settings = AppSettings(
            oidc = OidcSettings(ISSUER, "http://keycloak:8080", "customer-portal", "http://localhost:3000/callback"),
            accounts = ServiceUrl("unused", "unused"),
            ledger = ServiceUrl("unused", "unused"),
            redis = RedisConnection("unused"),
            secureCookies = false,
        )

        class Portal(
            val identity: FakeIdentity,
            val bank: FakeBank,
            val store: InMemorySessionStore,
            val incoming: IncomingPayments,
            val apps: FakeApps,
        )

        fun withPortal(staff: Boolean = false, block: suspend ApplicationTestBuilder.(Portal) -> Unit) =
            testApplication {
                val portal = Portal(FakeIdentity(), FakeBank(), InMemorySessionStore(), IncomingPayments(), FakeApps())
                application {
                    val sessions = Sessions(portal.store)
                    portalModule(
                        if (staff) {
                            settings.copy(
                                oidc = settings.oidc.copy(clientId = "support-portal", staff = true),
                            )
                        } else {
                            settings
                        },
                        portal.identity,
                        portal.bank,
                        portal.apps,
                        sessions,
                        ClientKeys(),
                        incoming = portal.incoming,
                    )
                }
                block(portal)
            }

        fun ApplicationTestBuilder.browser(): HttpClient = createClient { followRedirects = false }

        fun HttpResponse.cookie(name: String): Cookie? =
            headers.getAll(HttpHeaders.SetCookie).orEmpty().map { parseServerSetCookieHeader(it) }
                .lastOrNull { it.name == name }

        suspend fun ApplicationTestBuilder.callback(
            loginCookie: String?,
            state: String?,
            issuer: String = ISSUER,
            cookieName: String = LOGIN_COOKIE,
        ): HttpResponse = browser().get("/callback") {
            url {
                parameters.append("code", "good-code")
                if (state != null) parameters.append("state", state)
                parameters.append("iss", issuer)
            }
            if (loginCookie != null) header(HttpHeaders.Cookie, "$cookieName=$loginCookie")
        }

        // Login the way a browser does it. Returns the session cookie.
        suspend fun ApplicationTestBuilder.logIn(portal: Portal, staff: Boolean = false): String {
            val (loginName, sessionName) =
                if (staff) STAFF_LOGIN_COOKIE to STAFF_SESSION_COOKIE else LOGIN_COOKIE to SESSION_COOKIE
            val login = browser().get("/login")
            val loginCookie = login.cookie(loginName)?.value
            val response = callback(loginCookie, portal.identity.lastRequest?.state, cookieName = loginName)
            return response.cookie(sessionName)?.value ?: error("no session cookie")
        }

        fun HttpRequestBuilder.fromPortal(session: String?, cookieName: String = SESSION_COOKIE) {
            header(CSRF_HEADER, "1")
            header("Sec-Fetch-Site", "same-origin")
            if (session != null) header(HttpHeaders.Cookie, "$cookieName=$session")
        }

        fun HttpRequestBuilder.fromSupport(session: String?) = fromPortal(session, STAFF_SESSION_COOKIE)

        test("login pushes the request to Keycloak and the browser only gets a request_uri") {
            withPortal { portal ->
                val response = browser().get("/login")

                response.status shouldBe HttpStatusCode.Found
                response.headers[HttpHeaders.Location] shouldBe
                    "$ISSUER/protocol/openid-connect/auth?client_id=customer-portal&request_uri=urn%3Atest"
                val cookie = response.cookie(LOGIN_COOKIE) ?: error("no login cookie")
                cookie.httpOnly shouldBe true
                cookie.extensions["SameSite"] shouldBe "Lax"
                portal.identity.lastRequest?.codeChallenge?.length shouldBe 43
            }
        }

        test("a good callback starts a session, and the browser never sees a token") {
            withPortal { portal ->
                val login = browser().get("/login")
                val response = callback(login.cookie(LOGIN_COOKIE)?.value, portal.identity.lastRequest?.state)

                response.status shouldBe HttpStatusCode.Found
                response.headers[HttpHeaders.Location] shouldBe "/"
                val session = response.cookie(SESSION_COOKIE) ?: error("no session cookie")
                session.httpOnly shouldBe true
                session.extensions["SameSite"] shouldBe "Lax"

                val accounts = client.get("/api/accounts") { fromPortal(session.value) }
                accounts.status shouldBe HttpStatusCode.OK
                val body = accounts.bodyAsText()
                body shouldContain """"ledgerBalance":{"amount":"24250.75","currency":"NOK"}"""
                body shouldNotContain "access-1"
                body shouldNotContain "account-1"
                body shouldNotContain "ledger-2"
                // Each service gets its own token. The one from the code exchange, for both, is never sent.
                portal.bank.tokensSeen.toSet() shouldBe setOf("account-1")
                portal.bank.ledgerTokensSeen.toSet() shouldBe setOf("ledger-2")
                portal.identity.scopesAsked shouldBe
                    listOf(Scopes.ACCOUNT_SERVICE, Scopes.LEDGER_SERVICE, Scopes.CONSENTS)
                client.get("/api/me") { fromPortal(session.value) }.bodyAsText() shouldBe """{"name":"Kari Nordmann"}"""
            }
        }

        test("callback with the wrong state, the wrong issuer or no login cookie gives no session") {
            withPortal { portal ->
                suspend fun refused(response: HttpResponse) {
                    response.headers[HttpHeaders.Location] shouldBe "/?login=failed"
                    response.cookie(SESSION_COOKIE)?.value.orEmpty() shouldBe ""
                }
                var cookie = browser().get("/login").cookie(LOGIN_COOKIE)?.value
                refused(callback(cookie, "wrong-state"))

                cookie = browser().get("/login").cookie(LOGIN_COOKIE)?.value
                refused(callback(cookie, portal.identity.lastRequest?.state, issuer = "http://evil.example/realms/x"))

                browser().get("/login")
                refused(callback(null, portal.identity.lastRequest?.state))
            }
        }

        test("the same callback can't be used twice") {
            withPortal { portal ->
                val cookie = browser().get("/login").cookie(LOGIN_COOKIE)?.value
                val state = portal.identity.lastRequest?.state
                callback(cookie, state).headers[HttpHeaders.Location] shouldBe "/"
                callback(cookie, state).headers[HttpHeaders.Location] shouldBe "/?login=failed"
            }
        }

        test("api calls need the session and must come from the portal's own page") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/accounts") { fromPortal(null) }.status shouldBe HttpStatusCode.Unauthorized
                client.get("/api/accounts") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE=$session")
                }.status shouldBe HttpStatusCode.Forbidden
                client.get("/api/accounts") {
                    fromPortal(session)
                    header("Sec-Fetch-Site", "cross-site")
                }.status shouldBe HttpStatusCode.Forbidden
                client.post("/logout") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE=$session")
                }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("logout ends the session in the portal and in Keycloak") {
            withPortal { portal ->
                val session = logIn(portal)
                client.post("/logout") { fromPortal(session) }.status shouldBe HttpStatusCode.NoContent

                portal.identity.loggedOut shouldBe listOf("refresh-3")
                client.get("/api/me") { fromPortal(session) }.status shouldBe HttpStatusCode.Unauthorized
                portal.store.keys().filter { it.startsWith("portal:session:") }.shouldBeEmpty()
            }
        }

        test("session ends when a service refuses the token") {
            withPortal { portal ->
                val session = logIn(portal)
                portal.bank.rejectTokens = true
                client.get("/api/accounts") { fromPortal(session) }.status shouldBe HttpStatusCode.Unauthorized
                portal.bank.rejectTokens = false
                client.get("/api/accounts") { fromPortal(session) }.status shouldBe HttpStatusCode.Unauthorized
            }
        }

        val payment = """{"fromIban":"NO0300000000011","toIban":"NO0300000000033","amount":"100.00","currency":"NOK"}"""

        suspend fun ApplicationTestBuilder.pay(session: String, key: String?, body: String = payment) =
            client.post("/api/payments") {
                fromPortal(session)
                if (key != null) header(IDEMPOTENCY_KEY, key)
                contentType(ContentType.Application.Json)
                setBody(body)
            }

        test("a payment goes to account-service with the key the page made, and a retry is a replay") {
            withPortal { portal ->
                val session = logIn(portal)
                val first = pay(session, "3b1e2c7d-5f4a-4c1b-9e8d-7a6b5c4d3e2f")
                first.status shouldBe HttpStatusCode.Created
                first.bodyAsText() shouldBe FakeBank.CREATED
                first.headers["Idempotent-Replayed"] shouldBe null

                val retry = pay(session, "3b1e2c7d-5f4a-4c1b-9e8d-7a6b5c4d3e2f")
                retry.status shouldBe HttpStatusCode.Created
                retry.headers["Idempotent-Replayed"] shouldBe "true"
                portal.bank.payments.size shouldBe 1
            }
        }

        test("a refused payment comes back with the reason") {
            withPortal { portal ->
                val tooMuch = payment.replace("100.00", "999999.00")
                val response = pay(logIn(portal), "8c2d1e0f-aaaa-4bbb-8ccc-1234567890ab", tooMuch)
                response.status shouldBe HttpStatusCode.UnprocessableEntity
                response.bodyAsText() shouldContain "insufficient_funds"
            }
        }

        test("when account-service says the customer sends too much, the page gets the 429 and Retry-After") {
            withPortal { portal ->
                val session = logIn(portal)
                portal.bank.rateLimited = true
                val response = pay(session, "5d4c3b2a-1111-4222-8333-444455556666")
                response.status shouldBe HttpStatusCode.TooManyRequests
                response.headers[HttpHeaders.RetryAfter] shouldBe "17"
                response.bodyAsText() shouldContain "rate_limited"
                // The session is fine, it was only too busy.
                client.get("/api/me") { fromPortal(session) }.status shouldBe HttpStatusCode.OK
            }
        }

        test("one address can only start so many logins a minute") {
            withPortal {
                repeat(20) { browser().get("/login").status shouldBe HttpStatusCode.Found }
                browser().get("/login").status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("a payment without a proper key or body never reaches account-service") {
            withPortal { portal ->
                val session = logIn(portal)
                pay(session, null).status shouldBe HttpStatusCode.BadRequest
                pay(session, "short").status shouldBe HttpStatusCode.BadRequest
                pay(session, "key with spaces in it, too long").status shouldBe HttpStatusCode.BadRequest
                val key = "1f0e9d8c-7b6a-4958-8473-625140392817"
                pay(session, key, "{broken").status shouldBe HttpStatusCode.BadRequest
                pay(session, key, payment.replace("}", ""","ownerId":"x"}""")).status shouldBe HttpStatusCode.BadRequest
                portal.bank.payments.size shouldBe 0
            }
        }

        test("a payment from another site is refused") {
            withPortal { portal ->
                val session = logIn(portal)
                client.post("/api/payments") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE=$session")
                    header(IDEMPOTENCY_KEY, "3b1e2c7d-5f4a-4c1b-9e8d-7a6b5c4d3e2f")
                    contentType(ContentType.Application.Json)
                    setBody(payment)
                }.status shouldBe HttpStatusCode.Forbidden
                portal.bank.payments.size shouldBe 0
            }
        }

        test("step-up login makes Keycloak ask for the password again and replaces the old session") {
            withPortal { portal ->
                val old = logIn(portal)
                val login = browser().get("/login?step_up=1") { header(HttpHeaders.Cookie, "$SESSION_COOKIE=$old") }
                portal.identity.lastRequest?.maxAge shouldBe 0L
                val response = browser().get("/callback") {
                    url {
                        parameters.append("code", "good-code")
                        parameters.append("state", portal.identity.lastRequest?.state.orEmpty())
                        parameters.append("iss", ISSUER)
                    }
                    val loginCookie = login.cookie(LOGIN_COOKIE)?.value
                    header(HttpHeaders.Cookie, "$LOGIN_COOKIE=$loginCookie; $SESSION_COOKIE=$old")
                }
                val new = response.cookie(SESSION_COOKIE)?.value ?: error("no new session")

                client.get("/api/me") { fromPortal(old) }.status shouldBe HttpStatusCode.Unauthorized
                client.get("/api/me") { fromPortal(new) }.status shouldBe HttpStatusCode.OK
            }
        }

        test("a step-up login that Keycloak let through on an old session is refused") {
            withPortal { portal ->
                portal.identity.oldLogin = true
                val login = browser().get("/login?step_up=1")
                callback(login.cookie(LOGIN_COOKIE)?.value, portal.identity.lastRequest?.state)
                    .headers[HttpHeaders.Location] shouldBe "/?login=failed"
            }
        }

        test("a payment that needs a new login tells the page so, and the session stays") {
            withPortal { portal ->
                val session = logIn(portal)
                portal.bank.needsNewLogin = true
                val response = pay(session, "5e4d3c2b-1a09-4f8e-9d7c-6b5a49382716")
                response.status shouldBe HttpStatusCode.Unauthorized
                response.bodyAsText() shouldContain "insufficient_user_authentication"
                client.get("/api/me") { fromPortal(session) }.status shouldBe HttpStatusCode.OK
            }
        }

        suspend fun ApplicationTestBuilder.setLimit(session: String, json: String) = client.put("/api/payment-limit") {
            fromPortal(session)
            contentType(ContentType.Application.Json)
            setBody(json)
        }

        test("the payment limit is read from account-service, and a new one is passed on") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/payment-limit") { fromPortal(session) }.bodyAsText() shouldContain
                    """"limit":{"amount":"10000.00","currency":"NOK"}"""

                val response = setLimit(session, """{"amount":"2000.00"}""")
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldContain """"limit":{"amount":"2000.00","currency":"NOK"}"""
                portal.bank.limit shouldBe "2000.00"
            }
        }

        test("a limit with extra fields or from another site never reaches account-service") {
            withPortal { portal ->
                val session = logIn(portal)
                setLimit(session, """{"amount":"2000.00","ownerId":"x"}""").status shouldBe HttpStatusCode.BadRequest
                setLimit(session, "{broken").status shouldBe HttpStatusCode.BadRequest
                client.put("/api/payment-limit") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE=$session")
                    contentType(ContentType.Application.Json)
                    setBody("""{"amount":"2000.00"}""")
                }.status shouldBe HttpStatusCode.Forbidden
                portal.bank.limit shouldBe "10000.00"
            }
        }

        test("raising the limit when a new login is needed tells the page so, and the session stays") {
            withPortal { portal ->
                val session = logIn(portal)
                portal.bank.needsNewLogin = true
                val response = setLimit(session, """{"amount":"9000.00"}""")
                response.status shouldBe HttpStatusCode.Unauthorized
                response.bodyAsText() shouldContain "insufficient_user_authentication"
                client.get("/api/me") { fromPortal(session) }.status shouldBe HttpStatusCode.OK
            }
        }

        test("an account's history is read from account-service with the cursor from the page") {
            withPortal { portal ->
                val session = logIn(portal)
                val first = client.get("/api/accounts/NO0300000000011/payments") { fromPortal(session) }
                first.status shouldBe HttpStatusCode.OK
                first.bodyAsText() shouldBe """{"payments":[],"next":null}"""
                client.get("/api/accounts/NO0300000000011/payments?before=abc-DEF_123") { fromPortal(session) }
                    .status shouldBe HttpStatusCode.OK
                client.get("/api/accounts/NO0300000000099/payments") { fromPortal(session) }
                    .status shouldBe HttpStatusCode.NotFound
                portal.bank.historyAsked shouldBe listOf(
                    "NO0300000000011" to null,
                    "NO0300000000011" to "abc-DEF_123",
                    "NO0300000000099" to null,
                )
            }
        }

        test("an account number or cursor that could change account-service's URL never gets there") {
            withPortal { portal ->
                val session = logIn(portal)
                listOf(
                    "/api/accounts/..%2Fpayment-limit/payments",
                    "/api/accounts/no0300000000011/payments",
                    "/api/accounts/NO0300000000011/payments?before=a%26limit%3D100",
                    "/api/accounts/NO0300000000011/payments?before=a%2F..",
                ).forEach { url ->
                    client.get(url) { fromPortal(session) }.status shouldBe HttpStatusCode.BadRequest
                }
                portal.bank.historyAsked shouldBe emptyList()
            }
        }

        test("the activity log is read from account-service with the session's token") {
            withPortal { portal ->
                val session = logIn(portal)
                val response = client.get("/api/activity") { fromPortal(session) }
                response.status shouldBe HttpStatusCode.OK
                response.bodyAsText() shouldBe FakeBank.ACTIVITY
                client.get("/api/activity").status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("responses carry a strict content security policy") {
            withPortal {
                val csp = client.get("/health/live").headers["Content-Security-Policy"].orEmpty()
                csp shouldContain "script-src 'self'"
                csp shouldContain "frame-ancestors 'none'"
            }
        }

        test("payees are passed on with the session's token, and an id that could change the path is refused") {
            withPortal { portal ->
                val session = logIn(portal)
                val added = client.post("/api/payees") {
                    fromPortal(session)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"Ola","iban":"NO0300000000033","extra":"x"}""")
                }
                added.status shouldBe HttpStatusCode.BadRequest
                client.post("/api/payees") {
                    fromPortal(session)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"Ola","iban":"NO0300000000033"}""")
                }.status shouldBe HttpStatusCode.Created
                client.get("/api/payees") { fromPortal(session) }.bodyAsText() shouldBe
                    """[{"name":"Ola","iban":"NO0300000000033"}]"""

                val id = "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01"
                client.delete("/api/payees/$id") { fromPortal(session) }.status shouldBe HttpStatusCode.NoContent
                client.delete("/api/payees/..%2Faccounts") { fromPortal(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                portal.bank.removed shouldBe listOf(id)
                portal.bank.tokensSeen.toSet() shouldBe setOf("account-1")
            }
        }

        test("the customer's answers to customer support are passed on, and nothing that could change the path") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/support-requests") { fromPortal(session) }.bodyAsText() shouldBe "[]"
                val id = "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01"
                client.post("/api/support-requests/$id/grant") { fromPortal(session) }.status shouldBe HttpStatusCode.OK
                client.post("/api/support-requests/$id/end") { fromPortal(session) }.status shouldBe HttpStatusCode.OK
                client.post("/api/support-requests/$id/delete") { fromPortal(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                client.post("/api/support-requests/..%2Faccounts/grant") { fromPortal(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                client.post("/api/support-requests/$id/grant").status shouldBe HttpStatusCode.Forbidden
                portal.bank.supportAnswers shouldBe listOf(id to "grant", id to "end")
            }
        }

        test("the support app logs staff in for account-service only and passes their calls on") {
            withPortal(staff = true) { portal ->
                val session = logIn(portal, staff = true)
                portal.identity.scopesAsked shouldBe listOf(Scopes.STAFF_LOGIN)
                val id = "3f9a7c2e-5b1d-4e8a-9c6f-2d4b8e1a7c01"
                val ask = client.post("/api/support/access") {
                    fromSupport(session)
                    contentType(ContentType.Application.Json)
                    setBody("""{"iban":"NO9386011117947","reason":"Kunden ringte","caseRef":"SAK-1"}""")
                }
                ask.status shouldBe HttpStatusCode.Created
                client.get("/api/support/access/$id/accounts") { fromSupport(session) }.status shouldBe
                    HttpStatusCode.OK
                client.get("/api/support/access/$id/accounts/$id/payments?before=abc_-1") { fromSupport(session) }
                client.get("/api/audit?person=$id&before=12") { fromSupport(session) }
                client.delete("/api/support/access/$id") { fromSupport(session) }

                client.get("/api/support/access/..%2F..%2Faudit/accounts") { fromSupport(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                client.get("/api/audit?person=x") { fromSupport(session) }.status shouldBe HttpStatusCode.BadRequest
                client.get("/api/audit?before=1%26limit=999") { fromSupport(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                client.get("/api/accounts") { fromSupport(session) }.status shouldBe HttpStatusCode.NotFound
                client.get("/api/support/access").status shouldBe HttpStatusCode.Forbidden

                portal.bank.staffCalls.map { it.first + " " + it.second } shouldBe listOf(
                    "POST /support/access",
                    "GET /support/access/$id/accounts",
                    "GET /support/access/$id/accounts/$id/payments?before=abc_-1",
                    "GET /audit?person=$id&before=12",
                    "DELETE /support/access/$id",
                )
                portal.bank.tokensSeen.toSet() shouldBe setOf("staff-1")
            }
        }

        test("the customer portal has no staff pages") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/audit") { fromPortal(session) }.status shouldBe HttpStatusCode.NotFound
                client.get("/api/support/access") { fromPortal(session) }.status shouldBe HttpStatusCode.NotFound
            }
        }

        test("the apps the customer has let in are listed and can be withdrawn with the consents token only") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/apps") { fromPortal(session) }.bodyAsText() shouldBe
                    """[{"clientId":"fintech-simulator","name":"Fintech simulator",""" +
                    """"scopes":["Make payments from your accounts","See your accounts and payments"],""" +
                    """"grantedAt":"2026-12-07T10:00:00Z"}]"""
                val path = "/api/apps/fintech-simulator"
                client.delete(path) { fromPortal(session) }.status shouldBe HttpStatusCode.NoContent
                client.delete(path) { fromPortal(session) }.status shouldBe HttpStatusCode.NotFound
                client.delete("/api/apps/..%2F..%2Fusers") { fromPortal(session) }.status shouldBe
                    HttpStatusCode.BadRequest
                client.get("/api/apps") { fromPortal(session) }.bodyAsText() shouldBe "[]"
                portal.apps.tokensSeen.toSet() shouldBe setOf("apps-3")
                portal.bank.tokensSeen.shouldBeEmpty()
            }
        }

        fun event(from: String, to: String, amountMinor: Long) =
            """{"eventId":"e","paymentId":"p","occurredAt":"2026-12-07T10:00:00Z","debitAccountId":"a",""" +
                """"debitIban":"NO11","debitOwnerId":"$from","creditAccountId":"b","creditIban":"NO22",""" +
                """"creditOwnerId":"$to","amountMinor":$amountMinor,"currency":"NOK"}"""

        test("money that comes in to the customer's account is streamed to the page, and nothing else is") {
            withPortal { portal ->
                val session = logIn(portal)
                client.prepareGet("/api/events") { fromPortal(session) }.execute { response ->
                    response.status shouldBe HttpStatusCode.OK
                    response.headers[HttpHeaders.ContentType].orEmpty() shouldContain "text/event-stream"
                    val body = response.bodyAsChannel()
                    withTimeout(5000) {
                        body.readLine() shouldBe ": open"
                        // Someone else's money, a move between Kari's own accounts and another event type.
                        portal.incoming.publish(PAYMENT_COMPLETED, event(KARI, "someone-else", 500))
                        portal.incoming.publish(PAYMENT_COMPLETED, event(KARI, KARI, 600))
                        portal.incoming.publish("AccountOpened", event("ola", KARI, 700))
                        portal.incoming.publish(PAYMENT_COMPLETED, "not json")
                        portal.incoming.publish(PAYMENT_COMPLETED, event("ola", KARI, 12345))
                        var line = body.readLine()
                        while (line != null && !line.startsWith("data:")) line = body.readLine()
                        line shouldBe "data: " +
                            """{"fromIban":"NO11","toIban":"NO22","amount":{"amount":"123.45","currency":"NOK"},""" +
                            """"at":"2026-12-07T10:00:00Z"}"""
                    }
                }
            }
        }

        test("the event stream needs a session and the CSRF header") {
            withPortal { portal ->
                val session = logIn(portal)
                client.get("/api/events") { fromPortal(null) }.status shouldBe HttpStatusCode.Unauthorized
                client.get("/api/events") {
                    header(HttpHeaders.Cookie, "$SESSION_COOKIE=$session")
                }.status shouldBe HttpStatusCode.Forbidden
            }
        }

        test("the published key set has no private key in it") {
            withPortal {
                val jwks = client.get("/.well-known/jwks.json").bodyAsText()
                jwks shouldContain """"kty":"EC""""
                jwks shouldNotContain """"d":"""
            }
        }
    })
