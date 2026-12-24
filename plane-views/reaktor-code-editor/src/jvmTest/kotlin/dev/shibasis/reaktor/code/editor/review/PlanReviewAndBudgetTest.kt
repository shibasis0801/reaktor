package dev.shibasis.reaktor.code.editor.review

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.shibasis.reaktor.code.CodeEvidence
import dev.shibasis.reaktor.code.CodePosition
import dev.shibasis.reaktor.code.CodeSpan
import dev.shibasis.reaktor.code.CodeWorkspace
import dev.shibasis.reaktor.code.EvidenceTier
import dev.shibasis.reaktor.code.editor.CodeDocument
import dev.shibasis.reaktor.core.digest.Sha256
import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanReviewAndBudgetTest {
    private val reviewSource = """
        var a = 1
        var b = 2
        var c = 3
    """.trimIndent() + '\n'

    @Test
    fun lifecycleHasValidTransitionsAndTerminalReviews() {
        ReviewSessionLifecycle.assertValid()
        val review = runBlocking { sampleReview() }
        assertEquals(ReviewSessionPhase.Reviewed, review.begin().finish().phase)
        assertEquals(ReviewSessionPhase.Discarded, review.begin().discard().phase)
        assertFalse(ReviewSessionLifecycle.isOpen(ReviewSessionPhase.Reviewed, ReviewSessionLifecycle.begin))
    }

    @Test
    fun reviewUsesCodePlanFingerprintAndRejectsStaleEvidenceOrSource(): Unit = runBlocking {
        val root = Files.createTempDirectory("plan-review")
        try {
            Files.writeString(root.resolve("sample.kt"), "var count = 1\r\n")
            CodeWorkspace(root).use { workspace ->
                val plan = workspace.plan("sample.kt", "var", "val")
                val proposal = PlanProposal(plan.before.path, plan.before.digest, plan.fingerprint)
                val source = plan.before.text
                val evidence = CodeEvidence(EvidenceTier.Parsed, "literal", plan.before.digest)
                val review = PlanReview.openLiteral(plan, evidence)
                val edit = review.hunks.single()
                assertEquals(plan.fingerprint, review.hunks.single().proposalDigest)
                assertEquals(HunkVerdict.ParsedWarning, review.gutter[0])
                assertFalse(review.semantic, "Parsed-only proposals cannot claim semantic verification")

                val foreign = edit.copy(proposalDigest = "f".repeat(64))
                assertFailsWith<IllegalArgumentException> { PlanReview.open(proposal, source, listOf(foreign)) }
                val stale = edit.copy(evidence = edit.evidence.copy(candidateDigest = "f".repeat(64)))
                assertFailsWith<IllegalArgumentException> { PlanReview.open(proposal, source, listOf(stale)) }
                assertFailsWith<IllegalArgumentException> { PlanReview.openLiteral(plan, edit.evidence, plan.after) }
            }
        } finally {
            if (Files.exists(root)) {
                Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
        }
    }

    @Test
    fun qualifiedLiteralPlanShowsAllReplacementsAndChecksItsEvidenceSeal(): Unit = runBlocking {
        val root = Files.createTempDirectory("qualified-review")
        try {
            val source = listOf("var a = 1", "var b = 2").joinToString("\r\n")
            Files.writeString(root.resolve("sample.kt"), source)
            CodeWorkspace(root).use { workspace ->
                val evidence = CodeEvidence(EvidenceTier.Resolved, "resolver", Sha256.hex(source))
                val plan = workspace.planQualifiedEdit("sample.kt", "var", "val", evidence)
                val review = PlanReview.openLiteral(plan, evidence)
                assertEquals(listOf(CodeSpan.of(0, 0, 3), CodeSpan.of(1, 0, 3)), review.hunks.map { it.span })
                assertEquals(List(2) { HunkVerdict.Verified.Resolved }, review.gutter.visible(0, 2))
                assertEquals(evidence.sealTag(), review.proposal.evidence)
                assertTrue(review.semantic && review.select().semantic)
                assertFailsWith<IllegalArgumentException> {
                    PlanReview.openLiteral(plan, evidence.copy(provider = "other-resolver"))
                }
                val altered = plan.copy(after = source.replace("var", "let"), replacement = "let")
                assertFailsWith<IllegalArgumentException> { PlanReview.openLiteral(altered, evidence) }
            }
        } finally {
            if (Files.exists(root)) {
                Files.walk(root).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            }
        }
    }

    @Test
    fun gutterShowsTheWeakestEvidenceAndHonorsHalfOpenSpans() = runBlocking {
        val proposal = proposal(reviewSource, sealed = EvidenceTier.Compiled)
        val warning = hunk(proposal, 0, EvidenceTier.Parsed).copy(
            span = CodeSpan(CodePosition(0, 0), CodePosition(1, 0)),
        )
        val hunks = listOf(
            warning,
            hunk(proposal, 0, EvidenceTier.Compiled),
            hunk(proposal, 1, EvidenceTier.Resolved),
            hunk(proposal, 2, EvidenceTier.Compiled),
        )
        val gutter = PlanReview.open(proposal, reviewSource, hunks).gutter
        assertEquals(listOf(HunkVerdict.ParsedWarning, HunkVerdict.UnboundWarning), gutter.visible(0, 2))
        assertEquals(listOf(HunkVerdict.Verified.Compiled, null), gutter.visible(2, Int.MAX_VALUE))
        assertNull(gutter[4])
        assertTrue(gutter.visible(10, 4).isEmpty())
    }

    @Test
    fun onlyEvidenceSealedIntoTheProposalClaimsSemanticVerification(): Unit = runBlocking {
        val sealed = proposal(reviewSource)
        val verified = PlanReview.open(sealed, reviewSource, listOf(hunk(sealed, 0, EvidenceTier.Resolved)))
        assertEquals(listOf(HunkVerdict.Verified.Resolved), verified.verdicts)
        assertTrue(verified.semantic)

        val forged = hunk(sealed, 0, EvidenceTier.Resolved).let { it.copy(evidence = it.evidence.copy(provider = "x")) }
        assertEquals(listOf(HunkVerdict.UnboundWarning), PlanReview.open(sealed, reviewSource, listOf(forged)).verdicts)

        val unsealed = proposal(reviewSource, sealed = null)
        val claimed = PlanReview.open(unsealed, reviewSource, listOf(hunk(unsealed, 0, EvidenceTier.Compiled)))
        assertEquals(HunkVerdict.UnboundWarning, claimed.gutter[0])
        assertFalse(claimed.semantic, "Evidence code.plan never sealed cannot claim semantic verification")

        val parsed = PlanReview.open(sealed, reviewSource, listOf(hunk(sealed, 0, EvidenceTier.Parsed)))
        assertFalse(parsed.semantic || parsed.select().semantic)

        val stale = evidence(EvidenceTier.Resolved, "f".repeat(64))
        assertEquals(HunkVerdict.UnboundWarning, HunkVerdict.admit(sealed, stale))
        assertFailsWith<IllegalArgumentException> {
            PlanReview.open(sealed, reviewSource, listOf(hunk(sealed, 0, EvidenceTier.Resolved).copy(evidence = stale)))
        }
    }

    @Test
    fun selectiveAcceptanceKeepsSemanticVerificationOnlyForTheWholeProposal(): Unit = runBlocking {
        val proposal = proposal(reviewSource)
        val hunks = List(3) { line -> hunk(proposal, line, EvidenceTier.Resolved).copy(replacement = "val${line + 1}") }
        val review = PlanReview.open(proposal, reviewSource, hunks).begin()

        val whole = review.select()
        assertTrue(whole.whole && whole.semantic)
        assertNull(whole.reason)
        assertEquals("val1 a = 1\nval2 b = 2\nval3 c = 3\n", whole.apply())

        val narrowed = whole.toggle(1)
        assertEquals(listOf(0, 2), narrowed.kept)
        assertFalse(narrowed.whole || narrowed.semantic)
        assertTrue(narrowed.reason.orEmpty().startsWith("Keeping 2 of 3 hunks"))
        assertEquals("val1 a = 1\nvar b = 2\nval3 c = 3\n", narrowed.apply())
        assertTrue(narrowed.toggle(1).semantic)
        assertEquals(listOf(2), review.select(listOf(2)).toggle(2).kept, "The last kept hunk stays kept")

        assertFailsWith<IllegalArgumentException> { review.select(emptyList()) }
        assertFailsWith<IllegalArgumentException> { review.select(listOf(3)) }
        assertFailsWith<IllegalArgumentException> { review.discard().select() }

        val overlapping = hunks + hunk(proposal, 0, EvidenceTier.Resolved).copy(span = CodeSpan.of(0, 1, 5))
        val crossing = PlanReview.open(proposal, reviewSource, overlapping).select()
        assertFailsWith<IllegalArgumentException> { crossing.apply() }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun viewShowsEveryEvidenceTierAndNavigatesToTheProposedReplacement() {
        val review = runBlocking { sampleReview() }
        runComposeUiTest {
            setContent { PlanReviewView(review, Modifier.size(700.dp, 360.dp)) }
            onNodeWithContentDescription("Parsed evidence only").assertExists()
            onNodeWithContentDescription("Resolved evidence verified").assertExists()
            onNodeWithContentDescription("Evidence not sealed into this proposal").assertExists()
            onNodeWithTag("plan-review-next").performClick()
            onNodeWithText("val2").assertExists()
        }
    }

    @Test
    fun tenThousandLineGutterLayoutAndViewportStayBelowFrameBudget() {
        val document = CodeDocument.of(List(10_000) { line -> "var value$line = $line" }.joinToString("\n"))
        val digest = "a".repeat(64)
        val seal = evidence(EvidenceTier.Resolved, digest).sealTag()
        val proposal = PlanProposal("sample.kt", digest, "b".repeat(64), seal)
        val hunks = (0..document.lastLine step 5).map { line ->
            hunk(proposal, line, EvidenceTier.entries[line % EvidenceTier.entries.size])
        }
        repeat(250) { measureViewport(proposal, document, hunks, it) }
        val samples = LongArray(500) { measureViewport(proposal, document, hunks, it + 250) }.sortedArray()
        val p99Millis = samples[samples.size * 99 / 100 - 1] / 1_000_000.0
        println("10,000-line evidence gutter layout and viewport p99: $p99Millis ms (500 samples)")
        assertTrue(p99Millis < 8.3, "Evidence gutter p99 was $p99Millis ms")
    }

    private fun measureViewport(
        proposal: PlanProposal,
        document: CodeDocument,
        hunks: List<PlanHunk>,
        step: Int,
    ): Long {
        val viewportSize = 60
        val firstLine = (step * 137) % (document.lineCount - viewportSize)
        val start = System.nanoTime()
        val verdicts = hunks.map { HunkVerdict.admit(proposal, it.evidence) }
        val gutter = EvidenceGutter.layout(document.lineCount, hunks, verdicts)
        val window = gutter.visible(firstLine, viewportSize)
        val annotatedLines = window.count { it != null }
        val elapsed = System.nanoTime() - start

        assertEquals(viewportSize / 5, annotatedLines)
        return elapsed
    }

    private suspend fun sampleReview(): PlanReview {
        val proposal = proposal(reviewSource)
        val hunks = EvidenceTier.entries.mapIndexed { line, tier ->
            hunk(proposal, line, tier).copy(replacement = "val${line + 1}")
        }
        return PlanReview.open(proposal, reviewSource, hunks)
    }

    private suspend fun proposal(source: String, sealed: EvidenceTier? = EvidenceTier.Resolved): PlanProposal {
        val digest = Sha256.hex(source)
        val seal = sealed?.let { evidence(it, digest).sealTag() }.orEmpty()
        return PlanProposal("sample.kt", digest, "b".repeat(64), seal)
    }

    private fun evidence(tier: EvidenceTier, digest: String, provider: String = "review-fixture") =
        CodeEvidence(tier, provider, digest)

    private fun hunk(proposal: PlanProposal, line: Int, tier: EvidenceTier) = PlanHunk(
        proposal.fingerprint,
        CodeSpan.of(line, 0, 3),
        "val",
        evidence(tier, proposal.sourceDigest),
    )
}
