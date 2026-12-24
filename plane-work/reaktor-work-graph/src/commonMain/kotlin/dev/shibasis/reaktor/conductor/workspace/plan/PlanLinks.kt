package dev.shibasis.reaktor.conductor.workspace.plan

import dev.shibasis.reaktor.conductor.workspace.BoardRefs
import dev.shibasis.reaktor.conductor.workspace.PlanRules
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.holder

sealed interface PlanLinkResolution {
    data class Resolved(val plan: WorkPlan) : PlanLinkResolution

    data class Ambiguous(val candidates: List<WorkPlan>, val reason: String) : PlanLinkResolution

    data object Unlinked : PlanLinkResolution
}

fun resolvePlanLink(identities: List<String>, runs: List<String>, plans: Map<String, WorkPlan>): PlanLinkResolution {
    identities.firstNotNullOfOrNull(plans::get)?.let { return PlanLinkResolution.Resolved(it) }
    val all = plans.values
    if (runs.isNotEmpty()) {
        val seatedByRun = runs.flatMap { run ->
            all.filter { plan -> plan.seats.any { it.retired == null && (it.run == run || it.session == BoardRefs.Hangar + run) } }
        }.distinctBy { it.thread }
        if (seatedByRun.size == 1) return PlanLinkResolution.Resolved(seatedByRun.single())
        if (seatedByRun.size > 1) return PlanLinkResolution.Ambiguous(
            seatedByRun.sortedByDescending { it.updatedAt },
            "This run holds active seats on ${seatedByRun.size} plans",
        )
    }
    val heldPlans = identities.flatMap { session ->
        all.mapNotNull { plan ->
            plan.items.filter { it.holder?.session == session }.maxOfOrNull { it.changedAt }?.let { plan to it }
        }
    }.groupBy { it.first.thread }.values.map { group -> group.maxBy { it.second } }
    if (heldPlans.size == 1) return PlanLinkResolution.Resolved(heldPlans.single().first)
    if (heldPlans.size > 1) {
        val topAt = heldPlans.maxOf { it.second }
        val tied = heldPlans.filter { it.second == topAt }.map { it.first }
        return if (tied.size > 1) PlanLinkResolution.Ambiguous(
            heldPlans.sortedByDescending { it.second }.map { it.first },
            "This session holds open claims across ${heldPlans.size} plans",
        ) else PlanLinkResolution.Resolved(tied.single())
    }
    val seatedPlans = identities.flatMap { session ->
        all.mapNotNull { plan ->
            plan.seats.filter { it.retired == null && it.session == session }.maxOfOrNull { it.at }?.let { plan to it }
        }
    }.groupBy { it.first.thread }.values.map { group -> group.maxBy { it.second } }
    if (seatedPlans.size == 1) return PlanLinkResolution.Resolved(seatedPlans.single().first)
    if (seatedPlans.size > 1) return PlanLinkResolution.Ambiguous(
        seatedPlans.sortedByDescending { it.second }.map { it.first },
        "This session holds active seats on ${seatedPlans.size} plans",
    )
    val written = identities.firstNotNullOfOrNull { linkedPlan(it, all) }
    return if (written != null) PlanLinkResolution.Resolved(written) else PlanLinkResolution.Unlinked
}

fun planFor(identities: List<String>, runs: List<String>, plans: Map<String, WorkPlan>): WorkPlan? =
    identities.firstNotNullOfOrNull(plans::get)
        ?: runs.firstNotNullOfOrNull { run -> seatedPlan(run, plans.values) }
        ?: identities.firstNotNullOfOrNull { linkedPlan(it, plans.values) }

private fun seatedPlan(run: String, plans: Collection<WorkPlan>): WorkPlan? {
    val seated = plans.filter { plan -> plan.seats.any { it.run == run || it.session == BoardRefs.Hangar + run } }
    return seated.maxByOrNull { it.updatedAt }
}

fun linkedPlan(session: String, plans: Collection<WorkPlan>): WorkPlan? {
    val held = plans.mapNotNull { plan ->
        plan.items.filter { it.holder?.session == session }.maxOfOrNull { it.changedAt }?.let { plan to it }
    }.maxByOrNull { it.second }?.first
    if (held != null) return held
    val seated = plans.mapNotNull { plan ->
        plan.seats.filter { it.retired == null && it.session == session }.maxOfOrNull { it.at }?.let { plan to it }
    }.maxByOrNull { it.second }?.first
    if (seated != null) return seated
    return plans.mapNotNull { plan ->
        (plan.changes.filter { it.by.session == session }.map { it.at } +
            listOfNotNull(
                plan.createdAt.takeIf { plan.createdBy.session == session },
                plan.updatedAt.takeIf { plan.thread == session },
            ))
            .maxOrNull()?.let { plan to it }
    }.maxByOrNull { it.second }?.first
}

/** One plan, or one item of it, named the way the plan resource server names it. */
data class PlanResource(val thread: String, val item: String? = null) {
    init {
        require(BoardRefs.pattern.matches(thread)) { "Invalid plan thread" }
        require(item == null || PlanRules.Key.matches(item)) { "Invalid plan item" }
    }

    val uri: String get() = PlanResources.Scheme + "://" + PlanResources.encode(thread) + item?.let { "/$it" }.orEmpty()
}

/**
 * The canonical `plan://{thread}/{item}` addresses every client agrees on.
 *
 * The thread is percent-encoded exactly like a form encoder that writes spaces as `%20`, so a resource made
 * here is byte-identical to one the resource server lists, and only that canonical spelling parses back.
 */
object PlanResources {
    const val Scheme = "plan"
    private const val MaxLength = 512
    private const val Kept = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-*_"
    private const val Hex = "0123456789ABCDEF"

    fun uri(thread: String, item: String? = null): String = PlanResource(thread, item).uri

    fun parse(uri: String): PlanResource? {
        if (uri.length > MaxLength || !uri.startsWith("$Scheme://")) return null
        val rest = uri.removePrefix("$Scheme://")
        if (rest.any { it == '?' || it == '#' || it == '@' || it.isWhitespace() || it.isISOControl() }) return null
        val authority = rest.substringBefore('/')
        val item = rest.substringAfter('/', "").takeIf { '/' in rest }
        if (item != null && (item.isEmpty() || '/' in item)) return null
        val thread = decode(authority) ?: return null
        if (encode(thread) != authority) return null
        return runCatching { PlanResource(thread, item) }.getOrNull()
    }

    fun encode(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            val char = code.toChar()
            when {
                code < 0x80 && char in Kept -> append(char)
                else -> append('%').append(Hex[code shr 4]).append(Hex[code and 0xf])
            }
        }
    }

    fun decode(value: String): String? {
        val bytes = ArrayList<Byte>(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '%') {
                if (index + 2 >= value.length) return null
                val high = Hex.indexOf(value[index + 1].uppercaseChar())
                val low = Hex.indexOf(value[index + 2].uppercaseChar())
                if (high < 0 || low < 0) return null
                bytes.add(((high shl 4) or low).toByte())
                index += 3
            } else {
                if (char.code >= 0x80) return null
                bytes.add(char.code.toByte())
                index++
            }
        }
        return runCatching { bytes.toByteArray().decodeToString(throwOnInvalidSequence = true) }.getOrNull()
    }
}
