package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.fga.Sha256Digest
import dev.shibasis.reaktor.auth.kernel.ResourceRef
import java.io.File

fun main(args: Array<String>) {
    require(args.size == 2) { "Expected <input> <output> paths" }
    val kotlin = AuthPolicyEngine.select(AuthKernelBackend.PureKotlin)
    val native = AuthPolicyEngine.select(AuthKernelBackend.NativeCpp)
    check(AuthPolicyEngine.select(AuthKernelBackend.Auto).backend == AuthKernelBackend.NativeCpp)
    val outputLines = mutableListOf<String>()
    File(args[0]).useLines { lines ->
        lines.filter(String::isNotEmpty).forEach { line ->
            val expected = evaluateAuthLine(kotlin, line)
            val actual = evaluateAuthLine(native, line)
            check(actual == expected) {
                "JVM FFM disagreed with PureKotlin on '$line': native=$actual kotlin=$expected"
            }
            outputLines += expected
        }
    }
    File(args[1]).writeText(outputLines.joinToString("\n") + "\n")
}

private val authParityHandlers: Map<String, (AuthPolicyEngine, List<String>) -> String> = mapOf(
    "cap_cov" to { e, p -> if (e.capabilityCovers(p[1], p[2])) "1" else "0" },
    "cap_meet" to { e, p -> e.capabilityMeet(p[1], p[2]) ?: "NONE" },
    "ceil_cov" to ::evaluateCeilingCoversLine,
    "ceil_narrow" to ::evaluateCeilingNarrowLine,
    "res" to ::evaluateResourceLine,
    "deleg" to ::evaluateDelegationLine,
    "fga" to ::evaluateFgaLine,
    "digest" to { engine, parts -> Sha256Digest.toHex(engine.policyDigest(parts[1].hexToByteArray())) },
)

private fun evaluateAuthLine(engine: AuthPolicyEngine, line: String): String {
    val parts = line.split('\t')
    val command = parts.firstOrNull()
    val handler = authParityHandlers[command] ?: error("Unknown parity command: $command")
    return handler(engine, parts)
}

private fun evaluateCeilingCoversLine(engine: AuthPolicyEngine, parts: List<String>): String {
    val scopes = if (parts[1].isEmpty()) emptySet() else parts[1].split(',').toSet()
    return if (engine.ceilingCovers(scopes, parts[2])) "1" else "0"
}

private fun evaluateCeilingNarrowLine(engine: AuthPolicyEngine, parts: List<String>): String {
    val left = if (parts[1].isEmpty()) emptySet() else parts[1].split(',').toSet()
    val right = if (parts[2].isEmpty()) emptySet() else parts[2].split(',').toSet()
    return engine.ceilingNarrow(left, right).joinToString(",").ifEmpty { "EMPTY" }
}

private fun evaluateResourceLine(engine: AuthPolicyEngine, parts: List<String>): String {
    fun opt(value: String): String? = value.takeUnless { it == "-" }
    val bound = if (parts[1] == "-") {
        emptyList()
    } else {
        listOf(ResourceRef(type = parts[1], id = opt(parts[2]), appId = opt(parts[3]), tenantId = opt(parts[4])))
    }
    val caps = if (parts[5] == "-" || parts[5].isEmpty()) emptyList() else parts[5].split(',')
    val query = ResourceMatchQuery(
        boundResources = bound,
        capabilities = caps,
        contextAppId = opt(parts[6]),
        contextTenantId = opt(parts[7]),
        required = ResourceRef(type = parts[8], id = opt(parts[9]), appId = opt(parts[6]), tenantId = opt(parts[10])),
    )
    return if (engine.resourceMatches(query)) "1" else "0"
}

private fun evaluateDelegationLine(engine: AuthPolicyEngine, parts: List<String>): String {
    val result = engine.checkDelegation(
        DelegationPolicyCheck(
            priorDepth = parts[1].toInt(),
            subjectKindOrdinal = parts[2].toInt(),
            actorKindOrdinal = parts[3].toInt(),
            hasMayAct = parts[4].toInt() != 0,
            mayActAllowed = parts[5].toInt() != 0,
            mayActMaxDepth = parts[6].toInt(),
            audienceMatched = parts[7].toInt() != 0,
            parentExpMs = parts[8].toLong(),
            nowMs = parts[9].toLong(),
            requestedTtlMs = parts[10].toLong(),
        ),
    )
    val allowed = if (result.allowed) 1 else 0
    return "$allowed:${result.denyCode.wireCode}:${result.nextDepth}:${result.effectiveExpMs}"
}

private fun evaluateFgaLine(engine: AuthPolicyEngine, parts: List<String>): String {
    val graphId = parts[1].toInt()
    val rules = listOf(
        FgaEvalRule(1, FgaRewriteKind.DIRECT),
        FgaEvalRule(2, FgaRewriteKind.COMPUTED, argA = 1),
        FgaEvalRule(3, FgaRewriteKind.COMPUTED, argA = 4),
        FgaEvalRule(4, FgaRewriteKind.COMPUTED, argA = 3),
        FgaEvalRule(5, FgaRewriteKind.EXCLUSION, argA = 2, argB = 6),
        FgaEvalRule(6, FgaRewriteKind.DIRECT),
        FgaEvalRule(7, FgaRewriteKind.FROM, argA = 8, argB = 2),
        FgaEvalRule(8, FgaRewriteKind.DIRECT),
        FgaEvalRule(9, FgaRewriteKind.UNION, 3, 2),
        FgaEvalRule(10, FgaRewriteKind.INTERSECTION, 2, 6),
        FgaEvalRule(11, FgaRewriteKind.EXCLUSION, 2, 3),
        FgaEvalRule(12, FgaRewriteKind.INTERSECTION, 2, 13),
        FgaEvalRule(13, FgaRewriteKind.COMPUTED, 14),
        FgaEvalRule(14, FgaRewriteKind.COMPUTED, 2),
    )
    val tuples = if (graphId == 0) {
        listOf(
            FgaEvalTuple(100, 1, FgaSubjectKind.OBJECT, 42, subjectType = 1),
            FgaEvalTuple(100, 6, FgaSubjectKind.OBJECT, 99, subjectType = 1),
            FgaEvalTuple(100, 1, FgaSubjectKind.OBJECT, 99, subjectType = 1),
            FgaEvalTuple(200, 8, FgaSubjectKind.OBJECT, 100, subjectType = 2),
            FgaEvalTuple(300, 1, FgaSubjectKind.WILDCARD, 0, subjectType = 7),
        )
    } else {
        listOf(
            FgaEvalTuple(100, 1, FgaSubjectKind.USERSET, 200, subjectRelation = 1),
            FgaEvalTuple(200, 1, FgaSubjectKind.USERSET, 100, subjectRelation = 1),
        )
    }
    val query = FgaEvalQuery(
        targetObj = parts[2].toInt(),
        relation = parts[3].toInt(),
        subjectObj = parts[4].toInt(),
        subjectType = parts[5].toInt(),
        maxDepth = parts[6].toInt(),
    )
    return engine.checkFga(rules, tuples, query).wireCode.toString()
}
