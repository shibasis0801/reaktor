package dev.shibasis.reaktor.db.node

import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.db.Database
import dev.shibasis.reaktor.db.core.ObjectState
import dev.shibasis.reaktor.db.core.ObjectStore
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.actor.ActorKey
import dev.shibasis.reaktor.actor.ActorNode
import dev.shibasis.reaktor.actor.MailboxPolicy
import kotlinx.coroutines.CoroutineDispatcher

abstract class StoredActorNode<M : Any>(
    graph: Graph,
    key: ActorKey<M>,
    mailboxPolicy: MailboxPolicy = MailboxPolicy(),
    dispatcher: CoroutineDispatcher = graph.coroutineDispatcher,
) : ActorNode<M>(graph, key, mailboxPolicy, dispatcher) {
    protected val objectStore: ObjectStore by lazy {
        val database = Feature.Database
            ?: error("Feature.Database must be initialized before actor '${key.name}' opens state.")

        database.store(key.storeName)
    }

    protected inline fun<reified S : Any> state(name: String = "state"): ObjectState<S> =
        objectStore.state(name)
}
