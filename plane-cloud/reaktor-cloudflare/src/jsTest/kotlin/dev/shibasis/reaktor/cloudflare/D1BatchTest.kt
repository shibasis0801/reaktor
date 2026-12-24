@file:OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)

package dev.shibasis.reaktor.cloudflare

import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class D1BatchTest {
    @Test
    fun executesMixedStatementsInOrderAndRollsBackOnFailure() = GlobalScope.promise {
        val options = js("({})")
        options.modules = true
        options.script = "export default { fetch() { return new Response('batch-test'); } }"
        options.compatibilityDate = "2026-05-26"
        options.d1Databases = js("({ DB: 'batch-test' })")
        val host = Miniflare(options)
        try {
            val raw = host.getD1Database("DB").await()
            var batches = 0
            var prepares = 0
            val observed = js("({})")
            observed.prepare = { query: String -> prepares++; raw.prepare(query) }
            observed.batch = { statements: Array<RawD1PreparedStatement> -> batches++; raw.batch(statements) }
            val db = D1Database(observed.unsafeCast<RawD1Database>(), "DB")
            assertTrue(db.batch(emptyList()).isEmpty())
            assertEquals(0, batches)
            assertEquals(0, prepares)

            db.execute("CREATE TABLE items (id TEXT PRIMARY KEY, timestamp INTEGER)")
            val timestamp = 1_799_000_000_123L
            val results = db.batch(listOf(
                d1Query("INSERT INTO items VALUES (%V, %V)", "first", timestamp),
                d1Query("SELECT id, CAST(timestamp AS TEXT) AS timestamp FROM items"),
                d1Query("UPDATE items SET timestamp = %V WHERE id = %V", timestamp + 1, "first"),
                d1Query("SELECT CAST(timestamp AS TEXT) AS timestamp FROM items"),
            ))
            assertEquals(1, batches)
            assertEquals(5, prepares)
            assertEquals(4, results.size)
            assertTrue(results.all { it.mutation.success })
            assertEquals(1, results[0].mutation.changedRowCount)
            assertTrue(results[0].rows.isEmpty())
            assertEquals("first", results[1].rows.single().string("id"))
            assertEquals(timestamp.toString(), results[1].rows.single().string("timestamp"))
            assertEquals(1, results[2].mutation.changedRowCount)
            assertEquals((timestamp + 1).toString(), results[3].rows.single().string("timestamp"))

            assertFails {
                db.batch(listOf(
                    d1Query("INSERT INTO items VALUES (%V, %V)", "rolled-back", timestamp),
                    d1Query("INSERT INTO items VALUES (%V, %V)", "first", timestamp),
                ))
            }
            assertEquals(2, batches)
            assertEquals(listOf("first"), db.rawRows("SELECT id FROM items").map { it.requireString("id") })
        } finally {
            host.dispose().await()
        }
    }
}
