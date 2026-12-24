package dev.shibasis.reaktor.struct

import dev.shibasis.reaktor.struct.evolution.ConvertOp
import dev.shibasis.reaktor.struct.evolution.SchemaBinder
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.StructSpec
import dev.shibasis.reaktor.struct.wire.BlockCompactor
import dev.shibasis.reaktor.struct.wire.BlockVerifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EvolutionAndCompactionTest {

    @Test
    fun openingIncidentAndEvolutionBindingWork() {
        val prod = listOf(TestFixtures.personShape(includePostal = false))
        val consMissing = listOf(TestFixtures.personShape(includePostal = true))
        val (_, err) = SchemaBinder.bind(prod, 1, consMissing, 1)
        assertEquals(RsStatus.ERR_SCHEMA_MISMATCH, err.code)
        assertEquals("postal_code", err.fieldName)

        val prodV1 = listOf(TestFixtures.personShape(includePostal = true, scoreF32 = true, ageOptional = false))
        val consV2 = listOf(TestFixtures.personShape(includePostal = false, scoreF32 = false, ageOptional = true))
        val (plan, evErr) = SchemaBinder.bind(prodV1, 1, consV2, 1)
        assertEquals(RsStatus.OK, evErr.code)
        assertNotNull(plan)
        assertFalse(plan.identical)
        assertEquals(prodV1[0].rowSize, plan.producerRowSize)
        assertEquals(ConvertOp.WIDEN_F32_TO_F64, plan.slots.first { it.name == "score" }.op)
    }

    @Test
    fun compactionReclaimsSpareCapacityAndPreservesValidity() {
        val bloated = TestFixtures.buildSamplePeople(10, StructSpec.FEAT_CANONICAL_DIGEST, extraCap = 40)
        val (compact, cerr) = BlockCompactor.compact(bloated)
        assertEquals(RsStatus.OK, cerr.code)
        assertNotNull(compact)
        assertTrue(compact.size < bloated.size)
        assertEquals(RsStatus.OK, BlockVerifier.verify(compact).code)
    }
}
