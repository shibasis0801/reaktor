@file:OptIn(dev.shibasis.reaktor.work.graph.InternalV3Api::class)

package dev.shibasis.reaktor.work.graph.analysis

import dev.shibasis.reaktor.work.graph.InternalV3Api

/** ETA keeps encounter order. Recorded scores break ties by path name, plans first prefer more steps. */
@InternalV3Api
enum class PathOrder { Encounter, Name, StepsThenName }

@InternalV3Api
data class CriticalPath<T>(val items: List<T>, val duration: Long, val cyclic: Boolean)

private class Path<T : Any>(val id: T, val previous: Path<T>?, val duration: Long) {
    val depth: Int = (previous?.depth ?: 0) + 1

    // Equal spans merge into a skip link. Tied paths can skip a long common prefix without storing its text.
    val jump: Path<T>? = previous?.let { parent ->
        val middle = parent.jump
        val above = middle?.jump
        if (middle != null && above != null && parent.depth - middle.depth == middle.depth - above.depth) {
            above
        } else {
            parent
        }
    }

    fun items(): List<T> = generateSequence(this) { it.previous }.map { it.id }.toMutableList().apply { reverse() }

    private fun at(level: Int): Path<T> {
        var current = this
        while (current.depth > level) {
            current = current.jump?.takeIf { it.depth >= level } ?: checkNotNull(current.previous)
        }
        return current
    }

    private fun precedes(other: Path<T>): Boolean {
        val commonDepth = minOf(depth, other.depth)
        var left = at(commonDepth)
        var right = other.at(commonDepth)
        if (left === right) return depth < other.depth
        while (left.previous !== right.previous) {
            val skip = left.jump !== right.jump
            left = checkNotNull(if (skip) left.jump else left.previous)
            right = checkNotNull(if (skip) right.jump else right.previous)
        }
        val a = left.id.toString()
        val b = right.id.toString()
        if ('/' in a || '/' in b) return items().joinToString("/") < other.items().joinToString("/")
        return (if (left === this) a else "$a/") < (if (right === other) b else "$b/")
    }

    fun beats(other: Path<T>?, order: PathOrder): Boolean = when {
        other == null -> true
        duration != other.duration -> duration > other.duration
        order == PathOrder.Encounter -> false
        order == PathOrder.StepsThenName && depth != other.depth -> depth > other.depth
        else -> precedes(other)
    }
}

private class Frame<T>(val id: T, val inputs: List<T>) {
    var next = 0
}

/**
 * Walk each edge once for cycle detection and once for scoring. A null path marks a node on the explicit stack.
 * Back edges contribute no duration to ETA. Consumers requiring a DAG reject the flagged result.
 * Inactive task edges still participate in cycle checks.
 */
@InternalV3Api
fun <T : Any> criticalPath(
    ids: Set<T>,
    order: PathOrder,
    duration: (T) -> Long,
    included: (T, T) -> Boolean = { _, _ -> true },
    dependencies: (T) -> List<T>,
): CriticalPath<T> {
    val paths = HashMap<T, Path<T>?>(ids.size)
    val stack = ArrayDeque<Frame<T>>()
    var cyclic = false
    fun push(id: T) {
        paths[id] = null
        stack.addLast(Frame(id, dependencies(id)))
    }
    for (id in ids) {
        if (id in paths) continue
        push(id)
        while (stack.isNotEmpty()) {
            val frame = stack.last()
            if (frame.next < frame.inputs.size) {
                val input = frame.inputs[frame.next++]
                if (input !in ids) continue
                if (input !in paths) push(input) else if (paths[input] == null) cyclic = true
            } else {
                stack.removeLast()
                paths[frame.id] = finish(frame, paths, order, duration(frame.id), included)
            }
        }
    }
    var best: Path<T>? = null
    for (id in ids) {
        val path = checkNotNull(paths[id])
        if (path.beats(best, order)) best = path
    }
    return CriticalPath(best?.items().orEmpty(), best?.duration ?: 0L, cyclic)
}

private fun <T : Any> finish(
    frame: Frame<T>,
    paths: Map<T, Path<T>?>,
    order: PathOrder,
    duration: Long,
    included: (T, T) -> Boolean,
): Path<T> {
    var best: Path<T>? = null
    for (input in frame.inputs) {
        val path = paths[input] ?: continue
        if (included(frame.id, input) && path.beats(best, order)) best = path
    }
    return Path(frame.id, best, (best?.duration ?: 0L) + duration)
}
