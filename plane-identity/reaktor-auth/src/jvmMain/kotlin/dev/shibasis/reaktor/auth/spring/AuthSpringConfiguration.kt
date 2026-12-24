package dev.shibasis.reaktor.auth.spring

import co.touchlab.kermit.Logger
import dev.shibasis.reaktor.auth.jwt.UserAuthenticationProvider
import dev.shibasis.reaktor.auth.runtime.AppleRevocationClient
import dev.shibasis.reaktor.auth.runtime.AppleRevocationSettings
import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.auth.runtime.AuthAccess
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeConfig
import dev.shibasis.reaktor.auth.runtime.AuthRuntimeGraph
import dev.shibasis.reaktor.db.service.ExposedAdapter
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
open class AuthSpringConfiguration {
    @Bean
    open fun reaktorAuthRuntime(
        applicationContext: ConfigurableApplicationContext,
        exposedAdapter: ExposedAdapter,
        @Qualifier("authProviders") authProviderList: ObjectProvider<List<UserAuthenticationProvider>>,
        authProviderBeans: ObjectProvider<UserAuthenticationProvider>,
        access: ObjectProvider<AuthAccess>,
        @Value("\${reaktor.jwt.ec-jwk:}") ecJwkJson: String,
        @Value("\${reaktor.jwt.ec-jwk-prev:}") ecJwkPrevJson: String,
        @Value("\${reaktor.auth.allow-ephemeral-signing-key:false}") allowEphemeralSigningKey: Boolean,
        @Value("\${reaktor.auth.device-credential-jwk:}") deviceCredentialJwkJson: String,
        @Value("\${reaktor.auth.device-credential-next-jwk:}") deviceCredentialNextJwkJson: String,
        @Value("\${reaktor.auth.apple-revocation-clients:[]}") appleRevocationClientsJson: String,
    ): AuthRuntimeGraph {
        val providers = authProviderList.ifAvailable()
            ?: authProviderBeans.orderedStream().toList()
        val productionProfile = applicationContext.environment.activeProfiles.any { profile ->
            profile.equals("prod", ignoreCase = true) || profile.equals("production", ignoreCase = true)
        }
        return AuthRuntimeGraph.create(
            adapter = exposedAdapter,
            config = AuthRuntimeConfig(
                userAuthenticationProviders = providers,
                ecJwkJson = ecJwkJson,
                ecJwkPrevJson = ecJwkPrevJson,
                allowEphemeralSigningKey = allowEphemeralSigningKey && !productionProfile,
                productionMode = productionProfile,
                // Env read lives here at the composition root, not hidden inside a graph node.
                patBootstrapToken = System.getenv("REAKTOR_PAT_BOOTSTRAP_TOKEN")?.takeIf { it.isNotBlank() },
                access = access.ifAvailable(),
                deviceCredentialJwkJson = deviceCredentialJwkJson,
                deviceCredentialNextJwkJson = deviceCredentialNextJwkJson,
                appleRevocationClients = json.decodeFromString<List<AppleRevocationSettings>>(appleRevocationClientsJson).mapNotNull { settings ->
                    runCatching {
                        val secret = appleRevocationSecret(settings.privateKeyEnvironmentVariable)
                        require(!secret.isNullOrBlank())
                        AppleRevocationClient.from(settings, secret)
                    }.onFailure {
                        Logger.e { "Apple revocation configuration unavailable: count=1" }
                    }.getOrNull()
                },
            ),
            dependencyAdapter = SpringDependencyAdapter(applicationContext),
        )
    }

    protected open fun appleRevocationSecret(name: String): String? = System.getenv(name)

    @Bean
    open fun reaktorSecurityWebFilter(runtime: AuthRuntimeGraph): ReaktorSecurityWebFilter =
        ReaktorSecurityWebFilter(runtime.jwt.verifier)

    @Bean
    open fun jwksController(runtime: AuthRuntimeGraph): JwksController =
        JwksController(runtime.jwt.signingKeys, runtime.devices.issuer)
}

private fun <T : Any> ObjectProvider<T>.ifAvailable(): T? =
    runCatching { getIfAvailable() }.getOrNull()
