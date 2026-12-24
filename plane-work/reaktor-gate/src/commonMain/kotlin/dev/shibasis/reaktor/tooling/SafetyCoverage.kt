package dev.shibasis.reaktor.tooling

import dev.shibasis.reaktor.tooling.gate.GateKernel
import dev.shibasis.reaktor.tooling.gate.PolicyKernel

/** Each ceiling lists the effects it covers. A live read and a local write grant different capabilities. */
internal object SafetyCoverage {
    private val joins = SafetyClass.entries.map { first ->
        SafetyClass.entries.map { second -> leastCeiling(first, second) }
    }

    fun covers(higher: SafetyClass, lower: SafetyClass): Boolean = GateKernel.select().covers(higher, lower)

    fun join(first: SafetyClass, second: SafetyClass): SafetyClass = joins[first.ordinal][second.ordinal]

    private fun leastCeiling(first: SafetyClass, second: SafetyClass): SafetyClass {
        val ceilings = SafetyClass.entries.filter { PolicyKernel.covers(it, first) && PolicyKernel.covers(it, second) }
        return ceilings.single { least -> ceilings.all { PolicyKernel.covers(it, least) } }
    }
}

fun covers(higher: SafetyClass, lower: SafetyClass): Boolean = higher.covers(lower)

/** Greatest ceiling covered by both classes. Deliberately independent of the display rank. */
fun SafetyClass.narrowedBy(other: SafetyClass): SafetyClass =
    SafetyClass.entries.filter { PolicyKernel.covers(this, it) && PolicyKernel.covers(other, it) }
        .reduce(SafetyClass::raisedBy)
