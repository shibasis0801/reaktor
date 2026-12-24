package dev.shibasis.reaktor.work.graph.spine

import dev.shibasis.reaktor.work.graph.Clause
import dev.shibasis.reaktor.work.graph.Independence
import dev.shibasis.reaktor.work.graph.Truth
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path

internal class NativeV3Spine(symbols: SymbolLookup) : V3Spine {
    override val backend: V3KernelBackend = V3KernelBackend.NativeCpp

    private val abiVersionFn = symbols.bind("rv3_abi_version", JAVA_INT)
    private val specFingerprintFn = symbols.bind("rv3_spec_fingerprint", JAVA_LONG)
    private val validateHoldFn = symbols.bind("rv3_validate_hold", JAVA_INT, JAVA_LONG, JAVA_LONG, JAVA_LONG, ADDRESS)
    private val sweepFn = symbols.bind(
        "rv3_sweep_peak_load",
        JAVA_INT,
        ADDRESS,
        JAVA_LONG,
        JAVA_LONG,
        JAVA_LONG,
        JAVA_LONG,
        ADDRESS,
        ADDRESS,
    )
    private val rankFn = symbols.bind(
        "rv3_attestation_rank",
        JAVA_INT,
        ADDRESS,
        JAVA_LONG,
        JAVA_INT,
        JAVA_INT,
        ADDRESS,
    )
    private val grantFn = symbols.bind("rv3_grant_attenuate", JAVA_INT, ADDRESS, ADDRESS)
    private val liveFn = symbols.bind(
        "rv3_grant_chain_live", JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_LONG, ADDRESS,
    )
    private val cycleFn = symbols.bind("rv3_scope_cycle_check", JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS)
    private val withinFn = symbols.bind("rv3_scope_within", JAVA_INT, ADDRESS, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS)
    private val snapCreateFn = symbols.bind(
        "rv3_snapshot_create",
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        ADDRESS,
        JAVA_LONG,
        JAVA_LONG,
    )
    private val snapReleaseFn = symbols.bindVoid("rv3_snapshot_release", JAVA_LONG)
    private val snapRevisionFn = symbols.bind("rv3_snapshot_revision", JAVA_LONG, JAVA_LONG)
    private val snapAdmitFn = symbols.bind("rv3_snapshot_admit", JAVA_INT, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS)

    init {
        require(abiVersionFn.invokeExact() as Int == V3Spec.ABI_VERSION) { "rv3 ABI version mismatch" }
        require(specFingerprintFn.invokeExact() as Long == V3Spec.FINGERPRINT) { "rv3 spec fingerprint mismatch" }
    }

    override fun validateHold(amount: Long, from: Long, until: Long): Boolean = Arena.ofConfined().use { arena ->
        val out = arena.allocate(JAVA_INT)
        val status = validateHoldFn.invokeExact(amount, from, until, out) as Int
        check(status == V3Spec.OK) { "rv3_validate_hold failed ($status)" }
        out.get(JAVA_INT, 0L) == 1
    }

    override fun sweepPeakLoad(holds: List<IntervalHold>, from: Long, until: Long, capacity: Long): SweepOutcome =
        Arena.ofConfined().use { arena ->
            require(capacity >= 0L) { "Resource capacity must be non-negative" }
            val seg = allocateHolds(arena, holds)
            val peakOut = arena.allocate(JAVA_LONG)
            val exceededOut = arena.allocate(JAVA_INT)
            val status = sweepFn.invokeExact(
                seg, holds.size.toLong(), from, until, capacity, peakOut, exceededOut,
            ) as Int
            check(status == V3Spec.OK) { "rv3_sweep_peak_load failed ($status)" }
            SweepOutcome(peakOut.get(JAVA_LONG, 0L), exceededOut.get(JAVA_INT, 0L) == 1)
        }

    override fun rankAttestations(
        candidates: List<AttestationCandidate>,
        minIndependence: Independence,
        requireFresh: Boolean,
    ): AttestationRankOutcome = Arena.ofConfined().use { arena ->
        val seg = allocateCandidates(arena, candidates)
        val out = arena.allocate(16L, 4L)
        val status = rankFn.invokeExact(
            seg, candidates.size.toLong(), minIndependence.ordinal, if (requireFresh) 1 else 0, out,
        ) as Int
        check(status == V3Spec.OK) { "rv3_attestation_rank failed ($status)" }
        AttestationRankOutcome(
            found = out.get(JAVA_INT, 12L) == 1,
            verdict = Truth.entries[out.get(JAVA_INT, 0L)],
            effectiveIndependence = Independence.entries[out.get(JAVA_INT, 4L)],
            winningSlot = out.get(JAVA_INT, 8L),
        )
    }

    override fun checkGrantAttenuation(request: GrantAttenuationRequest): GrantAttenuationOutcome =
        Arena.ofConfined().use { arena ->
            val req = arena.allocate(80L, 8L)
            req.set(JAVA_INT, 0L, request.parentRightsMask)
            req.set(JAVA_INT, 4L, request.childRightsMask)
            req.set(JAVA_INT, 8L, if (request.parentLive) 1 else 0)
            req.set(JAVA_INT, 12L, if (request.scopeWithin) 1 else 0)
            req.set(JAVA_INT, 16L, if (request.parentRuleIsAuthority) 1 else 0)
            req.set(JAVA_INT, 20L, if (request.rulesEqual) 1 else 0)
            req.set(JAVA_LONG, 24L, request.parentExpiry)
            req.set(JAVA_LONG, 32L, request.childExpiry)
            req.set(JAVA_LONG, 40L, request.parentBudget)
            req.set(JAVA_LONG, 48L, request.parentSpent)
            req.set(JAVA_LONG, 56L, request.liveChildrenBudgetSum)
            req.set(JAVA_LONG, 64L, request.deadChildrenSpendSum)
            req.set(JAVA_LONG, 72L, request.childRequestedBudget)

            val res = arena.allocate(16L, 8L)
            val status = grantFn.invokeExact(req, res) as Int
            check(status == V3Spec.OK) { "rv3_grant_attenuate failed ($status)" }
            GrantAttenuationOutcome(
                allowed = res.get(JAVA_INT, 0L) == 1,
                reason = GrantAttenuationReason.fromWireCode(res.get(JAVA_INT, 4L)),
                remainingBudget = res.get(JAVA_LONG, 8L),
            )
        }

    override fun hasScopeCycle(nodes: List<ScopeNode>): Boolean = Arena.ofConfined().use { arena ->
        val seg = allocateScopes(arena, nodes)
        val out = arena.allocate(JAVA_INT)
        val status = cycleFn.invokeExact(seg, nodes.size.toLong(), out) as Int
        check(status == V3Spec.OK) { "rv3_scope_cycle_check failed ($status)" }
        out.get(JAVA_INT, 0L) == 1
    }

    override fun grantChainLive(links: List<GrantLink>, headId: Int, now: Long): Boolean =
        Arena.ofConfined().use { arena ->
            val seg = allocateGrantLinks(arena, links)
            val out = arena.allocate(JAVA_INT)
            val status = liveFn.invokeExact(seg, links.size.toLong(), headId, now, out) as Int
            check(status == V3Spec.OK) { "rv3_grant_chain_live failed ($status)" }
            out.get(JAVA_INT, 0L) != 0
        }

    override fun scopeWithin(nodes: List<ScopeNode>, scopeId: Int, ancestorId: Int): Boolean =
        Arena.ofConfined().use { arena ->
            val seg = allocateScopes(arena, nodes)
            val out = arena.allocate(JAVA_INT)
            val status = withinFn.invokeExact(seg, nodes.size.toLong(), scopeId, ancestorId, out) as Int
            check(status == V3Spec.OK) { "rv3_scope_within failed ($status)" }
            out.get(JAVA_INT, 0L) == 1
        }

    override fun admitSnapshot(base: SnapshotState, proposal: AdmitProposal): AdmitOutcome =
        Arena.ofConfined().use { arena ->
            val baseHandle = snapCreateFn.invokeExact(
                allocateScopes(arena, base.scopes),
                base.scopes.size.toLong(),
                allocateResources(arena, base.resources),
                base.resources.size.toLong(),
                allocateSnapshotHolds(arena, base.holds),
                base.holds.size.toLong(),
                base.revision,
            ) as Long
            check(baseHandle != 0L) { "rv3_snapshot_create failed" }
            var nextHandle = 0L
            try {
                val req = allocateAdmitRequest(arena, proposal)
                val outNext = arena.allocate(JAVA_LONG)
                val outClause = arena.allocate(JAVA_INT)
                val status = snapAdmitFn.invokeExact(baseHandle, req, outNext, outClause) as Int
                nextHandle = outNext.get(JAVA_LONG, 0L)
                val nextRev = if (nextHandle != 0L) {
                    snapRevisionFn.invokeExact(nextHandle) as Long
                } else {
                    0L
                }
                AdmitOutcome(status, Clause.entries[outClause.get(JAVA_INT, 0L)], nextRev)
            } finally {
                if (nextHandle != 0L) snapReleaseFn.invokeExact(nextHandle)
                snapReleaseFn.invokeExact(baseHandle)
            }
        }

    private fun allocateAdmitRequest(arena: Arena, proposal: AdmitProposal): MemorySegment {
        val req = arena.allocate(64L, 8L)
        req.set(JAVA_LONG, 0L, proposal.now)
        req.set(ADDRESS, 8L, allocateScopes(arena, proposal.scopeWrites))
        req.set(JAVA_LONG, 16L, proposal.scopeWrites.size.toLong())
        req.set(ADDRESS, 24L, allocateResources(arena, proposal.resourceWrites))
        req.set(JAVA_LONG, 32L, proposal.resourceWrites.size.toLong())
        req.set(ADDRESS, 40L, allocateSnapshotHolds(arena, proposal.holdWrites))
        req.set(JAVA_LONG, 48L, proposal.holdWrites.size.toLong())
        req.set(JAVA_INT, 56L, proposal.laws.failedMask())
        return req
    }

    private fun allocateHolds(arena: Arena, holds: List<IntervalHold>): MemorySegment {
        if (holds.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(24L * holds.size.toLong(), 8L)
        holds.forEachIndexed { idx, h ->
            val base = idx.toLong() * 24L
            seg.set(JAVA_LONG, base, h.amount)
            seg.set(JAVA_LONG, base + 8L, h.from)
            seg.set(JAVA_LONG, base + 16L, h.until)
        }
        return seg
    }

    private fun allocateCandidates(arena: Arena, items: List<AttestationCandidate>): MemorySegment {
        if (items.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(40L * items.size.toLong(), 8L)
        items.forEachIndexed { idx, c ->
            val base = idx.toLong() * 40L
            seg.set(JAVA_INT, base, c.slot)
            seg.set(JAVA_INT, base + 4L, c.storedIndependence.ordinal)
            seg.set(JAVA_INT, base + 8L, c.reDerivedIndependence.ordinal)
            seg.set(JAVA_INT, base + 12L, c.verdict.ordinal)
            seg.set(JAVA_INT, base + 16L, if (c.withdrawn) 1 else 0)
            seg.set(JAVA_INT, base + 20L, if (c.stale) 1 else 0)
            seg.set(JAVA_INT, base + 24L, if (c.verifierEligible) 1 else 0)
            seg.set(JAVA_LONG, base + 32L, c.atRevision)
        }
        return seg
    }

    private fun allocateScopes(arena: Arena, scopes: List<ScopeNode>): MemorySegment {
        if (scopes.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(16L * scopes.size.toLong(), 8L)
        scopes.forEachIndexed { idx, node ->
            val base = idx.toLong() * 16L
            seg.set(JAVA_INT, base, node.id)
            seg.set(JAVA_LONG, base + 8L, node.parentId?.toLong() ?: Long.MIN_VALUE)
        }
        return seg
    }

    private fun allocateGrantLinks(arena: Arena, links: List<GrantLink>): MemorySegment {
        if (links.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(24L * links.size, 8L)
        links.forEachIndexed { index, link ->
            val base = index.toLong() * 24L
            val flags = (if (link.revoked) 1 else 0) or (if (link.conditionHolds) 0 else 2)
            seg.set(JAVA_INT, base, link.id)
            seg.set(JAVA_INT, base + 4L, flags)
            seg.set(JAVA_LONG, base + 8L, link.parentId?.toLong() ?: Long.MIN_VALUE)
            seg.set(JAVA_LONG, base + 16L, link.expiry)
        }
        return seg
    }

    private fun allocateResources(arena: Arena, resources: List<ResourceCapacity>): MemorySegment {
        if (resources.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(16L * resources.size.toLong(), 8L)
        resources.forEachIndexed { idx, res ->
            val base = idx.toLong() * 16L
            seg.set(JAVA_INT, base, res.id)
            seg.set(JAVA_LONG, base + 8L, res.capacity)
        }
        return seg
    }

    private fun allocateSnapshotHolds(arena: Arena, holds: List<SnapshotHold>): MemorySegment {
        if (holds.isEmpty()) return MemorySegment.NULL
        val seg = arena.allocate(32L * holds.size.toLong(), 8L)
        holds.forEachIndexed { idx, h ->
            val base = idx.toLong() * 32L
            seg.set(JAVA_INT, base, h.resourceId)
            seg.set(JAVA_INT, base + 4L, h.commitmentState.ordinal)
            seg.set(JAVA_LONG, base + 8L, h.amount)
            seg.set(JAVA_LONG, base + 16L, h.from)
            seg.set(JAVA_LONG, base + 24L, h.until)
        }
        return seg
    }

    companion object {
        fun load(explicitPath: Path? = null): V3Spine {
            require(ADDRESS.byteSize() == 8L) { "libreaktor_v3 requires a 64-bit JVM" }
            val resolved = explicitPath ?: resolveLibraryPath()
            val symbols = if (resolved == null) {
                System.loadLibrary("reaktor_v3")
                SymbolLookup.loaderLookup()
            } else {
                SymbolLookup.libraryLookup(resolved, Arena.global())
            }
            return NativeV3Spine(symbols)
        }

        private fun resolveLibraryPath(): Path? {
            val prop = System.getProperty("reaktor.v3.library")?.takeIf(String::isNotBlank)
                ?: System.getenv("REAKTOR_V3_LIBRARY")?.takeIf(String::isNotBlank)
            if (prop != null) return Path.of(prop)
            val ext = if (System.getProperty("os.name").orEmpty().lowercase().contains("mac")) "dylib" else "so"
            val local = Path.of("build/native/libreaktor_v3.$ext")
            return local.takeIf(Files::isRegularFile)
        }

        private fun SymbolLookup.bind(name: String, result: MemoryLayout, vararg params: MemoryLayout) =
            Linker.nativeLinker().downcallHandle(symbol(name), FunctionDescriptor.of(result, *params))

        private fun SymbolLookup.bindVoid(name: String, vararg params: MemoryLayout) =
            Linker.nativeLinker().downcallHandle(symbol(name), FunctionDescriptor.ofVoid(*params))

        private fun SymbolLookup.symbol(name: String): MemorySegment =
            find(name).orElseThrow { IllegalArgumentException("libreaktor_v3 is missing $name") }
    }
}
