package dev.shibasis.reaktor.core.backend

import dev.shibasis.reaktor.core.time.ClockReading
import dev.shibasis.reaktor.core.truth.TruthClass
import java.nio.charset.CharacterCodingException
import kotlin.uuid.Uuid

/** Answers one `parity/vectors.txt` row the way `ParityCli` answers it through the C11 ABI. */
internal fun CoreKernel.answer(row: GoldenVector): String = try {
    val words = row.words.drop(1)
    when (row.operation) {
        in TruthQueries -> truths(row.operation, words)
        in IdentityQueries -> identity(row.operation, words)
        else -> clock(row.operation, words.map(String::toLong))
    }
} catch (_: IllegalArgumentException) {
    "invalid"
} catch (_: CharacterCodingException) {
    "invalid"
}

private val TruthQueries = setOf("rank", "join", "weakest")
private val IdentityQueries = setOf("uuid", "uuid8", "node", "node8", "child")

private fun CoreKernel.truths(operation: String, words: List<String>): String = when (operation) {
    "rank" -> truthRank(truth(words[0]))
    "join" -> join(truth(words[0]), truth(words[1])).ordinal
    else -> weakest(words[0].takeUnless { it == EMPTY }?.split(',').orEmpty().map(::truth)).ordinal
}.toString()

private fun CoreKernel.identity(operation: String, words: List<String>): String = when (operation) {
    "uuid" -> uuid(utf16(words[0]), utf16(words[1]))
    "uuid8" -> uuid(utf8(words[0]), utf8(words[1]))
    "node" -> nodeId(utf16(words[0]), utf16(words[1]))
    "node8" -> nodeId(utf8(words[0]), utf8(words[1]))
    else -> nodeId(Uuid.parse(words[0]), utf16(words[1]))
}.toString()

private fun CoreKernel.clock(operation: String, numbers: List<Long>): String {
    val first = reading(numbers[0], numbers[1])
    return when (operation) {
        "next" -> next(first, numbers[2]).words()
        "observe" -> observe(first, reading(numbers[2], numbers[3]), numbers[4], numbers[5])?.words() ?: "rejected"
        else -> compare(first, reading(numbers[2], numbers[3])).toString()
    }
}

private const val EMPTY = "-"

private fun truth(code: String): TruthClass =
    requireNotNull(TruthClass.entries.getOrNull(code.toInt())) { "No truth class has code $code" }

private fun utf16(hex: String): String =
    if (hex == EMPTY) "" else hex.chunked(size = 4).map { it.toInt(radix = 16).toChar() }.joinToString("")

private fun utf8(hex: String): String {
    val bytes = hex.takeUnless { it == EMPTY }.orEmpty().chunked(size = 2).map { it.toInt(radix = 16).toByte() }
    return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

private fun reading(wall: Long, counter: Long): ClockReading {
    require(counter in Int.MIN_VALUE..Int.MAX_VALUE) { "A clock counter is an Int, got $counter" }
    return ClockReading(wall, counter.toInt())
}

private fun ClockReading.words(): String = "$wallMillis $counter"
