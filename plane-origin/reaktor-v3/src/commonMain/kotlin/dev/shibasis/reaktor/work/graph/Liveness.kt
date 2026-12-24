@file:OptIn(ExperimentalAtomicApi::class, InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.index.DueIndex
import kotlinx.collections.immutable.persistentHashMapOf
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

class Liveness {
    private val slots = AtomicReference(persistentHashMapOf<WorkId, Long>())

    internal fun copyFrom(source: Liveness) = slots.store(source.slots.load())

    fun track(c: WorkId, now: Long) = slots.update { if (c in it) it else it.put(c, now) }

    fun untrack(c: WorkId) = slots.update { it.remove(c) }

    fun renew(c: WorkId, now: Long) = slots.update { reports ->
        val previous = reports[c]
        if (previous == null || previous >= now) reports else reports.put(c, now)
    }

    fun lastReport(c: WorkId): Long? = slots.load()[c]

    fun tracked(): Set<WorkId> = slots.load().keys

    fun rebuild(snapshot: Snapshot) {
        var rebuilt = persistentHashMapOf<WorkId, Long>()
        for ((id, entry) in snapshot.all<Commits>()) {
            if (entry.state == State.ACTIVE) rebuilt = rebuilt.put(id, snapshot.lastActivity(id) ?: 0L)
        }
        slots.store(rebuilt)
    }
}

class Reaction(val verb: String, val applies: (View, Commits) -> Boolean, val change: (Commits, Long) -> Commits)

class Reactor internal constructor(private val graph: WorkGraph, initial: WorkGraph.Schedule?) : Listener {
    constructor(graph: WorkGraph) : this(graph, null)

    private val due = DueIndex()
    private val grantsDue = DueIndex()
    init {
        if (initial == null) rebuild(graph.store.snapshot()) else restore(initial)
    }

    internal fun restore(schedule: WorkGraph.Schedule) {
        due.copyFrom(schedule.due)
        grantsDue.copyFrom(schedule.grantsDue)
    }

    internal fun capture(schedule: WorkGraph.Schedule) {
        schedule.due.copyFrom(due)
        schedule.grantsDue.copyFrom(grantsDue)
    }

    internal fun rebuild(snapshot: Snapshot) {
        due.clear()
        grantsDue.clear()
        for ((id, _) in snapshot.all<Commits>()) schedule(snapshot, id, graph.store.observedTime)
        val now = graph.store.observedTime
        for ((id, grant) in snapshot.all<Grants>()) {
            if (grant.expiry > now || pendingExpiry(snapshot, id)) scheduleGrant(id, grant)
        }
    }

    // A checkpoint taken after a grant timer fired must not wake for the same expiry again.
    private fun pendingExpiry(snapshot: Snapshot, grant: WorkId): Boolean {
        val pending = ArrayDeque(listOf(grant))
        val seen = HashSet<WorkId>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!seen.add(id)) continue
            for (candidate in snapshot.incident(id)) {
                when (val item = snapshot[candidate]) {
                    is Grants -> if (item.parent == id && !item.revoked) pending.addLast(candidate)
                    is Commits -> if (item.authority == id && item.state in LIVE && !item.atRisk) return true
                    else -> Unit
                }
            }
        }
        return false
    }

    private val Commits.maintaining get() = state == State.ACTIVE && terms.temporal == Temporal.MAINTAIN

    private val reactions = listOf(
        Reaction("activate", { view, x ->
            x.state == State.CONDITIONAL && !view.commitmentExpired(x, view.now) &&
                x.terms.antecedent?.let(view::holds) == true
        }) { x, now -> x.activate(now) },
        Reaction("discharge", { view, x ->
            x.state == State.ACTIVE && x.terms.temporal == Temporal.ACHIEVE && !x.expired(view.now) &&
                (!x.terms.creditorDecides && x.acceptedAt == null ||
                    x.acceptedAt != null && x.terms.followUp?.let(view::holds) == true) &&
                view.accepted(x.terms) == Truth.HOLDS
        }) { x, now -> x.close(State.DISCHARGED, now) },
        Reaction("violate", { view, x ->
            x.maintaining && (view.now > x.cureEnds ||
                x.terms.curePeriod == 0L && view.accepted(x.terms) == Truth.FAILS)
        }) { x, now ->
            val reason = if (x.cureSince == null) "invariant observed false" else "cure period elapsed"
            x.close(State.VIOLATED, now, reason).escalate(reason, now, setOf(x.creditor))
        },
        Reaction("cure", { view, x ->
            x.maintaining && x.terms.curePeriod > 0 && x.cureSince == null &&
                view.accepted(x.terms) == Truth.FAILS
        }) { x, now ->
            val curing = x.copy(cureSince = now, atRisk = true)
            if (x.escalation == null || x.escalation.witness == "invariant is unknown") {
                curing.escalate("invariant needs cure", now, setOf(x.creditor))
            } else {
                curing
            }
        },
        Reaction("cured", { view, x ->
            x.maintaining && x.cureSince != null && view.now <= x.cureEnds && view.accepted(x.terms) == Truth.HOLDS
        }) { x, _ ->
            val alert = x.escalation?.takeUnless { it.witness == "invariant needs cure" }
            x.copy(cureSince = null, atRisk = alert != null, escalation = alert)
        },
    )

    private val lapsed = Reaction("lapse", { _, x ->
        x.state == State.ACTIVE && !x.atRisk && !x.inReview
    }) { x, _ -> x.copy(atRisk = true) }

    private val horizon = Reaction("horizon", { view, x ->
        x.state == State.ACTIVE && x.terms.temporal == Temporal.MAINTAIN && x.terms.deadline != NEVER &&
            view.now >= x.terms.deadline && view.accepted(x.terms) == Truth.HOLDS
    }) { x, now -> x.close(State.DISCHARGED, now) }

    private val uncertain = Reaction("uncertain", { view, x ->
        x.state == State.ACTIVE && x.terms.temporal == Temporal.MAINTAIN &&
            (!x.atRisk || x.escalation == null) && view.accepted(x.terms) == Truth.UNKNOWN
    }) { x, now ->
        val alert = x.escalation ?: Escalation(setOf(x.creditor), "invariant is unknown", now)
        x.copy(atRisk = true, escalation = alert)
    }

    private val recovered = Reaction("confirmed", { view, x ->
        x.state == State.ACTIVE && x.terms.temporal == Temporal.MAINTAIN &&
            x.escalation?.witness == "invariant is unknown" && view.grantLive(x.authority) &&
            view.accepted(x.terms) == Truth.HOLDS
    }) { x, _ -> x.copy(atRisk = false, escalation = null) }

    private val expired = listOf(
        Reaction("decline", { view, x -> x.state == State.PROPOSED && x.expired(view.now) }) { x, now ->
            x.close(State.DECLINED, now, "proposal expired")
        },
        Reaction("fail", { view, x -> x.state == State.CONDITIONAL && view.commitmentExpired(x, view.now) }) { x, now ->
            x.close(State.VIOLATED, now, "deadline passed while blocked")
                .escalate("deadline passed while blocked", now, setOf(x.creditor))
        },
    )

    private val commitReactions = expired + reactions + listOf(horizon, uncertain, recovered)

    private val timers = expired + listOf(
        Reaction("deem", { view, x ->
            x.inReview && x.terms.deemedAccepted && view.now > x.reviewEnds &&
                (x.terms.mayDeemWithoutProof || view.accepted(x.terms) == Truth.HOLDS)
        }) { x, now ->
            x.close(State.DISCHARGED, now, "deemed accepted")
        },
        Reaction("review-lapse", { view, x ->
            x.inReview && x.escalation?.witness != "review window lapsed" && view.now > x.reviewEnds
        }) { x, now ->
            val escalated = x.escalate("review window lapsed", now, setOf(x.terms.arbiter ?: x.creditor))
            if (x.terms.commercialPolicy != null && x.disputeSince == null) {
                escalated.copy(disputeSince = now)
            } else {
                escalated
            }
        },
        Reaction("dispute-fallback", { view, x ->
            val fallback = x.terms.commercialPolicy?.fallbackArbiter
            x.state == State.ACTIVE && x.disputeSince != null && fallback != null &&
                x.escalation?.witness != "dispute escalated to fallback arbiter" && view.now > x.disputeEnds
        }) { x, now ->
            val fallback = x.terms.commercialPolicy?.fallbackArbiter ?: x.creditor
            x.escalate("dispute escalated to fallback arbiter", now, setOf(fallback))
        },
        Reaction("miss", { view, x ->
            x.state == State.ACTIVE && !x.inReview && x.disputeSince == null &&
                x.terms.temporal == Temporal.ACHIEVE && view.now > x.dueAt
        }) { x, now ->
            x.close(State.VIOLATED, now, "deadline passed").escalate("deadline passed", now, setOf(x.creditor))
        },
    ) + reactions + listOf(
        horizon, uncertain, recovered,
        Reaction("cadence", { view, x ->
            x.maintaining && x.nextCheck != NEVER && view.now >= x.nextCheck
        }) { x, now ->
            val remainder = (now - x.nextCheck) % x.terms.cadence
            x.copy(nextCheck = now.plusTime(x.terms.cadence - remainder))
        },
    )

    private fun view(snapshot: Snapshot, now: Long) = View(snapshot, now, rules = graph.store.rules)

    override fun committed(snapshot: Snapshot, commit: Committed) {
        val now = commit.at
        commit.entry.retired.forEach {
            graph.liveness.untrack(it)
            due.set(it, null)
            grantsDue.set(it, null)
        }
        commit.entry.writes.forEach { refreshWrite(snapshot, it, now) }
        for (id in commit.entry.renewed) refresh(snapshot, id, now)
        val touched = commit.touched.flatMapTo(HashSet()) { snapshot.guardsOf(it) } +
            commit.entry.writes.map { it.id }.filter { snapshot[it] is Commits } +
            commit.entry.writes.flatMap { write ->
                snapshot.incident(write.id).filter { candidate ->
                    (snapshot[candidate] as? Commits)?.terms?.linkedWork == write.id
                }
            }
        val rescheduled = commit.entry.writes.mapTo(HashSet()) { it.id }
        for (c in touched) {
            val x = snapshot[c] as? Commits ?: continue
            if (c !in rescheduled) schedule(snapshot, c, now)
            commitReactions.firstOrNull { it.applies(view(snapshot, now), x) }?.let { fire(c, it, now) }
        }
    }

    private fun refreshWrite(snapshot: Snapshot, write: Write, now: Long) {
        when (val element = write.element) {
            is Commits -> refresh(snapshot, write.id, now)

            is Grants -> {
                scheduleGrant(write.id, element)
                if (element.revoked) revoked(snapshot, write.id, element, now)
            }

            else -> Unit
        }
    }

    private fun refresh(snapshot: Snapshot, id: WorkId, now: Long) {
        val at = snapshot.lastActivity(id)
        if (at == null) {
            graph.liveness.untrack(id)
        } else {
            graph.liveness.track(id, at)
            graph.liveness.renew(id, at)
        }
        schedule(snapshot, id, now)
    }

    private fun scheduleGrant(id: WorkId, grant: Grants) =
        grantsDue.set(id, grant.expiry.takeIf { !grant.revoked && it != NEVER })

    fun tick(now: Long) {
        val store = graph.store
        val at = store.schedulerTime(now)
        processDue(at)
        val snapshot = store.snapshot()
        if (at > (snapshot.transition(snapshot.sequence)?.at ?: 0L)) {
            graph.engine.submit(at) { Patch("tick") }.requireAdmitted()
        }
    }

    private fun processDue(now: Long) {
        for (grant in grantsDue.through(now)) {
            val latest = graph.store.snapshot()
            (latest[grant] as? Grants)?.let { revoked(latest, grant, it, now) }
            grantsDue.set(grant, null)
        }
        for (c in due.through(now)) {
            val latest = graph.store.snapshot()
            val x = latest[c] as? Commits
            if (x == null) {
                due.set(c, null)
                continue
            }
            val quiet = now - (latest.lastActivity(c) ?: now)
            val rule = timers.firstOrNull { it.applies(view(latest, now), x) }
                ?: lapsed.takeIf {
                    x.terms.heartbeat != NEVER && quiet > x.terms.heartbeat &&
                        it.applies(view(latest, now), x)
                }
            rule?.let { fire(c, it, now) }
            schedule(graph.store.snapshot(), c, now)
        }
    }

    fun nextDue(now: Long): Long? = listOfNotNull(due.first(), grantsDue.first()).minOrNull()?.let { maxOf(it, now) }

    private fun schedule(snapshot: Snapshot, id: WorkId, now: Long) {
        val x = snapshot[id] as? Commits
        if (x == null || x.state !in OPEN) return due.set(id, null)
        val candidates = listOfNotNull(
            reviewDue(x, now), disputeDue(x, now), deadlineDue(snapshot, x, now), heartbeatDue(snapshot, id, x, now),
            evidenceDue(snapshot, x, now), x.nextCheck, x.cureEnds.plusTime(1),
        )
        due.set(id, candidates.filter { it != NEVER }.minOrNull())
    }

    private fun disputeDue(x: Commits, now: Long): Long? {
        val policy = x.terms.commercialPolicy ?: return null
        if (x.disputeSince == null || policy.fallbackArbiter == null) return null
        if (x.escalation?.witness == "dispute escalated to fallback arbiter") return null
        return after(x.disputeSince, policy.disputeDurationMs)
    }

    private fun evidenceDue(snapshot: Snapshot, x: Commits, now: Long): Long? {
        if (x.state != State.ACTIVE || x.terms.temporal != Temporal.MAINTAIN) return null
        val assessment = view(snapshot, now)
        val verdict = assessment.accepted(x.terms)
        if (verdict == Truth.UNKNOWN && !x.atRisk) return now
        return assessment.nextEvidenceExpiry.takeIf { it > now }
    }

    private fun reviewDue(x: Commits, now: Long): Long? =
        if (x.inReview && x.escalation?.witness != "review window lapsed") {
            after(x.reviewSince ?: now, x.terms.reviewWindow)
        } else {
            null
        }

    private fun deadlineDue(snapshot: Snapshot, x: Commits, now: Long): Long? {
        val terms = x.terms
        if (x.inReview || x.disputeSince != null || x.dueAt == NEVER) return null
        if (view(snapshot, now).paymentClockProtected(x)) return null
        if (!x.maintaining) return after(x.dueAt, 0)
        return terms.deadline.takeIf { now < it || !x.atRisk || view(snapshot, now).accepted(terms) == Truth.HOLDS }
    }

    private fun heartbeatDue(snapshot: Snapshot, id: WorkId, x: Commits, now: Long): Long? {
        if (x.state != State.ACTIVE || x.inReview || x.terms.heartbeat == NEVER || x.atRisk) return null
        return after(snapshot.lastActivity(id) ?: now, x.terms.heartbeat)
    }

    private fun after(start: Long, span: Long): Long = start.plusTime(span).plusTime(1)

    private fun revoked(snapshot: Snapshot, grant: WorkId, granted: Grants, now: Long) {
        val rule = Reaction("revoked", { view, x ->
            !view.grantLive(x.authority) && x.state in LIVE && !x.atRisk
        }) { x, at ->
            x.copy(atRisk = true).escalate("grant $grant was revoked", at, setOf(granted.grantor, x.creditor))
        }
        val pending = ArrayDeque(listOf(grant))
        val seen = HashSet<WorkId>()
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!seen.add(id)) continue
            cascade(snapshot, id, pending, rule, now)
        }
    }

    private fun cascade(snapshot: Snapshot, parent: WorkId, pending: ArrayDeque<WorkId>, rule: Reaction, now: Long) {
        for (related in snapshot.incident(parent)) {
            val latest = graph.store.snapshot()
            when (val element = latest[related]) {
                is Grants -> if (element.parent == parent) pending.addLast(related)
                is Commits -> if (rule.applies(view(latest, now), element)) fire(related, rule, now)
                else -> Unit
            }
        }
    }

    private fun fire(c: WorkId, rule: Reaction, now: Long) = graph.engine.submit(now) { view ->
        val x = view.get<Commits>(c)
        if (!rule.applies(view, x)) refuse(c, "${rule.verb} no longer applies to $c")
        val result = rule.change(x, view.now)
        val changed = when {
            result.state == State.DISCHARGED && x.terms.followUp != null -> view.accept(x, result.reason)
            rule.verb == "cured" && !view.grantLive(x.authority) -> result.copy(atRisk = true)
            else -> result
        }
        val next = if (x.state == State.CONDITIONAL && changed.state == State.VIOLATED) {
            val blocker = x.terms.antecedent?.let { guard ->
                view.snapshot.evaluate(guard, view.now, rules = view.rules).reads.predicates().map { it.id }
                    .firstOrNull { (view.read(it) as? Commits)?.state?.let { state -> state != State.DISCHARGED } == true }
            }
            changed.copy(blockedAtExpiry = blocker)
        } else {
            changed
        }
        Patch(rule.verb, mapOf(c to next), commitment = c, exempt = setOf(c)).asVerb()
    }
}
