package dev.shibasis.reaktor.core.framework

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DispatchOwnershipTest {
    @Test
    fun cancellingAnOwnerDoesNotPoisonOtherLaunches() = runTest {
        val group = DispatchGroup(StandardTestDispatcher(testScheduler))
        val owner = Job()
        val child = group.launch(CoroutineScope(owner)) { awaitCancellation() }
        owner.cancelAndJoin()
        assertTrue(child.isCancelled)
        val completed = mutableListOf<Int>()
        group.launch(this) { completed += 1 }.join()
        assertEquals(listOf(1), completed)
    }

    @Test
    fun callbackJobsHaveIndependentLifetimes() = runTest {
        val group = DispatchGroup(StandardTestDispatcher(testScheduler))
        val first = group.launch { awaitCancellation() }
        val second = group.launch { awaitCancellation() }
        first.cancelAndJoin()
        assertTrue(second.isActive)
        second.cancelAndJoin()
    }
}
