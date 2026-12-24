package dev.shibasis.reaktor.surface.compose

import dev.shibasis.reaktor.surface.AccessibleName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ContractCatalogTest {
    @Test
    fun catalogCoversAllFortyThreeComponentsWithUniqueIdentities() {
        assertEquals(43, SurfaceContractCatalog.size)
        assertEquals(43, SurfaceContracts.size)
        assertEquals(43, SurfaceContractCatalog.map { it.id }.toSet().size)
        assertEquals(43, SurfaceContractCatalog.map { it.kind }.toSet().size)
    }

    @Test
    fun everyContractDeclaresStructuredVariantsAndSemantics() {
        SurfaceContractCatalog.forEach { contract ->
            assertTrue(contract.id.startsWith("surface."), "Contract id must be namespaced: ${contract.id}")
            assertTrue(contract.variants.isNotEmpty(), "Contract ${contract.kind} must declare variants")
            assertNotNull(contract.semantics.role, "Contract ${contract.kind} must declare a semantic role")
            if (contract.semantics.name == AccessibleName.None) {
                assertNotNull(contract.semantics.reason, "Unnamed contract ${contract.kind} must explain why")
            }
        }
    }

    @Test
    fun canonicalElementIdKeyUsesExpectedPropertyName() {
        assertEquals("ReaktorElementId", REAKTOR_ELEMENT_ID_PROPERTY)
        assertEquals(REAKTOR_ELEMENT_ID_PROPERTY, ReaktorElementIdKey.name)
    }
}
