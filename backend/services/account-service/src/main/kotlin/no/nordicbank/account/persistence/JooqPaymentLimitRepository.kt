package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.limit.PaymentLimitRepository
import no.nordicbank.account.limit.minorToText
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource

class JooqPaymentLimitRepository(private val dataSource: DataSource, private val clock: Clock = Clock.systemUTC()) :
    PaymentLimitRepository {
    private val paymentLimit = DSL.table(DSL.name("payment_limit"))
    private val ownerId = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val limitMinor = DSL.field(DSL.name("limit_minor"), SQLDataType.BIGINT)
    private val updatedAt = DSL.field(DSL.name("updated_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)

    override suspend fun find(ownerId: UUID): Long? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES)
                .select(limitMinor)
                .from(paymentLimit)
                .where(this@JooqPaymentLimitRepository.ownerId.eq(ownerId))
                .fetchOne(limitMinor)
        }
    }

    override suspend fun save(requester: Requester, limitMinor: Long): Unit = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).transaction { config ->
                val dsl = config.dsl()
                val before = dsl.select(this@JooqPaymentLimitRepository.limitMinor)
                    .from(paymentLimit)
                    .where(ownerId.eq(requester.id))
                    .forUpdate()
                    .fetchOne(this@JooqPaymentLimitRepository.limitMinor)
                dsl.insertInto(paymentLimit)
                    .set(ownerId, requester.id)
                    .set(this@JooqPaymentLimitRepository.limitMinor, limitMinor)
                    .onConflict(ownerId)
                    .doUpdate()
                    .set(this@JooqPaymentLimitRepository.limitMinor, limitMinor)
                    .set(updatedAt, DSL.currentOffsetDateTime())
                    .execute()
                val details = mapOf("limit" to minorToText(limitMinor)) +
                    (before?.let { mapOf("before" to minorToText(it)) } ?: emptyMap())
                AuditTable.append(dsl, AuditEvent(requester, AuditActions.PAYMENT_LIMIT, Outcomes.DONE, details), clock)
            }
        }
    }
}
