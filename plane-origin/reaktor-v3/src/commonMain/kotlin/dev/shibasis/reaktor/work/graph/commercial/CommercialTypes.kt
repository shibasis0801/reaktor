@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph.commercial

import dev.shibasis.reaktor.work.graph.DAY
import dev.shibasis.reaktor.work.graph.WorkId
import dev.shibasis.reaktor.work.graph.hash.Hasher
import dev.shibasis.reaktor.work.graph.hash.canonical
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Criterion-specific defect reference required to reject a commercial delivery. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.DefectReference")
data class DefectReference(
    val acceptanceCriterionId: String,
    val deliveryRevision: Long,
    val affectedArtifactId: String,
    val defectDescription: String,
    val supportingEvidenceId: String,
) {
    fun isComplete(): Boolean = acceptanceCriterionId.isNotBlank() &&
        deliveryRevision > 0L &&
        affectedArtifactId.isNotBlank() &&
        defectDescription.isNotBlank() &&
        supportingEvidenceId.isNotBlank()
}

/** Complete, pinned delivery manifest that starts a commercial review clock. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.QualifyingDelivery")
data class QualifyingDelivery(
    val revision: Long,
    val artifactDigests: Map<String, String>,
    val criterionEvidenceRefs: Map<String, String>,
    val complete: Boolean = true,
    val summary: String = "",
) {
    fun canonicalContent(): String {
        val payload = buildJsonObject {
            put("revision", revision)
            put("complete", complete)
            put("summary", summary)
            put(
                "artifactDigests",
                JsonObject(artifactDigests.entries.sortedBy { it.key }.associate { it.key to JsonPrimitive(it.value) }),
            )
            put(
                "criterionEvidenceRefs",
                JsonObject(
                    criterionEvidenceRefs.entries.sortedBy { it.key }.associate { it.key to JsonPrimitive(it.value) },
                ),
            )
        }
        return payload.toString()
    }
}

/** Opt-in versioned commercial law parameters pinned on commitment Terms. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.CommercialPolicy")
data class CommercialPolicy(
    val version: Int = 1,
    val termsDigest: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val acceptanceCriteriaIds: Set<String> = emptySet(),
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maximumRevisions: Int = 3,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val disputeDurationMs: Long = 7 * DAY,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val fallbackArbiter: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requireQualifyingDelivery: Boolean = true,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requireDefectCitation: Boolean = true,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requireVerifiedSettlement: Boolean = true,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val nonCommercial: Boolean = false,
)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.CommercialAcceptanceCriterion")
data class CommercialAcceptanceCriterion(
    val id: String,
    val description: String,
    val required: Boolean = true,
)

/** Canonical formation record binding client, worker, arbiter, clocks, and settlement terms. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.CommercialTerms")
data class CommercialTerms(
    val id: String,
    val revision: Long,
    val worker: WorkId,
    val client: WorkId,
    val acceptance: List<CommercialAcceptanceCriterion>,
    val deliverBy: Long,
    val reviewDurationMs: Long,
    val paymentDurationMs: Long,
    val maximumRevisions: Int,
    val disputeDurationMs: Long,
    val arbiter: WorkId,
    val fallbackArbiter: WorkId? = null,
    val amountMinor: Long,
    val currency: String,
    val assistancePolicy: String,
    val disclosureTerms: String,
    val nonCommercial: Boolean = false,
    val fundingAuthorized: Boolean = false,
    val conflictingRelationships: Map<WorkId, Set<WorkId>> = emptyMap(),
) {
    fun requiredCriterionIds(): Set<String> =
        acceptance.filter { it.required }.mapTo(LinkedHashSet()) { it.id }

    fun allCriterionIds(): Set<String> =
        acceptance.mapTo(LinkedHashSet()) { it.id }

    fun canonicalDigest(): String {
        val criteria = buildJsonArray {
            for (item in acceptance.sortedBy { it.id }) {
                add(
                    buildJsonObject {
                        put("id", item.id)
                        put("description", item.description)
                        put("required", item.required)
                    },
                )
            }
        }
        val payload = buildJsonObject {
            put("id", id)
            put("revision", revision)
            put("worker", worker.slot)
            put("client", client.slot)
            put("acceptance", criteria)
            put("deliverBy", deliverBy)
            put("reviewDurationMs", reviewDurationMs)
            put("paymentDurationMs", paymentDurationMs)
            put("maximumRevisions", maximumRevisions)
            put("disputeDurationMs", disputeDurationMs)
            put("arbiter", arbiter.slot)
            fallbackArbiter?.let { put("fallbackArbiter", it.slot) }
            put("amountMinor", amountMinor)
            put("currency", currency)
            put("assistancePolicy", assistancePolicy)
            put("disclosureTerms", disclosureTerms)
            put("nonCommercial", nonCommercial)
        }
        return Hasher.SHA256.digest(payload.canonical("commercial-terms"))
    }
}

/** Provider-observed settlement receipt stored in the settlement Subject extent. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.commercial.SettlementReceiptRecord")
data class SettlementReceiptRecord(
    val settlementId: String,
    val termsDigest: String,
    val currency: String,
    val amountMinor: Long,
    val funded: Boolean,
    val providerEventId: String,
    val state: String,
    val observedAt: Long,
    val reversed: Boolean = false,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("settlementId", settlementId)
        put("termsDigest", termsDigest)
        put("currency", currency)
        put("amountMinor", amountMinor)
        put("funded", funded)
        put("providerEventId", providerEventId)
        put("state", state)
        put("observedAt", observedAt)
        put("reversed", reversed)
    }

    companion object {
        const val UNSUBMITTED: String = "UNSUBMITTED"
        const val SUBMITTED: String = "SUBMITTED"
        const val PENDING: String = "PENDING"
        const val CONFIRMED: String = "CONFIRMED"
        const val RECONCILED: String = "RECONCILED"
        const val FAILED: String = "FAILED"
        const val REVERSED: String = "REVERSED"
    }
}

/** Handles returned when forming a versioned commercial contract in V3. */
data class CommercialContract(
    val work: WorkId,
    val payment: WorkId,
    val delivered: WorkId,
    val paid: WorkId,
    val settlementSubject: WorkId,
    val escrow: WorkId?,
    val termsDigest: String,
)

internal fun JsonArray.sortedUniqueStrings(): List<String> =
    mapNotNull { (it as? JsonPrimitive)?.content }.distinct().sorted()
