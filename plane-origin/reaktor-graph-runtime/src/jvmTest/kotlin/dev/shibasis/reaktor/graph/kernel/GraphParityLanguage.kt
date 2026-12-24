package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.GoldenVector
import dev.shibasis.reaktor.core.backend.GoldenVectors
import dev.shibasis.reaktor.portgraph.graph.Topology
import dev.shibasis.reaktor.portgraph.port.Cardinality

/** One `topology` row: the arrays as Kotlin holds them and the member count the row declares. */
private class Fixture(val topology: Topology, val declared: Int)

/**
 * Answers the rows of `parity/vectors.txt` through one [GraphKernel], spelled as the C11 parity CLI
 * prints them. A NULL array becomes an empty one, which every Kotlin core refuses or accepts exactly
 * where the C ABI does.
 */
internal class GraphParityLanguage(vectors: GoldenVectors) {
    private val fixtures: Map<String, Fixture> = vectors.rows
        .filter { it.operation == "topology" }
        .associate { row -> row.words[1] to fixture(row.words) }

    fun answer(kernel: GraphKernel, row: GoldenVector): String = try {
        when (row.operation) {
            "topology" -> kernel.teardown(fixtures.getValue(row.words[1]).topology).let { "ok" }
            "resolve" -> kernel.resolve(query(row.words)).spelled()
            else -> topologyQuery(kernel, row.words)
        }
    } catch (_: IllegalArgumentException) {
        "invalid"
    }

    private fun topologyQuery(kernel: GraphKernel, words: List<String>): String {
        val fixture = fixtures.getValue(words[1])
        return when (words[0]) {
            "teardown" -> listed(kernel.teardown(fixture.topology).toList())
            "cycles" -> flagged(kernel.cycles(fixture.topology))
            else -> flagged(kernel.relied(fixture.topology, activity(words[2], fixture.declared)))
        }
    }
}

private fun fixture(words: List<String>): Fixture {
    val declared = words[2].toUInt().toInt()
    val offsets = words[4].unsignedWords()
    val providers = words[5].unsignedWords()
    check(words[4] == "null" || offsets.size == declared + 1) { "Row ${words[1]} declares $declared members" }
    check(words[5] == "null" || providers.size == words[3].toInt()) { "Row ${words[1]} declares ${words[3]} edges" }
    return Fixture(Topology(offsets, providers), declared)
}

private fun String.unsignedWords(): IntArray =
    if (this == "null" || this == "-") IntArray(0) else split(',').map { it.toUInt().toInt() }.toIntArray()

private fun activity(text: String, members: Int): BooleanArray = when (text) {
    "all" -> BooleanArray(members) { true }
    "none" -> BooleanArray(members)
    "-" -> BooleanArray(0)
    else -> BooleanArray(text.length) { text[it] == '1' }
}

private fun query(words: List<String>): OfferQuery = OfferQuery(
    cardinality = Cardinality.valueOf(words[1].replaceFirstChar(Char::uppercaseChar)),
    partition = words[3].toUInt().toInt(),
    unkeyed = words[4] == "1",
    pass = if (words[2] == "keyed") WiringPass.Keyed else WiringPass.Any,
    candidates = if (words[5] == "-") emptyList() else words[5].split(',').map(::candidate),
)

private fun candidate(text: String): Candidate {
    val fields = text.split(':')
    return Candidate(
        scope = fields[0].toUInt().toInt(),
        partition = fields[1].toUInt().toInt(),
        priority = fields[2].toInt(),
        ordinal = fields[3].toInt(),
        keyed = fields[4] == "1",
    )
}

private fun Resolution.spelled(): String = "${verdict.name.lowercase()} ${listed(chosen)}"

private fun listed(members: List<Int>): String = if (members.isEmpty()) "-" else members.joinToString(",")

private fun flagged(flags: BooleanArray): String = listed(flags.indices.filter { flags[it] })
