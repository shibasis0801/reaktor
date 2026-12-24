package dev.shibasis.reaktor.exemplar.store

import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.exemplar.model.Task
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.NodeKind
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.provides

class TaskStore(
    private val database: ObjectDatabase,
    private val storeName: String = DEFAULT_STORE_NAME,
) {
    suspend fun list(): List<Task> =
        database.getAll(storeName, Task::class, Task.serializer()).map { it.value }

    suspend fun get(id: String): Task? =
        database.get(storeName, id, Task::class, Task.serializer())?.value

    suspend fun save(task: Task): Task =
        database.put(storeName, task.id, task, Task.serializer()).value

    companion object {
        const val DEFAULT_STORE_NAME: String = "exemplar/tasks"
    }
}

class TaskStoreNode(
    graph: Graph,
    database: ObjectDatabase,
) : BasicNode(graph) {
    override val kind: NodeKind = NodeKind.Store
    override val label: String = "task-store"

    val store: TaskStore = TaskStore(database)
    val port by provides(store)
}
