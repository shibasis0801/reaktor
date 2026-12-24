package dev.shibasis.reaktor.code

import dev.shibasis.reaktor.core.memory.MemoryPressureLevel
import dev.shibasis.reaktor.graph.core.Graph
import dev.shibasis.reaktor.graph.core.node.BasicNode
import dev.shibasis.reaktor.portgraph.port.provides
import java.nio.file.Path

class CodeWorkspaceNode(graph: Graph, root: Path, generatedRoots: () -> Collection<Path> = { emptyList() }) : BasicNode(graph) {
    override val label = "Code intelligence"
    internal val workspace = own(CodeWorkspace(root, generatedRoots))
    val code by provides(workspace)

    init {
        onMemoryPressure { level ->
            if (level != MemoryPressureLevel.Normal) {
                workspace.trimMemory()
            }
        }
    }

    fun attachChangeEpoch(epoch: WorkspaceChangeEpoch?) {
        workspace.attachChangeEpoch(epoch)
    }
}
