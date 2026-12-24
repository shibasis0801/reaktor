package dev.shibasis.reaktor.service.contract

import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class LinkDeadlineLogTest {
    @Test fun missedDeadlinesReportQueueTimeAndRunTimeSeparately() = runBlocking {
        val messages = CopyOnWriteArrayList<String>()
        val writers = Logger.config.logWriterList
        val writer = object : LogWriter() {
            override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
                if (message.startsWith("Service deadline missed operation=test.greeter")) messages += message
            }
        }
        Logger.addLogWriter(writer)
        try {
            val server = GreeterServer()
            val queued = Greeter() over LocalLink(Served(server), deadline = 60.milliseconds).intercept(pause(120))
            val refused = assertFailsWith<Unavailable> { queued.greet(Greeting("queued")) }
            assertEquals(504, refused.status)
            val slow = Served(server).intercept(pause(500))
            val running = Greeter() over LocalLink(slow, deadline = 250.milliseconds).intercept(pause(30))
            assertFailsWith<OutcomeUnknown> { running.greet(Greeting("running")) }
            val timings = messages.map { line ->
                Regex("queue_ms=(\\d+) run_ms=(\\d+)").find(line)!!.groupValues.drop(1).map(String::toLong)
            }
            assertEquals(2, timings.size)
            assertTrue(timings.first()[0] >= 60, messages.toString())
            assertEquals(0L, timings.first()[1])
            assertTrue(timings.last().all { it > 0 }, messages.toString())
        } finally {
            Logger.setLogWriters(writers)
        }
    }

    private fun pause(millis: Long) = object : Interceptor {
        override suspend fun <In, R> intercept(exchange: Exchange<In, R>, next: Next<In, R>): R {
            delay(millis)
            return next(exchange)
        }
    }
}
