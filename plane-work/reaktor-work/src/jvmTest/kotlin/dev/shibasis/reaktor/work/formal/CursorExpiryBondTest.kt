package dev.shibasis.reaktor.work.formal

import dev.shibasis.reaktor.formal.Projection
import dev.shibasis.reaktor.work.store.ConsumerLife
import dev.shibasis.reaktor.work.store.JournalCursor
import kotlin.test.Test

class CursorExpiryBondTest {
    @Test
    fun projectionsMatchTheModel() {
        val trace = Projection("reaktor-work", "CursorExpiry")
        val cursor = JournalCursor(sequence = 1, seenAtMillis = 10, leaseMillis = 3)
        val phases = (10L..15L).map { ConsumerLife.at(cursor, it).ordinal }
        trace.observe("Init", phases.first())
        phases.drop(1).forEach { trace.observe("Tick", it) }
        trace.compare(phases)
    }
}
