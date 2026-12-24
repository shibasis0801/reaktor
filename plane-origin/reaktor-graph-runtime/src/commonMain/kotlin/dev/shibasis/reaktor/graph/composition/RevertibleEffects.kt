package dev.shibasis.reaktor.graph.composition

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Explicit inverse paired with an inside-boundary acquisition.
 */
fun interface EffectInverse {
    suspend fun revert()
}

/**
 * Composes revertible effect inverses in LIFO order with at-most-once execution.
 */
class EffectAccumulator {
    private val lock = SynchronizedObject()
    private val inverses = ArrayDeque<EffectInverse>()
    private var reverted = false

    val size: Int
        get() = synchronized(lock) { inverses.size }

    fun push(inverse: EffectInverse) {
        val alreadyReverted = synchronized(lock) {
            if (reverted) {
                true
            } else {
                inverses.addLast(inverse)
                false
            }
        }
        check(!alreadyReverted) { "Cannot push inverse onto an already-reverted accumulator" }
    }

    /**
     * Runs every accumulated inverse in LIFO order at most once, continuing past individual
     * failures so no subsequent resource leaks and rethrowing the first non-cancellation failure.
     */
    suspend fun revertAll() {
        val drained = synchronized(lock) {
            if (reverted) {
                return
            }
            reverted = true
            buildList(inverses.size) {
                while (inverses.isNotEmpty()) {
                    add(inverses.removeLast())
                }
            }
        }
        var firstFailure: Throwable? = null
        for (inverse in drained) {
            val outcome = runCatchingCancellable { inverse.revert() }
            val error = outcome.exceptionOrNull()
            if (error != null && firstFailure == null) {
                firstFailure = error
            }
        }
        if (firstFailure != null) {
            throw firstFailure
        }
    }
}

/**
 * Signal raised internally when a step-boundary guard detects a target shift (`L-Divert`).
 *
 * Intentionally extends [Exception] rather than [CancellationException] so transactional
 * rollback blocks (`transact`, `syncAll`) and [FiberRuntime] treat diversion as a clean
 * local abort rather than tearing down the enclosing coroutine scope.
 */
internal class ActivationDiverted : Exception("Fiber activation diverted by target change")

/**
 * Runtime realization of Cordis's effect iterator paired with Verse's transactional rollback
 * and structured-concurrency branch reversion.
 */
class EffectScope internal constructor(
    private val accumulator: EffectAccumulator,
    private val shouldContinue: () -> Boolean,
) {
    private fun checkGuard() {
        if (!shouldContinue()) {
            throw ActivationDiverted()
        }
    }

    /**
     * Executes an inside-boundary acquisition and registers its inverse in LIFO order.
     */
    suspend fun acquire(action: suspend () -> EffectInverse): EffectInverse {
        checkGuard()
        val inverse = action()
        accumulator.push(inverse)
        return inverse
    }

    /**
     * Acquires a typed resource and binds its release action into this scope's accumulator.
     */
    suspend fun <T> acquireResource(
        create: suspend () -> T,
        release: suspend (T) -> Unit,
    ): T {
        checkGuard()
        val resource = create()
        accumulator.push(EffectInverse { release(resource) })
        return resource
    }

    /**
     * Marks an explicit yield boundary where `L-Divert` may interrupt activation cleanly.
     */
    suspend fun <T> step(block: suspend EffectScope.() -> T): T {
        checkGuard()
        return block()
    }

    /**
     * Runs [block] inside a child transactional accumulator. If [block] fails (including via
     * [SpeculationFailed]), every acquisition performed inside [block] reverts in LIFO order
     * before the failure propagates; on success, the child reverts as one unit with its parent.
     */
    suspend fun <T> transact(block: suspend EffectScope.() -> T): T {
        checkGuard()
        val childAccumulator = EffectAccumulator()
        val childScope = EffectScope(childAccumulator, shouldContinue)
        val result = runCatchingCancellable { childScope.block() }
        if (result.isFailure) {
            childAccumulator.revertAll()
            throw result.exceptionOrNull()!!
        }
        accumulator.push(EffectInverse { childAccumulator.revertAll() })
        return result.getOrThrow()
    }

    /**
     * Attempts [primary] transactionally; if it throws [SpeculationFailed], rolls back all of
     * its reversible acquisitions and evaluates [fallback] instead.
     */
    suspend fun <T> orElse(
        primary: suspend EffectScope.() -> T,
        fallback: suspend EffectScope.() -> T,
    ): T = try {
        transact(primary)
    } catch (_: SpeculationFailed) {
        transact(fallback)
    }

    /**
     * Verse-style `sync`: runs all branches concurrently; if any branch fails, rolls back every
     * branch's reversible acquisitions before rethrowing.
     */
    suspend fun <T> syncAll(branches: List<suspend EffectScope.() -> T>): List<T> {
        checkGuard()
        val childAccumulators = List(branches.size) { EffectAccumulator() }
        val result = runCatchingCancellable {
            coroutineScope {
                branches.mapIndexed { index, branch ->
                    val childScope = EffectScope(childAccumulators[index], shouldContinue)
                    async { childScope.branch() }
                }.map { it.await() }
            }
        }
        if (result.isFailure) {
            revertMany(childAccumulators)
            throw result.exceptionOrNull()!!
        }
        accumulator.push(EffectInverse { revertMany(childAccumulators) })
        return result.getOrThrow()
    }

    /**
     * Verse-style `race`: returns the first branch that completes without throwing, cancels
     * sibling branches, and reverts every losing branch's reversible acquisitions.
     */
    suspend fun <T> raceFirst(branches: List<suspend EffectScope.() -> T>): T {
        require(branches.isNotEmpty()) { "raceFirst requires at least one branch" }
        checkGuard()
        val childAccumulators = List(branches.size) { EffectAccumulator() }
        val winner = CompletableDeferred<Pair<Int, T>>()
        val failLock = SynchronizedObject()
        var failedCount = 0
        var firstFailure: Throwable? = null
        val outcome = runCatchingCancellable {
            coroutineScope {
                val jobs = branches.mapIndexed { index, branch ->
                    val childScope = EffectScope(childAccumulators[index], shouldContinue)
                    launch {
                        val branchResult = runCatchingCancellable { childScope.branch() }
                        branchResult.onSuccess { value -> winner.complete(index to value) }
                        branchResult.onFailure { error ->
                            synchronized(failLock) {
                                val chosen = firstFailure ?: error.also { firstFailure = it }
                                failedCount++
                                if (failedCount == branches.size) {
                                    winner.completeExceptionally(chosen)
                                }
                            }
                        }
                    }
                }
                val won = winner.await()
                jobs.forEachIndexed { index, job -> if (index != won.first) job.cancel() }
                jobs.forEach { it.join() }
                won
            }
        }
        if (outcome.isFailure) {
            revertMany(childAccumulators)
            throw outcome.exceptionOrNull()!!
        }
        val (winnerIndex, value) = outcome.getOrThrow()
        childAccumulators.forEachIndexed { index, child ->
            if (index != winnerIndex) child.revertAll()
        }
        accumulator.push(EffectInverse { childAccumulators[winnerIndex].revertAll() })
        return value
    }

    private suspend fun revertMany(accumulators: List<EffectAccumulator>) {
        for (child in accumulators.asReversed()) {
            runCatchingCancellable { child.revertAll() }
        }
    }
}
