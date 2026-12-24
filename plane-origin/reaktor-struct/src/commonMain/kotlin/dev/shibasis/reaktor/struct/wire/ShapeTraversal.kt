package dev.shibasis.reaktor.struct.wire

import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.spec.SlotKind

/** Iterative DFS also bounds the longest by-value path, including paths through previously visited shapes. */
internal object ShapeTraversal {
    fun valid(shapes: List<ShapeDef>, maxDepth: Int): Boolean {
        if (maxDepth < 1) return shapes.isEmpty()
        val heights = IntArray(shapes.size)
        for (root in shapes.indices) {
            if (heights[root] == 0 && !visit(root, shapes, heights, maxDepth)) return false
        }
        return true
    }

    private fun visit(root: Int, shapes: List<ShapeDef>, heights: IntArray, maxDepth: Int): Boolean {
        val stack = arrayListOf(Walk(root))
        heights[root] = VISITING
        while (stack.isNotEmpty()) {
            val walk = stack.last()
            if (walk.height > maxDepth) return false
            val fields = shapes[walk.shape].fields
            if (walk.field == fields.size) {
                heights[walk.shape] = walk.height
                stack.removeAt(stack.lastIndex)
                if (stack.isNotEmpty()) stack.last().height = maxOf(stack.last().height, walk.height + 1)
            } else {
                val field = fields[walk.field++]
                if (field.kind == SlotKind.STRUCT && !descend(field.aux - 1, stack, heights, maxDepth)) return false
            }
        }
        return true
    }

    private fun descend(child: Int, stack: MutableList<Walk>, heights: IntArray, maxDepth: Int): Boolean {
        if (child !in heights.indices || heights[child] == VISITING) return false
        if (heights[child] > 0) {
            val parent = stack.last()
            parent.height = maxOf(parent.height, heights[child] + 1)
        } else {
            if (stack.size == maxDepth) return false
            heights[child] = VISITING
            stack.add(Walk(child))
        }
        return true
    }

    private class Walk(val shape: Int, var field: Int = 0, var height: Int = 1)

    private const val VISITING = -1
}
