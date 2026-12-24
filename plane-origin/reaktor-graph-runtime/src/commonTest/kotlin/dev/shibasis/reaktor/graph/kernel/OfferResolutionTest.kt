package dev.shibasis.reaktor.graph.kernel

import dev.shibasis.reaktor.core.backend.KernelBackend
import dev.shibasis.reaktor.portgraph.port.Cardinality
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OfferResolutionTest {
    private val kernel = GraphKernel.select(KernelBackend.PureKotlin)

    private fun resolve(
        cardinality: Cardinality,
        pass: WiringPass,
        candidates: List<Candidate>,
        unkeyed: Boolean = false,
    ): Resolution = kernel.resolve(OfferQuery(cardinality, partition = 7, unkeyed, pass, candidates))

    private val sample = listOf(
        Candidate(scope = 0, partition = 7, priority = 1, ordinal = 0, keyed = false),
        Candidate(scope = 0, partition = 7, priority = 5, ordinal = 2, keyed = false),
        Candidate(scope = 0, partition = 3, priority = 9, ordinal = 0, keyed = false),
        Candidate(scope = 1, partition = 7, priority = 9, ordinal = 0, keyed = true),
    )

    @Test
    fun theNearestScopeWinsAndRanksByPriority() =
        assertEquals(Resolution(Verdict.Chosen, listOf(1, 0)), resolve(Cardinality.One, WiringPass.Any, sample))

    @Test
    fun theKeyedPassLooksFurtherForAKeyMatch() =
        assertEquals(Resolution(Verdict.Chosen, listOf(3)), resolve(Cardinality.Optional, WiringPass.Keyed, sample))

    @Test
    fun anUnkeyedConsumerTakesTheOneAdmittedOfferOfAScope() {
        val lone = sample.drop(1)
        assertEquals(listOf(0), resolve(Cardinality.One, WiringPass.Keyed, lone, unkeyed = true).chosen)
    }

    @Test
    fun fanInGathersEveryScopeInTheAnyPassOnly() {
        assertEquals(Resolution(Verdict.Chosen, listOf(3, 1, 0)), resolve(Cardinality.Many, WiringPass.Any, sample))
        assertEquals(Resolution(Verdict.Empty, emptyList()), resolve(Cardinality.Many, WiringPass.Keyed, sample))
    }

    @Test
    fun nothingToTakeIsMissingOnlyForARequiredConsumer() {
        assertEquals(Verdict.Missing, resolve(Cardinality.One, WiringPass.Any, emptyList()).verdict)
        assertEquals(Verdict.Empty, resolve(Cardinality.Optional, WiringPass.Any, emptyList()).verdict)
    }

    @Test
    fun aLevelTopIsAmbiguousForASingleProviderConsumer() {
        val level = listOf(sample[1], sample[1].copy(keyed = true), sample[0])
        assertEquals(Resolution(Verdict.Ambiguous, listOf(0, 1, 2)), resolve(Cardinality.One, WiringPass.Any, level))
        assertEquals(Verdict.Chosen, resolve(Cardinality.Many, WiringPass.Any, level).verdict)
    }

    @Test
    fun scopesListedFartherFirstAreRefused() {
        val reversed = sample.asReversed()
        assertFailsWith<IllegalArgumentException> { resolve(Cardinality.One, WiringPass.Any, reversed) }
    }

    @Test
    fun scopesCompareAsUnsignedValues() {
        val far = sample.last().copy(scope = -1)
        assertEquals(listOf(1, 0), resolve(Cardinality.One, WiringPass.Any, sample.dropLast(1) + far).chosen)
        assertFailsWith<IllegalArgumentException> {
            resolve(Cardinality.One, WiringPass.Any, listOf(far) + sample.dropLast(1))
        }
    }
}
