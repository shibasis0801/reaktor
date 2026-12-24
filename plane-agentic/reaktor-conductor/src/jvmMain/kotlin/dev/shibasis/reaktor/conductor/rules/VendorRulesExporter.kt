package dev.shibasis.reaktor.conductor.rules

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

data class VendorRulesExport(
    val manifest: VendorRulesManifest,
    val written: List<VendorRuleTarget>,
    val unchanged: List<VendorRuleTarget>,
)

/**
 * Writes compiled vendor rule blocks into a workspace root. Manual text outside the managed markers is
 * kept, writes are atomic, and [drift] re-derives every file from the same compile to prove reproducibility.
 */
class VendorRulesExporter(root: Path) {
    private val root: Path = root.toRealPath()

    fun write(compiled: RuleCompileOutcome.Compiled): VendorRulesExport {
        val written = mutableListOf<VendorRuleTarget>()
        val unchanged = mutableListOf<VendorRuleTarget>()
        compiled.artifacts.values.sortedBy { it.target.ordinal }.forEach { block ->
            val path = resolve(block.relativePath, create = true)
            val before = read(path)
            val next = expected(before, block)
            if (next == before) {
                unchanged += block.target
            } else {
                replace(path, before, next)
                written += block.target
            }
        }
        return VendorRulesExport(compiled.manifest, written, unchanged)
    }

    fun drift(compiled: RuleCompileOutcome.Compiled): List<VendorRuleTarget> =
        compiled.artifacts.values.sortedBy { it.target.ordinal }.filter { block ->
            val current = read(resolve(block.relativePath, create = false))
            current.isEmpty() || expected(current, block) != current
        }.map(CompiledRuleBlock::target)

    private fun expected(current: String, block: CompiledRuleBlock): String =
        if (current.isEmpty()) block.content else VendorRulesCompiler.mergeIntoExisting(current, block)

    private fun resolve(relativePath: String, create: Boolean): Path {
        val path = root.resolve(relativePath).normalize()
        require(!Path.of(relativePath).isAbsolute && path.startsWith(root) && path != root) {
            "Vendor rules path escapes the workspace root"
        }
        if (create) Files.createDirectories(path.parent)
        if (Files.exists(path.parent)) {
            require(path.parent.toRealPath().startsWith(root)) { "Vendor rules directory escapes the workspace root" }
        }
        require(!Files.isSymbolicLink(path)) { "Vendor rules file must not be a symbolic link" }
        return path
    }

    private fun read(path: Path): String {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return ""
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_BYTES) {
            "Vendor rules file is not a regular file under ${MAX_BYTES / 1024} KiB"
        }
        return Files.readString(path)
    }

    private fun replace(path: Path, before: String, next: String) {
        require(next.encodeToByteArray().size <= MAX_BYTES) { "Vendor rules file exceeds ${MAX_BYTES / 1024} KiB" }
        val temporary = Files.createTempFile(path.parent, ".reaktor-rules-", ".md")
        try {
            Files.writeString(temporary, next)
            check(read(path) == before) { "Vendor rules file changed during export" }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private companion object {
        const val MAX_BYTES: Long = 262_144
    }
}
