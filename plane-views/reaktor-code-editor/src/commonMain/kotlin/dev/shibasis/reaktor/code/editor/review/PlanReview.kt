package dev.shibasis.reaktor.code.editor.review

import dev.shibasis.reaktor.code.CodeEvidence
import dev.shibasis.reaktor.code.CodeSpan
import dev.shibasis.reaktor.code.EvidenceTier
import dev.shibasis.reaktor.code.editor.CodeDocument
import dev.shibasis.reaktor.core.digest.Sha256 as CoreSha256
import dev.shibasis.reaktor.state.Move
import dev.shibasis.reaktor.state.StateMachine

/**
 * Identity fields returned by code.plan. The fingerprint identifies the exact proposal; [evidence] is the seal of the
 * qualified evidence code.plan bound into it, empty when the proposal was planned without semantic evidence.
 */
data class PlanProposal(
    val path: String,
    val sourceDigest: String,
    val fingerprint: String,
    val evidence: String = "",
) {
    init {
        require(path.isNotBlank())
        require(Sha256.matches(sourceDigest)) { "Expected a SHA-256 source digest" }
        require(Sha256.matches(fingerprint)) { "Expected a SHA-256 proposal fingerprint" }
    }

    private companion object {
        val Sha256 = Regex("[0-9a-f]{64}")
    }
}

/** A replacement at a zero-based, half-open span in the proposal's source snapshot. */
data class PlanHunk(
    val proposalDigest: String,
    val span: CodeSpan,
    val replacement: String,
    val evidence: CodeEvidence,
)

/** What a hunk may claim. Only [Verified] is semantic verification; the warnings are shown but never counted. */
sealed interface HunkVerdict {
    val tier: EvidenceTier
    val semantic: Boolean get() = this is Verified

    data object ParsedWarning : HunkVerdict {
        override val tier = EvidenceTier.Parsed
    }

    /** Resolved or Compiled evidence the proposal never sealed, so it qualifies nothing about this proposal. */
    data object UnboundWarning : HunkVerdict {
        override val tier = EvidenceTier.Parsed
    }

    enum class Verified(override val tier: EvidenceTier) : HunkVerdict {
        Resolved(EvidenceTier.Resolved),
        Compiled(EvidenceTier.Compiled),
    }

    companion object {
        /** Weakest first: the order the gutter resolves overlapping hunks in. */
        internal val Ranked: List<HunkVerdict> =
            listOf(ParsedWarning, UnboundWarning, Verified.Resolved, Verified.Compiled)

        /** Candidate-qualified admission: a qualified tier counts only when its seal is the one code.plan bound. */
        internal fun admit(proposal: PlanProposal, evidence: CodeEvidence): HunkVerdict = when {
            !evidence.tier.qualifiedForPlanning -> ParsedWarning
            evidence.candidateDigest != proposal.sourceDigest -> UnboundWarning
            proposal.evidence.isEmpty() || evidence.sealTag() != proposal.evidence -> UnboundWarning
            evidence.tier == EvidenceTier.Compiled -> Verified.Compiled
            else -> Verified.Resolved
        }
    }
}

enum class ReviewSessionPhase { Proposed, Reviewing, Reviewed, Discarded }

object ReviewSessionLifecycle : StateMachine<ReviewSessionPhase>(
    states = ReviewSessionPhase.entries,
    entry = setOf(ReviewSessionPhase.Proposed),
    finals = setOf(ReviewSessionPhase.Reviewed, ReviewSessionPhase.Discarded),
) {
    val begin by move(ReviewSessionPhase.Proposed, into = ReviewSessionPhase.Reviewing)
    val finish by move(ReviewSessionPhase.Reviewing, into = ReviewSessionPhase.Reviewed)
    val discard by move(
        setOf(ReviewSessionPhase.Proposed, ReviewSessionPhase.Reviewing),
        into = ReviewSessionPhase.Discarded,
    )
}

/**
 * A read-only review of hunks bound to one code.plan fingerprint and source snapshot. [verdicts] parallels [hunks];
 * the proposal is [semantic] only when every hunk is verified by evidence sealed into it.
 */
class PlanReview private constructor(
    val proposal: PlanProposal,
    val source: String,
    val hunks: List<PlanHunk>,
    val verdicts: List<HunkVerdict>,
    val gutter: EvidenceGutter,
    val phase: ReviewSessionPhase,
) {
    val semantic: Boolean get() = verdicts.all(HunkVerdict::semantic)

    fun begin(): PlanReview = transition(ReviewSessionLifecycle.begin)

    fun finish(): PlanReview = transition(ReviewSessionLifecycle.finish)

    fun discard(): PlanReview = transition(ReviewSessionLifecycle.discard)

    private fun transition(move: Move.To<ReviewSessionPhase>): PlanReview =
        PlanReview(proposal, source, hunks, verdicts, gutter, ReviewSessionLifecycle.step(phase, move))

    companion object {
        suspend fun open(proposal: PlanProposal, source: String, hunks: List<PlanHunk>): PlanReview {
            require(hunks.isNotEmpty()) { "A review needs at least one hunk" }
            require(CoreSha256.hex(source) == proposal.sourceDigest) { "Source changed since code.plan" }
            val document = CodeDocument.of(source)
            val ordered = hunks.sortedBy { it.span.start }
            ordered.forEach { requireBoundHunk(proposal, document, it) }
            val verdicts = ordered.map { HunkVerdict.admit(proposal, it.evidence) }
            val gutter = EvidenceGutter.layout(document.lineCount, ordered, verdicts)
            return PlanReview(proposal, source, ordered, verdicts, gutter, ReviewSessionPhase.Proposed)
        }

        private fun requireBoundHunk(proposal: PlanProposal, document: CodeDocument, hunk: PlanHunk) {
            require(hunk.proposalDigest == proposal.fingerprint) { "Hunk belongs to a different code.plan proposal" }
            require(hunk.evidence.candidateDigest == proposal.sourceDigest) {
                "Hunk evidence describes a different source"
            }
            require(hunk.span == hunk.span.ordered && document.clamp(hunk.span) == hunk.span) {
                "Hunk span is outside the source snapshot"
            }
        }
    }
}
