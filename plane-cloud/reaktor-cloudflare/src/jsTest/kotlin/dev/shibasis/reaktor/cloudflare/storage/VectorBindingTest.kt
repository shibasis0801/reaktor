package dev.shibasis.reaktor.cloudflare.storage

import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.auth.kernel.AuthMethod
import dev.shibasis.reaktor.auth.kernel.PermissionRef
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.PrincipalRef
import dev.shibasis.reaktor.cloudflare.RawVectorizeIndex
import dev.shibasis.reaktor.cloudflare.vector.VectorEntry
import kotlinx.coroutines.test.runTest
import kotlin.js.Promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VectorBindingTest {
    private val auth = AuthContext(
        principal = PrincipalRef("user", PrincipalKind.USER),
        appId = "app",
        audience = "edge",
        tenantId = "alpha",
        permissions = setOf(PermissionRef(name = "vector:read"), PermissionRef(name = "vector:write")),
        method = AuthMethod.ACCESS_TOKEN,
    )

    @Test
    fun verifiesStoredIdentityBeforeHidingMetadata() = runTest {
        val raw = js("({})")
        var stored: dynamic = null
        raw.upsert = { entries: Array<dynamic> ->
            stored = entries.single()
            val result = js("({count:1})")
            result.ids = arrayOf(stored.id)
            Promise.resolve<dynamic>(result)
        }
        raw.query = { _: Array<Number>, options: dynamic ->
            assertEquals("all", options.returnMetadata as String)
            assertEquals("alpha", options.namespace as String)
            assertEquals("alpha", options.filter.tenant_id as String)
            val result = js("({count:1})")
            stored.score = 0.95
            result.matches = arrayOf(stored)
            Promise.resolve<dynamic>(result)
        }
        val binding = VectorIndex(raw.unsafeCast<RawVectorizeIndex>())
        val index = binding.secured(auth)
        val vectors = listOf(VectorEntry("doc", listOf(1.0)))
        assertFailsWith<IllegalArgumentException> {
            binding.secured(auth.copy(permissions = emptySet())).upsert(vectors)
        }
        assertEquals(null, stored as Any?)
        assertEquals(listOf("doc"), index.upsert(vectors).ids)
        assertEquals(64, (stored.id as String).length)
        val hit = index.query(listOf(1.0), returnMetadata = false).matches.single()
        assertEquals("doc", hit.id)
        assertEquals(null, hit.metadata)
        stored.metadata.tenant_id = "other"
        assertEquals(0, index.query(listOf(1.0)).count)
    }
}
