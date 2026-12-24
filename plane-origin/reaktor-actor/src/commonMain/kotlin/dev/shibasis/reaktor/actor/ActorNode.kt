package dev.shibasis.reaktor.actor

import dev.shibasis.reaktor.actor.link.RemoteActorRef
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.graph.capabilities.Lifecycle
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.ShapeAttributes
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.Key
import dev.shibasis.reaktor.portgraph.port.Type
import dev.shibasis.reaktor.portgraph.port.registerProvider
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal sealed interface ActorSignal {
    data class Pause(val targetGeneration: Long) : ActorSignal
    data class Stop(val reason: ActorTerminationReason) : ActorSignal
    data class Restart(val cause: Throwable?) : ActorSignal
    data class Terminated(
        val actor: ActorAddress,
        val reason: ActorTerminationReason,
    ) : ActorSignal
}

private class AskEnvelope<M : Any>(
    val message: M,
    val deferred: CompletableDeferred<*>,
    transactional: Boolean,
) {
    private val expiredFlag = atomic(false)
    val committed = if (transactional) CompletableDeferred<Unit>() else null

    fun fail(error: Throwable) {
        committed?.completeExceptionally(error)
        deferred.completeExceptionally(error)
    }

    /** True once nobody waits for the answer: timed out, cancelled by its caller, or already answered. */
    val isExpired: Boolean
        get() = expiredFlag.value || deferred.isCompleted

    /** The caller gave up, so the loop drops this ask before running it rather than doing unwanted work. */
    fun abandon() {
        expiredFlag.value = true
        committed?.cancel()
        deferred.cancel()
    }
}

/** Check the originating incarnation or durable fence on the loop, before opening a transaction. */
private class Stamped(val message: Any, val isCurrent: () -> Boolean)

/** Work an actor schedules onto its own loop, run between turns and never alongside one. */
internal fun interface LoopWork {
    suspend fun run()
}

private class Answered<T>(val value: T)

abstract class ActorNode<M : Any>(
    graph: Graph,
    final override val key: ActorKey<M>,
    private val mailboxPolicy: MailboxPolicy = MailboxPolicy(),
    dispatcher: CoroutineDispatcher = graph.coroutineDispatcher,
    private val restartPolicy: ActorRestartPolicy = ActorRestartPolicy(),
    private val sideJobDispatcher: CoroutineDispatcher = dispatcher,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : BasicNode(graph, dispatcher.limitedParallelism(1), key.nodeId, key.name),
    ActorRef<M>,
    ShapeAttributes {

    override val kind: NodeKind get() = NodeKind.Actor

    final override val address: ActorAddress =
        ActorAddress(
            graphId = graph.id.toString(),
            key = key.name,
            namespace = key.namespace,
        )

    private val messagesEnqueuedCount = atomic(0L)
    private val loopDequeuedCount = atomic(0L)
    private val undeliveredCount = atomic(0L)
    private val messagesDroppedCount = atomic(0L)
    private val turnsCompletedCount = atomic(0L)
    private val turnsFailedCount = atomic(0L)
    private val asksTimedOutCount = atomic(0L)
    private val asksExpiredDroppedCount = atomic(0L)
    private val restartsCount = atomic(0L)
    private val totalTurnNanosCount = atomic(0L)
    private val sampledTurnsCount = atomic(0L)
    private val maxTurnNanosCount = atomic(0L)
    private val lastTurnNanosCount = atomic(0L)
    private val resumeFailuresCount = atomic(0L)
    private val restartFailuresCount = atomic(0L)
    private val stopFailuresCount = atomic(0L)
    private val escalateFailuresCount = atomic(0L)

    // Single-writer loop-owned shadows eliminate atomic RMW / CAS stalls on every turn.
    private var localLoopDequeued = 0L
    private var localTurnsCompleted = 0L
    private var localTurnsFailed = 0L
    private var localAsksExpired = 0L
    private var localRestarts = 0L
    private var localTotalTurnNanos = 0L
    private var localSampledTurns = 0L
    private var localMaxTurnNanos = 0L
    private var stoppedIncarnation = NOT_STOPPED

    private val terminated = atomic(false)
    private val closeRequested = atomic(false)
    private val superClosed = atomic(false)
    internal val watches = TerminationWatch(address)

    private val mailbox = Channel<Any>(
        capacity = if (mailboxPolicy.overflow == BufferOverflow.DROP_LATEST) {
            mailboxPolicy.capacity.coerceAtLeast(1)
        } else {
            mailboxPolicy.capacity
        },
        onBufferOverflow = if (mailboxPolicy.overflow == BufferOverflow.DROP_LATEST) {
            BufferOverflow.SUSPEND
        } else {
            mailboxPolicy.overflow
        },
        onUndeliveredElement = { element ->
            undeliveredCount.incrementAndGet()
            messagesDroppedCount.incrementAndGet()
            if (element is TimerTick) element.claim()
            if (element is AskEnvelope<*>) {
                if (terminated.value) {
                    val cause = watches.reason?.cause
                    element.fail(ActorStoppedException(address, cause))
                } else {
                    element.fail(ActorMailboxOverflowException(address))
                }
            }
        },
    )

    private val signals = SignalInbox()

    private val timers = ActorTimerRegistry<Any>(coroutineScope) { item ->
        if (terminated.value) throw ActorStoppedException(address)
        enqueue(item)
    }

    private val incarnationCount = atomic(0L)
    private val replyLock = SynchronizedObject()
    private val outstandingReplies = ArrayList<CompletableDeferred<*>>()
    private val drainDeadlines = SupervisorJob(coroutineScope.coroutineContext[Job])
    private val sideJobs = SupervisorJob(coroutineScope.coroutineContext[Job])

    private val loopLock = SynchronizedObject()
    private var loopJob: Job? = null
    private var drainingJob: Job? = null
    private var pauseGeneration = 0L

    private val restartWindow = ArrayDeque<TimeMark>()
    private var usedDefaultOnFailure = false

    private val mutableStatus = MutableStateFlow<ActorStatus>(ActorStatus.Created)
    final override val status: StateFlow<ActorStatus> =
        mutableStatus.asStateFlow()

    private fun currentMailboxDepth(): Int =
        (messagesEnqueuedCount.value - loopDequeuedCount.value - undeliveredCount.value)
            .toInt()
            .coerceAtLeast(0)

    final override val metrics: ActorMetricsSnapshot
        get() {
            val completed = turnsCompletedCount.value
            val sampled = sampledTurnsCount.value
            val sampledNanos = totalTurnNanosCount.value
            val estimatedTotalNanos = when {
                sampled <= 0L -> 0L
                sampled >= completed -> sampledNanos
                else -> (sampledNanos / sampled) * completed
            }
            return ActorMetricsSnapshot(
                mailboxDepth = currentMailboxDepth(),
                messagesEnqueued = messagesEnqueuedCount.value,
                messagesDropped = messagesDroppedCount.value,
                signalsDropped = signals.signalsDropped,
                turnsCompleted = completed,
                turnsFailed = turnsFailedCount.value,
                asksTimedOut = asksTimedOutCount.value,
                asksExpiredDropped = asksExpiredDroppedCount.value,
                restarts = restartsCount.value,
                activeTimers = timers.activeCount,
                totalTurnNanos = estimatedTotalNanos,
                maxTurnNanos = maxTurnNanosCount.value,
                lastTurnNanos = lastTurnNanosCount.value,
                failuresByDirective = buildMap {
                    val r = resumeFailuresCount.value
                    val rs = restartFailuresCount.value
                    val s = stopFailuresCount.value
                    val e = escalateFailuresCount.value
                    if (r > 0) put(ActorDirective.Resume, r)
                    if (rs > 0) put(ActorDirective.Restart, rs)
                    if (s > 0) put(ActorDirective.Stop, s)
                    if (e > 0) put(ActorDirective.Escalate, e)
                },
            )
        }

    override val shapeAttributes: Map<String, String>
        get() = buildMap {
            put("actorKey", key.name)
            if (key.namespace.isNotEmpty()) put("actorNamespace", key.namespace)
            put("mailboxCapacity", mailboxPolicy.capacity.toString())
            put("mailboxOverflow", mailboxPolicy.overflow.name)
        }

    init {
        registerProvider(
            key = Key(key.qualifiedName),
            type = Type.create(this::class),
            impl = this,
        )
    }

    final override suspend fun send(message: M) {
        if (terminated.value) throw ActorStoppedException(address)
        enqueue(message)
    }

    private suspend fun enqueue(item: Any) {
        // Fast path: non-suspending trySend avoids suspend state-machine overhead when buffer has room.
        val fast = mailbox.trySend(item)
        if (fast.isSuccess) {
            messagesEnqueuedCount.incrementAndGet()
            return
        }
        if (fast.isClosed) throw ActorStoppedException(address)
        if (mailboxPolicy.overflow == BufferOverflow.DROP_LATEST) {
            messagesDroppedCount.incrementAndGet()
            if (item is TimerTick) item.claim()
            if (item is AskEnvelope<*>) throw ActorMailboxOverflowException(address)
            return
        }
        try {
            mailbox.send(item)
            messagesEnqueuedCount.incrementAndGet()
        } catch (cancelled: CancellationException) {
            undeliveredCount.decrementAndGet()
            if (currentCoroutineContext().isActive) throw ActorStoppedException(address, cancelled)
            throw cancelled
        } catch (closed: ClosedSendChannelException) {
            undeliveredCount.decrementAndGet()
            throw ActorStoppedException(address, closed)
        }
    }

    final override fun trySend(message: M): Boolean {
        if (terminated.value) {
            messagesDroppedCount.incrementAndGet()
            return false
        }
        val result = mailbox.trySend(message)
        return if (result.isSuccess) {
            messagesEnqueuedCount.incrementAndGet()
            true
        } else {
            messagesDroppedCount.incrementAndGet()
            false
        }
    }

    /**
     * Sends a message carrying a [Reply] and waits for the answer.
     *
     * Every way this can fail is a failure the caller can handle: [AskTimeoutException] when the
     * answer is late, [ActorStoppedException] when the actor stops or restarts first. A caller that
     * is itself cancelled abandons the ask, and the loop drops it before running it.
     */
    final override suspend fun <R> ask(
        timeout: Duration,
        build: (Reply<R>) -> M,
    ): R {
        if (terminated.value) throw ActorStoppedException(address)
        val deferred = CompletableDeferred<R>()
        val envelope = AskEnvelope(build(Reply(deferred)), deferred, transactional)
        return try {
            if (timeout == Duration.INFINITE) {
                enqueue(envelope)
                envelope.committed?.await()
                deferred.await()
            } else {
                awaitWithin(timeout, envelope, deferred)
            }
        } catch (cancelled: CancellationException) {
            envelope.abandon()
            if (currentCoroutineContext().isActive) throw ActorStoppedException(address, cancelled)
            throw cancelled
        }
    }

    private suspend fun <R> awaitWithin(
        timeout: Duration,
        envelope: AskEnvelope<M>,
        deferred: CompletableDeferred<R>,
    ): R {
        var enqueued = false
        val answer = withTimeoutOrNull(timeout) {
            enqueue(envelope)
            enqueued = true
            envelope.committed?.await()
            Answered(deferred.await())
        }
        if (answer != null) return answer.value
        envelope.abandon()
        asksTimedOutCount.incrementAndGet()
        throw AskTimeoutException(
            actor = address,
            timeout = timeout,
            stage = if (enqueued) AskTimeoutStage.Reply else AskTimeoutStage.Enqueue,
        )
    }

    protected open suspend fun preStart() {}

    protected open suspend fun postStop() {}

    protected open suspend fun resetState() {}

    protected abstract suspend fun receive(message: M)

    protected open suspend fun onTerminated(
        actor: ActorAddress,
        reason: ActorTerminationReason,
    ) {}

    protected open suspend fun onFailure(
        message: M,
        error: Throwable,
    ): ActorDirective {
        usedDefaultOnFailure = true
        return graph.actorSupervisorStrategy.onActorFailure(this, message, error)
    }

    protected fun startTimer(
        timerKey: String,
        delay: Duration,
        message: M,
    ): ActorTimerHandle = timers.startTimer(timerKey, delay, message)

    protected fun startPeriodicTimer(
        timerKey: String,
        interval: Duration,
        initialDelay: Duration = interval,
        message: () -> M,
    ): ActorTimerHandle = timers.startPeriodicTimer(timerKey, interval, initialDelay, message)

    protected fun cancelTimer(timerKey: String): Boolean =
        timers.cancelTimer(timerKey)

    protected fun activeTimerCount(): Int =
        timers.activeCount

    protected fun schedule(
        delay: Duration,
        message: M,
    ): ActorTimerHandle = timers.scheduleUnkeyed(delay, message)

    protected fun every(
        interval: Duration,
        message: () -> M,
    ): ActorTimerHandle = timers.everyUnkeyed(interval, message)

    protected fun sideJob(
        block: suspend CoroutineScope.() -> Unit,
    ): Job {
        val owner = incarnationCount.value
        return coroutineScope.launch(sideJobDispatcher + sideJobs) {
            try {
                coroutineScope(block)
            } catch (error: Throwable) {
                if (error.cancelsLoop()) throw error
                try {
                    enqueueGuarded(LoopWork { throw error }) { owner == incarnationCount.value }
                } catch (_: ActorStoppedException) {
                    messagesDroppedCount.incrementAndGet()
                }
            }
        }
    }

    /**
     * Runs [block] off the loop and delivers its outcome as a message. The message belongs to the
     * incarnation that asked for it: if the actor restarts meanwhile, the reply is dropped rather
     * than handed to a fresh incarnation that never made the request.
     */
    protected fun <T> pipeTo(
        block: suspend () -> T,
        toMessage: (Result<T>) -> M,
    ): Job {
        val requestedBy = incarnationCount.value
        return sideJob {
            val outcome = runCatchingCancellable { block() }
            if (requestedBy != incarnationCount.value) {
                messagesDroppedCount.incrementAndGet()
                return@sideJob
            }
            try {
                enqueueGuarded(toMessage(outcome)) { requestedBy == incarnationCount.value }
            } catch (_: ActorStoppedException) {
                // The actor stopped while the side job was running.
            }
        }
    }

    /** How many times this actor has been restarted; each restart begins a new incarnation. */
    val incarnation: Long
        get() = incarnationCount.value

    /** Runs [work] on this actor's loop after [delay], replacing any pending work under [timerKey]. */
    internal fun scheduleLoopWork(timerKey: String, delay: Duration, work: LoopWork): ActorTimerHandle =
        timers.startTimer(timerKey, delay, work)

    fun watch(target: ActorRef<*>) {
        target.terminationWatch()?.register(this) { enqueueSignal(it) }
    }

    fun unwatch(target: ActorRef<*>) {
        target.terminationWatch()?.remove(this)
    }

    private fun ActorRef<*>.terminationWatch(): TerminationWatch? = when (this) {
        is ActorNode<*> -> this.watches
        is RemoteActorRef<*> -> this.watches
        else -> null
    }

    internal fun enqueueSignal(signal: ActorSignal) = signals.offer(signal)

    override fun onTransition(
        previous: Lifecycle,
        next: Lifecycle,
    ) {
        when (next) {
            Lifecycle.Restoring,
            Lifecycle.Attaching -> startLoop()

            Lifecycle.Saving -> pauseLoop()

            Lifecycle.Destroying -> closeLoop(ActorTerminationReason.Closed)

            Lifecycle.Created -> Unit
        }
    }

    private fun startLoop() {
        if (terminated.value) return

        synchronized(loopLock) {
            if (loopJob != null) return
            val priorDraining = drainingJob
            val generation = ++pauseGeneration

            val job = coroutineScope.launch {
                priorDraining?.join()
                val selfJob = coroutineContext[Job]
                runLoop(generation, selfJob)
            }
            loopJob = job
        }
    }

    private suspend fun runLoop(generation: Long, selfJob: Job?) {
        mutableStatus.value = ActorStatus.Starting
        var terminalReason: ActorTerminationReason? = null

        try {
            terminalReason = startSupervised() ?: runTurns(generation)
        } catch (cancelled: CancellationException) {
            if (terminalReason == null) {
                terminalReason = watches.reason ?: ActorTerminationReason.Closed
            }
            throw cancelled
        } catch (error: Throwable) {
            terminalReason = lifecycleFailure(error)
            terminateMailbox(terminalReason)
        } finally {
            timers.cancelAll()
            if (mutableStatus.value !is ActorStatus.Failed && mutableStatus.value !is ActorStatus.Stopped) {
                mutableStatus.value = ActorStatus.Stopping
            }

            try {
                postStopOnce(incarnationCount.value)
            } catch (error: Throwable) {
                terminalReason = lifecycleFailure(error)
            }

            if (mutableStatus.value !is ActorStatus.Failed) {
                mutableStatus.value = ActorStatus.Stopped
            }

            if (terminalReason is PauseExit && transactional) {
                sideJobs.cancelChildren()
                failOutstandingReplies(ActorStoppedException(address))
            } else if (terminalReason != null && terminalReason !is PauseExit) {
                terminateMailbox(terminalReason)
            }

            synchronized(loopLock) {
                if (drainingJob === selfJob) drainingJob = null
                if (loopJob === selfJob) loopJob = null
            }

            if (closeRequested.value && superClosed.compareAndSet(false, true)) {
                super.close()
            }
        }
    }

    /** Handles signals and messages, signals first, until one of them ends this loop. */
    private suspend fun runTurns(generation: Long): ActorTerminationReason {
        mutableStatus.value = ActorStatus.Running
        while (true) {
            val readySignal = signals.poll()
            val outcome = if (readySignal != null) {
                handleSignal(readySignal, generation)
            } else {
                nextItem(generation)
            }
            if (outcome != null) return outcome
        }
    }

    /** Handles the next queued item, or waits for the next signal or item when nothing is queued. */
    private suspend fun nextItem(generation: Long): ActorTerminationReason? {
        val readyItem = mailbox.tryReceive()
        return when {
            readyItem.isSuccess -> handleItem(readyItem.getOrThrow())
            readyItem.isClosed -> watches.reason ?: ActorTerminationReason.Stopped
            else -> awaitNext(generation)
        }
    }

    /** Slow path: both queues are empty, so wait, biased toward signals. */
    private suspend fun awaitNext(generation: Long): ActorTerminationReason? {
        val next = select<LoopEvent> {
            signals.wake { signals.take()?.let { LoopEvent.Signal(it) } ?: LoopEvent.Retry }
            mailbox.onReceiveCatching { res ->
                res.getOrNull()?.let { LoopEvent.Item(it) } ?: LoopEvent.MailboxClosed
            }
        }
        return when (next) {
            is LoopEvent.Signal -> handleSignal(next.signal, generation)
            is LoopEvent.Item -> handleItem(next.item)
            LoopEvent.Retry -> null
            LoopEvent.MailboxClosed -> watches.reason ?: ActorTerminationReason.Stopped
        }
    }

    /**
     * Runs [preStart] under supervision. A failure goes to the graph's strategy like a failed
     * turn: restart (with backoff, inside the restart window) retries it on a fresh incarnation,
     * stop ends the actor, resume runs it anyway, escalate hands it up the graph.
     */
    private suspend fun startSupervised(): ActorTerminationReason? {
        while (true) {
            stoppedIncarnation = NOT_STOPPED
            val failure = try {
                startIncarnation()
                return null
            } catch (error: Throwable) {
                if (error.cancelsLoop()) throw error
                error
            }
            val directive = startupDirective(failure)
            report(ActorPhase.PreStart, failure, directive)
            when (directive) {
                ActorDirective.Resume -> return null

                ActorDirective.Stop -> return ActorTerminationReason.Failed(failure)

                ActorDirective.Escalate -> return escalated(failure)

                ActorDirective.Restart -> {
                    timers.cancelAll()
                    admitRestart(ActorPhase.PreStart, failure)?.let { return it }
                    beginIncarnation(failure)
                }
            }
        }
    }

    private suspend fun startupDirective(failure: Throwable): ActorDirective {
        if (failure is ActorFencedException) return ActorDirective.Stop
        val local = graph.actorSupervisorStrategy.onActorFailure(this, ActorPhase.PreStart, failure)
        val (directive, _) = directiveFor(ActorPhase.PreStart, failure, local, includeSelf = false)
        return if (transactional && directive == ActorDirective.Resume) ActorDirective.Stop else directive
    }

    internal open val transactional: Boolean get() = false
    internal open suspend fun startIncarnation() = preStart()
    internal open suspend fun performTurn(work: LoopWork) = work.run()

    internal suspend fun enqueueGuarded(message: Any, isCurrent: () -> Boolean) =
        enqueue(Stamped(message, isCurrent))

    private suspend fun handleSignal(
        signal: ActorSignal,
        generation: Long,
    ): ActorTerminationReason? = when (signal) {
        is ActorSignal.Pause -> {
            if (generation <= signal.targetGeneration) PauseExit else null
        }
        is ActorSignal.Stop -> signal.reason
        is ActorSignal.Restart -> {
            performRestart(
                triggerMessage = signal,
                cause = signal.cause ?: IllegalStateException("Sibling restart requested"),
                triggerSiblings = false,
            )
        }
        is ActorSignal.Terminated -> runLoopWork { onTerminated(signal.actor, signal.reason) }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun handleItem(item: Any): ActorTerminationReason? {
        loopDequeuedCount.lazySet(++localLoopDequeued)
        val current = try {
            unwrap(item) ?: return null
        } catch (error: Throwable) {
            return superviseInternal(error)
        }
        if (current is LoopWork) return runLoopWork(current)
        val askEnvelope = current as? AskEnvelope<M>
        if (askEnvelope != null && askEnvelope.isExpired) {
            messagesDroppedCount.incrementAndGet()
            asksExpiredDroppedCount.lazySet(++localAsksExpired)
            return null
        }

        val message: M = askEnvelope?.message ?: (current as M)
        // Time every turn for low-volume actors (first 64 turns) and 1-in-16 during high-rate bursts.
        val sampleTiming = localTurnsCompleted < 64L || (localTurnsCompleted and 15L) == 0L
        val started = if (sampleTiming) timeSource.markNow() else null

        try {
            if (transactional) performTurn { receive(message) } else receive(message)
            askEnvelope?.committed?.complete(Unit)
            if (started != null) recordTurnTiming(started)
            turnsCompletedCount.lazySet(++localTurnsCompleted)
            askEnvelope?.let { track(it.deferred) }
            return null
        } catch (error: Throwable) {
            if (error.cancelsLoop()) {
                askEnvelope?.fail(ActorStoppedException(address, error))
                throw error
            }
            if (started != null) recordTurnTiming(started)
            turnsFailedCount.lazySet(++localTurnsFailed)
            askEnvelope?.fail(asReplyFailure(error))
            return superviseTurn(message, error)
        }
    }

    /** True when [this] is the loop itself being cancelled, rather than a failure inside one turn. */
    private suspend fun Throwable.cancelsLoop(): Boolean =
        this is CancellationException && !currentCoroutineContext().isActive

    private fun unwrap(item: Any): Any? {
        when (item) {
            is TimerTick -> if (item.claim()) return item.message()
            is Stamped -> if (item.isCurrent()) return item.message
            else -> return item
        }
        messagesDroppedCount.incrementAndGet()
        return null
    }

    /** A turn's failure as its asker sees it: never a cancellation, which would cancel the asker instead. */
    private fun asReplyFailure(error: Throwable): Throwable =
        if (error is CancellationException) IllegalStateException("Actor '$address' failed its turn", error) else error

    private suspend fun superviseTurn(message: M, error: Throwable): ActorTerminationReason? {
        if (error is ActorFencedException) return fenced(ActorPhase.Receive, error)
        usedDefaultOnFailure = false
        val local = onFailure(message, error)
        val (directive, decidingGraph) = directiveFor(message, error, local, includeSelf = !usedDefaultOnFailure)
        report(ActorPhase.Receive, error, directive)
        return applyDirective(directive, decidingGraph, message, error)
    }

    private suspend fun runLoopWork(work: LoopWork): ActorTerminationReason? {
        return try {
            performTurn(work)
            null
        } catch (error: Throwable) {
            superviseInternal(error)
        }
    }

    private suspend fun superviseInternal(failure: Throwable): ActorTerminationReason? {
        if (failure.cancelsLoop()) throw failure
        turnsFailedCount.lazySet(++localTurnsFailed)
        if (failure is ActorFencedException) return fenced(ActorPhase.Internal, failure)
        val local = graph.actorSupervisorStrategy.onActorFailure(this, ActorPhase.Internal, failure)
        val (directive, decidingGraph) = directiveFor(ActorPhase.Internal, failure, local, includeSelf = false)
        report(ActorPhase.Internal, failure, directive)
        return applyDirective(directive, decidingGraph, ActorPhase.Internal, failure)
    }

    private fun fenced(phase: ActorPhase, failure: ActorFencedException): ActorTerminationReason {
        messagesDroppedCount.incrementAndGet()
        report(phase, failure, ActorDirective.Stop)
        return ActorTerminationReason.Failed(failure)
    }

    private suspend fun directiveFor(
        trigger: Any,
        error: Throwable,
        local: ActorDirective,
        includeSelf: Boolean,
    ): Pair<ActorDirective, Graph?> =
        if (local == ActorDirective.Escalate) {
            graph.resolveEscalation(this, trigger, error, includeSelf)
        } else {
            local to graph
        }

    private suspend fun applyDirective(
        directive: ActorDirective,
        decidingGraph: Graph?,
        trigger: Any,
        error: Throwable,
    ): ActorTerminationReason? = when (directive) {
        ActorDirective.Resume -> null

        ActorDirective.Restart -> performRestart(
            triggerMessage = trigger,
            cause = error,
            triggerSiblings = (decidingGraph ?: graph).actorSupervisionScope == ActorSupervisionScope.OneForAll,
        )

        ActorDirective.Stop -> ActorTerminationReason.Stopped

        ActorDirective.Escalate -> escalated(error)
    }

    private fun report(phase: ActorPhase, error: Throwable, directive: ActorDirective) {
        recordDirectiveMetric(directive)
        graph.reportActorFailure(ActorFailure(address, phase, error, directive))
    }

    private fun escalated(error: Throwable): ActorTerminationReason {
        mutableStatus.value = ActorStatus.Failed(error)
        return ActorTerminationReason.Escalated(error)
    }

    /** A failing supervisor or lifecycle callback cannot safely restart itself. */
    private fun lifecycleFailure(error: Throwable): ActorTerminationReason {
        report(ActorPhase.Internal, error, ActorDirective.Escalate)
        return escalated(error)
    }

    private suspend fun performRestart(
        triggerMessage: Any,
        cause: Throwable,
        triggerSiblings: Boolean,
    ): ActorTerminationReason? {
        timers.cancelAll()
        admitRestart(triggerMessage, cause)?.let { return it }
        mutableStatus.value = ActorStatus.Stopping
        try {
            postStopOnce(incarnationCount.value)
            beginIncarnation(cause)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (restartError: Throwable) {
            return lifecycleFailure(restartError)
        }
        mutableStatus.value = ActorStatus.Starting
        startSupervised()?.let { return it }
        mutableStatus.value = ActorStatus.Running
        if (triggerSiblings) restartSiblings(cause)
        return null
    }

    /**
     * Counts one restart against the sliding window and waits its jittered backoff, or — once the
     * window is full — escalates instead, so a failure that recurs forever cannot restart forever.
     */
    private suspend fun admitRestart(trigger: Any, cause: Throwable): ActorTerminationReason? {
        val now = timeSource.markNow()
        while (restartWindow.isNotEmpty() && restartWindow.first().elapsedNow() > restartPolicy.within) {
            restartWindow.removeFirst()
        }
        if (restartWindow.size >= restartPolicy.maxRestarts) return restartsExhausted(trigger, cause)
        restartWindow.addLast(now)
        restartsCount.lazySet(++localRestarts)
        val backoff = restartPolicy.jitteredBackoff(restartWindow.size)
        if (backoff > Duration.ZERO) delay(backoff)
        return null
    }

    private suspend fun restartsExhausted(trigger: Any, cause: Throwable): ActorTerminationReason {
        val (directive, _) = graph.resolveEscalation(this, trigger, cause, includeSelf = false)
        return if (directive == ActorDirective.Stop) ActorTerminationReason.Stopped else escalated(cause)
    }

    /**
     * Runs [postStop] once per start of [incarnation]: a restart whose own [postStop] failed escalates, and the
     * loop's exit must not run it a second time for the same incarnation.
     */
    private suspend fun postStopOnce(incarnation: Long) {
        if (stoppedIncarnation == incarnation) return
        stoppedIncarnation = incarnation
        withContext(NonCancellable) { postStop() }
    }

    /** A fresh incarnation: replies the old one still owed fail, and its state is reset. */
    private suspend fun beginIncarnation(cause: Throwable) {
        incarnationCount.incrementAndGet()
        sideJobs.cancelChildren()
        failOutstandingReplies(ActorRestartedException(address, cause))
        onIncarnationReset()
        resetState()
    }

    /** Hook for subclasses in this module: resets framework-owned state before [resetState] runs. */
    internal open suspend fun onIncarnationReset() {}

    private fun restartSiblings(cause: Throwable) {
        for (sibling in graph.actors) {
            if (sibling !== this && !sibling.terminated.value) {
                sibling.enqueueSignal(ActorSignal.Restart(cause))
            }
        }
    }

    /** Remembers an ask whose turn ended without answering, so a stop or restart can still fail it. */
    private fun track(reply: CompletableDeferred<*>) {
        if (reply.isCompleted) return
        synchronized(replyLock) {
            if (!terminated.value) {
                if (outstandingReplies.size >= REPLY_PRUNE_THRESHOLD) outstandingReplies.removeAll { it.isCompleted }
                outstandingReplies += reply
                return
            }
        }
        reply.completeExceptionally(ActorStoppedException(address, watches.reason?.cause))
    }

    private fun failOutstandingReplies(failure: ActorStoppedException) {
        val held = synchronized(replyLock) {
            if (outstandingReplies.isEmpty()) return
            outstandingReplies.toList().also { outstandingReplies.clear() }
        }
        held.forEach { it.completeExceptionally(failure) }
    }

    private fun pauseLoop() {
        timers.cancelAll()
        val targetGen = synchronized(loopLock) {
            val active = loopJob ?: return
            drainingJob = active
            loopJob = null
            pauseGeneration
        }
        enqueueSignal(ActorSignal.Pause(targetGen))
    }

    private fun closeLoop(reason: ActorTerminationReason) {
        terminateMailbox(reason)
        synchronized(loopLock) {
            loopJob?.let { drainingJob = it }
            loopJob = null
            pauseGeneration++
        }
    }

    /**
     * Stops this actor and returns once its loop has finished; the node stays attached until its
     * graph detaches it. [StopMode.Immediate] stops at the next turn boundary. [StopMode.Drain]
     * refuses new messages at once but lets the queued ones run, for at most its window: when the
     * window ends the rest is refused and a turn still running is cancelled at its next suspension.
     * Repeated stops wait for the same loop, and a later drain never extends an earlier window.
     * Called from the actor's own turn it only requests the stop, since waiting there would wait forever.
     */
    suspend fun stop(mode: StopMode = StopMode.Immediate) {
        val running = synchronized(loopLock) { loopJob }
        if (mode is StopMode.Drain && running != null) drain(mode.within) else closeLoop(ActorTerminationReason.Stopped)
        awaitLoopExit(running ?: synchronized(loopLock) { drainingJob })
    }

    /** Every requested window races the others, so the earliest one ends the drain. */
    private fun drain(within: Duration) {
        mailbox.close()
        coroutineScope.launch(drainDeadlines) {
            delay(within)
            expireDrain()
        }
    }

    private fun expireDrain() {
        terminateMailbox(ActorTerminationReason.Stopped)
        synchronized(loopLock) { loopJob ?: drainingJob }?.cancel()
    }

    private suspend fun awaitLoopExit(job: Job?) {
        if (job == null || currentCoroutineContext()[Job] === job) return
        job.join()
    }

    private fun terminateMailbox(reason: ActorTerminationReason) {
        val firstTermination = terminated.compareAndSet(false, true)
        timers.cancelAll()
        sideJobs.cancel()
        drainDeadlines.cancel()
        mailbox.close()
        drainPendingAsksOnStop(reason)
        if (firstTermination) {
            failOutstandingReplies(ActorStoppedException(address, reason.cause))
            enqueueSignal(ActorSignal.Stop(reason))
            watches.terminate(reason)
        }
    }

    private fun drainPendingAsksOnStop(reason: ActorTerminationReason) {
        val cause = reason.cause
        while (true) {
            val item = mailbox.tryReceive().getOrNull() ?: break
            undeliveredCount.incrementAndGet()
            messagesDroppedCount.incrementAndGet()
            if (item is AskEnvelope<*>) {
                item.fail(ActorStoppedException(address, cause))
            }
        }
    }

    private fun recordTurnTiming(started: TimeMark) {
        val nanos = started.elapsedNow().inWholeNanoseconds.coerceAtLeast(0L)
        lastTurnNanosCount.lazySet(nanos)
        localTotalTurnNanos += nanos
        totalTurnNanosCount.lazySet(localTotalTurnNanos)
        sampledTurnsCount.lazySet(++localSampledTurns)
        if (nanos > localMaxTurnNanos) {
            localMaxTurnNanos = nanos
            maxTurnNanosCount.lazySet(nanos)
        }
    }

    private fun recordDirectiveMetric(directive: ActorDirective) {
        when (directive) {
            ActorDirective.Resume -> resumeFailuresCount.incrementAndGet()
            ActorDirective.Restart -> restartFailuresCount.incrementAndGet()
            ActorDirective.Stop -> stopFailuresCount.incrementAndGet()
            ActorDirective.Escalate -> escalateFailuresCount.incrementAndGet()
        }
    }

    override fun close() {
        closeRequested.value = true
        closeLoop(ActorTerminationReason.Closed)
        val activeJobs = synchronized(loopLock) {
            listOfNotNull(loopJob, drainingJob).also {
                loopJob = null
                drainingJob = null
            }
        }
        activeJobs.forEach { it.cancel() }
        val hasRunningLoop = activeJobs.any { !it.isCompleted }
        if (!hasRunningLoop) {
            if (mutableStatus.value !is ActorStatus.Failed) {
                mutableStatus.value = ActorStatus.Stopped
            }
            if (superClosed.compareAndSet(false, true)) {
                super.close()
            }
        }
    }

    private sealed interface LoopEvent {
        data object Retry : LoopEvent
        class Signal(val signal: ActorSignal) : LoopEvent
        class Item(val item: Any) : LoopEvent
        data object MailboxClosed : LoopEvent
    }

    private data object PauseExit : ActorTerminationReason()

    private companion object {
        const val REPLY_PRUNE_THRESHOLD = 64
        const val NOT_STOPPED = -1L
    }
}

/** The failure behind a termination, when there was one. */
internal val ActorTerminationReason.cause: Throwable?
    get() = (this as? ActorTerminationReason.Failed)?.error ?: (this as? ActorTerminationReason.Escalated)?.error
