package dev.shibasis.reaktor.work.graph.spine

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.State
import dev.shibasis.reaktor.work.graph.Truth
import java.io.File

fun main(args: Array<String>) {
    require(args.size == 2) { "Expected <input> <output> paths" }
    val kotlin = V3Spine.select(V3KernelBackend.PureKotlin)
    val native = V3Spine.select(V3KernelBackend.NativeCpp)
    check(V3Spine.select(V3KernelBackend.Auto).backend == V3KernelBackend.NativeCpp)
    val outputLines = mutableListOf<String>()
    File(args[0]).useLines { lines ->
        lines.filter(String::isNotEmpty).forEach { line ->
            val expected = evaluateV3Line(kotlin, line)
            val actual = evaluateV3Line(native, line)
            check(actual == expected) {
                "JVM FFM disagreed with PureKotlin on '$line': native=$actual kotlin=$expected"
            }
            outputLines += expected
        }
    }
    File(args[1]).writeText(outputLines.joinToString("\n") + "\n")
}

private enum class Vector { HOLD, SWEEP, RANK, GRANT, CHAIN, SCOPE, ADMIT }

private fun evaluateV3Line(spine: V3Spine, line: String): String {
    val parts = line.split('\t')
    return when (Vector.valueOf(parts.first().uppercase())) {
        Vector.HOLD -> if (spine.validateHold(parts[1].toLong(), parts[2].toLong(), parts[3].toLong())) "1" else "0"
        Vector.SWEEP -> evaluateSweepLine(spine, parts)
        Vector.RANK -> evaluateRankLine(spine, parts)
        Vector.GRANT -> evaluateGrantLine(spine, parts)
        Vector.CHAIN -> evaluateChainLine(spine, parts)
        Vector.SCOPE -> evaluateScopeLine(spine, parts)
        Vector.ADMIT -> evaluateAdmitLine(spine, parts)
    }
}

private fun evaluateSweepLine(spine: V3Spine, parts: List<String>): String {
    val holds = if (parts[1] == "-" || parts[1].isEmpty()) {
        emptyList()
    } else {
        parts[1].split(';').map { token ->
            val fields = token.split(',')
            IntervalHold(fields[0].toLong(), fields[1].toLong(), fields[2].toLong())
        }
    }
    val outcome = spine.sweepPeakLoad(holds, parts[2].toLong(), parts[3].toLong(), parts[4].toLong())
    return "${if (outcome.exceeded) 1 else 0}:${outcome.peakLoad}"
}

private fun evaluateRankLine(spine: V3Spine, parts: List<String>): String {
    val candidates = if (parts[1] == "-" || parts[1].isEmpty()) {
        emptyList()
    } else {
        parts[1].split(';').map { token ->
            val f = token.split(',')
            AttestationCandidate(
                slot = f[0].toInt(),
                storedIndependence = Independence.entries[f[1].toInt()],
                reDerivedIndependence = Independence.entries[f[2].toInt()],
                verdict = Truth.entries[f[3].toInt()],
                withdrawn = f[4].toInt() != 0,
                stale = f[5].toInt() != 0,
                verifierEligible = f[6].toInt() != 0,
                atRevision = f[7].toLong(),
            )
        }
    }
    val outcome = spine.rankAttestations(
        candidates,
        Independence.entries[parts[2].toInt()],
        parts[3].toInt() != 0,
    )
    val found = if (outcome.found) 1 else 0
    return "$found:${outcome.verdict.ordinal}:${outcome.effectiveIndependence.ordinal}:${outcome.winningSlot}"
}

private fun evaluateGrantLine(spine: V3Spine, parts: List<String>): String {
    val req = GrantAttenuationRequest(
        parentRightsMask = parts[1].toInt(),
        childRightsMask = parts[2].toInt(),
        parentLive = parts[3].toInt() != 0,
        scopeWithin = parts[4].toInt() != 0,
        parentRuleIsAuthority = parts[5].toInt() != 0,
        rulesEqual = parts[6].toInt() != 0,
        parentExpiry = parts[7].toLong(),
        childExpiry = parts[8].toLong(),
        parentBudget = parts[9].toLong(),
        parentSpent = parts[10].toLong(),
        liveChildrenBudgetSum = parts[11].toLong(),
        deadChildrenSpendSum = parts[12].toLong(),
        childRequestedBudget = parts[13].toLong(),
    )
    val out = spine.checkGrantAttenuation(req)
    return "${if (out.allowed) 1 else 0}:${out.reason.wireCode}:${out.remainingBudget}"
}

private fun evaluateScopeLine(spine: V3Spine, parts: List<String>): String {
    val nodes = if (parts[1] == "-" || parts[1].isEmpty()) {
        emptyList()
    } else {
        parts[1].split(';').map { token ->
            val f = token.split(',')
            ScopeNode(f[0].toInt(), f[1].takeUnless { it == "_" }?.toInt())
        }
    }
    val cycle = if (spine.hasScopeCycle(nodes)) 1 else 0
    val within = if (spine.scopeWithin(nodes, parts[2].toInt(), parts[3].toInt())) 1 else 0
    return "$cycle:$within"
}

private fun evaluateChainLine(spine: V3Spine, parts: List<String>): String {
    val links = parts[1].takeUnless { it == "-" }?.split(';').orEmpty().map { item ->
        val fields = item.split(',')
        val flags = fields[3].toInt()
        GrantLink(
            fields[0].toInt(), fields[1].takeUnless { it == "_" }?.toInt(), fields[2].toLong(),
            revoked = (flags and 1) != 0, conditionHolds = (flags and 2) == 0,
        )
    }
    return if (spine.grantChainLive(links, parts[2].toInt(), parts[3].toLong())) "1" else "0"
}

private fun evaluateAdmitLine(spine: V3Spine, parts: List<String>): String {
    val base = SnapshotState(
        revision = parts[7].toLong(),
        scopes = listOf(ScopeNode(0, null), ScopeNode(1, 0)),
        resources = listOf(ResourceCapacity(10, parts[1].toLong())),
        holds = listOf(SnapshotHold(10, State.ACTIVE, parts[2].toLong(), 10L, 20L)),
    )
    val mask = parts[6].toInt()
    fun holds(clause: Clause): Boolean = (mask and (1 shl clause.ordinal)) == 0
    val proposal = AdmitProposal(
        now = 5L,
        laws = AdmissionLaws(
            guardHolds = holds(Clause.GUARD),
            fresh = holds(Clause.FRESHNESS),
            authorized = holds(Clause.AUTHORITY),
            leaseHolds = holds(Clause.LEASE),
        ),
        holdWrites = listOf(
            SnapshotHold(10, State.ACTIVE, parts[3].toLong(), parts[4].toLong(), parts[5].toLong()),
        ),
    )
    val out = spine.admitSnapshot(base, proposal)
    return "${out.statusCode}:${out.refusalClause.ordinal}:${out.nextRevision}"
}
