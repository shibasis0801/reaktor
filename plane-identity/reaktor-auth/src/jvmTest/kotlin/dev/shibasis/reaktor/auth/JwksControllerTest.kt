package dev.shibasis.reaktor.auth

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import dev.shibasis.reaktor.auth.spring.JwksController
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame

class JwksControllerTest {
    @Test
    fun publishesTheSameCachedJsonUntilThePublicKeysChange() {
        fun key(id: String) = ECKeyGenerator(Curve.P_256).keyID(id).generate().toPublicJWK()
        val signing = key("signing")
        val device = key("device")
        var keys = listOf(signing, device)
        val controller = JwksController { keys }

        val response = controller.jwks()
        assertEquals(HttpStatus.OK, response.statusCode)
        assertEquals("public, max-age=300", response.headers.cacheControl)
        assertEquals(MediaType.APPLICATION_JSON, response.headers.contentType)
        val first = assertNotNull(response.body)
        assertEquals(JWKSet(keys).toString(), first)
        assertSame(first, controller.jwks().body)

        keys = listOf(key("rotated-signing"), signing, device)
        val second = assertNotNull(controller.jwks().body)
        assertNotSame(first, second)
        assertEquals(JWKSet(keys).toString(), second)
        assertSame(second, controller.jwks().body)

        keys = listOf(keys[0], signing, key("device"))
        val third = assertNotNull(controller.jwks().body)
        assertNotSame(second, third)
        assertEquals(JWKSet(keys).toString(), third)
        assertSame(third, controller.jwks().body)
    }
}
