package dev.shibasis.reaktor.tooling.delivery

import dev.shibasis.dependeasy.model.*
import dev.shibasis.dependeasy.model.deploy.InfrastructureKind
import dev.shibasis.dependeasy.model.devices.DeviceExchange
import dev.shibasis.dependeasy.model.testing.VerificationEffect
import dev.shibasis.reaktor.tooling.SafetyClass
import dev.shibasis.reaktor.tooling.TaskKind
import java.io.File

internal object BuildDeclarations {
    const val Report = BuildModelReader.RelativePath
    const val Layout = "build/dependeasy/remote/hosts.json"
    data class Target(val node: Node, val tasks: List<String>, val kind: TaskKind, val host: HostRequirement, val safety: SafetyClass,
                      val changedDeclarations: List<String> = emptyList()) {
        val task: String get() = tasks.firstOrNull().orEmpty()
        val staleAttributes: Map<String, String> get() = if (changedDeclarations.isEmpty()) emptyMap() else mapOf(
            "buildModel" to "stale",
            "buildModelNote" to "Build model is stale: ${changedDeclarations.size} of its build files changed since the last export; planning exports it again first",
            "changedDeclarations" to changedDeclarations.joinToString("\n"),
        )
        val unavailableReason: String? get() {
            val osName = System.getProperty("os.name").lowercase()
            return when {
                node.invocation !is Invocation.Gradle -> "This adapter does not yet execute declared external invocations"
                host.platform == HostPlatform.Macos && !osName.startsWith("mac") -> "This target requires a macOS runner"
                host.platform == HostPlatform.Linux && !osName.startsWith("linux") -> "This target requires a Linux runner"
                else -> null
            }
        }
    }

    fun read(workspace: File): List<Target> {
        val root = BuildModelReader.workspaceRoot(workspace)
        if (!root.resolve(Report).isFile) return emptyList()
        val model = BuildModelReader.readAllowingStale(root)
        val changed = BuildModelReader.changedDeclarations(root, model).map { "${it.build}:${it.path}" }
        val rootBuild = model.builds.single { it.directory == "." }.name
        val hosts = model.requiredHosts()
        val safeties = computeSafeties(model)
        return model.nodes.mapIndexed { index, node ->
            val tasks = (node.invocation as? Invocation.Gradle)?.tasks.orEmpty().map {
                (if (node.id.build == rootBuild) "" else ":${node.id.build}") + it
            }
            Target(node, tasks,
                when (node.effect) {
                    Effect.Verify -> TaskKind.Check
                    Effect.Build -> TaskKind.Build
                    Effect.Develop -> TaskKind.Develop
                    Effect.Deploy -> TaskKind.Deploy
                }, hosts[node.id] ?: model.requiredHost(node.id), safeties[index], changed)
        }
    }

    private fun ownSafety(node: Node): SafetyClass = when (node.verificationTarget?.effect) {
        VerificationEffect.LiveRead -> SafetyClass.LiveRead
        VerificationEffect.NonProductionWrite -> SafetyClass.NonProductionWrite
        null -> kernelSafety(node)
    }

    private fun kernelSafety(node: Node): SafetyClass = when (val spec = node.kernel?.spec) {
        is KernelSpec.DeviceFlow, is KernelSpec.DeviceExchange -> SafetyClass.DeviceWrite

        is KernelSpec.Infrastructure -> when (spec.deployment.kind) {
            InfrastructureKind.BootstrapK3s -> SafetyClass.CredentialWrite
            InfrastructureKind.Observability -> SafetyClass.ProductionReversibleWrite
        }

        is KernelSpec.KarateSuite, is KernelSpec.K6Suite -> SafetyClass.UnknownRemoteEffect

        else -> when (node.effect) {
            Effect.Deploy -> SafetyClass.ProductionReversibleWrite
            Effect.Develop -> SafetyClass.LocalEphemeral
            Effect.Verify -> SafetyClass.ReadOnly
            Effect.Build -> SafetyClass.LocalArtifactWrite
        }
    }

    /**
     * Computes transitive max-rank [SafetyClass] across non-After/non-OrderedAfter edges
     * in O(V + E) via iterative Tarjan SCC condensation.
     */
    private fun computeSafeties(model: BuildModel): Array<SafetyClass> {
        val nodes = model.nodes
        val nodeCount = nodes.size
        if (nodeCount == 0) return emptyArray()
        val own = Array(nodeCount) { ownSafety(nodes[it]) }
        val indexById = HashMap<NodeId, Int>(nodeCount * 2)
        for (i in 0 until nodeCount) indexById[nodes[i].id] = i

        // Unknown targets in edges yield UnknownRemoteEffect (matching `byId[id] ?: return UnknownRemoteEffect`).
        val unknownIdx = nodeCount
        val outDegree = IntArray(nodeCount)
        var depEdgeCount = 0
        for (i in model.edges.indices) {
            val edge = model.edges[i]
            if (edge is Edge.After || edge is Edge.OrderedAfter) continue
            val u = indexById[edge.from] ?: continue
            outDegree[u]++
            depEdgeCount++
        }
        if (depEdgeCount == 0) return own

        val head = IntArray(nodeCount + 1)
        for (v in 0 until nodeCount) head[v + 1] = head[v] + outDegree[v]
        val adjTo = IntArray(depEdgeCount)
        val cursor = head.copyOf(nodeCount)
        for (i in model.edges.indices) {
            val edge = model.edges[i]
            if (edge is Edge.After || edge is Edge.OrderedAfter) continue
            val u = indexById[edge.from] ?: continue
            adjTo[cursor[u]++] = indexById[edge.to] ?: unknownIdx
        }

        val disc = IntArray(nodeCount) { -1 }
        val low = IntArray(nodeCount)
        val onStack = BooleanArray(nodeCount)
        val tarjanStack = IntArray(nodeCount)
        var tarjanTop = 0

        val sccId = IntArray(nodeCount) { -1 }
        val sccSafety = arrayOfNulls<SafetyClass>(nodeCount)
        var sccCount = 0
        var timer = 0

        val dfsNode = IntArray(nodeCount)
        val dfsEdge = IntArray(nodeCount)

        for (start in 0 until nodeCount) {
            if (disc[start] != -1) continue
            var sp = 0
            dfsNode[0] = start
            dfsEdge[0] = head[start]
            disc[start] = timer
            low[start] = timer++
            tarjanStack[tarjanTop++] = start
            onStack[start] = true

            while (sp >= 0) {
                val u = dfsNode[sp]
                val edgeIdx = dfsEdge[sp]
                val edgeEnd = head[u + 1]
                if (edgeIdx < edgeEnd) {
                    dfsEdge[sp] = edgeIdx + 1
                    val v = adjTo[edgeIdx]
                    if (v == unknownIdx) continue
                    if (disc[v] == -1) {
                        sp++
                        dfsNode[sp] = v
                        dfsEdge[sp] = head[v]
                        disc[v] = timer
                        low[v] = timer++
                        tarjanStack[tarjanTop++] = v
                        onStack[v] = true
                    } else if (onStack[v]) {
                        if (disc[v] < low[u]) low[u] = disc[v]
                    }
                } else {
                    if (low[u] == disc[u]) {
                        val cid = sccCount++
                        val memberStart = tarjanTop
                        var best = own[u]
                        while (true) {
                            val w = tarjanStack[--tarjanTop]
                            onStack[w] = false
                            sccId[w] = cid
                            if (own[w].rank > best.rank) best = own[w]
                            if (w == u) break
                        }
                        for (k in tarjanTop until memberStart) {
                            val w = tarjanStack[k]
                            var e = head[w]
                            val eEnd = head[w + 1]
                            while (e < eEnd) {
                                val target = adjTo[e]
                                val candidate = if (target == unknownIdx) {
                                    SafetyClass.UnknownRemoteEffect
                                } else {
                                    val targetScc = sccId[target]
                                    if (targetScc != cid && targetScc >= 0) sccSafety[targetScc] else null
                                }
                                if (candidate != null && candidate.rank > best.rank) best = candidate
                                e++
                            }
                        }
                        sccSafety[cid] = best
                    }
                    sp--
                    if (sp >= 0) {
                        val parent = dfsNode[sp]
                        if (low[u] < low[parent]) low[parent] = low[u]
                    }
                }
            }
        }
        return Array(nodeCount) { sccSafety[sccId[it]]!! }
    }
}
