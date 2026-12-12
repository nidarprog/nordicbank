package no.nordicbank.ledger.events

import java.sql.SQLException

// Postgres error classes that come back the same however often we try: bad data (22), a broken constraint
// (23) and the ledger's own rules raised from triggers (P0). Anything else, like a lost connection, is
// treated as passing, and the event is tried again until it works.
private val permanentClasses = setOf("22", "23", "P0")

/** The SQLState when the database refused the event for good, or null when trying again may help. */
fun refusedForGood(error: Throwable): String? = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
    .filterIsInstance<SQLException>()
    .mapNotNull { it.sqlState }
    .firstOrNull { it.take(2) in permanentClasses }
