package dev.shibasis.reaktor.cloud.cloudflare.inference

import dev.shibasis.reaktor.cloud.cloudflare.AiCompletion
import dev.shibasis.reaktor.cloud.http.long
import dev.shibasis.reaktor.cloudflare.ai.AiSpendCap
import dev.shibasis.reaktor.cloudflare.ai.SpendSession
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One account client shares reservations across gateway handles and Workers AI calls. */
class InferenceSession(
    maxRequestUsd: Double = 5.0,
    maxSessionUsd: Double = 50.0,
    maxTokens: Int = 16_384,
    private val inputReservePerThousand: Double = 0.01,
    private val outputReservePerThousand: Double = 0.05,
) {
    private val session = SpendSession(AiSpendCap(maxRequestUsd, maxSessionUsd, maxTokens))

    init {
        require(inputReservePerThousand.isFinite() && inputReservePerThousand > 0)
        require(outputReservePerThousand.isFinite() && outputReservePerThousand > 0)
    }

    val spentUsd: Double get() = session.spentUsd

    internal suspend fun complete(request: JsonObject, send: suspend (JsonObject) -> AiCompletion): AiCompletion {
        require("stream" !in request || request["stream"] == JsonPrimitive(false))
        require("n" !in request || request["n"] == JsonPrimitive(1))
        require("max_completion_tokens" !in request && "max_output_tokens" !in request)
        val limit = if ("max_tokens" in request) requireNotNull(request.long("max_tokens")) else 512L
        require(limit in 1L..session.cap.maxTokensPerRequest.toLong())
        val payload = JsonObject(request + ("max_tokens" to JsonPrimitive(limit)))
        val input = payload.toString().encodeToByteArray().size.toLong()
        val reserve = cost(input, limit)
        var charge = 0.0
        return session.reserved(reserve, { charge }) {
            val response = send(payload)
            val usage = response.usage
            charge = reserve
            check("error" !in response.body && response.body["success"] != JsonPrimitive(false)) {
                "AI provider rejected the request"
            }
            require(usage.inputTokens >= 0 && usage.outputTokens >= 0)
            require(usage.cost == null || (usage.cost.isFinite() && usage.cost >= 0))
            val prompt = usage.inputTokens.takeIf { it > 0 } ?: input
            val generated = usage.outputTokens.takeIf { it > 0 } ?: limit
            charge = usage.cost ?: cost(prompt, generated)
            session.checkUsage(charge, generated, limit.toInt())
            response
        }
    }

    private fun cost(input: Long, output: Long): Double =
        (input * inputReservePerThousand + output * outputReservePerThousand) / 1_000.0
}
