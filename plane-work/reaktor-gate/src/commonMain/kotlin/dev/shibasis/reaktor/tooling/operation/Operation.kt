package dev.shibasis.reaktor.tooling.operation

import dev.shibasis.reaktor.service.contract.ConfirmationMode
import dev.shibasis.reaktor.service.contract.DataClassification
import dev.shibasis.reaktor.service.contract.IdempotencyMode
import dev.shibasis.reaktor.service.contract.OperationCompatibility
import dev.shibasis.reaktor.service.contract.OperationMetadata
import dev.shibasis.reaktor.service.contract.PrincipalKind
import dev.shibasis.reaktor.tooling.CallCaller
import dev.shibasis.reaktor.tooling.RunId
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.mcp.door.CallerProof
import dev.shibasis.reaktor.tooling.mcp.door.DoorApproval
import dev.shibasis.reaktor.tooling.mcp.door.GateRequest
import dev.shibasis.reaktor.tooling.mcp.door.ProductionAction
import kotlin.jvm.JvmInline
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

@Serializable
@JvmInline
value class OperationId(val value: String) {
    init {
        require(Pattern.matches(value)) { "Operation ids are lowercase domain.verb: $value" }
    }

    val domain: String get() = value.substringBefore('.')
    val verb: String get() = value.substringAfter('.')

    override fun toString() = value

    companion object {
        val Pattern = Regex("[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)+")
    }
}

@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
annotation class Subject

@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
annotation class Describe(val text: String)

@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.CLASS)
annotation class Schema(
    val minimum: Long = Long.MIN_VALUE,
    val maximum: Long = Long.MAX_VALUE,
    val nullable: Boolean = true,
    val itemsDescription: String = "",
    val openItems: Boolean = false,
    val emptyRequired: Boolean = false,
)

@Serializable
data class OperationDescriptor(
    val id: OperationId,
    val summary: String,
    val effect: SafetyClass,
    val provider: String,
    val input: JsonObject,
    val output: JsonObject? = null,
    val subject: String? = null,
    val metadata: OperationMetadata? = null,
) {
    val idempotency: IdempotencyMode? get() = metadata?.idempotency
    val dataClassification: DataClassification? get() = metadata?.dataClassification
    val confirmation: ConfirmationMode? get() = metadata?.confirmation
    val purpose: String? get() = metadata?.purpose
    val permission: String? get() = metadata?.permission
    val principal: PrincipalKind? get() = metadata?.principal
    val compatibility: OperationCompatibility? get() = metadata?.compatibility

    fun withMetadata(additional: OperationMetadata): OperationDescriptor {
        val merged = additional.mergedWith(metadata ?: OperationMetadata())
        return copy(metadata = merged.takeUnless { it.isEmpty })
    }
}

class OperationCall(
    val invocation: Invocation,
    val approval: DoorApproval? = null,
    val runId: RunId? = null,
    val superadmin: Boolean = false,
    val verifiedProof: CallerProof = CallerProof.UnsignedAgent,
)

class Operation<I, O>(
    val id: OperationId,
    val summary: String,
    val effect: SafetyClass,
    val input: KSerializer<I>,
    val output: KSerializer<O>,
    val schema: (() -> JsonObject)? = null,
    effectFor: (JsonObject, CallCaller) -> SafetyClass = { _, _ -> effect },
    val appliesOwnPlan: suspend (JsonObject, CallCaller) -> Boolean = { _, _ -> false },
    val confirmationPhraseFor: ((JsonObject) -> String?)? = null,
    val personFor: (JsonObject) -> Boolean = { false },
    val resolveSchema: (suspend () -> JsonObject)? = null,
    val productionActionFor: (JsonObject, CallCaller) -> ProductionAction = { _, _ -> ProductionAction.Ordinary },
    val metadata: OperationMetadata = OperationMetadata(),
    val run: suspend OperationCall.(I) -> O,
) {
    private val classifier = effectFor

    /** The trusted classifier's contribution before applying the declaration for the bound target. */
    fun classifiedEffect(arguments: JsonObject, caller: CallCaller): SafetyClass = classifier(arguments, caller)

    /** Dynamic classification may raise either dimension, but cannot lower the declared effect. */
    val effectFor: (JsonObject, CallCaller) -> SafetyClass = { arguments, caller ->
        effect.raisedBy(classifiedEffect(arguments, caller))
    }

    /** The host supplies the production classification and the digest of the exact invocation binding. */
    fun gateRequest(
        invocation: Invocation,
        bindingDigest: String,
        productionAction: ProductionAction,
    ): GateRequest {
        require(invocation.operation == id) { "Gate request targets ${invocation.operation}, expected $id" }
        val classified = productionActionFor(invocation.arguments, invocation.caller)
        val target = when {
            classified == ProductionAction.Ordinary -> productionAction
            productionAction == ProductionAction.Ordinary || productionAction == classified -> classified
            else -> error("Conflicting production targets for $id")
        }
        return GateRequest(effectFor(invocation.arguments, invocation.caller), bindingDigest, target)
    }

    /** A transport without an approval store must reject review, even for otherwise local actions. */
    fun requiresReview(arguments: JsonObject, caller: CallCaller): Boolean =
        personFor(arguments) || confirmationPhraseFor?.invoke(arguments) != null ||
            productionActionFor(arguments, caller) != ProductionAction.Ordinary ||
            metadata.confirmation?.let { it != ConfirmationMode.None } == true ||
            metadata.principal in setOf(PrincipalKind.Operator, PrincipalKind.Owner)

    fun isUnreviewedRead(arguments: JsonObject, caller: CallCaller): Boolean =
        effectFor(arguments, caller) == SafetyClass.ReadOnly && !requiresReview(arguments, caller)

    val subject: String? get() = input.descriptor.subject()

    fun describe(provider: String): OperationDescriptor {
        check(resolveSchema == null) { "$id requires a suspending description" }
        return descriptor(provider, schema?.invoke() ?: input.descriptor.jsonSchema())
    }

    suspend fun describeResolved(provider: String): OperationDescriptor =
        resolveSchema?.let { descriptor(provider, it()) } ?: describe(provider)

    fun withMetadata(additional: OperationMetadata): Operation<I, O> = Operation(
        id = id,
        summary = summary,
        effect = effect,
        input = input,
        output = output,
        schema = schema,
        effectFor = classifier,
        appliesOwnPlan = appliesOwnPlan,
        confirmationPhraseFor = confirmationPhraseFor,
        personFor = personFor,
        resolveSchema = resolveSchema,
        productionActionFor = productionActionFor,
        metadata = additional.mergedWith(metadata),
        run = run,
    )

    private fun descriptor(provider: String, inputSchema: JsonObject) = OperationDescriptor(
        id = id,
        summary = summary,
        effect = effect,
        provider = provider,
        input = inputSchema,
        output = output.descriptor.jsonSchema().takeIf { it.isNotEmpty() },
        subject = subject,
        metadata = metadata.takeUnless { it.isEmpty },
    )

    suspend fun execute(call: OperationCall, arguments: JsonObject, json: Json): JsonElement {
        val decoded = try {
            json.decodeFromJsonElement(input, arguments)
        } catch (invalid: IllegalArgumentException) {
            throw InvalidArguments(invalid)
        }
        return json.encodeToJsonElement(output, call.run(decoded))
    }
}

class InvalidArguments(cause: IllegalArgumentException) : IllegalArgumentException(cause.message, cause)

inline fun <reified I, reified O> operation(
    id: String,
    summary: String,
    effect: SafetyClass = SafetyClass.ReadOnly,
    metadata: OperationMetadata = OperationMetadata(),
    noinline run: suspend OperationCall.(I) -> O,
) = Operation(OperationId(id), summary, effect, serializer<I>(), serializer<O>(), metadata = metadata, run = run)

fun rawOperation(
    id: String,
    summary: String,
    effect: SafetyClass,
    schema: () -> JsonObject,
    effectFor: (JsonObject, CallCaller) -> SafetyClass = { _, _ -> effect },
    run: suspend OperationCall.(JsonObject) -> JsonElement,
) = Operation(
    OperationId(id), summary, effect, JsonObject.serializer(), JsonElement.serializer(),
    schema, effectFor, run = run,
)

@Serializable
data class Invocation(
    val operation: OperationId,
    val arguments: JsonObject = JsonObject(emptyMap()),
    val caller: CallCaller = CallCaller(),
    val requestId: String? = null,
)

@Serializable
data class InvocationReference(
    val operation: OperationId,
    val requestId: String?,
    val workspace: String,
    val run: String? = null,
)

@Serializable
sealed interface Outcome {
    val reference: InvocationReference?

    @Serializable
    @SerialName("completed")
    data class Completed(val result: JsonElement, override val reference: InvocationReference? = null) : Outcome

    @Serializable
    @SerialName("approval-required")
    data class ApprovalRequired(
        val approval: String,
        val effect: SafetyClass,
        val expiresAtEpochMillis: Long,
        override val reference: InvocationReference? = null,
        val confirmationPhrase: String? = null,
        val proofBinding: String? = null,
    ) : Outcome

    @Serializable
    @SerialName("denied")
    data class Denied(
        val approval: String,
        val by: String?,
        override val reference: InvocationReference? = null,
    ) : Outcome

    @Serializable
    @SerialName("refused")
    data class Refused(
        val effect: SafetyClass,
        val reason: String,
        override val reference: InvocationReference? = null,
    ) : Outcome

    @Serializable
    @SerialName("failed")
    data class Failed(
        val message: String,
        val code: String? = null,
        override val reference: InvocationReference? = null,
    ) : Outcome
}

fun Outcome.withReference(reference: InvocationReference): Outcome = when (this) {
    is Outcome.Completed -> copy(reference = reference)
    is Outcome.ApprovalRequired -> copy(reference = reference)
    is Outcome.Denied -> copy(reference = reference)
    is Outcome.Refused -> copy(reference = reference)
    is Outcome.Failed -> copy(reference = reference)
}

@Serializable
data class CatalogQuery(
    @Describe("Words that must all appear in the id or summary") val query: String? = null,
    @Describe("Only operations in this domain, the part of the id before the first dot") val domain: String? = null,
)

@Serializable
data class CatalogEntry(
    val id: OperationId,
    val summary: String,
    val effect: SafetyClass,
    val provider: String,
    val subject: String? = null,
    val prefer: OperationId? = null,
)

@Serializable
enum class Access { Allowed, Ask, Refused }

@Serializable
data class OperationAccess(
    val id: OperationId,
    val summary: String,
    val effect: SafetyClass,
    val provider: String,
    val seats: Map<String, Access>,
)

@Serializable
data class DescribeRequest(@Subject val operation: OperationId)

val OperationJson = Json {
    ignoreUnknownKeys = false
    encodeDefaults = true
    explicitNulls = false
}
