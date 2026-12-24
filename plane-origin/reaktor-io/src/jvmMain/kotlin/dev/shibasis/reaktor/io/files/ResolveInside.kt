package dev.shibasis.reaktor.io.files

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Resolves a caller-supplied relative name under [root], or refuses with [PathEscape].
 *
 * Every rule here closed a real hole. `..` walks out of the root; an absolute candidate replaces
 * the root outright under `Path.resolve`; a NUL byte truncates the path at the syscall boundary so
 * the name Java checked is not the name the kernel opens; and a symlink already inside the root can
 * point anywhere, so the deepest entry of the path that exists is canonicalised and re-checked. A
 * link that points at nothing is refused too: writing through it would create its target, wherever
 * that is.
 */
fun resolveInside(root: Path, candidate: String): Path {
    require(candidate.isNotEmpty()) { "A path inside ${root.fileName} cannot be empty" }
    val base = root.toAbsolutePath().normalize()
    val resolved = base.resolve(candidate.takeUnless { '\u0000' in it } ?: "").normalize()
    val refusal = lexicalEscape(base, candidate, resolved) ?: linkEscape(base, resolved, candidate)
    if (refusal != null) throw PathEscape(refusal)
    return resolved
}

/** Why [candidate] escapes [base] by its spelling alone, or `null` when it stays inside. */
private fun lexicalEscape(base: Path, candidate: String, resolved: Path): String? {
    if ('\u0000' in candidate) return "A path cannot contain a NUL byte: refusing '$candidate'"
    val requested = base.fileSystem.getPath(candidate)
    return when {
        requested.isAbsolute -> "'$candidate' is absolute and would leave $base"
        requested.any { it.toString() == ".." } -> "'$candidate' walks out of $base"
        !resolved.startsWith(base) || resolved == base -> "'$candidate' resolves to $resolved, outside $base"
        else -> null
    }
}

/** Why [resolved] escapes [base] through a link on disk, or `null` when every existing part stays inside. */
private fun linkEscape(base: Path, resolved: Path, candidate: String): String? {
    val deepest = generateSequence(resolved) { it.parent }
        .takeWhile { it.startsWith(base) }
        .firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) } ?: return null
    val real = runCatching { deepest.toRealPath() }.getOrNull()
        ?: return "'$candidate' passes through $deepest, a link that leads nowhere"
    val realBase = base.toRealPath()
    return if (real.startsWith(realBase)) null else "'$candidate' reaches $real through a link, outside $realBase"
}
