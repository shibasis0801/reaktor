package dev.shibasis.dependeasy.model.style

import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** Fingerprints are compared by identity. Removing an unrelated issue cannot pay for a new one. */
object StyleDebt {
    private val sections = setOf("CurrentIssues", "ManuallySuppressedIssues")
    private val packageDeclaration = Regex("""^\s*package\s+([A-Za-z0-9_.]+)""", RegexOption.MULTILINE)
    private val suppression = Regex("""@\s*(?:file\s*:\s*)?(?:kotlin\.)?Suppress\s*\(([^)]*)\)""")
    private val quoted = Regex(""""([^"]+)"""")
    private val blanket = Regex("""(?i)all|detekt|ktlint|(?:detekt|ktlint)[:.](?:all|\*)""")

    fun detekt(xml: String?): Set<String> {
        if (xml == null) return emptySet()
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }.newDocumentBuilder()
        val root = parser.parse(xml.byteInputStream()).documentElement
        require(root.tagName == "SmellBaseline") { "Invalid Detekt baseline" }
        require(sections.all { root.getElementsByTagName(it).length == 1 }) { "Invalid Detekt baseline sections" }
        val entries = root.getElementsByTagName("ID")
        return buildSet {
            for (index in 0 until entries.length) {
                val entry = entries.item(index) as Element
                val section = entry.parentNode.nodeName
                require(section in sections && entry.textContent.isNotBlank()) { "Invalid Detekt entry" }
                require(add("$section|${entry.textContent}")) { "Duplicate Detekt entry" }
            }
        }
    }

    fun structure(text: String?): Set<String> = text.orEmpty().lineSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toSet()

    private fun packageName(source: String): String? = packageDeclaration.find(source)?.groupValues?.get(1)

    /** A baseline records a package name once, even if more files are added to it. */
    fun checkPackages(baseline: Set<String>, changes: List<Pair<String, String>>) {
        val crowded = baseline.filter { it.startsWith("PackageFileCeiling|") }.map { it.substringAfter('|') }.toSet()
        if (crowded.isEmpty()) return
        val before = changes.mapNotNull { packageName(it.first) }.filter { it in crowded }
        val after = changes.mapNotNull { packageName(it.second) }.filter { it in crowded }
        checkGrowth("Package file ceiling", before, after)
    }

    fun broadSuppressions(text: String): List<String> = suppression.findAll(text).flatMap { match ->
        val file = match.value.substringBefore('(').contains("file")
        quoted.findAll(match.groupValues[1]).map { it.groupValues[1] }
            .filter { file || blanket.matches(it) }
            .map { if (file) "file:$it" else it }
    }.toList()

    fun checkGrowth(label: String, before: Collection<String>, after: Collection<String>) {
        val remaining = before.groupingBy { it }.eachCount().toMutableMap()
        val additions = after.filter { entry ->
            val count = remaining[entry] ?: return@filter true
            if (count == 1) remaining.remove(entry) else remaining[entry] = count - 1
            false
        }
        for (entry in additions) {
            val old = remaining.keys.firstOrNull { shortenedImportList(it, entry) }
            check(old != null) { "$label contains new debt. Fix the source before updating the baseline." }
            remaining.remove(old)
        }
    }

    /** ImportOrdering embeds every import in its ID. Deleting imports preserves the same file-level finding. */
    private fun shortenedImportList(before: String, after: String): Boolean {
        if (!after.startsWith("CurrentIssues|ImportOrdering:")) return false
        val prefix = after.substringBefore(":import ") + ":import "
        if (!before.startsWith(prefix)) return false
        val old = before.removePrefix(prefix).split(" import ")
        val current = after.removePrefix(prefix).split(" import ")
        if (current.size >= old.size || current.any(String::isBlank)) return false
        val previous = old.iterator()
        return current.all { item -> previous.asSequence().any { it == item } }
    }

    /** Only replace the authored baseline once the CLI and the subset check both succeeded. */
    fun replace(target: File, candidate: File) {
        val current = target.takeIf(File::isFile)?.readText()
        val proposed = candidate.readText()
        val entries = detekt(proposed)
        if (current != null) checkGrowth("Detekt baseline", detekt(current), entries)
        target.parentFile.mkdirs()
        val staged = File.createTempFile("baseline-", ".xml", target.parentFile)
        try {
            staged.writeText(proposed)
            Files.move(
                staged.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            staged.delete()
        }
    }
}
