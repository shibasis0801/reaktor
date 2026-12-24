package dev.shibasis.reaktor.pdf

import dev.shibasis.reaktor.core.digest.Sha256
import kotlinx.serialization.Serializable

/**
 * Cryptographic SHA-256 digest anchoring an ingested document or chunk to its source bytes.
 */
@Serializable
data class ProvenanceDigest(
    val algorithm: String = ALGORITHM_SHA256,
    val hex: String,
) {
    init {
        require(algorithm == ALGORITHM_SHA256) { "Unsupported provenance digest algorithm '$algorithm'" }
        require(hex.length == SHA256_HEX_LENGTH && hex.all(::isLowerHexDigit)) {
            "SHA-256 provenance digest must be $SHA256_HEX_LENGTH lowercase hex characters"
        }
    }

    val uri: String
        get() = "$algorithm:$hex"

    companion object {
        const val ALGORITHM_SHA256: String = "sha256"
        private const val SHA256_HEX_LENGTH: Int = 64

        fun sha256(bytes: ByteArray): ProvenanceDigest =
            ProvenanceDigest(ALGORITHM_SHA256, Sha256.hex(bytes))

        fun sha256(text: String): ProvenanceDigest =
            sha256(text.encodeToByteArray())

        fun forDocument(rawBytes: ByteArray): ProvenanceDigest =
            sha256(rawBytes)

        fun forChunk(
            documentDigest: ProvenanceDigest,
            pageNumber: Int,
            chunkIndex: Int,
            pageChunkIndex: Int,
            text: String,
        ): ProvenanceDigest =
            sha256("reaktor.pdf.chunk.v1|${documentDigest.hex}|$pageNumber|$chunkIndex|$pageChunkIndex\n$text")

        fun forRoot(
            documentDigest: ProvenanceDigest,
            chunkDigests: List<ProvenanceDigest>,
        ): ProvenanceDigest {
            val payload = buildString {
                append("reaktor.pdf.root.v1|")
                append(documentDigest.hex)
                for (digest in chunkDigests) {
                    append('\n')
                    append(digest.hex)
                }
            }
            return sha256(payload)
        }

        private fun isLowerHexDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f'
    }
}
