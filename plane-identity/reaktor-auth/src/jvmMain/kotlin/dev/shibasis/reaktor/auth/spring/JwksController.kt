package dev.shibasis.reaktor.auth.spring

import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import dev.shibasis.reaktor.auth.jwt.SigningKeys
import dev.shibasis.reaktor.auth.services.DeviceCredentialIssuer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Publishes the public signing keys so any verifier — the Spring security filter, other Reaktor
 * services, and edge Workers — can validate Reaktor-issued ES256 access tokens LOCALLY, with no
 * shared secret and no per-request call back to the auth server.
 *
 * `JWKSet.toString()` emits the public-only JWK Set JSON (`{ "keys": [ … ] }`); the private `d`
 * is never included because [SigningKeys.publicJwkSet] is built from `toPublicJWK()`.
 *
 * This route MUST be on the public allowlist of the security filter. See the auth-analysis
 * "HTTP Surface" and "Spring Boundary" sections.
 */
@RestController
class JwksController internal constructor(
    private val publicKeys: () -> List<JWK>,
) {
    @Autowired
    constructor(signingKeys: SigningKeys, deviceCredentials: DeviceCredentialIssuer? = null) : this({
        signingKeys.publicJwkSet().keys + deviceCredentials?.publicJwkSet()?.keys.orEmpty()
    })

    private data class PublishedJwks(val keys: List<JWK>, val json: String)

    private var published: PublishedJwks? = null

    @GetMapping("/.well-known/jwks.json", produces = ["application/json"])
    fun jwks(): ResponseEntity<String> = ResponseEntity.ok()
        .header(HttpHeaders.CACHE_CONTROL, "public, max-age=300")
        .contentType(MediaType.APPLICATION_JSON)
        .body(jwksJson())

    @Synchronized
    private fun jwksJson(): String {
        val keys = publicKeys()
        published?.takeIf { it.keys == keys }?.let { return it.json }
        val json = JWKSet(keys).toString()
        published = PublishedJwks(keys.toList(), json)
        return json
    }
}
