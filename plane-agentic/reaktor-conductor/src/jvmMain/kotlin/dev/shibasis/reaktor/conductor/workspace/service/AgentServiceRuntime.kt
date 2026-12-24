package dev.shibasis.reaktor.conductor.workspace.service

import dev.shibasis.reaktor.conductor.workspace.atomicWrite
import dev.shibasis.reaktor.conductor.workspace.digest
import dev.shibasis.reaktor.conductor.workspace.entry
import dev.shibasis.reaktor.conductor.workspace.privateDirectory
import dev.shibasis.reaktor.conductor.workspace.target
import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Local build outputs may disappear on clean; a running service needs its own restartable image. */
internal fun snapshotServiceCommand(command: List<String>, directory: Path): List<String> = withServiceImageLock(directory) { snapshotServiceImage(command, directory) }
private fun snapshotServiceImage(command: List<String>, directory: Path): List<String> {
    val image = directory.resolve("runtime")
    val bundled = retainBundles(command, bundleCopies(directory))
    val index = bundled.indexOf("-cp")
    if (index < 0) return bundled
    privateDirectory(image)
    val entries = bundled[index + 1].split(File.pathSeparator).map { File(it).canonicalFile }.distinct()
        .filter { it.exists() || it.extension == "jar" }
    val retained = entries.map { entry ->
        require(entry.exists()) { "Service classpath is missing: $entry" }
        if (!entry.isDirectory) {
            val cached = image.resolve("${sha256(entry.toPath())}.jar")
            if (Files.isRegularFile(cached, NOFOLLOW_LINKS)) return@map cached.toString()
        }
        val temporary = Files.createTempFile(image, ".image-", ".jar")
        try {
            if (entry.isDirectory) JarOutputStream(Files.newOutputStream(temporary)).use { jar ->
                entry.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { file ->
                    jar.putNextEntry(JarEntry(file.relativeTo(entry).invariantSeparatorsPath).apply { time = 0 })
                    file.inputStream().use { it.copyTo(jar) }
                    jar.closeEntry()
                }
            } else Files.copy(entry.toPath(), temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            val target = image.resolve("${sha256(temporary)}.jar")
            if (!Files.exists(target)) Files.move(temporary, target)
            target.toString()
        } finally { Files.deleteIfExists(temporary) }
    }
    return bundled.toMutableList().apply { this[index + 1] = retained.joinToString(File.pathSeparator) }.also { saved ->
        privateDirectory(image.resolve("manifests"))
        val text = dev.shibasis.reaktor.conductor.ConductorJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(String.serializer()), saved)
        atomicWrite(image.resolve("manifests/${digest(text)}.json"), text)
    }
}

private fun sha256(path: Path): String {
    val hash = java.security.MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

fun bundleCopies(directory: Path): Path = directory.resolve("runtime").resolve("bundles")

private val BundleRoot = Regex("/[^:=]+?\\.app(?=/|:|$)")

private fun retainBundles(command: List<String>, copies: Path): List<String> {
    val bundles = command.flatMap { argument -> BundleRoot.findAll(argument).map { it.value }.toList() }.distinct()
        .filter { File(it, "Contents").isDirectory && !File(it).canonicalFile.toPath().startsWith(copies.toFile().canonicalFile.toPath()) }
    if (bundles.isEmpty()) return command
    val copied = bundles.associateWith { retainBundle(File(it), copies).toString() }
    return command.map { argument -> BundleRoot.replace(argument) { copied[it.value] ?: it.value } }
}

private fun retainBundle(source: File, bundles: Path): Path {
    val inventory = source.walkTopDown().filter { it.isFile }.sortedBy { it.path }
        .joinToString("\n") { "${it.relativeTo(source).invariantSeparatorsPath} ${it.length()} ${it.lastModified()}" }
    val target = bundles.resolve(digest(inventory)).resolve(source.name)
    if (Files.isDirectory(target)) return target
    privateDirectory(target.parent)
    val staging = Files.createTempDirectory(target.parent, ".bundle-")
    try {
        val copy = staging.resolve(source.name)
        if (AgentBackgroundService.run(listOf("/bin/cp", "-c", "-p", "-R", source.path, copy.toString())).first != 0) {
            copy.toFile().deleteTreeSafely(within = staging.toFile())
            check(AgentBackgroundService.run(listOf("/bin/cp", "-p", "-R", source.path, copy.toString())).first == 0) { "Could not copy ${source.path} into the service image" }
        }
        Files.move(copy, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    } finally { staging.toFile().deleteTreeSafely(within = bundles.toFile()) }
    return target
}

@Serializable
data class KernelRuntimePruneResult(
    val applied: Boolean,
    val jars: Int,
    val bundles: Int,
    val bytes: Long,
    val keptManifests: Int,
)

private val ImageHash = Regex("[a-f0-9]{64}")

internal fun pruneServiceImages(directory: Path, olderThanDays: Int): Long {
    require(olderThanDays in 7..3650)
    return pruneServiceImages(directory, olderThanDays, 0, true, emptyList()) {
        imageReferences(System.getProperty("java.class.path")) + imageReferences(System.getProperty("java.home"))
    }.bytes
}

internal fun pruneServiceImages(
    directory: Path,
    keepDays: Int,
    keepImages: Int,
    apply: Boolean,
    supervisors: List<Path>,
    runningReferences: () -> Set<String> = ::runningImageReferences,
): KernelRuntimePruneResult {
    require(keepDays in 0..3650 && keepImages in 0..1000) { "keepDays must be 0 to 3650 and keepImages 0 to 1000" }
    val image = directory.resolve("runtime")
    if (!Files.exists(image, NOFOLLOW_LINKS)) return KernelRuntimePruneResult(apply, 0, 0, 0, 0)
    require(Files.isDirectory(directory, NOFOLLOW_LINKS) && Files.isDirectory(image, NOFOLLOW_LINKS)) {
        "The service and runtime directories must be real directories"
    }
    val plan = { pruneImages(directory, keepDays, keepImages, apply, supervisors, runningReferences()) }
    return if (apply) withServiceImageLock(directory, plan) else plan()
}

private fun imageReferences(text: String): Set<String> = ImageHash.findAll(text).map { it.value }.toSet()

private fun runningImageReferences(): Set<String> {
    val process = ProcessBuilder("/bin/ps", "-axww", "-o", "command=").redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val references = process.inputStream.bufferedReader().useLines { lines -> lines.flatMap { imageReferences(it).asSequence() }.toSet() }
    check(process.waitFor() == 0) { "Could not read running process image references" }
    return references
}

private fun imageEntries(directory: Path): List<Path> {
    if (!Files.exists(directory, NOFOLLOW_LINKS)) return emptyList()
    require(Files.isDirectory(directory, NOFOLLOW_LINKS)) { "A runtime image directory must be a real directory" }
    return Files.list(directory).use { it.toList() }
}

private fun pruneImages(
    directory: Path, keepDays: Int, keepImages: Int, apply: Boolean, supervisors: List<Path>, running: Set<String>,
): KernelRuntimePruneResult {
    val image = directory.resolve("runtime")
    val cutoff = System.currentTimeMillis() - keepDays * 86_400_000L
    fun modified(path: Path) = Files.getLastModifiedTime(path, NOFOLLOW_LINKS).toMillis()
    val manifests = imageEntries(image.resolve("manifests")).filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
        .sortedWith(compareByDescending<Path>(::modified).thenBy { it.fileName.toString() })
    val retained = manifests.take(keepImages).toSet() +
        if (keepDays > 0) manifests.filter { modified(it) >= cutoff } else emptyList()
    val expiredManifests = manifests.filter { it !in retained && it.fileName.toString().endsWith(".json") }
    val configurations = supervisors + listOf("launch-agent.plist", "systemd.service", "run-service.ps1").map(directory::resolve)
    val keep = running + (retained + configurations.filter(Files::exists)).flatMap { imageReferences(Files.readString(it)) }
    fun expired(path: Path, name: String) =
        ImageHash.matches(name) && name !in keep && (keepDays == 0 || modified(path) < cutoff)
    val jars = imageEntries(image).filter {
        val name = it.fileName.toString()
        Files.isRegularFile(it, NOFOLLOW_LINKS) && name.endsWith(".jar") && expired(it, name.removeSuffix(".jar"))
    }
    val copies = bundleCopies(directory)
    val bundles = imageEntries(copies).filter {
        Files.isDirectory(it, NOFOLLOW_LINKS) && expired(it, it.fileName.toString())
    }
    val bytes = jars.sumOf(Files::size) + bundles.sumOf { copy ->
        Files.walk(copy).use { paths -> paths.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.mapToLong(Files::size).sum() }
    }
    if (apply) {
        jars.forEach(Files::delete)
        bundles.forEach { check(it.toFile().deleteTreeSafely(within = copies.toFile())) { "Could not remove an expired runtime bundle" } }
        expiredManifests.forEach(Files::deleteIfExists)
    }
    return KernelRuntimePruneResult(apply, jars.size, bundles.size, bytes, retained.size)
}

private val imageMutex = Any()
private fun <T> withServiceImageLock(directory: Path, action: () -> T): T = synchronized(imageMutex) {
    privateDirectory(directory)
    java.nio.channels.FileChannel.open(directory.resolve("runtime-image.lock"), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { channel ->
        channel.lock().use { action() }
    }
}
