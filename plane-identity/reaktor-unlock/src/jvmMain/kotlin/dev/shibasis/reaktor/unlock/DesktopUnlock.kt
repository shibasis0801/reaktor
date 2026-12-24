package dev.shibasis.reaktor.unlock

/**
 * Desktop [DeviceUnlock] bridge delegating to an optional OS biometric prompt (e.g. macOS Touch ID
 * via LocalAuthentication) and reporting [UnlockKind.None] when running headless.
 */
class DesktopUnlock(
    private val probeKind: () -> UnlockKind = { UnlockKind.None },
    private val prompt: suspend (title: String, reason: String) -> Unlock = { _, _ -> Unlock.Unavailable },
) : DeviceUnlock {
    var contentsHidden: Boolean = false
        private set

    override fun kind(): UnlockKind = probeKind()

    override suspend fun ask(title: String, reason: String): Unlock {
        if (probeKind() == UnlockKind.None) return Unlock.Unavailable
        return prompt(title, reason)
    }

    override fun hideContents(hidden: Boolean) {
        contentsHidden = hidden
    }
}
