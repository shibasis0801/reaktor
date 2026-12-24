package dev.shibasis.reaktor.conductor.message

import app.cash.sqldelight.db.SqlDriver
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.actor.*
import dev.shibasis.reaktor.graph.core.node.*
import dev.shibasis.reaktor.graph.remote
import dev.shibasis.reaktor.graph.serve
import dev.shibasis.reaktor.service.contract.LocalLink
import dev.shibasis.reaktor.service.contract.over
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class MessageRuntime(
    val graph: Graph,
    database: ObjectDatabase,
    private val resolve: suspend (MessageRecipient) -> List<String>,
    driver: SqlDriver? = null,
    tableName: String? = null,
    private val deliver: suspend (String, Message) -> Boolean,
) {
    val store = MessageStore(database, driver, tableName)
    private val mailboxes = LinkedHashMap<String, MailboxActor>(16, 0.75f, true)
    private val maintenanceStarted = AtomicBoolean(false)

    @Synchronized
    private fun mailbox(agent: String): MailboxActor = mailboxes.getOrPut(agent) {
        graph.provides(mailboxKey(agent)) { MailboxActor(it, agent, store, deliver) }
    }.also { it.touch() }

    @Synchronized
    private fun acquireMailboxForChange(agent: String): MailboxActor = mailbox(agent).also { it.beginChange() }

    private suspend fun change(agent: String, command: MailboxCommand): MessageReceipt {
        val actor = acquireMailboxForChange(agent)
        return try {
            actor.ask { MailboxEnvelope.Change(command, it) }
        } finally {
            actor.endChange()
        }
    }

    @Synchronized
    fun trimIdle(
        idleMillis: Long = DEFAULT_IDLE_MILLIS,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        if (mailboxes.isEmpty()) return 0
        val evicted = ArrayList<MailboxActor>()
        val iterator = mailboxes.entries.iterator()
        while (iterator.hasNext()) {
            val actor = iterator.next().value
            if (actor.isIdle(nowMillis, idleMillis)) {
                iterator.remove()
                evicted.add(actor)
            }
        }
        if (mailboxes.size > MAX_CACHED_MAILBOXES) {
            val overflowIterator = mailboxes.entries.iterator()
            while (overflowIterator.hasNext() && mailboxes.size > MAX_CACHED_MAILBOXES) {
                val actor = overflowIterator.next().value
                if (actor.isIdle(nowMillis, 0L)) {
                    overflowIterator.remove()
                    evicted.add(actor)
                }
            }
        }
        for (actor in evicted) {
            runCatching { graph.detach(actor) }
            runCatching { actor.detachChildren(graph) }
        }
        return evicted.size
    }

    private val router = graph.provides(actorKey<Routing>("message-router")) { object : ActorNode<Routing>(it, actorKey("message-router")) {
        override suspend fun preStart() {
            val startedAt = System.currentTimeMillis()
            store.unreceipted().forEach { change(it.agent, MailboxCommand.Enqueue(it.id)) }
            store.markReconciled(startedAt)
            store.undelivered().forEach(::mailbox)
            startMaintenance()
        }
        override suspend fun receive(message: Routing) {
            try {
                val draft = message.draft
                val id = digest("${draft.from}\u0000${draft.requestId}")
                val prior = store.get(id)
                val recipients = prior?.recipients ?: resolve(draft.to).distinct().sorted().also {
                    require(it.isNotEmpty() && it.size <= 100 && it.all { agent -> agent.isNotBlank() && agent.length <= 2000 }) { "Message recipient has no agents" }
                }
                draft.replyTo?.let { reply ->
                    val parent = requireNotNull(store.get(reply)) { "Unknown message being answered" }
                    require(draft.from == parent.request.from || draft.from in parent.recipients) { "Reply author cannot read the parent message" }
                }
                val value = store.accept(Message(id, draft, recipients, System.currentTimeMillis()))
                value.recipients.forEach { change(it, MailboxCommand.Enqueue(value.id)) }
                message.reply.complete(value)
            } catch (error: IllegalArgumentException) {
                message.reply.fail(error)
            }
        }
        override suspend fun onFailure(message: Routing, error: Throwable) = ActorDirective.Restart
    } }

    private fun startMaintenance() {
        if (!maintenanceStarted.compareAndSet(false, true)) return
        graph.coroutineScope.launch {
            try {
                store.backfillIndexesInBackground()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (!isActive) return@launch
            }
            delay(INITIAL_PRUNE_DELAY_MILLIS)
            while (isActive) {
                try {
                    trimIdle()
                    store.pruneRetention()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    if (!isActive) return@launch
                }
                delay(PRUNE_INTERVAL_MILLIS)
            }
        }
        graph.coroutineScope.launch {
            while (isActive) {
                delay(IDLE_TRIM_INTERVAL_MILLIS)
                runCatching { trimIdle() }
            }
        }
    }

    private suspend fun read(ref: MessageRef): ReceivedMessage {
        val message = requireNotNull(store.get(ref.id)) { "Unknown message" }
        require(ref.agent in message.recipients) { "Message is outside this agent's mailbox" }
        return ReceivedMessage(message, requireNotNull(store.receipt(ref)))
    }

    private val server = object : MessageApi() {
        override val send = super.send.handle { draft -> router.ask<Message> { Routing(draft, it) } }
        override val inbox = super.inbox.handle(store::inbox)
        override val page = super.page.handle(store::page)
        override val read = super.read.handle { read(it) }
        override val ack = super.ack.handle { ref -> read(ref); change(ref.agent, MailboxCommand.Ack(ref.id)) }
        override val thread = super.thread.handle { ref ->
            val root = read(ref).message
            store.thread(root, ref.agent)
        }
    }
    val served = graph.serve(server)
    val api = (MessageApi() over LocalLink(requireNotNull(served.served))).also { graph.remote(it) }
    suspend fun delivered(ref: MessageRef): MessageReceipt { read(ref); return change(ref.agent, MailboxCommand.Delivered(ref.id)) }

    companion object {
        const val DEFAULT_IDLE_MILLIS = 10L * 60L * 1000L
        const val MAX_CACHED_MAILBOXES = 64
        private const val INITIAL_PRUNE_DELAY_MILLIS = 60_000L
        private const val PRUNE_INTERVAL_MILLIS = 30L * 60L * 1000L
        private const val IDLE_TRIM_INTERVAL_MILLIS = 5L * 60L * 1000L
    }
}

private data class Routing(val draft: SendMessage, val reply: Reply<Message>)
