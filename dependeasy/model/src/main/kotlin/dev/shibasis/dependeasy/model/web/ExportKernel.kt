package dev.shibasis.dependeasy.model.web

import dev.shibasis.dependeasy.model.BuildModelReader
import dev.shibasis.dependeasy.model.ReceiptStatus
import dev.shibasis.dependeasy.model.Workspace
import dev.shibasis.dependeasy.planes.Plane
import dev.shibasis.dependeasy.planes.PlaneTable
import dev.shibasis.dependeasy.planes.Visibility
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Paths

object ExportKernel {
    private val json get() = BuildModelReader.json
    private val label = Regex("^${ExportProtocol.OriginLabel}: ([0-9a-f]{40,64})\\s*$", RegexOption.MULTILINE)
    private val quiet = mapOf("GIT_TERMINAL_PROMPT" to "0")
    const val MessagePath = "commit message"
    const val IdentityPath = "commit identity"

    val DefaultMarkers = listOf(
        ExportMarker("agent-session", "local_[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"),
        ExportMarker("agent-thread", "\\b(?:claude|codex|gemini):[0-9a-f]{8}(?:-[0-9a-f]{4}){0,3}(?:-[0-9a-f]{12})?"),
        ExportMarker("home-path", "/Users/[A-Za-z0-9._-]+/"),
    )

    val Containers: List<String> get() = Plane.entries.map { it.folder }

    fun modules(table: PlaneTable, visibility: Visibility): List<ExportModule> = table.modules.filter { it.visibility == visibility }
        .map { ExportModule(it.module, listOfNotNull(it.module, it.plane?.let { plane -> "${plane.folder}/${it.module}" })) }

    data class SourceEntry(val path: String, val type: String)

    data class Classified(val included: List<SourceEntry>, val leftOut: List<ExportLeftOut>, val unplaced: List<String>)

    fun classify(declaration: ExportDeclaration, top: List<SourceEntry>, children: (String) -> List<SourceEntry>): Classified {
        val included = mutableListOf<SourceEntry>()
        val leftOut = mutableListOf<ExportLeftOut>()
        val unplaced = mutableListOf<String>()
        val public = declaration.modules.flatMap { it.folders }.toSet()
        val private = declaration.privateModules.flatMap { it.folders }.toSet()
        val files = (declaration.files + listOfNotNull(declaration.submodules)).map { it.trimEnd('/') }.toSet()
        fun place(entry: SourceEntry, nested: Boolean) {
            when {
                excluded(declaration, entry.path) -> leftOut += ExportLeftOut(entry.path, "excluded")
                declaration.placed && entry.path in private -> leftOut += ExportLeftOut(entry.path, "private module")
                !declaration.placed || entry.path in public || entry.path in files -> included += entry
                !nested && entry.type == "tree" && entry.path in declaration.containers -> children(entry.path).forEach { place(it, true) }
                else -> unplaced += entry.path
            }
        }
        top.forEach { place(it, false) }
        return Classified(included.sortedBy { it.path }, leftOut.sortedBy { it.path }, unplaced.sorted())
    }

    private fun excluded(declaration: ExportDeclaration, path: String) = declaration.excludes.any { pattern ->
        val plain = pattern.trimEnd('/')
        plain == path || (plain.startsWith("**/") && plain.removePrefix("**/") == path.substringAfterLast('/'))
    }

    fun exclusionGlobs(pattern: String): List<String> {
        val folder = pattern.endsWith("/")
        val plain = pattern.trimEnd('/')
        val forms = if (plain.startsWith("**/")) listOf(plain, plain.removePrefix("**/")) else listOf(plain)
        return forms.flatMap { form ->
            when {
                folder -> listOf("$form/**")
                form.any { it in "*?[{" } -> listOf(form)
                else -> listOf(form, "$form/**")
            }
        }
    }

    data class Globs(val includes: List<String>, val excludes: List<String>)

    fun originGlobs(declaration: ExportDeclaration, included: List<SourceEntry>): Globs {
        val roots = listOf(declaration.source) + declaration.carries.map { it.from }
        val includes = included.map { if (it.type == "tree") "${declaration.source}/${it.path}/**" else "${declaration.source}/${it.path}" } +
            declaration.carries.map { "${it.from}/**" }
        val excludes = roots.flatMap { root -> declaration.excludes.flatMap(::exclusionGlobs).map { "$root/$it" } }
        return Globs(includes.distinct().sorted(), excludes.distinct().sorted())
    }

    fun exported(declaration: ExportDeclaration, included: List<SourceEntry>, path: String): Boolean =
        included.any { path == it.path || path.startsWith("${it.path}/") } && !excludedPath(declaration, path)

    private fun excludedPath(declaration: ExportDeclaration, path: String): Boolean = declaration.excludes.flatMap(::exclusionGlobs)
        .map { FileSystems.getDefault().getPathMatcher("glob:$it") }.any { it.matches(Paths.get(path)) }

    data class Entry(val mode: String, val blob: String)

    data class Change(val path: String, val before: Entry?, val after: Entry?)

    fun changes(raw: String): List<Change> = raw.split('\u0000').filter { it.isNotEmpty() }.chunked(2).map { (meta, path) ->
        val fields = meta.removePrefix(":").split(' ')
        fun entry(mode: String, blob: String) = Entry(mode, blob).takeUnless { mode == "000000" }
        Change(path, entry(fields[0], fields[2]), entry(fields[1], fields[3]))
    }

    private fun carryOf(declaration: ExportDeclaration, path: String) = declaration.carries.firstOrNull { path == it.into || path.startsWith("${it.into}/") }

    fun rootPath(declaration: ExportDeclaration, path: String): String =
        carryOf(declaration, path)?.let { it.from + path.removePrefix(it.into) } ?: "${declaration.source}/$path"

    fun notCarried(declaration: ExportDeclaration, classified: Classified, gitlinks: Collection<String>, changes: List<Change>,
        links: Map<String, String>): List<String> {
        val kept = classified.leftOut.associate { it.path to it.reason } + classified.unplaced.associateWith { "unplaced" } + gitlinks.associateWith { "gitlink" }
        fun reason(path: String): String? {
            val carry = carryOf(declaration, path)
            val relative = carry?.let { path.removePrefix(it.into).removePrefix("/") } ?: path
            return when {
                relative.substringAfterLast('/') == ".gitmodules" || (carry == null && path == declaration.submodules) -> "submodules"
                excludedPath(declaration, relative) -> "excluded"
                carry == null -> kept.entries.firstOrNull { path == it.key || path.startsWith("${it.key}/") }?.value
                else -> null
            }
        }
        return changes.mapNotNull { change ->
            val why = reason(change.path) ?: when {
                listOfNotNull(change.before, change.after).any { it.mode == "160000" } -> "gitlink"
                change.path in links && !linkStays(declaration, change.path, links.getValue(change.path), ::reason) -> "symlink leaving the export"
                else -> null
            }
            why?.let { "${change.path} ($it)" }
        }.sorted()
    }

    private fun linkStays(declaration: ExportDeclaration, path: String, target: String, reason: (String) -> String?): Boolean {
        if (target.startsWith("/")) return false
        val parts = path.split('/').dropLast(1).toMutableList()
        for (part in target.split('/')) {
            if (part == ".." && parts.isEmpty()) return false
            if (part == "..") parts.removeAt(parts.lastIndex) else if (part != "" && part != ".") parts.add(part)
        }
        val resolved = parts.joinToString("/")
        return carryOf(declaration, resolved) == carryOf(declaration, path) && (resolved.isEmpty() || reason(resolved) == null)
    }

    fun configuration(declaration: ExportDeclaration, origin: String, included: List<SourceEntry>, gitlinks: Collection<String>, message: String?): String {
        val globs = originGlobs(declaration, included)
        val transformations = buildList {
            if (message != null) add("metadata.replace_message(${quote(message)})")
            declaration.markers.forEach { add("metadata.scrubber(${quote(it.pattern)}, replacement = ${quote(ExportProtocol.Scrubbed)})") }
            declaration.carries.filter { it.from != it.into }.forEach { add("core.move(${quote(it.from)}, ${quote(it.into)})") }
            add("core.move(${quote(declaration.source)}, \"\")")
            declaration.rewrites.forEach { add(rewriteTransform(it)) }
        }
        return buildString {
            appendLine("core.workflow(")
            appendLine("    name = \"export\",")
            appendLine("    origin = git.origin(url = ${quote(origin)}, ref = \"export\"),")
            appendLine("    destination = git.destination(url = ${quote(declaration.url)}, fetch = ${quote(declaration.branch)}, push = ${quote(declaration.branch)}),")
            appendLine("    origin_files = glob(${list(globs.includes)}, exclude = ${list(globs.excludes)}),")
            appendLine("    destination_files = glob([\"**\"], exclude = ${list(gitlinks.sorted())}),")
            appendLine("    authoring = authoring.pass_thru(${quote(declaration.author)}),")
            appendLine("    mode = \"ITERATIVE\",")
            appendLine("    transformations = [")
            transformations.forEach { appendLine("        $it,") }
            appendLine("    ],")
            appendLine(")")
        }
    }

    fun importBranch(declaration: ExportDeclaration, pullRequest: Int) = "import/${declaration.repository}/pr-$pullRequest"

    fun expressions(markers: List<ExportMarker>): String = markers.joinToString("") { "regex:${it.pattern}==>${ExportProtocol.Scrubbed}\n" }

    private fun quote(text: String) = buildString {
        append('"')
        text.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
        append('"')
    }

    private fun list(items: Collection<String>) = items.joinToString(", ", "[", "]") { quote(it) }

    private fun rewriteTransform(rewrite: ExportRewrite): String =
        "core.replace(before = ${quote(rewrite.before)}, after = ${quote(rewrite.after)}, " +
            "paths = glob(${list(rewrite.paths)}))"

    data class Submodule(val path: String, val url: String, val branch: String?)

    fun submodules(text: String?): List<Submodule> {
        val sections = mutableListOf<MutableMap<String, String>>()
        text.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith(";") }.forEach { line ->
            if (line.startsWith("[")) sections += mutableMapOf<String, String>()
            else line.split('=', limit = 2).takeIf { it.size == 2 }?.let { (key, value) -> sections.lastOrNull()?.put(key.trim().lowercase(), value.trim()) }
        }
        return sections.mapNotNull { section -> section["path"]?.let { Submodule(it, section["url"].orEmpty(), section["branch"]) } }
    }

    fun submoduleDrift(source: String, root: String?, nested: String?): List<String> {
        val prefix = "$source/"
        val expected = submodules(root).filter { it.path.startsWith(prefix) }.map { it.copy(path = it.path.removePrefix(prefix)) }.toSet()
        val actual = submodules(nested).toSet()
        return (expected - actual).map { "the root .gitmodules lists $source/${it.path} (${it.url}), which $source/.gitmodules does not" } +
            (actual - expected).map { "$source/.gitmodules lists ${it.path} (${it.url}), which the root .gitmodules does not" }
    }

    fun gitlinkProblems(source: String, gitlinks: Set<String>, nested: String?): List<String> {
        val listed = submodules(nested).map { it.path }.toSet()
        return (gitlinks - listed).sorted().map { "$source/$it is a gitlink that $source/.gitmodules does not list" } +
            (listed - gitlinks).sorted().map { "$source/.gitmodules lists $it, which is not a gitlink in the export" }
    }

    private val includeCall = Regex("\\b(include|includeBuild)\\s*\\(([^)]*)\\)")
    private val literal = Regex("\"([^\"$]+)\"")

    fun settingsProblems(settings: String?, exists: (String) -> Boolean, containers: List<String>): List<String> {
        if (settings == null) return emptyList()
        return includeCall.findAll(settings).flatMap { call ->
            val paths = literal.findAll(call.groupValues[2]).map { it.groupValues[1] }.toList()
            if (call.groupValues[1] == "include") paths.mapNotNull { project ->
                val folder = project.removePrefix(":").replace(':', '/')
                val candidates = listOf(folder) + containers.map { "$it/${folder.substringAfterLast('/')}" }
                if (candidates.any { exists("$it/build.gradle.kts") || exists("$it/build.gradle") }) null
                else "settings.gradle.kts includes $project, which did not go out"
            } else listOfNotNull(paths.takeIf { it.isNotEmpty() }?.takeIf { candidates ->
                candidates.none { path -> !path.startsWith("../") && listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts").any { exists("$path/$it") } }
            }?.let { "settings.gradle.kts includes the build ${it.joinToString(" or ")}, which did not go out" })
        }.toList()
    }

    private fun compiled(markers: List<ExportMarker>) = markers.map { it.name to Regex(it.pattern) }

    private fun findings(patterns: List<Pair<String, Regex>>, path: String, line: Int, text: String, commit: String): List<ExportFinding> =
        patterns.filter { it.second.containsMatchIn(text) }.map { ExportFinding(path, line, "marker:${it.first}", hash(text), commit) }

    fun hash(text: String) = BuildModelReader.digest(text)

    fun partition(declaration: ExportDeclaration, findings: List<ExportFinding>): Pair<List<ExportFinding>, List<ExportFinding>> {
        val allowed = declaration.allowances.map { Triple(it.path, it.rule, it.lineHash) }.toSet()
        return findings.partition { it.path != MessagePath && it.path != IdentityPath && Triple(it.path, it.rule, it.lineHash) in allowed }
    }

    fun scanPatch(markers: List<ExportMarker>, patch: File): List<ExportFinding> {
        val patterns = compiled(markers)
        val found = mutableListOf<ExportFinding>()
        val hunk = Regex("^@@ -\\S+ \\+(\\d+)")
        var commit = ""
        var path: String? = null
        var header = false
        var line = 0
        patch.useLines { lines ->
            lines.forEach { text ->
                val current = path
                when {
                    text.startsWith("\u0000") -> { commit = text.drop(1).trim(); path = null; header = false }
                    text.startsWith("diff --git ") -> { path = null; header = true }
                    header && text.startsWith("+++ ") -> path = text.removePrefix("+++ ").trim('"').takeUnless { it == "/dev/null" }?.removePrefix("b/")
                    text.startsWith("@@ ") -> { header = false; line = hunk.find(text)?.groupValues?.get(1)?.toInt() ?: 0 }
                    !header && text.startsWith("+") && current != null -> { found += findings(patterns, current, line, text.drop(1), commit); line++ }
                    !header && text.startsWith(" ") -> line++
                }
            }
        }
        return found
    }

    fun scanMessages(markers: List<ExportMarker>, log: String): List<ExportFinding> {
        val patterns = compiled(markers)
        return log.split('\u0001').map { it.trim('\n') }.filter { it.isNotBlank() }.flatMap { record ->
            val parts = record.split('\u0000')
            val sha = parts[0]
            parts.drop(1).take(4).flatMapIndexed { index, identity -> findings(patterns, IdentityPath, index + 1, identity, sha) } +
                parts.getOrElse(5) { "" }.lines().flatMapIndexed { index, text -> findings(patterns, MessagePath, index + 1, text, sha) }
        }
    }

    fun gitleaksFindings(report: String, line: (commit: String, path: String, number: Int) -> String): List<ExportFinding> =
        json.parseToJsonElement(report.ifBlank { "[]" }).jsonArray.map { item ->
            val entry = item.jsonObject
            val path = entry.getValue("File").jsonPrimitive.content
            val number = entry.getValue("StartLine").jsonPrimitive.int
            val commit = entry.getValue("Commit").jsonPrimitive.content
            ExportFinding(path, number, "gitleaks:${entry.getValue("RuleID").jsonPrimitive.content}", hash(line(commit, path, number)), commit)
        }

    fun squashMessage(declaration: ExportDeclaration, revision: String, range: String, first: Boolean, coAuthors: List<String>) = buildString {
        if (first) {
            appendLine("${declaration.repository}: the first public export")
            appendLine()
            appendLine("The ${declaration.source} folder of the source repository at $revision, as one commit.")
        } else {
            appendLine("${declaration.repository}: export of $range as one commit")
            appendLine()
            appendLine("One commit for $range, because the export gate refused a commit inside it.")
        }
        if (coAuthors.isNotEmpty()) {
            appendLine()
            coAuthors.distinct().forEach { appendLine("Co-Authored-By: $it") }
        }
    }

    fun identity(author: String): Pair<String, String> {
        val match = requireNotNull(Regex("^(.+?)\\s*<([^>]+)>$").find(author.trim())) { "An export author is 'Name <email>'" }
        return match.groupValues[1] to match.groupValues[2]
    }

    fun declarationDigest(declaration: ExportDeclaration) = BuildModelReader.digest(json.encodeToString(declaration))

    fun workspace(root: File, repository: String) = root.resolve("${ExportProtocol.Workspace}/$repository")

    fun planFile(root: File, repository: String, digest: String) = root.resolve("${ExportProtocol.PlanDirectory}/$repository/$digest.json")

    fun store(root: File, plan: ExportPlan): String {
        val text = json.encodeToString(plan)
        val digest = BuildModelReader.digest(text)
        write(planFile(root, plan.repository, digest), text)
        return digest
    }

    fun retained(root: File, repository: String, digest: String): ExportPlan {
        val file = planFile(root, repository, digest)
        require(digest.matches(Regex("[0-9a-f]{64}")) && file.isFile) { "No export plan $digest for $repository" }
        val text = file.readText().trimEnd('\n')
        require(BuildModelReader.digest(text) == digest) { "Export plan $digest does not match its digest" }
        return json.decodeFromString(text)
    }

    fun record(root: File, receipt: ExportReceipt) {
        require(receipt.run.matches(Regex("[A-Za-z0-9_-]{8,128}"))) { "Invalid export run identity" }
        write(root.resolve("${ExportProtocol.ReceiptDirectory}/${receipt.run}.json"), json.encodeToString(receipt))
    }

    fun receipts(root: File, repository: String): List<ExportReceipt> = root.resolve(ExportProtocol.ReceiptDirectory)
        .listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.map { json.decodeFromString<ExportReceipt>(it.readText()) }
        .filter { it.repository == repository }.sortedByDescending { it.finishedAtEpochMillis }

    private fun write(file: File, text: String) {
        file.parentFile.mkdirs()
        val pending = java.nio.file.Files.createTempFile(file.parentFile.toPath(), file.name, ".pending")
        try {
            java.nio.file.Files.writeString(pending, text + "\n")
            java.nio.file.Files.move(pending, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { java.nio.file.Files.deleteIfExists(pending) }
    }

    class Repository(private val shell: (ExportCommand) -> ExportOutput, val directory: File) {
        fun run(vararg arguments: String, environment: Map<String, String> = emptyMap(), input: String? = null): ExportOutput =
            shell(ExportCommand(directory, listOf("git", "-c", "core.quotePath=false") + arguments, quiet + environment, input))

        fun text(vararg arguments: String, environment: Map<String, String> = emptyMap(), input: String? = null): String {
            val result = run(*arguments, environment = environment, input = input)
            require(result.exit == 0) { "git ${arguments.first()} failed in ${directory.name}: ${result.error.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()}" }
            return result.output
        }

        fun revision(name: String): String? = run("rev-parse", "--verify", "--quiet", "$name^{commit}").takeIf { it.exit == 0 }?.output?.trim()

        fun show(spec: String): String? = run("cat-file", "blob", spec).takeIf { it.exit == 0 }?.output

        fun entries(spec: String): List<SourceEntry> = text("ls-tree", "-z", spec).split('\u0000').filter { it.isNotEmpty() }.map { entry ->
            val (meta, path) = entry.split('\t', limit = 2)
            SourceEntry(path, meta.split(' ')[1])
        }

        fun gitlinks(spec: String): Map<String, String> = text("ls-tree", "-r", "-z", spec).split('\u0000').filter { it.startsWith("160000 ") }
            .associate { entry -> entry.substringAfter('\t') to entry.split(' ')[2].substringBefore('\t') }

        fun paths(revision: String): Set<String> = text("ls-tree", "-r", "-z", "--name-only", revision).split('\u0000').filter { it.isNotEmpty() }.toSet()

        fun sourceProblems(declaration: ExportDeclaration, head: String, range: String): List<String> {
            val settings = show("$head:settings.gradle.kts")
            val paths = paths(head)
            val history = text(
                "log", "--format=", "--name-only", "-z", "--no-renames", "--diff-filter=AMT",
                "--diff-merges=first-parent", range,
            ).split('\u0000').filter(String::isNotEmpty).toSet()
            return settingsProblems(settings, paths::contains, declaration.containers) +
                ExportBoundary.problems(declaration, settings, paths, history)
        }

        fun tree(revision: String): String? = run("rev-parse", "--verify", "--quiet", "$revision^{tree}").takeIf { it.exit == 0 }?.output?.trim()

        fun remoteHead(url: String, branch: String): String? = text("ls-remote", url, "refs/heads/$branch").lineSequence()
            .map { it.split('\t') }.firstOrNull { it.size == 2 && it[1] == "refs/heads/$branch" }?.get(0)

        fun lastExported(head: String): String? = run("log", "-1", "--first-parent", "--grep=^${ExportProtocol.OriginLabel}: ", "--format=%B", head)
            .takeIf { it.exit == 0 }?.output?.let { message -> label.findAll(message).lastOrNull()?.groupValues?.get(1) }

        fun origin(commit: String): String? = run("log", "-1", "--format=%B", commit).takeIf { it.exit == 0 }?.output
            ?.let { message -> label.findAll(message).lastOrNull()?.groupValues?.get(1) }
    }

    data class PlanRequest(val declaration: ExportDeclaration, val root: File, val binaries: ExportBinaries, val run: String, val runner: String, val squash: Boolean)

    fun plan(request: PlanRequest, shell: (ExportCommand) -> ExportOutput): ExportPlan {
        val declaration = request.declaration
        val source = declaration.source
        val root = Repository(shell, request.root)
        val revision = requireNotNull(root.revision(declaration.sourceRef)) { "The source repository has no ${declaration.sourceRef}" }
        val classified = classify(declaration, root.entries("$revision:$source")) { folder ->
            root.entries("$revision:$source/$folder").map { it.copy(path = "$folder/${it.path}") }
        }
        val structural = mutableListOf<String>()
        classified.unplaced.forEach { structural += "$source/$it is not placed: give it a plane, name it in files() or exclude() it" }
        declaration.carries.filter { carry -> classified.included.any { it.path == carry.into || it.path.startsWith("${carry.into}/") || carry.into.startsWith("${it.path}/") } }
            .forEach { structural += "the carried ${it.from} lands on $source/${it.into}, which the export already holds" }
        val gitlinks = root.gitlinks("$revision:$source").filterKeys { exported(declaration, classified.included, it) }
        if (declaration.submodules != null) {
            val nested = root.show("$revision:$source/${declaration.submodules}")
            structural += submoduleDrift(source, root.show("$revision:.gitmodules"), nested)
            structural += gitlinkProblems(source, gitlinks.keys, nested)
        } else if (gitlinks.isNotEmpty()) structural += "$source holds gitlinks (${gitlinks.keys.sorted().joinToString()}) but declares no submodules()"
        require(structural.isEmpty()) { structural.joinToString("\n", "The export of ${declaration.repository} is refused:\n") }

        val workspace = workspace(request.root, declaration.repository).apply { mkdirs() }
        val here = Repository(shell, workspace)
        val originDirectory = workspace.resolve("origin.git")
        if (!originDirectory.resolve("HEAD").isFile) here.text("clone", "--bare", "--shared", "--no-tags", request.root.absolutePath, originDirectory.absolutePath)
        Repository(shell, originDirectory).text("update-ref", "refs/heads/export", revision)
        val scratchDirectory = workspace.resolve("scratch.git")
        if (!scratchDirectory.resolve("HEAD").isFile) here.text("init", "--bare", "--initial-branch=${declaration.branch}", scratchDirectory.absolutePath)
        val scratch = Repository(shell, scratchDirectory)
        val branch = "refs/heads/${declaration.branch}"
        val publicHead = here.remoteHead(declaration.url, declaration.branch)
        val cut = if (publicHead == null && declaration.cut != null) {
            val record = json.decodeFromString<ExportCutRecord>(requireNotNull(workspace.resolve("cut.json").takeIf { it.isFile }) {
                "${declaration.repository} starts from a filter-repo cut: run its cut task first" }.readText())
            scratch.text("fetch", "--no-tags", workspace.resolve("cut.git").absolutePath, "+${record.ref}:$branch")
            require(scratch.revision(branch) == record.head) { "The cut's ${record.ref} moved since it was made" }
            record
        } else {
            if (publicHead != null) scratch.text("fetch", "--no-tags", declaration.url, "+$branch:$branch")
            else scratch.run("update-ref", "-d", branch)
            null
        }
        val before = scratch.revision(branch)
        require(publicHead == null || before == publicHead) { "Public ${declaration.branch} moved while planning; plan again" }
        val lastExported = before?.let { scratch.lastExported(it) }
        val seed = when {
            lastExported != null -> null
            cut != null -> cut.lastRoot
            declaration.first != null -> declaration.first.lastRevision
            else -> error("Public ${declaration.branch} of ${declaration.repository} carries no ${ExportProtocol.OriginLabel} label: declare firstExport(lastRev = ...)")
        }
        val first = lastExported == null && cut == null
        val squashed = request.squash || (first && declaration.first?.squash == true)
        val range = "${lastExported ?: seed}..$revision"
        val coAuthors = if (squashed) root.text("log", "--format=%(trailers:key=Co-Authored-By,valueonly,separator=%x01)", range, "--",
            *(listOf(source) + declaration.carries.map { it.from }).toTypedArray())
            .split('\u0001', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct() else emptyList()
        val configuration = configuration(declaration, "file://${originDirectory.absolutePath}", classified.included, gitlinks.keys,
            if (squashed) squashMessage(declaration, revision, range, first, coAuthors) else null)
        val configurationFile = workspace.resolve("export/copy.bara.sky").apply { parentFile.mkdirs(); writeText(configuration) }
        val (name, email) = identity(declaration.author)
        val java = requireNotNull(request.binaries.java) { "Copybara needs a Java executable" }
        val copybara = requireNotNull(request.binaries.copybara) { "Copybara is not installed" }
        val migration = shell(ExportCommand(workspace, listOf(java, "-jar", copybara, "migrate", configurationFile.absolutePath, "export",
            "--git-destination-url", "file://${scratchDirectory.absolutePath}", "--git-committer-name", name, "--git-committer-email", email) +
            (if (seed != null) listOf("--last-rev", seed, "--force") else emptyList()) + (if (squashed) listOf("--squash") else emptyList()), quiet))
        require(migration.exit == 0 || migration.exit == 4) {
            "Copybara failed with exit ${migration.exit}: ${migration.error.lines().filter { it.isNotBlank() }.takeLast(6).joinToString(" / ")}" }
        val migrated = requireNotNull(scratch.revision(branch)) { "Copybara left no ${declaration.branch} in the scratch clone" }
        scratch.lastExported(migrated)?.let { exported ->
            require(root.run("merge-base", "--is-ancestor", exported, revision).exit == 0) { "Copybara labelled $exported, which is not in the planned revision" }
        }
        val present = scratch.gitlinks(migrated)
        val head = if (present == gitlinks) migrated else {
            val index = workspace.resolve("gitlinks.index").apply { delete() }
            val environment = mapOf("GIT_INDEX_FILE" to index.absolutePath)
            scratch.text("read-tree", migrated, environment = environment)
            val zero = "0".repeat(migrated.length)
            val changes = (present.keys - gitlinks.keys).map { "0 $zero\t$it" } + gitlinks.filter { present[it.key] != it.value }.map { "160000 ${it.value}\t${it.key}" }
            scratch.text("update-index", "--index-info", environment = environment, input = changes.joinToString("\n", postfix = "\n"))
            val tree = scratch.text("write-tree", environment = environment).trim()
            index.delete()
            val people = mapOf("GIT_AUTHOR_NAME" to name, "GIT_AUTHOR_EMAIL" to email, "GIT_COMMITTER_NAME" to name, "GIT_COMMITTER_EMAIL" to email)
            scratch.text("commit-tree", tree, "-p", migrated, environment = people,
                input = "Submodules follow the source repository\n\n${ExportProtocol.OriginLabel}: $revision\n").trim()
        }
        scratch.text("update-ref", branch, head, migrated)
        scratch.text("update-ref", "refs/dependeasy/plans/${request.run}", head)

        val commitRange = if (before != null && cut == null) "$before..$head" else head
        val commits = scratch.text("log", "--reverse", "--format=%H%x00%T%x00%s%x00%B%x01", commitRange).split('\u0001').map { it.trim('\n') }
            .filter { it.isNotBlank() }.map { record ->
                val parts = record.split('\u0000', limit = 4)
                ExportCommit(parts[0], parts[1], label.findAll(parts.getOrElse(3) { "" }).lastOrNull()?.groupValues?.get(1), parts[2])
            }
        val removed = if (before != null && cut == null) (scratch.entries(before).map { it.path } - scratch.entries(head).map { it.path }.toSet()).sorted() else emptyList()
        val problems = scratch.sourceProblems(declaration, head, commitRange)
        val found = if (commits.isEmpty()) emptyList() else scan(declaration, scratch, commitRange, workspace, request.binaries, shell)
        val (allowed, refused) = partition(declaration, found)
        val plan = ExportPlan(run = request.run, repository = declaration.repository, url = declaration.url, branch = declaration.branch,
            declarationDigest = declarationDigest(declaration), configurationDigest = BuildModelReader.digest(configuration),
            rootRevision = revision, publicHead = publicHead, lastExported = lastExported, squashed = squashed, range = range,
            commits = commits, head = head, tree = requireNotNull(scratch.tree(head)), leftOut = classified.leftOut, removedFromPublic = removed, gitlinks = gitlinks,
            findings = refused, allowed = allowed,
            refusals = problems + refused.map { "${it.path}:${it.line} ${it.rule} in ${it.commit.take(12)}, line hash ${it.lineHash.take(16)}" },
            runner = request.runner, plannedAtEpochMillis = System.currentTimeMillis())
        return plan
    }

    private fun scan(declaration: ExportDeclaration, scratch: Repository, range: String, workspace: File, binaries: ExportBinaries,
        shell: (ExportCommand) -> ExportOutput): List<ExportFinding> {
        val messages = scanMessages(declaration.markers, scratch.text("log", "--format=%H%x00%an%x00%ae%x00%cn%x00%ce%x00%B%x01", range))
        val patch = workspace.resolve("scan.patch").apply { delete() }
        scratch.text("log", "-p", "--diff-merges=first-parent", "--no-renames", "--no-color", "--no-ext-diff", "--unified=0", "--src-prefix=a/", "--dst-prefix=b/",
            "--format=%x00%H", "--output=${patch.absolutePath}", range)
        val content = scanPatch(declaration.markers, patch)
        patch.delete()
        val gitleaks = binaries.gitleaks?.let { executable ->
            val report = workspace.resolve("gitleaks.json").apply { delete() }
            val result = shell(ExportCommand(scratch.directory, listOf(executable, "git", "--log-opts=$range", "--redact", "--no-banner",
                "--log-level=error", "--exit-code=0", "--report-format=json", "--report-path=${report.absolutePath}", scratch.directory.absolutePath)))
            require(result.exit == 0) { "gitleaks failed with exit ${result.exit}" }
            val findings = gitleaksFindings(report.takeIf { it.isFile }?.readText().orEmpty()) { commit, path, number ->
                scratch.show("$commit:$path")?.lines()?.getOrNull(number - 1).orEmpty()
            }
            report.delete()
            findings
        } ?: error("gitleaks is not installed")
        return (messages + content + gitleaks).distinct()
    }

    data class ApplyRequest(val declaration: ExportDeclaration, val root: File, val digest: String, val run: String, val runner: String)

    fun apply(request: ApplyRequest, shell: (ExportCommand) -> ExportOutput): ExportReceipt {
        val declaration = request.declaration
        val started = System.currentTimeMillis()
        val plan = retained(request.root, declaration.repository, request.digest)
        require(plan.refusals.isEmpty()) { "Export plan ${request.digest} was refused: plan again after the fix" }
        require(plan.declarationDigest == declarationDigest(declaration)) { "Export declaration changed after planning" }
        require(plan.url == declaration.url && plan.branch == declaration.branch) { "Export destination changed after planning" }
        val workspace = workspace(request.root, declaration.repository)
        val scratch = Repository(shell, workspace.resolve("scratch.git"))
        require(scratch.tree(plan.head) == plan.tree) { "The planned commits are no longer in the scratch clone: plan again" }
        val before = Repository(shell, workspace).remoteHead(declaration.url, declaration.branch)
        require(before == plan.publicHead) { "Public ${declaration.branch} moved since planning: it was ${plan.publicHead}, it is $before" }
        val push = scratch.run("push", declaration.url, "${plan.head}:refs/heads/${declaration.branch}")
        val after = Repository(shell, workspace).remoteHead(declaration.url, declaration.branch)
        val succeeded = push.exit == 0 && after == plan.head
        val receipt = ExportReceipt(request.run, declaration.repository, "apply", request.digest, plan.head, before, after,
            if (succeeded) ReceiptStatus.Succeeded else ReceiptStatus.Failed,
            if (succeeded) "pushed ${plan.commits.size} commits" else "push failed: ${push.error.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()}",
            request.runner, started, System.currentTimeMillis())
        record(request.root, receipt)
        require(succeeded) { "The push of ${plan.head} to ${declaration.url} failed; receipt ${request.run}" }
        return receipt
    }

    data class ImportRequest(val declaration: ExportDeclaration, val root: File, val pullRequest: Int, val binaries: ExportBinaries,
        val run: String, val runner: String)

    private val importedFrom = Regex("^(.+) pull request (\\d+) at ([0-9a-f]{40,64})$")

    fun importPullRequest(request: ImportRequest, shell: (ExportCommand) -> ExportOutput): ExportReceipt {
        val declaration = request.declaration
        val number = request.pullRequest
        val started = System.currentTimeMillis()
        require(number > 0) { "A pull request number is positive" }
        val root = Repository(shell, request.root)
        val branch = importBranch(declaration, number)
        val ref = "refs/heads/$branch"
        val previous = root.revision(ref)
        val previousHead = previous?.let { commit ->
            val match = importedFrom.find(root.text("log", "-1", "--format=%(trailers:key=Imported-From,valueonly)", commit).trim())
            requireNotNull(match?.takeIf { it.groupValues[1] == declaration.url && it.groupValues[2] == "$number" }) {
                "$branch holds commits that no import of pull request $number wrote: move them to another branch first" }.groupValues[3]
        }
        val workspace = workspace(request.root, declaration.repository).apply { mkdirs() }
        val importDirectory = workspace.resolve("import.git")
        if (!importDirectory.resolve("HEAD").isFile) Repository(shell, workspace).text("init", "--bare", importDirectory.absolutePath)
        val incoming = Repository(shell, importDirectory)
        val pull = "refs/import/pr-$number"
        incoming.text("fetch", "--no-tags", declaration.url, "+refs/pull/$number/head:$pull", "+refs/heads/${declaration.branch}:refs/import/main")
        val head = requireNotNull(incoming.revision(pull))
        if (previous != null && previousHead == head) return ExportReceipt(request.run, declaration.repository, "import", null, previous, head, null,
            ReceiptStatus.Succeeded, "Pull request $number at $head is already $branch", request.runner, started, System.currentTimeMillis())
        val base = incoming.run("merge-base", head, "refs/import/main").takeIf { it.exit == 0 }?.output?.trim()
        requireNotNull(base) { "Pull request $number shares no history with public ${declaration.branch}" }
        val baseline = requireNotNull(incoming.origin(base)) {
            "Pull request $number starts from $base, which carries no ${ExportProtocol.OriginLabel} label: only a commit an export wrote can be its base" }
        val revision = requireNotNull(root.revision(baseline)) { "The source repository has no $baseline" }

        val changed = changes(incoming.text("diff-tree", "-r", "-z", "--no-renames", base, head))
        require(changed.isNotEmpty()) { "Pull request $number changes nothing" }
        val source = declaration.source
        val classified = classify(declaration, root.entries("$revision:$source")) { folder ->
            root.entries("$revision:$source/$folder").map { it.copy(path = "$folder/${it.path}") }
        }
        val links = changed.mapNotNull { change -> change.after?.takeIf { it.mode == "120000" }?.let { change.path to requireNotNull(incoming.show(it.blob)) } }.toMap()
        val refused = notCarried(declaration, classified, root.gitlinks("$revision:$source").keys, changed, links)
        require(refused.isEmpty()) { "Pull request $number changes what the export does not carry back: ${refused.joinToString()}" }
        val original = incoming.text("log", "-1", "--format=%B", head)
        require(label.find(original) == null) { "Pull request $number's message carries a ${ExportProtocol.OriginLabel} label, which only exports write" }
        val mapped = changed.associate { it.path to rootPath(declaration, it.path) }
        val present = root.text("ls-tree", "-z", revision, "--", *mapped.values.toTypedArray(), environment = mapOf("GIT_LITERAL_PATHSPECS" to "1"))
            .split('\u0000').filter { it.isNotEmpty() }
            .associate { entry -> entry.substringAfter('\t') to entry.substringBefore('\t').split(' ').let { Entry(it[0], it[2]) } }
        val differs = changed.filter { change ->
            val path = mapped.getValue(change.path)
            present[path] != change.before || present.keys.any { it.startsWith("$path/") }
        }.map { it.path }
        require(differs.isEmpty()) { "Pull request $number's base differs from $baseline at ${differs.joinToString()}" }

        val (name, email, date) = incoming.text("log", "-1", "--format=%an%x00%ae%x00%aI", head).trimEnd('\n').split('\u0000')
        val coAuthors = (incoming.text("log", "--format=%an <%ae>", "$base..$head").lines() +
            incoming.text("log", "--format=%(trailers:key=Co-Authored-By,valueonly,separator=%x01)", "$base..$head").split('\u0001', '\n'))
            .map { it.trim() }.filter { it.isNotEmpty() && it != "$name <$email>" }.distinct()
        val trailers = coAuthors.map { "Co-Authored-By: $it" } + "Imported-From: ${declaration.url} pull request $number at $head"
        val message = incoming.text("interpret-trailers", "--if-exists", "addIfDifferent", *trailers.flatMap { listOf("--trailer", it) }.toTypedArray(),
            input = original.trimEnd() + "\n")
        val (owner, ownerEmail) = identity(declaration.author)
        val people = mapOf("GIT_AUTHOR_NAME" to name, "GIT_AUTHOR_EMAIL" to email, "GIT_AUTHOR_DATE" to date,
            "GIT_COMMITTER_NAME" to owner, "GIT_COMMITTER_EMAIL" to ownerEmail)
        val preview = incoming.text("commit-tree", "$head^{tree}", "-p", base, environment = people,
            input = declaration.markers.fold(message) { text, marker -> Regex(marker.pattern).replace(text, ExportProtocol.Scrubbed) }).trim()
        val findings = partition(declaration, scan(declaration, incoming, "$base..$preview", workspace, request.binaries, shell)).second
        val problems = incoming.sourceProblems(declaration, preview, "$base..$preview") +
            findings.map { "${it.path}:${it.line} ${it.rule}, line hash ${it.lineHash.take(16)}" }
        require(problems.isEmpty()) { problems.joinToString("\n", "The next export of ${declaration.repository} would refuse pull request $number:\n") }

        val zero = "0".repeat(head.length)
        val written = changed.mapNotNull { change -> change.after?.let { "${it.mode} ${it.blob}\t${mapped.getValue(change.path)}" } }
        if (written.isNotEmpty()) {
            val carry = "refs/import/carry/pr-$number"
            val carryIndex = workspace.resolve("carry.index").apply { delete() }
            val carrying = mapOf("GIT_INDEX_FILE" to carryIndex.absolutePath)
            try {
                incoming.text("read-tree", "--empty", environment = carrying)
                incoming.text("update-index", "-z", "--index-info", environment = carrying, input = written.joinToString("") { "$it\u0000" })
                val carried = incoming.text("write-tree", environment = carrying).trim()
                incoming.text("update-ref", carry, incoming.text("commit-tree", carried, environment = people, input = "Pull request $number\n").trim())
            } finally { carryIndex.delete() }
            root.text("fetch", "--no-tags", "--no-write-fetch-head", "--no-auto-maintenance", importDirectory.absolutePath, carry)
            incoming.text("update-ref", "-d", carry)
        }
        val index = workspace.resolve("import.index").apply { delete() }
        val staging = mapOf("GIT_INDEX_FILE" to index.absolutePath)
        val tree = try {
            root.text("read-tree", revision, environment = staging)
            val removed = changed.filter { it.after == null }.map { "0 $zero\t${mapped.getValue(it.path)}" }
            root.text("update-index", "-z", "--index-info", environment = staging, input = (removed + written).joinToString("") { "$it\u0000" })
            root.text("write-tree", environment = staging).trim()
        } finally { index.delete() }
        require(changes(root.text("diff-tree", "-r", "-z", "--no-renames", revision, tree)).associate { it.path to it.after } ==
            changed.associate { mapped.getValue(it.path) to it.after }) { "The import of pull request $number would change more than the pull request does" }
        val unplaced = classify(declaration, root.entries("$tree:$source")) { folder ->
            root.entries("$tree:$source/$folder").map { it.copy(path = "$folder/${it.path}") }
        }.unplaced - classified.unplaced.toSet()
        require(unplaced.isEmpty()) { "Pull request $number adds ${unplaced.joinToString { "$source/$it" }}, which no plane places: place it in the root first" }

        val commit = root.text("commit-tree", tree, "-p", revision, environment = people, input = message).trim()
        root.text("update-ref", ref, commit, previous ?: zero)
        val receipt = ExportReceipt(request.run, declaration.repository, "import", null, commit, head, null, ReceiptStatus.Succeeded,
            "Pull request $number is $branch, one commit on $baseline. Placement is not checked: before it merges, a lane runs " +
                "verifyPlacement and the affected products' builds on $branch", request.runner, started, System.currentTimeMillis())
        record(request.root, receipt)
        return receipt
    }

    data class CutRequest(val declaration: ExportDeclaration, val root: File, val binaries: ExportBinaries)

    fun cut(request: CutRequest, shell: (ExportCommand) -> ExportOutput): ExportCutRecord {
        val declaration = request.declaration
        val cut = requireNotNull(declaration.cut) { "${declaration.repository} declares no startFrom(filterRepoCut = true)" }
        val workspace = workspace(request.root, declaration.repository).apply { mkdirs() }
        val target = workspace.resolve("cut.git")
        require(!target.exists()) { "${declaration.repository}'s cut exists; it is made once" }
        val ref = "refs/heads/${declaration.sourceRef}"
        val source = Repository(shell, request.root)
        val lastRoot = requireNotNull(source.revision(ref)) { "The source repository has no $ref" }
        Repository(shell, workspace).text("init", "--bare", target.absolutePath)
        val text = expressions(declaration.markers)
        val expressions = workspace.resolve("expressions.txt").apply { writeText(text) }
        val folders = listOf(declaration.source) + cut.formerPaths
        val filterRepo = requireNotNull(request.binaries.filterRepo) { "git-filter-repo is not installed" }
        val result = shell(ExportCommand(workspace, listOf(request.binaries.python, filterRepo, "--force", "--source", request.root.absolutePath,
            "--target", target.absolutePath, "--refs", ref) + folders.flatMap { listOf("--path", "$it/") } +
            folders.flatMap { listOf("--path-rename", "$it/:") } +
            listOf("--replace-message", expressions.absolutePath, "--replace-text", expressions.absolutePath), quiet))
        require(result.exit == 0) { "git-filter-repo failed with exit ${result.exit}: ${result.error.lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" / ")}" }
        require(source.revision(ref) == lastRoot) { "$ref moved while the cut ran: remove ${target.absolutePath} and cut again" }
        val repository = Repository(shell, target)
        val cutHead = requireNotNull(repository.revision(ref)) { "The cut has no $ref" }
        val fields = repository.text("log", "-1", "--format=%T%x00%P%x00%an%x00%ae%x00%aI%x00%cn%x00%ce%x00%cI", cutHead).trimEnd('\n').split('\u0000')
        val people = mapOf("GIT_AUTHOR_NAME" to fields[2], "GIT_AUTHOR_EMAIL" to fields[3], "GIT_AUTHOR_DATE" to fields[4],
            "GIT_COMMITTER_NAME" to fields[5], "GIT_COMMITTER_EMAIL" to fields[6], "GIT_COMMITTER_DATE" to fields[7])
        val message = repository.text("interpret-trailers", "--trailer", "${ExportProtocol.OriginLabel}: $lastRoot",
            input = repository.text("log", "-1", "--format=%B", cutHead).trimEnd() + "\n")
        val parents = fields[1].split(' ').filter { it.isNotEmpty() }.flatMap { listOf("-p", it) }
        val head = repository.text("commit-tree", fields[0], *parents.toTypedArray(), environment = people, input = message).trim()
        repository.text("update-ref", ref, head, cutHead)
        val record = ExportCutRecord(ref, head, lastRoot, BuildModelReader.digest(text), repository.text("rev-list", "--count", head).trim().toInt())
        write(workspace.resolve("cut.json"), json.encodeToString(record))
        return record
    }
}
