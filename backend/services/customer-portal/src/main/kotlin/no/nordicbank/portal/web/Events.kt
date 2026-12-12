package no.nordicbank.portal.web

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import no.nordicbank.portal.events.IncomingPayments
import no.nordicbank.portal.session.Session
import java.io.IOException
import java.time.Duration

// A line now and then so proxies don't close a quiet stream. The stream ends after a while, and the page opens
// a new one; that way a session that has ended doesn't keep a stream open for long.
private val HEARTBEAT = Duration.ofSeconds(15)
private val STREAM_LENGTH = Duration.ofMinutes(5)

/**
 * Server-sent events with the money that comes in to the customer's accounts while the page is open. The page
 * reads it with fetch, not EventSource, so it can send the CSRF header like every other call.
 */
suspend fun ApplicationCall.streamIncoming(incoming: IncomingPayments, session: Session) {
    respondBytesWriter(ContentType.Text.EventStream) {
        val lock = Mutex()
        suspend fun send(text: String) = lock.withLock {
            writeStringUtf8(text)
            flush()
        }
        try {
            withTimeoutOrNull(STREAM_LENGTH.toMillis()) {
                coroutineScope {
                    val heartbeat = launch {
                        while (true) {
                            delay(HEARTBEAT.toMillis())
                            send(": still here\n\n")
                        }
                    }
                    incoming.forOwner(session.subject) { send(": open\n\n") }.collect {
                        send(event("incoming", Json.encodeToString(it)))
                    }
                    heartbeat.cancel()
                }
            }
        } catch (_: IOException) {
            // The page went away.
        }
    }
}

// An event ends with an empty line.
private fun event(name: String, data: String) = listOf("event: $name", "data: $data", "", "").joinToString("\n")
