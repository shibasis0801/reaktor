package dev.shibasis.reaktor.code.editor.review

import dev.shibasis.reaktor.code.CodeEditPlan
import dev.shibasis.reaktor.code.CodeEvidence
import dev.shibasis.reaktor.code.CodePosition
import dev.shibasis.reaktor.code.CodeSpan
import dev.shibasis.reaktor.code.planFingerprint
import dev.shibasis.reaktor.core.digest.Sha256

/** Opens every replacement in a literal code.plan result against the current editor snapshot. */
suspend fun PlanReview.Companion.openLiteral(
    plan: CodeEditPlan,
    evidence: CodeEvidence,
    currentSource: String = plan.before.text,
): PlanReview {
    require(plan.recipe == "literal-v1" && plan.find.isNotEmpty()) { "Expected a literal code.plan proposal" }
    require(!evidence.tier.qualifiedForPlanning || evidence.sealTag() == plan.evidence) {
        "Qualified evidence is not bound to the proposal"
    }
    require(plan.fingerprint == plan.literalFingerprint()) { "Literal edits do not match the proposal digest" }
    val proposal = PlanProposal(plan.before.path, plan.before.digest, plan.fingerprint, plan.evidence)
    val hunks = literalHunks(plan, evidence)
    require(hunks.size == plan.replacements && plan.before.text.replace(plan.find, plan.replacement) == plan.after) {
        "Literal hunks do not reconstruct the proposal"
    }
    return open(proposal, currentSource, hunks)
}

private fun CodeEditPlan.literalFingerprint(): String {
    val fields = listOf(
        recipe,
        workspace,
        before.path,
        before.digest,
        Sha256.hex(after),
        Sha256.hex(find),
        Sha256.hex(replacement),
    )
    return planFingerprint(if (evidence.isEmpty()) fields else fields + evidence)
}

private fun literalHunks(plan: CodeEditPlan, evidence: CodeEvidence): List<PlanHunk> = buildList {
    val source = plan.before.text
    var previousEnd = 0
    var position = CodePosition(0, 0)
    while (true) {
        val startOffset = source.indexOf(plan.find, previousEnd)
        if (startOffset < 0) break
        val start = position.advance(source, previousEnd, startOffset)
        previousEnd = startOffset + plan.find.length
        position = start.advance(source, startOffset, previousEnd)
        add(PlanHunk(plan.fingerprint, CodeSpan(start, position), plan.replacement, evidence))
    }
}

private fun CodePosition.advance(source: String, from: Int, end: Int): CodePosition {
    var nextLine = line
    var nextColumn = column
    for (offset in from until end) {
        val char = source[offset]
        if (char == '\r' && source.getOrNull(offset + 1) == '\n') continue
        if (char == '\r' || char == '\n') {
            nextLine++
            nextColumn = 0
        } else {
            nextColumn++
        }
    }
    return CodePosition(nextLine, nextColumn)
}
