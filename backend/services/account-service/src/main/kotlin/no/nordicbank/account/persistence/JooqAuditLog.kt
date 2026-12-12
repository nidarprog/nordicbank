package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import no.nordicbank.account.audit.AuditChain
import no.nordicbank.account.audit.AuditCheck
import no.nordicbank.account.audit.AuditEntry
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.audit.CUSTOMER_DETAIL
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.outbox.Outbox
import no.nordicbank.account.outbox.OutboxEvent
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

const val AUDIT_TOPIC = "audit.audit-events.v1"
const val AUDIT_RECORDED = "AuditEventRecorded"

/** The copy of an entry that goes to Kafka. Everything needed to check the chain without the database. */
@Serializable
data class AuditRecord(
    val id: Long,
    val occurredAt: String,
    val actorId: String,
    val clientId: String,
    val requestId: String?,
    val action: String,
    val outcome: String,
    val details: Map<String, String>,
    val prevHash: String,
    val hash: String,
)

/** The audit_event table. [append] runs in the caller's transaction, like [Outbox.add]. */
object AuditTable {
    private val table = DSL.table(DSL.name("audit_event"))
    private val sequence = DSL.sequence(DSL.name("audit_event_id_seq"), SQLDataType.BIGINT)
    private val id = DSL.field(DSL.name("id"), SQLDataType.BIGINT)
    private val occurredAt = DSL.field(DSL.name("occurred_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val actorId = DSL.field(DSL.name("actor_id"), SQLDataType.UUID)
    private val clientId = DSL.field(DSL.name("client_id"), SQLDataType.VARCHAR)
    private val action = DSL.field(DSL.name("action"), SQLDataType.VARCHAR)
    private val outcome = DSL.field(DSL.name("outcome"), SQLDataType.VARCHAR)
    private val details = DSL.field(DSL.name("details"), SQLDataType.JSONB)
    private val requestId = DSL.field(DSL.name("request_id"), SQLDataType.VARCHAR)
    private val prevHash = DSL.field(DSL.name("prev_hash"), SQLDataType.CHAR)
    private val hash = DSL.field(DSL.name("hash"), SQLDataType.CHAR)

    // One writer at a time, so two entries can't both point at the same previous hash.
    private const val LOCK = 7_103_017L

    fun append(dsl: DSLContext, event: AuditEvent, clock: Clock): AuditEntry {
        dsl.fetch("select 1 from pg_advisory_xact_lock(?)", LOCK)
        val previous = dsl.select(hash).from(table).orderBy(id.desc()).limit(1).fetchOne(hash)?.trim()
            ?: AuditChain.START
        val newId = dsl.nextval(sequence)
        // Postgres keeps microseconds, so the time in the hash is the same as the one read back.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val entry = AuditEntry(newId, now, event, previous, AuditChain.hash(newId, now, event, previous))

        dsl.insertInto(table)
            .set(id, entry.id)
            .set(occurredAt, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            .set(actorId, event.requester.id)
            .set(clientId, event.requester.clientId)
            .set(action, event.action)
            .set(outcome, event.outcome)
            .set(details, JSONB.valueOf(AuditChain.canonical(event.details)))
            .set(requestId, event.requester.requestId)
            .set(prevHash, entry.prevHash)
            .set(hash, entry.hash)
            .execute()

        // Same key for every entry, so they stay in order on one partition.
        Outbox.add(
            dsl,
            OutboxEvent(UUID.randomUUID(), AUDIT_TOPIC, "audit", AUDIT_RECORDED, Json.encodeToString(entry.toRecord())),
        )
        return entry
    }

    fun activityOf(dsl: DSLContext, person: UUID, limit: Int): List<AuditEntry> = dsl.select().from(table)
        .where(actorId.eq(person).or(aboutCustomer(person)))
        .orderBy(id.desc())
        .limit(limit)
        .fetch { it.toEntry() }

    fun search(dsl: DSLContext, person: UUID?, before: Long?, limit: Int): List<AuditEntry> = dsl.select().from(table)
        .where(person?.let { actorId.eq(it).or(aboutCustomer(it)) } ?: DSL.noCondition())
        .and(before?.let { id.lt(it) } ?: DSL.noCondition())
        .orderBy(id.desc())
        .limit(limit)
        .fetch { it.toEntry() }

    // The same expression as the index on audit_event, so Postgres uses it.
    private fun aboutCustomer(person: UUID) =
        DSL.condition("details ->> {0} = {1}", DSL.inline(CUSTOMER_DETAIL), DSL.`val`(person.toString()))

    fun check(dsl: DSLContext): AuditCheck {
        var count = 0L
        val brokenAt = dsl.select().from(table).orderBy(id).fetchLazy().use { cursor ->
            AuditChain.firstBreak(cursor.asSequence().map { it.toEntry() }.onEach { count++ })
        }
        return AuditCheck(count, brokenAt)
    }

    private fun Record.toEntry(): AuditEntry {
        val json = Json.parseToJsonElement(get(details).data()) as JsonObject
        val event = AuditEvent(
            Requester(get(actorId), get(clientId), get(requestId)),
            get(action),
            get(outcome),
            json.mapValues { it.value.jsonPrimitive.content },
        )
        return AuditEntry(get(id), get(occurredAt).toInstant(), event, get(prevHash).trim(), get(hash).trim())
    }

    private fun AuditEntry.toRecord() = AuditRecord(
        id = id,
        occurredAt = occurredAt.toString(),
        actorId = event.requester.id.toString(),
        clientId = event.requester.clientId,
        requestId = event.requester.requestId,
        action = event.action,
        outcome = event.outcome,
        details = event.details,
        prevHash = prevHash,
        hash = hash,
    )
}

class JooqAuditLog(private val dataSource: DataSource, private val clock: Clock = Clock.systemUTC()) : AuditLog {
    override suspend fun record(event: AuditEvent) {
        transaction { AuditTable.append(it, event, clock) }
    }

    override suspend fun activityOf(personId: UUID, limit: Int): List<AuditEntry> =
        transaction { AuditTable.activityOf(it, personId, limit) }

    override suspend fun check(): AuditCheck = transaction { AuditTable.check(it) }

    override suspend fun search(person: UUID?, before: Long?, limit: Int): List<AuditEntry> =
        transaction { AuditTable.search(it, person, before, limit) }

    private suspend fun <T> transaction(block: (DSLContext) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config -> block(config.dsl()) }
        }
    }
}
