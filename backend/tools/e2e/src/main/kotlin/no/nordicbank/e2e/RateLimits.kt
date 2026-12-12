@file:Suppress("MagicNumber")

package no.nordicbank.e2e

import java.util.UUID

private const val MOST_WRITES_TRIED = 40

// account-service counts each customer's requests in Redis, reads and writes apart, and answers 429 past the
// limit (20 writes a minute by default). Ola's token can't pay, so his tries are refused anyway, but they
// still count. Last in the fintech checks, since Ola can't write for the rest of the minute.
fun rateLimitChecks(ola: Customer) {
    val body = payment(OLA_CHECKING, KARI_CHECKING, "1.00")
    val answers = generateSequence { pay(ola, UUID.randomUUID().toString(), body) }
        .take(MOST_WRITES_TRIED)
        .takeWhileInclusive { it.statusCode() != 429 }
        .toList()
    val limited = answers.last()
    check("a customer who sends too many payments in a minute gets 429 with Retry-After") {
        limited.statusCode() == 429 &&
            limited.body().contains("rate_limited") &&
            limited.headers().firstValue("Retry-After").map { it.toInt() in 1..60 }.orElse(false)
    }
    check("the refused tries before that were refused for the missing scope, and still counted") {
        answers.size > 1 && answers.dropLast(1).all { it.statusCode() == 403 }
    }
    check("reads have their own limit, so he can still see his account") {
        val url = "$accountsPublic/accounts"
        get("$accounts/accounts", "DPoP ${ola.token}", ola.key.proof("GET", url, ola.token)).statusCode() == 200
    }
}

private fun <T> Sequence<T>.takeWhileInclusive(keep: (T) -> Boolean): Sequence<T> = sequence {
    for (item in this@takeWhileInclusive) {
        yield(item)
        if (!keep(item)) break
    }
}
