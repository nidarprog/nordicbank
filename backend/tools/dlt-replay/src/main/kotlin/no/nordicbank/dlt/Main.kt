package no.nordicbank.dlt

import no.nordicbank.kafka.KafkaConnection
import kotlin.system.exitProcess

// Lists the events on the dead letter topic, and sends one back once whatever stopped it is fixed.
//
//   docker compose run --rm dlt-replay list
//   docker compose run --rm dlt-replay replay 2:4

private const val USAGE = "usage: list | replay <partition>:<offset>"

sealed interface Command {
    data object ListAll : Command

    data class Replay(val partition: Int, val offset: Long) : Command
}

fun parse(args: Array<String>): Command? {
    val position = args.getOrNull(1)?.split(":")
    return when {
        args.size == 1 && args[0] == "list" -> Command.ListAll
        args.size == 2 && args[0] == "replay" && position?.size == 2 -> {
            val partition = position[0].toIntOrNull()?.takeIf { it >= 0 }
            val offset = position[1].toLongOrNull()?.takeIf { it >= 0 }
            if (partition == null || offset == null) null else Command.Replay(partition, offset)
        }
        else -> null
    }
}

fun main(args: Array<String>) {
    val command = parse(args) ?: fail(USAGE)
    val topic = DeadLetterTopic(
        KafkaConnection.fromEnv("localhost:29092"),
        System.getenv("DLT_TOPIC") ?: "payments.payment-events.v1.dlt",
    )
    when (command) {
        Command.ListAll -> {
            val letters = topic.list()
            letters.forEach { println(it.describe()) }
            println("${letters.size} on ${topic.topic}")
        }
        is Command.Replay -> {
            val letter = topic.find(command.partition, command.offset)
                ?: fail("nothing at ${command.partition}:${command.offset} on ${topic.topic}")
            runCatching { topic.replay(letter) }.onFailure { fail(it.message.orEmpty()) }
            println("sent ${letter.position} back to ${letter.header(ORIGINAL_TOPIC)}")
        }
    }
}

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
