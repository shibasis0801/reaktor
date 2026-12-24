package dev.shibasis.reaktor.service.contract

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.framework.kSerializer
import dev.shibasis.reaktor.service.HttpFailure
import dev.shibasis.reaktor.service.Response
import dev.shibasis.reaktor.service.kernel.CallOutcome
import dev.shibasis.reaktor.service.kernel.ServiceKernel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration

sealed class CallFailure(message: String, cause: Throwable? = null) : RuntimeException(message, cause) {
    abstract val status: Int

    var answer: Response? = null
        internal set
}

class Rejected(
    override val status: Int,
    message: String,
    val problem: JsonElement? = null,
    cause: Throwable? = null,
) : CallFailure(message, cause) {
    init {
        require(status in 400..499) { "A rejection is a 4xx answer, not $status" }
    }

    inline fun <reified P> problemAs(): P? = problem?.let { runCatching { json.decodeFromJsonElement(kSerializer<P>(), it) }.getOrNull() }
}

/**
 * The call was not answered because something was unavailable. [notExecuted] is true when the
 * server or the transport refused before the operation ran — no connection, a deadline already
 * past, a server that shed it at admission — so repeating it cannot repeat an effect. Without that
 * evidence only an operation that is retriable on its own may be retried.
 */
class Unavailable(
    message: String,
    override val status: Int = 503,
    val retryAfter: Duration? = null,
    cause: Throwable? = null,
    val notExecuted: Boolean = false,
) : CallFailure(message, cause) {
    /** The same refusal, now known to have happened before the operation ran. */
    fun beforeRunning(): Unavailable =
        if (notExecuted) this else Unavailable(message.orEmpty(), status, retryAfter, this, notExecuted = true)
}

class OutcomeUnknown(
    message: String,
    override val status: Int = 504,
    cause: Throwable? = null,
) : CallFailure(message, cause)

class ContractDrift(
    message: String,
    override val status: Int,
    cause: Throwable? = null,
) : CallFailure(message, cause)

inline fun <reified P> reject(problem: P, status: Int = 409, message: String = "Rejected"): Nothing =
    throw Rejected(status, message, kSerializer<P>().let { json.encodeToJsonElement(it, problem).tagged(it.descriptor) })

fun reject(status: Int, message: String): Nothing = throw Rejected(status, message)

sealed interface Outcome<out T> {
    data class Success<T>(val value: T) : Outcome<T>
    data class Rejection(val failure: Rejected) : Outcome<Nothing>
    data class Failure(val failure: Unavailable) : Outcome<Nothing>
    data class Unknown(val failure: CallFailure) : Outcome<Nothing>

    val valueOrNull: T? get() = (this as? Success<T>)?.value
}

suspend fun <T> outcome(block: suspend () -> T): Outcome<T> = try {
    Outcome.Success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Throwable) {
    when (val classified = failure.asCallFailure()) {
        is Rejected -> Outcome.Rejection(classified)
        is Unavailable -> Outcome.Failure(classified)
        is OutcomeUnknown, is ContractDrift -> Outcome.Unknown(classified)
    }
}

fun Throwable.asCallFailure(): CallFailure = when (this) {
    is CallFailure -> this
    is HttpFailure -> if (statusCode.code in 400..499) Rejected(statusCode.code, message ?: statusCode.name, cause = this)
        else OutcomeUnknown(message ?: statusCode.name, statusCode.code, this)
    else -> OutcomeUnknown(message ?: this::class.simpleName ?: "failed", 500, this)
}

internal fun statusOf(result: Any?, fallback: Int): Int = (result as? Response)?.transportStatusCode?.code ?: fallback

class Reply(val status: Int, val body: JsonObject, val retryAfter: Duration? = null) {
    companion object {
        const val Error = "error"
        const val Problem = "problem"

        fun of(status: Int, message: String, problem: JsonElement? = null, retryAfter: Duration? = null) = Reply(
            status,
            JsonObject(buildMap {
                put(Error, JsonPrimitive(message))
                if (problem != null && problem !is JsonNull) put(Problem, problem)
            }),
            retryAfter,
        )
    }
}

/** How much of a failure a service tells its callers. */
enum class FailureDisclosure {
    /** The status and a generic word only, for surfaces where a reason would help an attacker. */
    StatusOnly,

    /**
     * Deliberate rejections keep their message and typed problem — they are part of the contract —
     * while every unexpected failure is answered generically. The default.
     */
    Rejections,

    /** Every failure's own message, unexpected ones included. For development and trusted callers. */
    Everything,
}

fun Throwable.reply(subject: String): Reply = reply(subject, FailureDisclosure.Everything)

internal fun Throwable.reply(subject: String, disclosure: FailureDisclosure): Reply {
    val detail = message.takeIf { disclosure == FailureDisclosure.Everything }
    return when (this) {
        is Rejected -> rejection(disclosure)
        is Unavailable -> Reply.of(status, detail ?: "Unavailable", retryAfter = retryAfter)
        is OutcomeUnknown -> Reply.of(status, detail ?: "Outcome unknown")
        is ContractDrift -> Reply.of(502, detail ?: "Contract drift")
        is HttpFailure -> legacy(disclosure)
        else -> unhandled(subject, disclosure)
    }
}

/** A 4xx [HttpFailure] is a deliberate refusal, disclosed like [Rejected]; a 5xx one is unexpected. */
private fun HttpFailure.legacy(disclosure: FailureDisclosure): Reply {
    val deliberate = statusCode.code in 400..499 && disclosure == FailureDisclosure.Rejections
    val shown = deliberate || disclosure == FailureDisclosure.Everything
    return Reply.of(statusCode.code, message.takeIf { shown } ?: statusCode.name)
}

/** An unexpected failure is logged with full details only when disclosure allows, and answered generically. */
private fun Throwable.unhandled(subject: String, disclosure: FailureDisclosure): Reply {
    val logged = takeIf { disclosure == FailureDisclosure.Everything }
    Logger.e(logged) { "Unhandled failure serving $subject" }
    return Reply.of(500, "Internal server error")
}

private fun Rejected.rejection(disclosure: FailureDisclosure): Reply =
    if (disclosure == FailureDisclosure.StatusOnly) {
        Reply.of(status, "Rejected")
    } else {
        Reply.of(status, message ?: "Rejected", problem)
    }

fun failureOf(
    status: Int,
    body: JsonElement?,
    subject: String,
    retryAfter: Duration? = null,
    notExecuted: Boolean = false,
): CallFailure {
    val reply = body as? JsonObject
    val message = (reply?.get(Reply.Error) as? JsonPrimitive)?.content ?: "$subject answered $status"
    return when (ServiceKernel.select().classify(status)) {
        CallOutcome.Failure -> Unavailable(message, status, retryAfter, notExecuted = notExecuted)
        CallOutcome.Rejection -> Rejected(status, message, reply?.get(Reply.Problem))
        CallOutcome.Success, CallOutcome.Unknown -> OutcomeUnknown(message, status)
    }
}
