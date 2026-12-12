package no.nordicbank.account

import no.nordicbank.account.audit.AuditLog
import no.nordicbank.account.limit.PaymentLimitRepository
import no.nordicbank.account.payee.PayeeRepository
import no.nordicbank.account.payment.PaymentHistoryRepository
import no.nordicbank.account.payment.PaymentRepository
import no.nordicbank.account.support.SupportAccessRepository

/** Where the routes read and write their data. Tests pass in fakes. */
class Repositories(
    val accounts: AccountRepository,
    val payments: PaymentRepository,
    val limits: PaymentLimitRepository,
    val history: PaymentHistoryRepository,
    val audit: AuditLog,
    val payees: PayeeRepository,
    val support: SupportAccessRepository,
)
