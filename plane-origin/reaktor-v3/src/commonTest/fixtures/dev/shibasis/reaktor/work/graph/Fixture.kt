package dev.shibasis.reaktor.work.graph

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

data class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
    fun overlaps(other: Box) = x0 < other.x1 && other.x0 < x1 && y0 < other.y1 && other.y0 < y1
    fun moved(dx: Int) = copy(x0 = x0 + dx, x1 = x1 + dx)
    fun json(): JsonElement = JsonArray(listOf(x0, y0, x1, y1).map(::JsonPrimitive))
}

fun JsonElement?.box(): Box = this!!.jsonArray.map { it.jsonPrimitive.int }.let { (x0, y0, x1, y1) -> Box(x0, y0, x1, y1) }

fun JsonElement?.asInt(): Int = this!!.jsonPrimitive.int

fun json(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    is Box -> value.json()
    is Iterable<*> -> JsonArray(value.map(::json))
    else -> error("no JSON form for $value")
}

fun Subject.with(value: Any?) = copy(extent = json(value))

fun isSet(element: WorkId) = QueryExpr.Rule("equals", listOf(element), mapOf("value" to "true"))

fun equals(element: WorkId, value: String) = QueryExpr.Rule("equals", listOf(element), mapOf("value" to value))

fun clear(subject: WorkId, others: List<WorkId>) = QueryExpr.Rule("clear-of", listOf(subject) + others)

fun clear(subject: WorkId, other: WorkId) = clear(subject, listOf(other))

val TestRules = Rules(
    mapOf(
        "clear-of" to SubjectRule { view, subjects, _ ->
            val mine = view.get<Subject>(subjects.first()).extent.box()
            truthOf(subjects.drop(1).none { view.get<Subject>(it).extent.box().overlaps(mine) })
        },
    ),
)

// Fixture actors do not act for the engine: an ACT_FOR grant from the engine would make every
// actor share it as a principal, and the evidence firewall would rate them all as related.
val Ordinary: Set<Right> = Right.entries.toSet() - Right.ACT_FOR

class Project(
    checks: List<Check> = emptyList(),
    budget: Int = 10_000,
    journal: Journal? = null,
    timer: WakeTimer? = null,
    clock: ((Long) -> Long)? = { it },
) {
    val graph = WorkGraph(Store(checks, budget, rules = TestRules, journal = journal, clock = clock), timer)
    val engine = graph.engine
    val scope: WorkId = engine.add(Scope("project", ROOT), 0).admitted()
    val snapshot: Snapshot get() = graph.store.snapshot()

    fun actor(
        name: String,
        role: ActorRole = ActorRole.PERSON,
        rights: Set<Right> = Ordinary,
        budget: Map<WorkId, Long> = emptyMap(),
        condition: WorkId? = null,
        expiry: Long = NEVER,
        factors: Set<String> = emptySet(),
        checker: Boolean = false,
    ): Party {
        val id = engine.add(Actor(name, role, scope, factors, checker), 0).admitted()
        val grant = engine.grant(id, rights, scope, 0, condition = condition, budget = budget, expiry = expiry).admitted()
        return graph.party(id, grant)
    }

    fun proposition(statement: String, weight: Double = 1.0, query: QueryExpr): WorkId =
        engine.add(Proposition(statement, scope, weight, query), 0).admitted()

    fun element(name: String, extent: Any?, vocabulary: Vocabulary = Construction, level: String = "Element"): WorkId =
        engine.add(Subject(Kind.STATE, name, vocabulary, level, json(extent), scope), 0).admitted()

    fun flag(name: String, value: Boolean = false): Pair<WorkId, WorkId> {
        val element = element(name, value, Files, "Subject")
        return element to proposition("$name is set", query = isSet(element))
    }

    fun state(c: WorkId): State = (snapshot[c] as Commits).state

    fun commitment(c: WorkId): Commits = snapshot[c] as Commits

    fun extent(id: WorkId): JsonElement? = (snapshot[id] as Subject).extent
}

fun Pair<WorkId, Outcome>.admitted(): WorkId {
    check(second is Outcome.Admitted) { "refused: $second" }
    return first
}

fun Outcome.admitted() = check(this is Outcome.Admitted) { "refused: $this" }

fun Outcome.refusal(): Witness = (this as? Outcome.Refused)?.witness ?: error("admitted: $this")

fun Pair<WorkId, Outcome>.refusal(): Witness = second.refusal()

fun Party.agree(terms: Terms, debtor: Party, now: Long = 1): WorkId {
    val c = propose(terms, now).admitted()
    debtor.commit(c, now).admitted()
    return c
}

fun Party.set(id: WorkId, value: Any?, now: Long) = write(id, now) { (it as Subject).with(value) }
