package dev.shibasis.reaktor.core.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class StableIdsTest {
    @Test
    fun rebuildingDefinitionsInAnyOrderPreservesPersistedIds() {
        fun build(names: List<String>): Map<String, String> {
            val parent = nodePath("app", "session")
            return names.associateWith { name -> stableNodeId(parent, name).toString() }
        }

        val expected = mapOf(
            "feed" to "9f52b182-1e1d-5328-a5d6-0ece8d7655d7",
            "profile" to "47a732f4-6c8e-5ee9-9f28-3da42004bfdf",
            "日本" to "efc071c8-87e2-5735-b7ef-8c7ab223bff6",
        )
        assertEquals(expected, build(expected.keys.toList()))
        assertEquals(expected, build(expected.keys.reversed()))
        assertEquals(expected, build(listOf("other") + expected.keys).minus("other"))
    }

    @Test
    fun nodePathJoinsPropertyNamesAndToleratesABlankParent() {
        assertEquals("session.feed", nodePath("session", "feed"))
        assertEquals("feed", nodePath("", "feed"))
        assertEquals("session", nodePath("session", ""))
        assertEquals("app.session.feed", nodePath("app.session", "feed"))
        assertEquals("app.session.feed", nodePath(".app.session.", ".feed."))
    }

    @Test
    fun sameParentAndNameAlwaysGiveTheSameId() {
        assertEquals(stableNodeId("app.session", "feed"), stableNodeId("app.session", "feed"))
        assertEquals(stableNodeId("", "feed"), stableNodeId("", "feed"))
    }

    @Test
    fun aDifferentPlaceGivesADifferentId() {
        assertNotEquals(stableNodeId("app.session", "feed"), stableNodeId("app.profile", "feed"))
        assertNotEquals(stableNodeId("app.session", "feed"), stableNodeId("app.session", "profile"))
        assertNotEquals(stableNodeId("app", "session"), stableNodeId("app.session", "feed"))
    }

    @Test
    fun namespacesSeparateIdentitySpaces() {
        assertNotEquals(stableUuid("reaktor.node:", "feed"), stableUuid("reaktor.actor:", "feed"))
        assertEquals(stableNodeId("", "feed"), stableUuid("reaktor.node:", "feed"))
    }

    @Test
    fun aNamespaceMustEndInItsSeparator() {
        assertFailsWith<IllegalArgumentException> { stableUuid("reaktor.node", "feed") }
    }

    @Test
    fun aChildIdIsAPureFunctionOfItsParentId() {
        val parent = stableNodeId("app", "session")
        assertEquals(stableNodeId(parent, "feed"), stableNodeId(parent.toString(), "feed"))
        assertNotEquals(stableNodeId(parent, "feed"), stableNodeId("app.session", "feed"))
    }

    @Test
    fun idsAreVersionFiveShaped() {
        val id = stableNodeId("app.session", "feed").toString()
        assertEquals('5', id[14], "the version nibble says 5: $id")
        assertTrue(id[19] in "89ab", "the variant nibble is RFC 4122: $id")
    }
}
