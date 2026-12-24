package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.web.PnpmMembership
import kotlinx.serialization.Serializable
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class ExternalFolders(root: File, otherBuilds: Collection<File> = emptyList()) {
    private val inputRoot = root.absoluteFile.toPath().normalize()
    private val base = root.canonicalFile.toPath()
    private val repository by lazy { repositoryOf(base) }
    private val inputRepository by lazy {
        repositoryOf(inputRoot)?.takeIf { it.toFile().canonicalFile.toPath() == repository }
    }
    private val registration by lazy {
        repository?.resolve(PolicyFile)?.toFile()?.takeIf { it.isFile && !Files.isSymbolicLink(it.toPath()) }?.let {
            readRegistrationCached(it)
        } ?: Registration()
    }
    private val privateBuilds by lazy { registration.privateBuilds.map(::registeredRoot) }
    private val compositeBuilds by lazy {
        registration.compositeBuilds.map(::registeredRoot).filter { directory ->
            repositoryOf(directory) == repository && directory.resolve("settings.gradle.kts").let {
                Files.isRegularFile(it) && !Files.isSymbolicLink(it)
            }
        }
    }
    private val protectedRoots by lazy {
        (registration.projectRoots.map(::registeredRoot) + otherBuilds.map { it.canonicalFile.toPath() }).filter { it != base }
    }
    private val locations by lazy {
        registration.locations.mapKeys { (owner, _) -> registeredRoot(owner).also { require(it in privateBuilds) } }
            .mapValues { (_, roles) -> roles.mapValues { (_, paths) -> paths.map(::registeredRoot) } }
    }
    private val inputRoles by lazy {
        registration.inputRoles.mapKeys { (owner, roles) ->
            registeredRoot(owner).also { require(it in privateBuilds && locations[it].orEmpty().keys.containsAll(roles)) }
        }
    }
    private val writableClaims by lazy {
        privateBuilds.associateWith { owner ->
            val workspace = owner.resolve("pnpm-workspace.yaml").toFile()
            val packages = workspace.takeIf { it.canonicalFile.toPath() == workspace.toPath() }
                ?.let { PnpmMembership.patterns(it) }.orEmpty()
            val projects = (settingsProjects(owner).values + packages).asSequence()
                .filter { isLiteral(it) && !it.startsWith('!') && !File(it).isAbsolute && it.isNotBlank() }
                .map { owner.resolve(it).normalize() }
            val writable = locations[owner].orEmpty().filterKeys { it !in inputRoles[owner].orEmpty() }
            (projects + writable.values.asSequence().flatten())
                .filterNot { it.startsWith(owner) }
                .distinct().toList()
        }
    }
    private val claims by lazy {
        writableClaims.mapValues { (owner, writable) ->
            val inputs = locations[owner].orEmpty().filterKeys { it in inputRoles[owner].orEmpty() }
            (writable + inputs.values.flatten().filterNot { it.startsWith(owner) }).distinct()
        }
    }

    fun projectDirectories(): Map<String, File> =
        settingsProjects(base).mapValues { (_, path) -> resolve(path, "Declared Gradle project") }

    private fun checkedExternalDirectory(path: Path): File =
        checked(path, "External folder", base.relativize(path).invariantPath()).toFile()

    fun externalDirectories(): List<File> = claims[base].orEmpty().map(::checkedExternalDirectory)

    fun compositeRoot(): File? = repository?.takeIf { root ->
        inputRoot == base && inputRepository == root && (base == root || base in compositeBuilds) &&
            compositeBuilds.isNotEmpty() && root.resolve("settings.gradle.kts").let {
                Files.isRegularFile(it) && !Files.isSymbolicLink(it)
            }
    }?.toFile()

    fun compositeDirectories(): List<File> = if (compositeRoot() == null) emptyList() else compositeBuilds.map(Path::toFile)

    fun externalSourceRoots(): List<File> {
        val workspace = repository ?: return emptyList()
        if (base.parent != workspace) return emptyList()
        return writableClaims[base].orEmpty().map(::checkedExternalDirectory).filter(File::isDirectory).mapNotNull { directory ->
            val name = workspace.relativize(directory.toPath()).getName(0).toString()
            if (name.startsWith('.')) null else workspace.resolve(name).toFile()
        }.distinct()
    }

    fun locationChoices(role: String, record: (File) -> File = { it }): List<File> {
        repository?.resolve(PolicyFile)?.toFile()?.let(record)
        return locations[base]?.get(role).orEmpty().map { path ->
            record(checked(path, "Workspace location", relative(path)).toFile())
        }
    }

    fun location(role: String, fallback: String, override: String? = null, requiredFile: String? = null,
        record: (File) -> File = { it }): File {
        if (!override.isNullOrBlank()) {
            val directory = record(resolve(override, "Workspace location override"))
            require(directory.isDirectory) { "Workspace location override is not a directory: $override" }
            return directory
        }
        return preferredLocation(role, requiredFile, record) ?: record(resolve(fallback, "Workspace location"))
    }

    fun selectedLocations(rolePrefix: String, requiredFile: String, record: (File) -> File = { it }): List<File> =
        locations[base].orEmpty().keys.filter { it.startsWith(rolePrefix) }
            .mapNotNull { role -> preferredLocation(role, requiredFile, record) }

    fun selectedLocation(directory: File, rolePrefix: String, requiredFile: String, record: (File) -> File = { it }): File {
        val path = directory.toPath()
        val role = locations[base]?.entries?.firstOrNull { (role, paths) ->
            (role == rolePrefix || rolePrefix.endsWith('/') && role.startsWith(rolePrefix)) && path in paths
        }?.key
        return role?.let { preferredLocation(it, requiredFile, record) } ?: directory
    }

    fun preferredLocation(role: String, requiredFile: String?, record: (File) -> File): File? {
        val choices = locationChoices(role, record)
        val markers = requiredFile?.let { name -> choices.map { record(it.resolve(name)) } }
        markers.orEmpty().forEach { marker ->
            require(marker == marker.canonicalFile && !Files.isSymbolicLink(marker.toPath())) {
                "Workspace location marker traverses a symbolic link: ${relative(marker.toPath())}"
            }
        }
        return choices.withIndex().firstOrNull { (index, directory) ->
            directory.isDirectory && (markers == null || markers[index].isFile)
        }?.value
    }

    fun workspacePattern(pattern: String, pnpm: Boolean = true) {
        val path = pattern.removePrefix("!")
        require(path.isNotBlank() && !File(path).isAbsolute) { "Workspace must stay inside its root: $pattern" }
        val location = base.resolve(path)
        val parentTraversal = locationSegments(path).any { it == ".." }
        val literal = isLiteral(path)
        val staticPart = locationSegments(path).takeWhile { isLiteral(it) }.joinToString("/")
        val anchor = base.resolve(staticPart)
        val lexicalEscape = !anchor.normalize().startsWith(base)
        val canonicalEscape = !anchor.toFile().canonicalFile.toPath().startsWith(base)
        if (!parentTraversal && !lexicalEscape && !canonicalEscape) return
        require(pnpm && literal && !pattern.startsWith('!') && !location.normalize().startsWith(base)) {
            "External pnpm workspace membership must be a literal package: $pattern"
        }
        resolve(path, "Workspace package")
    }

    fun resolve(location: String, kind: String): File {
        return checked(literalPath(location, kind), kind, location).toFile()
    }

    fun resolveSource(location: String, kind: String): File {
        val path = literalPath(location, kind)
        val lexical = path.normalize()
        val owner = repository?.takeIf(base::startsWith)?.relativize(base)?.invariantPath()
        val sources = owner?.let { registration.readOnlySources[it] }.orEmpty()
        if (inputRoot == base && inputRepository == repository && sources.map(::registeredRoot).any(lexical::startsWith) &&
            path.toFile().canonicalFile.toPath() == lexical && repositoryOf(lexical) == repository) {
            return lexical.toFile()
        }
        return checked(path, kind, location).toFile()
    }

    fun workerSecretSource(location: String): File {
        val path = literalPath(location, "Worker secret source").normalize()
        val canonical = path.toFile().canonicalFile.toPath()
        val owner = repository?.takeIf(base::startsWith)?.relativize(base)?.invariantPath()
        val authorized = if (location.startsWith(RepositoryPrefix)) {
            inputRoot == base && inputRepository == repository && canonical == path && repositoryOf(path) == repository &&
                owner?.let { location.removePrefix(RepositoryPrefix) in registration.workerSecretSources[it].orEmpty() } == true
        } else {
            val config = base.resolve("config")
            location.startsWith("config/") && path.startsWith(config) && canonical.startsWith(config)
        }
        require(authorized && Files.isRegularFile(canonical)) { "Worker secret source is outside an approved config location or is missing" }
        return canonical.toFile()
    }

    private fun literalPath(location: String, kind: String): Path {
        require(location.isNotBlank() && !File(location).isAbsolute && isLiteral(location)) {
            "$kind must be a literal relative path: $location"
        }
        return if (location.startsWith(RepositoryPrefix)) {
            val relative = Path.of(location.removePrefix(RepositoryPrefix))
            require(!relative.isAbsolute && relative.normalize() == relative) { "Invalid repository path: $location" }
            requireNotNull(repository) { "$kind has no Git repository: $location" }.resolve(relative)
        } else base.resolve(location)
    }

    fun output(location: String): String {
        val resolved = resolve(location, "Public transport output").toPath()
        val lexical = if (location.startsWith(RepositoryPrefix)) {
            requireNotNull(repository).resolve(location.removePrefix(RepositoryPrefix))
        } else base.resolve(location).normalize()
        require(resolved == lexical && resolved != base &&
            (locationSegments(location).none { it == ".." } || !resolved.startsWith(base))) {
            "Public transport output escapes its build or traverses a link: $location"
        }
        return relative(resolved)
    }

    fun identity(file: File, kind: String): String {
        val source = file.absoluteFile.toPath()
        val lexical = source.normalize()
        val inputRepo = inputRepository
        val path = when {
            lexical.startsWith(inputRoot) -> base.resolve(inputRoot.relativize(lexical))
            inputRepo != null && lexical.startsWith(inputRepo) ->
                requireNotNull(repository).resolve(inputRepo.relativize(lexical))
            else -> source
        }
        require(source == lexical || source.toFile().canonicalFile == path.toFile().canonicalFile) {
            "$kind crosses a symbolic link: ${file.name}"
        }
        return relative(checked(path, kind, file.name))
    }

    fun identitySource(file: File, kind: String): String {
        val source = file.absoluteFile.toPath()
        val lexical = source.normalize()
        val inputRepo = inputRepository
        val path = when {
            lexical.startsWith(inputRoot) -> base.resolve(inputRoot.relativize(lexical))
            inputRepo != null && lexical.startsWith(inputRepo) ->
                requireNotNull(repository).resolve(inputRepo.relativize(lexical))
            else -> source
        }
        require(source == lexical || source.toFile().canonicalFile == path.toFile().canonicalFile) {
            "$kind crosses a symbolic link: ${file.name}"
        }
        val normalized = path.normalize()
        val owner = repository?.takeIf(base::startsWith)?.relativize(base)?.invariantPath()
        val sources = owner?.let { registration.readOnlySources[it] }.orEmpty()
        if (inputRoot == base && inputRepository == repository && sources.map(::registeredRoot).any(normalized::startsWith) &&
            path.toFile().canonicalFile.toPath() == normalized && repositoryOf(normalized) == repository) {
            return relative(normalized)
        }
        return relative(checked(path, kind, file.name))
    }

    private fun relative(path: Path): String = if (path.startsWith(base)) {
        base.relativize(path).invariantPath()
    } else RepositoryPrefix + requireNotNull(repository).relativize(path).invariantPath()

    private fun checked(path: Path, kind: String, location: String): Path {
        val lexical = path.normalize()
        val canonical = path.toFile().canonicalFile.toPath()
        val normalizedCanonical = lexical.toFile().canonicalFile.toPath()
        require(canonical == normalizedCanonical) { "$kind crosses a symbolic link: $location" }
        if (lexical.startsWith(base) && canonical.startsWith(base)) return canonical
        require(!lexical.startsWith(base)) { "$kind traverses a symbolic link out of its build: $location" }

        val repo = requireNotNull(repository) { "$kind escapes the build root: $location" }
        require(base in privateBuilds) { "$kind escapes the build root: $location" }
        require(lexical.startsWith(repo) && canonical.startsWith(repo) && repositoryOf(canonical) == repo) {
            "$kind escapes its Git repository: $location"
        }
        val owned = claims.getValue(base).firstOrNull { declared ->
            val target = declared.toFile().canonicalFile.toPath()
            lexical.startsWith(declared) && canonical.startsWith(target) && declared == target
        } ?: throw IllegalArgumentException("$kind is outside a declared external folder: $location")
        require(owned != repo && !owned.startsWith(base) && !base.startsWith(owned)) {
            "$kind overlaps its build root: $location"
        }
        val nestedBuild = generateSequence(canonical) { it.parent }.takeWhile { it != repo }.any {
            Files.isRegularFile(it.resolve("settings.gradle.kts")) || Files.isRegularFile(it.resolve("settings.gradle"))
        }
        require(!nestedBuild && protectedRoots.none { owned.overlaps(it) || canonical.startsWith(it) }) {
            "$kind overlaps another build or project: $location"
        }
        require(claims.filterKeys { it != base }.values.flatten().none { owned.overlaps(it.toFile().canonicalFile.toPath()) }) {
            "$kind is claimed by more than one build: $location"
        }
        return canonical
    }

    private fun registeredRoot(location: String): Path {
        val relative = Path.of(location)
        val repo = requireNotNull(repository)
        val path = repo.resolve(relative)
        require(!relative.isAbsolute && relative.nameCount > 0 && location.isNotBlank() && isLiteral(location) &&
            path != repo && path.normalize() == path && path.toFile().canonicalFile.toPath() == path && path.startsWith(repo)) {
            "Invalid repository ownership root: $location"
        }
        return path
    }

    @Serializable
    private data class Registration(
        val privateBuilds: List<String> = emptyList(),
        val projectRoots: List<String> = emptyList(),
        val locations: Map<String, Map<String, List<String>>> = emptyMap(),
        val inputRoles: Map<String, List<String>> = emptyMap(),
        val compositeBuilds: List<String> = emptyList(),
        val readOnlySources: Map<String, List<String>> = emptyMap(),
        val retiredArtifactRoots: Map<String, List<String>> = emptyMap(),
        val workerSecretSources: Map<String, List<String>> = emptyMap(),
    )

    companion object {
        const val PolicyFile = ".dependeasy-ownership.json"
        const val RepositoryPrefix = "@repo/"
        private val Include = Regex("""(?m)^\s*includeWithPath\(\s*"([^"\r\n]+)"\s*,\s*"([^"\r\n\\$]+)"\s*\)\s*$""")
        private val KotlinTokens = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\r\\n])*\"|//[^\\r\\n]*|/\\*|\\*/")

        private fun settingsProjects(owner: Path): Map<String, String> {
            val file = owner.resolve("settings.gradle.kts").toFile()
            if (!file.isFile || file.canonicalFile.toPath() != file.toPath()) return emptyMap()
            return Include.findAll(settingsCode(file.readText())).associate { it.groupValues[1] to it.groupValues[2] }
        }

        fun owningBuild(directory: File): File? {
            val target = directory.canonicalFile.toPath()
            val repo = repositoryOf(target) ?: return null
            return ExternalFolders(repo.toFile()).privateBuilds.firstOrNull { owner ->
                owner.resolve("settings.gradle.kts").toFile().isFile &&
                    ExternalFolders(owner.toFile()).externalDirectories().any { target.startsWith(it.toPath()) }
            }?.toFile()
        }

        private data class CachedRegistration(
            val size: Long,
            val modifiedNanos: Long,
            val fileKey: Any?,
            val text: String,
            val registration: Registration,
        )

        private const val MaxRegistrationCache = 16
        private const val RegistrationRacyCleanMillis = 2_000L
        private val registrationCacheLock = Any()
        private val registrationCache = object : LinkedHashMap<String, CachedRegistration>(MaxRegistrationCache + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRegistration>?): Boolean =
                size > MaxRegistrationCache
        }

        private fun readRegistrationCached(file: File): Registration {
            val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
            val size = attrs.size()
            require(size <= 1_048_576) { "Repository ownership policy is too large" }
            val modifiedNanos = attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)
            val fileKey = attrs.fileKey()
            val key = file.canonicalPath
            val cached = synchronized(registrationCacheLock) { registrationCache[key] }
            if (cached != null &&
                cached.size == size &&
                cached.modifiedNanos == modifiedNanos &&
                cached.fileKey == fileKey &&
                System.currentTimeMillis() - attrs.lastModifiedTime().toMillis() > RegistrationRacyCleanMillis
            ) {
                return cached.registration
            }
            val text = file.readText()
            if (cached != null && cached.text == text) {
                synchronized(registrationCacheLock) {
                    registrationCache[key] = CachedRegistration(size, modifiedNanos, fileKey, text, cached.registration)
                }
                return cached.registration
            }
            val parsed = BuildModelReader.json.decodeFromString<Registration>(text)
            synchronized(registrationCacheLock) {
                registrationCache[key] = CachedRegistration(size, modifiedNanos, fileKey, text, parsed)
            }
            return parsed
        }

        private fun repositoryOf(path: Path): Path? =
            generateSequence(path) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) }

        private fun locationSegments(path: String): List<String> = path.split('/', File.separatorChar)

        private fun isLiteral(path: String): Boolean = path.none { it in "*?[]{}\\\u0000" }

        private fun Path.invariantPath(): String = joinToString("/")

        private fun Path.overlaps(other: Path): Boolean = startsWith(other) || other.startsWith(this)

        private fun settingsCode(text: String): String {
            var depth = 0
            var start = 0
            val code = StringBuilder(text)
            fun erase(first: Int, last: Int) {
                for (index in first..last) if (code[index] != '\n') code.setCharAt(index, ' ')
            }
            KotlinTokens.findAll(text).forEach { token ->
                when {
                    token.value == "/*" -> if (depth++ == 0) start = token.range.first
                    token.value == "*/" && depth > 0 -> if (--depth == 0) erase(start, token.range.last)
                    depth == 0 && (token.value.startsWith("//") || token.value.startsWith("\"\"\"")) ->
                        erase(token.range.first, token.range.last)
                }
            }
            if (depth != 0) erase(start, text.lastIndex)
            return code.toString()
        }
    }
}
