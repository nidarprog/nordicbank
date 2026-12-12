package no.nordicbank.account.outbox

import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.util.UUID

data class OutboxEvent(
    val eventId: UUID,
    val topic: String,
    val key: String,
    val type: String,
    val payload: String,
    val traceparent: String? = null,
)

// The outbox table. Writes happen inside the caller's transaction, so an event exists if and only if
// the change it describes was committed.
object Outbox {
    val table = DSL.table(DSL.name("outbox"))
    val id = DSL.field(DSL.name("id"), SQLDataType.BIGINT)
    val eventId = DSL.field(DSL.name("event_id"), SQLDataType.UUID)
    val topic = DSL.field(DSL.name("topic"), SQLDataType.VARCHAR)
    val key = DSL.field(DSL.name("event_key"), SQLDataType.VARCHAR)
    val type = DSL.field(DSL.name("event_type"), SQLDataType.VARCHAR)
    val payload = DSL.field(DSL.name("payload"), SQLDataType.JSONB)
    val publishedAt = DSL.field(DSL.name("published_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    val traceparent = DSL.field(DSL.name("traceparent"), SQLDataType.VARCHAR)

    fun add(dsl: DSLContext, event: OutboxEvent) {
        dsl.insertInto(table)
            .set(eventId, event.eventId)
            .set(topic, event.topic)
            .set(key, event.key)
            .set(type, event.type)
            .set(payload, JSONB.valueOf(event.payload))
            .set(traceparent, event.traceparent ?: TraceContext.current())
            .execute()
    }
}
