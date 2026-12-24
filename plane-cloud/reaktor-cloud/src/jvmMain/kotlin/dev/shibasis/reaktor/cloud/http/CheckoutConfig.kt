package dev.shibasis.reaktor.cloud.http

import java.io.File
import java.io.IOException
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class ConfigInputException @JvmOverloads constructor(val path: Path, key: String? = null) :
    IllegalStateException("Invalid configuration input at $path" + (key?.let { " ($it)" } ?: ""))

class CheckoutConfig(workspace: File) {
    private val lexical = workspace.absoluteFile.toPath().normalize()
    val workspace = try {
        if (Files.isSymbolicLink(lexical) || lexical.parent?.let { Files.isSymbolicLink(it) } == true) {
            throw ConfigInputException(lexical)
        }
        lexical.parent?.toRealPath()?.resolve(lexical.fileName) ?: lexical
    } catch (_: NoSuchFileException) {
        lexical
    } catch (_: IOException) {
        throw ConfigInputException(lexical)
    }
    val sharedRoot: Path? by lazy { checkoutRoot(lexical, this.workspace) }

    val standalone: Boolean by lazy {
        val owner = generateSequence(this.workspace) { it.parent }
            .firstOrNull { Files.exists(it.resolve(".git"), NOFOLLOW_LINKS) }
        owner == null || owner == this.workspace && git(lexical, "rev-parse", "--show-toplevel") == owner.toString()
    }

    fun shared(relative: String): ConfigFile? = sharedRoot?.let { input(it, relative) }
    fun local(relative: String): ConfigFile? = input(workspace, relative)

    companion object {
        private val logger = System.getLogger(CheckoutConfig::class.java.name)
        private const val Approval = ".reaktor/shared-config"
        private const val Settings = "settings.gradle.kts"
        private val lastSelectedSource = java.util.concurrent.atomic.AtomicReference<String?>(null)
        private data class CheckoutRootKey(
            val lexical: Path,
            val workspace: Path,
            val parentGitMtime: Long,
            val parentGitIndexMtime: Long,
            val workspaceGitMtime: Long,
            val parentApprovalMtime: Long,
            val workspaceApprovalMtime: Long,
            val parentSettingsMtime: Long,
            val workspaceSettingsMtime: Long,
        )
        private val checkoutRootCache = ConcurrentHashMap<CheckoutRootKey, Optional<Path>>()

        private fun mtimeOrMissing(path: Path): Long = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).lastModifiedTime().toMillis()
        } catch (_: IOException) {
            Long.MIN_VALUE
        }

        fun selected(source: String) {
            if (lastSelectedSource.getAndSet(source) != source) {
                logger.log(System.Logger.Level.INFO, "Configuration source: {0}", source)
            }
        }

        fun input(origin: Path, relative: String, source: Path? = null, key: String? = null): ConfigFile? =
            locator(origin, relative, source, key).snapshot()

        fun locator(origin: Path, relative: String, source: Path? = null, key: String? = null, aliases: Boolean = true): ConfigLocation {
            val declared = try {
                Path.of(relative)
            } catch (_: InvalidPathException) {
                throw ConfigInputException(source ?: origin, key)
            }
            if (declared.root != null || declared.toString().isEmpty() || declared.any { it.toString() == ".." } ||
                declared.normalize().toString().isEmpty()) throw ConfigInputException(source ?: origin, key)
            val path = origin.resolve(declared.normalize())
            val diagnostic = source ?: path
            fun invalid(): Nothing = throw ConfigInputException(diagnostic, key)
            var current = origin
            val parts = origin.relativize(path)
            for ((index, part) in parts.withIndex()) {
                current = current.resolve(part)
                var attributes = try {
                    attributes(current)
                } catch (_: NoSuchFileException) {
                    val missing = if (index + 1 == parts.nameCount) current else current.resolve(parts.subpath(index + 1, parts.nameCount))
                    return ConfigLocation(missing, diagnostic, key, null)
                } catch (_: IOException) {
                    invalid()
                }
                if (attributes.isSymbolicLink) {
                    if (!aliases) invalid()
                    try {
                        current = current.toRealPath()
                        attributes = attributes(current)
                    } catch (_: IOException) {
                        invalid()
                    }
                    if (!current.startsWith(origin) || generateSequence(current.parent) { it.parent }
                            .takeWhile { it != origin }.any { Files.exists(it.resolve(".git"), NOFOLLOW_LINKS) }) invalid()
                }
                if (index == parts.nameCount - 1) {
                    if (!attributes.isRegularFile) invalid()
                    return ConfigLocation(current, diagnostic, key, attributes)
                }
                if (!attributes.isDirectory || Files.exists(current.resolve(".git"), NOFOLLOW_LINKS)) invalid()
            }
            invalid()
        }

        private fun checkoutRoot(lexical: Path, workspace: Path): Path? {
            val root = workspace.parent ?: return null
            val marker = root.resolve(".git")
            if (!Files.isDirectory(workspace, NOFOLLOW_LINKS) || Files.exists(workspace.resolve(".git"), NOFOLLOW_LINKS) ||
                !Files.isDirectory(marker, NOFOLLOW_LINKS) && !Files.isRegularFile(marker, NOFOLLOW_LINKS)
            ) return null
            val cacheKey = CheckoutRootKey(
                lexical = lexical,
                workspace = workspace,
                parentGitMtime = mtimeOrMissing(marker),
                parentGitIndexMtime = mtimeOrMissing(marker.resolve("index")),
                workspaceGitMtime = mtimeOrMissing(workspace.resolve(".git")),
                parentApprovalMtime = mtimeOrMissing(root.resolve(Approval)),
                workspaceApprovalMtime = mtimeOrMissing(workspace.resolve(Approval)),
                parentSettingsMtime = mtimeOrMissing(root.resolve(Settings)),
                workspaceSettingsMtime = mtimeOrMissing(workspace.resolve(Settings)),
            )
            checkoutRootCache[cacheKey]?.let { return it.orElse(null) }
            if (git(lexical, "rev-parse", "--show-toplevel") != root.toString()) throw ConfigInputException(lexical)
            val resolved = if (git(root, "ls-files", "--error-unmatch", "--", Approval, ":(literal)${workspace.fileName}/$Approval") == null) {
                null
            } else {
                val approval = locator(root, Approval, aliases = false).snapshot()
                val settings = if (approval != null && workspace.fileName.toString() in readConfig(approval, String::lines)) {
                    locator(root, Settings, aliases = false).snapshot()
                } else null
                if (settings != null && locator(workspace, Settings, aliases = false).exists && locator(workspace, Approval, aliases = false).exists) {
                    val included = Regex("""(?m)^\s*includeBuild\("${Regex.escape(workspace.fileName.toString())}"\)""")
                    root.takeIf { readConfig(settings, included::containsMatchIn) }
                } else null
            }
            if (checkoutRootCache.size >= 128) checkoutRootCache.clear()
            checkoutRootCache[cacheKey] = Optional.ofNullable(resolved)
            return resolved
        }

        private fun git(workspace: Path, vararg args: String): String? {
            val process = try {
                ProcessBuilder("git", "-C", workspace.toString(), *args)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .apply { environment().keys.removeIf { it.startsWith("GIT_") } }
                    .start()
            } catch (_: IOException) {
                throw ConfigInputException(workspace)
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw ConfigInputException(workspace)
            }
            val output = process.inputStream.bufferedReader().use { it.readText().trimEnd() }
            return output.takeIf { process.exitValue() == 0 }
        }
    }
}

class ConfigLocation(val path: Path, private val source: Path, private val key: String?, private val expected: BasicFileAttributes?) {
    val exists get() = expected != null

    fun snapshot(limit: Int = 262_144): ConfigFile? {
        val checked = expected ?: return null
        fun verify(candidate: BasicFileAttributes) {
            if (!candidate.isRegularFile || checked.fileKey() != candidate.fileKey() || checked.size() != candidate.size() ||
                checked.lastModifiedTime() != candidate.lastModifiedTime() || checked.creationTime() != candidate.creationTime()) {
                throw ConfigInputException(source, key)
            }
        }
        if (checked.size() > limit) throw ConfigInputException(source, key)
        return try {
            Files.newDirectoryStream(path.root).use { root ->
                fun read(directory: SecureDirectoryStream<Path>, depth: Int): ByteArray {
                    val part = path.getName(depth)
                    if (depth + 1 < path.nameCount) {
                        return directory.newDirectoryStream(part, NOFOLLOW_LINKS).use { read(it, depth + 1) }
                    }
                    val view = directory.getFileAttributeView(part, BasicFileAttributeView::class.java, NOFOLLOW_LINKS)
                    verify(view.readAttributes())
                    val options = setOf<OpenOption>(READ, NOFOLLOW_LINKS)
                    return Channels.newInputStream(directory.newByteChannel(part, options)).use { stream ->
                        stream.readNBytes(limit + 1).also { verify(view.readAttributes()) }
                    }
                }
                val bytes = if (root is SecureDirectoryStream<Path>) read(root, 0) else {
                    if (path.toRealPath() != path) throw ConfigInputException(source, key)
                    verify(attributes(path))
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }.also {
                        if (path.toRealPath() != path) throw ConfigInputException(source, key)
                        verify(attributes(path))
                    }
                }
                if (bytes.size > limit) throw ConfigInputException(source, key)
                ConfigFile(path, bytes)
            }
        } catch (_: IOException) {
            throw ConfigInputException(source, key)
        }
    }
}

private fun attributes(path: Path): BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

class ConfigFile(val path: Path, private val bytes: ByteArray) {
    fun text(): String = bytes.decodeToString(throwOnInvalidSequence = true)
    override fun toString(): String = path.toString()
}

internal fun <T> readConfig(file: ConfigFile, parse: (String) -> T): T = try {
    parse(file.text())
} catch (_: IOException) {
    throw ConfigInputException(file.path)
} catch (_: IllegalArgumentException) {
    throw ConfigInputException(file.path)
}

internal fun tokenFile(file: ConfigFile, key: String, allowEmpty: Boolean = false): String? {
    val token = readConfig(file) { text ->
        val lines = text.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.iterator()
        val first = if (lines.hasNext()) lines.next() else null
        if (!allowEmpty && lines.hasNext()) throw InvalidHeaderValue(file.toString(), key)
        first
    }
    if (token == null && !allowEmpty) throw ConfigInputException(file.path)
    if (token?.any(Char::isWhitespace) == true) throw InvalidHeaderValue(file.toString(), key)
    return token?.let { headerValue(it, file.toString(), key) }
}
