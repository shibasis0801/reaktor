package dev.shibasis.reaktor.ksp.struct.emit

import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.symbol.KSFile
import dev.shibasis.reaktor.ksp.struct.ParsedStruct

internal fun collectReachableFiles(
    root: ParsedStruct,
    depStructs: List<ParsedStruct>,
): List<KSFile> = (listOf(root) + depStructs)
    .mapNotNull { it.decl.containingFile }
    .distinctBy { it.filePath.ifEmpty { it.fileName } }
    .sortedBy { it.filePath.ifEmpty { it.fileName } }

internal fun dependenciesFor(
    root: ParsedStruct,
    depStructs: List<ParsedStruct>,
    sharedNamespace: Boolean = false,
): Dependencies {
    val files = collectReachableFiles(root, depStructs)
    // Polyglot file keys depend on name collisions, including types introduced in a new source.
    return Dependencies(aggregating = sharedNamespace || files.size > 1, sources = files.toTypedArray())
}

internal fun kotlinSourceTypeName(ps: ParsedStruct): String {
    val prefix = if (ps.packageName.isEmpty()) "" else "${ps.packageName}."
    return ps.qualifiedName.removePrefix(prefix)
}

internal fun qualifiedRelativeName(ps: ParsedStruct): String =
    kotlinSourceTypeName(ps).replace('.', '_')

internal fun qualifiedSlug(ps: ParsedStruct): String =
    ps.qualifiedName.replace('.', '_').replace('$', '_')

internal fun kotlinGeneratedFileName(ps: ParsedStruct): String =
    "${qualifiedRelativeName(ps)}Struct"

internal fun polyglotFileKey(
    ps: ParsedStruct,
    collidingSimpleNames: Set<String>,
): String {
    val relative = qualifiedRelativeName(ps)
    val isNested = relative != ps.simpleName
    return if (isNested || ps.simpleName in collidingSimpleNames) {
        qualifiedSlug(ps)
    } else {
        ps.simpleName
    }
}
