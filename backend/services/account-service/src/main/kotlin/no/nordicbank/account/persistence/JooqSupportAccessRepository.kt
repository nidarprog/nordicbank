package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.CUSTOMER_DETAIL
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.support.AccessRequestDto
import no.nordicbank.account.support.AccessStatus
import no.nordicbank.account.support.ChangeAccess
import no.nordicbank.account.support.RequestAccess
import no.nordicbank.account.support.SupportAccess
import no.nordicbank.account.support.SupportAccessRepository
import no.nordicbank.account.support.SupportSettings
import no.nordicbank.account.support.maskIban
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/** Every change writes its audit entry in the same transaction, like payments do. */
@Suppress("TooManyFunctions")
class JooqSupportAccessRepository(
    private val dataSource: DataSource,
    private val settings: SupportSettings = SupportSettings(),
    private val clock: Clock = Clock.systemUTC(),
) : SupportAccessRepository {
    private val table = DSL.table(DSL.name("support_access"))
    private val id = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val customerId = DSL.field(DSL.name("customer_id"), SQLDataType.UUID)
    private val staffId = DSL.field(DSL.name("staff_id"), SQLDataType.UUID)
    private val staffName = DSL.field(DSL.name("staff_name"), SQLDataType.VARCHAR)
    private val reason = DSL.field(DSL.name("reason"), SQLDataType.VARCHAR)
    private val caseRef = DSL.field(DSL.name("case_ref"), SQLDataType.VARCHAR)
    private val status = DSL.field(DSL.name("status"), SQLDataType.VARCHAR)
    private val requestedAt = DSL.field(DSL.name("requested_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val answerBy = DSL.field(DSL.name("answer_by"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val decidedAt = DSL.field(DSL.name("decided_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val expiresAt = DSL.field(DSL.name("expires_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)
    private val endedAt = DSL.field(DSL.name("ended_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)

    override suspend fun request(requester: Requester, staffName: String, request: AccessRequestDto): RequestAccess =
        transaction { dsl ->
            val now = now()
            val customer = dsl.resultQuery("select owner_id from account where iban = ?", request.iban)
                .fetchOne { it.get(0, UUID::class.java) }
            val refused = when (customer) {
                null -> "no_account"
                requester.id -> "own_account"
                else -> null
            }
            if (refused != null) {
                val details = mapOf("iban" to maskIban(request.iban), "case" to request.caseRef, "reason" to refused)
                audit(dsl, requester, AuditActions.SUPPORT_ACCESS_REQUESTED, Outcomes.REFUSED, details)
                return@transaction if (customer == null) RequestAccess.NoSuchAccount else RequestAccess.OwnAccount
            }
            requireNotNull(customer)
            // Two requests for the same customer from the same person wait for each other, so only one is open.
            dsl.execute("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "support:${requester.id}:$customer")
            val open = select(dsl, staffId.eq(requester.id).and(customerId.eq(customer)), 1)
                .firstOrNull { it.isOpenAt(now) }
            if (open != null) return@transaction RequestAccess.AlreadyOpen(open)

            val access = SupportAccess(
                id = UUID.randomUUID(),
                customerId = customer,
                staffId = requester.id,
                staffName = staffName,
                reason = request.reason,
                caseRef = request.caseRef,
                stored = AccessStatus.REQUESTED,
                requestedAt = now,
                answerBy = now.plus(settings.answerWithin),
                decidedAt = null,
                expiresAt = null,
                endedAt = null,
            )
            dsl.insertInto(table)
                .set(id, access.id)
                .set(customerId, access.customerId)
                .set(this.staffId, access.staffId)
                .set(this.staffName, access.staffName)
                .set(reason, access.reason)
                .set(caseRef, access.caseRef)
                .set(status, "requested")
                .set(requestedAt, access.requestedAt.utc())
                .set(answerBy, access.answerBy.utc())
                .execute()
            val details = access.auditDetails() + mapOf("case" to access.caseRef, "reason" to access.reason)
            audit(dsl, requester, AuditActions.SUPPORT_ACCESS_REQUESTED, Outcomes.DONE, details)
            RequestAccess.Requested(access)
        }

    override suspend fun forCustomer(customerId: UUID, limit: Int): List<SupportAccess> =
        transaction { select(it, this.customerId.eq(customerId), limit) }

    override suspend fun forStaff(staffId: UUID, limit: Int): List<SupportAccess> =
        transaction { select(it, this.staffId.eq(staffId), limit) }

    override suspend fun answer(requester: Requester, id: UUID, grant: Boolean): ChangeAccess = transaction { dsl ->
        val now = now()
        val access = locked(dsl, this.id.eq(id).and(customerId.eq(requester.id)))
            ?: return@transaction ChangeAccess.NotFound
        if (access.statusAt(now) != AccessStatus.REQUESTED) return@transaction ChangeAccess.NotOpen

        val answered = if (grant) {
            access.copy(stored = AccessStatus.GRANTED, decidedAt = now, expiresAt = now.plus(settings.accessFor))
        } else {
            access.copy(stored = AccessStatus.DENIED, decidedAt = now)
        }
        dsl.update(table)
            .set(status, answered.stored.name.lowercase())
            .set(decidedAt, now.utc())
            .set(expiresAt, answered.expiresAt?.utc())
            .where(this.id.eq(id))
            .execute()
        val action = if (grant) AuditActions.SUPPORT_ACCESS_GRANTED else AuditActions.SUPPORT_ACCESS_DENIED
        val details = answered.auditDetails() + listOfNotNull(answered.expiresAt?.let { "until" to it.toString() })
        audit(dsl, requester, action, Outcomes.DONE, details)
        ChangeAccess.Changed(answered)
    }

    override suspend fun end(requester: Requester, id: UUID): ChangeAccess = transaction { dsl ->
        val now = now()
        val mine = customerId.eq(requester.id).or(staffId.eq(requester.id))
        val access = locked(dsl, this.id.eq(id).and(mine)) ?: return@transaction ChangeAccess.NotFound
        if (!access.isOpenAt(now)) return@transaction ChangeAccess.NotOpen

        dsl.update(table).set(status, "ended").set(endedAt, now.utc()).where(this.id.eq(id)).execute()
        val by = if (requester.id == access.customerId) "customer" else "support"
        audit(dsl, requester, AuditActions.SUPPORT_ACCESS_ENDED, Outcomes.DONE, access.auditDetails() + ("by" to by))
        ChangeAccess.Changed(access.copy(stored = AccessStatus.ENDED, endedAt = now))
    }

    override suspend fun granted(staffId: UUID, id: UUID): SupportAccess? = transaction { dsl ->
        select(dsl, this.id.eq(id).and(this.staffId.eq(staffId)), 1)
            .firstOrNull { it.statusAt(now()) == AccessStatus.GRANTED }
    }

    private fun select(dsl: DSLContext, condition: Condition, limit: Int): List<SupportAccess> =
        dsl.select().from(table).where(condition).orderBy(requestedAt.desc()).limit(limit).fetch { it.toAccess() }

    private fun locked(dsl: DSLContext, condition: Condition): SupportAccess? =
        dsl.select().from(table).where(condition).forUpdate().fetchOne { it.toAccess() }

    private fun audit(
        dsl: DSLContext,
        requester: Requester,
        action: String,
        outcome: String,
        details: Map<String, String>,
    ) {
        AuditTable.append(dsl, AuditEvent(requester, action, outcome, details), clock)
    }

    private fun SupportAccess.auditDetails() = mapOf(
        CUSTOMER_DETAIL to customerId.toString(),
        "access" to id.toString(),
        "staff" to staffName,
    )

    private fun Record.toAccess() = SupportAccess(
        id = get(id),
        customerId = get(customerId),
        staffId = get(staffId),
        staffName = get(staffName),
        reason = get(reason),
        caseRef = get(caseRef),
        stored = AccessStatus.valueOf(get(status).uppercase()),
        requestedAt = get(requestedAt).toInstant(),
        answerBy = get(answerBy).toInstant(),
        decidedAt = get(decidedAt)?.toInstant(),
        expiresAt = get(expiresAt)?.toInstant(),
        endedAt = get(endedAt)?.toInstant(),
    )

    // Postgres keeps microseconds, so what is returned now is the same as what is read back later.
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun Instant.utc(): OffsetDateTime = OffsetDateTime.ofInstant(this, ZoneOffset.UTC)

    private suspend fun <T> transaction(block: (DSLContext) -> T): T = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config -> block(config.dsl()) }
        }
    }
}
