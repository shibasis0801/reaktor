package dev.shibasis.reaktor.auth

import dev.shibasis.reaktor.auth.fga.Sha256Digest
import dev.shibasis.reaktor.auth.kernel.ActorClaim
import dev.shibasis.reaktor.auth.kernel.Capability
import dev.shibasis.reaktor.auth.kernel.CredentialCeiling
import dev.shibasis.reaktor.auth.kernel.PrincipalKind
import dev.shibasis.reaktor.auth.kernel.ResourceMatcher
import dev.shibasis.reaktor.auth.kernel.ResourceRef

enum class AuthKernelBackend { Auto, NativeCpp, PureKotlin }

object AuthSpec {
    const val ABI_VERSION: Int = 1
    const val FINGERPRINT: Long = 0x6a6acd0c576c3f7dL
    const val OK: Int = 0
    const val ERR_BUFFER_TOO_SMALL: Int = 4
    const val MAX_DELEGATION_DEPTH: Int = ActorClaim.MAX_DELEGATION_DEPTH
    const val DEFAULT_FGA_MAX_DEPTH: Int = 25
    const val MAX_FGA_DEPTH: Int = 256
    const val SHA256_BYTES: Int = 32
}

enum class DelegationDenyCode(val wireCode: Int) {
    NONE(0),
    UNAUTHENTICATED(1),
    PRINCIPAL_KIND_DENIED(2),
    TENANT_MISMATCH(3),
    RESOURCE_MISMATCH(4),
    CAPABILITY_MISSING(5),
    CEILING_EXCEEDED(6),
    DELEGATION_DEPTH_EXCEEDED(7),
    MAY_ACT_DENIED(8),
    AUDIENCE_MISMATCH(9),
    EXPIRY_EXCEEDED(10);

    companion object {
        fun fromWireCode(code: Int): DelegationDenyCode =
            entries.firstOrNull { it.wireCode == code } ?: PRINCIPAL_KIND_DENIED
    }
}

data class DelegationPolicyCheck(
    val priorDepth: Int,
    val subjectKindOrdinal: Int,
    val actorKindOrdinal: Int,
    val hasMayAct: Boolean,
    val mayActAllowed: Boolean,
    val mayActMaxDepth: Int,
    val audienceMatched: Boolean,
    val parentExpMs: Long,
    val nowMs: Long,
    val requestedTtlMs: Long,
)

data class DelegationPolicyResult(
    val allowed: Boolean,
    val denyCode: DelegationDenyCode,
    val nextDepth: Int,
    val effectiveExpMs: Long,
)

enum class FgaSubjectKind(val wireCode: Int) {
    OBJECT(0),
    WILDCARD(1),
    USERSET(2),
}

enum class FgaRewriteKind(val wireCode: Int) {
    DIRECT(0),
    COMPUTED(1),
    FROM(2),
    UNION(3),
    INTERSECTION(4),
    EXCLUSION(5),
}

enum class FgaVerdict(val wireCode: Int) {
    DENIED(0),
    ALLOWED(1),
    CYCLE(2),
    DEPTH_EXCEEDED(3),
    UNDEFINED(4);

    companion object {
        fun fromWireCode(code: Int): FgaVerdict = entries.firstOrNull { it.wireCode == code } ?: DENIED
    }
}

data class FgaEvalRule(
    val relation: Int,
    val kind: FgaRewriteKind,
    val argA: Int = 0,
    val argB: Int = 0,
)

data class FgaEvalTuple(
    val targetObj: Int,
    val relation: Int,
    val subjectKind: FgaSubjectKind,
    val subjectObj: Int,
    val subjectType: Int = 0,
    val subjectRelation: Int = 0,
)

data class FgaEvalQuery(
    val targetObj: Int,
    val relation: Int,
    val subjectObj: Int,
    val subjectType: Int = 0,
    val maxDepth: Int = AuthSpec.DEFAULT_FGA_MAX_DEPTH,
)

data class ResourceMatchQuery(
    val boundResources: List<ResourceRef>,
    val capabilities: List<String>,
    val contextAppId: String? = null,
    val contextTenantId: String? = null,
    val contextId: String? = null,
    val required: ResourceRef,
)

interface AuthPolicyEngine {
    val backend: AuthKernelBackend

    fun capabilityCovers(held: String, required: String): Boolean

    fun capabilityMeet(left: String, right: String): String?

    fun ceilingCovers(scopes: Set<String>, permission: String): Boolean

    fun ceilingNarrow(left: Set<String>, right: Set<String>): Set<String>

    fun resourceMatches(query: ResourceMatchQuery): Boolean

    fun checkDelegation(request: DelegationPolicyCheck): DelegationPolicyResult

    fun checkFga(rules: List<FgaEvalRule>, tuples: List<FgaEvalTuple>, query: FgaEvalQuery): FgaVerdict

    fun policyDigest(canonical: ByteArray): ByteArray

    companion object {
        private val native by lazy(::nativeAuthEngine)

        fun select(backend: AuthKernelBackend = AuthKernelBackend.Auto): AuthPolicyEngine = when (backend) {
            AuthKernelBackend.Auto -> native ?: PureAuthEngine

            AuthKernelBackend.NativeCpp ->
                checkNotNull(native) { "A compatible libreaktor_auth native library is unavailable" }

            AuthKernelBackend.PureKotlin -> PureAuthEngine
        }
    }
}

object PureAuthEngine : AuthPolicyEngine {
    override val backend: AuthKernelBackend = AuthKernelBackend.PureKotlin

    override fun capabilityCovers(held: String, required: String): Boolean {
        val left = Capability.parse(held) ?: return false
        val right = Capability.parse(required) ?: return false
        return left.covers(right)
    }

    override fun capabilityMeet(left: String, right: String): String? {
        val parsedLeft = Capability.parse(left) ?: return null
        val parsedRight = Capability.parse(right) ?: return null
        return parsedLeft.meet(parsedRight)?.toString()
    }

    override fun ceilingCovers(scopes: Set<String>, permission: String): Boolean =
        CredentialCeiling(scopes = scopes).coversScope(permission)

    override fun ceilingNarrow(left: Set<String>, right: Set<String>): Set<String> =
        CredentialCeiling(scopes = left).intersectScopes(right)

    override fun resourceMatches(query: ResourceMatchQuery): Boolean = ResourceMatcher.matches(query)

    override fun checkDelegation(request: DelegationPolicyCheck): DelegationPolicyResult {
        val kindCount = PrincipalKind.entries.size
        if (request.subjectKindOrdinal !in 0 until kindCount || request.actorKindOrdinal !in 0 until kindCount) {
            return deniedDelegation(DelegationDenyCode.PRINCIPAL_KIND_DENIED)
        }
        if (!request.audienceMatched) return deniedDelegation(DelegationDenyCode.AUDIENCE_MISMATCH)
        if (request.priorDepth < 0 || request.priorDepth >= AuthSpec.MAX_DELEGATION_DEPTH) {
            return deniedDelegation(DelegationDenyCode.DELEGATION_DEPTH_EXCEEDED)
        }
        val nextDepth = request.priorDepth + 1
        mayActDenial(request, nextDepth)?.let { return deniedDelegation(it) }
        val effectiveExp = computeEffectiveExpiry(request)
            ?: return deniedDelegation(DelegationDenyCode.EXPIRY_EXCEEDED)
        return DelegationPolicyResult(true, DelegationDenyCode.NONE, nextDepth, effectiveExp)
    }

    override fun checkFga(rules: List<FgaEvalRule>, tuples: List<FgaEvalTuple>, query: FgaEvalQuery): FgaVerdict =
        FgaEvaluator(rules, tuples, query).evaluate()

    override fun policyDigest(canonical: ByteArray): ByteArray = Sha256Digest.digest(canonical)

    private fun mayActDenial(request: DelegationPolicyCheck, nextDepth: Int): DelegationDenyCode? {
        if (!request.hasMayAct) return null
        if (request.mayActMaxDepth < 0) return DelegationDenyCode.MAY_ACT_DENIED
        if (request.mayActMaxDepth > 0 && nextDepth > request.mayActMaxDepth) {
            return DelegationDenyCode.DELEGATION_DEPTH_EXCEEDED
        }
        return if (!request.mayActAllowed) DelegationDenyCode.MAY_ACT_DENIED else null
    }

    private fun computeEffectiveExpiry(request: DelegationPolicyCheck): Long? {
        if (request.requestedTtlMs <= 0L || request.parentExpMs <= request.nowMs) return null
        val ttl = request.requestedTtlMs
        val desired = if (request.nowMs > Long.MAX_VALUE - ttl) Long.MAX_VALUE else request.nowMs + ttl
        return minOf(desired, request.parentExpMs)
    }

    private fun deniedDelegation(code: DelegationDenyCode): DelegationPolicyResult =
        DelegationPolicyResult(false, code, 0, 0L)
}

internal expect fun nativeAuthEngine(): AuthPolicyEngine?
