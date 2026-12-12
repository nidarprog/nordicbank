package no.nordicbank.account.payee

import kotlinx.serialization.Serializable
import no.nordicbank.account.audit.Requester
import no.nordicbank.account.payment.isIban
import java.util.UUID

/** How many payees one customer can have. Enough for anyone, and a stop for a script that adds them in a loop. */
const val MAX_PAYEES = 50
private const val MAX_NAME_LENGTH = 70

data class Payee(val id: UUID, val name: String, val iban: String)

sealed interface AddPayee {
    data class Added(val payee: Payee) : AddPayee

    data object AlreadySaved : AddPayee

    data object Full : AddPayee
}

interface PayeeRepository {
    /** The customer's payees, by name. */
    suspend fun list(ownerId: UUID): List<Payee>

    /** Saves the payee and its audit entry together, unless the account number is saved already. */
    suspend fun add(requester: Requester, name: String, iban: String): AddPayee

    /** False if the customer has no payee with that id, which covers someone else's. */
    suspend fun remove(requester: Requester, id: UUID): Boolean
}

@Serializable
data class PayeeDto(val id: String, val name: String, val iban: String)

@Serializable
data class PayeeRequestDto(val name: String, val iban: String)

fun Payee.toDto() = PayeeDto(id.toString(), name, iban)

/** The name trimmed, or null if the name or the account number isn't valid. */
fun PayeeRequestDto.validName(): String? {
    val trimmed = name.trim()
    val valid = trimmed.length in 1..MAX_NAME_LENGTH && trimmed.none { it.isISOControl() } && isIban(iban)
    return trimmed.takeIf { valid }
}
