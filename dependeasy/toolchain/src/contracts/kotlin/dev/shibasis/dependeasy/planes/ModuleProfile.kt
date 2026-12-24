package dev.shibasis.dependeasy.planes

/** Profiles are cumulative. New placements stay out of the smaller builds until explicitly selected. */
enum class ModuleProfile {
    Core,
    Platform,
    All,
    ;

    fun select(table: PlaneTable): List<Placement> = table.modules.filter { it.profile <= this }

    fun checkDirectories(table: PlaneTable, directories: List<String>) {
        val expected = select(table).map { "${it.plane?.folder}/${it.module}" }.toSet()
        val actual = directories.toSet()
        require(directories.size == actual.size) { "Multiple build scripts in one module directory" }
        require(expected == actual) {
            "Missing module directories ${expected - actual}, unplaced module directories ${actual - expected}"
        }
    }

    companion object {
        fun parse(value: String?): ModuleProfile = when (value) {
            null, "all", "full" -> All
            "core" -> Core
            "platform" -> Platform
            else -> error("Invalid -Preaktor.modules=$value. Expected core, platform, all or full.")
        }
    }
}

/** Literal cross-project resource and fixture paths do not appear in Gradle dependency buckets. */
object ProjectDirectoryInputs {
    private val comments = Regex("""(?s)/\*.*?\*/|//[^\n]*""")
    private val reference = Regex(
        """\bproject\(\s*["']:([\w-]+)["']\s*\)\s*\.\s*(?:projectDir|layout\.projectDirectory)\b""",
    )

    fun modules(script: String): Set<String> = reference.findAll(script.replace(comments, " "))
        .map { it.groupValues[1] }.toSet()
}

/** Declared edges, including tests, processors and native inputs, without resolving artifacts. */
class ModuleGraph(
    private val placements: List<Placement>,
    private val edges: Map<String, List<String>>,
) {
    private val modules = placements.associateBy(Placement::module)

    init {
        require(modules.size == placements.size) { "Duplicate module placement" }
        require(edges.keys == modules.keys) {
            "Missing declarations ${modules.keys - edges.keys}, unplaced modules ${edges.keys - modules.keys}"
        }
        edges.forEach { (source, dependencies) ->
            val missing = dependencies - modules.keys
            require(missing.isEmpty()) { "$source requires modules outside this profile: $missing" }
        }
    }

    fun inventory(): String = buildString {
        appendLine("module\tplane\tvisibility\tprofile\tdependencies")
        for ((name, module) in modules.toSortedMap()) {
            val dependencies = edges.getValue(name).distinct().sorted().joinToString(",")
            appendLine("$name\t${module.plane}\t${module.visibility}\t${module.profile}\t$dependencies")
        }
    }

    /** A shortest witness for every public module that requires private source. */
    fun privatePaths(): List<List<String>> = placements
        .filter { it.visibility == Visibility.Public }
        .mapNotNull { privatePath(it.module) }

    private fun privatePath(start: String): List<String>? {
        val pending = ArrayDeque<List<String>>()
        val visited = mutableSetOf(start)
        pending.add(listOf(start))
        while (pending.isNotEmpty()) {
            val path = pending.removeFirst()
            for (dependency in edges.getValue(path.last()).sorted()) {
                if (!visited.add(dependency)) continue
                val next = path + dependency
                if (modules.getValue(dependency).visibility == Visibility.Private) return next
                pending.add(next)
            }
        }
        return null
    }
}
