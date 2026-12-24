package dev.shibasis.reaktor.core.backend

import java.io.File

/** One pinned parity row: a query in its kernel's parity language and the answer the spec oracle gave. */
data class GoldenVector(val words: List<String>, val answer: String) {
    val operation: String get() = words.first()

    override fun toString(): String = "${words.joinToString(" ")} | $answer"
}

/**
 * The parity vectors a dual-stack kernel pins in `parity/vectors.txt`, written from its spec by
 * `parity/run_parity.py`. The C++ core replays them through the C11 ABI; JVM tests replay them through
 * every Kotlin-reachable core, so the spec, C++23 and Kotlin are locked to one answer per query.
 */
class GoldenVectors(val fingerprint: Long, val rows: List<GoldenVector>) {
    /** Rows any of [cores] answers differently from the spec, each with the core's index and answer. */
    fun <K : Any> mismatches(cores: List<K>, answer: (K, GoldenVector) -> String): List<String> =
        rows.flatMap { row ->
            cores.mapIndexedNotNull { index, core ->
                answer(core, row).takeIf { it != row.answer }?.let { "core $index answered '$it' to $row" }
            }
        }

    companion object {
        private const val FINGERPRINT = "# fingerprint "
        private const val SEPARATOR = " | "

        fun read(file: File): GoldenVectors {
            val lines = file.readLines()
            val fingerprint = lines.first { it.startsWith(FINGERPRINT) }.removePrefix(FINGERPRINT)
            val rows = lines.filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
                GoldenVector(line.substringBefore(SEPARATOR).split(' '), line.substringAfter(SEPARATOR))
            }
            return GoldenVectors(fingerprint.removePrefix("0x").toULong(radix = 16).toLong(), rows)
        }

        /** The vectors of [library], named by the `reaktor.<kernel>.vectors` property its JVM tests set. */
        fun of(library: NativeLibrary): GoldenVectors {
            val property = "reaktor.${library.kernel}.vectors"
            return read(File(checkNotNull(System.getProperty(property)) { "Set -D$property to parity/vectors.txt" }))
        }
    }
}
