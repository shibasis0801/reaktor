@file:OptIn(InternalWorkGraphApi::class)

package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.BoardActorKind
import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.PlanApplied
import dev.shibasis.reaktor.conductor.workspace.PlanChange
import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.conductor.workspace.PlanDocument
import dev.shibasis.reaktor.conductor.workspace.PlanDocumentProvenance
import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.PlanKind
import dev.shibasis.reaktor.conductor.workspace.PlanOp
import dev.shibasis.reaktor.conductor.workspace.PlanPatch
import dev.shibasis.reaktor.conductor.workspace.PlanRead
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.PlanSeat
import dev.shibasis.reaktor.conductor.workspace.PlanStatus
import dev.shibasis.reaktor.conductor.workspace.PlanSummary
import dev.shibasis.reaktor.conductor.workspace.PlanWorkLog
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.attestations
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.facets.PlanRows
import dev.shibasis.reaktor.conductor.workspace.heldBy
import dev.shibasis.reaktor.conductor.workspace.holder
import dev.shibasis.reaktor.conductor.workspace.plan.PlanAnalysis
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCandidate
import dev.shibasis.reaktor.conductor.workspace.plan.PlanCommands
import dev.shibasis.reaktor.conductor.workspace.plan.PlanGraph
import dev.shibasis.reaktor.conductor.workspace.plan.PlanIdentity
import dev.shibasis.reaktor.conductor.workspace.plan.PlanLease
import dev.shibasis.reaktor.conductor.workspace.plan.PlanNext
import dev.shibasis.reaktor.conductor.workspace.plan.PlanSchedule
import dev.shibasis.reaktor.conductor.workspace.plan.PlanVocabulary
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchReply
import dev.shibasis.reaktor.conductor.workspace.plan.PlanWatchRequest
import dev.shibasis.reaktor.conductor.workspace.plan.leaseSession
import dev.shibasis.reaktor.conductor.workspace.plan.renewPlanLeases
import dev.shibasis.reaktor.conductor.workspace.plan.renewableBy
import dev.shibasis.reaktor.conductor.workspace.plan.stable
import dev.shibasis.reaktor.conductor.workspace.plan.watchPlans
import dev.shibasis.reaktor.conductor.workspace.plan.writePlan
import dev.shibasis.reaktor.conductor.workspace.planStatus
import dev.shibasis.reaktor.conductor.workspace.same
import dev.shibasis.reaktor.conductor.workspace.taskgraph.PlanProfile
import dev.shibasis.reaktor.conductor.workspace.taskgraph.ThreadInbox
import dev.shibasis.reaktor.work.graph.Attests
import dev.shibasis.reaktor.work.graph.Commits
import dev.shibasis.reaktor.work.graph.Element
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.Subject
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Path
import java.util.TreeSet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger

class WorkspacePlans(private val directory: Path, inbox: Path? = null,
    private val identity: (BoardActor) -> BoardActor = { it }, private val shortForm: (BoardActor) -> BoardActor = { it },
    private val clock: () -> Long = System::currentTimeMillis,
    private val resolveRefs: suspend (List<String>, Long) -> Map<String, List<String>> = { refs, _ -> refs.associateWith(AgentSourceScope::local) },
    private val cachedRefs: (List<String>) -> Map<String, List<String>> = { emptyMap() },
    private val messages: ((WorkPlan, WorkPlan?, BoardActor) -> Unit)? = null,
    workGraph: WorkspaceGraph? = null,
    timedLeases: Boolean = false,
) : AutoCloseable {
    private val owner = if (workGraph == null) openOwner() else null
    private val original = workGraph ?: requireNotNull(owner).graph
    private val reopened = ThreadLocal<WorkspaceGraph>()
    private val graph: WorkspaceGraph get() = reopened.get() ?: original

    suspend fun watch(request: PlanWatchRequest): PlanWatchReply = original.watchPlans(request)

    @InternalWorkGraphApi
    suspend fun renewSession(by: BoardActor, keepalive: Boolean = false): Int {
        val session = by.leaseSession() ?: return 0
        val now = clock()
        val window = if (keepalive) PlanLease.DurationMillis / 2 else PlanLease.DurationMillis
        val at = original.snapshot()
        val cached = projected?.takeIf { it.snapshot === at }
        val hasRenewable = if (cached != null) {
            cached.leases(session).any { it.renewableBy(session, now, window) }
        } else {
            scanActiveLeases(at).any { it.renewableBy(session, now, window) }
        }
        if (!hasRenewable) return 0
        val renewed = original.renewPlanLeases(by, session, now, window)
        if (renewed > 0) synchronized(this) {
            changed.value += 1
            scheduleExpiry()
        }
        return renewed
    }

    private fun openOwner() = if (directory.fileName.toString() == "plans")
        WorkspaceGraphOwner.openWorkspace(directory.toAbsolutePath().parent, clock)
    else WorkspaceGraphOwner.open(directory.resolve("workgraph"), directory, clock)
    private val inbox = inbox?.let(::ThreadInbox)
    private class CachedPlan(
        val docId: WorkId,
        val docSubject: Subject,
        val watchedIds: List<WorkId>,
        val watchedElements: List<Element?>,
        val watchedIncidence: List<Pair<WorkId, List<WorkId>>>,
        val plan: WorkPlan,
        val reviews: Set<String>,
        val minLeaseExpiry: Long?,
    ) {
        fun matches(at: Snapshot, currentSubject: Subject): Boolean {
            if (docSubject !== currentSubject) return false
            for (i in watchedIds.indices) {
                if (at[watchedIds[i]] !== watchedElements[i]) return false
            }
            for (i in watchedIncidence.indices) {
                val (deliveredId, prevIncident) = watchedIncidence[i]
                if (at.incident(deliveredId) !== prevIncident) return false
            }
            return true
        }
    }

    private class Projection private constructor(
        val snapshot: Snapshot,
        val byDocId: Map<WorkId, CachedPlan>,
        val plans: Map<String, WorkPlan>,
        private val reviews: Map<String, Set<String>>,
        val minLeaseExpiry: Long?,
        leasesCache: Map<String, List<PlanLease>>? = null,
    ) {
        private val leases by lazy(LazyThreadSafetyMode.PUBLICATION) {
            leasesCache ?: plans.values.asSequence().flatMap { it.items.asSequence() }.mapNotNull { it.lease }.groupBy { it.by.session }
        }

        fun leases(session: String) = leases[session].orEmpty()

        fun reviewing(thread: String, item: String): Boolean = item in reviews[thread].orEmpty()

        fun workingLeaves(plan: WorkPlan): List<PlanItem> = plan.leaves().filter {
            it.status == PlanStatus.Doing && it.kind != PlanKind.Component && !reviewing(plan.thread, it.id)
        }

        companion object {
            fun build(at: Snapshot, previous: Projection?): Projection {
                val docEntries = at.subjectsIn("plan-document")
                    .filter { (_, subject) ->
                        subject.vocabulary == PlanVocabulary && subject.address?.startsWith("plan-document:") == true
                    }.toList()
                if (previous != null && docEntries.size == previous.byDocId.size) {
                    var allMatch = true
                    for ((docId, docSubject) in docEntries) {
                        val cached = previous.byDocId[docId]
                        if (cached == null || !cached.matches(at, docSubject)) {
                            allMatch = false
                            break
                        }
                    }
                    if (allMatch) {
                        return Projection(at, previous.byDocId, previous.plans, previous.reviews, previous.minLeaseExpiry)
                    }
                }
                val nextByDocId = LinkedHashMap<WorkId, CachedPlan>(docEntries.size * 2 + 1)
                val nextPlans = LinkedHashMap<String, WorkPlan>(docEntries.size * 2 + 1)
                val nextReviews = LinkedHashMap<String, Set<String>>(docEntries.size * 2 + 1)
                var earliestExpiry: Long? = null
                for ((docId, docSubject) in docEntries) {
                    val entry = previous?.byDocId?.get(docId)?.takeIf { it.matches(at, docSubject) }
                        ?: buildCachedPlan(at, docId, docSubject)
                    nextByDocId[docId] = entry
                    nextPlans[entry.plan.thread] = entry.plan
                    nextReviews[entry.plan.thread] = entry.reviews
                    entry.minLeaseExpiry?.let { exp ->
                        if (earliestExpiry == null || exp < earliestExpiry!!) earliestExpiry = exp
                    }
                }
                return Projection(at, nextByDocId, nextPlans, nextReviews, earliestExpiry)
            }

            private fun buildCachedPlan(at: Snapshot, docId: WorkId, docSubject: Subject): CachedPlan {
                val (document, rowIds) = PlanRows.readWithWatched(at, docSubject)
                val watchedSet = LinkedHashSet<WorkId>(rowIds.size + document.entries.size * 5 + 8)
                watchedSet.addAll(rowIds)
                val watchedIncidence = ArrayList<Pair<WorkId, List<WorkId>>>()
                for ((itemId, entry) in document.entries) {
                    watchedSet.add(entry.commitment)
                    watchedSet.add(entry.ready)
                    watchedSet.add(entry.contributes)
                    watchedSet.add(entry.subject)
                    watchedSet.add(entry.delivered)
                    if (itemId in document.evidenceAuthors) {
                        val visible = document.visibleEvidence[itemId]
                        val reportId = if (visible != null) {
                            visible
                        } else {
                            val incident = at.incident(entry.delivered)
                            watchedIncidence.add(entry.delivered to incident)
                            watchedSet.addAll(incident)
                            at.attestations(entry).maxByOrNull { it.slot }
                        }
                        if (reportId != null) {
                            watchedSet.add(reportId)
                            (at[reportId] as? Attests)?.let { claim ->
                                watchedSet.add(claim.evidence)
                                watchedSet.addAll(claim.about)
                            }
                        }
                    }
                }
                val watchedIds = watchedSet.toList()
                val watchedElements = watchedIds.map { at[it] }
                val plan = document.project(at)
                val reviews = document.entries.filterValues { (at[it.commitment] as Commits).inReview }.keys
                val minLeaseExpiry = plan.items.asSequence()
                    .mapNotNull { it.lease }
                    .map(PlanLease::expiresAt)
                    .minOrNull()
                return CachedPlan(docId, docSubject, watchedIds, watchedElements, watchedIncidence, plan, reviews, minLeaseExpiry)
            }
        }
    }

    private class LeaseExpiryCache(val snapshot: Snapshot, val nextExpiryAt: Long)

    private val projectionLock = Any()
    @Volatile private var projected: Projection? = null
    @Volatile private var leaseExpiryCache: LeaseExpiryCache? = null

    internal val isProjected: Boolean get() = projected != null

    private fun projection(at: Snapshot = graph.snapshot()): Projection {
        projected?.takeIf { it.snapshot === at }?.let { return it }
        return synchronized(projectionLock) {
            projected?.takeIf { it.snapshot === at }?.let { return@synchronized it }
            Projection.build(at, projected).also { built ->
                projected = built
                leaseExpiryCache = LeaseExpiryCache(at, built.minLeaseExpiry ?: Long.MAX_VALUE)
            }
        }
    }

    private fun cachedNextExpiry(at: Snapshot): Long {
        leaseExpiryCache?.takeIf { it.snapshot === at }?.let { return it.nextExpiryAt }
        projected?.takeIf { it.snapshot === at }?.let { cached ->
            val due = cached.minLeaseExpiry ?: Long.MAX_VALUE
            leaseExpiryCache = LeaseExpiryCache(at, due)
            return due
        }
        val due = nextLeaseExpiry(at) ?: Long.MAX_VALUE
        leaseExpiryCache = LeaseExpiryCache(at, due)
        return due
    }

    private val plans: Map<String, WorkPlan> get() = projection().plans

    private val changed = MutableStateFlow(0L)
    val changes: StateFlow<Long> = changed.asStateFlow()

    private class StoreCall(val waiting: Boolean) {
        var notifications = 0
        val failures = ConcurrentLinkedQueue<Throwable>()
    }
    private data class Notification(val plan: WorkPlan, val previous: WorkPlan?, val by: BoardActor, val call: StoreCall)
    private val notifications = ArrayDeque<Notification>()
    private val caller = ThreadLocal<StoreCall>()
    private val delivery = ReentrantLock(true)
    private val delivering = ThreadLocal.withInitial { false }
    private val lifecycle = Any()
    private val wake = Semaphore(0)
    @Volatile private var closed = false
    private var readDelivery: Thread? = null
    private val leaseWake = if (timedLeases) WorkspaceWake(clock) { access { if (!closed) expire() } } else null

    init {
        scheduleExpiry()
    }

    private fun scheduleExpiry() {
        val at = graph.snapshot()
        val due = cachedNextExpiry(at).takeUnless { it == Long.MAX_VALUE }
        if (leaseWake != null && !closed) leaseWake.arm(due)
    }

    /**
     * Reads active lease deadlines directly from the snapshot's indexed lease & expiry facets
     * without materializing every [WorkPlan] document on boot.
     */
    internal fun nextLeaseExpiry(at: Snapshot = graph.snapshot()): Long? {
        var earliest: Long? = null
        for ((expiryId, expirySubject) in at.subjectsIn("plan-expiry")) {
            val expiresAt = activeFacetExpiry(at, expiryId, expirySubject) ?: continue
            if (earliest == null || expiresAt < earliest) earliest = expiresAt
        }
        for (lease in legacyInlineLeases(at)) {
            if (earliest == null || lease.expiresAt < earliest) earliest = lease.expiresAt
        }
        return earliest
    }

    private fun scanActiveLeases(at: Snapshot): Sequence<PlanLease> = sequence {
        for ((expiryId, expirySubject) in at.subjectsIn("plan-expiry")) {
            activeFacetLease(at, expiryId, expirySubject)?.let { yield(it) }
        }
        yieldAll(legacyInlineLeases(at))
    }

    private fun activeFacetExpiry(
        at: Snapshot,
        expiryId: WorkId,
        expirySubject: dev.shibasis.reaktor.work.graph.Subject,
    ): Long? {
        if (expirySubject.vocabulary != PlanVocabulary) return null
        val slot = expirySubject.address?.removePrefix("plan-expiry:")?.toIntOrNull() ?: return null
        val expiresAt = (expirySubject.extent as? JsonPrimitive)?.longOrNull ?: return null
        val itemJson = activeFacetItemJson(at, expiryId, expirySubject.scope, slot) ?: return null
        return if (isFacetLeaseLive(at, slot, itemJson)) expiresAt else null
    }

    private fun activeFacetLease(
        at: Snapshot,
        expiryId: WorkId,
        expirySubject: dev.shibasis.reaktor.work.graph.Subject,
    ): PlanLease? {
        if (expirySubject.vocabulary != PlanVocabulary) return null
        val slot = expirySubject.address?.removePrefix("plan-expiry:")?.toIntOrNull() ?: return null
        val expiresAt = (expirySubject.extent as? JsonPrimitive)?.longOrNull ?: return null
        val itemJson = activeFacetItemJson(at, expiryId, expirySubject.scope, slot) ?: return null
        if (!isFacetLeaseLive(at, slot, itemJson)) return null
        val holder = itemJson["holder"] as? JsonObject ?: return null
        val byElement = holder["by"] ?: return null
        val takenAt = (holder["takenAt"] as? JsonPrimitive)?.longOrNull ?: return null
        val by = runCatching {
            ConductorJson.decodeFromJsonElement(BoardActor.serializer(), byElement)
        }.getOrNull() ?: return null
        return PlanLease(by, takenAt, expiresAt)
    }

    private fun activeFacetItemJson(at: Snapshot, expiryId: WorkId, scope: WorkId, slot: Int): JsonObject? {
        val itemSubject = at.subjectsAt("plan-item:$slot").firstOrNull { (_, row) ->
            row.scope == scope && row.vocabulary == PlanVocabulary
        }?.second ?: return null
        val itemJson = itemSubject.extent as? JsonObject ?: return null
        val holder = itemJson["holder"] as? JsonObject ?: return null
        val holderExpirySlot = (holder["expiry"] as? JsonPrimitive)?.intOrNull
            ?: ((holder["expiry"] as? JsonObject)?.get("slot") as? JsonPrimitive)?.intOrNull
        if (holderExpirySlot != null && holderExpirySlot != expiryId.slot) return null
        return itemJson
    }

    private fun isFacetLeaseLive(at: Snapshot, slot: Int, itemJson: JsonObject): Boolean {
        val leased = at.leaseHolder(WorkId(slot))?.let { at[it] as? Commits }
        if (leased != null) return leased.state.planStatus() == PlanStatus.Doing && !leased.inReview
        val entryJson = itemJson["entry"] as? JsonObject ?: return false
        val commitElement = entryJson["commitment"] ?: return false
        val commitId = runCatching {
            ConductorJson.decodeFromJsonElement(WorkId.serializer(), commitElement)
        }.getOrNull() ?: return false
        val owed = at[commitId] as? Commits ?: return false
        return owed.state.planStatus() == PlanStatus.Doing && !owed.inReview
    }

    private fun legacyInlineLeases(at: Snapshot): Sequence<PlanLease> = sequence {
        for ((_, subject) in at.subjectsIn("plan-document")) {
            if (subject.vocabulary != PlanVocabulary) continue
            if (subject.address?.startsWith("plan-document:") != true) continue
            val data = subject.extent as? JsonObject ?: continue
            if ("metadata" !in data) continue
            val doc = ConductorJson.decodeFromJsonElement(PlanDocument.serializer(), data)
            yieldAll(activeLegacyDocumentLeases(at, doc))
        }
    }

    private fun activeLegacyDocumentLeases(at: Snapshot, doc: PlanDocument): List<PlanLease> =
        doc.metadata.items.mapNotNull { item ->
            val lease = item.lease ?: return@mapNotNull null
            val entry = doc.entries[item.id] ?: return@mapNotNull null
            val owed = at[entry.commitment] as? Commits ?: return@mapNotNull null
            lease.takeIf { owed.state.planStatus() == PlanStatus.Doing && !owed.inReview }
        }

    private fun wakeDelivery() {
        val inline = synchronized(lifecycle) {
            if (closed) true else {
                if (readDelivery == null) readDelivery = Thread({
                    do {
                        wake.acquire()
                        wake.drainPermits()
                        try { deliver() }
                        catch (error: Throwable) {
                            logFailure(error)
                            if (pendingNotifications > 0) wake.release()
                        }
                    } while (!closed || pendingNotifications > 0)
                }, "WorkspacePlans-notifications").apply { isDaemon = true; start() }
                wake.release()
                false
            }
        }
        if (inline) deliver()
    }

    private fun logFailure(error: Throwable) {
        runCatching { Logger.getLogger(WorkspacePlans::class.java.name).log(Level.SEVERE, "Plan notification failed", error) }
    }

    override fun close() {
        val thread = synchronized(lifecycle) { closed = true; wake.release(); readDelivery }
        if (thread != null && thread != Thread.currentThread() && !delivering.get()) {
            thread.join(5_000)
            if (thread.isAlive) Logger.getLogger(WorkspacePlans::class.java.name)
                .warning("Plan notification delivery is still running after close")
        }
        try { leaseWake?.close() } finally { owner?.close() }
    }

    @InternalWorkGraphApi val pendingNotifications: Int get() = synchronized(this) { notifications.size }
    @InternalWorkGraphApi val deliveringNotification: Boolean get() = delivering.get()

    private fun <T> access(wait: Boolean = false, body: () -> T): T =
        call(wait) { synchronized(this) { body() } }

    private fun <T> call(wait: Boolean = false, body: () -> T): T {
        if (caller.get() != null) return body()
        if (closed && owner != null && reopened.get() == null) {
            return openOwner().use {
                reopened.set(it.graph)
                try { call(wait, body) } finally { reopened.remove() }
            }
        }
        val call = StoreCall(wait && !delivering.get())
        caller.set(call)
        var failure: Throwable? = null
        try {
            return body()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            caller.remove()
            finishCall(call, failure)
        }
    }

    private suspend fun <T> callAsync(wait: Boolean = false, body: suspend (StoreCall, WorkspaceGraph) -> T): T {
        if (closed && owner != null) {
            return openOwner().use { opened -> runAsyncCall(wait, opened.graph, body) }
        }
        return runAsyncCall(wait, original, body)
    }

    private suspend fun <T> runAsyncCall(wait: Boolean, activeGraph: WorkspaceGraph, body: suspend (StoreCall, WorkspaceGraph) -> T): T {
        val call = StoreCall(wait && !delivering.get())
        var failure: Throwable? = null
        try {
            return body(call, activeGraph)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            finishCall(call, failure)
        }
    }

    private fun finishCall(call: StoreCall, failure: Throwable?) {
        if (!delivering.get()) {
            if (call.notifications > 0) {
                if (call.waiting) deliver() else wakeDelivery()
            }
            call.failures.poll()?.let { error ->
                call.failures.forEach(error::addSuppressed)
                if (failure == null) throw error else failure.addSuppressed(error)
            }
        }
    }

    private fun deliver() {
        check(!Thread.holdsLock(this))
        do {
            delivery.lock()
            try {
                delivering.set(true)
                while (true) {
                    val notification = synchronized(this) { notifications.removeFirstOrNull() } ?: break
                    try {
                        notify(notification.plan, notification.previous, notification.by)
                    } catch (error: Throwable) {
                        if (notification.call.waiting) notification.call.failures.add(error)
                        else logFailure(error)
                    }
                }
            } finally {
                delivering.remove()
                delivery.unlock()
            }
        } while (synchronized(this) { notifications.isNotEmpty() })
    }

    private inline fun <T> readView(crossinline body: (Projection) -> T): T {
        if (!closed && reopened.get() == null && caller.get() == null) {
            val at = graph.snapshot()
            if (cachedNextExpiry(at) > clock()) {
                return body(projection(at))
            }
        }
        return access {
            expireIfDue()
            body(projection())
        }
    }

    private fun expireIfDue() {
        val at = graph.snapshot()
        if (cachedNextExpiry(at) <= clock()) {
            expire()
        }
    }

    @InternalWorkGraphApi
    fun shape(threads: Collection<String>?, code: Boolean = true, links: (String) -> List<String> = { emptyList() }) = readView { view ->
        val at = view.plans
        val selected = threads?.mapNotNull(at::get) ?: at.values.sortedByDescending { it.updatedAt }
        PlanGraph.shape(selected.map(::identified), code, links)
    }

    fun list(): List<PlanSummary> = readView { view ->
        view.plans.values.sortedByDescending { it.updatedAt }.map(WorkPlan::summary)
    }

    @InternalWorkGraphApi
    fun listUntilExpiry(): Pair<List<PlanSummary>, Long?> = readView { view ->
        view.plans.values.sortedByDescending { it.updatedAt }.map(WorkPlan::summary) to view.minLeaseExpiry
    }

    fun plan(thread: String): WorkPlan? = readView { view ->
        view.plans[thread]?.let(::identified)
    }

    fun candidate(reference: String, ready: Boolean = false): PlanCandidate? {
        require(reference.startsWith("plan:") && reference.count { it == '#' } == 1) { "Use plan:<thread>#<item> for planItem" }
        val thread = reference.removePrefix("plan:").substringBefore('#')
        require(BoardRefs.pattern.matches(thread)) { "planItem needs a canonical thread" }
        val plan = plans[thread] ?: error("$thread has no plan")
        val item = PlanAnalysis.ranked(plan).firstOrNull { it.item.id == reference.substringAfter('#') }
        requireNotNull(item) { "$reference is not an open plan leaf" }
        return item.takeIf { !ready || PlanSchedule.unblocked(plan, it.item) }
    }

    private class PreemptionReads {
        val actors = HashMap<BoardActor, BoardActor>()
        val plans = HashMap<String, Pair<WorkPlan, WorkPlan>>()
        val ready = HashMap<String, Pair<WorkPlan, List<PlanCandidate>>>()
    }

    private val preemptionReads = ThreadLocal<PreemptionReads>()

    @InternalWorkGraphApi fun <T> withPreemptionReads(read: () -> T): T {
        if (preemptionReads.get() != null) return read()
        preemptionReads.set(PreemptionReads())
        return try { read() } finally { preemptionReads.remove() }
    }

    private fun resolvedActor(actor: BoardActor): BoardActor =
        preemptionReads.get()?.actors?.getOrPut(actor) { identity(actor) } ?: identity(actor)

    private fun identified(plan: WorkPlan): WorkPlan {
        val cache = preemptionReads.get()?.plans?.takeIf { plan.items.none { it.lease != null } }
        cache?.get(plan.thread)?.takeIf { it.first === plan }?.let { return it.second }

        val actors = HashMap<BoardActor, BoardActor>()
        fun actor(value: BoardActor) = actors.getOrPut(value) { resolvedActor(value) }
        return plan.copy(
            items = logged(plan, plan).items.map { it.copy(by = it.by?.let(::actor), lease = it.lease?.let { lease -> lease.copy(by = actor(lease.by)) }) },
            seats = plan.seats.map { seat ->
                val agent = (seat.session ?: seat.run?.let { "${BoardRefs.Hangar}$it" })?.let { actor(BoardActor(BoardActorKind.Agent, seat.profile, it)).agent }
                seat.copy(agent = agent ?: seat.agent)
            },
            changes = plan.changes.map { it.copy(by = actor(it.by)) },
        ).also { cache?.put(plan.thread, plan to it) }
    }

    fun read(thread: String, since: Long? = null, reader: BoardActor? = null): PlanRead = readView { view ->
        val plan = view.plans[thread]?.let(::identified) ?: error("$thread has no plan yet; its agent draws one with plan.write")
        PlanRead(plan, since?.let { plan.news(it, reader?.let(identity)) }.orEmpty())
    }

    fun write(thread: String, patch: PlanPatch, by: BoardActor): PlanApplied = access(true) {
        val now = clock()
        val current = plan(thread)
        val writer = identity(by)
        val initial = current ?: PlanRules.start(thread, patch, writer, now)
        edit(initial, current, patch, writer, now)
    }

    /**
     * Suspending counterpart to [write] that executes the work-graph transaction directly on the
     * caller's coroutine without `runBlocking` or holding the JVM monitor across suspension points.
     */
    suspend fun writeAsync(thread: String, patch: PlanPatch, by: BoardActor): PlanApplied = callAsync(true) { call, activeGraph ->
        val now = clock()
        val writer = identity(by)
        var wrote = false
        var before: WorkPlan? = null
        val applied = activeGraph.editInTransaction { engine ->
            wrote = false
            before = WorkspacePlanSnapshot(snapshot).plan(thread)?.let(::identified)
            val current = before ?: PlanRules.start(thread, patch, writer, now)
            PlanCommands.writePlan(engine, current, patch, writer, now, create = before == null) { next ->
                wrote = true
                checked(next, before)
            }
        }
        if (wrote) synchronized(this) { published(applied.plan, before, writer, call) }
        applied.copy(plan = identified(applied.plan))
    }

    fun importDeclaration(thread: String, patch: PlanPatch, by: BoardActor): PlanApplied = access(true) {
        val (declaration, writer, now) = validateDeclaration(patch, by)
        var previous: WorkPlan? = null
        var wrote = false
        val applied = runBlocking {
            graph.editInTransaction { engine ->
                wrote = false
                val at = snapshot
                val current = WorkspacePlanSnapshot(at).plan(thread)?.let(::identified)
                previous = current
                val initial = current ?: PlanRules.start(thread, declaration, writer, now)
                PlanCommands.writePlan(engine, initial, declaration, writer, now, create = current == null,
                    mode = PlanRules.Write.Declaration) { next ->
                    wrote = true
                    checked(next, current)
                }
            }
        }
        if (wrote) published(applied.plan, previous, writer)
        applied.copy(plan = identified(applied.plan))
    }

    /**
     * Suspending counterpart to [importDeclaration] with zero `runBlocking` bridges.
     */
    suspend fun importDeclarationAsync(thread: String, patch: PlanPatch, by: BoardActor): PlanApplied = callAsync(true) { call, activeGraph ->
        val (declaration, writer, now) = validateDeclaration(patch, by)
        var previous: WorkPlan? = null
        var wrote = false
        val applied = activeGraph.editInTransaction { engine ->
            wrote = false
            val at = snapshot
            val current = WorkspacePlanSnapshot(at).plan(thread)?.let(::identified)
            previous = current
            val initial = current ?: PlanRules.start(thread, declaration, writer, now)
            PlanCommands.writePlan(engine, initial, declaration, writer, now, create = current == null,
                mode = PlanRules.Write.Declaration) { next ->
                wrote = true
                checked(next, current)
            }
        }
        if (wrote) synchronized(this) { published(applied.plan, previous, writer, call) }
        applied.copy(plan = identified(applied.plan))
    }

    private fun validateDeclaration(patch: PlanPatch, by: BoardActor): Triple<PlanPatch, BoardActor, Long> {
        require(patch.base != null && patch.base >= 0L) { "A declaration needs an exact base revision" }
        val digest = requireNotNull(patch.requestId?.lowercase()?.takeIf { it.matches(DeclarationDigest) }) {
            "A declaration needs its SHA-256 digest as requestId"
        }
        return Triple(patch.copy(requestId = digest), identity(by), clock())
    }

    /**
     * Suspending counterpart to [next] that awaits reference resolution and optional lease
     * acquisition without `runBlocking` or holding a monitor across suspension points.
     */
    suspend fun nextAsync(thread: String?, by: BoardActor, seat: String? = null, take: Boolean = false,
        item: String? = null, profile: (String) -> PlanProfile): PlanNext = callAsync(take) { call, activeGraph ->
        val deadlineNanos = System.nanoTime() + AgentSourceScope.WaitNanos
        require(item == null || thread != null && PlanRules.Key.matches(item)) { "Choosing an item requires a plan thread and a valid item key" }
        val actor = resolvedActor(by)
        require(!take || actor.kind == BoardActorKind.Agent && actor.agent != null) { "Taking work requires a canonical agent identity" }
        val resolved = HashMap<String, List<String>>()
        suspend fun resolveMissing() {
            val missing = access { scopeRefs(thread, by, seat, item, profile).filterNot(resolved::containsKey) }
            if (missing.isNotEmpty()) {
                val found = if (deliveringNotification) cachedRefs(missing) else resolveRefs(missing, deadlineNanos)
                missing.forEach { resolved[it] = found[it] ?: AgentSourceScope.local(it) }
            }
        }
        repeat(2) {
            resolveMissing()
            val candidateResult = access {
                if (scopeRefs(thread, by, seat, item, profile).any { it !in resolved }) null
                else selectNextCandidate(thread, by, seat, take, item, profile, resolved)
            }
            if (candidateResult != null) return@callAsync takeNextAsync(candidateResult, seat, take, actor, call, activeGraph)
        }
        resolveMissing()
        val candidateResult = access { selectNextCandidate(thread, by, seat, take, item, profile, resolved) }
        takeNextAsync(candidateResult, seat, take, actor, call, activeGraph)
    }

    private sealed interface NextSelection {
        data class Done(val result: PlanNext) : NextSelection
        data class Take(val candidate: PlanCandidate, val planRevision: Long) : NextSelection
    }

    private fun selectNextCandidate(thread: String?, by: BoardActor, seat: String?, take: Boolean,
        item: String?, profile: (String) -> PlanProfile, resolved: Map<String, List<String>>): NextSelection {
        val actor = resolvedActor(by)
        require(item == null || thread != null && PlanRules.Key.matches(item)) { "Choosing an item requires a plan thread and a valid item key" }
        expireIfDue()
        require(!take || actor.kind == BoardActorKind.Agent && actor.agent != null) { "Taking work requires a canonical agent identity" }
        val stable = preemptionReads.get() != null && plans.values.none { plan -> plan.items.any { it.lease != null } }
        val every = if (stable) plans.values.sortedBy { it.thread }.map(::identified) else plans.keys.sorted().mapNotNull(::plan)
        val all = if (thread == null) every else listOf(read(thread).plan)
        if (item != null) require(all.single().item(item) != null) { "$item is not on $thread" }
        val requestedSeat = if (seat != null && thread != null) {
            requireNotNull(all.single().seat(seat)?.takeIf { it.heldBy(actor) }) { "$seat is not held by this agent" }
        } else null
        if (take) {
            val holding = every.firstNotNullOfOrNull { plan -> plan.leaves().firstOrNull {
                it.status == PlanStatus.Doing && it.lease?.by?.same(actor) == true
            }?.let { plan to it } }
            val held = holding?.let { (plan, leaf) -> PlanAnalysis.ranked(plan).firstOrNull { it.item.id == leaf.id } }
            if (held != null) {
                val reason = "This agent already holds ${held.thread}#${held.item.id}"
                if (item != null) {
                    val sameItem = held.thread == thread && held.item.id == item
                    val insideSeat = requestedSeat == null || requestedSeat.items.any { item in all.single().under(it) }
                    if (!sameItem || !insideSeat) return NextSelection.Done(PlanNext(reason = reason))
                    if (!PlanSchedule.unblocked(all.single(), held.item)) return NextSelection.Done(PlanNext(reason = "$item is leased to you but its dependencies are not complete"))
                }
                return NextSelection.Done(PlanNext(held, reason))
            }
        }
        fun footprint(plan: WorkPlan, item: PlanItem): List<String> = AgentSourceScope.footprint(plan, item, resolved)
        val busy = OccupiedSources()
        val currentProjection = projection()
        every.forEach { plan ->
            currentProjection.workingLeaves(plan).filter { it.holder?.same(actor) != true }.forEach { leaf ->
                busy.add(footprint(plan, leaf), AgentSourceScope.refs(plan, leaf).any { !it.startsWith("file:") && resolved[it].isNullOrEmpty() })
            }
        }
        val byThread = all.associateBy { it.thread }
        val candidates = eligible(all, actor, seat, item, profile).filter { candidate ->
            !busy.conflicts(footprint(byThread.getValue(candidate.thread), candidate.item))
        }
        val candidate = candidates.minWithOrNull(compareByDescending<PlanCandidate> { it.priority }.thenByDescending { it.unblocks }.thenBy { it.age })
        if (!take || candidate == null) {
            return NextSelection.Done(PlanNext(candidate, if (candidate == null) "No ready item matches this agent, its seat, profile and free files" else ""))
        }
        return NextSelection.Take(candidate, read(candidate.thread).plan.revision)
    }

    private suspend fun takeNextAsync(
        selection: NextSelection,
        seat: String?,
        take: Boolean,
        actor: BoardActor,
        call: StoreCall,
        activeGraph: WorkspaceGraph,
    ): PlanNext = when (selection) {
        is NextSelection.Done -> selection.result
        is NextSelection.Take -> {
            val candidate = selection.candidate
            val now = clock()
            val patch = PlanPatch(base = selection.planRevision, seat = seat,
                ops = listOf(PlanOp.Status(candidate.item.id, PlanStatus.Doing, reason = "")))
            var wrote = false
            var before: WorkPlan? = null
            val applied = activeGraph.editInTransaction { engine ->
                wrote = false
                before = WorkspacePlanSnapshot(snapshot).plan(candidate.thread)?.let(::identified)
                val current = before ?: error("${candidate.thread} has no plan")
                PlanCommands.writePlan(engine, current, patch, actor, now, create = false) { next ->
                    wrote = true
                    checked(next, before)
                }
            }
            if (wrote) synchronized(this) { published(applied.plan, before, actor, call) }
            val result = applied.copy(plan = identified(applied.plan))
            if (result.refused.isNotEmpty()) PlanNext(reason = result.refused.joinToString { it.reason })
            else {
                val selected = requireNotNull(result.plan.item(candidate.item.id))
                if (selected.status != PlanStatus.Doing || selected.lease?.by?.same(actor) != true) {
                    PlanNext(reason = "The offer for ${selected.id} is waiting for the creditor's award")
                } else {
                    PlanNext(candidate.copy(revision = result.plan.revision, item = selected))
                }
            }
        }
    }

    fun next(thread: String?, by: BoardActor, seat: String? = null, take: Boolean = false,
        item: String? = null, profile: (String) -> PlanProfile): PlanNext = call(take) {
        val deadlineNanos = System.nanoTime() + AgentSourceScope.WaitNanos
        require(item == null || thread != null && PlanRules.Key.matches(item)) { "Choosing an item requires a plan thread and a valid item key" }
        val actor = resolvedActor(by)
        require(!take || actor.kind == BoardActorKind.Agent && actor.agent != null) { "Taking work requires a canonical agent identity" }
        val resolved = HashMap<String, List<String>>()
        fun resolveMissing() {
            val missing = access { scopeRefs(thread, by, seat, item, profile).filterNot(resolved::containsKey) }
            if (missing.isNotEmpty()) {
                val found = if (deliveringNotification) cachedRefs(missing) else runBlocking { resolveRefs(missing, deadlineNanos) }
                missing.forEach { resolved[it] = found[it] ?: AgentSourceScope.local(it) }
            }
        }
        repeat(2) {
            resolveMissing()
            val answer = access(take) {
                if (scopeRefs(thread, by, seat, item, profile).any { it !in resolved }) null
                else nextResolved(thread, by, seat, take, item, profile, resolved)
            }
            if (answer != null) return@call answer
        }
        resolveMissing()
        nextResolved(thread, by, seat, take, item, profile, resolved)
    }

    private fun scopeRefs(thread: String?, by: BoardActor, seat: String?, item: String?, profile: (String) -> PlanProfile): List<String> {
        expireIfDue()
        val every = plans.values.sortedBy { it.thread }.map(::identified)
        val all = if (thread == null) every else listOf(requireNotNull(every.find { it.thread == thread }) { "$thread has no plan yet; its agent draws one with plan.write" })
        val current = projection()
        val busy = every.flatMap { plan -> current.workingLeaves(plan).map { plan to it } }
        val byThread = all.associateBy { it.thread }
        val ready = eligible(all, resolvedActor(by), seat, item, profile).map { candidate -> byThread.getValue(candidate.thread) to candidate.item }
        return (busy + ready).flatMap { (plan, item) -> AgentSourceScope.refs(plan, item) }.distinct()
    }

    private fun nextResolved(thread: String?, by: BoardActor, seat: String?, take: Boolean,
        item: String?, profile: (String) -> PlanProfile, resolved: Map<String, List<String>>): PlanNext = access(take) {
        when (val selection = selectNextCandidate(thread, by, seat, take, item, profile, resolved)) {
            is NextSelection.Done -> selection.result
            is NextSelection.Take -> {
                val actor = resolvedActor(by)
                val candidate = selection.candidate
                val current = read(candidate.thread).plan
                val now = clock()
                val applied = edit(current, current, PlanPatch(base = current.revision, seat = seat,
                    ops = listOf(PlanOp.Status(candidate.item.id, PlanStatus.Doing, reason = ""))), actor, now)
                if (applied.refused.isNotEmpty()) return@access PlanNext(reason = applied.refused.joinToString { it.reason })
                val selected = requireNotNull(applied.plan.item(candidate.item.id))
                if (selected.status != PlanStatus.Doing || selected.lease?.by?.same(actor) != true) {
                    return@access PlanNext(reason = "The offer for ${selected.id} is waiting for the creditor's award")
                }
                PlanNext(candidate.copy(revision = applied.plan.revision, item = selected))
            }
        }
    }

    private fun eligible(all: List<WorkPlan>, actor: BoardActor, seat: String?, item: String?, profile: (String) -> PlanProfile): List<PlanCandidate> {
        val seated = all.any { plan -> plan.seats.any { it.heldBy(actor) } }
        return all.flatMap { plan ->
            val mine = plan.seats.filter { it.heldBy(actor) && (seat == null || it.id == seat) }
            if ((seated || seat != null) && mine.isEmpty()) return@flatMap emptyList()
            val covered = mine.flatMapTo(HashSet()) { it.items.flatMap(plan::under) }
            ready(plan).filter { candidate ->
                if (item != null && candidate.item.id != item) return@filter false
                val item = candidate.item
                val owner = generateSequence(item) { it.parent?.let(plan::item) }.mapNotNull { it.seat?.let(plan::seat) }.firstOrNull()
                val chosen = (owner?.takeIf { it.heldBy(actor) }?.profile ?: actor.profile)?.let(profile)
                (actor.kind == BoardActorKind.Person || item.kind != PlanKind.Decision) &&
                    (owner == null || owner.heldBy(actor)) && (mine.isEmpty() || item.id in covered) &&
                    (chosen == null || (chosen.planKinds.isEmpty() || item.kind in chosen.planKinds) &&
                        (chosen.planRefs.isEmpty() || chosen.planRefs.any { wanted -> item.refs.any { it == wanted || it.startsWith("$wanted/") } }))
            }
        }
    }

    private fun ready(plan: WorkPlan): List<PlanCandidate> {
        val cache = preemptionReads.get()?.ready ?: return PlanAnalysis.ready(plan)
        return cache[plan.thread]?.takeIf { it.first === plan }?.second
            ?: PlanAnalysis.ready(plan).also { cache[plan.thread] = plan to it }
    }

    private class OccupiedSources {
        private val files = TreeSet<String>()
        private val other = HashSet<String>()
        private var unresolved = false

        fun add(refs: List<String>, missing: Boolean) {
            unresolved = unresolved || missing
            refs.forEach { ref ->
                when {
                    ref.startsWith("file:") -> files.add(ref.removePrefix("file:").removeSuffix("/"))
                    ref == "file" || ref.substringBefore(':') in setOf("module", "symbol") -> other.add(ref)
                }
            }
        }

        fun conflicts(refs: List<String>): Boolean = unresolved && refs.isNotEmpty() || refs.any { ref ->
            if (!ref.startsWith("file:")) ref in other else {
                val path = ref.removePrefix("file:").removeSuffix("/")
                val prefix = "$path/"
                path in files || files.ceiling(prefix)?.startsWith(prefix) == true ||
                    path.indices.any { path[it] == '/' && path.substring(0, it) in files }
            }
        }
    }

    private fun expire() {
        val now = clock()
        try {
            requeue("Lease expired after quiet activity", now) { item -> item.lease?.let { it.expiresAt <= now } == true }
        } finally {
            scheduleExpiry()
        }
    }

    fun release(agent: String, note: String): List<String> = access(true) {
        requeue(note) { it.holder?.let(PlanIdentity::agent) == agent || it.holder?.session == agent }
    }

    private fun requeue(note: String, expiredAt: Long? = null, pick: (PlanItem) -> Boolean): List<String> {
        val now = expiredAt ?: clock()
        val scheduler = BoardActor(BoardActorKind.Person, "Scheduler")
        val current = projection()
        return current.plans.values.flatMap { initial ->
            var plan = initial
            initial.items.filter { it.status == PlanStatus.Doing && pick(it) && !current.reviewing(initial.thread, it.id) }
                .chunked(PlanRules.MaxOps).flatMap { batch ->
                val reason = ("$note: " + batch.joinToString { it.id }).take(900)
                val expired = batch.mapNotNull { item ->
                    when {
                        expiredAt != null -> item.id to requireNotNull(item.lease).expiresAt
                        item.lease != null -> item.id to now
                        else -> null
                    }
                }.toMap()
                val applied = edit(plan, plan, PlanPatch(ops = batch.map { PlanOp.Status(it.id, PlanStatus.Todo, reason = reason) }, message = reason),
                    scheduler, now, expired, expiring = expiredAt != null)
                plan = applied.plan
                batch.filter { plan.item(it.id)?.status == PlanStatus.Todo }.map { "${initial.thread}#${it.id}" }
            }
        }
    }

    fun attach(thread: String, seat: (WorkPlan) -> PlanSeat): Pair<WorkPlan, PlanSeat> = attachAdmitted(thread, seat) { _, _ -> null }

    @InternalWorkGraphApi fun attachAdmitted(thread: String, seat: (WorkPlan) -> PlanSeat,
        admit: (WorkPlan, PlanSeat) -> String?): Pair<WorkPlan, PlanSeat> = access(true) {
        val plan = plans[thread] ?: error("$thread has no plan to attach an agent to.")
        val made = seat(plan)
        val proposed = PlanRules.attach(plan, made, clock())
        val admitted = made.copy(run = admit(proposed, made) ?: made.run)
        val next = proposed.copy(seats = proposed.seats.map { if (it.id == admitted.id) admitted else it })
        save(next, plan, admitted.by)
        next to admitted
    }

    fun bind(thread: String, seat: String, run: String): WorkPlan = access(true) {
        val plan = plans[thread] ?: error("$thread has no plan")
        requireNotNull(plan.seat(seat)) { "$seat is not an active seat on this plan" }
        plan.copy(seats = plan.seats.map { if (it.id == seat) it.copy(run = run) else it }).also { save(it, plan, null) }
    }

    fun archive(thread: String, by: BoardActor): List<String> = access(true) {
        val writer = identity(by)
        val current = plan(thread) ?: error("$thread has no plan")
        require(writer.kind == BoardActorKind.Person || writer.session == thread || thread.startsWith(BoardRefs.Hangar)) {
            "Only the thread's agent or a person archives closed items on $thread"
        }
        val parents = current.items.mapNotNullTo(HashSet()) { it.parent }
        val closed = setOf(PlanStatus.Done, PlanStatus.Dropped)
        val archivable = current.items.filter { item ->
            item.id !in parents && item.kind != PlanKind.Component && item.status in closed &&
                current.items.none { other -> item.id in other.after && other.status !in closed }
        }
        if (archivable.isEmpty()) return@access emptyList()
        val existing = PlanData.document(graph.snapshot(), thread)?.third?.archive
        val archivedIds = archivable.mapTo(HashSet()) { it.id }
        val now = clock()
        val mergedArchive = (existing ?: current.copy(items = emptyList(), changes = emptyList())).let { base ->
            val kept = base.items.filterNot { it.id in archivedIds } + archivable
            base.copy(items = kept, revision = current.revision + 1, updatedAt = now)
        }
        val revision = current.revision + 1
        val summary = "Archived ${archivable.size} closed ${if (archivable.size == 1) "item" else "items"}: ${archivable.take(10).joinToString { it.id }}"
        val next = current.copy(
            items = current.items.filterNot { it.id in archivedIds }.map { item ->
                item.copy(after = item.after - archivedIds, relations = item.relations.filterNot { it.to in archivedIds })
            },
            revision = revision,
            updatedAt = now,
            changes = (current.changes + PlanChange(revision, now, writer, listOf(summary))).takeLast(PlanRules.MaxChanges),
        )
        save(next, current, writer, mergedArchive)
        archivable.map { it.id }
    }

    private fun logged(next: WorkPlan, previous: WorkPlan?): WorkPlan {
        val now = clock()
        val before = previous?.items.orEmpty().associateBy { it.id }
        return next.copy(items = next.items.map { item ->
            val old = before[item.id]
            val logs = old?.workLogs.orEmpty().toMutableList()
            fun record(lease: PlanLease, end: Long) {
                val session = lease.by.session ?: return
                val span = PlanWorkLog(session, lease.takenAt, end)
                logs.removeAll { it.session == session && it.startedAt == lease.takenAt }
                if (end > lease.takenAt) logs += span
            }
            old?.lease?.let { lease ->
                val same = item.lease?.let { it.takenAt == lease.takenAt && it.by.session == lease.by.session } == true
                record(lease, if (same) lease.expiresAt else minOf(now, lease.expiresAt))
            }
            item.lease?.let { record(it, it.expiresAt) }
            item.copy(workLogs = logs.sortedBy { it.startedAt }.takeLast(32))
        })
    }

    private fun edit(initial: WorkPlan, previous: WorkPlan?, patch: PlanPatch, by: BoardActor, now: Long,
        expired: Map<String, Long> = emptyMap(), expiring: Boolean = false): PlanApplied {
        var wrote = false
        var before = previous
        val applied = runBlocking {
            graph.editInTransaction { engine ->
                wrote = false
                before = WorkspacePlanSnapshot(snapshot).plan(initial.thread)?.let(::identified)
                val current = before ?: initial
                val due = if (expired.isEmpty()) expired else expired.filterKeys { id ->
                    val claim = current.item(id)?.lease
                    val selected = previous?.item(id)?.lease
                    claim != null && selected != null && claim.takenAt == selected.takenAt && claim.by == resolvedActor(selected.by) &&
                        (!expiring || claim.expiresAt <= now)
                }
                val requested = if (due.size == expired.size) patch else patch.copy(ops = patch.ops.filter { op ->
                    val id = (op as PlanOp.Status).item
                    id !in expired || id in due
                })
                PlanCommands.writePlan(engine, current, requested, by, now, create = before == null, expired = due) { next ->
                    wrote = true
                    checked(next, before)
                }
            }
        }
        if (wrote) published(applied.plan, before, by)
        return applied.copy(plan = identified(applied.plan))
    }

    private fun save(next: WorkPlan, previous: WorkPlan, by: BoardActor?, archive: WorkPlan? = null): WorkPlan {
        val stored = checked(next, previous)
        val saved = runBlocking {
            graph.editInTransaction { engine ->
                require(WorkspacePlanSnapshot(snapshot).plan(previous.thread)?.revision == previous.revision) {
                    "The plan changed; read it again"
                }
                val commands = PlanCommands(engine, previous, by ?: previous.createdBy, clock())
                commands.operation(previous.items, stored.items, null)
                commands.write(stored, null, archive)
            }
        }
        published(saved, previous, by)
        return saved
    }

    fun ensureAllPlansHaveDocuments(): Int {
        if (synchronized(lifecycle) { closed }) return 0
        return access(true) {
            if (synchronized(lifecycle) { closed }) return@access 0
            val now = clock()
            val missing = plans.values.filter { it.documentPath == null && it.documentText.isNullOrBlank() }
            var updated = 0
            for (plan in missing) {
                if (synchronized(lifecycle) { closed }) break
                val seeded = ensurePlanDocument(plan, now)
                if (seeded !== plan) {
                    runCatching { save(seeded, plan, null) }.onSuccess { updated++ }
                }
            }
            updated
        }
    }

    private fun ensurePlanDocument(next: WorkPlan, now: Long = next.updatedAt): WorkPlan {
        if (next.documentPath != null || !next.documentText.isNullOrBlank()) return next
        val overview = PlanDocumentProvenance.starterOverview(next)
        val seedActor = BoardActor(BoardActorKind.Schedule, PlanDocumentProvenance.AutoSeedAuthorName)
        val provenance = PlanDocumentProvenance.reconcile(
            previousText = null,
            nextText = overview,
            previousAuthors = next.documentSections,
            previousAmendments = next.documentAmendments,
            by = seedActor,
            revision = next.revision,
            now = now,
            message = null,
        )
        return next.copy(
            documentText = overview,
            documentSections = provenance.sections,
        )
    }

    private fun checked(next: WorkPlan, previous: WorkPlan?): WorkPlan {
        val withDocument = ensurePlanDocument(next)
        val stored = stored(logged(withDocument, previous))
        val text = ConductorJson.encodeToString(WorkPlan.serializer(), stored)
        require(text.length <= MaxChars) { "This plan has reached its ${MaxChars / (1024 * 1024)} MB limit" }
        return stored
    }

    private fun published(stored: WorkPlan, previous: WorkPlan?, by: BoardActor?, activeCall: StoreCall? = caller.get()) {
        changed.value += 1
        scheduleExpiry()
        if (by != null) {
            val call = requireNotNull(activeCall)
            call.notifications++
            notifications.addLast(Notification(stored, previous, by, call))
        }
    }

    private fun stored(plan: WorkPlan): WorkPlan {
        val compact = HashMap<BoardActor, BoardActor>()
        fun bare(actor: BoardActor): BoardActor = compact.getOrPut(actor) {
            shortForm(actor).takeIf { it != actor && identity(it) == identity(actor) } ?: actor
        }
        val written = plans[plan.thread]?.changes.orEmpty().associateBy { it.revision to it.summary }
        return plan.copy(
            items = plan.items.map { item -> item.copy(by = item.by?.let(::bare), lease = item.lease?.let { it.copy(by = bare(it.by)) }) },
            changes = plan.changes.map { change -> written[change.revision to change.summary] ?: change.copy(by = PlanIdentity.history(change.by)) },
        )
    }

    private fun notify(plan: WorkPlan, previous: WorkPlan?, by: BoardActor) {
        messages?.let { it(plan, previous, by); return }
        val inbox = inbox ?: return
        val fresh = plan.changes.filter { it.revision > (previous?.revision ?: 0) && it.by.same(by) }
        if (fresh.isEmpty()) return
        val writers = listOfNotNull(by.session, agentSession(by.agent), plan.thread.takeIf { by.kind == BoardActorKind.Agent })
        val readers = (listOf(plan.thread) + plan.seats.flatMap { listOfNotNull(it.session, agentSession(it.agent)) } +
            plan.changes.flatMap { listOfNotNull(it.by.session, agentSession(it.by.agent)) })
            .filter { it !in writers &&
                (it.startsWith(BoardRefs.Hangar) || it.startsWith(BoardRefs.Claude) || it.startsWith(BoardRefs.Codex) || it.startsWith(BoardRefs.Antigravity)) }
            .distinct()
        val lines = fresh.joinToString("") { change -> "- r${change.revision} · ${change.by.name}: ${change.summary.joinToString("; ")}\n" }
        readers.forEach { reader ->
            inbox.write(reader, lines, opening = "Your Reaktor plan “${plan.title}” changed. Read {operation: \"plan.read\", arguments: {thread: \"${plan.thread}\", " +
                "since: ${(previous?.revision ?: 0)}}} and follow the changes before you go on:\n")
        }
    }

    companion object {
        const val MaxChars = 8 * 1024 * 1024
        private val DeclarationDigest = Regex("[0-9a-f]{64}")
    }

    private fun agentSession(agent: String?): String? {
        val session = agent?.removePrefix("agent:") ?: return null
        return session.takeIf { "agent:$it" == agent && BoardRefs.pattern.matches(it) }
    }
}
