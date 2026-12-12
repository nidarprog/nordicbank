package no.nordicbank.account.support

import kotlinx.serialization.Serializable
import no.nordicbank.account.audit.Requester
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** How long the customer has to answer, and how long a yes lasts. */
data class SupportSettings(
    val answerWithin: Duration = Duration.ofMinutes(DEFAULT_ANSWER_MINUTES),
    val accessFor: Duration = Duration.ofMinutes(DEFAULT_ACCESS_MINUTES),
)

private const val DEFAULT_ANSWER_MINUTES = 10L
private const val DEFAULT_ACCESS_MINUTES = 30L

enum class AccessStatus { REQUESTED, GRANTED, DENIED, ENDED, EXPIRED }

data class SupportAccess(
    val id: UUID,
    val customerId: UUID,
    val staffId: UUID,
    val staffName: String,
    val reason: String,
    val caseRef: String,
    /** As stored. Use [statusAt], a request or a yes can have run out since. */
    val stored: AccessStatus,
    val requestedAt: Instant,
    val answerBy: Instant,
    val decidedAt: Instant?,
    val expiresAt: Instant?,
    val endedAt: Instant?,
) {
    fun statusAt(now: Instant): AccessStatus = when {
        stored == AccessStatus.REQUESTED && !now.isBefore(answerBy) -> AccessStatus.EXPIRED
        stored == AccessStatus.GRANTED && expiresAt != null && !now.isBefore(expiresAt) -> AccessStatus.EXPIRED
        else -> stored
    }

    fun isOpenAt(now: Instant) = statusAt(now) in setOf(AccessStatus.REQUESTED, AccessStatus.GRANTED)
}

/** What support sends to ask for access. The customer is found by one of their account numbers. */
@Serializable
data class AccessRequestDto(val iban: String, val reason: String, val caseRef: String)

private val CASE_REF = Regex("^[A-Za-z0-9-]{3,40}$")
private const val MIN_REASON = 10
private const val MAX_REASON = 200

/** Null unless the reason says something and the case number looks like one. */
fun AccessRequestDto.validated(): AccessRequestDto? {
    val trimmed = copy(reason = reason.trim(), caseRef = caseRef.trim())
    val ok = trimmed.reason.length in MIN_REASON..MAX_REASON && CASE_REF.matches(trimmed.caseRef)
    return trimmed.takeIf { ok }
}

sealed interface RequestAccess {
    data class Requested(val access: SupportAccess) : RequestAccess

    data object NoSuchAccount : RequestAccess

    data object OwnAccount : RequestAccess

    data class AlreadyOpen(val access: SupportAccess) : RequestAccess
}

sealed interface ChangeAccess {
    data class Changed(val access: SupportAccess) : ChangeAccess

    data object NotFound : ChangeAccess

    /** Already answered, ended or run out. */
    data object NotOpen : ChangeAccess
}

interface SupportAccessRepository {
    suspend fun request(requester: Requester, staffName: String, request: AccessRequestDto): RequestAccess

    /** The customer's latest requests, newest first. */
    suspend fun forCustomer(customerId: UUID, limit: Int): List<SupportAccess>

    /** The latest requests one person in support has made, newest first. */
    suspend fun forStaff(staffId: UUID, limit: Int): List<SupportAccess>

    /** The customer says yes or no to a request that is still waiting. */
    suspend fun answer(requester: Requester, id: UUID, grant: Boolean): ChangeAccess

    /** Ends a request or a yes before its time. Either the customer or the person in support may. */
    suspend fun end(requester: Requester, id: UUID): ChangeAccess

    /** The access, if [staffId] asked for it and the customer's yes still holds. */
    suspend fun granted(staffId: UUID, id: UUID): SupportAccess?
}

/** All but the last four, so support can tell the accounts apart without the whole number. */
fun maskIban(iban: String): String =
    if (iban.length <= VISIBLE) iban else "*".repeat(iban.length - VISIBLE) + iban.takeLast(VISIBLE)

private const val VISIBLE = 4

@Serializable
data class SupportAccessDto(
    val id: String,
    val staffName: String,
    val reason: String,
    val caseRef: String,
    val status: String,
    val requestedAt: String,
    val answerBy: String,
    val expiresAt: String?,
)

fun SupportAccess.toDto(now: Instant) = SupportAccessDto(
    id = id.toString(),
    staffName = staffName,
    reason = reason,
    caseRef = caseRef,
    status = statusAt(now).name.lowercase(),
    requestedAt = requestedAt.toString(),
    answerBy = answerBy.toString(),
    expiresAt = expiresAt?.toString(),
)
