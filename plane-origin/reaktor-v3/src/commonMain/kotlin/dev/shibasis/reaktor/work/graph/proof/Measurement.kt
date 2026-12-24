package dev.shibasis.reaktor.work.graph.proof

import dev.shibasis.reaktor.work.graph.EvidencePolicy
import dev.shibasis.reaktor.work.graph.Truth
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.truthOf
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

/** A candidate-bound reading. The checker supplies a value, never its own pass threshold. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.proof.Measurement")
data class Measurement(
    val subject: WorkId,
    val candidate: String,
    val metric: String,
    val unit: String,
    val value: Double,
) {
    internal fun payload(): String = buildJsonArray {
        add(subject.slot)
        add(candidate)
        add(metric)
        add(unit)
        add(value.toBits().toString(16))
    }.toString()

    internal fun evaluate(policy: EvidencePolicy?): Truth? {
        val rule = policy?.rule ?: return null
        if (subject != policy.subject || candidate != policy.candidate || !value.isFinite()) return null
        if (metric != rule.metric || unit != rule.unit) return null
        return truthOf(value in rule.minimum..rule.maximum)
    }
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.proof.MeasurementRule")
data class MeasurementRule(val metric: String, val unit: String, val minimum: Double, val maximum: Double) {
    init {
        require(metric.isNotBlank() && unit.isNotBlank())
        require(minimum.isFinite() && maximum.isFinite() && minimum <= maximum)
    }
}
