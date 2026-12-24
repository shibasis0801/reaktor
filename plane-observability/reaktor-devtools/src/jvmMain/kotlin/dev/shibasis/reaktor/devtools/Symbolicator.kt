package dev.shibasis.reaktor.devtools

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Result of crash / stack-trace symbolication with explicit provenance.
 */
data class SymbolicationResult(
    val stack: String,
    val symbolicated: Boolean,
    val provenance: String,
    val resolvedFrames: Int = 0,
)

/**
 * Pure-JVM ProGuard / R8 `mapping.txt` Retrace parser and stack-trace symbolicator.
 *
 * Parses standard R8/ProGuard class & method line-range mappings without external dependencies so
 * Hangar and CLI tools can automatically symbolicate release crashes whenever a mapping file
 * matching `AgentRevision.mappingUuid` (or explicit path) is present.
 */
class ProguardMapping private constructor(
    private val classes: Map<String, ClassEntry>,
    val mappingId: String,
) {
    private data class MethodRange(
        val obfuscatedStart: Int?,
        val obfuscatedEnd: Int?,
        val originalName: String,
        val originalStart: Int?,
        val originalEnd: Int?,
        val originalClass: String?,
    )

    private data class ClassEntry(
        val originalName: String,
        val methodsByObfuscated: Map<String, List<MethodRange>>,
    )

    fun symbolicate(stackTrace: String): SymbolicationResult {
        var resolved = 0
        val out = buildString {
            stackTrace.lineSequence().forEachIndexed { idx, line ->
                if (idx > 0) append('\n')
                val frame = StackFramePattern.matchEntire(line)
                if (frame == null) {
                    append(deobfuscateExceptionHeader(line))
                    return@forEachIndexed
                }
                val indent = frame.groupValues[1]
                val obfClass = frame.groupValues[2]
                val obfMethod = frame.groupValues[3]
                val sourceFile = frame.groupValues[4]
                val lineNumber = frame.groupValues[5].toIntOrNull()

                val entry = classes[obfClass]
                if (entry == null) {
                    append(line)
                    return@forEachIndexed
                }
                val candidates = entry.methodsByObfuscated[obfMethod].orEmpty()
                val matched = selectRange(candidates, lineNumber)
                val targetClass = matched?.originalClass ?: entry.originalName
                val targetMethod = matched?.originalName ?: obfMethod
                val targetLine = when {
                    matched != null && lineNumber != null && matched.obfuscatedStart != null && matched.originalStart != null -> {
                        if (matched.originalEnd == null || matched.originalEnd == matched.originalStart) matched.originalStart
                        else matched.originalStart + (lineNumber - matched.obfuscatedStart).coerceAtLeast(0)
                    }
                    matched?.originalStart != null -> matched.originalStart
                    else -> lineNumber
                }
                val fileLabel = if (sourceFile.isBlank() || sourceFile == "SourceFile" || sourceFile == "Unknown Source") {
                    targetClass.substringAfterLast('.').substringBefore('$') + ".kt"
                } else {
                    sourceFile
                }
                val loc = if (targetLine != null) "$fileLabel:$targetLine" else fileLabel
                append("${indent}at $targetClass.$targetMethod($loc)")
                resolved++
            }
        }
        return SymbolicationResult(
            stack = out,
            symbolicated = resolved > 0,
            provenance = if (resolved > 0) "Symbolicated via R8 mapping $mappingId ($resolved frames)"
            else "No matching frames in R8 mapping $mappingId",
            resolvedFrames = resolved,
        )
    }

    private fun deobfuscateExceptionHeader(line: String): String {
        val colon = line.indexOf(':')
        val candidate = (if (colon > 0) line.substring(0, colon) else line).trim()
        val entry = classes[candidate] ?: return line
        return if (colon > 0) "${entry.originalName}${line.substring(colon)}" else entry.originalName
    }

    private fun selectRange(candidates: List<MethodRange>, lineNumber: Int?): MethodRange? {
        if (candidates.isEmpty()) return null
        if (lineNumber != null) {
            candidates.firstOrNull { r ->
                r.obfuscatedStart != null && r.obfuscatedEnd != null && lineNumber in r.obfuscatedStart..r.obfuscatedEnd
            }?.let { return it }
            candidates.firstOrNull { r -> r.obfuscatedStart == lineNumber }?.let { return it }
        }
        return candidates.firstOrNull { it.obfuscatedStart == null } ?: candidates.first()
    }

    companion object {
        private val ClassLine = Regex("""^([^\s:]+)\s*->\s*([^\s:]+):$""")
        private val MemberLine = Regex(
            """^\s+(?:(\d+):(\d+):)?(?:[^\s(]+\s+)?([^\s(]+)\([^)]*\)(?::(\d+)(?::(\d+))?)?\s*->\s*(\S+)$""",
        )
        private val StackFramePattern = Regex(
            """^(\s*)at\s+([^\s(]+)\.([^\s.(]+)\(([^:)]*)(?::(\d+))?\)\s*$""",
        )

        fun parse(mappingText: String, mappingId: String = "local"): ProguardMapping {
            val classes = HashMap<String, ClassEntry>()
            var currentOrig: String? = null
            var currentObf: String? = null
            var currentMethods = HashMap<String, MutableList<MethodRange>>()

            fun flush() {
                val orig = currentOrig ?: return
                val obf = currentObf ?: return
                classes[obf] = ClassEntry(orig, currentMethods)
            }

            for (raw in mappingText.lineSequence()) {
                if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
                if (!raw[0].isWhitespace()) {
                    flush()
                    val match = ClassLine.matchEntire(raw.trim())
                    if (match != null) {
                        currentOrig = match.groupValues[1]
                        currentObf = match.groupValues[2]
                        currentMethods = HashMap()
                    } else {
                        currentOrig = null
                        currentObf = null
                    }
                    continue
                }
                if (currentObf == null) continue
                val member = MemberLine.matchEntire(raw) ?: continue
                val obfStart = member.groupValues[1].toIntOrNull()
                val obfEnd = member.groupValues[2].toIntOrNull()
                val origQualified = member.groupValues[3]
                val origStart = member.groupValues[4].toIntOrNull()
                val origEnd = member.groupValues[5].toIntOrNull()
                val obfMethod = member.groupValues[6]

                val dot = origQualified.lastIndexOf('.')
                val origClass = if (dot > 0) origQualified.substring(0, dot) else null
                val origName = if (dot > 0) origQualified.substring(dot + 1) else origQualified

                currentMethods.getOrPut(obfMethod) { mutableListOf() }.add(
                    MethodRange(obfStart, obfEnd, origName, origStart, origEnd, origClass),
                )
            }
            flush()
            return ProguardMapping(classes, mappingId)
        }

        fun load(file: File, mappingId: String = file.name): ProguardMapping =
            parse(file.readText(), mappingId)
    }
}

/**
 * Unified release crash symbolicator supporting R8 `mapping.txt` and Apple `.dSYM` via `atos`.
 */
object CrashSymbolicator {
    fun symbolicateAndroid(
        stack: String,
        mappingFile: File?,
        mappingUuid: String? = null,
    ): SymbolicationResult {
        if (mappingFile == null || !mappingFile.isFile) {
            val label = mappingUuid?.let { "mapping $it" } ?: "mapping.txt"
            return SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated ($label not found)")
        }
        return runCatching {
            ProguardMapping.load(mappingFile, mappingUuid ?: mappingFile.name).symbolicate(stack)
        }.getOrElse { failure ->
            SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated (mapping read failed: ${failure.message})")
        }
    }

    fun symbolicateApple(
        stack: String,
        dsymBinary: File?,
        loadAddress: String,
        arch: String = "arm64",
        dsymUuid: String? = null,
    ): SymbolicationResult {
        if (dsymBinary == null || !dsymBinary.isFile) {
            val label = dsymUuid?.let { "dSYM $it" } ?: "dSYM"
            return SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated ($label not found)")
        }
        val addresses = AddressPattern.findAll(stack).map { it.value }.distinct().toList()
        if (addresses.isEmpty()) {
            return SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated (no hex frame addresses)")
        }
        return runCatching {
            val cmd = listOf("xcrun", "atos", "-arch", arch, "-o", dsymBinary.absolutePath, "-l", loadAddress) + addresses
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(10, TimeUnit.SECONDS)
            if (!finished || proc.exitValue() != 0) {
                proc.destroyForcibly()
                return SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated (atos failed)")
            }
            val lines = proc.inputStream.bufferedReader().readLines()
            val mapping = addresses.zip(lines).toMap()
            var replaced = 0
            val out = AddressPattern.replace(stack) { m ->
                val sym = mapping[m.value]?.takeIf { it.isNotBlank() && it != m.value }
                if (sym != null) {
                    replaced++
                    "$sym (${m.value})"
                } else m.value
            }
            SymbolicationResult(
                stack = out,
                symbolicated = replaced > 0,
                provenance = "Symbolicated via dSYM ${dsymUuid ?: dsymBinary.name} ($replaced frames)",
                resolvedFrames = replaced,
            )
        }.getOrElse {
            SymbolicationResult(stack, symbolicated = false, provenance = "Unsymbolicated (atos error: ${it.message})")
        }
    }

    private val AddressPattern = Regex("""0x[0-9a-fA-F]{6,16}""")
}
