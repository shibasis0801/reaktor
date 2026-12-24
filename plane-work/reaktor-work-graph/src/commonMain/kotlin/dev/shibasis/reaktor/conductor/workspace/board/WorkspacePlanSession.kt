package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.workspace.PlanData
import dev.shibasis.reaktor.db.ObjectDatabase
import dev.shibasis.reaktor.db.core.MemoryObjectDatabase
import dev.shibasis.reaktor.work.graph.DatabaseJournal
import dev.shibasis.reaktor.work.graph.Snapshot
import dev.shibasis.reaktor.work.graph.WorkspaceGraph
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlin.reflect.KClass

fun Snapshot.readPlans(): WorkspacePlanSnapshot = WorkspacePlanSnapshot(this)

fun WorkspacePlanSnapshot.planThreads(): Set<String> =
    PlanData.documents(snapshot).map { (_, _, document) -> document.metadata.thread }.toSet()

suspend fun WorkspaceGraph.Companion.openPlanSnapshot(snapshot: Snapshot): WorkspaceGraph {
    val name = "plan-snapshot"
    val database = PlanSessionDatabase(MemoryObjectDatabase())
    DatabaseJournal.Transactions(database, name).checkpoint(snapshot, seed = true)
    return open(database, name)
}

private class PlanSessionDatabase(private val memory: MemoryObjectDatabase) : ObjectDatabase(memory.objectSerializer) {
    private val writes = Mutex()

    override suspend fun <T : Any> putRaw(storeName: String, key: String, value: T, serializer: KSerializer<T>) =
        writes.withLock { memory.put(storeName, key, value, serializer) }

    override suspend fun <T : Any> getRaw(storeName: String, key: String, type: KClass<T>, serializer: KSerializer<T>) =
        memory.get(storeName, key, type, serializer)

    override suspend fun <T : Any> getAllRaw(storeName: String, type: KClass<T>, serializer: KSerializer<T>) =
        memory.getAll(storeName, type, serializer)

    override suspend fun <T : Any> compareAndSetRaw(storeName: String, key: String, expected: T?, value: T, serializer: KSerializer<T>): Boolean =
        writes.withLock {
            @Suppress("UNCHECKED_CAST")
            val type = value::class as KClass<T>
            if (memory.get(storeName, key, type, serializer)?.value != expected) return@withLock false
            memory.put(storeName, key, value, serializer)
            true
        }

    override suspend fun deleteRaw(storeName: String, key: String) = writes.withLock { memory.delete(storeName, key) }
    override suspend fun clearRaw(storeName: String) = writes.withLock { memory.clear(storeName) }
    override suspend fun clearRaw() = writes.withLock { memory.clear() }
}
