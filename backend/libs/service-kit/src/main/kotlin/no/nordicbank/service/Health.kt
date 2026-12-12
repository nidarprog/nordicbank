package no.nordicbank.service

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get

// Live: the process is up. Ready: it can do its job, so Compose and Kubernetes can send it traffic.
fun Route.healthRoutes(isReady: suspend () -> Boolean) {
    get("/health/live") { call.respond(mapOf("status" to "UP")) }
    get("/health/ready") {
        if (isReady()) {
            call.respond(mapOf("status" to "UP"))
        } else {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("status" to "DOWN"))
        }
    }
}
