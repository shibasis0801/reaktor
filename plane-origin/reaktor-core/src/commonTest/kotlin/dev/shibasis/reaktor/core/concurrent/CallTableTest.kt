package dev.shibasis.reaktor.core.concurrent

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallTableTest {
    @Test
    fun correlatesRepliesAndCleansUpAfterCompletion() = runTest {
        val table = CallTable<Long, String>()
        val deferred = async {
            table.call(42L) {
                assertEquals(1, table.size)
                assertTrue(table.complete(42L, "ok"))
            }
        }
        assertEquals("ok", deferred.await())
        assertEquals(0, table.size)
        assertFalse(table.complete(42L, "late"))
    }

    @Test
    fun removesEntryOnSendFailureAndCallerCancellation() = runTest {
        val table = CallTable<String, Int>()
        assertFailsWith<IllegalArgumentException> {
            table.call("boom") { throw IllegalArgumentException("send failed") }
        }
        assertEquals(0, table.size)

        val registered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch {
            table.call("wait") { registered.complete(Unit) }
        }
        registered.await()
        assertEquals(1, table.size)
        job.cancelAndJoin()
        assertEquals(0, table.size)
    }

    @Test
    fun closeFailsPendingAndImmediatelyRejectsSubsequentRegistrations() = runTest {
        val table = CallTable<Int, String>()
        val first = table.register(1)
        val second = table.register(2)
        val closed = IllegalStateException("transport closed")

        assertEquals(2, table.close(closed))
        assertTrue(table.isClosed)
        assertEquals(0, table.size)
        assertFailsWith<IllegalStateException> { first.await() }
        assertFailsWith<IllegalStateException> { second.await() }

        val late = table.register(3)
        assertEquals(0, table.size)
        val lateError = assertFailsWith<IllegalStateException> { late.await() }
        assertEquals("transport closed", lateError.message)
    }
}
