package dev.shibasis.reaktor.auth

import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.NoCredentialException
import co.touchlab.kermit.Logger
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import dev.shibasis.reaktor.core.utils.fail
import dev.shibasis.reaktor.core.utils.succeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume

class AndroidGoogleLogin(
    adapter: AndroidAuthAdapter,
    private val audience: String,
    private val additionalScopes: List<String> = emptyList(),
    private val scopeAuthorizer: (suspend (ComponentActivity, String, List<String>) -> ProviderOAuthGrant?)? = null,
): GoogleAuthProvider<AndroidAuthAdapter>(adapter) {
    // The app exposes an explicit Google button, so use the button-specific CM option.
    private val googleIdOption = GetSignInWithGoogleOption.Builder(audience)
        .build()

    private val request = GetCredentialRequest.Builder()
        .addCredentialOption(googleIdOption)
        .build()

    private var current: GoogleUser? = null

    override suspend fun login(): Result<GoogleUser> = runCatching {
        adapter.suspended {
            val result = adapter.credentialManager.getCredential(this, request)
            if (result.credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
                throw NoCredentialException("No Google ID token credential returned")
            }

            val base = GoogleIdTokenCredential.createFrom(result.credential.data).toGoogleUser()
            val extra = additionalScopes.map(String::trim).filter(String::isNotEmpty)
            val grant = if (extra.isNotEmpty()) {
                runCatching {
                    val authorizer = scopeAuthorizer ?: ::authorizeGoogleScopesWithPlayServices
                    authorizer.invoke(this, base.emailId, extra)
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    Logger.w(error) { "Additional Google OAuth scope authorization skipped" }
                }.getOrNull()
            } else {
                null
            }
            val enriched = if (grant != null) {
                base.copy(
                    accessToken = grant.accessToken,
                    refreshToken = grant.refreshToken,
                    expiresInSeconds = grant.expiresInSeconds,
                    grantedScopes = grant.scopes,
                    oauthClientId = grant.clientId ?: audience,
                )
            } else {
                base
            }
            enriched.also { current = it }
        } ?: throw IllegalStateException("Android activity controller is no longer available")
    }.onFailure {
        Logger.e(it) { "Google Sign-In failed" }
    }

    override suspend fun getUser(): Result<GoogleUser> {
        return current?.let(::succeed)
            ?: fail(NoCredentialException("No Google User found"))
    }

    override suspend fun logout(): Result<Unit> {
        current = null
        return succeed(Unit)
    }
}

private suspend fun authorizeGoogleScopesWithPlayServices(
    activity: ComponentActivity,
    email: String,
    scopes: List<String>,
): ProviderOAuthGrant? {
    val authClient = Identity.getAuthorizationClient(activity)
    val authRequest = AuthorizationRequest.builder()
        .setRequestedScopes(scopes.map(::Scope))
        .build()

    val initial = suspendCancellableCoroutine<AuthorizationResult?> { continuation ->
        authClient.authorize(authRequest)
            .addOnSuccessListener { result ->
                if (continuation.isActive) continuation.resume(result)
            }
            .addOnFailureListener { error ->
                Logger.w(error) { "Play Services scope authorization request failed" }
                if (continuation.isActive) continuation.resume(null)
            }
    } ?: return null

    val resolved = if (initial.hasResolution()) {
        val pendingIntent = initial.pendingIntent ?: return null
        withContext(Dispatchers.Main.immediate) {
            suspendCancellableCoroutine<AuthorizationResult?> { continuation ->
                val key = "reaktor_google_scope_${UUID.randomUUID()}"
                var launcher: androidx.activity.result.ActivityResultLauncher<IntentSenderRequest>? = null
                launcher = activity.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.StartIntentSenderForResult(),
                ) { activityResult ->
                    launcher?.unregister()
                    val parsed = runCatching {
                        activityResult.data?.let { authClient.getAuthorizationResultFromIntent(it) }
                    }.getOrNull()
                    if (continuation.isActive) continuation.resume(parsed)
                }
                continuation.invokeOnCancellation { launcher?.unregister() }
                runCatching {
                    launcher.launch(IntentSenderRequest.Builder(pendingIntent.intentSender).build())
                }.onFailure { error ->
                    launcher.unregister()
                    Logger.w(error) { "Failed to launch Google OAuth scope consent intent" }
                    if (continuation.isActive) continuation.resume(null)
                }
            }
        }
    } else {
        initial
    } ?: return null

    val token = resolved.accessToken?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val granted = resolved.grantedScopes
        .map(String::trim)
        .filter(String::isNotEmpty)
        .ifEmpty { scopes }
    return ProviderOAuthGrant(
        provider = UserProvider.GOOGLE,
        accessToken = token,
        refreshToken = null,
        expiresInSeconds = 3600L,
        scopes = granted,
        email = email.takeIf(String::isNotBlank),
        clientId = null,
    )
}

fun GoogleIdTokenCredential.toGoogleUser(): GoogleUser {
    return GoogleUser(
        idToken = idToken,
        givenName = givenName,
        familyName = familyName,
        emailId = id,
        imageUrl = profilePictureUri?.toString().orEmpty()
    )
}
