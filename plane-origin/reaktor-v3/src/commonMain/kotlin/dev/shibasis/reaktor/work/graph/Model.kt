@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package dev.shibasis.reaktor.work.graph

import dev.shibasis.reaktor.work.graph.privacy.PrivatePayload
import dev.shibasis.reaktor.work.graph.proof.Measurement
import dev.shibasis.reaktor.work.graph.proof.MeasurementRule
import dev.shibasis.reaktor.work.graph.resources.Disposition
import dev.shibasis.reaktor.work.graph.resources.Escrow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.jvm.JvmInline

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.WorkId")
@JvmInline
value class WorkId(val slot: Int) {
    override fun toString() = "#$slot"
}

fun WorkId.address(): String = "work:$slot"

enum class Aspect { ELEMENT, DEPENDENTS }

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Predicate")
@JvmInline
value class Predicate(val index: Int) {
    val id: WorkId get() = WorkId(index ushr 1)
    val aspect: Aspect get() = if (index and 1 == 0) Aspect.ELEMENT else Aspect.DEPENDENTS

    override fun toString() = if (aspect == Aspect.ELEMENT) "$id" else "$id.dependents"

    companion object {
        fun of(id: WorkId) = Predicate(id.slot shl 1)
        fun dependents(id: WorkId) = Predicate((id.slot shl 1) or 1)
    }
}

val WorkId.predicate: Predicate get() = Predicate.of(this)
val WorkId.dependents: Predicate get() = Predicate.dependents(this)

const val NEVER = Long.MAX_VALUE
val ROOT = WorkId(0)

enum class Kind { ACTOR, PROPOSITION, RECORD, RESOURCE, SCOPE, OPERATOR, STATE, TYPE }

enum class Family {
    COMMITS,
    ATTESTS,
    DECIDES,
    GRANTS,
    CONTRIBUTES,
    USES,
    WITHDRAWS,
    BIND,
    SESSION,
    CHANNEL,
    TRANSITION,
    EXPORT,
    ACCESS,
    REFERENCES,
    DERIVES,
    REFINES,
}

enum class Modality { INTENDED, REALISED, OBSERVED, CLAIMED }

enum class Independence { SELF, RELATED, INDEPENDENT, MECHANICAL }

/** A receipt confirms a ledger event. Only a measurement can also qualify as a check of the work. */
enum class EvidenceKind { RECEIPT, DECISION, MEASUREMENT }

/** The issuer pins one verifier and one candidate before a verifier can submit evidence. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.EvidencePolicy")
data class EvidencePolicy(
    val verifier: WorkId,
    val subject: WorkId,
    val candidate: String,
    val kind: EvidenceKind,
    val expiresAt: Long = NEVER,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val maxAge: Long = NEVER,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val rule: MeasurementRule? = null,
) {
    init {
        require(candidate.isNotBlank() && maxAge >= 0)
        require(rule == null || kind == EvidenceKind.MEASUREMENT)
    }
}

/** Captured by the admission verb. Old journal rows without provenance remain historical reports. */
@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.EvidenceProvenance")
data class EvidenceProvenance(
    val policy: EvidencePolicy,
    val authority: WorkId,
    val subjectRevision: Long,
    val factors: Set<String>,
)

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Vocabulary")
data class Vocabulary(val name: String, val levels: List<String>) {
    init {
        require(levels.firstOrNull() == "Intent") { "$name must start at Intent" }
    }

    fun rank(level: String): Int = levels.indexOf(level).also { require(it >= 0) { "$level is not a level of $name" } }
}

val Software = Vocabulary("software", listOf("Intent", "Design", "Program", "IR", "Artifact", "Place", "Machine"))
val Construction = Vocabulary("construction", listOf("Intent", "Spatial", "System", "Element", "Site"))
val Curriculum = Vocabulary("curriculum", listOf("Intent", "Domain", "Resource", "Chapter"))
val Files = Vocabulary("files", listOf("Intent", "Subject"))

enum class Truth { HOLDS, FAILS, UNKNOWN }

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Element")
sealed interface Element {
    val scope: WorkId
}

@Serializable
@SerialName("scope")
data class Scope(val name: String, val parent: WorkId?) : Element {
    override val scope: WorkId get() = parent ?: ROOT
}

enum class ActorRole { PERSON, TEAM, ORGANISATION, AGENT, SERVICE }

@Serializable
@SerialName("actor")
data class Actor(
    val name: String,
    val role: ActorRole,
    override val scope: WorkId,
    val factors: Set<String> = emptySet(),
    val checker: Boolean = false,
    val avatar: String? = null,
) : Element

@Serializable
@SerialName("proposition")
data class Proposition(
    val statement: String,
    override val scope: WorkId,
    val weight: Double = 1.0,
    val query: QueryExpr,
    val verifiers: Set<WorkId> = emptySet(),
) : Element

@Serializable
@SerialName("record")
data class Record(
    val digest: String,
    val source: WorkId,
    val at: Long,
    val content: String,
    override val scope: WorkId,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val payload: PrivatePayload? = null,
) : Element {
    init {
        if (payload != null) {
            require(content.isEmpty()) { "Private records carry only a digest" }
            require(digest.length == 64 && digest.all { it in '0'..'9' || it in 'a'..'f' })
        }
    }
}

@Serializable
@SerialName("resource")
data class Resource(val name: String, val capacity: Long, override val scope: WorkId) : Element

@Serializable
@SerialName("subject")
data class Subject(
    val kind: Kind,
    val name: String,
    val vocabulary: Vocabulary,
    val level: String,
    val extent: JsonElement?,
    override val scope: WorkId,
    val modality: Modality = Modality.REALISED,
    val address: String? = null,
) : Element

@Serializable
@SerialName("structural")
data class Structural(val family: Family, val ends: List<WorkId>, override val scope: WorkId) : Element

@Serializable
@SerialName("transition")
data class TransitionEdge(
    val pre: List<WorkId>,
    val post: List<WorkId>,
    val trigger: WorkId?,
    override val scope: WorkId,
) : Element {
    init {
        require(pre.isNotEmpty() && post.isNotEmpty()) { "a transition needs a pre and a post" }
    }
}

@Serializable
@SerialName("attests")
data class Attests(
    val evidence: WorkId,
    val proposition: WorkId,
    val verifier: WorkId,
    val verdict: Truth,
    val about: Set<WorkId>,
    val atRevision: Long,
    override val scope: WorkId,
    /** Legacy records lacking a captured level carry no independent standing. */
    val independence: Independence = Independence.SELF,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val provenance: EvidenceProvenance? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val kind: EvidenceKind = EvidenceKind.RECEIPT,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val authority: WorkId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val measurement: Measurement? = null,
) : Element

enum class Stance { ADOPT, REJECT, VETO, PERMIT }

@Serializable
@SerialName("decides")
data class Decides(
    val decider: WorkId,
    val choice: WorkId,
    val authority: WorkId,
    val stance: Stance,
    val considered: List<WorkId>,
    val party: WorkId?,
    val supersedes: WorkId?,
    override val scope: WorkId,
) : Element

enum class Right { WRITE, DECIDE, ACCEPT, RESERVE, ACT_FOR, ATTEST, READ }

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.DecisionRule")
sealed interface DecisionRule {
    @Serializable
    @SerialName("authority")
    data object Authority : DecisionRule

    @Serializable
    @SerialName("quorum")
    data class Quorum(val members: Set<WorkId>, val needed: Int) : DecisionRule

    @Serializable
    @SerialName("veto")
    data class Veto(val holders: Set<WorkId>) : DecisionRule
}

@Serializable
@SerialName("dev.shibasis.reaktor.work.graph.Budget")
data class Budget(val resource: WorkId, val amount: Long)

@Serializable
@SerialName("grants")
data class Grants(
    val grantor: WorkId,
    val grantee: WorkId,
    val rights: Set<Right>,
    val over: WorkId,
    val condition: WorkId? = null,
    val expiry: Long = NEVER,
    val budgets: List<Budget> = emptyList(),
    val rule: DecisionRule = DecisionRule.Authority,
    val revoked: Boolean = false,
    val review: WorkId? = null,
    val parent: WorkId? = null,
) : Element {
    override val scope: WorkId get() = over

    val budget: Map<WorkId, Long> get() = budgets.associate { it.resource to it.amount }

    fun live(now: Long) = !revoked && now < expiry
}

@Serializable
@SerialName("withdraws")
data class Withdraws(val attestation: WorkId, val verifier: WorkId, override val scope: WorkId) : Element

@Serializable
@SerialName("contributes")
data class Contributes(val part: WorkId, val whole: WorkId, override val scope: WorkId) : Element

@Serializable
@SerialName("uses")
data class Uses(
    val commitment: WorkId,
    val resource: WorkId,
    val amount: Long,
    val from: Long,
    val until: Long,
    val authority: WorkId,
    override val scope: WorkId,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val escrow: Escrow? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val disposition: Disposition? = null,
) : Element

val Element.kind: Kind?
    get() = when (this) {
        is Scope -> Kind.SCOPE
        is Actor -> Kind.ACTOR
        is Proposition -> Kind.PROPOSITION
        is Record -> Kind.RECORD
        is Resource -> Kind.RESOURCE
        is Subject -> kind
        else -> null
    }

val Element.family: Family?
    get() = when (this) {
        is Commits -> Family.COMMITS
        is Attests -> Family.ATTESTS
        is Decides -> Family.DECIDES
        is Grants -> Family.GRANTS
        is Contributes -> Family.CONTRIBUTES
        is Uses -> Family.USES
        is Withdraws -> Family.WITHDRAWS
        is TransitionEdge -> Family.TRANSITION
        is Structural -> family
        else -> null
    }

fun Element.roles(): List<Pair<String, WorkId>> = when (this) {
    is Commits -> listOfNotNull(
        terms.debtor?.let { "debtor" to it },
        "creditor" to terms.creditor,
        "consequent" to terms.consequent,
        terms.antecedent?.let { "antecedent" to it },
        terms.acceptance?.let { "acceptance" to it },
        "authority" to authority,
        terms.followUp?.let { "follow-up" to it },
        terms.linkedWork?.let { "linked-work" to it },
        terms.commercialPolicy?.fallbackArbiter?.let { "fallback-arbiter" to it },
    ) + terms.lease.mapIndexed { i, id -> "lease $i" to id } +
        terms.obligations.mapIndexed { i, obligation -> "obligation $i" to obligation.proposition }

    is Attests -> listOf("evidence" to evidence, "proposition" to proposition, "verifier" to verifier) +
        about.mapIndexed { i, id -> "about $i" to id }

    is Decides -> listOfNotNull(
        "decider" to decider,
        "choice" to choice,
        "authority" to authority,
        party?.let { "party" to it },
        supersedes?.let { "supersedes" to it },
    ) + considered.mapIndexed { i, id -> "considered $i" to id }

    is Grants -> listOfNotNull(
        "grantor" to grantor, "grantee" to grantee, "over" to over,
        condition?.let {
            "condition" to
                it
        },
        review?.let { "review" to it }, parent?.let { "parent" to it }
    ) +
        budgets.mapIndexed { i, budget -> "budget $i" to budget.resource }

    is Contributes -> listOf("part" to part, "whole" to whole)

    is Withdraws -> listOf("attestation" to attestation, "verifier" to verifier)

    is Uses -> listOfNotNull(
        "commitment" to commitment, "resource" to resource, "authority" to authority,
        escrow?.let { "work" to it.work }, escrow?.let { "beneficiary" to it.beneficiary },
        escrow?.arbiter?.let { "arbiter" to it },
        disposition?.let { "settler" to it.actor }, disposition?.let { "decision grant" to it.authority },
        disposition?.allocation?.recipient?.let { "recipient" to it },
    )

    is TransitionEdge -> pre.mapIndexed { i, id -> "pre $i" to id } +
        post.mapIndexed { i, id -> "post $i" to id } +
        listOfNotNull(trigger?.let { "trigger" to it })

    is Structural -> ends.mapIndexed { i, id -> "end $i" to id }

    is Scope -> listOfNotNull(parent?.let { "parent" to it })

    else -> emptyList()
}

fun Element.ends(): List<WorkId> = roles().map { it.second }
