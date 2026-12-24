package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.workspace.PlanItem
import dev.shibasis.reaktor.conductor.workspace.WorkPlan
import dev.shibasis.reaktor.conductor.workspace.plan.PlanSchedule
import dev.shibasis.reaktor.conductor.workspace.taskgraph.TaskGraphRules
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Path

@InternalWorkGraphApi
data class AgentSourceScope(
    val paths: List<String>,
    val owners: List<String>,
    val modules: List<String>,
) {
    fun overlaps(other: AgentSourceScope): Boolean =
        TaskGraphRules.overlaps(paths, other.paths) ||
            TaskGraphRules.overlaps(modules, other.owners) ||
            TaskGraphRules.overlaps(owners, other.modules)

    companion object {
        const val WaitNanos = 3_000_000_000L

        fun refs(plan: WorkPlan, item: PlanItem): List<String> = generateSequence(item) { it.parent?.let(plan::item) }
            .map { it.refs.filter(::sourceRef) }.firstOrNull { it.isNotEmpty() }.orEmpty().distinct()

        fun local(ref: String): List<String> = if (!ref.startsWith("file:")) emptyList() else
            ref.removePrefix("file:").replace('\\', '/').takeIf { it.isNotBlank() && it !in setOf("*", ".", "./") }
                ?.let { runCatching { listOf(Path.of(it).normalize().toString().replace('\\', '/')) }.getOrDefault(emptyList()) }.orEmpty()

        fun files(plan: WorkPlan, item: PlanItem, resolved: Map<String, List<String>>): List<String> =
            refs(plan, item).flatMap { resolved[it] ?: local(it) }.distinct()

        fun complete(plan: WorkPlan, item: PlanItem, resolved: Map<String, List<String>>): Boolean =
            refs(plan, item).let { refs -> refs.isNotEmpty() && refs.all { (resolved[it] ?: local(it)).isNotEmpty() } }

        fun footprint(plan: WorkPlan, item: PlanItem, resolved: Map<String, List<String>>): List<String> =
            refs(plan, item).flatMap { ref -> (resolved[ref] ?: local(ref)).let { files ->
                if (files.isEmpty()) listOf(ref) else files.map { "file:$it" }
            } }.distinct()

        private fun sourceRef(ref: String): Boolean = ref.substringBefore(':') in setOf("file", "symbol", "module")

        fun conflicts(left: List<String>, right: List<String>): Boolean {
            val sources = left.filter(::sourceRef)
            val others = right.filter(::sourceRef)
            return PlanSchedule.conflicts(sources, others) || sources.any { !it.startsWith("file:") && it in others }
        }

        private val BuildFiles = setOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle", "gradle.properties", "libs.versions.toml", "package.json")

        fun of(root: File, values: List<String>, resolve: (List<String>) -> List<String>): AgentSourceScope {
            if (values.isEmpty() || values.any { it.trim() in setOf("", "*", ".", "./") }) return AgentSourceScope(listOf("*"), emptyList(), emptyList())
            val paths = linkedSetOf<String>()
            val owners = linkedSetOf<String>()
            val modules = linkedSetOf<String>()
            values.forEach { value ->
                val path = value.trim().replace('\\', '/').substringBefore('*').trimEnd('/')
                val found = resolve(listOf(path))
                owners.addAll(found)
                if (':' in path && !File(path).isAbsolute) {
                    if (found.isEmpty()) paths.add("*") else modules.addAll(found)
                } else {
                    val file = File(path).let { if (it.isAbsolute) it else File(root, path) }.canonicalFile
                    paths.add(file.invariantSeparatorsPath)
                    if (file.name in BuildFiles) modules.addAll(found)
                }
            }
            return AgentSourceScope(paths.toList(), owners.toList(), modules.toList())
        }
    }
}
