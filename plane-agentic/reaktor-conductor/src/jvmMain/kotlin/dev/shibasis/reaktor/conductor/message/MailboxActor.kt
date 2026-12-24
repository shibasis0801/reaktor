package dev.shibasis.reaktor.conductor.message

import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.actor.PersistentActorNode
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.actor.*
import dev.shibasis.reaktor.graph.core.node.*
import dev.shibasis.reaktor.service.contract.Effect
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds

internal sealed interface MailboxCommand {
    val id: String
    data class Enqueue(override val id: String) : MailboxCommand
    data class Delivered(override val id: String) : MailboxCommand
    data class Ack(override val id: String) : MailboxCommand
    data class Attempt(override val id: String) : MailboxCommand
}

internal sealed interface MailboxEnvelope {
    data class Change(val command: MailboxCommand, val reply: Reply<MessageReceipt>) : MailboxEnvelope
    data object Tick : MailboxEnvelope
    data class Result(val id: String, val delivered: Boolean) : MailboxEnvelope
}

internal fun mailboxKey(agent: String) = actorKey<MailboxEnvelope>("messages/${digest(agent)}")

internal class MailboxActor(graph: Graph, private val agent: String, private val store: MessageStore,
    deliver: suspend (String, Message) -> Boolean) : ActorNode<MailboxEnvelope>(graph, mailboxKey(agent)) {
    private val persistent = graph.Node {
        PersistentActorNode.stateless(
            it,
            "${key.name}/receipts",
            "Mailbox $agent",
            store.receipts.storeName,
            store.state(agent),
        )
    }
    private val enqueue = persistent.transition<MessageReceipt>("enqueue", Effect.LocalArtifactWrite) { command, state ->
        val message = requireNotNull(store.get(command.id))
        require(agent in message.recipients)
        state.receipt ?: MessageReceipt(command.id, agent).also { state.receipt = it }
    }
    private val delivered = persistent.transition<MessageReceipt>("delivered", Effect.LocalArtifactWrite) { _, state ->
        val before = requireNotNull(state.receipt)
        if (before.deliveredAt != null) before else before.copy(deliveredAt = System.currentTimeMillis()).also { state.receipt = it }
    }
    private val acknowledge = persistent.transition<MessageReceipt>("ack", Effect.LocalArtifactWrite) { _, state ->
        val before = requireNotNull(state.receipt)
        val now = System.currentTimeMillis()
        if (before.readAt != null) before else before.copy(deliveredAt = before.deliveredAt ?: now, readAt = now).also { state.receipt = it }
    }
    private val attempt = persistent.transition<MessageReceipt>("attempt", Effect.LocalArtifactWrite) { _, state ->
        val before = requireNotNull(state.receipt)
        if (before.attempts >= MessageStore.MAX_DELIVERY_ATTEMPTS) {
            before
        } else {
            before.copy(attempts = before.attempts + 1, lastAttemptAt = System.currentTimeMillis()).also { state.receipt = it }
        }
    }
    private val delivery = graph.Node { DeliveryActor(it, agent, this, deliver) }
    private var nextTickAtMillis: Long? = null
    @Volatile private var lastActiveAtMillis: Long = System.currentTimeMillis()
    @Volatile private var hasPendingDelivery: Boolean = true
    private val inFlightChanges = AtomicInteger(0)
    private val inFlightDeliveries = AtomicInteger(0)

    internal fun touch(nowMillis: Long = System.currentTimeMillis()) {
        lastActiveAtMillis = nowMillis
    }

    internal fun beginChange(nowMillis: Long = System.currentTimeMillis()) {
        lastActiveAtMillis = nowMillis
        inFlightChanges.incrementAndGet()
    }

    internal fun endChange(nowMillis: Long = System.currentTimeMillis()) {
        lastActiveAtMillis = nowMillis
        inFlightChanges.decrementAndGet()
    }

    internal fun isIdle(nowMillis: Long, idleMillis: Long): Boolean =
        inFlightChanges.get() == 0 &&
            inFlightDeliveries.get() == 0 &&
            !hasPendingDelivery &&
            (nowMillis - lastActiveAtMillis) >= idleMillis

    internal fun detachChildren(ownerGraph: Graph) {
        ownerGraph.detach(delivery)
        ownerGraph.detach(persistent)
    }

    private fun backoffMillis(attempts: Int): Long = minOf(60_000L, 1_000L shl minOf(attempts, 6))

    private suspend fun scheduleNext(minDelayMillis: Long = 1_000L, force: Boolean = false) {
        val pending = store.undeliveredReceipts(agent)
        hasPendingDelivery = pending.isNotEmpty()
        if (pending.isEmpty()) {
            cancelTimer(DeliveryTimerKey)
            nextTickAtMillis = null
            return
        }
        val now = System.currentTimeMillis()
        var earliestDueAt = Long.MAX_VALUE
        for (receipt in pending) {
            val dueAt = (receipt.lastAttemptAt ?: 0L) + backoffMillis(receipt.attempts)
            if (dueAt < earliestDueAt) earliestDueAt = dueAt
        }
        val delayMillis = maxOf(minDelayMillis, (earliestDueAt - now).coerceAtLeast(0L))
        val targetAt = now + delayMillis
        val existing = nextTickAtMillis
        if (!force && existing != null && existing <= targetAt) return
        nextTickAtMillis = targetAt
        startTimer(DeliveryTimerKey, delayMillis.milliseconds, MailboxEnvelope.Tick)
    }

    override suspend fun preStart() {
        scheduleNext(minDelayMillis = 1_000L, force = true)
    }

    override suspend fun receive(message: MailboxEnvelope) {
        touch()
        when (message) {
            is MailboxEnvelope.Change -> {
                val updated = when (message.command) {
                    is MailboxCommand.Enqueue -> enqueue(message.command)
                    is MailboxCommand.Delivered -> delivered(message.command)
                    is MailboxCommand.Ack -> acknowledge(message.command)
                    is MailboxCommand.Attempt -> attempt(message.command)
                }
                message.reply.complete(updated)
                when (message.command) {
                    is MailboxCommand.Enqueue -> scheduleNext(minDelayMillis = 1_000L)
                    is MailboxCommand.Delivered, is MailboxCommand.Ack -> scheduleNext(minDelayMillis = 1_000L)
                    is MailboxCommand.Attempt -> Unit
                }
            }
            is MailboxEnvelope.Result -> {
                inFlightDeliveries.updateAndGet { if (it > 0) it - 1 else 0 }
                if (message.delivered) delivered(MailboxCommand.Delivered(message.id))
                scheduleNext(minDelayMillis = 1_000L)
            }
            MailboxEnvelope.Tick -> {
                nextTickAtMillis = null
                val pending = store.undeliveredReceipts(agent)
                if (pending.isEmpty()) {
                    hasPendingDelivery = false
                    cancelTimer(DeliveryTimerKey)
                    return
                }
                hasPendingDelivery = true
                val now = System.currentTimeMillis()
                val dueReceipts = pending.filter { receipt ->
                    receipt.attempts < MessageStore.MAX_DELIVERY_ATTEMPTS &&
                        now - (receipt.lastAttemptAt ?: 0L) >= backoffMillis(receipt.attempts)
                }
                if (dueReceipts.isNotEmpty()) {
                    dueReceipts
                        .mapNotNull { receipt -> store.get(receipt.message)?.let { ReceivedMessage(it, receipt) } }
                        .sortedWith(compareBy<ReceivedMessage> { it.message.sentAt }.thenBy { it.message.id })
                        .take(100)
                        .forEach { due ->
                            attempt(MailboxCommand.Attempt(due.message.id))
                            inFlightDeliveries.incrementAndGet()
                            delivery.send(due.message)
                        }
                }
                scheduleNext(minDelayMillis = 1_000L, force = true)
            }
        }
    }

    override suspend fun onFailure(message: MailboxEnvelope, error: Throwable) = ActorDirective.Restart

    private companion object {
        const val DeliveryTimerKey = "mailbox-delivery"
    }
}

private class DeliveryActor(graph: Graph, private val agent: String, private val mailbox: ActorRef<MailboxEnvelope>,
    private val deliver: suspend (String, Message) -> Boolean) : ActorNode<Message>(graph, actorKey("message-delivery/${digest(agent)}")) {
    override suspend fun receive(message: Message) {
        val accepted = try { kotlinx.coroutines.withTimeoutOrNull(30000) { deliver(agent, message) } == true }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        mailbox.send(MailboxEnvelope.Result(message.id, accepted))
    }
}
