package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.secrets.SecretProvider

actual object PlatformSecurity {
    actual val rootProvider = SecretProvider.Keychain
    actual val available: Boolean = true
    actual fun secretBox(namespace: String, accessGroup: String?): PlatformSecretBox =
        DarwinPlatformSecretBox(namespace, accessGroup)
}
