package no.nordicbank.account.audit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/** Who made a request: the customer or service account, the client it came through, and the request id. */
data class Requester(val id: UUID, val clientId: String, val requestId: String?)

/** What happened. [details] are short values only, never tokens or anything secret. */
data class AuditEvent(
    val requester: Requester,
    val action: String,
    val outcome: String,
    val details: Map<String, String> = emptyMap(),
)

data class AuditEntry(
    val id: Long,
    val occurredAt: Instant,
    val event: AuditEvent,
    val prevHash: String,
    val hash: String,
)

/** Result of walking the whole chain. [brokenAt] is the first entry that doesn't fit, if any. */
data class AuditCheck(val entries: Long, val brokenAt: Long?)

interface AuditLog {
    /** In its own transaction. Changes that are audited write their entry in their own transaction instead. */
    suspend fun record(event: AuditEvent)

    /** The newest [limit] entries one person made, and those others made about them as a customer, newest first. */
    suspend fun activityOf(personId: UUID, limit: Int): List<AuditEntry>

    /** For supervision: entries newest first, only those about [person] if given, older than id [before] if given. */
    suspend fun search(person: UUID?, before: Long?, limit: Int): List<AuditEntry>

    suspend fun check(): AuditCheck
}

object AuditActions {
    const val PAYMENT = "payment"
    const val PAYMENT_LIMIT = "payment_limit"
    const val PAYEE_ADDED = "payee_added"
    const val PAYEE_REMOVED = "payee_removed"
    const val ALL_BALANCES_READ = "all_balances_read"
    const val SUPPORT_ACCESS_REQUESTED = "support_access_requested"
    const val SUPPORT_ACCESS_GRANTED = "support_access_granted"
    const val SUPPORT_ACCESS_DENIED = "support_access_denied"
    const val SUPPORT_ACCESS_ENDED = "support_access_ended"
    const val SUPPORT_DATA_VIEWED = "support_data_viewed"
    const val AUDIT_LOG_READ = "audit_log_read"
}

/** Entries about a customer that someone else made, like support, carry the customer under this key. */
const val CUSTOMER_DETAIL = "customer"

object Outcomes {
    const val DONE = "done"
    const val REFUSED = "refused"
    const val NEEDS_LOGIN = "needs_login"
}

/**
 * Each entry's hash covers its own fields and the hash before it. Changing, removing or reordering an entry
 * breaks every hash after it, so it shows up in [firstBreak] and in the copy on Kafka.
 */
object AuditChain {
    val START = "0".repeat(HASH_LENGTH)

    fun hash(id: Long, occurredAt: Instant, event: AuditEvent, prevHash: String): String {
        val text = listOf(
            id.toString(),
            occurredAt.toString(),
            event.requester.id.toString(),
            event.requester.clientId,
            event.requester.requestId.orEmpty(),
            event.action,
            event.outcome,
            canonical(event.details),
            prevHash,
        ).joinToString("\n")
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    /** Entries must come oldest first. Returns the id of the first one that doesn't fit, or null. */
    fun firstBreak(entries: Sequence<AuditEntry>): Long? {
        var expectedPrev = START
        for (entry in entries) {
            val fits = entry.prevHash == expectedPrev &&
                entry.hash == hash(entry.id, entry.occurredAt, entry.event, entry.prevHash)
            if (!fits) return entry.id
            expectedPrev = entry.hash
        }
        return null
    }

    // Sorted keys, so the hash doesn't depend on the order Postgres gives them back in.
    fun canonical(details: Map<String, String>): String =
        Json.encodeToString(JsonObject(details.toSortedMap().mapValues { JsonPrimitive(it.value) }))

    private const val HASH_LENGTH = 64
}

/** The customer's own view of their activity. No hashes, those are for checking the log. */
@Serializable
data class ActivityDto(
    val at: String,
    val action: String,
    val outcome: String,
    val client: String,
    val details: Map<String, String>,
)

fun AuditEntry.toActivityDto() = ActivityDto(
    at = occurredAt.toString(),
    action = event.action,
    outcome = event.outcome,
    client = event.requester.clientId,
    details = event.details,
)
