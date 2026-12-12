package no.nordicbank.portal.session

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import no.nordicbank.portal.FakeIdentity
import no.nordicbank.portal.KARI
import no.nordicbank.portal.oidc.IdClaims
import no.nordicbank.portal.oidc.IdentityProvider
import no.nordicbank.portal.oidc.Scopes
import no.nordicbank.portal.oidc.Tokens
import no.nordicbank.security.testing.RedisWithUsers
import no.nordicbank.security.testing.dockerAvailable
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

private class MovableClock(var now: Instant = Instant.parse("2026-12-04T12:00:00Z")) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now
}

class SessionsTest :
    FunSpec({
        val session = Session(KARI, "Kari Nordmann", "account-1", "ledger-1", "refresh-1", 0, "key-1", "apps-1")

        test("login state can only be used once") {
            val sessions = Sessions(InMemorySessionStore())
            val id = sessions.startLogin(PendingLogin("s", "n", "v"))
            sessions.finishLogin(id) shouldBe PendingLogin("s", "n", "v")
            sessions.finishLogin(id).shouldBeNull()
        }

        test("the store only holds a hash of the session id") {
            val store = InMemorySessionStore()
            val id = Sessions(store).create(session)
            store.keys().single() shouldNotContain id
        }

        test("a session saved in an older shape counts as logged out") {
            val store = InMemorySessionStore()
            val sessions = Sessions(store)
            val id = sessions.create(session)
            val key = store.keys().single()
            val old = """{"subject":"$KARI","name":"Kari","accessToken":"a","refreshToken":"r"}"""
            store.put(key, old, Duration.ofMinutes(1))

            sessions.find(id).shouldBeNull()
        }

        test("an idle session runs out, an active one doesn't") {
            val clock = MovableClock()
            val sessions = Sessions(InMemorySessionStore(clock))
            val active = sessions.create(session)
            val idle = sessions.create(session)

            repeat(3) {
                clock.now = clock.now.plus(Duration.ofMinutes(20))
                sessions.find(active) shouldBe session
            }
            sessions.find(idle).shouldBeNull()
        }

        test("works the same against a real Redis with the portal's user").config(enabledIf = { dockerAvailable }) {
            RedisWithUsers().start().use { redis ->
                RedisSessionStore(redis.connection("customer-portal")).use { store ->
                    val sessions = Sessions(store)
                    val login = sessions.startLogin(PendingLogin("s", "n", "v"))
                    sessions.finishLogin(login) shouldBe PendingLogin("s", "n", "v")
                    sessions.finishLogin(login).shouldBeNull()

                    val id = sessions.create(session)
                    sessions.find(id) shouldBe session
                    sessions.end(id)
                    sessions.find(id).shouldBeNull()
                    store.isHealthy() shouldBe true
                }
            }
        }
    })

class SessionManagerTest :
    FunSpec({
        val tokens = Tokens("access-1", "refresh-1", "id", 300)
        val claims = IdClaims(KARI, "Kari Nordmann", 0)

        test("a fresh token is used as it is") {
            val clock = MovableClock()
            val identity = FakeIdentity()
            val sessions = Sessions(InMemorySessionStore(clock))
            val manager = SessionManager(sessions, identity, "key-1", clock)
            val id = sessions.create(manager.newSession(claims, tokens))

            val current = manager.current(id)
            current?.accountToken shouldBe "account-1"
            current?.ledgerToken shouldBe "ledger-2"
            current?.appsToken shouldBe "apps-3"
            identity.refreshes shouldBe 3
        }

        test("a token about to expire is refreshed and saved") {
            val clock = MovableClock()
            val identity = FakeIdentity()
            val sessions = Sessions(InMemorySessionStore(clock))
            val manager = SessionManager(sessions, identity, "key-1", clock)
            val id = sessions.create(manager.newSession(claims, tokens))

            clock.now = clock.now.plusSeconds(280)
            manager.current(id)?.accountToken shouldBe "account-4"
            manager.current(id)?.ledgerToken shouldBe "ledger-5"
            manager.current(id)?.appsToken shouldBe "apps-6"
            identity.refreshes shouldBe 6
        }

        test("a token bound to an old key is refreshed, so it gets bound to the new one") {
            val clock = MovableClock()
            val identity = FakeIdentity()
            val sessions = Sessions(InMemorySessionStore(clock))
            val before = SessionManager(sessions, identity, "old-key", clock)
            val id = sessions.create(before.newSession(claims, tokens))

            val after = SessionManager(sessions, identity, "new-key", clock)
            after.current(id)?.boundTo shouldBe "new-key"
            identity.refreshes shouldBe 6
        }

        test("if the refresh fails the session is ended") {
            val clock = MovableClock()
            val identity = FakeIdentity()
            val store = InMemorySessionStore(clock)
            val sessions = Sessions(store)
            val manager = SessionManager(sessions, identity, "key-1", clock)
            val id = sessions.create(manager.newSession(claims, tokens))
            identity.refreshFails = true

            clock.now = clock.now.plusSeconds(600)
            manager.current(id).shouldBeNull()
            store.keys() shouldNotContain id
            store.keys().size shouldBe 0
        }

        test("each refresh uses the refresh token from the one before") {
            val identity = RecordingIdentity()
            val manager = SessionManager(Sessions(InMemorySessionStore()), identity, "key-1")
            val session = manager.newSession(claims, tokens)

            identity.refreshTokensUsed shouldBe listOf("refresh-1", "refresh-account", "refresh-ledger")
            session.refreshToken shouldBe "refresh-apps"
        }

        test("unknown or missing session id gives nothing") {
            val manager = SessionManager(Sessions(InMemorySessionStore()), FakeIdentity(), "key-1")
            manager.current(null).shouldBeNull()
            manager.current("made-up").shouldBeNull()
        }
    })

// Keeps the refresh tokens it was given, and hands back one named after the scope.
private class RecordingIdentity : IdentityProvider by FakeIdentity() {
    val refreshTokensUsed = mutableListOf<String>()

    override suspend fun refresh(refreshToken: String, scope: String): Tokens {
        refreshTokensUsed += refreshToken
        val service = when (scope) {
            Scopes.ACCOUNT_SERVICE -> "account"
            Scopes.LEDGER_SERVICE -> "ledger"
            else -> "apps"
        }
        return Tokens("$service-token", "refresh-$service", null, 300)
    }
}
