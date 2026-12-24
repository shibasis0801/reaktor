package dev.shibasis.reaktor.service.kernel

import dev.shibasis.reaktor.core.backend.GoldenVector
import dev.shibasis.reaktor.service.contract.Effect
import dev.shibasis.reaktor.service.contract.McpExposure

/**
 * Answers the rows of `parity/vectors.txt` through one [ServiceKernel], spelled as the C11 parity CLI
 * prints them. Statuses above Int.MAX_VALUE ride in an Int as their two's complement, where both cores
 * read them as statuses no rule names.
 */
internal object ServiceParityLanguage {
    fun answer(kernel: ServiceKernel, row: GoldenVector): String {
        val words = row.words
        return when (row.operation) {
            "opid" -> opId(kernel, words[1])
            "classify" -> kernel.classify(status(words[1])).name.lowercase()
            "retry" -> retry(kernel, words)
            else -> kernel.mcpVisibility(McpExposure.valueOf(words[1]), Effect.valueOf(words[2])).name.lowercase()
        }
    }

    /** The bytes a hex word spells, `-` standing for none. */
    fun bytes(hex: String): ByteArray =
        if (hex == "-") ByteArray(0) else hex.chunked(2).map { it.toInt(radix = 16).toByte() }.toByteArray()

    private fun opId(kernel: ServiceKernel, hex: String): String = try {
        kernel.opId(bytes(hex)).toString(radix = 16).padStart(length = 8, padChar = '0')
    } catch (_: IllegalArgumentException) {
        "invalid"
    }

    private fun retry(kernel: ServiceKernel, words: List<String>): String {
        val kind = FailureKind.valueOf(words[1])
        val allowed = kernel.mayRetry(kind, status(words[2]), words[3] == "1", words[4] == "1")
        return if (allowed) "yes" else "no"
    }

    private fun status(word: String): Int = word.toUInt().toInt()
}
