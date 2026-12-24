package dev.shibasis.dependeasy.planes

import java.io.File

enum class Plane {
    Origin, Data, Surface, Machines, Identity, Build, Work, Cloud, Views, Observability, Platform, Agentic;

    val uses: Set<Plane> get() = when (this) {
        Origin -> emptySet()
        Data, Surface, Machines -> setOf(Origin)
        Identity -> setOf(Origin, Data)
        Build -> setOf(Origin, Machines)
        Work -> setOf(Origin, Data, Identity)
        Cloud -> setOf(Origin, Data, Identity, Work, Build, Machines)
        Views -> setOf(Origin, Surface, Work, Build)
        Observability -> setOf(Origin, Data, Work, Machines)
        Platform -> setOf(Origin, Data, Surface, Identity, Work, Cloud, Observability)
        Agentic -> setOf(Origin, Data, Identity, Work, Build, Machines, Cloud, Observability)
    }

    val folder: String get() = "plane-" + name.lowercase()

    fun mayUse(other: Plane) = other == this || other in uses
}

enum class Visibility { Public, Private }

enum class Stage { Experimental, Beta, Stable }

enum class Move(val number: Int, val summary: String) {
    GraphTheme(1, "reaktor-graph stops using ui.themed"),
    RuntimeStores(2, "graph-runtime's PersistentActorNode.kt and utilities/RepositoryNode.kt go to Data"),
    CodeEditor(3, "reaktor-ui's code package becomes reaktor-code-editor and its ReaktorWebView adapter moves to reaktor-web"),
    ToolingSplit(4, "reaktor-tooling splits by package into the modules of its planes"),
    CloudDatabase(5, "reaktor-cloud's cloud.database goes to reaktor-databases"),
    ConductorSplit(6, "reaktor-conductor's plans, task graphs and worklog go to reaktor-work-graph"),
    SecurityCloudflare(7, "reaktor-security's jsMain Cloudflare file goes to reaktor-cloudflare"),
    UnusedDependencies(8, "reaktor-auth's dependency on reaktor-tooling becomes test-only"),
    AtlasAndEngines(9, "the Atlas and the work paper's reference engines come in");

    override fun toString() = "PLANES.md move $number ($summary)"
}

data class Placement(
    val module: String,
    val plane: Plane?,
    val visibility: Visibility,
    val stage: Stage,
    val leavesBy: Move? = null,
    val profile: ModuleProfile = ModuleProfile.All,
) {
    val described: String get() = plane?.name ?: "no plane, it leaves by PLANES.md move ${leavesBy?.number}"
}

sealed interface Finding {
    val module: String
    val described: String
}

data class Crossing(override val module: String, val plane: Plane?, val dependency: String, val dependencyPlane: Plane?) : Finding {
    override val described: String get() = "$module (${plane.label}) using $dependency (${dependencyPlane.label})"
}

data class PrivateUse(override val module: String, val dependency: String) : Finding {
    override val described: String get() = "$module (public) using $dependency (private)"
}

data class UnstableUse(override val module: String, val dependency: String, val stage: Stage) : Finding {
    override val described: String get() = "$module (stable) using $dependency (${stage.label})"
}

data class NoApiFile(override val module: String, val stage: Stage) : Finding {
    override val described: String get() = "$module (${stage.label}) without an API file"
}

data class Known(val finding: Finding, val move: Move? = null)

infix fun Finding.removedBy(move: Move) = Known(this, move)

private val Plane?.label: String get() = this?.name ?: "no plane"

private val Stage.label: String get() = name.lowercase()

open class PlaneTable(
    val build: String,
    val group: String,
    val modules: List<Placement>,
    val baseline: List<Known> = emptyList(),
    val exempt: Set<String> = emptySet(),
    val moduleExemptions: Map<String, Set<Plane>> = emptyMap(),
    val privateGroups: Set<String> = emptySet(),
) {
    private val byName by lazy { modules.associateBy { it.module } }

    fun placement(module: String): Placement? = byName[module]

    fun folder(module: String): String? = placement(module)?.plane?.folder

    fun placedDirectory(root: File, module: String): File? = folder(module)?.let { root.resolve(it).resolve(module) }
        ?.takeIf { it.resolve("build.gradle.kts").isFile || it.resolve("build.gradle").isFile }

    fun directory(root: File, module: String): File = placedDirectory(root, module) ?: root.resolve(module)

    fun crosses(module: Placement, dependency: Placement): Boolean =
        crosses(module.module, module.plane, dependency.module, dependency.plane)

    fun known(finding: Finding): Known? = baseline.firstOrNull { it.finding == finding }

    fun problems(): List<String> = buildList {
        modules.groupBy { it.module }.filterValues { it.size > 1 }.keys.forEach { add("$it is placed more than once") }
        modules.filter { (it.plane == null) != (it.leavesBy != null) }
            .forEach { add("${it.module} needs either a plane or the move it leaves by, not both") }
        (exempt - byName.keys).forEach { add("exempt module $it is not in the table") }
        (moduleExemptions.keys - byName.keys).forEach { add("exempt consumer module $it is not in the table") }
        baseline.map { it.finding }.forEach { finding ->
            val unplaced = finding.names.filterNot { it in byName }
            when {
                unplaced.isNotEmpty() -> add("the baseline lists ${finding.described}, but the table does not place ${unplaced.joinToString(" or ")}")
                finding is Crossing && finding.moved.isNotEmpty() ->
                    add("the baseline lists ${finding.described}, but the table places ${finding.moved.joinToString(" and ")}: record it with today's planes")
                !finding.breaksRule -> add("the baseline lists ${finding.described}, which breaks no rule, so it needs no entry")
            }
        }
        baseline.groupBy { it.finding }.filterValues { it.size > 1 }.keys.forEach { add("the baseline lists ${it.described} more than once") }
    }

    private fun crosses(moduleName: String?, plane: Plane?, dependency: String, dependencyPlane: Plane?): Boolean = when {
        dependency in exempt -> false
        dependencyPlane != null && moduleName != null && dependencyPlane in moduleExemptions[moduleName].orEmpty() -> false
        dependencyPlane == null -> true
        plane == null -> dependencyPlane != Plane.Origin
        else -> !plane.mayUse(dependencyPlane)
    }

    private val Crossing.moved: List<String> get() = listOf(module to plane, dependency to dependencyPlane)
        .filter { (name, recorded) -> placement(name)?.plane != recorded }.map { (name, _) -> "$name in ${placement(name)?.plane.label}" }

    private val Finding.names: List<String> get() = when (this) {
        is Crossing -> listOf(module, dependency)
        is PrivateUse -> listOf(module)
        is UnstableUse -> listOf(module, dependency)
        is NoApiFile -> listOf(module)
    }

    private val Finding.breaksRule: Boolean get() = when (this) {
        is Crossing -> crosses(module, plane, dependency, dependencyPlane)
        is PrivateUse -> true
        is UnstableUse -> stage != Stage.Stable
        is NoApiFile -> stage != Stage.Experimental
    }
}
