package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.secrets.SecretProvider

expect object PlatformSecurity {
    val rootProvider: SecretProvider
    val available: Boolean
    fun secretBox(namespace: String, accessGroup: String? = null): PlatformSecretBox
}
