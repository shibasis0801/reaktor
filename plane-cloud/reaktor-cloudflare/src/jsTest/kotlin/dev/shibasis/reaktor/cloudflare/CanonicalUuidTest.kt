package dev.shibasis.reaktor.cloudflare

import kotlin.test.*

class CanonicalUuidTest {
    @Test
    fun onlyTheCanonicalTextOfAUuidIsKept() {
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        assertEquals(id, canonicalUuidOrNull(id))
        listOf(null, "", "garbage", id.uppercase(), "{$id}", id.replace("-", ""), " $id", "$id ", "$id\n", "${id}0", "urn:uuid:$id")
            .forEach { assertNull(canonicalUuidOrNull(it), "$it") }
    }
}
