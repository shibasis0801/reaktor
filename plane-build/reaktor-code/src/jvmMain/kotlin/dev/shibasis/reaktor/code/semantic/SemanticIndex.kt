package dev.shibasis.reaktor.code.semantic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.AbstractMap
import java.util.AbstractSet

enum class KotlinFamily(val platform: String, val shown: String, val compiles: Set<String>) {
    Jvm("jvm", "JVM", setOf("jvm", "androidJvm")),
    Js("js", "JS", setOf("js")),
    Native("native", "Native", setOf("native")),
}

@Serializable
class FactDeclaration(
    @SerialName("a") val address: Int,
    @SerialName("k") val kind: String,
    @SerialName("n") val name: String,
    @SerialName("l") val line: Int,
    @SerialName("c") val column: Int,
    @SerialName("e") val end: Int,
    @SerialName("p") val parent: Int? = null,
    @SerialName("t") val type: String? = null,
    @SerialName("ta") val typeAddress: Int? = null,
    @SerialName("s") val supertypes: List<Int> = emptyList(),
    @SerialName("o") val overrides: List<Int> = emptyList(),
    @SerialName("x") val expects: List<Int> = emptyList(),
    @SerialName("h") val hidden: Boolean = false,
)

@Serializable
class FactReference(
    @SerialName("l") val line: Int,
    @SerialName("c") val column: Int,
    @SerialName("t") val targets: List<Int> = emptyList(),
    @SerialName("p") val parent: Int? = null,
    @SerialName("f") val flags: Int = 0,
)

@Serializable
class FactFile(
    val path: String,
    val module: String = "",
    val declarations: List<FactDeclaration> = emptyList(),
    val references: List<FactReference> = emptyList(),
    val digest: String? = null,
)

@Serializable
class FactsReply(val addresses: List<String> = emptyList(), val files: List<FactFile> = emptyList(), val skipped: List<String> = emptyList(), val error: String? = null)

@Serializable
class FactSegment(val version: Int, val provider: String, val family: String, val path: String, val digest: String, val addresses: List<String>, val file: FactFile)

class SemanticDeclaration(val address: String, val kind: String, val name: String, val path: String, val line: Int, val column: Int, val end: Int,
    val parent: String?, val type: String?, val typeAddress: String?, val supertypes: List<String>, val overrides: List<String>, val expects: List<String>,
    val hidden: Boolean = false)

class SemanticReference(val path: String, val line: Int, val column: Int, val targets: List<String>, val parent: String?, val flags: Int) {
    val call get() = flags and Call != 0
    val imported get() = flags and Imported != 0
    val unresolved get() = flags and Unresolved != 0
    val sign get() = flags and Sign != 0

    companion object {
        const val Call = 1
        const val Imported = 2
        const val Unresolved = 4
        const val Sign = 8
    }
}

class SemanticFile(val path: String, val key: String, val module: String, val digest: String, val family: KotlinFamily?,
    val declarations: List<SemanticDeclaration>, val references: List<SemanticReference>)

data class SemanticStatus(val expected: Int, val indexed: Int, val pending: Int, val failed: Int, val running: Boolean, val notes: List<String>,
    val reason: String? = null) {
    val helperSuspected get() = indexed == 0 && failed > 0 && failed >= pending

    fun describe(provider: String = "kotlin-analysis-api/2.5.0"): String = buildString {
        append("$provider has indexed $indexed of $expected Kotlin files")
        if (pending > 0) append(if (running) "; it is indexing $pending more in the background" else "; $pending wait for indexing, which the next question starts")
        if (failed > 0) append("; $failed could not be read" + (reason?.let { ", and the helper's answer for most was: ${it.take(240)}" } ?: ""))
        notes.forEach { append(". ").append(it) }
    }
}

open class SemanticIndex protected constructor(
    private val heapFiles: Map<String, SemanticFile>,
    val status: SemanticStatus,
    val generation: Long,
    val mapped: MappedSemanticFactsIndex?,
) {
    constructor(files: Map<String, SemanticFile>, status: SemanticStatus, generation: Long = 0) :
        this(files, status, generation, null)

    open val isMapped: Boolean get() = mapped != null
    open val mappedByteSize: Long get() = mapped?.mappedByteSize ?: 0L
    open val files: Map<String, SemanticFile> get() = mapped?.filesMap ?: heapFiles
    open val baseMapped: MappedSemanticFactsIndex? get() = mapped
    open val fileCount: Int get() = mapped?.fileCount ?: heapFiles.size

    open fun withStatus(status: SemanticStatus, generation: Long): SemanticIndex =
        SemanticIndex(heapFiles, status, generation, mapped)

    open fun fileKeys(): Map<String, String> =
        mapped?.fileKeys() ?: heapFiles.mapValues { it.value.key }

    open fun fileKeyFor(path: String): String? =
        mapped?.fileKeyFor(path) ?: heapFiles[path]?.key

    private val heapDeclarations: Map<String, SemanticDeclaration> by lazy { heapFiles.values.flatMap { it.declarations }.associateBy { it.address } }
    private val heapUses: Map<String, List<SemanticReference>> by lazy {
        val found = HashMap<String, MutableList<SemanticReference>>()
        heapFiles.values.forEach { file -> file.references.forEach { reference -> reference.targets.forEach { found.getOrPut(it) { mutableListOf() } += reference } } }
        found
    }
    private val heapWithin: Map<String, List<SemanticReference>> by lazy {
        heapFiles.values.flatMap { it.references }.mapNotNull { reference -> reference.parent?.let { it to reference } }.groupBy({ it.first }, { it.second })
    }
    private val heapSubtypes: Map<String, List<SemanticDeclaration>> by lazy { linked { it.supertypes } }
    private val heapOverriders: Map<String, List<SemanticDeclaration>> by lazy { linked { it.overrides } }
    private val heapActuals: Map<String, List<SemanticDeclaration>> by lazy { linked { it.expects } }
    private val heapTyped: Map<String, List<SemanticDeclaration>> by lazy { linked { listOfNotNull(it.typeAddress) } }
    private val constructors: Map<String, List<String>> by lazy {
        heapUses.keys.filter { "#<init>(" in it.substringBefore('@') }.groupBy { it.substringBefore('@').substringBefore("#<init>(") + "@" + it.substringAfter('@') }
    }
    private val places: Map<String, List<SemanticDeclaration>> by lazy { heapDeclarations.values.groupBy { "${it.path}:${it.line}" } }
    private val children: Map<String, List<SemanticDeclaration>> by lazy {
        heapDeclarations.values.mapNotNull { declaration -> declaration.parent?.let { it to declaration } }.groupBy({ it.first }, { it.second })
    }
    private val lines: Map<String, List<SemanticReference>> by lazy { heapFiles.values.flatMap { it.references }.groupBy { "${it.path}:${it.line}" } }
    private val byName: Map<String, List<SemanticDeclaration>> by lazy { heapDeclarations.values.groupBy { it.name } }

    open val declarations: Map<String, SemanticDeclaration> get() = mapped?.declarationsMap ?: heapDeclarations
    open val uses: Map<String, List<SemanticReference>> get() = mapped?.usesMap ?: heapUses
    open val within: Map<String, List<SemanticReference>> get() = mapped?.withinMap ?: heapWithin
    open val subtypes: Map<String, List<SemanticDeclaration>> get() = mapped?.subtypesMap ?: heapSubtypes
    open val overriders: Map<String, List<SemanticDeclaration>> get() = mapped?.overridersMap ?: heapOverriders
    open val actuals: Map<String, List<SemanticDeclaration>> get() = mapped?.actualsMap ?: heapActuals
    open val typed: Map<String, List<SemanticDeclaration>> get() = mapped?.typedMap ?: heapTyped

    open fun fresh(path: String, digest: String): Boolean = mapped?.fresh(path, digest) ?: (heapFiles[path]?.digest == digest)

    open fun named(name: String): List<SemanticDeclaration> = mapped?.named(name) ?: byName[name].orEmpty()

    open fun members(address: String): List<SemanticDeclaration> = mapped?.members(address) ?: children[address].orEmpty()

    open fun enclosing(path: String, line: Int, column: Int?): SemanticDeclaration? = mapped?.enclosing(path, line, column)
        ?: column?.let { declarationAt(path, line, it) }
        ?: heapFiles[path]?.declarations?.filter { line in it.line..maxOf(it.line, it.end) }?.maxWithOrNull(compareBy({ it.line }, { -it.end }))

    open fun declarationAt(path: String, line: Int, column: Int?): SemanticDeclaration? = mapped?.declarationAt(path, line, column)
        ?: places["$path:$line"].orEmpty().let { found -> found.firstOrNull { it.column == column } ?: found.singleOrNull()?.takeIf { column == null } }

    open fun referencesAt(path: String, line: Int): List<SemanticReference> = mapped?.referencesAt(path, line) ?: lines["$path:$line"].orEmpty()

    open fun usesByPrefix(prefix: String): List<Pair<String, List<SemanticReference>>> {
        mapped?.let { return it.usesByPrefix(prefix) }
        if (prefix.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, List<SemanticReference>>>()
        heapUses.forEach { (addr, refs) -> if (addr.startsWith(prefix)) out.add(addr to refs) }
        return out
    }

    open fun family(start: Collection<String>): Set<String> {
        mapped?.let { return it.family(start) }
        val found = LinkedHashSet(start)
        val queue = ArrayDeque(start)
        while (queue.isNotEmpty()) {
            val address = queue.removeFirst()
            val declared = heapDeclarations[address]
            (declared?.overrides.orEmpty() + heapOverriders[address].orEmpty().map { it.address } + declared?.expects.orEmpty() + heapActuals[address].orEmpty().map { it.address })
                .forEach { if (found.add(it)) queue += it }
        }
        return found + found.flatMap { constructors[it].orEmpty() }
    }

    open fun inside(address: String): List<SemanticReference> {
        mapped?.let { return it.inside(address) }
        val found = mutableListOf<SemanticReference>()
        val seen = hashSetOf(address)
        val queue = ArrayDeque(listOf(address))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            found += heapWithin[next].orEmpty()
            children[next].orEmpty().forEach { if (seen.add(it.address)) queue += it.address }
        }
        return found
    }

    open fun provided(path: String): Map<String, Map<String, String>>? {
        mapped?.let { return it.provided(path) }
        val file = heapFiles[path] ?: return null
        val found = LinkedHashMap<String, LinkedHashMap<String, String>>()
        file.references.forEach { reference ->
            reference.targets.forEach { target ->
                val declaration = heapDeclarations[declaring(target)]?.takeIf { it.path != path } ?: return@forEach
                val name = if (declaration.parent == null) declaration.name else qualified(declaration.address)
                found.getOrPut(declaration.path) { LinkedHashMap() }.putIfAbsent(name, declaration.kind)
            }
        }
        return found
    }

    fun declaring(address: String): String = address.substringBefore('@').let { id ->
        if ("#<init>(" in id) id.substringBefore("#<init>(") + "@" + address.substringAfter('@') else address
    }

    open fun qualified(address: String): String {
        mapped?.let { return it.qualified(address) }
        val names = generateSequence(heapDeclarations[address]) { declaration -> declaration.parent?.let(heapDeclarations::get) }.map { it.name }.toList()
        if (names.isNotEmpty()) return names.asReversed().joinToString(".")
        return formatFallbackQualified(address)
    }

    private fun linked(of: (SemanticDeclaration) -> List<String>): Map<String, List<SemanticDeclaration>> =
        heapDeclarations.values.flatMap { declaration -> of(declaration).map { it to declaration } }.groupBy({ it.first }, { it.second })

    companion object {
        val Empty = SemanticIndex(emptyMap(), SemanticStatus(0, 0, 0, 0, false, emptyList()))

        fun fromMapped(mapped: MappedSemanticFactsIndex, status: SemanticStatus, generation: Long = 0): SemanticIndex =
            SemanticIndex(emptyMap(), status, generation, mapped)

        fun formatFallbackQualified(address: String): String {
            if (address.startsWith("ts:")) return address.substringAfterLast("`/").replace("()", "").replace('#', '.').replace("..", ".").trim('.')
            val id = address.removePrefix("kotlin:").substringBefore('@')
            return id.substringAfterLast('/').replace("#<init>", "").replace('#', '.').substringBefore('[').substringBefore('(').trim('.')
        }

        fun renamed(address: String, name: String): String {
            val id = address.substringBefore('@')
            val renamed = if ('#' in id) {
                val rest = id.substringAfter('#')
                id.substringBefore('#') + "#" + name + rest.removePrefix(rest.takeWhile { it != '[' && it != '(' })
            } else {
                val classId = id.removePrefix("kotlin:")
                "kotlin:" + classId.substring(0, maxOf(classId.lastIndexOf('/'), classId.lastIndexOf('.')) + 1) + name
            }
            return "$renamed@${address.substringAfter('@')}"
        }
    }
}

private fun isKotlinPath(path: String): Boolean = path.endsWith(".kt") || path.endsWith(".kts")
private fun isTypeScriptPath(path: String): Boolean =
    path.endsWith(".ts") || path.endsWith(".tsx") || path.endsWith(".mts") || path.endsWith(".cts")
private fun isKotlinAddress(address: String): Boolean = address.startsWith("kotlin:")
private fun isTypeScriptAddress(address: String): Boolean = address.startsWith("ts:")

private class DisjointCompositeMap<V>(
    private val primary: Map<String, V>,
    private val secondary: Map<String, V>,
    private val routePrimary: (String) -> Boolean,
    private val routeSecondary: (String) -> Boolean,
    private val secondaryWinsFallback: Boolean = false,
) : AbstractMap<String, V>() {
    override val size: Int get() = primary.size + secondary.size
    override fun isEmpty(): Boolean = primary.isEmpty() && secondary.isEmpty()

    override fun containsKey(key: String): Boolean = when {
        routePrimary(key) -> primary.containsKey(key)
        routeSecondary(key) -> secondary.containsKey(key)
        secondaryWinsFallback -> secondary.containsKey(key) || primary.containsKey(key)
        else -> primary.containsKey(key) || secondary.containsKey(key)
    }

    override fun get(key: String): V? = when {
        routePrimary(key) -> primary[key]
        routeSecondary(key) -> secondary[key]
        secondaryWinsFallback -> secondary[key] ?: primary[key]
        else -> primary[key] ?: secondary[key]
    }

    override val entries: MutableSet<MutableMap.MutableEntry<String, V>> =
        object : AbstractSet<MutableMap.MutableEntry<String, V>>() {
            override val size: Int get() = this@DisjointCompositeMap.size
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, V>> =
                object : MutableIterator<MutableMap.MutableEntry<String, V>> {
                    private val first = primary.entries.iterator()
                    private val second = secondary.entries.iterator()
                    private var inSecond = false
                    private var buffered: MutableMap.MutableEntry<String, V>? = null

                    private fun advance() {
                        if (buffered != null) return
                        while (!inSecond) {
                            if (first.hasNext()) {
                                val next = first.next()
                                if (secondaryWinsFallback && !routePrimary(next.key) && secondary.containsKey(next.key)) continue
                                buffered = SimpleImmutableEntry(next.key, next.value)
                                return
                            }
                            inSecond = true
                        }
                        while (second.hasNext()) {
                            val next = second.next()
                            if (!secondaryWinsFallback && !routeSecondary(next.key) && primary.containsKey(next.key)) continue
                            buffered = SimpleImmutableEntry(next.key, next.value)
                            return
                        }
                    }

                    override fun hasNext(): Boolean { advance(); return buffered != null }
                    override fun next(): MutableMap.MutableEntry<String, V> {
                        advance()
                        val item = buffered ?: throw NoSuchElementException()
                        buffered = null
                        return item
                    }
                    override fun remove() = throw UnsupportedOperationException()
                }
        }
}

/**
 * Zero-copy composite view over disjoint Kotlin and TypeScript [SemanticIndex] instances.
 * Routes path and address lookups in O(1) without materializing files or re-encoding `.rstruct`.
 */
class CompositeSemanticIndex(
    val kotlin: SemanticIndex,
    val scripts: SemanticIndex,
    status: SemanticStatus,
    generation: Long,
) : SemanticIndex(emptyMap(), status, generation, null) {
    override val isMapped: Boolean get() = kotlin.isMapped || scripts.isMapped
    override val mappedByteSize: Long get() = kotlin.mappedByteSize + scripts.mappedByteSize
    override val baseMapped: MappedSemanticFactsIndex? get() = kotlin.baseMapped
    override val fileCount: Int get() = kotlin.fileCount + scripts.fileCount

    override fun withStatus(status: SemanticStatus, generation: Long): SemanticIndex =
        CompositeSemanticIndex(kotlin, scripts, status, generation)

    override fun fileKeys(): Map<String, String> {
        val kt = kotlin.fileKeys()
        val ts = scripts.fileKeys()
        if (ts.isEmpty()) return kt
        if (kt.isEmpty()) return ts
        val combined = LinkedHashMap<String, String>(kt.size + ts.size)
        combined.putAll(kt)
        combined.putAll(ts)
        return combined
    }

    override fun fileKeyFor(path: String): String? = when {
        isKotlinPath(path) -> kotlin.fileKeyFor(path)
        isTypeScriptPath(path) -> scripts.fileKeyFor(path)
        else -> scripts.fileKeyFor(path) ?: kotlin.fileKeyFor(path)
    }

    override val files: Map<String, SemanticFile> by lazy {
        DisjointCompositeMap(kotlin.files, scripts.files, ::isKotlinPath, ::isTypeScriptPath, secondaryWinsFallback = true)
    }
    override val declarations: Map<String, SemanticDeclaration> by lazy {
        DisjointCompositeMap(kotlin.declarations, scripts.declarations, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val uses: Map<String, List<SemanticReference>> by lazy {
        DisjointCompositeMap(kotlin.uses, scripts.uses, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val within: Map<String, List<SemanticReference>> by lazy {
        DisjointCompositeMap(kotlin.within, scripts.within, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val subtypes: Map<String, List<SemanticDeclaration>> by lazy {
        DisjointCompositeMap(kotlin.subtypes, scripts.subtypes, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val overriders: Map<String, List<SemanticDeclaration>> by lazy {
        DisjointCompositeMap(kotlin.overriders, scripts.overriders, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val actuals: Map<String, List<SemanticDeclaration>> by lazy {
        DisjointCompositeMap(kotlin.actuals, scripts.actuals, ::isKotlinAddress, ::isTypeScriptAddress)
    }
    override val typed: Map<String, List<SemanticDeclaration>> by lazy {
        DisjointCompositeMap(kotlin.typed, scripts.typed, ::isKotlinAddress, ::isTypeScriptAddress)
    }

    override fun fresh(path: String, digest: String): Boolean = when {
        isKotlinPath(path) -> kotlin.fresh(path, digest)
        isTypeScriptPath(path) -> scripts.fresh(path, digest)
        else -> scripts.fresh(path, digest) || kotlin.fresh(path, digest)
    }

    override fun named(name: String): List<SemanticDeclaration> {
        val kt = kotlin.named(name)
        val ts = scripts.named(name)
        if (ts.isEmpty()) return kt
        if (kt.isEmpty()) return ts
        return ArrayList<SemanticDeclaration>(kt.size + ts.size).apply { addAll(kt); addAll(ts) }
    }

    override fun members(address: String): List<SemanticDeclaration> = when {
        isKotlinAddress(address) -> kotlin.members(address)
        isTypeScriptAddress(address) -> scripts.members(address)
        else -> kotlin.members(address).ifEmpty { scripts.members(address) }
    }

    override fun enclosing(path: String, line: Int, column: Int?): SemanticDeclaration? = when {
        isKotlinPath(path) -> kotlin.enclosing(path, line, column)
        isTypeScriptPath(path) -> scripts.enclosing(path, line, column)
        else -> scripts.enclosing(path, line, column) ?: kotlin.enclosing(path, line, column)
    }

    override fun declarationAt(path: String, line: Int, column: Int?): SemanticDeclaration? = when {
        isKotlinPath(path) -> kotlin.declarationAt(path, line, column)
        isTypeScriptPath(path) -> scripts.declarationAt(path, line, column)
        else -> scripts.declarationAt(path, line, column) ?: kotlin.declarationAt(path, line, column)
    }

    override fun referencesAt(path: String, line: Int): List<SemanticReference> = when {
        isKotlinPath(path) -> kotlin.referencesAt(path, line)
        isTypeScriptPath(path) -> scripts.referencesAt(path, line)
        else -> scripts.referencesAt(path, line).ifEmpty { kotlin.referencesAt(path, line) }
    }

    override fun usesByPrefix(prefix: String): List<Pair<String, List<SemanticReference>>> = when {
        isKotlinAddress(prefix) -> kotlin.usesByPrefix(prefix)
        isTypeScriptAddress(prefix) -> scripts.usesByPrefix(prefix)
        else -> {
            val kt = kotlin.usesByPrefix(prefix)
            val ts = scripts.usesByPrefix(prefix)
            if (ts.isEmpty()) kt else if (kt.isEmpty()) ts else kt + ts
        }
    }

    override fun family(start: Collection<String>): Set<String> {
        if (start.isEmpty()) return emptySet()
        var hasKt = false
        var hasTs = false
        for (addr in start) {
            if (isTypeScriptAddress(addr)) hasTs = true else hasKt = true
            if (hasKt && hasTs) break
        }
        if (!hasTs) return kotlin.family(start)
        if (!hasKt) return scripts.family(start)
        val (tsStart, ktStart) = start.partition(::isTypeScriptAddress)
        val out = LinkedHashSet<String>()
        if (ktStart.isNotEmpty()) out.addAll(kotlin.family(ktStart))
        if (tsStart.isNotEmpty()) out.addAll(scripts.family(tsStart))
        return out
    }

    override fun inside(address: String): List<SemanticReference> = when {
        isKotlinAddress(address) -> kotlin.inside(address)
        isTypeScriptAddress(address) -> scripts.inside(address)
        else -> kotlin.inside(address).ifEmpty { scripts.inside(address) }
    }

    override fun provided(path: String): Map<String, Map<String, String>>? = when {
        isKotlinPath(path) -> kotlin.provided(path)
        isTypeScriptPath(path) -> scripts.provided(path)
        else -> scripts.provided(path) ?: kotlin.provided(path)
    }

    override fun qualified(address: String): String = when {
        isKotlinAddress(address) -> kotlin.qualified(address)
        isTypeScriptAddress(address) -> scripts.qualified(address)
        else -> if (scripts.declarations.containsKey(address)) scripts.qualified(address) else kotlin.qualified(address)
    }
}

private class DeltaFilesMap(
    private val base: MappedSemanticFactsIndex,
    private val overlay: Map<String, SemanticFile>,
    private val removed: Set<String>,
    private val totalSize: Int,
) : AbstractMap<String, SemanticFile>() {
    override val size: Int get() = totalSize
    override fun isEmpty(): Boolean = totalSize == 0

    override fun containsKey(key: String): Boolean =
        key !in removed && (overlay.containsKey(key) || base.findFileId(key) >= 0)

    override fun get(key: String): SemanticFile? =
        if (key in removed) null else overlay[key] ?: base.filesMap[key]

    override val entries: MutableSet<MutableMap.MutableEntry<String, SemanticFile>> =
        object : AbstractSet<MutableMap.MutableEntry<String, SemanticFile>>() {
            override val size: Int get() = totalSize
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, SemanticFile>> =
                object : MutableIterator<MutableMap.MutableEntry<String, SemanticFile>> {
                    private val overlayIt = overlay.entries.iterator()
                    private val baseIt = base.filesMap.entries.iterator()
                    private var inBase = false
                    private var buffered: MutableMap.MutableEntry<String, SemanticFile>? = null

                    private fun advance() {
                        if (buffered != null) return
                        while (!inBase) {
                            if (overlayIt.hasNext()) {
                                val next = overlayIt.next()
                                if (next.key in removed) continue
                                buffered = SimpleImmutableEntry(next.key, next.value)
                                return
                            }
                            inBase = true
                        }
                        while (baseIt.hasNext()) {
                            val next = baseIt.next()
                            if (next.key in removed || overlay.containsKey(next.key)) continue
                            buffered = SimpleImmutableEntry(next.key, next.value)
                            return
                        }
                    }

                    override fun hasNext(): Boolean { advance(); return buffered != null }
                    override fun next(): MutableMap.MutableEntry<String, SemanticFile> {
                        advance()
                        val item = buffered ?: throw NoSuchElementException()
                        buffered = null
                        return item
                    }
                    override fun remove() = throw UnsupportedOperationException()
                }
        }
}

private class DeltaDeclsMap(
    private val base: MappedSemanticFactsIndex,
    private val overlay: Map<String, SemanticDeclaration>,
    private val maskedPaths: Set<String>,
) : AbstractMap<String, SemanticDeclaration>() {
    private val cachedSize: Int by lazy {
        var maskedInBase = 0
        maskedPaths.forEach { p ->
            val fid = base.findFileId(p)
            if (fid >= 0) maskedInBase += base.materializeFile(fid).declarations.size
        }
        var duplicateOutsideMasked = 0
        overlay.keys.forEach { addr ->
            val bd = base.declarationsMap[addr]
            if (bd != null && bd.path !in maskedPaths) duplicateOutsideMasked++
        }
        maxOf(0, base.declCount - maskedInBase - duplicateOutsideMasked + overlay.size)
    }

    override val size: Int get() = cachedSize

    override fun get(key: String): SemanticDeclaration? =
        overlay[key] ?: base.declarationsMap[key]?.takeIf { it.path !in maskedPaths }

    override fun containsKey(key: String): Boolean = get(key) != null

    override val entries: MutableSet<MutableMap.MutableEntry<String, SemanticDeclaration>> =
        object : AbstractSet<MutableMap.MutableEntry<String, SemanticDeclaration>>() {
            override val size: Int get() = cachedSize
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, SemanticDeclaration>> =
                object : MutableIterator<MutableMap.MutableEntry<String, SemanticDeclaration>> {
                    private val overlayIt = overlay.entries.iterator()
                    private val baseIt = base.declarationsMap.entries.iterator()
                    private var inBase = false
                    private var buffered: MutableMap.MutableEntry<String, SemanticDeclaration>? = null

                    private fun advance() {
                        if (buffered != null) return
                        if (!inBase) {
                            if (overlayIt.hasNext()) {
                                val next = overlayIt.next()
                                buffered = SimpleImmutableEntry(next.key, next.value)
                                return
                            }
                            inBase = true
                        }
                        while (baseIt.hasNext()) {
                            val next = baseIt.next()
                            if (next.value.path in maskedPaths || overlay.containsKey(next.key)) continue
                            buffered = SimpleImmutableEntry(next.key, next.value)
                            return
                        }
                    }

                    override fun hasNext(): Boolean { advance(); return buffered != null }
                    override fun next(): MutableMap.MutableEntry<String, SemanticDeclaration> {
                        advance()
                        val item = buffered ?: throw NoSuchElementException()
                        buffered = null
                        return item
                    }
                    override fun remove() = throw UnsupportedOperationException()
                }
        }
}

private class DeltaListMap<V>(
    private val baseMap: Map<String, List<V>>,
    private val overlayMap: Map<String, List<V>>,
    private val maskedPaths: Set<String>,
    private val pathOf: (V) -> String,
) : AbstractMap<String, List<V>>() {
    override fun get(key: String): List<V>? {
        val baseList = baseMap[key]
        val overlayList = overlayMap[key]
        if (baseList == null) return overlayList?.takeIf { it.isNotEmpty() }
        var anyMasked = false
        for (i in baseList.indices) {
            if (pathOf(baseList[i]) in maskedPaths) {
                anyMasked = true
                break
            }
        }
        val liveBase = if (!anyMasked) baseList else baseList.filter { pathOf(it) !in maskedPaths }
        if (overlayList.isNullOrEmpty()) return liveBase.takeIf { it.isNotEmpty() }
        if (liveBase.isEmpty()) return overlayList
        return ArrayList<V>(liveBase.size + overlayList.size).apply { addAll(liveBase); addAll(overlayList) }
    }

    override fun containsKey(key: String): Boolean = get(key) != null

    private val materializedEntries: List<MutableMap.MutableEntry<String, List<V>>> by lazy {
        val out = ArrayList<MutableMap.MutableEntry<String, List<V>>>()
        val seen = HashSet<String>(overlayMap.size * 2)
        overlayMap.keys.forEach { key ->
            seen.add(key)
            get(key)?.let { out.add(SimpleImmutableEntry(key, it)) }
        }
        baseMap.keys.forEach { key ->
            if (key !in seen) {
                get(key)?.let { out.add(SimpleImmutableEntry(key, it)) }
            }
        }
        out
    }

    override val size: Int get() = materializedEntries.size

    override val entries: MutableSet<MutableMap.MutableEntry<String, List<V>>> =
        object : AbstractSet<MutableMap.MutableEntry<String, List<V>>>() {
            override val size: Int get() = materializedEntries.size
            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, List<V>>> =
                materializedEntries.toMutableList().iterator()
        }
}

/**
 * Two-layer semantic index combining an immutable off-heap mmap baseline ([base]) with a small
 * in-memory [overlay] of updated/added files and [removed] path tombstones. Avoids materializing
 * unchanged files or re-encoding the consolidated `.rstruct` snapshot on small incremental edits.
 */
class DeltaSemanticIndex private constructor(
    val base: MappedSemanticFactsIndex,
    val overlay: Map<String, SemanticFile>,
    val removed: Set<String>,
    private val overlayIndex: SemanticIndex,
    status: SemanticStatus,
    generation: Long,
) : SemanticIndex(emptyMap(), status, generation, null) {
    constructor(
        base: MappedSemanticFactsIndex,
        overlay: Map<String, SemanticFile>,
        removed: Set<String>,
        status: SemanticStatus,
        generation: Long,
    ) : this(base, overlay, removed, SemanticIndex(overlay, status, generation), status, generation)

    val maskedPaths: Set<String> = HashSet<String>((overlay.size + removed.size) * 2).apply {
        addAll(overlay.keys)
        addAll(removed)
    }

    private val baseMaskedCount: Int = maskedPaths.count { base.findFileId(it) >= 0 }
    private val effectiveOverlaySize: Int = overlay.keys.count { it !in removed }
    override val fileCount: Int = maxOf(0, base.fileCount - baseMaskedCount + effectiveOverlaySize)

    override val isMapped: Boolean get() = true
    override val mappedByteSize: Long get() = base.mappedByteSize
    override val baseMapped: MappedSemanticFactsIndex get() = base

    override fun withStatus(status: SemanticStatus, generation: Long): SemanticIndex =
        DeltaSemanticIndex(base, overlay, removed, overlayIndex, status, generation)

    override fun fileKeys(): Map<String, String> {
        val out = LinkedHashMap<String, String>(base.fileCount + overlay.size)
        out.putAll(base.fileKeys())
        removed.forEach { out.remove(it) }
        overlay.forEach { (path, file) -> if (path !in removed) out[path] = file.key }
        return out
    }

    override fun fileKeyFor(path: String): String? {
        if (path in removed) return null
        overlay[path]?.let { return it.key }
        return base.fileKeyFor(path)
    }

    override val files: Map<String, SemanticFile> = DeltaFilesMap(base, overlay, removed, fileCount)
    override val declarations: Map<String, SemanticDeclaration> by lazy {
        DeltaDeclsMap(base, overlayIndex.declarations, maskedPaths)
    }
    override val uses: Map<String, List<SemanticReference>> by lazy {
        DeltaListMap(base.usesMap, overlayIndex.uses, maskedPaths) { it.path }
    }
    override val within: Map<String, List<SemanticReference>> by lazy {
        DeltaListMap(base.withinMap, overlayIndex.within, maskedPaths) { it.path }
    }
    override val subtypes: Map<String, List<SemanticDeclaration>> by lazy {
        DeltaListMap(base.subtypesMap, overlayIndex.subtypes, maskedPaths) { it.path }
    }
    override val overriders: Map<String, List<SemanticDeclaration>> by lazy {
        DeltaListMap(base.overridersMap, overlayIndex.overriders, maskedPaths) { it.path }
    }
    override val actuals: Map<String, List<SemanticDeclaration>> by lazy {
        DeltaListMap(base.actualsMap, overlayIndex.actuals, maskedPaths) { it.path }
    }
    override val typed: Map<String, List<SemanticDeclaration>> by lazy {
        DeltaListMap(base.typedMap, overlayIndex.typed, maskedPaths) { it.path }
    }

    override fun fresh(path: String, digest: String): Boolean {
        if (path in removed) return false
        overlay[path]?.let { return it.digest == digest }
        return base.fresh(path, digest)
    }

    override fun named(name: String): List<SemanticDeclaration> {
        val fromOverlay = overlayIndex.named(name)
        val fromBase = base.named(name)
        if (fromBase.isEmpty()) return fromOverlay
        val liveBase = fromBase.filter { it.path !in maskedPaths }
        if (fromOverlay.isEmpty()) return liveBase
        if (liveBase.isEmpty()) return fromOverlay
        return ArrayList<SemanticDeclaration>(liveBase.size + fromOverlay.size).apply {
            addAll(liveBase)
            addAll(fromOverlay)
        }
    }

    override fun members(address: String): List<SemanticDeclaration> {
        val fromOverlay = overlayIndex.members(address)
        val fromBase = base.members(address)
        if (fromBase.isEmpty()) return fromOverlay
        val liveBase = fromBase.filter { it.path !in maskedPaths }
        if (fromOverlay.isEmpty()) return liveBase
        if (liveBase.isEmpty()) return fromOverlay
        return ArrayList<SemanticDeclaration>(liveBase.size + fromOverlay.size).apply {
            addAll(liveBase)
            addAll(fromOverlay)
        }
    }

    override fun enclosing(path: String, line: Int, column: Int?): SemanticDeclaration? {
        if (path in removed) return null
        if (overlay.containsKey(path)) return overlayIndex.enclosing(path, line, column)
        return base.enclosing(path, line, column)
    }

    override fun declarationAt(path: String, line: Int, column: Int?): SemanticDeclaration? {
        if (path in removed) return null
        if (overlay.containsKey(path)) return overlayIndex.declarationAt(path, line, column)
        return base.declarationAt(path, line, column)
    }

    override fun referencesAt(path: String, line: Int): List<SemanticReference> {
        if (path in removed) return emptyList()
        if (overlay.containsKey(path)) return overlayIndex.referencesAt(path, line)
        return base.referencesAt(path, line)
    }

    override fun usesByPrefix(prefix: String): List<Pair<String, List<SemanticReference>>> {
        if (prefix.isEmpty()) return emptyList()
        val fromBase = base.usesByPrefix(prefix)
        val fromOverlay = overlayIndex.usesByPrefix(prefix)
        if (fromOverlay.isEmpty() && fromBase.isEmpty()) return emptyList()
        val merged = LinkedHashMap<String, MutableList<SemanticReference>>()
        fromBase.forEach { (addr, refs) ->
            val live = refs.filter { it.path !in maskedPaths }
            if (live.isNotEmpty()) merged.getOrPut(addr) { ArrayList(live.size) }.addAll(live)
        }
        fromOverlay.forEach { (addr, refs) ->
            if (refs.isNotEmpty()) merged.getOrPut(addr) { ArrayList(refs.size) }.addAll(refs)
        }
        return merged.entries.map { it.key to it.value }
    }

    override fun family(start: Collection<String>): Set<String> {
        val found = LinkedHashSet(start)
        val queue = ArrayDeque(start)
        while (queue.isNotEmpty()) {
            val address = queue.removeFirst()
            val declared = declarations[address]
            declared?.overrides.orEmpty().forEach { if (found.add(it)) queue += it }
            overriders[address].orEmpty().forEach { if (found.add(it.address)) queue += it.address }
            declared?.expects.orEmpty().forEach { if (found.add(it)) queue += it }
            actuals[address].orEmpty().forEach { if (found.add(it.address)) queue += it.address }
        }
        val extra = ArrayList<String>()
        for (address in found) {
            val id = address.substringBefore('@')
            if ('#' in id) continue
            usesByPrefix("$id#<init>(").forEach { (ctorAddr, _) ->
                if (declaring(ctorAddr) == address) extra.add(ctorAddr)
            }
        }
        if (extra.isNotEmpty()) found.addAll(extra)
        return found
    }

    override fun inside(address: String): List<SemanticReference> {
        val found = mutableListOf<SemanticReference>()
        val seen = hashSetOf(address)
        val queue = ArrayDeque(listOf(address))
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            found += within[next].orEmpty()
            members(next).forEach { if (seen.add(it.address)) queue += it.address }
        }
        return found
    }

    private val affectedBasePathsForProvided: Set<String> by lazy {
        val paths = HashSet<String>()
        overlayIndex.declarations.values.forEach { decl ->
            base.usesMap[decl.address]?.forEach { if (it.path !in maskedPaths) paths.add(it.path) }
            val id = decl.address.substringBefore('@')
            if ('#' !in id) {
                base.usesByPrefix("$id#<init>(").forEach { (_, refs) ->
                    refs.forEach { if (it.path !in maskedPaths) paths.add(it.path) }
                }
            }
        }
        paths
    }

    override fun provided(path: String): Map<String, Map<String, String>>? {
        if (path in removed) return null
        val overlayFile = overlay[path]
        if (overlayFile != null) return computeProvided(overlayFile)
        val fid = base.findFileId(path)
        if (fid < 0) return null
        if (path !in affectedBasePathsForProvided) {
            val fromBase = base.provided(path) ?: return null
            if (fromBase.keys.none { it in maskedPaths }) return fromBase
        }
        return computeProvided(base.materializeFile(fid))
    }

    private fun computeProvided(file: SemanticFile): Map<String, Map<String, String>> {
        val found = LinkedHashMap<String, LinkedHashMap<String, String>>()
        file.references.forEach { reference ->
            reference.targets.forEach { target ->
                val declaration = declarations[declaring(target)]?.takeIf { it.path != file.path } ?: return@forEach
                val name = if (declaration.parent == null) declaration.name else qualified(declaration.address)
                found.getOrPut(declaration.path) { LinkedHashMap() }.putIfAbsent(name, declaration.kind)
            }
        }
        return found
    }

    override fun qualified(address: String): String {
        val names = generateSequence(declarations[address]) { declaration -> declaration.parent?.let(declarations::get) }.map { it.name }.toList()
        if (names.isNotEmpty()) return names.asReversed().joinToString(".")
        return formatFallbackQualified(address)
    }
}

