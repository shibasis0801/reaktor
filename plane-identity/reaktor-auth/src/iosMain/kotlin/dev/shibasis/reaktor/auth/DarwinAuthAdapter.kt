package dev.shibasis.reaktor.auth

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.api.AuthService
import dev.shibasis.reaktor.service.contract.HttpLink
import dev.shibasis.reaktor.core.framework.UrlHandler
import dev.shibasis.reaktor.core.utils.*
import dev.shibasis.reaktor.service.contract.over
import platform.Foundation.NSURL
import platform.UIKit.UIViewController

class DarwinAuthAdapter(
    controller: UIViewController,
    authService: String
): AuthAdapter<UIViewController>(
    controller,
    AuthService() over HttpLink(authService)
), UrlHandler {
    /**
     * Feeds inbound OAuth callback URLs to Google Sign-In. Wired automatically when the
     * adapter is listed in a [dev.shibasis.reaktor.core.framework.ReaktorAppDelegate]'s
     * handlers — the app controller no longer touches `GIDSignIn` directly.
     */
    override fun handleUrl(url: NSURL): Boolean = AppleGoogleSignInRuntime.current().handleUrl(url)

    override suspend fun logout(): Result<Unit> {
        logoutSession().onFailure { Logger.w { "The session was cleared here but the server did not confirm its revocation: $it" } }
        providers.forEach { (_, provider) ->
            provider.logout().onFailure { Logger.e { "Logout failed for ${provider::class.simpleName}: $it" } }
        }
        resetLoginState()
        return succeed(Unit)
    }

    override val appleDeletionClientId: String?
        get() = platform.Foundation.NSBundle.mainBundle.bundleIdentifier

    override suspend fun appleDeletionCode(): String? =
        (providers[UserProvider.APPLE]?.login()?.getOrNull() as? AppleUser)?.authorizationCode

    fun registerAppleLogin() {
        register(UserProvider.APPLE, DarwinAppleLogin(this))
    }

    fun registerGoogleLogin(
        serverClientId: String? = null,
        clientId: String? = null,
        additionalScopes: List<String> = emptyList(),
    ) {
        register(UserProvider.GOOGLE, DarwinGoogleLogin(this, serverClientId, clientId, additionalScopes))
    }
}
