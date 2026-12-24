package dev.shibasis.reaktor.state

/**
 * A TLA+ module and the TLC configuration that model-checks it, both generated from one machine.
 *
 * Write [source] to `<module>.tla` and [config] to `<module>.cfg` side by side. TLC then checks
 * `TypeOK` as an invariant, and `FinalsAbsorb` and `LeavesInFlight` as temporal properties under
 * the weak fairness that the timed moves carry.
 */
data class TlaSpec(val module: String, val source: String, val config: String)

/**
 * Generates a TLA+ module for this machine with `States`, `Finals`, `InFlight`, `TypeOK`, `Init`,
 * `Edges`, `Step(from, to)`, one action per move, `Next`, a fair `Spec`, and the properties
 * `FinalsAbsorb` (a final state is never left) and `LeavesInFlight` (an in-flight state is always
 * eventually left).
 *
 * Every move becomes the action `Move_<name>`, which no move name can collide with: a move named
 * `next` or `step` used to redefine `Next` or `Step` and produce a module TLC rejects. Each action
 * also keeps its capitalised alias (`Lose == Move_lose`) unless that alias would collide with a
 * generated operator, a TLA+ keyword or another move, so specs that refine or instance the module by
 * the older names still resolve. Weak fairness names a timed action by its alias when it has one.
 */
fun <S : Enum<S>> StateMachine<S>.tla(module: String = "${machineName}Machine"): String =
    TlaModuleWriter(this, module).write()

/** The module from [tla] together with its TLC configuration. */
fun <S : Enum<S>> StateMachine<S>.tlaSpec(module: String = "${machineName}Machine"): TlaSpec =
    TlaSpec(module, tla(module), tlaConfig())

/** TLC configuration for [tla]: the specification, its type invariant and its temporal properties. */
fun <S : Enum<S>> StateMachine<S>.tlaConfig(): String = buildString {
    appendLine("SPECIFICATION Spec")
    appendLine("INVARIANT TypeOK")
    appendLine("PROPERTIES FinalsAbsorb LeavesInFlight")
}

private class TlaModuleWriter<S : Enum<S>>(
    private val machine: StateMachine<S>,
    private val module: String,
) {
    private val compiled = machine.table
    private val moves = machine.allMoves()
    private val actions = actionNames(moves)
    private val aliases = aliasNames(moves, actions)

    fun write(): String = buildString {
        appendLine("---- MODULE $module ----")
        appendLine("VARIABLE state")
        appendLine()
        definition("States", quoted(machine.states))
        definition("Finals", quoted(machine.states.filter { compiled.isFinal(it.ordinal) }))
        definition("InFlight", quoted(machine.states.filter { compiled.isInFlight(it.ordinal) }))
        definition("TypeOK", "state \\in States")
        definition("Init", "state \\in ${quoted(machine.states.filter { compiled.isEntry(it.ordinal) })}")
        appendEdges()
        definition("Step(from, to)", "state = from /\\ <<from, to>> \\in Edges /\\ state' = to")
        moves.forEachIndexed { index, move -> definition(actions[index], actionBody(move)) }
        aliases.forEachIndexed { index, alias -> alias?.let { definition(it, actions[index]) } }
        definition("Settle", "state \\in Finals /\\ UNCHANGED state")
        definition("Next", (actions + "Settle").joinToString(" \\/ "))
        definition("Spec", "Init /\\ [][Next]_state${fairness()}")
        definition("FinalsAbsorb", "[][(state \\in Finals) => (state' = state)]_state")
        definition("LeavesInFlight", leavesInFlight())
        append("====")
    }

    private fun StringBuilder.definition(name: String, body: String) {
        appendLine("$name == $body")
        appendLine()
    }

    private fun StringBuilder.appendEdges() {
        val edges = (0 until compiled.states).flatMap { from ->
            (0 until compiled.states).filter { to -> compiled.allows(from, to) }.map { to -> from to to }
        }
        if (edges.isEmpty()) return definition("Edges", "{}")
        appendLine("Edges == {")
        edges.forEachIndexed { index, (from, to) ->
            val suffix = if (index == edges.lastIndex) "" else ","
            appendLine("    <<\"${machine.states[from].name}\", \"${machine.states[to].name}\">>$suffix")
        }
        appendLine("}")
        appendLine()
    }

    private fun actionBody(move: Move<S>): String {
        val clauses = buildList {
            for (from in 0 until compiled.states) {
                visitTargets(compiled, from, move.index) { to ->
                    add("(state = \"${machine.states[from].name}\" /\\ state' = \"${machine.states[to].name}\")")
                }
            }
        }
        return if (clauses.isEmpty()) "FALSE" else clauses.joinToString(" \\/ ")
    }

    private fun fairness(): String = moves.indices
        .filter { moves[it].isTimed }
        .joinToString("") { " /\\ WF_state(${aliases[it] ?: actions[it]})" }

    private fun leavesInFlight(): String {
        val inFlight = machine.states.filter { compiled.isInFlight(it.ordinal) }
        if (inFlight.isEmpty()) return "TRUE"
        return inFlight.joinToString(" /\\ ") { "[](state = \"${it.name}\" => <>(state # \"${it.name}\"))" }
    }

    private fun quoted(states: List<S>): String = states.joinToString(", ", "{", "}") { "\"${it.name}\"" }
}

private fun <S : Enum<S>> actionNames(moves: List<Move<S>>): List<String> {
    val base = moves.map { move -> "Move_" + move.name.map(::identifierChar).joinToString("") }
    return base.mapIndexed { index, name ->
        if (base.count { it == name } > 1) "${name}_${moves[index].index}" else name
    }
}

private fun identifierChar(char: Char): Char = if (char.isPlainIdentifierChar()) char else '_'

private fun <S : Enum<S>> aliasNames(moves: List<Move<S>>, actions: List<String>): List<String?> {
    val candidates = moves.map { move -> move.name.replaceFirstChar { it.uppercaseChar() } }
    return candidates.map { alias -> alias.takeIf { isUsableAlias(it, actions, candidates) } }
}

private fun isUsableAlias(alias: String, actions: List<String>, candidates: List<String>): Boolean =
    alias.all(Char::isPlainIdentifierChar) &&
        alias.firstOrNull()?.isLetter() == true &&
        alias !in ReservedTlaNames &&
        alias !in actions &&
        ReservedTlaPrefixes.none(alias::startsWith) &&
        candidates.count { it == alias } == 1

private fun Char.isPlainIdentifierChar(): Boolean = code < 128 && (isLetterOrDigit() || this == '_')

private val ReservedTlaNames: Set<String> = setOf(
    "States", "Finals", "InFlight", "TypeOK", "Init", "Edges", "Step", "Settle", "Next", "Spec",
    "FinalsAbsorb", "LeavesInFlight", "ASSUME", "ASSUMPTION", "AXIOM", "BOOLEAN", "CASE", "CHOOSE",
    "CONSTANT", "CONSTANTS", "DOMAIN", "ELSE", "ENABLED", "EXCEPT", "EXTENDS", "FALSE", "IF", "IN",
    "INSTANCE", "LET", "LOCAL", "MODULE", "OTHER", "STRING", "SUBSET", "THEN", "THEOREM", "TRUE",
    "UNCHANGED", "UNION", "VARIABLE", "VARIABLES", "WITH",
)

private val ReservedTlaPrefixes: List<String> = listOf("WF_", "SF_")
