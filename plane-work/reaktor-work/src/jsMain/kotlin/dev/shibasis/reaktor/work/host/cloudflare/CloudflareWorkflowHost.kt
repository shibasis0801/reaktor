package dev.shibasis.reaktor.work.host.cloudflare

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.kernel.AuthContext
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.work.Run
import dev.shibasis.reaktor.work.Work
import dev.shibasis.reaktor.work.definition.CallNode
import dev.shibasis.reaktor.work.definition.Durable
import dev.shibasis.reaktor.work.definition.EachNode
import dev.shibasis.reaktor.work.definition.LoopNode
import dev.shibasis.reaktor.work.definition.SignalNode
import dev.shibasis.reaktor.work.execution.Delivery
import dev.shibasis.reaktor.work.execution.RecordedSteps
import dev.shibasis.reaktor.work.execution.Replay
import dev.shibasis.reaktor.work.run.RunLinks
import dev.shibasis.reaktor.work.run.RunRecord
import dev.shibasis.reaktor.work.run.RunState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.promise
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import okio.ByteString.Companion.encodeUtf8
import kotlin.js.Promise
import kotlin.time.Clock

typealias CloudflareWorkflowHost = WorkflowHost

class WorkflowHost(private val work: Work, private val binding: dynamic, private val lifetime: CoroutineScope) {
    suspend fun <I : Any, O : Any> start(
        workflow: Durable<I, O>, input: I, key: String, links: RunLinks = RunLinks(),
    ): Run<O> {
        val plan = work.installed(workflow)
        require(plan.nodes.none { it is CallNode<*, *> || it is EachNode<*, *> || it is LoopNode<*, *> }) {
            "Workflow '${plan.id}' runs child workflows, which Cloudflare Workflows instances do not run yet"
        }
        create(work.admit(workflow, input, key, links, awake = false))
        return work.run(workflow, key)
    }

    suspend fun <T : Any> signal(key: String, wait: SignalNode<T>, value: T, sender: AuthContext? = null) {
        val accepted = work.signal(key, wait, value, sender, wake = false)
        val encoded = json.encodeToString(wait.serializer, value)
        if (!accepted && work.store.get(work.scope, key)?.signals?.get(wait.name) != encoded) return
        deliver(key, Delivery.Signal(wait.name, encoded))
    }

    suspend fun cancel(key: String) = deliver(key, Delivery.Cancel)

    fun run(event: dynamic, step: dynamic): Promise<String> = lifetime.promise {
        val start = json.decodeFromString(RunRecord.serializer(), event.payload as String)
        require(start.scope == work.scope) { "This instance belongs to another Work scope" }
        val versions = work.versions
        val steps = WorkflowSteps(step) { signal ->
            work.store.get(start.scope, start.id)?.signals?.get(signal.name) == signal.value
        }
        val record = Replay(versions, steps, Clock.System, ::mirror, start).run()
        val result = versions.pinned(record)?.workflow?.output?.let {
            record.step(it.name).result.takeIf { record.state == RunState.Succeeded }
        }
        json.encodeToString(InstanceOutcome.serializer(), InstanceOutcome(record.state, result, record.reason))
    }

    private suspend fun create(record: RunRecord) {
        val id = instanceId(record.id)
        if (instance(id) != null) return
        val options: dynamic = js("({})")
        options.id = id
        options.params = json.encodeToString(RunRecord.serializer(), record)
        runCatchingCancellable {
            binding.create(options).unsafeCast<Promise<Any?>>().await()
        }.getOrElse { failure ->
            if (instance(id) == null) throw failure
        }
    }

    private suspend fun deliver(key: String, delivery: Delivery) {
        val instance = checkNotNull(instance(instanceId(key))) { "Run '$key' has no Workflows instance" }
        val event: dynamic = js("({})")
        event.type = DELIVERY_EVENT
        event.payload = json.encodeToString(Delivery.serializer(), delivery)
        instance.sendEvent(event).unsafeCast<Promise<Any?>>().await()
    }

    private suspend fun instance(id: String): dynamic =
        runCatchingCancellable { binding.get(id).unsafeCast<Promise<dynamic>>().await() }.getOrNull()

    private suspend fun mirror(record: RunRecord) {
        runCatchingCancellable {
            val visible = record.copy(nextWakeAtMillis = null)
            val stored = work.store.get(record.scope, record.id)
            when {
                stored == null -> work.store.admit(visible)

                record.revision > stored.revision || (record.state.finished && !stored.state.finished) ->
                    work.store.replace(
                        stored,
                        visible.copy(revision = stored.revision + 1, signals = stored.signals + visible.signals),
                    )
            }
        }.onFailure { failure ->
            Logger.w("ReaktorWork") { "The D1 mirror of run '${record.id}' is behind: ${failure.message}" }
        }
    }

    private fun instanceId(key: String) = "run-" + "${work.scope.key}\u0000$key".encodeUtf8().sha256().hex().take(48)
}

@Serializable
data class InstanceOutcome(val state: RunState, val result: String?, val reason: String?)

private class WorkflowSteps(
    private val step: dynamic,
    private val accepted: suspend (Delivery.Signal) -> Boolean,
) : RecordedSteps {
    override suspend fun <T> record(
        name: String, serializer: KSerializer<T>, limitMillis: Long, produce: suspend () -> T,
    ): T = coroutineScope {
        val attempt = this
        val config: dynamic = js("({ retries: { limit: 0, delay: 0 } })")
        config.timeout = limitMillis.toDouble()
        val recorded = step.`do`(name, config) { _: dynamic ->
            attempt.promise { json.encodeToString(serializer, produce()) }
        }
            .unsafeCast<Promise<String>>().await()
        json.decodeFromString(serializer, recorded)
    }

    override suspend fun delivery(name: String, untilMillis: Long): Delivery? {
        val options: dynamic = js("({})")
        options.type = DELIVERY_EVENT
        options.timeout = (untilMillis - currentMillis()).coerceAtLeast(SHORTEST_WAIT).toDouble()
        val delivery = runCatchingCancellable {
            val event = step.waitForEvent(name, options).unsafeCast<Promise<dynamic>>().await()
            json.decodeFromString(Delivery.serializer(), event.payload as String)
        }.getOrElse { failure ->
            if (currentMillis() + SHORTEST_WAIT >= untilMillis) null else throw failure
        }
        if (delivery !is Delivery.Signal) return delivery
        val verified = record("accepted#$name", Boolean.serializer(), 10_000L) { accepted(delivery) }
        return delivery.takeIf { verified }
    }

    private fun currentMillis() = Clock.System.now().toEpochMilliseconds()
}

private const val DELIVERY_EVENT = "reaktor-work"
private const val SHORTEST_WAIT = 1_000L
