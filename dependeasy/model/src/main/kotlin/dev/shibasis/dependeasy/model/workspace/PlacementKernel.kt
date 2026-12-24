package dev.shibasis.dependeasy.model.workspace

import dev.shibasis.dependeasy.planes.Crossing
import dev.shibasis.dependeasy.planes.Finding
import dev.shibasis.dependeasy.planes.Known
import dev.shibasis.dependeasy.planes.NoApiFile
import dev.shibasis.dependeasy.planes.Placement
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.PrivateUse
import dev.shibasis.dependeasy.planes.Stage
import dev.shibasis.dependeasy.planes.UnstableUse
import dev.shibasis.dependeasy.planes.Visibility
import java.io.File

data class ModuleEdge(val dependency: String, val configuration: String) {
    val test: Boolean get() = configuration.split(camelCase).any { it.equals("test", ignoreCase = true) }

    override fun toString() = "$dependency|$configuration"

    companion object {
        private val camelCase = Regex("(?<=[a-z0-9])(?=[A-Z])")

        fun parse(value: String) = ModuleEdge(value.substringBefore('|'), value.substringAfter('|'))
    }
}

data class PlacementReport(val violations: List<String>, val known: List<String>, val stale: List<String>, val entries: List<String>)

object PlacementKernel {
    private class Observed(val finding: Finding, val use: String, val rule: String)

    fun report(table: PlaneTable, module: String, edges: List<ModuleEdge>, apiFile: Boolean): PlacementReport {
        val self = table.placement(module) ?: return PlacementReport(emptyList(), emptyList(), emptyList(), emptyList())
        val observed = observe(table, self, edges, apiFile)
        val fresh = observed.filter { table.known(it.finding) == null }
        return PlacementReport(
            violations = fresh.map { "${it.use}: ${it.rule}." },
            known = observed.mapNotNull { seen -> table.known(seen.finding)?.let { "${seen.use}: ${it.reason}." } },
            stale = table.baseline.filter { entry -> entry.finding.module == module && observed.none { it.finding == entry.finding } }
                .map { "The baseline lists ${it.finding.described}${it.until}, but that no longer happens: delete its entry." },
            entries = fresh.map { "Known(${it.finding.source})," })
    }

    fun verify(table: PlaneTable, module: String, edges: List<ModuleEdge>, apiFile: Boolean, result: File,
               lifecycle: (String) -> Unit, warn: (String) -> Unit) {
        result.delete()
        val report = report(table, module, edges, apiFile)
        report.known.forEach(lifecycle)
        report.stale.forEach(warn)
        check(report.violations.isEmpty()) {
            (listOf("$module breaks the module rules of PLANES.md:") + report.violations.map { "  $it" } +
                "Fix each one, or record it as known in the baseline of ${table::class.simpleName}:" +
                report.entries.map { "  $it" }).joinToString("\n")
        }
        result.parentFile.mkdirs()
        result.writeText((listOf("verified") + report.known).joinToString("\n", postfix = "\n"))
    }

    private fun observe(table: PlaneTable, self: Placement, edges: List<ModuleEdge>, apiFile: Boolean): List<Observed> = buildList {
        val module = self.module
        if (self.stage != Stage.Experimental && !apiFile)
            add(Observed(NoApiFile(module, self.stage), "$module is ${self.stage.label} and carries no API file",
                "run ./gradlew :$module:updateKotlinAbi and commit its api folder"))
        edges.groupBy { table.moduleOf(it.dependency) }.toSortedMap().forEach { (dependency, uses) ->
            if (dependency == module) return@forEach
            val target = table.placement(dependency)
            if (self.visibility == Visibility.Public && table.isPrivate(dependency, target))
                add(Observed(PrivateUse(module, dependency), "$module (public) uses $dependency (private) through ${uses.through()}",
                    "a public module never depends on a private one"))
            val main = uses.filterNot { it.test }
            if (target == null || dependency in table.exempt || main.isEmpty()) return@forEach
            if (self.stage == Stage.Stable && target.stage != Stage.Stable)
                add(Observed(UnstableUse(module, dependency, target.stage),
                    "$module (stable) uses $dependency (${target.stage.label}) through ${main.through()}",
                    "a stable module depends only on stable modules"))
            if (table.crosses(self, target))
                add(Observed(Crossing(module, self.plane, dependency, target.plane),
                    "$module (${self.described}) uses $dependency (${target.described}) through ${main.through()}",
                    rule(self, target)))
        }
    }

    private val Known.reason: String get() = when {
        move == null -> "recorded in the baseline"
        finding is Crossing -> "a planned crossing that $move removes"
        else -> "recorded in the baseline until $move"
    }

    private val Known.until: String get() = move?.let { " until $it" }.orEmpty()

    private val Finding.source: String get() = when (this) {
        is Crossing -> "Crossing(\"$module\", ${plane?.name}, \"$dependency\", ${dependencyPlane?.name})"
        is PrivateUse -> "PrivateUse(\"$module\", \"$dependency\")"
        is UnstableUse -> "UnstableUse(\"$module\", \"$dependency\", ${stage.name})"
        is NoApiFile -> "NoApiFile(\"$module\", ${stage.name})"
    }

    private val Stage.label get() = name.lowercase()

    private fun List<ModuleEdge>.through() = map { it.configuration }.distinct().sorted().joinToString()

    private fun PlaneTable.moduleOf(dependency: String): String =
        dependency.removePrefix("$group:").takeIf { it != dependency && placement(it) != null } ?: dependency

    private fun PlaneTable.isPrivate(dependency: String, target: Placement?): Boolean =
        target?.visibility == Visibility.Private || target == null && dependency.substringBefore(':', "").let { group ->
            group.isNotEmpty() && privateGroups.any { group == it || group.startsWith("$it.") }
        }

    private fun rule(module: Placement, dependency: Placement): String {
        val plane = module.plane
        return when {
            dependency.plane == null -> "no module may use one without a plane"
            plane == null -> "a module without a plane may use only Origin"
            plane.uses.isEmpty() -> "$plane may use nothing"
            else -> "$plane may use ${plane.uses.sorted().words()}"
        }
    }

    private fun List<Plane>.words() = if (size == 1) single().name else dropLast(1).joinToString() + " and " + last().name
}
