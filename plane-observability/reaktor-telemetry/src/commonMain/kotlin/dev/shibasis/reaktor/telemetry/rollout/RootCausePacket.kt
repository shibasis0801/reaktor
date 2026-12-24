package dev.shibasis.reaktor.telemetry.rollout

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class BlastRadius(
    val affectedRoutes: List<String> = emptyList(),
    val affectedTenantsCount: Int = 0,
    val trafficSharePercent: Double = 0.0,
    val estimatedImpactedRequests: Long = 0L,
)

@Serializable
data class RankedSuspect(
    val id: String,
    val kind: String,
    val score: Double,
    val summary: String,
    val evidenceDigest: String,
)

/**
 * Compact, PII-free diagnostic packet emitted on sequential rollout auto-halt.
 * Guaranteed <= [MAX_PACKET_BYTES] (3,072 bytes) when serialized via [encodeBounded].
 */
@Serializable
data class RootCausePacket(
    val trigger: String,
    val candidateDigest: String,
    val metricName: String,
    val thetaHat: Double,
    val likelihoodRatio: Double,
    val alpha: Double,
    val baselineSamples: Long,
    val candidateSamples: Long,
    val blastRadius: BlastRadius,
    val suspects: List<RankedSuspect>,
    val evidenceDigests: List<String>,
) {
    fun scrubbed(): RootCausePacket {
        val topSuspects = suspects
            .sortedByDescending { it.score }
            .take(MAX_SUSPECTS)
            .map { suspect ->
                suspect.copy(
                    id = cleanField(suspect.id, MAX_ID_BYTES),
                    kind = cleanField(suspect.kind, MAX_KIND_BYTES),
                    summary = cleanField(suspect.summary, MAX_SUMMARY_BYTES),
                    evidenceDigest = cleanField(suspect.evidenceDigest, MAX_DIGEST_BYTES),
                )
            }
        val cleanRoutes = blastRadius.affectedRoutes
            .map { cleanField(it, MAX_ROUTE_BYTES) }
            .distinct()
            .take(MAX_ROUTES)
        val cleanDigests = evidenceDigests
            .map { cleanField(it, MAX_DIGEST_BYTES) }
            .distinct()
            .take(MAX_EVIDENCE_DIGESTS)
        return copy(
            trigger = cleanField(trigger, MAX_ID_BYTES),
            candidateDigest = cleanField(candidateDigest, MAX_DIGEST_BYTES),
            metricName = cleanField(metricName, MAX_ID_BYTES),
            blastRadius = blastRadius.copy(affectedRoutes = cleanRoutes),
            suspects = topSuspects,
            evidenceDigests = cleanDigests,
        )
    }

    /** Encodes a PII-scrubbed compact JSON representation strictly bounded to <= 3,072 UTF-8 bytes. */
    fun encodeBounded(): String {
        var current = scrubbed()
        var encoded = encode(current)
        if (encoded.utf8Size() <= MAX_PACKET_BYTES) return verified(encoded)

        current = current.trimCollections(summaryBytes = 96, routeLimit = 8, digestLimit = 8)
        encoded = encode(current)
        if (encoded.utf8Size() <= MAX_PACKET_BYTES) return verified(encoded)

        current = current.shrinkSuspects(summaryBytes = 48, routeLimit = 4, digestLimit = 4)
        encoded = encode(current)
        if (encoded.utf8Size() <= MAX_PACKET_BYTES) return verified(encoded)

        current = current.shrinkTailFields()
        return verified(encode(current))
    }

    private fun trimCollections(summaryBytes: Int, routeLimit: Int, digestLimit: Int): RootCausePacket = copy(
        suspects = suspects.map { it.copy(summary = clipUtf8(it.summary, summaryBytes)) },
        blastRadius = blastRadius.copy(affectedRoutes = blastRadius.affectedRoutes.take(routeLimit)),
        evidenceDigests = evidenceDigests.take(digestLimit),
    )

    private fun shrinkSuspects(summaryBytes: Int, routeLimit: Int, digestLimit: Int): RootCausePacket {
        var current = trimCollections(summaryBytes, routeLimit, digestLimit)
        var suspectLimit = current.suspects.size
        while (encode(current).utf8Size() > MAX_PACKET_BYTES && suspectLimit > 0) {
            suspectLimit--
            current = current.copy(suspects = current.suspects.take(suspectLimit))
        }
        return current
    }

    private fun shrinkTailFields(): RootCausePacket {
        var current = this
        while (encode(current).utf8Size() > MAX_PACKET_BYTES && current.evidenceDigests.isNotEmpty()) {
            current = current.copy(evidenceDigests = current.evidenceDigests.dropLast(1))
        }
        while (encode(current).utf8Size() > MAX_PACKET_BYTES && current.blastRadius.affectedRoutes.isNotEmpty()) {
            val remainingRoutes = current.blastRadius.affectedRoutes.dropLast(1)
            current = current.copy(blastRadius = current.blastRadius.copy(affectedRoutes = remainingRoutes))
        }
        if (encode(current).utf8Size() > MAX_PACKET_BYTES) {
            current = current.copy(
                trigger = clipUtf8(current.trigger, 48),
                candidateDigest = clipUtf8(current.candidateDigest, 64),
                metricName = clipUtf8(current.metricName, 48),
            )
        }
        return current
    }

    companion object {
        const val MAX_PACKET_BYTES: Int = 3_072
        const val MAX_SUSPECTS: Int = 5
        private const val MAX_ROUTES: Int = 16
        private const val MAX_EVIDENCE_DIGESTS: Int = 16
        private const val MAX_SUMMARY_BYTES: Int = 180
        private const val MAX_ROUTE_BYTES: Int = 96
        private const val MAX_ID_BYTES: Int = 96
        private const val MAX_KIND_BYTES: Int = 48
        private const val MAX_DIGEST_BYTES: Int = 80

        private val CompactJson = Json {
            prettyPrint = false
            encodeDefaults = true
        }

        private fun encode(packet: RootCausePacket): String = CompactJson.encodeToString(serializer(), packet)

        private fun verified(encoded: String): String {
            check(encoded.utf8Size() <= MAX_PACKET_BYTES) {
                "RootCausePacket still exceeds $MAX_PACKET_BYTES bytes (${encoded.utf8Size()})"
            }
            check(!PiiScrubber.containsPii(encoded)) {
                "RootCausePacket retained redacted material after scrubbing"
            }
            return encoded
        }

        private fun cleanField(text: String, maxBytes: Int): String =
            PiiScrubber.scrub(clipUtf8(PiiScrubber.scrub(text), maxBytes))

        private fun clipUtf8(text: String, maxBytes: Int): String {
            if (text.utf8Size() <= maxBytes) return text
            var cut = minOf(text.length, maxBytes)
            while (cut > 0 && text.substring(0, cut).utf8Size() > maxBytes) {
                cut--
            }
            if (cut > 0 && text[cut - 1].isHighSurrogate()) {
                cut--
            }
            return text.substring(0, cut)
        }

        private fun String.utf8Size(): Int = encodeToByteArray().size
    }
}
