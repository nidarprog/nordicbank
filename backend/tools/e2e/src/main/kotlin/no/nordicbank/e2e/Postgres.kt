package no.nordicbank.e2e

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket

private const val GIVE_UP_MS = 5_000
private const val PROTOCOL_3 = 196_608
private const val ERROR = 'E'.code

// Postgres only lets the services log in over TLS. Before this, the database passwords went over the Docker
// network inside the login exchange, and every query and its answer in plain text.
fun postgresChecks() {
    check("Postgres refuses a connection without TLS") {
        postgresAnswer().contains("no encryption")
    }
}

// Starts a login without TLS and returns Postgres's error message, or "" if it didn't send one.
private fun postgresAnswer(): String {
    val host = postgresAddress.substringBeforeLast(':')
    val port = postgresAddress.substringAfterLast(':').toInt()
    return Socket(host, port).use { socket ->
        socket.soTimeout = GIVE_UP_MS
        val params = "user\u0000account_service\u0000database\u0000accounts\u0000\u0000".toByteArray()
        DataOutputStream(socket.getOutputStream()).apply {
            writeInt(Int.SIZE_BYTES * 2 + params.size)
            writeInt(PROTOCOL_3)
            write(params)
            flush()
        }
        val input = DataInputStream(socket.getInputStream())
        if (input.read() != ERROR) return@use ""
        val body = ByteArray(input.readInt() - Int.SIZE_BYTES)
        input.readFully(body)
        String(body)
    }
}
