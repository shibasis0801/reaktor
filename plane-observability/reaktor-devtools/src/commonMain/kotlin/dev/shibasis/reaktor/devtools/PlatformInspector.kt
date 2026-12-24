package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.EmptyCoroutineContext

interface PlatformInspector {
    suspend fun tree(): List<SemanticsNodeFact>
    suspend fun perform(command: AgentCommand): AgentCommandResult?
}

const val MaxNodes = 2000

suspend fun <T> onMain(block: () -> T): T {
    val main = runCatching { Dispatchers.Main.also { it.isDispatchNeeded(EmptyCoroutineContext) } }.getOrNull()
    return if (main == null) block() else withContext(main) { block() }
}

suspend fun mergedTree(inspector: PlatformInspector?, registry: ElementRegistry): List<SemanticsNodeFact> {
    val registered = registry.snapshot().nodes
    val recomps = registry.recompositionSnapshot()
    val native = inspector?.tree().orEmpty()
    if (native.isEmpty()) {
        return registered.map { node ->
            val count = recomps[node.id] ?: recomps[node.testTag] ?: 0
            if (count > 0) node.copy(recompositionCount = count) else node
        }
    }
    val byKey = registered.associateBy { it.id } + registered.filter { it.testTag.isNotBlank() }.associateBy { it.testTag }
    return native.map { node ->
        val matched = byKey[node.id] ?: byKey[node.testTag]
        val count = recomps[matched?.id] ?: recomps[node.id] ?: recomps[node.testTag] ?: 0
        when {
            matched != null -> node.copy(
                graphNodeId = matched.graphNodeId.ifBlank { node.graphNodeId },
                route = matched.route.ifBlank { node.route },
                recompositionCount = count,
            )
            count > 0 -> node.copy(recompositionCount = count)
            else -> node
        }
    }
}

internal val inputActions = setOf(
    "tap", "down", "move", "up", "scroll", "type", "key", "back",
    "click", "longClick", "focus", "setText", "activate", "hit",
)

fun inputHandler(inspector: PlatformInspector?, registry: ElementRegistry): CommandHandler =
    commandHandler(AgentCapability.Input, *inputActions.toTypedArray()) { command ->
        when (command.action) {
            "hit" -> {
                val x = command.arguments["x"]?.toFloatOrNull()
                val y = command.arguments["y"]?.toFloatOrNull()
                val node = if (x == null || y == null) null else registry.hitTest(x, y)
                AgentCommandResult(command.id, node != null, node?.let { "Hit ${it.id}" } ?: "Nothing registered there", node?.id)
            }

            "activate" -> {
                val id = command.arguments["id"].orEmpty()
                val registered = registry.activation(id)
                when {
                    registered != null -> {
                        onMain(registered)
                        AgentCommandResult(command.id, true, "Activated $id")
                    }

                    else -> inspector?.perform(command.copy(action = "click"))
                        ?: AgentCommandResult(command.id, false, "Element '$id' has no action")
                }
            }

            else -> inspector?.perform(command)
                ?: AgentCommandResult(command.id, false, "This platform has no input bridge for ${command.action}")
        }
    }
