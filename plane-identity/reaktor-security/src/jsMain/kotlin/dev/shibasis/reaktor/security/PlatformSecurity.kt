package dev.shibasis.reaktor.security

import dev.shibasis.reaktor.secrets.SecretProvider

actual object PlatformSecurity {
    actual val rootProvider = SecretProvider.EnvVault
    actual val available: Boolean get() = WebSecurityRuntime.ready && hasWebCrypto()
    actual fun secretBox(namespace: String, accessGroup: String?): PlatformSecretBox =
        WebPlatformSecretBox(namespace)
}
