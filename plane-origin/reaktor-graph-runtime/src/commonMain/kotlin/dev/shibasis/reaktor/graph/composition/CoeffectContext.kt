package dev.shibasis.reaktor.graph.composition

import kotlin.jvm.JvmInline

/**
 * Structurally fingerprinted coeffect key pairing a logical contract identity with its
 * interception metadata monoid `(emptyMeta, mergeMeta)`.
 *
 * Including [fingerprint] resolves Cordis's nominal-linking drift problem: two independently
 * compiled modules claiming the same [name] with incompatible contract fingerprints never link.
 */
data class CoeffectKey<V : Any, M : Any>(
    val name: String,
    val fingerprint: String,
    val emptyMeta: M,
    val mergeMeta: (componentMeta: M, contextMeta: M) -> M,
) {
    companion object {
        fun <V : Any> simple(
            name: String,
            fingerprint: String = name,
        ): CoeffectKey<V, Unit> = CoeffectKey(
            name = name,
            fingerprint = fingerprint,
            emptyMeta = Unit,
            mergeMeta = { _, _ -> },
        )
    }
}

/**
 * Identifies an isolation realm in which a coeffect key resolves to an independent binding.
 */
@JvmInline
value class RealmId(val id: String)

/**
 * Immutable derived isolation table mapping coeffect keys to realms plus Cordis Algorithm 7
 * delimiter tags used for exact incremental reassignment notifications.
 */
data class IsolationTable(
    val realms: Map<CoeffectKey<*, *>, RealmId> = emptyMap(),
    val delimiters: Map<CoeffectKey<*, *>, Long> = emptyMap(),
) {
    fun realmOf(key: CoeffectKey<*, *>): RealmId = realms[key] ?: RealmId(key.name)

    fun isolate(key: CoeffectKey<*, *>, realm: RealmId): IsolationTable =
        copy(realms = realms + (key to realm))

    fun withDelimiter(key: CoeffectKey<*, *>, tag: Long): IsolationTable =
        copy(delimiters = delimiters + (key to tag))
}

/**
 * Immutable context-carried interception table holding right-biased metadata overrides.
 *
 * Updating interception metadata never alters dependency satisfaction, so capabilities can
 * be attenuated live with zero fiber reload.
 */
data class InterceptionTable(
    private val entries: Map<CoeffectKey<*, *>, Any> = emptyMap(),
) {
    @Suppress("UNCHECKED_CAST")
    fun <V : Any, M : Any> contextMeta(key: CoeffectKey<V, M>): M =
        (entries[key] as? M) ?: key.emptyMeta

    fun <V : Any, M : Any> intercept(key: CoeffectKey<V, M>, metadata: M): InterceptionTable {
        val merged = if (key in entries) key.mergeMeta(contextMeta(key), metadata) else metadata
        return InterceptionTable(entries + (key to merged))
    }

    fun <V : Any, M : Any> effectiveMeta(
        key: CoeffectKey<V, M>,
        componentMeta: M = key.emptyMeta,
    ): M = key.mergeMeta(componentMeta, contextMeta(key))
}

/**
 * Published provider entry bound under a `(key, realm)` slot.
 */
data class ProviderBinding<V : Any, M : Any>(
    val key: CoeffectKey<V, M>,
    val providerId: String,
    val realm: RealmId,
    val resolve: (M) -> V,
)

/**
 * Frozen snapshot of resolved provider bindings captured at `Activating` entry (`ω_n`) and
 * retained through `Deactivating` so consumers can use dependencies during teardown.
 */
class CommittedView(
    private val bindings: Map<CoeffectKey<*, *>, ProviderBinding<*, *>>,
) {
    val providerIdsByKey: Map<CoeffectKey<*, *>, String>
        get() = bindings.mapValues { (_, binding) -> binding.providerId }

    fun resolvesTo(providerId: String): Boolean =
        bindings.values.any { it.providerId == providerId }

    fun resolvesKeyInRealm(key: CoeffectKey<*, *>, realm: RealmId): Boolean {
        val binding = bindings[key] ?: return false
        return binding.realm == realm
    }

    @Suppress("UNCHECKED_CAST")
    fun <V : Any, M : Any> bindingFor(key: CoeffectKey<V, M>): ProviderBinding<V, M>? =
        bindings[key] as? ProviderBinding<V, M>

    companion object {
        val Empty = CommittedView(emptyMap())
    }
}
