package dev.shibasis.dependeasy.style.rules

import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

/**
 * Custom Detekt 2.0 ruleset derived directly from `reaktor/plane-agentic/reaktor-exemplar`.
 *
 * Enforces explicit state machines, fractal progressive disclosure, zero string-goto, clean
 * layering, clear naming, cancellation safety, token discipline, and deterministic tests.
 */
class ReaktorRuleSetProvider : RuleSetProvider {
    override val ruleSetId: RuleSetId = RuleSetId("reaktor")

    override fun instance(): RuleSet = RuleSet(
        ruleSetId,
        listOf(
            ::TooManyStateFlags,
            ::RawStringStateField,
            ::MultiStatementLine,
            ::StringWhenDispatch,
            ::CommentCrutch,
            ::MixedLayerConcerns,
            ::EnterpriseNoiseName,
            ::RedundantPackagePrefix,
            ::SuspendRunCatching,
            ::ForbiddenCoroutineApi,
            ::PublicMutableStateFlow,
            ::HardcodedHexColor,
            ::ThreadSleepInTests,
            ::NonAtomicPersistentWrite,
        ),
    )
}
