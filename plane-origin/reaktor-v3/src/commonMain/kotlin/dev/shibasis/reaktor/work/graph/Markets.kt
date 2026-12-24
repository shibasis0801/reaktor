package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.canonical
import dev.shibasis.reaktor.work.graph.resources.Escrow
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

const val MINUTE = 60_000L
const val HOUR = 60 * MINUTE
const val DAY = 24 * HOUR
const val WEEK = 7 * DAY

enum class Trigger { ANTECEDENT, EVIDENCE, SESSION, OFFER, DECISION, REGRESSION }

enum class RegionPolicy { EXCLUSIVE, SHARED, GUARD_ONLY }

enum class DecisionKind { AUTHORITY, QUORUM, VETO }

data class Mode(val name: String, val trigger: Trigger, val region: RegionPolicy, val decision: DecisionKind, val cadence: Long) {
    fun shape(terms: Terms): Terms = when (region) {
        RegionPolicy.EXCLUSIVE -> terms.copy(merge = MergeLaw.EXCLUSIVE)
        RegionPolicy.SHARED -> terms.copy(merge = MergeLaw.COMMUTATIVE)
        RegionPolicy.GUARD_ONLY -> terms.copy(lease = emptySet())
    }.copy(heartbeat = cadence)

    fun rule(deciders: Set<WorkId>): DecisionRule = when (decision) {
        DecisionKind.AUTHORITY -> DecisionRule.Authority
        DecisionKind.QUORUM -> DecisionRule.Quorum(deciders, deciders.size / 2 + 1)
        DecisionKind.VETO -> DecisionRule.Veto(deciders)
    }
}

val Modes = listOf(
    Mode("Run a playbook", Trigger.ANTECEDENT, RegionPolicy.EXCLUSIVE, DecisionKind.AUTHORITY, DAY),
    Mode("Investigate", Trigger.EVIDENCE, RegionPolicy.GUARD_ONLY, DecisionKind.AUTHORITY, DAY),
    Mode("Work together live", Trigger.SESSION, RegionPolicy.SHARED, DecisionKind.AUTHORITY, 15 * MINUTE),
    Mode("Negotiate", Trigger.OFFER, RegionPolicy.EXCLUSIVE, DecisionKind.AUTHORITY, WEEK),
    Mode("Govern", Trigger.DECISION, RegionPolicy.GUARD_ONLY, DecisionKind.QUORUM, WEEK),
    Mode("Maintain", Trigger.REGRESSION, RegionPolicy.GUARD_ONLY, DecisionKind.AUTHORITY, DAY),
)

fun Party.post(terms: Terms, now: Long) = propose(terms.copy(debtor = null, creditor = actor), now)

fun Party.offer(call: WorkId, terms: Terms, now: Long) = propose(terms.copy(debtor = actor), now, respondsTo = call)

fun Party.award(offer: WorkId, considered: List<WorkId>, now: Long) = decide(offer, Stance.ADOPT, now, considered)

class Contract(val work: WorkId, val payment: WorkId, val delivered: WorkId, val paid: WorkId, val escrow: WorkId)

fun Party.contract(worker: WorkId, work: Terms, price: Long, money: WorkId, payBy: Long, now: Long): Pair<Contract, Outcome> {
    val ids = List(5) { graph.store.allocate() }
    val contract = Contract(ids[0], ids[1], ids[2], ids[3], ids[4])
    val outcome = submit(now, key = contract.work) { view ->
        val scope = view.get<Grants>(grant).over
        if (payBy <= view.now) refuse(money, "escrow needs a future deadline")
        if (actor == worker) refuse(worker, "a payment needs a distinct beneficiary")
        view.get<Actor>(worker)
        work.arbiter?.let {
            if (it == actor || it == worker) refuse(it, "an arbiter must be independent of the payment parties")
            view.get<Actor>(it)
        }
        val delivered = Proposition("${contract.work} is discharged", scope, query = QueryExpr.CommitmentState(contract.work, setOf(State.DISCHARGED)))
        val payment = Terms(
            debtor = actor,
            creditor = worker,
            consequent = contract.paid,
            antecedent = contract.delivered,
            deadline = payBy,
            creditorDecides = true,
            arbiter = work.arbiter,
        )
        Patch(
            "contract",
            mapOf(
                contract.work to Commits(work.copy(debtor = worker, creditor = actor), grant, actor, scope),
                contract.delivered to delivered,
                contract.paid to Proposition("$price paid to $worker", scope, query = QueryExpr.Const(Truth.HOLDS)),
                contract.payment to Commits(payment, grant, actor, scope),
                contract.escrow to Uses(
                    contract.payment, money, price, view.now, NEVER, grant, scope,
                    escrow = Escrow(contract.work, worker, work.arbiter),
                ),
            ),
            commitment = contract.work,
        ).asVerb()
    }
    return contract to outcome
}

data class Entry(val sequence: Int, val revision: Long, val verb: String, val actor: WorkId, val digest: String)

private fun chain(previous: String, sequence: Int, revision: Long, verb: String, actor: WorkId): String {
    val fields = buildJsonArray {
        add(previous)
        add(sequence)
        add(revision)
        add(verb)
        add(actor.slot)
    }
    return Hasher.SHA256.digest(fields.canonical("host-log"))
}

fun Snapshot.hostLog(c: WorkId): List<Entry> {
    var previous = ""
    return transitions().filter { it.commitment == c }.mapIndexed { sequence, t ->
        Entry(sequence, t.revision, t.verb, t.actor, chain(previous, sequence, t.revision, t.verb, t.actor).also { previous = it })
    }.toList()
}

fun verify(log: List<Entry>): Boolean {
    var previous = ""
    return log.withIndex().all { (index, entry) ->
        entry.sequence == index && entry.digest == chain(previous, index, entry.revision, entry.verb, entry.actor).also { previous = it }
    }
}

/** Legacy identifier for callers reading pre-canonical records. New evidence uses a SHA-256 digest. */
fun fnv(text: String): String {
    var hash = -0x340d631b7bdddcdbL
    for (byte in text.encodeToByteArray()) hash = (hash xor (byte.toLong() and 0xff)) * 0x100000001b3L
    return hash.toULong().toString(16).padStart(16, '0')
}
