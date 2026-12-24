package dev.shibasis.reaktor.analytics

import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HttpAnalyticsSinkBatchingTest {
    @Test
    fun authenticatedEventsWaitForTheTimerOrAFullBatchWhileAnonymousEventsShipImmediately() = runTest {
        val database = MemoryObjectDatabase()
        val session = ApplicationSession({ database.store("session") }, { emptyList() }, backgroundScope)
        val account = object : AnalyticsAccount {
            override val id = "account"
            override suspend fun headers() = emptyMap<String, String>()
        }
        val anonymous = mutableListOf<AnonymousAnalyticsBatch>()
        val authenticated = mutableListOf<EventBatch>()
        val links = mutableListOf<AnonymousAnalyticsLink>()
        val sink = HttpAnalyticsSink(
            app = AnalyticsApp("example", emptySet(), emptySet(), setOf(AnalyticsEvents.SCREEN_VIEW), emptySet()),
            sessionContext = session,
            environment = { "dev" },
            account = { account.takeIf { session.currentUserId() == it.id } },
            scope = backgroundScope,
            batchSize = 3,
            flushIntervalMs = 100,
            store = AnalyticsQueueStore(database.store("analytics").state(AnalyticsQueueStore.DEFAULT_KEY)),
            ingest = { batch ->
                assertEquals(1, links.size)
                authenticated += batch
                EventsAccepted(batch.events.size)
            },
            anonymousIngest = { batch ->
                anonymous += batch
                EventsAccepted(batch.events.size)
            },
            linkIdentity = { link ->
                links += link
                EventsAccepted(1)
            },
        )
        runCurrent()
        assertEquals(listOf(AnalyticsEvents.FIRST_OPEN), anonymous.single().events.map { it.name })
        sink.logEvent(AnalyticsEvents.SCREEN_VIEW, null)
        runCurrent()
        assertEquals(listOf(AnalyticsEvents.SCREEN_VIEW), anonymous[1].events.map { it.name })
        assertEquals(anonymous[0].anonymousId, anonymous[1].anonymousId)

        session.setPerson(account.id)
        for (name in listOf("first_event", "second_event")) {
            sink.logEvent(name, null)
            runCurrent()
            assertTrue(authenticated.isEmpty())
        }
        assertEquals(2, sink.health.value.queued)
        assertTrue(sink.health.value.durable)
        advanceTimeBy(99)
        runCurrent()
        assertTrue(authenticated.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("first_event", "second_event"), authenticated.single().events.map { it.name })
        assertEquals(anonymous.first().anonymousId, links.single().anonymousId)

        for (name in listOf("third_event", "fourth_event", "fifth_event")) {
            assertEquals(1, authenticated.size)
            sink.logEvent(name, null)
            runCurrent()
        }
        assertEquals(2, authenticated.size)
        assertEquals(listOf("third_event", "fourth_event", "fifth_event"), authenticated.last().events.map { it.name })
        assertTrue(authenticated.flatMap { it.events }.all { it.userId == account.id && it.anonymous == null })
        assertEquals(2, anonymous.size)
        assertEquals(1, links.size)
        assertEquals(0, sink.health.value.queued)
    }
}
