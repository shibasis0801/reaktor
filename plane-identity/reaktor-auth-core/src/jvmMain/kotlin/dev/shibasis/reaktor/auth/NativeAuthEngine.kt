package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.kernel.ResourceRef
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path

internal class NativeAuthEngine(symbols: SymbolLookup) : AuthPolicyEngine {
    override val backend: AuthKernelBackend = AuthKernelBackend.NativeCpp

    private val abiVersionFn = symbols.bind("rauth_abi_version", JAVA_INT)
    private val specFingerprintFn = symbols.bind("rauth_spec_fingerprint", JAVA_LONG)
    private val policyDigestFn = symbols.bind("rauth_policy_digest", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS)
    private val capCoversFn = symbols.bind("rauth_capability_covers", JAVA_INT, ADDRESS, ADDRESS, ADDRESS)
    private val capMeetFn =
        symbols.bind("rauth_capability_meet", JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)
    private val ceilCoversFn = symbols.bind("rauth_ceiling_covers", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)
    private val ceilNarrowFn = symbols.bind(
        "rauth_ceiling_narrow",
        JAVA_INT,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
    )
    private val resMatchesFn = symbols.bind(
        "rauth_resource_matches",
        JAVA_INT,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        ADDRESS,
        ADDRESS,
        ADDRESS,
        ADDRESS,
    )
    private val checkDelegFn = symbols.bind("rauth_check_delegation", JAVA_INT, ADDRESS, ADDRESS)
    private val checkFgaFn = symbols.bind(
        "rauth_fga_check",
        JAVA_INT,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        JAVA_INT,
        JAVA_INT,
        JAVA_INT,
        JAVA_INT,
        JAVA_INT,
        ADDRESS,
    )

    init {
        require(abiVersionFn.invokeExact() as Int == AuthSpec.ABI_VERSION) { "rauth ABI version mismatch" }
        require(specFingerprintFn.invokeExact() as Long == AuthSpec.FINGERPRINT) { "rauth spec fingerprint mismatch" }
    }

    override fun capabilityCovers(held: String, required: String): Boolean {
        if (!held.fitsCString() || !required.fitsCString()) return PureAuthEngine.capabilityCovers(held, required)
        return Arena.ofConfined().use { arena ->
            val out = arena.allocate(JAVA_INT)
            val status = capCoversFn.invokeExact(arena.allocateFrom(held), arena.allocateFrom(required), out) as Int
            check(status == AuthSpec.OK) { "rauth_capability_covers failed ($status)" }
            out.get(JAVA_INT, 0) == 1
        }
    }

    override fun capabilityMeet(left: String, right: String): String? {
        if (!left.fitsCString() || !right.fitsCString()) return PureAuthEngine.capabilityMeet(left, right)
        return Arena.ofConfined().use { arena -> meet(arena, left, right) }
    }

    private fun meet(arena: Arena, left: String, right: String): String? {
        val leftSeg = arena.allocateFrom(left)
        val rightSeg = arena.allocateFrom(right)
        val lenOut = arena.allocate(JAVA_LONG)
        val hasOut = arena.allocate(JAVA_INT)
        var cap = 256L
        var buf = arena.allocate(cap)
        var status = capMeetFn.invokeExact(leftSeg, rightSeg, buf, cap, lenOut, hasOut) as Int
        if (status == AuthSpec.ERR_BUFFER_TOO_SMALL) {
            cap = lenOut.get(JAVA_LONG, 0) + 1L
            buf = arena.allocate(cap)
            status = capMeetFn.invokeExact(leftSeg, rightSeg, buf, cap, lenOut, hasOut) as Int
        }
        check(status == AuthSpec.OK) { "rauth_capability_meet failed ($status)" }
        return if (hasOut.get(JAVA_INT, 0) == 0) null else buf.getString(0)
    }

    override fun ceilingCovers(scopes: Set<String>, permission: String): Boolean {
        if (!permission.fitsCString() || !scopes.all(String::fitsCString)) {
            return PureAuthEngine.ceilingCovers(scopes, permission)
        }
        return Arena.ofConfined().use { arena ->
            val scopeArray = allocateStringArray(arena, scopes.toList())
            val out = arena.allocate(JAVA_INT)
            val status = ceilCoversFn.invokeExact(
                scopeArray,
                scopes.size.toLong(),
                arena.allocateFrom(permission),
                out,
            ) as Int
            check(status == AuthSpec.OK) { "rauth_ceiling_covers failed ($status)" }
            out.get(JAVA_INT, 0) == 1
        }
    }

    override fun ceilingNarrow(left: Set<String>, right: Set<String>): Set<String> {
        if (!left.all(String::fitsCString) || !right.all(String::fitsCString)) {
            return PureAuthEngine.ceilingNarrow(left, right)
        }
        return Arena.ofConfined().use { arena -> narrow(arena, left, right) }
    }

    private fun narrow(arena: Arena, left: Set<String>, right: Set<String>): Set<String> {
        val leftArr = allocateStringArray(arena, left.toList())
        val rightArr = allocateStringArray(arena, right.toList())
        val lenOut = arena.allocate(JAVA_LONG)
        var cap = 1024L
        var buf = arena.allocate(cap)
        var status = ceilNarrowFn.invokeExact(
            leftArr, left.size.toLong(), rightArr, right.size.toLong(), buf, cap, lenOut,
        ) as Int
        if (status == AuthSpec.ERR_BUFFER_TOO_SMALL) {
            cap = lenOut.get(JAVA_LONG, 0)
            buf = arena.allocate(cap)
            status = ceilNarrowFn.invokeExact(
                leftArr, left.size.toLong(), rightArr, right.size.toLong(), buf, cap, lenOut,
            ) as Int
        }
        check(status == AuthSpec.OK) { "rauth_ceiling_narrow failed ($status)" }
        return decodeScopes(buf.asSlice(0, lenOut.get(JAVA_LONG, 0)).toArray(JAVA_BYTE))
    }

    override fun resourceMatches(query: ResourceMatchQuery): Boolean {
        if (!query.fitsCString()) return PureAuthEngine.resourceMatches(query)
        return Arena.ofConfined().use { arena -> resourceMatches(arena, query) }
    }

    private fun resourceMatches(arena: Arena, query: ResourceMatchQuery): Boolean {
        val boundSeg = allocateResourceArray(arena, query.boundResources)
        val capArr = allocateStringArray(arena, query.capabilities)
        val reqSeg = allocateResourceArray(arena, listOf(query.required))
        val out = arena.allocate(JAVA_INT)
        val status = resMatchesFn.invokeExact(
            boundSeg,
            query.boundResources.size.toLong(),
            capArr,
            query.capabilities.size.toLong(),
            arena.nullableString(query.contextAppId),
            arena.nullableString(query.contextTenantId),
            arena.nullableString(query.contextId),
            reqSeg,
            out,
        ) as Int
        check(status == AuthSpec.OK) { "rauth_resource_matches failed ($status)" }
        return out.get(JAVA_INT, 0) == 1
    }

    override fun checkDelegation(request: DelegationPolicyCheck): DelegationPolicyResult =
        Arena.ofConfined().use { arena ->
            val req = arena.allocate(56L, 8L)
            req.set(JAVA_INT, 0L, request.priorDepth)
            req.set(JAVA_INT, 4L, request.subjectKindOrdinal)
            req.set(JAVA_INT, 8L, request.actorKindOrdinal)
            req.set(JAVA_INT, 12L, if (request.hasMayAct) 1 else 0)
            req.set(JAVA_INT, 16L, if (request.mayActAllowed) 1 else 0)
            req.set(JAVA_INT, 20L, request.mayActMaxDepth)
            req.set(JAVA_INT, 24L, if (request.audienceMatched) 1 else 0)
            req.set(JAVA_LONG, 32L, request.parentExpMs)
            req.set(JAVA_LONG, 40L, request.nowMs)
            req.set(JAVA_LONG, 48L, request.requestedTtlMs)

            val res = arena.allocate(24L, 8L)
            val status = checkDelegFn.invokeExact(req, res) as Int
            check(status == AuthSpec.OK) { "rauth_check_delegation failed ($status)" }
            DelegationPolicyResult(
                allowed = res.get(JAVA_INT, 0L) == 1,
                denyCode = DelegationDenyCode.fromWireCode(res.get(JAVA_INT, 4L)),
                nextDepth = res.get(JAVA_INT, 8L),
                effectiveExpMs = res.get(JAVA_LONG, 16L),
            )
        }

    override fun checkFga(
        rules: List<FgaEvalRule>,
        tuples: List<FgaEvalTuple>,
        query: FgaEvalQuery,
    ): FgaVerdict = Arena.ofConfined().use { arena ->
        val rulesSeg = allocateFgaRules(arena, rules)
        val tuplesSeg = allocateFgaTuples(arena, tuples)
        val out = arena.allocate(JAVA_INT)
        val status = checkFgaFn.invokeExact(
            rulesSeg,
            rules.size.toLong(),
            tuplesSeg,
            tuples.size.toLong(),
            query.targetObj,
            query.relation,
            query.subjectObj,
            query.subjectType,
            query.maxDepth,
            out,
        ) as Int
        check(status == AuthSpec.OK) { "rauth_fga_check failed ($status)" }
        FgaVerdict.fromWireCode(out.get(JAVA_INT, 0L))
    }

    override fun policyDigest(canonical: ByteArray): ByteArray = Arena.ofConfined().use { arena ->
        val input = if (canonical.isEmpty()) MemorySegment.NULL else arena.allocateFrom(JAVA_BYTE, *canonical)
        val output = arena.allocate(JAVA_BYTE, AuthSpec.SHA256_BYTES.toLong())
        val status = policyDigestFn.invokeExact(input, canonical.size.toLong(), output) as Int
        check(status == AuthSpec.OK) { "rauth_policy_digest failed ($status)" }
        output.toArray(JAVA_BYTE)
    }

    private fun allocateStringArray(arena: Arena, items: List<String>): MemorySegment {
        if (items.isEmpty()) return MemorySegment.NULL
        val arr = arena.allocate(ADDRESS, items.size.toLong())
        items.forEachIndexed { i, text -> arr.setAtIndex(ADDRESS, i.toLong(), arena.allocateFrom(text)) }
        return arr
    }

    private fun allocateResourceArray(arena: Arena, refs: List<ResourceRef>): MemorySegment {
        if (refs.isEmpty()) return MemorySegment.NULL
        val stride = 40L
        val seg = arena.allocate(stride * refs.size.toLong(), 8L)
        refs.forEachIndexed { idx, ref ->
            val base = idx.toLong() * stride
            seg.set(ADDRESS, base, arena.allocateFrom(ref.type))
            seg.set(ADDRESS, base + 8L, arena.nullableString(ref.id))
            seg.set(ADDRESS, base + 16L, arena.nullableString(ref.appId))
            seg.set(ADDRESS, base + 24L, arena.nullableString(ref.tenantId))
            seg.set(ADDRESS, base + 32L, arena.nullableString(ref.contextId))
        }
        return seg
    }

    private fun allocateFgaRules(arena: Arena, rules: List<FgaEvalRule>): MemorySegment {
        if (rules.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(16L * rules.size.toLong(), 4L)
        rules.forEachIndexed { idx, rule ->
            val base = idx.toLong() * 16L
            seg.set(JAVA_INT, base, rule.relation)
            seg.set(JAVA_INT, base + 4L, rule.kind.wireCode)
            seg.set(JAVA_INT, base + 8L, rule.argA)
            seg.set(JAVA_INT, base + 12L, rule.argB)
        }
        return seg
    }

    private fun allocateFgaTuples(arena: Arena, tuples: List<FgaEvalTuple>): MemorySegment {
        if (tuples.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(24L * tuples.size.toLong(), 4L)
        tuples.forEachIndexed { idx, tuple ->
            val base = idx.toLong() * 24L
            seg.set(JAVA_INT, base, tuple.targetObj)
            seg.set(JAVA_INT, base + 4L, tuple.relation)
            seg.set(JAVA_INT, base + 8L, tuple.subjectKind.wireCode)
            seg.set(JAVA_INT, base + 12L, tuple.subjectObj)
            seg.set(JAVA_INT, base + 16L, tuple.subjectType)
            seg.set(JAVA_INT, base + 20L, tuple.subjectRelation)
        }
        return seg
    }

    private fun Arena.nullableString(value: String?): MemorySegment =
        if (value == null) MemorySegment.NULL else allocateFrom(value)

    companion object {
        fun load(explicitPath: Path? = null): AuthPolicyEngine {
            require(ADDRESS.byteSize() == 8L) { "The auth Panama binding requires a 64-bit ABI" }
            val resolved = explicitPath ?: resolveLibraryPath()
            val symbols = if (resolved == null) {
                System.loadLibrary("reaktor_auth")
                SymbolLookup.loaderLookup()
            } else {
                SymbolLookup.libraryLookup(resolved, Arena.global())
            }
            return NativeAuthEngine(symbols)
        }

        private fun resolveLibraryPath(): Path? {
            val prop = System.getProperty("reaktor.auth.library")?.takeIf(String::isNotBlank)
                ?: System.getenv("REAKTOR_AUTH_LIBRARY")?.takeIf(String::isNotBlank)
            if (prop != null) return Path.of(prop)
            val ext = if (System.getProperty("os.name").orEmpty().lowercase().contains("mac")) "dylib" else "so"
            val local = Path.of("build/native/libreaktor_auth.$ext")
            return local.takeIf(Files::isRegularFile)
        }

        private fun SymbolLookup.bind(name: String, result: MemoryLayout, vararg params: MemoryLayout): MethodHandle {
            val address = requireNotNull(find(name).orElse(null)) { "Missing auth ABI symbol $name" }
            return Linker.nativeLinker().downcallHandle(address, FunctionDescriptor.of(result, *params))
        }
    }
}

private fun String.fitsCString(): Boolean = codePoints().noneMatch { it == 0 || it in 0xd800..0xdfff }

private fun ResourceRef.fitsCString(): Boolean = listOfNotNull(type, id, appId, tenantId, contextId)
    .all(String::fitsCString)

private fun ResourceMatchQuery.fitsCString(): Boolean =
    required.fitsCString() && boundResources.all(ResourceRef::fitsCString) && capabilities.all(String::fitsCString) &&
        listOfNotNull(contextAppId, contextTenantId, contextId).all(String::fitsCString)

private fun decodeScopes(bytes: ByteArray): Set<String> = buildSet {
    var start = 0
    bytes.forEachIndexed { end, byte ->
        if (byte == 0.toByte()) {
            add(bytes.decodeToString(start, end, throwOnInvalidSequence = true))
            start = end + 1
        }
    }
    check(start == bytes.size) { "Unterminated scope from auth ABI" }
}
