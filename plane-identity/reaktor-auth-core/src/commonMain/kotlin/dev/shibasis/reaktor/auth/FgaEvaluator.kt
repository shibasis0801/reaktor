package dev.shibasis.reaktor.auth

internal class FgaEvaluator(rules: List<FgaEvalRule>, tuples: List<FgaEvalTuple>, private val query: FgaEvalQuery) {
    private val ruleByRelation = rules.associateBy(FgaEvalRule::relation)
    private val tuplesByTarget = tuples.groupBy { it.targetObj to it.relation }
    private val maxDepth = if (query.maxDepth <= 0) {
        AuthSpec.DEFAULT_FGA_MAX_DEPTH
    } else {
        query.maxDepth.coerceAtMost(AuthSpec.MAX_FGA_DEPTH)
    }
    private val settled = List(maxDepth + 1) { HashMap<Pair<Int, Int>, FgaVerdict>() }
    private val active = HashSet<Pair<Int, Int>>()

    fun evaluate(): FgaVerdict = resolve(query.targetObj, query.relation, 0)

    private fun resolve(target: Int, relation: Int, depth: Int): FgaVerdict {
        if (depth > maxDepth) return FgaVerdict.DEPTH_EXCEEDED
        val key = target to relation
        settled[depth][key]?.let { return it }
        val rule = ruleByRelation[relation] ?: return FgaVerdict.UNDEFINED
        if (!active.add(key)) return FgaVerdict.CYCLE
        val result = evaluateRule(rule, target, depth + 1)
        active.remove(key)
        if (result == FgaVerdict.ALLOWED || result == FgaVerdict.DENIED) settled[depth][key] = result
        return result
    }

    private fun evaluateRule(rule: FgaEvalRule, target: Int, nextDepth: Int): FgaVerdict = when (rule.kind) {
        FgaRewriteKind.DIRECT -> direct(target, rule.relation, nextDepth)
        FgaRewriteKind.COMPUTED -> resolve(target, rule.argA, nextDepth)
        FgaRewriteKind.FROM -> inherited(target, rule, nextDepth)
        FgaRewriteKind.UNION -> union(target, rule, nextDepth)
        FgaRewriteKind.INTERSECTION -> intersect(target, rule, nextDepth, exclude = false)
        FgaRewriteKind.EXCLUSION -> intersect(target, rule, nextDepth, exclude = true)
    }

    private fun union(target: Int, rule: FgaEvalRule, nextDepth: Int): FgaVerdict {
        val left = resolve(target, rule.argA, nextDepth)
        return if (left == FgaVerdict.ALLOWED || left == FgaVerdict.DEPTH_EXCEEDED) {
            left
        } else {
            either(left, resolve(target, rule.argB, nextDepth))
        }
    }

    private fun intersect(target: Int, rule: FgaEvalRule, nextDepth: Int, exclude: Boolean): FgaVerdict {
        val left = resolve(target, rule.argA, nextDepth)
        if (left == FgaVerdict.DENIED || left == FgaVerdict.DEPTH_EXCEEDED) return left
        val child = resolve(target, rule.argB, nextDepth)
        val right = if (exclude) invert(child) else child
        return when (right) {
            FgaVerdict.DEPTH_EXCEEDED, FgaVerdict.DENIED -> right
            else -> if (left == FgaVerdict.ALLOWED) right else left
        }
    }

    private fun invert(verdict: FgaVerdict): FgaVerdict = when (verdict) {
        FgaVerdict.ALLOWED -> FgaVerdict.DENIED
        FgaVerdict.DENIED -> FgaVerdict.ALLOWED
        else -> verdict
    }

    private fun direct(target: Int, relation: Int, nextDepth: Int): FgaVerdict {
        val matching = tuplesByTarget[target to relation].orEmpty()
        if (matching.any(::matchesSubject)) return FgaVerdict.ALLOWED
        return anyMatch(matching, FgaSubjectKind.USERSET) { resolve(it.subjectObj, it.subjectRelation, nextDepth) }
    }

    private fun matchesSubject(tuple: FgaEvalTuple): Boolean {
        if (tuple.subjectType != query.subjectType) return false
        return tuple.subjectKind == FgaSubjectKind.WILDCARD ||
            (tuple.subjectKind == FgaSubjectKind.OBJECT && tuple.subjectObj == query.subjectObj)
    }

    private fun inherited(target: Int, rule: FgaEvalRule, nextDepth: Int): FgaVerdict =
        anyMatch(tuplesByTarget[target to rule.argA].orEmpty(), FgaSubjectKind.OBJECT) {
            resolve(it.subjectObj, rule.argB, nextDepth)
        }

    private inline fun anyMatch(
        tuples: List<FgaEvalTuple>,
        kind: FgaSubjectKind,
        evaluate: (FgaEvalTuple) -> FgaVerdict,
    ): FgaVerdict {
        var result = FgaVerdict.DENIED
        for (tuple in tuples.filter { it.subjectKind == kind }) {
            result = either(result, evaluate(tuple))
            if (result == FgaVerdict.ALLOWED || result == FgaVerdict.DEPTH_EXCEEDED) break
        }
        return result
    }

    private fun either(left: FgaVerdict, right: FgaVerdict): FgaVerdict = when (right) {
        FgaVerdict.ALLOWED, FgaVerdict.DEPTH_EXCEEDED -> right
        else -> if (left == FgaVerdict.DENIED) right else left
    }
}
