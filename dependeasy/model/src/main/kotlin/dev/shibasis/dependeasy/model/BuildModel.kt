package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.testing.Coverage
import dev.shibasis.dependeasy.model.testing.ProductModel
import dev.shibasis.dependeasy.model.testing.VerificationTarget
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class NodeId(val build: String, val project: String, val name: String) {
    init {
        require(build.isNotBlank() && ':' !in build)
        require(project.startsWith(":") && (project == ":" || !project.endsWith(":")))
        require(name.isNotBlank() && ':' !in name)
    }
    override fun toString() = build + project.trimEnd(':') + ":" + name
    companion object {
        fun parse(value: String): NodeId {
            val parts = value.split(':')
            require(parts.size >= 2)
            return NodeId(parts.first(), if (parts.size == 2) ":" else ":" + parts.drop(1).dropLast(1).joinToString(":"), parts.last())
        }
        fun task(build: String, path: String): NodeId = parse(build + path)
    }
}

@Serializable
data class BuildModel(
    val schema: Int = 4,
    val producer: Producer,
    val builds: List<BuildIdentity>,
    val declarations: List<DeclarationInput> = emptyList(),
    val nodes: List<Node> = emptyList(),
    val edges: List<Edge> = emptyList(),
    val omissions: List<Omission> = emptyList(),
    val products: List<ProductModel> = emptyList(),
) {
    @Transient
    @Volatile
    internal var cachedRequiredHosts: Map<NodeId, HostRequirement>? = null
}

fun BuildModel.buildOptions(id: NodeId): List<DeclarationInput> {
    require(nodes.any { it.id == id }) { "Unknown build node $id" }
    val dependencies = edges.filter { it !is Edge.OrderedAfter }.groupBy { it.from }
    val selected = mutableSetOf<NodeId>()
    fun visit(node: NodeId) {
        if (selected.add(node)) dependencies[node].orEmpty().forEach { visit(it.to) }
    }
    visit(id)
    val scopes = selected.groupBy({ it.build }, { it.project })
    return declarations.filter { input ->
        val scope = input.option?.scope
        input.kind == DeclarationInputKind.Option && scope != null && scopes[input.build]?.let {
            scope == ":" || scope == "settings" || scope in it
        } == true
    }
}

@Serializable data class Producer(val name: String = "dependeasy", val version: String)
@Serializable data class BuildIdentity(val name: String, val directory: String)
@Serializable data class DeclarationInput(val build: String, val path: String, val sha256: String, val kind: DeclarationInputKind = DeclarationInputKind.File, val option: OptionValue? = null)
@Serializable enum class DeclarationInputKind { File, Membership, Option }
@Serializable data class SourceSite(
    val build: String,
    val file: String,
    val line: Int,
    val symbol: String? = null,
    val callPath: List<SourceSite> = emptyList(),
) {
    init { require(line > 0 && file.isNotBlank()) }

    fun resolve(root: java.io.File): java.io.File = if (file.startsWith(ExternalFolders.RepositoryPrefix)) {
        ExternalFolders(root).resolve(file, "Declaration source")
    } else root.resolve(file).normalize()
}
@Serializable data class KernelRef(val className: String, val source: SourceSite? = null, val spec: KernelSpec? = null)
@Serializable enum class NodeKind { Target, Kernel, Verification, ArtifactSet, Release, Deploy, External }
@Serializable enum class Effect { Verify, Build, Develop, Deploy }
@Serializable enum class HostPlatform { Portable, Macos, Linux }
@Serializable enum class ExecutionHost { Local, Worker }
@Serializable data class HostRequirement(val platform: HostPlatform = HostPlatform.Portable, val execution: ExecutionHost? = null)

@Serializable
data class TaskOption(val name: String, val description: String, val type: OptionType,
    val allowedValues: List<String> = emptyList(), val multiple: Boolean = false)

@Serializable
data class Node(
    val id: NodeId,
    val kind: NodeKind,
    val label: String,
    val effect: Effect,
    val host: HostRequirement,
    val declaredAt: SourceSite?,
    val kernel: KernelRef?,
    val invocation: Invocation,
    val inputs: List<FileSet> = emptyList(),
    val outputs: List<FileSet> = emptyList(),
    val tools: List<ToolRef> = emptyList(),
    val additionalDeclarations: List<SourceSite> = emptyList(),
    val runner: Runner = Runner.Gradle,
    val artifactFamily: String? = null,
    val worker: WorkerRef? = null,
    val bindings: List<ServiceRef> = emptyList(),
    val environments: List<Environment> = emptyList(),
    val requirements: List<OptionRequirement> = emptyList(),
    val options: List<TaskOption> = emptyList(),
    val coverage: Coverage? = null,
    val requiredSecrets: List<String> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val verificationTarget: VerificationTarget? = null,
)

@Serializable
sealed interface Invocation {
    @Serializable data class Gradle(val tasks: List<String>) : Invocation
    @Serializable data class Command(val commands: List<List<String>>, val recipes: List<String> = emptyList()) : Invocation
}

@Serializable data class FileSet(val paths: List<String>, val kind: String? = null, val declarations: List<FileInput> = emptyList())
@Serializable data class FileInput(val kind: FileInputKind, val identity: String, val includes: List<String> = emptyList(), val excludes: List<String> = emptyList())
@Serializable enum class FileInputKind { File, Tree, Configuration, Producer, Provider, Collection }
@Serializable data class ToolRef(val name: String, val version: String)
@Serializable data class Omission(val node: NodeId?, val reason: String, val reference: String? = null)

@Serializable
sealed interface Edge {
    val from: NodeId
    val to: NodeId
    @Serializable data class Includes(override val from: NodeId, override val to: NodeId) : Edge
    @Serializable data class Consumes(override val from: NodeId, override val to: NodeId, val output: String) : Edge
    @Serializable data class After(override val from: NodeId, override val to: NodeId) : Edge
    @Serializable data class OrderedAfter(override val from: NodeId, override val to: NodeId) : Edge
}

@Serializable
data class RunReceipt(
    val schema: Int = 1,
    val run: String,
    val build: String,
    val requestedNodes: List<NodeId>,
    val requestedTasks: List<String>,
    val startedAtEpochMillis: Long,
    val finishedAtEpochMillis: Long,
    val status: ReceiptStatus,
    val tasks: List<TaskObservation> = emptyList(),
    val dryRun: Boolean = false,
    val modelDigest: String? = null,
    val modelOmission: String? = null,
    val failures: List<String> = emptyList(),
    val requestDigest: String? = null,
    val operationRunId: String? = null,
    val omissionCounts: Map<String, Int> = emptyMap(),
    val resolvedOptions: List<DeclarationInput> = emptyList(),
)
@Serializable enum class ReceiptStatus { Succeeded, Failed }
@Serializable enum class TaskOutcome { Executed, UpToDate, FromCache, Skipped, Failed }
@Serializable data class TaskObservation(val task: NodeId, val outcome: TaskOutcome, val startedAtEpochMillis: Long,
    val durationMillis: Long, val failures: List<String> = emptyList())

@Serializable data class RemoteHostsContract(val schema: Int = 2, val builds: Map<String, String>, val taskFamilies: Map<String, String>,
    val taskHosts: Map<String, HostRequirement> = emptyMap(),
    val publicOutputs: Map<String, List<String>> = emptyMap(),
    val distributionDirectories: List<String> = emptyList(),
    val bundleDirectories: List<String> = emptyList(),
    val kotlinExports: List<String> = emptyList(),
    val environment: List<String> = emptyList(),
    val outputRoots: Map<String, List<String>> = mapOf(
        "all" to listOf("outputs", "libs", "distributions", "reports", "test-results", "bin", "xcode-frameworks", "XCFrameworks", "compose", "processedResources", "classes", "resources", "agent-dist"),
        "verification" to listOf("reports", "test-results", "hangar-flows", "hangar-shards"),
        "android" to listOf("outputs", "libs", "reports", "test-results"),
        "jvm" to listOf("agent-dist", "compose", "distributions", "reports", "test-results"),
        "apple" to listOf("libs", "reports", "test-results", "bin", "xcode-frameworks", "XCFrameworks", "compose", "processedResources"),
        "agent" to listOf("agent-dist"), "metadata" to emptyList(), "web" to listOf("reports", "test-results")),
    val xcodeEnvironment: List<String> = listOf("SDK_NAME", "CONFIGURATION", "ARCHS", "CURRENT_ARCH", "TARGET_BUILD_DIR", "FRAMEWORKS_FOLDER_PATH",
        "DEVELOPER_DIR", "PLATFORM_NAME", "BUILT_PRODUCTS_DIR", "UNLOCALIZED_RESOURCES_FOLDER_PATH", "EXPANDED_CODE_SIGN_IDENTITY",
        "CODE_SIGNING_ALLOWED", "KOTLIN_FRAMEWORK_BUILD_TYPE", "ACTION", "DWARF_DSYM_FOLDER_PATH",
        "ENABLE_USER_SCRIPT_SANDBOXING", "PROJECT_FILE_PATH"),
    val taskOptions: Map<String, List<TaskOption>> = emptyMap())

private const val HOST_MASK_MACOS = 1
private const val HOST_MASK_LOCAL = 2

/**
 * Computes the effective [HostRequirement] for every declared node in [BuildModel.nodes]
 * in a single O(V + E) iterative Tarjan SCC pass (handling both DAGs and cycles identically
 * to the recursive definition, without exponential path blowup or per-edge set allocations).
 */
fun BuildModel.requiredHosts(): Map<NodeId, HostRequirement> {
    cachedRequiredHosts?.let { return it }
    if (nodes.isEmpty()) {
        return emptyMap<NodeId, HostRequirement>().also { cachedRequiredHosts = it }
    }
    val nodeCount = nodes.size
    val indexById = HashMap<NodeId, Int>(nodeCount * 2)
    for (i in 0 until nodeCount) {
        indexById[nodes[i].id] = i
    }
    var totalVertices = nodeCount
    var depEdgeCount = 0
    for (i in edges.indices) {
        val edge = edges[i]
        if (edge is Edge.OrderedAfter) continue
        depEdgeCount++
        if (indexById.putIfAbsent(edge.from, totalVertices) == null) totalVertices++
        if (indexById.putIfAbsent(edge.to, totalVertices) == null) totalVertices++
    }

    val ownMask = IntArray(totalVertices)
    for (i in 0 until nodeCount) {
        val host = nodes[i].host
        var mask = 0
        if (host.platform == HostPlatform.Macos) mask = mask or HOST_MASK_MACOS
        if (host.execution == ExecutionHost.Local) mask = mask or HOST_MASK_LOCAL
        ownMask[i] = mask
    }

    if (depEdgeCount == 0) {
        val direct = HashMap<NodeId, HostRequirement>(nodeCount * 2)
        for (i in 0 until nodeCount) {
            val node = nodes[i]
            direct[node.id] = node.host
        }
        cachedRequiredHosts = direct
        return direct
    }

    // Build flat CSR adjacency for non-OrderedAfter edges.
    val outDegree = IntArray(totalVertices)
    for (i in edges.indices) {
        val edge = edges[i]
        if (edge is Edge.OrderedAfter) continue
        outDegree[indexById.getValue(edge.from)]++
    }
    val head = IntArray(totalVertices + 1)
    for (v in 0 until totalVertices) {
        head[v + 1] = head[v] + outDegree[v]
    }
    val adjTo = IntArray(depEdgeCount)
    val cursor = head.copyOf(totalVertices)
    for (i in edges.indices) {
        val edge = edges[i]
        if (edge is Edge.OrderedAfter) continue
        val u = indexById.getValue(edge.from)
        adjTo[cursor[u]++] = indexById.getValue(edge.to)
    }

    // Iterative Tarjan SCC: each SCC pops strictly after all downstream SCCs,
    // so OR-propagating reachability masks completes in one linear O(V + E) pass.
    val disc = IntArray(totalVertices) { -1 }
    val low = IntArray(totalVertices)
    val onStack = BooleanArray(totalVertices)
    val tarjanStack = IntArray(totalVertices)
    var tarjanTop = 0

    val sccId = IntArray(totalVertices) { -1 }
    val sccMask = IntArray(totalVertices)
    var sccCount = 0
    var timer = 0

    val dfsNode = IntArray(totalVertices)
    val dfsEdge = IntArray(totalVertices)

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
                    var mask = 0
                    while (true) {
                        val w = tarjanStack[--tarjanTop]
                        onStack[w] = false
                        sccId[w] = cid
                        mask = mask or ownMask[w]
                        if (w == u) break
                    }
                    // Popped members occupy tarjanStack[tarjanTop until memberStart];
                    // all outgoing edges to other SCCs already have finalized sccId/sccMask.
                    if (mask != (HOST_MASK_MACOS or HOST_MASK_LOCAL)) {
                        for (k in tarjanTop until memberStart) {
                            val w = tarjanStack[k]
                            var e = head[w]
                            val eEnd = head[w + 1]
                            while (e < eEnd) {
                                val targetScc = sccId[adjTo[e]]
                                if (targetScc != cid && targetScc >= 0) {
                                    mask = mask or sccMask[targetScc]
                                }
                                e++
                            }
                            if (mask == (HOST_MASK_MACOS or HOST_MASK_LOCAL)) break
                        }
                    }
                    sccMask[cid] = mask
                }
                sp--
                if (sp >= 0) {
                    val parent = dfsNode[sp]
                    if (low[u] < low[parent]) low[parent] = low[u]
                }
            }
        }
    }

    val result = HashMap<NodeId, HostRequirement>(nodeCount * 2)
    for (i in 0 until nodeCount) {
        val node = nodes[i]
        val own = node.host
        val mask = sccMask[sccId[i]]
        val platform = if ((mask and HOST_MASK_MACOS) != 0) HostPlatform.Macos else own.platform
        val execution = if ((mask and HOST_MASK_LOCAL) != 0) ExecutionHost.Local else own.execution
        result[node.id] = if (platform == own.platform && execution == own.execution) own else HostRequirement(platform, execution)
    }
    cachedRequiredHosts = result
    return result
}

fun BuildModel.requiredHost(id: NodeId): HostRequirement {
    requiredHosts()[id]?.let { return it }
    // Rare path: id is not in model.nodes (e.g. foreign/edge-only NodeId or unknown id).
    val own = HostRequirement()
    var hasOutgoing = false
    for (i in edges.indices) {
        val edge = edges[i]
        if (edge !is Edge.OrderedAfter && edge.from == id) {
            hasOutgoing = true
            break
        }
    }
    if (!hasOutgoing) return own
    val known = requiredHosts()
    val prerequisites = edges.filter { it !is Edge.OrderedAfter }.groupBy { it.from }
    val visited = HashSet<NodeId>()
    val queue = ArrayDeque<NodeId>()
    visited.add(id)
    queue.addLast(id)
    var mask = 0
    while (queue.isNotEmpty() && mask != (HOST_MASK_MACOS or HOST_MASK_LOCAL)) {
        val current = queue.removeFirst()
        val resolved = known[current]
        if (resolved != null) {
            if (resolved.platform == HostPlatform.Macos) mask = mask or HOST_MASK_MACOS
            if (resolved.execution == ExecutionHost.Local) mask = mask or HOST_MASK_LOCAL
            continue
        }
        prerequisites[current].orEmpty().forEach { edge ->
            if (visited.add(edge.to)) queue.addLast(edge.to)
        }
    }
    val platform = if ((mask and HOST_MASK_MACOS) != 0) HostPlatform.Macos else own.platform
    val execution = if ((mask and HOST_MASK_LOCAL) != 0) ExecutionHost.Local else own.execution
    return if (platform == own.platform && execution == own.execution) own else HostRequirement(platform, execution)
}
