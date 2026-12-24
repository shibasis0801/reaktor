package dev.shibasis.reaktor.exemplar.runtime

import dev.shibasis.reaktor.actor.provides
import dev.shibasis.reaktor.core.framework.reaktorDefaultDispatcher
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.exemplar.agentic.BindingPack
import dev.shibasis.reaktor.exemplar.agentic.ChangeDesk
import dev.shibasis.reaktor.exemplar.agentic.ChangeDeskKey
import dev.shibasis.reaktor.exemplar.agentic.CheckPack
import dev.shibasis.reaktor.exemplar.agentic.DeclaredEffectPack
import dev.shibasis.reaktor.exemplar.agentic.NoEnrolledPresence
import dev.shibasis.reaktor.exemplar.agentic.PackNode
import dev.shibasis.reaktor.exemplar.agentic.RELEASE_CHECKS
import dev.shibasis.reaktor.exemplar.api.TaskService
import dev.shibasis.reaktor.exemplar.model.TaskLifecycle
import dev.shibasis.reaktor.exemplar.service.TaskServer
import dev.shibasis.reaktor.exemplar.store.TaskLedger
import dev.shibasis.reaktor.exemplar.store.TaskLedgerNode
import dev.shibasis.reaktor.exemplar.store.TaskStoreNode
import dev.shibasis.reaktor.graph.Reaktor
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.Placement
import dev.shibasis.reaktor.graph.core.Subgraph
import dev.shibasis.reaktor.graph.core.bind
import dev.shibasis.reaktor.graph.core.client
import dev.shibasis.reaktor.graph.core.dependsOn
import dev.shibasis.reaktor.graph.core.export
import dev.shibasis.reaktor.graph.core.machine
import dev.shibasis.reaktor.graph.core.node.Node
import dev.shibasis.reaktor.graph.core.node.Route
import dev.shibasis.reaktor.graph.core.node.RouteBinding
import dev.shibasis.reaktor.graph.core.placement
import dev.shibasis.reaktor.graph.core.server
import dev.shibasis.reaktor.graph.core.start
import dev.shibasis.reaktor.graph.core.subgraph
import dev.shibasis.reaktor.graph.intercept
import dev.shibasis.reaktor.graph.navigation.Payload
import dev.shibasis.reaktor.portgraph.port.Offer
import dev.shibasis.reaktor.service.SpanBuffer
import dev.shibasis.reaktor.service.contract.HttpLink
import dev.shibasis.reaktor.service.contract.Spans
import dev.shibasis.reaktor.service.contract.over
import dev.shibasis.reaktor.tooling.mcp.door.PresenceVerifier
import kotlinx.coroutines.CoroutineDispatcher

/**
 * Single-file Application Graph Atlas for `reaktor-exemplar`.
 *
 * Every graph and subgraph is a proper typed Kotlin class declared in one place so humans and
 * agents can read the entire full-stack topology and Cmd+Click directly into any layer.
 */
class AppGraphs(
    database: ObjectDatabase? = null,
    mode: Placement = Placement.FullStack,
    remoteBaseUrl: String = "https://exemplar.local",
    dispatcher: CoroutineDispatcher = reaktorDefaultDispatcher,
    val spans: SpanBuffer = SpanBuffer(),
    presence: PresenceVerifier = NoEnrolledPresence,
) : Graph(label = "exemplar", dispatcher = dispatcher) {
    init {
        placement = mode
        intercept(Spans("exemplar", spans))
    }

    val tasks = subgraph { TasksGraph(it, database, remoteBaseUrl) }
    val changes = subgraph { ChangesGraph(it, presence) }

    val root: Graph get() = this
    val syncActor: TaskSyncActor? get() = tasks.client.syncActor
    val interactor: TaskBoardInteractor? get() = tasks.client.interactor
    val ledger: TaskLedger? get() = tasks.store.ledger?.ledger
    val changeDesk: ChangeDesk? get() = changes.review.desk
}

class TasksGraph(
    parent: Graph,
    database: ObjectDatabase?,
    remoteBaseUrl: String,
) : Subgraph(parent) {
    val store = subgraph { TaskStoreGraph(it, database) }
    val service = subgraph { TaskServiceGraph(it, store, remoteBaseUrl) }
    val client = subgraph { TaskClientGraph(it, service) }
    val routes = subgraph { TaskRoutesGraph(it, client) }
}

class TaskStoreGraph(
    parent: Graph,
    database: ObjectDatabase?,
) : Subgraph(parent) {
    val store: TaskStoreNode? = server {
        val db = requireNotNull(database) { "Server/FullStack placement requires an ObjectDatabase" }
        export(Node { TaskStoreNode(it, db) })
    }
    val ledger: TaskLedgerNode? = server { export(Node(::TaskLedgerNode)) }
}

class TaskServiceGraph(
    parent: Graph,
    storeGraph: TaskStoreGraph,
    remoteBaseUrl: String,
) : Subgraph(parent) {
    init {
        dependsOn(storeGraph)
    }

    val stateMachine = machine(TaskLifecycle)
    val api = export(
        bind(
            server = { TaskServer(requireNotNull(storeGraph.store).store, requireNotNull(storeGraph.ledger).ledger) },
            remote = { TaskService() over HttpLink(remoteBaseUrl) },
        ),
    )
}

class TaskClientGraph(
    parent: Graph,
    serviceGraph: TaskServiceGraph,
) : Subgraph(parent) {
    init {
        dependsOn(serviceGraph)
    }

    val syncActor: TaskSyncActor? = client { provides(TaskSyncKey, ::TaskSyncActor) }
    val interactor: TaskBoardInteractor? = client { Node(::TaskBoardInteractor) }
}

class TaskRoutesGraph(
    parent: Graph,
    clientGraph: TaskClientGraph,
) : Subgraph(parent) {
    init {
        dependsOn(clientGraph)
    }

    val list = client { Route("/tasks") { RouteBinding(Payload()) } }
    val detail = client { Route("/tasks/{id}") { RouteBinding(Payload()) } }
}

class ChangesGraph(
    parent: Graph,
    presence: PresenceVerifier,
) : Subgraph(parent) {
    val checks = subgraph { ChecksGraph(it) }
    val review = subgraph { ReviewGraph(it, checks, presence) }
}

class ChecksGraph(parent: Graph) : Subgraph(parent) {
    val binding = releasePack("binding", priority = 100, BindingPack)
    val declaredEffect = releasePack("declared-effect", priority = 50, DeclaredEffectPack)

    private fun releasePack(name: String, priority: Int, pack: CheckPack): PackNode =
        export(Node { PackNode(it, name, Offer(RELEASE_CHECKS, priority), pack) })
}

class ReviewGraph(
    parent: Graph,
    checksGraph: ChecksGraph,
    presence: PresenceVerifier,
) : Subgraph(parent) {
    init {
        dependsOn(checksGraph)
    }

    val desk: ChangeDesk? = client { provides(ChangeDeskKey) { ChangeDesk(it, presence) } }
}

fun startAppGraphs(
    database: ObjectDatabase? = null,
    placement: Placement = Placement.FullStack,
    remoteBaseUrl: String = "https://exemplar.local",
    dispatcher: CoroutineDispatcher = reaktorDefaultDispatcher,
    spans: SpanBuffer = SpanBuffer(),
    presence: PresenceVerifier = NoEnrolledPresence,
): AppGraphs {
    Reaktor.web()
    return AppGraphs(
        database = database,
        mode = placement,
        remoteBaseUrl = remoteBaseUrl,
        dispatcher = dispatcher,
        spans = spans,
        presence = presence,
    ).also { it.start() }
}
