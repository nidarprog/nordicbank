package no.nordicbank.account.persistence

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import no.nordicbank.account.audit.AuditActions
import no.nordicbank.account.audit.AuditEvent
import no.nordicbank.account.audit.Outcomes
import no.nordicbank.account.outbox.Outbox
import no.nordicbank.account.outbox.OutboxEvent
import no.nordicbank.account.payment.PAYMENT_COMPLETED
import no.nordicbank.account.payment.PAYMENT_EVENTS_TOPIC
import no.nordicbank.account.payment.Payment
import no.nordicbank.account.payment.PaymentCommand
import no.nordicbank.account.payment.PaymentCompletedEvent
import no.nordicbank.account.payment.PaymentRepository
import no.nordicbank.account.payment.PaymentResult
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import java.math.BigDecimal
import java.time.Clock
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.sql.DataSource

/**
 * Moves money between two accounts in one database transaction: both balances, the payment row and the
 * outbox event are committed together or not at all.
 */
class JooqPaymentRepository(private val dataSource: DataSource, private val clock: Clock = Clock.systemUTC()) :
    PaymentRepository {
    private val account = DSL.table(DSL.name("account"))
    private val accountId = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val ownerId = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val iban = DSL.field(DSL.name("iban"), SQLDataType.VARCHAR)
    private val currency = DSL.field(DSL.name("currency"), SQLDataType.CHAR)
    private val balanceMinor = DSL.field(DSL.name("balance_minor"), SQLDataType.BIGINT)

    private val payment = DSL.table(DSL.name("payment"))
    private val paymentId = DSL.field(DSL.name("id"), SQLDataType.UUID)
    private val paymentOwner = DSL.field(DSL.name("owner_id"), SQLDataType.UUID)
    private val idempotencyKey = DSL.field(DSL.name("idempotency_key"), SQLDataType.VARCHAR)
    private val requestHash = DSL.field(DSL.name("request_hash"), SQLDataType.CHAR)
    private val fromAccount = DSL.field(DSL.name("from_account_id"), SQLDataType.UUID)
    private val toAccount = DSL.field(DSL.name("to_account_id"), SQLDataType.UUID)
    private val amountMinor = DSL.field(DSL.name("amount_minor"), SQLDataType.BIGINT)
    private val paymentCurrency = DSL.field(DSL.name("currency"), SQLDataType.CHAR)
    private val message = DSL.field(DSL.name("message"), SQLDataType.VARCHAR)
    private val createdAt = DSL.field(DSL.name("created_at"), SQLDataType.TIMESTAMPWITHTIMEZONE)

    private data class LockedAccount(
        val id: UUID,
        val ownerId: UUID,
        val iban: String,
        val currency: String,
        val balance: Long,
    )

    override suspend fun pay(command: PaymentCommand): PaymentResult = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            DSL.using(connection, SQLDialect.POSTGRES).transactionResult { config ->
                val dsl = config.dsl()
                dsl.transfer(command).also { dsl.audit(command, it) }
            }
        }
    }

    // In the same transaction as the payment, so a payment can't happen without its entry. A replay is the
    // same payment answered again, so it gets none.
    private fun DSLContext.audit(command: PaymentCommand, result: PaymentResult) {
        val details = mapOf(
            "from" to command.fromIban,
            "to" to command.toIban,
            "amount" to BigDecimal.valueOf(command.amountMinor, 2).toPlainString(),
            "currency" to command.currency,
        )
        val event = when (result) {
            is PaymentResult.Created -> AuditEvent(
                command.requester,
                AuditActions.PAYMENT,
                Outcomes.DONE,
                details + ("payment" to result.payment.id.toString()),
            )
            is PaymentResult.Rejected -> AuditEvent(
                command.requester,
                AuditActions.PAYMENT,
                Outcomes.REFUSED,
                details + ("reason" to result.error),
            )
            is PaymentResult.Replayed -> return
        }
        AuditTable.append(this, event, clock)
    }

    private fun DSLContext.transfer(command: PaymentCommand): PaymentResult {
        // Requests with the same key wait for each other here, so two retries arriving at once can't both pay.
        // The unique constraint on (owner_id, idempotency_key) is the last line of defence.
        val lockKey = "${command.ownerId}:${command.idempotencyKey}"
        fetch("select 1 from pg_advisory_xact_lock(hashtextextended(?, 0))", lockKey)

        val earlier = findByKey(command)
        if (earlier != null) {
            val sameRequest = earlier.first == command.requestHash()
            return if (sameRequest) PaymentResult.Replayed(earlier.second) else PaymentResult.IdempotencyKeyReused
        }

        // Lock both rows, always in id order so two opposite payments can't deadlock.
        val locked = select(accountId, ownerId, iban, currency, balanceMinor)
            .from(account)
            .where(iban.`in`(command.fromIban, command.toIban))
            .orderBy(accountId)
            .forUpdate()
            .fetch { LockedAccount(it[accountId], it[ownerId], it[iban], it[currency].trim(), it[balanceMinor]) }

        val from = locked.find { it.iban == command.fromIban && it.ownerId == command.ownerId }
        val to = locked.find { it.iban == command.toIban }
        return when {
            from == null -> PaymentResult.AccountNotFound
            command.fromIban == command.toIban -> PaymentResult.SameAccount
            to == null -> PaymentResult.UnknownCreditor
            from.currency != command.currency || to.currency != command.currency -> PaymentResult.CurrencyMismatch
            from.balance < command.amountMinor -> PaymentResult.InsufficientFunds
            else -> move(command, from, to)
        }
    }

    private fun DSLContext.move(command: PaymentCommand, from: LockedAccount, to: LockedAccount): PaymentResult {
        val amount = command.amountMinor
        update(account).set(balanceMinor, balanceMinor.minus(amount)).where(accountId.eq(from.id)).execute()
        update(account).set(balanceMinor, balanceMinor.plus(amount)).where(accountId.eq(to.id)).execute()

        // Postgres keeps microseconds, so the time we return now matches what a replay reads back later.
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val created = Payment(
            UUID.randomUUID(),
            command.fromIban,
            command.toIban,
            command.amountMinor,
            command.currency,
            command.message,
            now,
        )
        insertInto(payment)
            .set(paymentId, created.id)
            .set(paymentOwner, command.ownerId)
            .set(idempotencyKey, command.idempotencyKey)
            .set(requestHash, command.requestHash())
            .set(fromAccount, from.id)
            .set(toAccount, to.id)
            .set(amountMinor, command.amountMinor)
            .set(paymentCurrency, command.currency)
            .set(message, command.message)
            .set(createdAt, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            .execute()

        addEvent(created, from, to)
        return PaymentResult.Created(created)
    }

    private fun DSLContext.addEvent(created: Payment, from: LockedAccount, to: LockedAccount) {
        val event = PaymentCompletedEvent(
            eventId = UUID.randomUUID().toString(),
            paymentId = created.id.toString(),
            occurredAt = created.createdAt.toString(),
            debitAccountId = from.id.toString(),
            debitIban = from.iban,
            debitOwnerId = from.ownerId.toString(),
            creditAccountId = to.id.toString(),
            creditIban = to.iban,
            creditOwnerId = to.ownerId.toString(),
            amountMinor = created.amountMinor,
            currency = created.currency,
        )
        Outbox.add(
            this,
            OutboxEvent(
                eventId = UUID.fromString(event.eventId),
                topic = PAYMENT_EVENTS_TOPIC,
                key = created.id.toString(),
                type = PAYMENT_COMPLETED,
                payload = Json.encodeToString(event),
            ),
        )
    }

    private fun DSLContext.findByKey(command: PaymentCommand): Pair<String, Payment>? = resultQuery(
        """
        select p.request_hash, p.id, f.iban as from_iban, t.iban as to_iban,
               p.amount_minor, p.currency, p.message, p.created_at
        from payment p
        join account f on f.id = p.from_account_id
        join account t on t.id = p.to_account_id
        where p.owner_id = ? and p.idempotency_key = ?
        """.trimIndent(),
        command.ownerId,
        command.idempotencyKey,
    ).fetchOne { record ->
        record.get("request_hash", String::class.java).trim() to Payment(
            id = record.get("id", UUID::class.java),
            fromIban = record.get("from_iban", String::class.java),
            toIban = record.get("to_iban", String::class.java),
            amountMinor = record.get("amount_minor", Long::class.javaObjectType),
            currency = record.get("currency", String::class.java).trim(),
            message = record.get("message", String::class.java),
            createdAt = record.get("created_at", OffsetDateTime::class.java).toInstant(),
        )
    }
}
