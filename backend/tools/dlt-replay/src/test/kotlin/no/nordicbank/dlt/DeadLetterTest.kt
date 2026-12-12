package no.nordicbank.dlt

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.header.internals.RecordHeaders
import org.apache.kafka.common.record.TimestampType
import java.util.Optional

private const val DLT = "payments.payment-events.v1.dlt"

fun deadLetter(
    originalTopic: String = "payments.payment-events.v1",
    offset: Long = 4,
): ConsumerRecord<String, String> {
    val headers = RecordHeaders(
        listOf(
            RecordHeader("event-type", "PaymentCompleted".toByteArray()),
            RecordHeader(ORIGINAL_TOPIC, originalTopic.toByteArray()),
            RecordHeader(ORIGINAL_PARTITION, "1".toByteArray()),
            RecordHeader(ORIGINAL_OFFSET, "17".toByteArray()),
            RecordHeader(REASON, "database refused it,\n  22001".toByteArray()),
            RecordHeader(FAILED_AT, "2026-12-05T21:13:25Z".toByteArray()),
        ),
    )
    return ConsumerRecord(
        DLT,
        2,
        offset,
        0L,
        TimestampType.CREATE_TIME,
        0,
        0,
        "payment-1",
        """{"eventId":"x"}""",
        headers,
        Optional.empty(),
    )
}

private fun ProducerRecord<String, String>.header(name: String) =
    headers().lastHeader(name)?.value()?.let { String(it) }

class DeadLetterTest :
    FunSpec({
        test("a replayed event goes home as it was, without the dead letter headers, saying where it was") {
            val record = DeadLetter(deadLetter()).replayTo(DLT)

            record.topic() shouldBe "payments.payment-events.v1"
            record.key() shouldBe "payment-1"
            record.value() shouldBe """{"eventId":"x"}"""
            record.partition().shouldBeNull()
            record.headers().map { it.key() } shouldBe listOf("event-type", REPLAYED_FROM)
            record.header(REPLAYED_FROM) shouldBe "$DLT/2:4"
        }

        test("an event that says it came from another topic is not sent there") {
            shouldThrow<IllegalArgumentException> {
                DeadLetter(deadLetter(originalTopic = "accounts.account-events.v1")).replayTo(DLT)
            }
            shouldThrow<IllegalArgumentException> { DeadLetter(deadLetter()).replayTo("payments.payment-events.v1") }
        }

        test("a dead letter is shown on one line with where it came from and why") {
            DeadLetter(deadLetter()).describe() shouldBe
                "2:4  key=payment-1  from payments.payment-events.v1 1:17  at 2026-12-05T21:13:25Z  " +
                "database refused it, 22001"
        }

        test("only list and replay with a partition and offset are understood") {
            parse(arrayOf("list")) shouldBe Command.ListAll
            parse(arrayOf("replay", "2:4")) shouldBe Command.Replay(2, 4)
            listOf(
                arrayOf(),
                arrayOf("replay"),
                arrayOf("replay", "2"),
                arrayOf("replay", "a:4"),
                arrayOf("replay", "-1:4"),
                arrayOf("replay", "2:4:1"),
                arrayOf("list", "extra"),
                arrayOf("delete", "2:4"),
            ).forEach { parse(it).shouldBeNull() }
        }
    })
