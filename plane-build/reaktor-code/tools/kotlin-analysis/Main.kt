@file:OptIn(org.jetbrains.kotlin.analysis.api.KaExperimentalApi::class)
@file:Suppress("DEPRECATION")

package dev.shibasis.reaktor.code.kotlinanalysis

import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import kotlinx.serialization.json.*
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.standalone.buildStandaloneAnalysisAPISession
import org.jetbrains.kotlin.analysis.api.standalone.disposeGlobalStandaloneApplicationServices
import org.jetbrains.kotlin.analysis.api.projectStructure.KaModule
import org.jetbrains.kotlin.analysis.api.symbols.KaCallableSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassLikeSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaClassSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaConstructorSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaDeclarationSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaFunctionSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaSymbol
import org.jetbrains.kotlin.analysis.api.symbols.KaValueParameterSymbol
import org.jetbrains.kotlin.analysis.api.renderer.types.impl.KaTypeRendererForSource
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.analysis.api.types.KaDefinitelyNotNullType
import org.jetbrains.kotlin.analysis.api.types.KaFlexibleType
import org.jetbrains.kotlin.analysis.api.types.KaType
import org.jetbrains.kotlin.analysis.api.types.KaTypeParameterType
import org.jetbrains.kotlin.analysis.project.structure.builder.*
import org.jetbrains.kotlin.config.*
import org.jetbrains.kotlin.idea.references.mainReference
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.platform.CommonPlatforms
import org.jetbrains.kotlin.platform.TargetPlatform
import org.jetbrains.kotlin.platform.js.JsPlatforms
import org.jetbrains.kotlin.platform.jvm.JvmPlatforms
import org.jetbrains.kotlin.platform.konan.NativePlatforms
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.types.Variance
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

private const val version = "2.5.0"
private const val MaxModules = 2048
private val Capabilities = buildJsonObject {
    put("provider", "kotlin-analysis-api/$version")
    putJsonArray("ops") { add("capabilities"); add("resolve"); add("facts"); add("facts-binary"); add("release") }
    put("maxModules", MaxModules)
}
private fun hash(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { stream ->
        val buffer = ByteArray(65536)
        while (true) { val size = stream.read(buffer); if (size < 0) break; digest.update(buffer, 0, size) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
/** Bind the analyzed PSI to original bytes, including a possible BOM and CRLF line endings. */
private fun analyzedDigest(file: KtFile): String {
    val bytes = Files.readAllBytes(Path.of(file.virtualFile.path))
    val source = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    require(source.replace("\r\n", "\n").replace('\r', '\n') == file.text) {
        "Source changed during analysis"
    }
    return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

private fun hidden(declaration: KtNamedDeclaration): Boolean =
    generateSequence<PsiElement>(declaration) { it.parent }.filterIsInstance<KtNamedDeclaration>().any {
        it.hasModifier(KtTokens.PRIVATE_KEYWORD) || it.hasModifier(KtTokens.INTERNAL_KEYWORD)
    }

private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.strings(key: String) = get(key)?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
private fun JsonObject.keysOnly(vararg keys: String) = require(this.keys.all { it in keys }) { "Unknown target option: ${this.keys - keys.toSet()}" }

fun main(args: Array<String>) {
    if (args.firstOrNull() == "serve") {
        require(args.size == 2) { "Usage: run serve WORKSPACE" }
        return serve(Path.of(args[1]).toRealPath())
    }
    require(args.size == 3) { "Usage: run WORKSPACE RELATIVE_TARGET OUTPUT_ARTIFACT" }
    val root = Path.of(args[0]).toRealPath()
    fun local(name: String): Path {
        val path = root.resolve(name).normalize()
        val segments = name.split('/')
        var seenSrc = false
        val hasDisallowedSegment = segments.any { segment ->
            if (segment == "src") {
                seenSrc = true
                false
            } else if (segment == "build") {
                !seenSrc
            } else {
                segment in setOf("", ".", "..", ".git", ".gradle", "node_modules") || segment.startsWith(".env")
            }
        }
        require(name.isNotEmpty() && !Path.of(name).isAbsolute && !hasDisallowedSegment && '\\' !in name && path.startsWith(root) && path.toRealPath() == path && Files.isRegularFile(path)) { "Use canonical workspace files: $name" }
        require(Files.size(path) <= 524288) { "Source input exceeds Code scope: $name" }
        return path
    }
    val target = args[1]
    val manifestPath = local(target)
    val manifest = Json.parseToJsonElement(Files.readString(manifestPath)).jsonObject
    manifest.keysOnly("format", "compiler", "languageVersion", "apiVersion", "jdkHome", "jvmTarget", "modules")
    require(manifest.string("format") == "reaktor-kotlin-target-v1")
    require(manifest.string("compiler") == "kotlin/2.5.0") { "This producer is qualified for explicit Kotlin 2.5.0 inputs" }
    require(manifest.string("jvmTarget") == "25") { "This producer is qualified for JVM 25" }
    val language = requireNotNull(LanguageVersion.fromVersionString(manifest.string("languageVersion")))
    val api = requireNotNull(ApiVersion.parse(manifest.string("apiVersion")))
    require(language == LanguageVersion.KOTLIN_2_5 && api.versionString == "2.5") { "Use qualified language/API 2.5 settings" }
    val settings = LanguageVersionSettingsImpl(language, api, specificFeatures = mapOf(LanguageFeature.MultiPlatformProjects to LanguageFeature.State.ENABLED))
    val jvmPlatform = JvmPlatforms.jvmPlatformByTargetVersion(JvmTarget.JVM_25)
    val jdk = Path.of(manifest.string("jdkHome")).toRealPath()
    val binaryInputs = sortedMapOf<String, String>()
    fun binary(name: String): Path {
        val path = Path.of(name).toAbsolutePath().normalize()
        require(path.toRealPath() == path && Files.isRegularFile(path) && Files.size(path) <= 536870912) { "Use canonical binary inputs: $name" }
        require(binaryInputs.size < 256)
        binaryInputs[path.toString()] = hash(path)
        return path
    }
    binary(jdk.resolve("release").toString())
    binary(jdk.resolve("lib/modules").toString())
    require(Files.readString(jdk.resolve("release")).contains("JAVA_VERSION=\"25")) { "Use an explicit JDK 25" }
    val inputs = sortedMapOf(target to hash(manifestPath))
    val modules = manifest.getValue("modules").jsonArray.map { it.jsonObject }
    require(modules.size in 1..64)
    val sources = linkedMapOf<String, String>()
    modules.forEach { module ->
        module.keysOnly("name", "platform", "sources", "classpath", "dependsOn", "dependencies")
        require(module.string("platform") in setOf("common", "jvm")) { "Only common and JVM source modules are qualified" }
        require(module.strings("sources").isNotEmpty())
        module.strings("sources").forEach { name ->
            require(name.endsWith(".kt") && name !in sources && sources.size < 262_144) { "Each Kotlin source must belong to exactly one module: $name" }
            sources[name] = module.string("name")
            inputs[name] = hash(local(name))
        }
        module.strings("classpath").forEach(::binary)
    }
    val disposable = Disposer.newDisposable("Reaktor Kotlin semantic producer")
    try {
        val session = buildStandaloneAnalysisAPISession(disposable) {
            buildKtModuleProvider {
                platform = jvmPlatform
                val sdk = addModule(buildKtSdkModule {
                    libraryName = "jdk25"; platform = jvmPlatform
                    addBinaryRootsFromJdkHome(jdk, false)
                })
                val built = linkedMapOf<String, KaSourceModule>()
                modules.forEach { spec ->
                    val name = spec.string("name")
                    require(name.isNotBlank() && name.length <= 128 && name !in built)
                    val targetPlatform = if (spec.string("platform") == "common") CommonPlatforms.defaultCommonPlatform else jvmPlatform
                    val libraries = spec.strings("classpath").map { path -> addModule(buildKtLibraryModule {
                        libraryName = path; platform = targetPlatform; addBinaryRoot(Path.of(path))
                    }) }
                    built[name] = addModule(buildKtSourceModule {
                        moduleName = name; platform = targetPlatform; languageVersionSettings = settings
                        addSourceRoots(spec.strings("sources").map(::local))
                        libraries.forEach(::addRegularDependency)
                        if (spec.string("platform") == "jvm") addRegularDependency(sdk)
                        spec.strings("dependsOn").forEach { addDependsOnDependency(requireNotNull(built[it]) { "Declare dependsOn modules first: $it" }) }
                        spec.strings("dependencies").forEach { addRegularDependency(requireNotNull(built[it]) { "Declare dependency modules first: $it" }) }
                    })
                }
            }
        }
        fun sourcePath(element: PsiElement): String? {
            val file = element.containingFile?.virtualFile ?: return null
            val path = Path.of(file.path).normalize()
            return if (path.startsWith(root)) root.relativize(path).toString().replace('\\', '/').takeIf { it in sources } else null
        }
        fun identity(symbol: KaSymbol): String? {
            val psi = symbol.psi ?: return null
            val path = sourcePath(psi) ?: return null
            val declaration = psi as? KtNamedDeclaration ?: return null
            val anchor = declaration.nameIdentifier ?: return null
            return "kotlin ${sources.getValue(path)}/$path#${anchor.textOffset}"
        }
        val documents = session.modulesWithFiles.values.flatten().filterIsInstance<KtFile>().sortedBy { sourcePath(it) }.map { file ->
            val path = requireNotNull(sourcePath(file))
            val original = Files.readString(local(path))
            require(original.replace("\r\n", "\n").replace('\r', '\n') == file.text) { "Unexpected PSI/source normalization: $path" }
            val psiLines = buildList { add(0); file.text.forEachIndexed { i, c -> if (c == '\n') add(i + 1) } }
            fun position(offset: Int): Pair<Int, Int> {
                val found = psiLines.binarySearch(offset)
                val line = if (found >= 0) found else -found - 2
                return line to (offset - psiLines[line])
            }
            fun occurrence(element: PsiElement, symbol: String, definition: Boolean): JsonObject {
                val (startLine, startColumn) = position(element.textRange.startOffset)
                val (endLine, endColumn) = position(element.textRange.endOffset)
                require(startLine == endLine)
                return buildJsonObject {
                    put("symbol", symbol); put("symbol_roles", if (definition) 1 else 0)
                    putJsonArray("range") { add(startLine); add(startColumn); add(endColumn) }
                }
            }
            val occurrences = analyze(file) {
                val errors = file.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter { it.severity.name == "ERROR" }
                require(errors.isEmpty()) { "Unqualified compilation in $path: ${errors.take(12).joinToString { it.defaultMessage }}" }
                buildList {
                    PsiTreeUtil.collectElementsOfType(file, KtNamedDeclaration::class.java).forEach { declaration ->
                        if (declaration.nameIdentifier != null) identity(declaration.symbol)?.let { add(occurrence(declaration.nameIdentifier!!, it, true)) }
                    }
                    PsiTreeUtil.collectElementsOfType(file, KtNameReferenceExpression::class.java).forEach { reference ->
                        reference.mainReference.resolveToSymbol()?.let(::identity)?.let { add(occurrence(reference, it, false)) }
                    }
                }.distinct()
            }
            buildJsonObject { put("relative_path", path); put("position_encoding", 2); put("occurrences", JsonArray(occurrences)) }
        }
        require(documents.size == sources.size) { "Analysis did not load every declared source" }
        inputs.forEach { (name, expected) -> require(hash(local(name)) == expected) { "Source changed during analysis: $name" } }
        binaryInputs.forEach { (name, expected) -> require(hash(Path.of(name)) == expected) { "Binary changed during analysis: $name" } }
        val artifact = buildJsonObject {
            put("format", "reaktor-scip-v1"); put("target", target)
            put("compiler", "kotlin-analysis/$version (target kotlin/2.5.0, language/api 2.5, JVM 25)")
            put("inputs", JsonObject(inputs.mapValues { JsonPrimitive(it.value) }))
            put("binaryInputs", JsonObject(binaryInputs.mapValues { JsonPrimitive(it.value) }))
            putJsonObject("index") {
                putJsonObject("metadata") {
                    put("project_root", root.toUri().toString())
                    putJsonObject("tool_info") { put("name", "kotlin-analysis-api"); put("version", version) }
                }
                put("documents", JsonArray(documents))
            }
        }.toString()
        require(artifact.toByteArray().size <= 16777216)
        val output = Path.of(args[2]).toAbsolutePath().normalize()
        require(output !in inputs.keys.map { root.resolve(it) } && output.toString() !in binaryInputs)
        Files.createDirectories(output.parent)
        val temporary = Files.createTempFile(output.parent, ".kotlin-index-", ".tmp")
        try { Files.writeString(temporary, artifact); Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        finally { Files.deleteIfExists(temporary) }
        println(buildJsonObject { put("artifact", output.toString()); put("provider", "kotlin-analysis-api/$version"); put("digest", hash(output)); put("documents", documents.size) })
    } finally {
        Disposer.dispose(disposable)
        disposeGlobalStandaloneApplicationServices()
    }
}

private class Warm(val digest: String, val disposable: com.intellij.openapi.Disposable, val files: Map<String, KtFile>, val stamps: Map<Path, Pair<Long, Long>>, val skipped: List<String>,
    val modules: Map<String, String>) {
    val paths: Map<KtFile, String> = files.entries.associate { (path, file) -> file to path }
    fun fresh() = stamps.all { (path, stamp) -> runCatching { Files.getLastModifiedTime(path).toMillis() to Files.size(path) }.getOrNull() == stamp }
    fun close() = Disposer.dispose(disposable)
}

class Resolver(root: Path) : java.util.function.Function<String, String>, AutoCloseable {
    private val root = root.toRealPath()
    private var warm: Warm? = null

    override fun apply(line: String): String {
        val started = System.nanoTime()
        val request = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
        val op = request?.get("op")?.jsonPrimitive?.contentOrNull
        val reply = when {
            request == null -> buildJsonObject { put("error", "Unreadable request") }
            op == "capabilities" -> Capabilities
            op == "release" -> buildJsonObject { put("released", warm != null) }.also { warm?.close(); warm = null }
            else -> runCatching {
                val (session, reused) = sessionFor(request)
                val answer = if (op == "facts") facts(session, request) else resolve(session, request)
                JsonObject(answer + ("warm" to JsonPrimitive(reused)))
            }.getOrElse { failure -> buildJsonObject { put("error", (failure.message ?: failure.toString()).take(2000)) } }
        }
        return JsonObject(reply + mapOf("id" to (request?.get("id") ?: JsonNull), "millis" to JsonPrimitive((System.nanoTime() - started) / 1_000_000))).toString()
    }

    /**
     * Zero-JSON binary entrypoint invoked directly across the isolated `URLClassLoader` boundary.
     * Emits an integrity-checked `RKFACT01` binary batch without intermediate `JsonObject` trees.
     */
    fun applyBinary(line: String): ByteArray {
        val started = System.nanoTime()
        val request = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull()
            ?: return encodeBinaryError("Unreadable request", (System.nanoTime() - started) / 1_000_000)
        return runCatching {
            val (session, reused) = sessionFor(request)
            factsBinary(session, request, warmHit = reused, startedNanos = started)
        }.getOrElse { failure ->
            encodeBinaryError((failure.message ?: failure.toString()).take(2000), (System.nanoTime() - started) / 1_000_000)
        }
    }

    private fun sessionFor(request: JsonObject): Pair<Warm, Boolean> {
        val digest = MessageDigest.getInstance("SHA-256").digest((request.getValue("modules").toString() + "\u0000" + request.string("jdkHome") + "\u0000" +
            request["platform"] + "\u0000" + request["konanTarget"]).toByteArray())
            .joinToString("") { "%02x".format(it) }
        val reused = warm?.takeIf { it.digest == digest && it.fresh() }
        val session = reused ?: run {
            warm?.close()
            warm = null
            open(root, request, digest).also { warm = it }
        }
        return session to (reused != null)
    }

    override fun close() {
        try { warm?.close() } finally {
            warm = null
            disposeGlobalStandaloneApplicationServices()
        }
    }
}

private fun serve(root: Path) {
    val protocol = java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, Charsets.UTF_8)
    System.setOut(System.err)
    Resolver(root).use { resolver ->
        System.`in`.bufferedReader(Charsets.UTF_8).lineSequence().filter(String::isNotBlank).forEach { protocol.println(resolver.apply(it)) }
    }
}

private fun open(root: Path, request: JsonObject, digest: String): Warm {
    val jdk = Path.of(request.string("jdkHome")).toRealPath()
    val jvm = JvmPlatforms.jvmPlatformByTargetVersion(JvmTarget.JVM_25)
    val konanTarget = request["konanTarget"]?.jsonPrimitive?.contentOrNull
    fun platformOf(name: String): TargetPlatform = when (name) {
        "jvm" -> jvm
        "common" -> CommonPlatforms.defaultCommonPlatform
        "js" -> JsPlatforms.defaultJsPlatform
        "native" -> NativePlatforms.nativePlatformByTargetNames(listOf(requireNotNull(konanTarget) { "A native session names its konanTarget" }))
        else -> error("Unknown platform $name")
    }
    val family = request["platform"]?.jsonPrimitive?.contentOrNull ?: "jvm"
    val settings = LanguageVersionSettingsImpl(LanguageVersion.KOTLIN_2_5, requireNotNull(ApiVersion.parse("2.5")),
        specificFeatures = mapOf(LanguageFeature.MultiPlatformProjects to LanguageFeature.State.ENABLED))
    val modules = request.getValue("modules").jsonArray.map { it.jsonObject }
    require(modules.size in 1..MaxModules) { "A session holds 1 to $MaxModules modules" }
    val stamps = linkedMapOf<Path, Pair<Long, Long>>()
    val skipped = mutableListOf<String>()
    val owners = HashMap<String, String>()
    val disposable = Disposer.newDisposable("Reaktor Kotlin resolver")
    try {
        val session = buildStandaloneAnalysisAPISession(disposable) {
            buildKtModuleProvider {
                platform = platformOf(family)
                val sdk = if (family == "jvm") addModule(buildKtSdkModule {
                    libraryName = "jdk"; platform = jvm
                    addBinaryRootsFromJdkHome(jdk, false)
                }) else null
                val libraries = HashMap<Pair<String, String>, KaModule>()
                val built = linkedMapOf<String, KaSourceModule>()
                modules.forEach { spec ->
                    val name = spec.string("name")
                    require(name.isNotBlank() && name !in built) { "Each module needs its own name: $name" }
                    val kind = spec.string("platform")
                    val target = platformOf(kind)
                    val sources = spec.strings("sources").mapNotNull { relative ->
                        root.resolve(relative).normalize().takeIf { it.startsWith(root) && it.toString().endsWith(".kt") && Files.isRegularFile(it) } ?: run { skipped += relative; null }
                    }
                    sources.forEach { stamps[it] = Files.getLastModifiedTime(it).toMillis() to Files.size(it); owners[root.relativize(it).toString().replace('\\', '/')] = name }
                    val classpath = spec.strings("classpath").map { Path.of(it) }.filter { Files.exists(it) }
                    built[name] = addModule(buildKtSourceModule {
                        moduleName = name; platform = target; languageVersionSettings = settings
                        addSourceRoots(sources)
                        classpath.forEach { path ->
                            addRegularDependency(libraries.getOrPut(path.toString() to kind) {
                                addModule(buildKtLibraryModule { libraryName = path.toString(); platform = target; addBinaryRoot(path) })
                            })
                        }
                        if (kind == "jvm" && sdk != null) addRegularDependency(sdk)
                        spec.strings("dependsOn").mapNotNull { built[it] }.forEach(::addDependsOnDependency)
                        spec.strings("dependencies").mapNotNull { built[it] }.forEach(::addRegularDependency)
                        spec.strings("friends").mapNotNull { built[it] }.forEach(::addFriendDependency)
                    })
                }
            }
        }
        val files = session.modulesWithFiles.values.flatten().filterIsInstance<KtFile>().mapNotNull { file ->
            val path = Path.of(file.virtualFile.path).normalize()
            if (path.startsWith(root)) root.relativize(path).toString().replace('\\', '/') to file else null
        }.toMap()
        return Warm(digest, disposable, files, stamps, skipped, owners)
    } catch (failure: Throwable) {
        Disposer.dispose(disposable)
        throw failure
    }
}

private fun resolve(warm: Warm, request: JsonObject): JsonObject {
    val starts = HashMap<KtFile, IntArray>()
    fun lines(file: KtFile) = starts.getOrPut(file) { (listOf(0) + file.text.indices.filter { file.text[it] == '\n' }.map { it + 1 }).toIntArray() }
    fun offset(file: KtFile, line: Int, column: Int): Int? = lines(file).getOrNull(line)?.plus(column)?.takeIf { it <= file.textLength }
    fun place(element: PsiElement): String? {
        val file = element.containingFile as? KtFile ?: return null
        val path = warm.paths[file] ?: return null
        val all = lines(file)
        val offset = element.textOffset
        val line = all.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
        return "$path:$line:${offset - all[line]}"
    }
    fun KaSession.identity(symbol: KaSymbol): String? {
        val real = (symbol as? KaCallableSymbol)?.fakeOverrideOriginal ?: symbol
        val declared = if (real is KaConstructorSymbol) real.containingDeclaration ?: real else real
        (declared.psi as? KtNamedDeclaration)?.nameIdentifier?.let(::place)?.let { return it }
        return (declared as? KaCallableSymbol)?.callableId?.let { "external:$it" } ?: (declared as? KaClassLikeSymbol)?.classId?.let { "external:$it" }
    }
    fun KaSession.related(symbol: KaDeclarationSymbol): List<String> =
        ((symbol as? KaCallableSymbol)?.allOverriddenSymbols.orEmpty().toList() + symbol.getExpectsForActual()).mapNotNull { identity(it) }
    fun declarationAt(file: KtFile, offset: Int): KtNamedDeclaration? =
        PsiTreeUtil.getParentOfType(file.findElementAt(offset), KtNamedDeclaration::class.java, false)?.takeIf { it.nameIdentifier?.textRange?.containsOffset(offset) == true }

    val asked = request.getValue("declaration").jsonObject
    val targetFile = requireNotNull(warm.files[asked.string("path")]) { "The declaration's file is not in this session: ${asked.string("path")}" }
    val targetOffset = requireNotNull(offset(targetFile, asked.getValue("line").jsonPrimitive.int, asked.getValue("column").jsonPrimitive.int)) { "No such position" }
    val declaration = requireNotNull(declarationAt(targetFile, targetOffset)) { "No declaration name at ${asked.string("path")}:${asked.getValue("line")}:${asked.getValue("column")}" }
    val target = requireNotNull(place(requireNotNull(declaration.nameIdentifier)))
    val edges = HashMap<String, MutableSet<String>>()
    fun link(a: String, b: String) { edges.getOrPut(a) { linkedSetOf() } += b; edges.getOrPut(b) { linkedSetOf() } += a }
    analyze(declaration) { related(declaration.symbol).forEach { link(target, it) } }

    class Candidate(val path: String, val line: Int, val column: Int, val file: KtFile?, val offset: Int?)
    val candidates = request["candidates"]?.jsonArray.orEmpty().map { it.jsonObject }.map { candidate ->
        val path = candidate.string("path")
        val line = candidate.getValue("line").jsonPrimitive.int
        val column = candidate.getValue("column").jsonPrimitive.int
        val file = warm.files[path]
        Candidate(path, line, column, file, file?.let { offset(it, line, column) })
    }
    val declared = HashMap<Candidate, String>()
    val resolved = HashMap<Candidate, List<String>>()
    candidates.forEach { candidate ->
        val file = candidate.file ?: return@forEach
        val offset = candidate.offset ?: return@forEach
        val named = declarationAt(file, offset)
        if (named != null) {
            val identity = place(requireNotNull(named.nameIdentifier)) ?: return@forEach
            declared[candidate] = identity
            runCatching { analyze(named) { related(named.symbol).forEach { link(identity, it) } } }
            return@forEach
        }
        val name = PsiTreeUtil.getParentOfType(file.findElementAt(offset), KtSimpleNameExpression::class.java, false) ?: return@forEach
        resolved[candidate] = runCatching { analyze(name) { name.mainReference.resolveToSymbols().mapNotNull { identity(it) }.distinct() } }.getOrDefault(emptyList())
    }
    val family = linkedSetOf(target)
    val pending = ArrayDeque(listOf(target))
    while (pending.isNotEmpty()) edges[pending.removeFirst()].orEmpty().forEach { if (family.add(it)) pending.addLast(it) }
    return buildJsonObject {
        put("target", target)
        putJsonArray("family") { family.filterNot { it.startsWith("external:") }.forEach { add(it) } }
        putJsonArray("external") { family.filter { it.startsWith("external:") }.forEach { add(it) } }
        putJsonArray("skipped") { warm.skipped.take(20).forEach { add(it) } }
        putJsonArray("decisions") {
            candidates.forEach { candidate ->
                addJsonObject {
                    put("path", candidate.path); put("line", candidate.line); put("column", candidate.column)
                    val identities = declared[candidate]?.let(::listOf) ?: resolved[candidate]
                    put("verdict", when {
                        candidate.file == null -> "outside"
                        identities == null -> "unresolved"
                        identities.isEmpty() -> "unresolved"
                        identities.all { it in family } -> "target"
                        identities.any { it in family } -> "mixed"
                        else -> "other"
                    })
                    identities?.takeIf { it.isNotEmpty() }?.let { found -> putJsonArray("resolved") { found.take(4).forEach { add(it) } } }
                }
            }
        }
    }
}

private fun facts(warm: Warm, request: JsonObject): JsonObject {
    val wanted = request["files"]?.jsonArray?.map { it.jsonPrimitive.content } ?: warm.files.keys.sorted()
    val starts = HashMap<KtFile, IntArray>()
    fun lines(file: KtFile) = starts.getOrPut(file) { (listOf(0) + file.text.indices.filter { file.text[it] == '\n' }.map { it + 1 }).toIntArray() }
    fun position(file: KtFile, offset: Int): Pair<Int, Int> {
        val all = lines(file)
        val line = all.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
        return line to offset - all[line]
    }
    val table = LinkedHashMap<String, Int>()
    fun intern(address: String) = table.getOrPut(address) { table.size }
    fun KaSession.erasure(type: KaType): String = when (type) {
        is KaClassType -> type.classId.asFqNameString()
        is KaTypeParameterType -> type.symbol.upperBounds.firstOrNull()?.let { erasure(it) } ?: "kotlin.Any"
        is KaFlexibleType -> erasure(type.lowerBound)
        is KaDefinitelyNotNullType -> erasure(type.original)
        else -> "?"
    }
    fun KaSession.address(symbol: KaSymbol): String? {
        val real = (symbol as? KaCallableSymbol)?.fakeOverrideOriginal ?: symbol
        val file = real.psi?.containingFile as? KtFile
        val owner = file?.let { warm.paths[it] }?.let { warm.modules[it] } ?: return null
        val local = { (real.psi as? KtNamedDeclaration)?.nameIdentifier?.let { name -> position(file, name.textOffset).let { (line, column) -> "kotlin-local:${warm.paths[file]}:$line:$column" } } }
        return when (real) {
            is KaClassLikeSymbol -> real.classId?.takeUnless { it.isLocal }?.let { "kotlin:${it.asString()}@$owner" } ?: local()
            is KaConstructorSymbol -> real.containingClassId?.takeUnless { it.isLocal }
                ?.let { "kotlin:${it.asString()}#<init>(${real.valueParameters.joinToString(",") { parameter -> erasure(parameter.returnType) }})@$owner" } ?: local()
            is KaCallableSymbol -> real.callableId?.takeUnless { it.isLocal }?.let { id ->
                val container = id.classId?.asString() ?: (id.packageName.asString().replace('.', '/') + "/")
                val receiver = real.receiverParameter?.returnType?.let { "[${erasure(it)}]" }.orEmpty()
                val parameters = (real as? KaFunctionSymbol)?.valueParameters?.joinToString(",", "(", ")") { erasure(it.returnType) }.orEmpty()
                "kotlin:$container#${id.callableName}$receiver$parameters@$owner"
            } ?: local()
            else -> local()
        }
    }
    fun kind(declaration: KtNamedDeclaration): String? = when (declaration) {
        is KtClass -> when { declaration.isInterface() -> "interface"; declaration.isEnum() -> "enum"; else -> "class" }
        is KtObjectDeclaration -> if (declaration.isCompanion()) "companion" else "object"
        is KtNamedFunction -> if (declaration.isLocal) null else "function"
        is KtProperty -> if (declaration.isLocal) null else "property"
        is KtParameter -> if (declaration.hasValOrVar() && declaration.ownerFunction is KtPrimaryConstructor) "property" else null
        is KtTypeAlias -> "typealias"
        is KtEnumEntry -> "enum entry"
        else -> null
    }
    val skipped = mutableListOf<String>()
    val files = wanted.mapNotNull { path ->
        val file = warm.files[path] ?: return@mapNotNull null.also { skipped += path }
        runCatching {
            val parents = HashMap<KtNamedDeclaration, Int?>()
            analyze(file) {
                fun parent(element: PsiElement): Int? {
                    val owner = generateSequence(PsiTreeUtil.getParentOfType(element, KtNamedDeclaration::class.java, true)) {
                        PsiTreeUtil.getParentOfType(it, KtNamedDeclaration::class.java, true)
                    }.firstOrNull { kind(it) != null } ?: return null
                    return parents.getOrPut(owner) { address(owner.symbol)?.let(::intern) }
                }
                val declarations = PsiTreeUtil.collectElementsOfType(file, KtNamedDeclaration::class.java).mapNotNull { declaration ->
                    val shown = kind(declaration) ?: return@mapNotNull null
                    val name = declaration.nameIdentifier ?: return@mapNotNull null
                    val symbol = (declaration as? KtParameter)?.let { (it.symbol as? KaValueParameterSymbol)?.generatedPrimaryConstructorProperty } ?: declaration.symbol
                    val address = address(symbol) ?: return@mapNotNull null
                    val (line, column) = position(file, name.textOffset)
                    val type = (symbol as? KaCallableSymbol)?.returnType
                    buildJsonObject {
                        put("a", intern(address)); put("k", shown); put("n", declaration.name ?: name.text); put("l", line); put("c", column)
                        put("e", position(file, declaration.textRange.endOffset).first)
                        if (hidden(declaration)) put("h", true)
                        parent(declaration)?.let { put("p", it) }
                        type?.let { put("t", it.render(KaTypeRendererForSource.WITH_SHORT_NAMES, position = Variance.INVARIANT)) }
                        (type as? KaClassType)?.symbol?.let { address(it) }?.let { put("ta", intern(it)) }
                        val supertypes = (symbol as? KaClassSymbol)?.superTypes.orEmpty().mapNotNull { (it as? KaClassType)?.symbol?.let { found -> address(found) } }
                        if (supertypes.isNotEmpty()) putJsonArray("s") { supertypes.forEach { add(intern(it)) } }
                        val overrides = (symbol as? KaCallableSymbol)?.directlyOverriddenSymbols?.mapNotNull { address(it) }?.toList().orEmpty()
                        if (overrides.isNotEmpty()) putJsonArray("o") { overrides.forEach { add(intern(it)) } }
                        val expects = runCatching { symbol.getExpectsForActual().mapNotNull { address(it) } }.getOrDefault(emptyList())
                        if (expects.isNotEmpty()) putJsonArray("x") { expects.forEach { add(intern(it)) } }
                    }
                }
                val references = PsiTreeUtil.collectElementsOfType(file, KtSimpleNameExpression::class.java)
                    .filter { it is KtNameReferenceExpression || it is KtOperationReferenceExpression }.mapNotNull { reference ->
                    val symbols = runCatching { reference.mainReference.resolveToSymbols() }.getOrNull() ?: return@mapNotNull null
                    val targets = symbols.mapNotNull { address(it) }.distinct().filterNot { it.startsWith("kotlin-local:") }
                    val operator = reference is KtOperationReferenceExpression
                    val unresolved = symbols.isEmpty() && !operator
                    if (targets.isEmpty() && !unresolved) return@mapNotNull null
                    val (line, column) = position(file, reference.textOffset)
                    val call = operator || (reference.parent as? KtCallExpression)?.calleeExpression == reference
                    val imported = PsiTreeUtil.getParentOfType(reference, KtImportDirective::class.java, true) != null
                    val sign = (reference as? KtOperationReferenceExpression)?.operationSignTokenType != null
                    buildJsonObject {
                        put("l", line); put("c", column)
                        if (targets.isNotEmpty()) putJsonArray("t") { targets.forEach { add(intern(it)) } }
                        parent(reference)?.let { put("p", it) }
                        val flags = (if (call) 1 else 0) or (if (imported) 2 else 0) or (if (unresolved) 4 else 0) or (if (sign) 8 else 0)
                        if (flags != 0) put("f", flags)
                    }
                }
                buildJsonObject {
                    put("path", path)
                    put("digest", analyzedDigest(file))
                    put("module", warm.modules[path] ?: "")
                    put("declarations", JsonArray(declarations)); put("references", JsonArray(references))
                }
            }
        }.getOrElse { failure -> skipped += "$path: ${failure.message ?: failure}".take(300); null }
    }
    return buildJsonObject {
        putJsonArray("addresses") { table.keys.forEach { add(it) } }
        put("files", JsonArray(files))
        putJsonArray("skipped") { skipped.take(50).forEach { add(it) } }
    }
}

private val RkFactMagic = "RKFACT01".toByteArray(Charsets.US_ASCII)
private const val RkFactVersion = 1
private const val RkFactHeaderBytes = 64
private const val RkFactFlagWarm = 1
private const val RkFactFlagDigest = 2

private class BinOut(initialCap: Int = 4096) {
    var buf = ByteArray(initialCap)
        private set
    var pos = 0
        private set

    private fun ensure(extra: Int) {
        if (pos + extra <= buf.size) return
        var cap = buf.size * 2
        while (cap < pos + extra) cap *= 2
        buf = buf.copyOf(cap)
    }

    fun writeU16(v: Int) {
        ensure(2)
        buf[pos++] = (v and 0xFF).toByte()
        buf[pos++] = ((v ushr 8) and 0xFF).toByte()
    }

    fun writeI32(v: Int) {
        ensure(4)
        buf[pos++] = (v and 0xFF).toByte()
        buf[pos++] = ((v ushr 8) and 0xFF).toByte()
        buf[pos++] = ((v ushr 16) and 0xFF).toByte()
        buf[pos++] = ((v ushr 24) and 0xFF).toByte()
    }

    fun writeI64(v: Long) {
        writeI32(v.toInt())
        writeI32((v ushr 32).toInt())
    }

    fun writeBytes(src: ByteArray, off: Int = 0, len: Int = src.size - off) {
        ensure(len)
        System.arraycopy(src, off, buf, pos, len)
        pos += len
    }

    fun writeStringEntry(s: String) {
        val utf8 = s.toByteArray(Charsets.UTF_8)
        if (utf8.size < 0xFFFF) {
            writeU16(utf8.size)
        } else {
            writeU16(0xFFFF)
            writeI32(utf8.size)
        }
        writeBytes(utf8)
    }
}

private fun putI32At(dst: ByteArray, off: Int, v: Int) {
    dst[off] = (v and 0xFF).toByte()
    dst[off + 1] = ((v ushr 8) and 0xFF).toByte()
    dst[off + 2] = ((v ushr 16) and 0xFF).toByte()
    dst[off + 3] = ((v ushr 24) and 0xFF).toByte()
}

private fun putI64At(dst: ByteArray, off: Int, v: Long) {
    putI32At(dst, off, v.toInt())
    putI32At(dst, off + 4, (v ushr 32).toInt())
}

private fun finalizeRkFact(
    flags: Int,
    millis: Long,
    errorStrIdx: Int,
    addrCount: Int,
    strings: List<String>,
    fileCount: Int,
    compilers: List<Int>,
    skipped: List<Int>,
    filesPayload: BinOut,
): ByteArray {
    val out = BinOut(RkFactHeaderBytes + strings.size * 32 + filesPayload.pos + 128)
    out.writeBytes(RkFactMagic)
    out.writeI32(RkFactVersion)
    out.writeI32(flags or RkFactFlagDigest)
    out.writeI64(millis)
    out.writeI32(errorStrIdx)
    out.writeI32(addrCount)
    out.writeI32(strings.size)
    out.writeI32(fileCount)
    out.writeI32(compilers.size)
    out.writeI32(skipped.size)
    out.writeBytes(ByteArray(16)) // digest slot [48..63] zeroed before hashing
    for (s in strings) out.writeStringEntry(s)
    for (c in compilers) out.writeI32(c)
    for (sk in skipped) out.writeI32(sk)
    out.writeBytes(filesPayload.buf, 0, filesPayload.pos)
    val bytes = out.buf.copyOf(out.pos)
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    System.arraycopy(digest, 0, bytes, 48, 16)
    return bytes
}

private fun encodeBinaryError(message: String, millis: Long): ByteArray =
    finalizeRkFact(
        flags = 0,
        millis = millis,
        errorStrIdx = 0,
        addrCount = 0,
        strings = listOf(message),
        fileCount = 0,
        compilers = emptyList(),
        skipped = emptyList(),
        filesPayload = BinOut(0),
    )

private fun factsBinary(warm: Warm, request: JsonObject, warmHit: Boolean, startedNanos: Long): ByteArray {
    val wanted = request["files"]?.jsonArray?.map { it.jsonPrimitive.content } ?: warm.files.keys.sorted()
    val starts = HashMap<KtFile, IntArray>()
    fun lines(file: KtFile) = starts.getOrPut(file) { (listOf(0) + file.text.indices.filter { file.text[it] == '\n' }.map { it + 1 }).toIntArray() }
    fun position(file: KtFile, offset: Int): Pair<Int, Int> {
        val all = lines(file)
        val line = all.binarySearch(offset).let { if (it >= 0) it else -it - 2 }
        return line to offset - all[line]
    }

    val addrMap = LinkedHashMap<String, Int>()
    val addrList = ArrayList<String>(256)
    fun internAddr(address: String): Int = addrMap.getOrPut(address) {
        val id = addrList.size
        addrList.add(address)
        id
    }

    // Extra non-address strings (kinds, names, types, paths, modules, skipped) are indexed AFTER addrList,
    // so we collect them in a separate table and patch/offset once addrList is finalized!
    val extraMap = LinkedHashMap<String, Int>()
    val extraList = ArrayList<String>(256)
    fun internExtra(text: String): Int = extraMap.getOrPut(text) {
        val id = extraList.size
        extraList.add(text)
        id
    }

    class RawDecl(
        val addr: Int, val kindExtra: Int, val nameExtra: Int,
        val line: Int, val col: Int, val end: Int,
        val parent: Int, val typeExtra: Int, val typeAddr: Int,
        val supers: IntArray, val overs: IntArray, val expects: IntArray,
        val hidden: Boolean,
    )
    class RawRef(val line: Int, val col: Int, val parent: Int, val flags: Int, val targets: IntArray)
    class RawFile(
        val pathExtra: Int,
        val moduleExtra: Int,
        val digestExtra: Int,
        val decls: List<RawDecl>,
        val refs: List<RawRef>,
    )

    fun KaSession.erasure(type: KaType): String = when (type) {
        is KaClassType -> type.classId.asFqNameString()
        is KaTypeParameterType -> type.symbol.upperBounds.firstOrNull()?.let { erasure(it) } ?: "kotlin.Any"
        is KaFlexibleType -> erasure(type.lowerBound)
        is KaDefinitelyNotNullType -> erasure(type.original)
        else -> "?"
    }
    fun KaSession.address(symbol: KaSymbol): String? {
        val real = (symbol as? KaCallableSymbol)?.fakeOverrideOriginal ?: symbol
        val file = real.psi?.containingFile as? KtFile
        val owner = file?.let { warm.paths[it] }?.let { warm.modules[it] } ?: return null
        val local = { (real.psi as? KtNamedDeclaration)?.nameIdentifier?.let { name -> position(file, name.textOffset).let { (line, column) -> "kotlin-local:${warm.paths[file]}:$line:$column" } } }
        return when (real) {
            is KaClassLikeSymbol -> real.classId?.takeUnless { it.isLocal }?.let { "kotlin:${it.asString()}@$owner" } ?: local()
            is KaConstructorSymbol -> real.containingClassId?.takeUnless { it.isLocal }
                ?.let { "kotlin:${it.asString()}#<init>(${real.valueParameters.joinToString(",") { parameter -> erasure(parameter.returnType) }})@$owner" } ?: local()
            is KaCallableSymbol -> real.callableId?.takeUnless { it.isLocal }?.let { id ->
                val container = id.classId?.asString() ?: (id.packageName.asString().replace('.', '/') + "/")
                val receiver = real.receiverParameter?.returnType?.let { "[${erasure(it)}]" }.orEmpty()
                val parameters = (real as? KaFunctionSymbol)?.valueParameters?.joinToString(",", "(", ")") { erasure(it.returnType) }.orEmpty()
                "kotlin:$container#${id.callableName}$receiver$parameters@$owner"
            } ?: local()
            else -> local()
        }
    }
    fun kind(declaration: KtNamedDeclaration): String? = when (declaration) {
        is KtClass -> when { declaration.isInterface() -> "interface"; declaration.isEnum() -> "enum"; else -> "class" }
        is KtObjectDeclaration -> if (declaration.isCompanion()) "companion" else "object"
        is KtNamedFunction -> if (declaration.isLocal) null else "function"
        is KtProperty -> if (declaration.isLocal) null else "property"
        is KtParameter -> if (declaration.hasValOrVar() && declaration.ownerFunction is KtPrimaryConstructor) "property" else null
        is KtTypeAlias -> "typealias"
        is KtEnumEntry -> "enum entry"
        else -> null
    }

    val skipped = ArrayList<Int>()
    val files = ArrayList<RawFile>(wanted.size)
    val emptyInts = IntArray(0)

    for (path in wanted) {
        val file = warm.files[path] ?: run { skipped += internExtra(path); continue }
        runCatching {
            val parents = HashMap<KtNamedDeclaration, Int?>()
            analyze(file) {
                fun parent(element: PsiElement): Int? {
                    val owner = generateSequence(PsiTreeUtil.getParentOfType(element, KtNamedDeclaration::class.java, true)) {
                        PsiTreeUtil.getParentOfType(it, KtNamedDeclaration::class.java, true)
                    }.firstOrNull { kind(it) != null } ?: return null
                    return parents.getOrPut(owner) { address(owner.symbol)?.let(::internAddr) }
                }
                val declElements = PsiTreeUtil.collectElementsOfType(file, KtNamedDeclaration::class.java)
                val decls = ArrayList<RawDecl>(declElements.size)
                for (declaration in declElements) {
                    val shown = kind(declaration) ?: continue
                    val name = declaration.nameIdentifier ?: continue
                    val symbol = (declaration as? KtParameter)?.let { (it.symbol as? KaValueParameterSymbol)?.generatedPrimaryConstructorProperty } ?: declaration.symbol
                    val addr = address(symbol) ?: continue
                    val (line, column) = position(file, name.textOffset)
                    val endLine = position(file, declaration.textRange.endOffset).first
                    val type = (symbol as? KaCallableSymbol)?.returnType
                    val typeText = type?.render(KaTypeRendererForSource.WITH_SHORT_NAMES, position = Variance.INVARIANT)
                    val typeAddr = (type as? KaClassType)?.symbol?.let { address(it) }?.let(::internAddr) ?: -1
                    val superList = (symbol as? KaClassSymbol)?.superTypes.orEmpty().mapNotNull { (it as? KaClassType)?.symbol?.let { found -> address(found) } }
                    val supers = if (superList.isEmpty()) emptyInts else IntArray(superList.size) { internAddr(superList[it]) }
                    val overList = (symbol as? KaCallableSymbol)?.directlyOverriddenSymbols?.mapNotNull { address(it) }?.toList().orEmpty()
                    val overs = if (overList.isEmpty()) emptyInts else IntArray(overList.size) { internAddr(overList[it]) }
                    val expList = runCatching { symbol.getExpectsForActual().mapNotNull { address(it) } }.getOrDefault(emptyList())
                    val expects = if (expList.isEmpty()) emptyInts else IntArray(expList.size) { internAddr(expList[it]) }
                    decls.add(
                        RawDecl(
                            addr = internAddr(addr),
                            kindExtra = internExtra(shown),
                            nameExtra = internExtra(declaration.name ?: name.text),
                            line = line,
                            col = column,
                            end = endLine,
                            parent = parent(declaration) ?: -1,
                            typeExtra = typeText?.let(::internExtra) ?: -1,
                            typeAddr = typeAddr,
                            supers = supers,
                            overs = overs,
                            expects = expects,
                            hidden = hidden(declaration),
                        ),
                    )
                }
                val refElements = PsiTreeUtil.collectElementsOfType(file, KtSimpleNameExpression::class.java)
                val refs = ArrayList<RawRef>(refElements.size)
                for (reference in refElements) {
                    if (reference !is KtNameReferenceExpression && reference !is KtOperationReferenceExpression) continue
                    val symbols = runCatching { reference.mainReference.resolveToSymbols() }.getOrNull() ?: continue
                    val targets = symbols.mapNotNull { address(it) }.distinct().filterNot { it.startsWith("kotlin-local:") }
                    val operator = reference is KtOperationReferenceExpression
                    val unresolved = symbols.isEmpty() && !operator
                    if (targets.isEmpty() && !unresolved) continue
                    val (line, column) = position(file, reference.textOffset)
                    val call = operator || (reference.parent as? KtCallExpression)?.calleeExpression == reference
                    val imported = PsiTreeUtil.getParentOfType(reference, KtImportDirective::class.java, true) != null
                    val sign = (reference as? KtOperationReferenceExpression)?.operationSignTokenType != null
                    val flags = (if (call) 1 else 0) or (if (imported) 2 else 0) or (if (unresolved) 4 else 0) or (if (sign) 8 else 0)
                    val targetIds = if (targets.isEmpty()) emptyInts else IntArray(targets.size) { internAddr(targets[it]) }
                    refs.add(RawRef(line, column, parent(reference) ?: -1, flags, targetIds))
                }
                val digest = internExtra(analyzedDigest(file))
                files.add(RawFile(internExtra(path), internExtra(warm.modules[path] ?: ""), digest, decls, refs))
            }
        }.onFailure { failure ->
            skipped += internExtra("$path: ${failure.message ?: failure}".take(300))
        }
    }

    val addrCount = addrList.size
    val allStrings = ArrayList<String>(addrCount + extraList.size).apply {
        addAll(addrList)
        addAll(extraList)
    }
    val payload = BinOut(maxOf(1024, files.size * 512))
    for (f in files) {
        payload.writeI32(addrCount + f.pathExtra)
        payload.writeI32(addrCount + f.moduleExtra)
        payload.writeI32(addrCount + f.digestExtra)
        payload.writeI32(f.decls.size)
        payload.writeI32(f.refs.size)
        for (d in f.decls) {
            payload.writeI32(d.addr)
            payload.writeI32(addrCount + d.kindExtra)
            payload.writeI32(addrCount + d.nameExtra)
            payload.writeI32(d.line)
            payload.writeI32(d.col)
            payload.writeI32(d.end)
            payload.writeI32(d.parent)
            payload.writeI32(if (d.typeExtra < 0) -1 else addrCount + d.typeExtra)
            payload.writeI32(d.typeAddr)
            payload.writeI32(if (d.hidden) 1 else 0)
            payload.writeI32(d.supers.size); for (s in d.supers) payload.writeI32(s)
            payload.writeI32(d.overs.size); for (o in d.overs) payload.writeI32(o)
            payload.writeI32(d.expects.size); for (x in d.expects) payload.writeI32(x)
        }
        for (r in f.refs) {
            payload.writeI32(r.line)
            payload.writeI32(r.col)
            payload.writeI32(r.parent)
            payload.writeI32(r.flags)
            payload.writeI32(r.targets.size); for (t in r.targets) payload.writeI32(t)
        }
    }
    val skippedLimited = skipped.take(50).map { addrCount + it }
    return finalizeRkFact(
        flags = if (warmHit) RkFactFlagWarm else 0,
        millis = (System.nanoTime() - startedNanos) / 1_000_000,
        errorStrIdx = -1,
        addrCount = addrCount,
        strings = allStrings,
        fileCount = files.size,
        compilers = emptyList(),
        skipped = skippedLimited,
        filesPayload = payload,
    )
}
