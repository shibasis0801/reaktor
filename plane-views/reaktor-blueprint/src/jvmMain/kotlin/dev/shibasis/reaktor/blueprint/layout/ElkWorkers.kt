package dev.shibasis.reaktor.blueprint.layout

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Recursive layout needs a larger stack. Nested frames execute inline on the owning worker. */
internal object ElkWorkers : CoroutineDispatcher() {
    const val Parallelism = 4
    private const val QueueCapacity = 64
    private val sequence = AtomicInteger()
    private val owner = ThreadLocal<Job>()
    private class Worker(task: Runnable) :
        Thread(null, task, "Reaktor-ELK-${sequence.incrementAndGet()}", 32L * 1024 * 1024) {
        init {
            isDaemon = true
        }
    }

    private val pool = ThreadPoolExecutor(
        Parallelism, Parallelism, 30, TimeUnit.SECONDS, ArrayBlockingQueue(QueueCapacity), ThreadFactory { Worker(it) },
    ).apply { allowCoreThreadTimeOut(true) }
    private val dispatcher = pool.asCoroutineDispatcher()

    fun executeAsync(block: () -> Unit) {
        runCatching { pool.execute(block) }
    }

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatcher.dispatch(context) {
            owner.set(context[Job])
            try {
                block.run()
            } finally {
                owner.remove()
            }
        }
    }

    fun checkActive() {
        owner.get()?.ensureActive()
        if (Thread.currentThread().isInterrupted) throw CancellationException("Layout interrupted")
    }

    val cancelled: Boolean get() = owner.get()?.isCancelled == true || Thread.currentThread().isInterrupted

    /** Synchronous callers share the same pool and propagate interruption to the engine monitor. */
    fun <T> compute(block: () -> T): T {
        checkActive()
        if (Thread.currentThread() is Worker) return block().also { checkActive() }
        val pending = pool.submit<T> { block() }
        return try {
            pending.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (failure: InterruptedException) {
            pending.cancel(true)
            Thread.currentThread().interrupt()
            throw CancellationException("Layout interrupted").apply { initCause(failure) }
        }
    }
}
