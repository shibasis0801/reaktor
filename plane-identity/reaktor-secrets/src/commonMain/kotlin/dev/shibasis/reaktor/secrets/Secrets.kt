package dev.shibasis.reaktor.secrets

import dev.shibasis.reaktor.core.framework.Adapter
import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import kotlinx.serialization.Serializable

@Serializable
enum class SecretProvider(val scheme: String) {
    Gcp("gcp"),
    Keychain("keychain"),
    Keystore("keystore"),
    EnvVault("vault"),
    Memory("memory"),
    ;

    companion object {
        fun fromScheme(scheme: String): SecretProvider? =
            entries.firstOrNull { it.scheme.equals(scheme, ignoreCase = true) }
    }
}

@Serializable
data class SecretRef(
    val projectId: String,
    val secretId: String,
    val version: String = LATEST_VERSION,
    val provider: SecretProvider = SecretProvider.Gcp,
) {
    init {
        projectId.requireSecretPart("namespace")
        secretId.requireSecretPart("secretId")
        version.requireSecretPart("version")
    }

    val namespace: String get() = projectId

    val resourceName: String
        get() = "projects/$projectId/secrets/$secretId/versions/$version"

    val secretName: String
        get() = "projects/$projectId/secrets/$secretId"

    val uri: String
        get() = "${provider.scheme}://$projectId/$secretId@$version"

    fun version(version: String): SecretRef = copy(version = version)

    companion object {
        const val LATEST_VERSION = "latest"

        fun of(
            provider: SecretProvider,
            namespace: String,
            secretId: String,
            version: String = LATEST_VERSION,
        ): SecretRef = SecretRef(
            projectId = namespace,
            secretId = secretId,
            version = version,
            provider = provider,
        )

        fun gcp(
            projectId: String,
            secretId: String,
            version: String = LATEST_VERSION,
        ): SecretRef = of(SecretProvider.Gcp, projectId, secretId, version)

        fun keychain(
            service: String,
            account: String,
            version: String = LATEST_VERSION,
        ): SecretRef = of(SecretProvider.Keychain, service, account, version)

        fun keystore(
            namespace: String,
            alias: String,
            version: String = LATEST_VERSION,
        ): SecretRef = of(SecretProvider.Keystore, namespace, alias, version)

        fun vault(
            vaultId: String,
            secretId: String,
            version: String = LATEST_VERSION,
        ): SecretRef = of(SecretProvider.EnvVault, vaultId, secretId, version)

        fun memory(
            namespace: String,
            secretId: String,
            version: String = LATEST_VERSION,
        ): SecretRef = of(SecretProvider.Memory, namespace, secretId, version)

        fun parse(resourceName: String): SecretRef {
            val schemeSeparator = resourceName.indexOf("://")
            if (schemeSeparator > 0) {
                return parseUri(resourceName, schemeSeparator)
            }
            val parts = resourceName.split("/")
            require(parts.size == 6) {
                "Secret resource must be projects/{project}/secrets/{secret}/versions/{version}"
            }
            require(parts[0] == "projects" && parts[2] == "secrets" && parts[4] == "versions") {
                "Secret resource must be projects/{project}/secrets/{secret}/versions/{version}"
            }
            return gcp(parts[1], parts[3], parts[5])
        }

        private fun parseUri(uri: String, schemeSeparator: Int): SecretRef {
            val scheme = uri.substring(0, schemeSeparator)
            val provider = requireNotNull(SecretProvider.fromScheme(scheme)) {
                "Unsupported secret URI scheme"
            }
            val body = uri.substring(schemeSeparator + 3)
            val slash = body.indexOf('/')
            require(slash > 0 && slash < body.lastIndex) { "Invalid secret URI" }
            val namespace = body.substring(0, slash)
            val tail = body.substring(slash + 1)
            val at = tail.lastIndexOf('@')
            val secretId = if (at > 0) tail.substring(0, at) else tail
            val version = if (at > 0) tail.substring(at + 1) else LATEST_VERSION
            return of(provider, namespace, secretId, version)
        }
    }
}

@Serializable
data class SecretValue(
    val ref: SecretRef,
    val value: String,
    val versionName: String = ref.resourceName,
    val etag: String? = null,
) {
    val secret: Secret<String> get() = Secret(value)

    override fun toString(): String =
        "SecretValue(${Secret.REDACTED})"
}

@Serializable
data class SecretVersion(
    val ref: SecretRef,
    val versionName: String,
    val etag: String? = null,
)

interface SecretStore {
    val defaultProjectId: String?
        get() = null

    fun ref(
        secretId: String,
        projectId: String? = null,
        version: String = SecretRef.LATEST_VERSION,
    ): SecretRef =
        SecretRef.gcp(
            projectId = projectId ?: defaultProjectId ?: error("Missing GCP projectId"),
            secretId = secretId,
            version = version,
        )

    suspend fun get(ref: SecretRef): Result<SecretValue>

    suspend fun getSecret(ref: SecretRef): Result<Secret<String>> =
        get(ref).map(SecretValue::secret)

    suspend fun getString(ref: SecretRef): Result<String> =
        get(ref).map(SecretValue::value)

    suspend fun getString(
        secretId: String,
        projectId: String? = null,
        version: String = SecretRef.LATEST_VERSION,
    ): Result<String> =
        getString(ref(secretId, projectId, version))

    suspend fun requireString(ref: SecretRef): String =
        getString(ref).getOrThrow()

    suspend fun requireString(
        secretId: String,
        projectId: String? = null,
        version: String = SecretRef.LATEST_VERSION,
    ): String =
        getString(secretId, projectId, version).getOrThrow()

    suspend fun addVersion(
        ref: SecretRef,
        value: String,
    ): Result<SecretVersion> =
        Result.failure(UnsupportedOperationException("Secret writes are not implemented by ${this::class.simpleName}"))

    suspend fun addVersion(
        secretId: String,
        value: String,
        projectId: String? = null,
    ): Result<SecretVersion> =
        addVersion(ref(secretId, projectId), value)
}

abstract class SecretStoreAdapter<Controller>(
    controller: Controller,
) : Adapter<Controller>(controller), SecretStore

class InMemorySecretStore(
    override val defaultProjectId: String? = null,
    initial: Map<SecretRef, String> = emptyMap(),
) : SecretStore {
    private val values = initial.toMutableMap()
    private val versions = mutableMapOf<SecretRef, Int>()

    override suspend fun get(ref: SecretRef): Result<SecretValue> =
        runCatchingCancellable {
            val resolved = resolveLatest(ref)
            val value = values[resolved] ?: error("Missing secret ${ref.resourceName}")
            SecretValue(
                ref = ref,
                value = value,
                versionName = resolved.resourceName,
            )
        }

    override suspend fun addVersion(
        ref: SecretRef,
        value: String,
    ): Result<SecretVersion> =
        runCatchingCancellable {
            val next = versions.getOrElse(ref.copy(version = SecretRef.LATEST_VERSION)) { 0 } + 1
            val latestKey = ref.copy(version = SecretRef.LATEST_VERSION)
            val versionedRef = ref.copy(version = next.toString())
            versions[latestKey] = next
            values[versionedRef] = value
            values[latestKey] = value
            SecretVersion(
                ref = versionedRef,
                versionName = versionedRef.resourceName,
            )
        }

    private fun resolveLatest(ref: SecretRef): SecretRef {
        if (ref.version != SecretRef.LATEST_VERSION) return ref
        return versions[ref]?.let { ref.copy(version = it.toString()) } ?: ref
    }
}

class UnsupportedSecretStore(
    override val defaultProjectId: String? = null,
    private val message: String,
) : SecretStore {
    override suspend fun get(ref: SecretRef): Result<SecretValue> =
        Result.failure(UnsupportedOperationException(message))
}

var Feature.Secrets by CreateSlot<SecretStore>()

fun requireSecretStore(): SecretStore =
    Feature.Secrets ?: error("Feature.Secrets is not configured")

suspend fun SecretRef.secretValue(
    store: SecretStore = requireSecretStore(),
): Result<SecretValue> =
    store.get(this)

suspend fun SecretRef.secretString(
    store: SecretStore = requireSecretStore(),
): Result<String> =
    store.getString(this)

private fun String.requireSecretPart(name: String) {
    require(isNotBlank()) { "Secret $name must not be blank" }
    require(none(Char::isISOControl) && none { it in "/@?#%\\" } && ".." !in this && this != ".") {
        "Invalid secret $name"
    }
}
