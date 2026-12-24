package dev.shibasis.reaktor.service.contract

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class ServerSentEventsTest {
    @Test fun anIdleStreamSendsAPingCommentOnEveryBeat() = runBlocking {
        val events = withTimeout(5_000) { flow<String> { awaitCancellation() }.serverSentEvents(keepAliveMillis = 20).take(3).toList() }
        assertEquals(listOf("open", "ping", "ping"), events.map { it.comment() })
    }

    @Test fun aStreamEndsWhenItsElementsEnd() = runBlocking {
        val events = withTimeout(5_000) { flowOf("a", "b").serverSentEvents(keepAliveMillis = 60_000).toList() }
        assertEquals(listOf("open", null, null), events.map { it.comment() })
        assertEquals(listOf(null, "a", "b"), events.map { it.data() })
    }
}
