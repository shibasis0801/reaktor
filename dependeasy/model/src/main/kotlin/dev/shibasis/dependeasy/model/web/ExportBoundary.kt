package dev.shibasis.dependeasy.model.web

/** Check destination paths too. Binary files and renames may have no textual patch to scan. */
object ExportBoundary {
    private val generatedDirectories = setOf(".gradle", ".kotlin", ".idea", "node_modules", ".cxx")
    private val binaryExtensions = setOf(
        "class", "klib", "apk", "aab", "ipa", "dylib", "o", "jar", "so", "a", "wasm",
        "jks", "keystore", "p8", "p12", "mobileprovision",
    )
    private val reaktorProfile = Regex("""\bincludeReaktorModules\s*\(""")
    private const val WRAPPER = "gradle/wrapper/gradle-wrapper.jar"

    fun problems(
        declaration: ExportDeclaration,
        settings: String?,
        paths: Set<String>,
        history: Set<String>,
    ): List<String> = buildList {
        val markers = declaration.markers.map { Regex(it.pattern) }
        val wrappers = declaration.carries.map { "${it.into}/$WRAPPER" } + WRAPPER
        val privateFolders = declaration.privateModules.flatMap(ExportModule::folders)
        for (path in (paths + history).sorted()) {
            val reason = when {
                markers.any { it.containsMatchIn(path) } -> "forbidden marker"
                privateFolders.any { path == it || path.startsWith("$it/") } -> "private module"
                path !in wrappers && generated(path) -> "generated or machine-local artifact"
                else -> continue
            }
            val location = if (path in paths) "the tree" else "history"
            add("Export contains a $reason in $location (path hash ${ExportKernel.hash(path).take(16)})")
        }
        if (declaration.placed) addAll(placementProblems(declaration, settings, paths))
    }

    private fun placementProblems(
        declaration: ExportDeclaration,
        settings: String?,
        paths: Set<String>,
    ): List<String> = buildList {
        for (module in declaration.modules) {
            val scripts = module.folders.flatMap { listOf("$it/build.gradle.kts", "$it/build.gradle") }
            val count = scripts.count(paths::contains)
            if (count != 1) add("Expected one exported build script for ${module.name}, found $count")
        }
        if (declaration.privateModules.isNotEmpty() && reaktorProfile.containsMatchIn(settings.orEmpty())) {
            add("The full Reaktor profile requires private modules. Review the dependency closure before export.")
        }
    }

    private fun generated(path: String): Boolean {
        val parts = path.split('/')
        val name = parts.last()
        val parents = parts.dropLast(1).takeWhile { it != "src" }
        val localEnvironment = name == ".env" || (name.startsWith(".env.") && name != ".env.example")
        return "build" in parents || parts.any { it in generatedDirectories } || localEnvironment ||
            name == "local.properties" || name == ".copybara-forbidden-tokens" ||
            name.substringAfterLast('.', "").lowercase() in binaryExtensions
    }
}
