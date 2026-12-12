package no.nordicbank.dlt

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.header.internals.RecordHeader

// Headers ledger-service puts on an event when it sends it to the dead letter topic.
const val DLT_PREFIX = "dlt-"
const val ORIGINAL_TOPIC = "dlt-original-topic"
const val ORIGINAL_PARTITION = "dlt-original-partition"
const val ORIGINAL_OFFSET = "dlt-original-offset"
const val REASON = "dlt-reason"
const val FAILED_AT = "dlt-failed-at"

// Put on an event sent back, so it can be traced to the dead letter it came from.
const val REPLAYED_FROM = "replayed-from"

/** One event on the dead letter topic, and where it is there. */
class DeadLetter(val record: ConsumerRecord<String, String>) {
    val position = "${record.partition()}:${record.offset()}"

    fun header(name: String): String? = record.headers().lastHeader(name)?.value()?.let { String(it) }

    fun describe(): String {
        val from = "${header(ORIGINAL_TOPIC)} ${header(ORIGINAL_PARTITION)}:${header(ORIGINAL_OFFSET)}"
        // The reason can have line breaks in it. One dead letter is one line.
        val reason = header(REASON)?.replace(Regex("""\s+"""), " ")
        return "$position  key=${record.key()}  from $from  at ${header(FAILED_AT)}  $reason"
    }

    /**
     * The event as it was before it failed: same key, value and headers, without the dead letter headers.
     * It may only go back to the topic this dead letter topic belongs to. The header saying where it came
     * from could have been written by anyone who can write to the dead letter topic, so it is not trusted.
     */
    fun replayTo(deadLetterTopic: String): ProducerRecord<String, String> {
        val home = deadLetterTopic.removeSuffix(".dlt")
        val original = header(ORIGINAL_TOPIC)
        require(deadLetterTopic.endsWith(".dlt") && original == home) {
            "$position came from $original, not $home. Not sending it there."
        }
        val headers = record.headers().filterNot { it.key().startsWith(DLT_PREFIX) } +
            RecordHeader(REPLAYED_FROM, "$deadLetterTopic/$position".toByteArray())
        return ProducerRecord(home, null, record.key(), record.value(), headers)
    }
}
