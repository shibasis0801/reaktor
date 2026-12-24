package dev.shibasis.reaktor.telemetry.genai

import dev.shibasis.reaktor.service.ServiceSpan
import kotlinx.serialization.Serializable

@Serializable
enum class CoverageStatus {
    NO_INGRESS,
    HEALTHY,
    DEGRADED,
}

@Serializable
enum class DigestCoverageQualification {
    QUALIFIED,
    PARTIAL,
    STALE,
    UNAVAILABLE,
    NO_INGRESS,
}

@Serializable
data class ObservedCoverageReport(
    val observed: Long,
    val ingressReachable: Long,
    val ratio: Double,
    val unobserved: Long,
    val status: CoverageStatus,
    val unobservedTargets: List<String> = emptyList(),
)

@Serializable
data class CoverageTarget(
    val targetId: String,
    val deployedDigest: String = "",
    val kind: String = "",
)

@Serializable
data class ObservedSpanSample(
    val targetId: String,
    val graphDigest: String,
    val timestampMillis: Long,
)

@Serializable
data class DeployedDigestCoverageQuery(
    val windowEndMillis: Long?,
    val nowMillis: Long,
    val horizonMillis: Long = DEFAULT_HORIZON_MILLIS,
    val staleAfterMillis: Long = DEFAULT_STALE_AFTER_MILLIS,
    val minimumThreshold: Double = 0.95,
    val partial: Boolean = false,
    val unavailableReason: String? = null,
) {
    init {
        require(horizonMillis > 0L) { "horizonMillis must be positive" }
        require(staleAfterMillis >= 0L) { "staleAfterMillis must be non-negative" }
        require(minimumThreshold in 0.0..1.0) { "minimumThreshold must be in 0.0..1.0" }
    }

    companion object {
        const val DEFAULT_HORIZON_MILLIS: Long = 24L * 60 * 60 * 1000
        const val DEFAULT_STALE_AFTER_MILLIS: Long = 5L * 60 * 1000
    }
}

@Serializable
data class DeployedDigestCoverageReport(
    val report: ObservedCoverageReport,
    val qualification: DigestCoverageQualification,
    val deployedDigests: List<String>,
    val matchedSpanCount: Long,
    val mismatchedDigestSpanCount: Long,
    val unattributedSpanCount: Long,
    val outOfWindowSpanCount: Long,
    val horizonMillis: Long,
    val unobservedByDigest: Map<String, List<String>> = emptyMap(),
    val unavailableReason: String? = null,
)

/**
 * Computes Observed Coverage (`observed / ingressReachable`) with fail-closed zero handling,
 * set-based intersection so off-ingress spans cannot inflate coverage above 1.0, and deployed-digest
 * attribution filtering so stale-release spans cannot mask missing coverage on the live release.
 */
object ObservedCoverage {
    fun compute(
        observed: Long,
        ingressReachable: Long,
        minimumThreshold: Double = 0.95,
    ): ObservedCoverageReport {
        require(observed >= 0L) { "observed count must be non-negative" }
        require(ingressReachable >= 0L) { "ingressReachable count must be non-negative" }
        require(minimumThreshold in 0.0..1.0) { "minimumThreshold must be in 0.0..1.0" }
        if (ingressReachable == 0L) {
            return ObservedCoverageReport(
                observed = 0L,
                ingressReachable = 0L,
                ratio = 0.0,
                unobserved = 0L,
                status = CoverageStatus.NO_INGRESS,
            )
        }
        val boundedObserved = observed.coerceAtMost(ingressReachable)
        val ratio = boundedObserved.toDouble() / ingressReachable.toDouble()
        val status = if (ratio >= minimumThreshold) CoverageStatus.HEALTHY else CoverageStatus.DEGRADED
        return ObservedCoverageReport(
            observed = boundedObserved,
            ingressReachable = ingressReachable,
            ratio = ratio,
            unobserved = ingressReachable - boundedObserved,
            status = status,
        )
    }

    fun compute(
        observedTargets: Set<String>,
        ingressReachableTargets: Set<String>,
        minimumThreshold: Double = 0.95,
    ): ObservedCoverageReport {
        val covered = observedTargets intersect ingressReachableTargets
        val missing = (ingressReachableTargets - observedTargets).sorted()
        val base = compute(covered.size.toLong(), ingressReachableTargets.size.toLong(), minimumThreshold)
        return base.copy(unobservedTargets = missing)
    }

    fun computeDeployedDigestFromSpans(
        targets: Collection<CoverageTarget>,
        spans: Collection<ServiceSpan>,
        query: DeployedDigestCoverageQuery,
    ): DeployedDigestCoverageReport = computeDeployedDigest(
        targets = targets,
        samples = spans.map { ObservedSpanSample(it.node, it.graphDigest, it.startedMillis) },
        query = query,
    )

    fun computeDeployedDigest(
        targets: Collection<CoverageTarget>,
        samples: Collection<ObservedSpanSample>,
        query: DeployedDigestCoverageQuery,
    ): DeployedDigestCoverageReport {
        val denominator = targets
            .filter { it.targetId.isNotBlank() }
            .associateBy { it.targetId }
        val deployedDigests = denominator.values
            .mapNotNull { it.deployedDigest.takeIf(String::isNotBlank) }
            .distinct()
            .sorted()
            .toSet()
        if (query.windowEndMillis == null || query.unavailableReason != null) {
            return unavailableDigestReport(denominator, deployedDigests, query)
        }
        if (denominator.isEmpty()) {
            return noIngressDigestReport(deployedDigests, query)
        }
        val tally = tallyDeployedSpans(denominator, deployedDigests, samples, query)
        val report = compute(tally.observedTargets, denominator.keys, query.minimumThreshold)
        val stale = query.nowMillis - query.windowEndMillis > query.staleAfterMillis
        val qualification = when {
            stale -> DigestCoverageQualification.STALE
            query.partial -> DigestCoverageQualification.PARTIAL
            else -> DigestCoverageQualification.QUALIFIED
        }
        val unobservedByDigest = groupUnobservedByDigest(denominator, report.unobservedTargets)
        return DeployedDigestCoverageReport(
            report = report,
            qualification = qualification,
            deployedDigests = deployedDigests.toList(),
            matchedSpanCount = tally.matched,
            mismatchedDigestSpanCount = tally.mismatched,
            unattributedSpanCount = tally.unattributed,
            outOfWindowSpanCount = tally.outOfWindow,
            horizonMillis = query.horizonMillis,
            unobservedByDigest = unobservedByDigest,
        )
    }

    private fun unavailableDigestReport(
        denominator: Map<String, CoverageTarget>,
        deployedDigests: Set<String>,
        query: DeployedDigestCoverageQuery,
    ): DeployedDigestCoverageReport {
        val missing = denominator.keys.sorted()
        val report = compute(emptySet(), denominator.keys, query.minimumThreshold)
        return DeployedDigestCoverageReport(
            report = report,
            qualification = DigestCoverageQualification.UNAVAILABLE,
            deployedDigests = deployedDigests.toList(),
            matchedSpanCount = 0L,
            mismatchedDigestSpanCount = 0L,
            unattributedSpanCount = 0L,
            outOfWindowSpanCount = 0L,
            horizonMillis = query.horizonMillis,
            unobservedByDigest = groupUnobservedByDigest(denominator, missing),
            unavailableReason = query.unavailableReason ?: "No retained telemetry read window available",
        )
    }

    private fun noIngressDigestReport(
        deployedDigests: Set<String>,
        query: DeployedDigestCoverageQuery,
    ): DeployedDigestCoverageReport = DeployedDigestCoverageReport(
        report = compute(0L, 0L, query.minimumThreshold),
        qualification = DigestCoverageQualification.NO_INGRESS,
        deployedDigests = deployedDigests.toList(),
        matchedSpanCount = 0L,
        mismatchedDigestSpanCount = 0L,
        unattributedSpanCount = 0L,
        outOfWindowSpanCount = 0L,
        horizonMillis = query.horizonMillis,
    )

    private fun tallyDeployedSpans(
        denominator: Map<String, CoverageTarget>,
        deployedDigests: Set<String>,
        samples: Collection<ObservedSpanSample>,
        query: DeployedDigestCoverageQuery,
    ): DigestSpanTally {
        val end = requireNotNull(query.windowEndMillis)
        val start = end - query.horizonMillis
        val observed = LinkedHashSet<String>()
        var matched = 0L
        var mismatched = 0L
        var unattributed = 0L
        var outOfWindow = 0L
        for (sample in samples) {
            if (sample.timestampMillis !in start..end) {
                outOfWindow++
                continue
            }
            if (sample.targetId.isBlank() || sample.graphDigest.isBlank()) {
                unattributed++
                continue
            }
            val expected = denominator[sample.targetId]
            when {
                expected != null && (expected.deployedDigest.isBlank() || sample.graphDigest == expected.deployedDigest) -> {
                    observed += sample.targetId
                    matched++
                }

                deployedDigests.isNotEmpty() && sample.graphDigest !in deployedDigests -> mismatched++
                expected != null -> mismatched++
                else -> matched++
            }
        }
        return DigestSpanTally(observed, matched, mismatched, unattributed, outOfWindow)
    }

    private fun groupUnobservedByDigest(
        denominator: Map<String, CoverageTarget>,
        unobservedTargets: List<String>,
    ): Map<String, List<String>> = unobservedTargets
        .groupBy { targetId -> denominator[targetId]?.deployedDigest.orEmpty().ifBlank { "unversioned" } }
        .entries
        .sortedBy { it.key }
        .associate { it.key to it.value }

    private data class DigestSpanTally(
        val observedTargets: Set<String>,
        val matched: Long,
        val mismatched: Long,
        val unattributed: Long,
        val outOfWindow: Long,
    )
}
