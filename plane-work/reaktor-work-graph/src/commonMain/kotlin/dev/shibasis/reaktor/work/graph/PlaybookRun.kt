@file:OptIn(InternalV3Api::class)

package dev.shibasis.reaktor.work.graph

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookStepBinding")
internal data class PlaybookStepBinding(
    val commitment: WorkId,
    val evidence: WorkId,
    val signals: Map<String, WorkId>,
    val inherited: Boolean = false,
    val observation: WorkId? = null,
)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookActorBinding")
internal data class PlaybookActorBinding(val actor: WorkId, val grant: WorkId)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookDelegation")
internal data class PlaybookDelegation(val commitment: WorkId, val evidence: WorkId)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.PlaybookCheckpoint")
@ConsistentCopyVisibility
data class PlaybookCheckpoint internal constructor(
    val template: Playbook,
    val scope: WorkId,
    val parameters: Map<String, JsonElement>,
    val snapshot: SnapshotImage,
    internal val actors: Map<String, PlaybookActorBinding>,
    internal val bindings: Map<String, PlaybookStepBinding>,
    internal val resources: Map<String, WorkId>,
    internal val delegations: Map<String, PlaybookDelegation>,
)

class PlaybookRun private constructor(
    val graph: WorkGraph,
    definition: Playbook,
    val scope: WorkId,
    val parameters: Map<String, JsonElement>,
    private val actors: Map<String, PlaybookActorBinding>,
    private val bindings: MutableMap<String, PlaybookStepBinding>,
    private val resources: Map<String, WorkId>,
    private val delegations: Map<String, PlaybookDelegation>,
) {
    var template: Playbook = definition
        private set
    private val byKey = template.steps.associateBy(PlaybookStep::key).toMutableMap()
    private val executions = byKey.mapValues { Mutex() }.toMutableMap()
    private val settlements = Mutex()

    fun party(role: String): Party = actors.getValue(role).let { graph.party(it.actor, it.grant) }

    fun commitment(step: String): WorkId = bindings.getValue(step).commitment

    fun snapshot(): Snapshot = graph.store.snapshot()

    fun state(step: String, at: Snapshot = snapshot()): Commits = at[commitment(step)] as Commits

    fun checkpoint(at: Snapshot = snapshot()): PlaybookCheckpoint {
        require(
            at[scope] is Scope && bindings.values.all {
                at[it.commitment] is Commits
            }
        ) { "Snapshot predates the playbook" }
        return PlaybookCheckpoint(template, scope, parameters, at.image(), actors, bindings.toMap(), resources, delegations)
    }

    fun receipt(step: String, at: Snapshot = snapshot()): PlaybookReceipt? =
        executionEvidence(step, at)?.let { (_, record) -> Json.decodeFromString<PlaybookReceipt>(record.content) }

    private fun executionEvidence(step: String, at: Snapshot): Pair<WorkId, Record>? {
        val binding = bindings.getValue(step)
        val work = at[binding.commitment] as? Commits ?: return null
        val created = at.createdAt(binding.commitment) ?: return null
        val view = View(at, at.transition(at.sequence)?.at ?: return null)
        val report = at.incident(binding.evidence).mapNotNull { id ->
            val proof = at[id] as? Attests ?: return@mapNotNull null
            if (proof.proposition != binding.evidence || proof.verifier != work.debtor ||
                proof.scope != work.scope || proof.atRevision < created || view.currentAttestation(id) == null
            ) return@mapNotNull null
            id to proof
        }.maxWithOrNull(compareBy({ it.second.atRevision }, { it.first.slot }))?.second ?: return null
        val record = at[report.evidence] as? Record ?: return null
        return report.evidence to record
    }

    fun observation(step: String, at: Snapshot = snapshot()): PlaybookReceipt? = bindings.getValue(step).observation
        ?.let { evidence(it, at) }?.let { (_, record) -> Json.decodeFromString<PlaybookReceipt>(record.content) }

    fun observe(key: String, receipt: PlaybookReceipt, observer: Party, now: Long) {
        val step = byKey.getValue(key)
        val binding = bindings.getValue(key)
        val source = party(requireNotNull(step.observer))
        require(!binding.inherited && observer.graph === graph && observer.actor == source.actor)
        require(receipt.signals.isEmpty())
        observer.transact("observe-receipt", now) {
            val record = add(Subject(Kind.RECORD, receipt.id, Files, "Subject", receipt.data, scope, receipt.modality))
            attest(
                requireNotNull(binding.observation), Json.encodeToString(PlaybookReceipt.serializer(), receipt),
                truthOf(receipt.success), about = setOf(record),
            )
        }.second.playbookAdmitted()
    }

    fun dependencies(key: String, at: Snapshot = snapshot()): List<String> {
        val query = state(key, at).terms.antecedent?.let { (at[it] as Proposition).query } ?: return emptyList()
        val names = buildMap {
            for ((step, binding) in bindings) {
                put(binding.commitment, step)
                binding.observation?.let { put(it, step) }
                binding.signals.values.forEach { put(it, step) }
            }
        }
        fun keys(expr: QueryExpr): List<String> = when (expr) {
            is QueryExpr.All -> expr.items.flatMap(::keys)
            is QueryExpr.AnyOf -> expr.items.flatMap(::keys)
            is QueryExpr.CommitmentState -> listOf(names.getValue(expr.commitment))
            is QueryExpr.Attested -> listOf(names.getValue(expr.proposition))
            else -> error("Unexpected playbook antecedent $expr")
        }
        return keys(query).distinct()
    }

    fun ready(at: Snapshot = snapshot()): List<PlaybookStep> = template.steps.filter { step ->
        !bindings.getValue(step.key).inherited &&
            state(step.key, at).let { it.state == State.ACTIVE && !it.inReview && !it.atRisk }
    }

    fun finished(at: Snapshot = snapshot()): Boolean = template.steps.all { state(it.key, at).state !in OPEN }

    suspend fun awaitReady(): List<PlaybookStep> {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val listener = graph.store.watch(bindings.values.mapTo(mutableSetOf(), PlaybookStepBinding::commitment)) {
                _,
                _
            ->
            changes.trySend(Unit)
        }
        try {
            while (true) {
                val at = snapshot()
                val ready = ready(at)
                if (ready.isNotEmpty() || finished(at)) return ready
                changes.receive()
            }
        } finally {
            graph.store.forget(listener)
            changes.close()
        }
    }

    fun extend(fragment: List<PlaybookStep>, now: Long) {
        require(finished() && fragment.isNotEmpty() && fragment.none(PlaybookStep::delegate))
        val expanded = template.copy(steps = template.steps + fragment)
        val ordered = expanded.ordered().filter { it.key !in bindings }
        installSteps(graph, scope, ordered, actors, bindings, delegations, now)
        template = expanded
        for (step in fragment) {
            byKey[step.key] = step
            executions[step.key] = Mutex()
        }
    }

    fun satisfies(need: PlaybookNeed, now: Long): Boolean {
        need.validate(byKey)
        return graph.store.view(now).evaluate(need.query(bindings)) == Truth.HOLDS
    }

    fun invocation(key: String, now: Long): PlaybookInvocation {
        val step = byKey.getValue(key)
        require(step.action !is PlaybookAction.Review && step.action !is PlaybookAction.Gate) {
            "$key requires a person's approval"
        }
        requireActive(step, now)
        val attempt = attempt(key)
        step.cycle?.let { cycle ->
            if (reservations(cycle, key) < attempt) reserveCycle(cycle, key, now).playbookAdmitted()
        }
        return PlaybookInvocation(scope, commitment(key), step, parameters, attempt)
    }

    suspend fun execute(key: String, clock: () -> Long, work: PlaybookWork): PlaybookReceipt = executions.getValue(key).withLock {
        val invocation = invocation(key, clock())
        val receipt = work.execute(invocation)
        settlements.withLock { report(key, receipt, clock()) }
        receipt
    }

    fun report(key: String, receipt: PlaybookReceipt, now: Long) {
        val step = byKey.getValue(key)
        requireActive(step, now)
        require(step.cycle == null || reservations(step.cycle, key) >= attempt(key)) {
            "$key needs a cycle reservation"
        }
        require(step.signals.containsAll(receipt.signals)) { "Unexpected signals on $key" }
        val binding = bindings.getValue(key)
        val debtor = party(step.debtor)
        val encoded = Json.encodeToString(PlaybookReceipt.serializer(), receipt)
        val cancelStep = !receipt.success && !step.creditorDecides
        debtor.transact(if (cancelStep) "cancel" else "report", now, commitment = binding.commitment) {
            val current = get<Commits>(binding.commitment)
            require(current.state == State.ACTIVE && !current.inReview && !current.atRisk)
            val realised = if (receipt.modality == Modality.REALISED) {
                add(Subject(Kind.RECORD, receipt.id, Files, "Subject", null, scope))
            } else {
                null
            }
            for ((signal, proposition) in binding.signals) {
                attest(proposition, encoded, truthOf(signal in receipt.signals))
            }
            attest(binding.evidence, encoded, truthOf(receipt.success), about = setOfNotNull(realised))
            report(binding.commitment, encoded)
            if (cancelStep) cancel(binding.commitment, receipt.id)
        }.second.playbookAdmitted()
        closeDelegations(now)
    }

    fun decide(key: String, creditor: Party, stance: Stance, now: Long, defects: List<String> = emptyList()) {
        val step = byKey.getValue(key)
        require(step.creditorDecides && state(key).inReview && !bindings.getValue(key).inherited) {
            "$key is not in review"
        }
        require(creditor.graph === graph && graph.store.view(now).actsFor(creditor.actor, party(step.creditor).actor)) {
            "Only ${step.creditor} decides $key"
        }
        require(stance == Stance.ADOPT || stance == Stance.REJECT)
        require(stance != Stance.REJECT || defects.isNotEmpty() && defects.none(String::isBlank)) {
            "A rejection needs defects"
        }
        val id = commitment(key)
        creditor.transact("decide", now, commitment = id) {
            val cited = if (stance == Stance.REJECT) {
                defects.map { defect -> add(Record(fnv(defect), creditor.actor, this.now, defect, scope)) }
            } else {
                listOf(requireNotNull(executionEvidence(key, snapshot)) { "Missing execution receipt for $key" }.first)
            }
            decide(id, stance, considered = cited)
        }.second.playbookAdmitted()
        closeDelegations(now)
    }

    fun skipUnavailable(key: String, now: Long): Boolean {
        val at = snapshot()
        val current = state(key, at)
        val step = byKey.getValue(key)
        if (current.state != State.CONDITIONAL ||
            step.inheritedNeeds(byKey)?.references().orEmpty().any { state(it, at).state in OPEN }
        ) {
            return false
        }
        val need = requireNotNull(current.terms.antecedent)
        if (graph.store.evaluate(need, now, at).truth != Truth.FAILS) return false
        party(step.creditor).release(commitment(key), now).playbookAdmitted()
        closeDelegations(now)
        return true
    }

    fun skipUnavailable(now: Long): Set<String> = template.ordered().map(PlaybookStep::key)
        .filterTo(linkedSetOf()) { skipUnavailable(it, now) }

    fun reserveCycle(cycles: String, forStep: String, now: Long): Outcome {
        val definition = template.cycles.single { it.name == cycles }
        require(!bindings.getValue(forStep).inherited)
        return party(definition.holder).reserve(commitment(forStep), resources.getValue(cycles), 1, now, NEVER, now).second
    }

    private fun attempt(key: String): Int {
        val id = commitment(key)
        val at = snapshot()
        return at.incident(id).count {
            (at[it] as? Decides)?.let { it.choice == id && it.stance == Stance.REJECT } ==
                true
        } +
            1
    }

    private fun reservations(cycles: String, key: String): Int {
        val resource = resources.getValue(cycles)
        val id = commitment(key)
        val at = snapshot()
        return at.incident(id).count {
            (at[it] as? Uses)?.let { it.commitment == id && it.resource == resource } == true
        }
    }

    fun fork(name: String, at: Snapshot, now: Long, timer: WakeTimer? = null): PlaybookRun {
        val here = snapshot()
        require(at.revision <= here.revision && at[scope] == here[scope] && at[scope] is Scope)
        require(
            at.transitions().all {
                here.transition(it.revision) == it
            }
        ) { "Snapshot is not from this playbook's history" }
        val inherited = mutableMapOf<String, PlaybookStepBinding>()
        for (step in template.ordered()) {
            val binding = bindings.getValue(step.key)
            if (!step.creditorDecides && (at[binding.commitment] as? Commits)?.state == State.DISCHARGED &&
                step.needs?.references().orEmpty().all { it in inherited }
            ) {
                inherited[step.key] = binding.copy(inherited = true)
            }
        }
        val branch =
            WorkGraph(
                Store(
                    initial = at, checks = graph.store.checks, rules = graph.store.rules, budget = graph.store.budget,
                    laws = graph.store.laws,
                ),
                timer,
            )
        return bind(branch, template, parameters, name, scope, now, inherited).also { fork ->
            branch.engine.add(Structural(Family.DERIVES, listOf(fork.scope, scope), fork.scope), now).admittedId()
        }
    }

    private fun requireActive(step: PlaybookStep, now: Long) {
        val binding = bindings.getValue(step.key)
        val at = snapshot()
        val current = state(step.key, at)
        val grant = at[party(step.debtor).grant] as Grants
        require(
            !binding.inherited && current.state == State.ACTIVE && !current.atRisk && !current.inReview &&
                grant.live(now)
        ) {
            "${step.key} is not available to its debtor"
        }
    }

    private fun closeDelegations(now: Long) {
        for ((creditor, parent) in delegations) {
            val at = snapshot()
            if ((at[parent.commitment] as Commits).state != State.ACTIVE ||
                template.steps.any {
                    it.delegate && it.creditor == creditor && state(it.key, at).state in OPEN
                }
            ) {
                continue
            }
            val coordinator = party(creditor)
            coordinator.transact("report", now, commitment = parent.commitment) {
                attest(parent.evidence, "Delegated steps settled", Truth.HOLDS)
                report(parent.commitment, "Delegated steps settled")
            }.second.playbookAdmitted()
        }
    }

    companion object {
        fun instantiate(graph: WorkGraph, template: Playbook, parameters: Map<String, JsonElement>, now: Long, parent: WorkId = ROOT): PlaybookRun =
            bind(graph, template, parameters, template.name, parent, now, emptyMap())

        fun restore(checkpoint: PlaybookCheckpoint, timer: WakeTimer? = null): PlaybookRun = PlaybookRun(
            WorkGraph(Store(initial = Snapshot.of(checkpoint.snapshot), laws = LawSet.Workspace.laws), timer),
            checkpoint.template, checkpoint.scope,
            checkpoint.parameters, checkpoint.actors, checkpoint.bindings.toMutableMap(), checkpoint.resources, checkpoint.delegations,
        )

        private fun bind(
            graph: WorkGraph,
            template: Playbook,
            parameters: Map<String, JsonElement>,
            name: String,
            parent: WorkId,
            now: Long,
            inherited: Map<String, PlaybookStepBinding>,
        ): PlaybookRun {
            val ordered = template.ordered()
            require(parameters.keys == template.parameters) { "Playbook parameters do not match its declaration" }
            require(name.isNotBlank() && graph.store.snapshot()[parent] is Scope) {
                "Playbook needs a valid name and parent"
            }
            val engine = graph.engine
            val scope = engine.add(Scope(name, parent), now).admittedId()
            val resources = template.cycles.associate {
                it.name to
                    engine.add(Resource(it.name, it.capacity, scope), now).admittedId()
            }
            val actors = template.actors.mapValues { (role, kind) ->
                val actor = engine.add(Actor(role, kind, scope), now).admittedId()
                val budget = template.cycles.filter { it.holder == role }.associate {
                    resources.getValue(it.name) to
                        it.capacity
                }
                val rights = setOf(Right.WRITE, Right.DECIDE, Right.ACCEPT, Right.ATTEST) +
                    if (budget.isEmpty()) emptySet() else setOf(Right.RESERVE)
                PlaybookActorBinding(actor, engine.grant(actor, rights, scope, now, budget = budget).admittedId())
            }
            fun party(role: String) = actors.getValue(role).let { graph.party(it.actor, it.grant) }
            fun proposition(label: String, condition: QueryExpr = QueryExpr.Const(Truth.UNKNOWN)) =
                engine.add(Proposition(label, scope, query = condition), now).admittedId()
            val delegations = ordered.filter {
                it.delegate && it.key !in inherited
            }.map(PlaybookStep::creditor).distinct().associateWith { role ->
                val coordinator = party(role)
                val evidence = proposition("$role delegation evidence")
                val consequent = proposition("$role delegated work settles", playbookAttested(evidence))
                val commitment = coordinator.propose(Terms(coordinator.actor, coordinator.actor, consequent), now).admittedId()
                coordinator.commit(commitment, now).playbookAdmitted()
                PlaybookDelegation(commitment, evidence)
            }
            val bindings = inherited.toMutableMap()
            installSteps(graph, scope, ordered.filter { it.key !in inherited }, actors, bindings, delegations, now)
            return PlaybookRun(graph, template, scope, parameters.toMap(), actors, bindings, resources, delegations)
        }

        private fun installSteps(
            graph: WorkGraph,
            scope: WorkId,
            ordered: List<PlaybookStep>,
            actors: Map<String, PlaybookActorBinding>,
            bindings: MutableMap<String, PlaybookStepBinding>,
            delegations: Map<String, PlaybookDelegation>,
            now: Long,
        ) {
            fun party(role: String) = actors.getValue(role).let { graph.party(it.actor, it.grant) }
            fun proposition(label: String, condition: QueryExpr = QueryExpr.Const(Truth.UNKNOWN)) =
                graph.engine.add(Proposition(label, scope, query = condition), now).admittedId()
            for (step in ordered) {
                val evidence = proposition("${step.key} receipt")
                val signals = step.signals.associateWith { proposition("${step.key} $it") }
                val consequent = proposition(step.key, playbookAttested(evidence))
                val antecedent = step.needs?.let { proposition("${step.key} needs", it.query(bindings)) }
                val debtor = party(step.debtor)
                val creditor = party(step.creditor)
                val terms = Terms(
                    debtor.actor, creditor.actor, consequent, antecedent, heartbeat = step.heartbeat,
                    review = step.reviewWindow, creditorDecides = step.creditorDecides, category = step.action.handler
                )
                val commitment = if (step.delegate) {
                    creditor.delegate(delegations.getValue(step.creditor).commitment, terms, now).admittedId()
                } else {
                    creditor.propose(terms, now).admittedId()
                }
                debtor.commit(commitment, now).playbookAdmitted()
                val observation = step.observer?.let { proposition("${step.key} external evidence") }
                bindings[step.key] = PlaybookStepBinding(commitment, evidence, signals, observation = observation)
            }
        }
    }
}

private fun evidence(proposition: WorkId, at: Snapshot): Pair<WorkId, Record>? = at.incident(proposition)
    .mapNotNull { (at[it] as? Attests)?.takeIf { it.proposition == proposition } }
    .maxByOrNull(Attests::atRevision)?.evidence?.let { id -> (at[id] as? Record)?.let { id to it } }

internal fun Pair<WorkId, Outcome>.admittedId(): WorkId = first.also { second.playbookAdmitted() }

internal fun Outcome.playbookAdmitted() {
    if (this is Outcome.Refused) throw Refusal(witness)
}
