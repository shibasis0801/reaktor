@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package dev.shibasis.reaktor.work.graph.index

import dev.shibasis.reaktor.work.graph.WorkId
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlin.concurrent.atomics.AtomicReference

/** Persistent treap: each renewal copies only the search path and next-due is a left-spine lookup. */
internal class DueIndex {
    private data class Node(val id: WorkId, val at: Long, val left: Node? = null, val right: Node? = null) {
        val priority: Int = (id.slot * -1640531527).let { it xor (it ushr 16) }
    }
    private data class Schedule(val root: Node? = null, val times: PersistentMap<WorkId, Long> = persistentHashMapOf())
    private val schedule = AtomicReference(Schedule())

    fun copyFrom(source: DueIndex) = schedule.store(source.schedule.load())

    fun clear() = schedule.store(Schedule())

    fun set(id: WorkId, at: Long?) {
        while (true) {
            val before = schedule.load()
            val old = before.times[id]
            if (old == at) return
            val removed = if (old == null) before.root else remove(before.root, Node(id, old))
            val next = if (at == null) {
                Schedule(removed, before.times.remove(id))
            } else {
                Schedule(insert(removed, Node(id, at)), before.times.put(id, at))
            }
            if (schedule.compareAndSet(before, next)) return
        }
    }

    fun first(): Long? {
        var node = schedule.load().root ?: return null
        while (true) node = node.left ?: return node.at
    }

    fun through(at: Long): List<WorkId> = buildList {
        val stack = ArrayDeque<Node>()
        schedule.load().root?.let(stack::addLast)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            node.left?.let(stack::addLast)
            if (node.at > at) continue
            add(node.id)
            node.right?.let(stack::addLast)
        }
    }

    private fun compare(a: Node, b: Node): Int = compareValuesBy(a, b, Node::at, { it.id.slot })

    private fun insert(root: Node?, node: Node): Node {
        if (root == null) return node
        return if (compare(node, root) < 0) {
            val left = insert(root.left, node)
            if (left.priority <
                root.priority
            ) {
                left.copy(right = root.copy(left = left.right))
            } else {
                root.copy(left = left)
            }
        } else {
            val right = insert(root.right, node)
            if (right.priority <
                root.priority
            ) {
                right.copy(left = root.copy(right = right.left))
            } else {
                root.copy(right = right)
            }
        }
    }

    private fun remove(root: Node?, node: Node): Node? {
        root ?: return null
        val order = compare(node, root)
        return when {
            order < 0 -> root.copy(left = remove(root.left, node))
            order > 0 -> root.copy(right = remove(root.right, node))
            else -> merge(root.left, root.right)
        }
    }

    private fun merge(left: Node?, right: Node?): Node? = when {
        left == null -> right
        right == null -> left
        left.priority < right.priority -> left.copy(right = merge(left.right, right))
        else -> right.copy(left = merge(left, right.left))
    }
}
