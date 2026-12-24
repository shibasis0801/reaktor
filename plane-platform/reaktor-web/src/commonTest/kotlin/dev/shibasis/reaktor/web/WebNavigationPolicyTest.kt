package dev.shibasis.reaktor.web

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebNavigationPolicyTest {
    private val samplePin = "sha256:" + "0123456789abcdef".repeat(4)
    private val secondaryPin = "sha256:" + "fedcba9876543210".repeat(4)

    @Test
    fun defaultPolicyRejectsCleartextLoopbackPrivateAndPublicHttp() {
        val policy = WebNavigationPolicy()
        assertTrue(policy.allows("https://example.com/path"))
        assertTrue(policy.allows("about:blank"))
        listOf(
            "http://example.com",
            "http://127.0.0.1:9280",
            "http://localhost:3000",
            "http://[::1]:8080",
            "http://10.0.0.5:8080",
            "http://172.16.0.1:8080",
            "http://192.168.1.10:3000",
            "http://100.64.0.1:8080",
            "http://workstation.local:3000",
            "javascript:alert(1)",
            "file:///etc/passwd",
        ).forEach { url ->
            assertFalse(policy.allows(url), "Expected default policy to reject $url")
        }
        assertNull(policy.expectedSpkiPin("https://example.com"))
    }

    @Test
    fun privateNetworkOriginsAcceptRfc1918Rfc6598AndDotLocalSchemes() {
        val allowedPrivate = setOf(
            "http://10.0.0.1",
            "https://10.255.255.254:8443",
            "http://172.16.0.1:3000",
            "https://172.31.255.254",
            "http://192.168.1.42:8080",
            "https://192.168.0.1",
            "http://100.64.0.1:9000",
            "https://100.127.255.254:4443",
            "http://dev-host.local:3000",
            "https://sub.node-1.local:8443",
        )
        val policy = WebNavigationPolicy(
            allowedOrigins = setOf("https://docs.example.com"),
            privateNetworkOrigins = allowedPrivate,
        )

        assertTrue(policy.allows("http://192.168.1.42:8080/dashboard?tab=1"))
        assertTrue(policy.allows("https://sub.node-1.local:8443/index.html"))
        assertTrue(policy.allows("http://100.64.0.1:9000/status"))
        assertTrue(policy.allows("https://docs.example.com/guide"))

        assertFalse(policy.allows("http://192.168.1.42:8081/dashboard"))
        assertFalse(policy.allows("http://sub.node-1.local:8443/index.html"))
        assertFalse(policy.allows("http://example.com"))
        assertFalse(policy.allows("https://unlisted.example.com"))
    }

    @Test
    fun privateNetworkOriginsRejectPublicBoundaryMalformedAndLoopbackOrigins() {
        listOf(
            "http://example.com",
            "https://example.com",
            "http://8.8.8.8:8080",
            "https://1.1.1.1",
            "http://11.0.0.1:8080",
            "http://172.15.255.254:8080",
            "http://172.32.0.1:8080",
            "http://192.167.1.1:8080",
            "http://192.169.1.1:8080",
            "http://100.63.255.255:8080",
            "http://100.128.0.1:8080",
            "http://010.0.0.1:8080",
            "http://192.168.1.256:8080",
            "http://127.0.0.1:8080",
            "http://localhost:8080",
            "http://[::1]:8080",
            "http://.local:8080",
            "http://local:8080",
            "http://-bad.local:8080",
            "http://bad-.local:8080",
            "http://foo..local:8080",
            "http://evil.local.example.com:8080",
            "http://192.168.1.10:80",
            "https://192.168.1.10:443",
            "http://192.168.1.10/path",
            "http://DEV.LOCAL:8080",
        ).forEach { invalid ->
            assertFailsWith<IllegalArgumentException>("Expected rejection of $invalid") {
                WebNavigationPolicy(privateNetworkOrigins = setOf(invalid))
            }
        }
    }

    @Test
    fun pinnedTlsOriginsAllowHttpsLoopbackAndPrivateNetworkAndResolvePins() {
        val policy = WebNavigationPolicy(
            allowedOrigins = setOf("https://docs.example.com"),
            pinnedTlsOrigins = mapOf(
                "https://127.0.0.1:8443" to samplePin,
                "https://localhost" to secondaryPin,
                "https://[::1]:9443" to samplePin,
                "https://192.168.1.10:8443" to samplePin,
                "https://10.0.0.2" to secondaryPin,
                "https://100.64.0.5:7443" to samplePin,
                "https://studio.local:8443" to secondaryPin,
            ),
        )

        assertTrue(policy.allows("https://127.0.0.1:8443/app"))
        assertTrue(policy.allows("https://[::1]:9443/view"))
        assertTrue(policy.allows("https://192.168.1.10:8443/index.html"))
        assertTrue(policy.allows("https://studio.local:8443/"))
        assertFalse(policy.allows("http://192.168.1.10:8443/index.html"))
        assertFalse(policy.allows("http://127.0.0.1:8443/app"))
        assertFalse(policy.allows("https://192.168.1.10:8444/index.html"))

        assertEquals(samplePin, policy.expectedSpkiPin("https://192.168.1.10:8443/path?a=1#frag"))
        assertEquals(secondaryPin, policy.expectedSpkiPin("HTTPS://LOCALHOST:443/check"))
        assertEquals(secondaryPin, policy.expectedSpkiPin("https://10.0.0.2:443/"))
        assertEquals(samplePin, policy.expectedSpkiPin("https://[::1]:9443/health"))
        assertEquals(secondaryPin, policy.expectedSpkiPin("https://STUDIO.LOCAL:8443/ui"))

        assertNull(policy.expectedSpkiPin("http://192.168.1.10:8443/path"))
        assertNull(policy.expectedSpkiPin("https://192.168.1.10:8444/path"))
        assertNull(policy.expectedSpkiPin("https://docs.example.com/guide"))
        assertNull(policy.expectedSpkiPin("about:blank"))
        assertNull(policy.expectedSpkiPin("not a url"))
    }

    @Test
    fun pinnedTlsOriginsRejectPublicHttpNonCanonicalAndInvalidPins() {
        listOf(
            "https://example.com" to samplePin,
            "https://8.8.8.8:8443" to samplePin,
            "https://172.32.0.1:8443" to samplePin,
            "https://100.128.0.1:8443" to samplePin,
            "http://127.0.0.1:8443" to samplePin,
            "http://192.168.1.10:8443" to samplePin,
            "http://studio.local:8443" to samplePin,
            "https://127.0.0.1:443" to samplePin,
            "https://192.168.1.10/path" to samplePin,
            "https://STUDIO.LOCAL:8443" to samplePin,
            "https://192.168.1.10:8443" to samplePin.uppercase(),
            "https://192.168.1.10:8443" to "0123456789abcdef".repeat(4),
            "https://192.168.1.10:8443" to "sha1:" + "0123456789abcdef".repeat(4),
            "https://192.168.1.10:8443" to "sha256:" + "0".repeat(63),
            "https://192.168.1.10:8443" to "sha256:" + "0".repeat(65),
            "https://192.168.1.10:8443" to "sha256:" + "g".repeat(64),
            "https://192.168.1.10:8443" to " $samplePin ",
        ).forEach { (origin, pin) ->
            assertFailsWith<IllegalArgumentException>("Expected rejection of $origin -> $pin") {
                WebNavigationPolicy(pinnedTlsOrigins = mapOf(origin to pin))
            }
        }
    }

    @Test
    fun loopbackAndPrivateOriginsComposeCleanly() {
        val policy = WebNavigationPolicy(
            loopbackOrigins = setOf("http://127.0.0.1:5173"),
            privateNetworkOrigins = setOf("http://192.168.1.20:5173"),
        )
        assertTrue(policy.allows("http://127.0.0.1:5173/index.html"))
        assertTrue(policy.allows("http://192.168.1.20:5173/index.html"))
        assertFalse(policy.allows("http://localhost:5173/index.html"))
        assertFalse(policy.allows("http://192.168.1.21:5173/index.html"))
    }

    @Test
    fun extractCertificateSpkiDerHandlesV3V1AndRejectsMalformedDer() {
        val spkiPayload = ByteArray(140) { index -> (index + 1).toByte() }
        val spki = derElement(0x30, spkiPayload)
        val serial = derElement(0x02, byteArrayOf(0x01))
        val seq = derElement(0x30, byteArrayOf(0x05, 0x00))
        val version = derElement(0xa0, derElement(0x02, byteArrayOf(0x02)))

        val v3Tbs = derElement(0x30, version + serial + seq + seq + seq + seq + spki)
        val v3Cert = derElement(0x30, v3Tbs + seq + derElement(0x03, byteArrayOf(0x00, 0x01)))
        assertContentEquals(spki, extractCertificateSpkiDer(v3Cert))

        val v1Tbs = derElement(0x30, serial + seq + seq + seq + seq + spki)
        val v1Cert = derElement(0x30, v1Tbs + seq + derElement(0x03, byteArrayOf(0x00, 0x01)))
        assertContentEquals(spki, extractCertificateSpkiDer(v1Cert))

        assertNull(extractCertificateSpkiDer(ByteArray(0)))
        assertNull(extractCertificateSpkiDer(v3Cert.copyOf(v3Cert.size / 2)))
        assertNull(extractCertificateSpkiDer(byteArrayOf(0x30, 0x80.toByte(), 0x00, 0x00)))
    }

    @Test
    fun popupAndOAuthHttpsNavigationsRespectAllowedOriginsAndRejectNonHttpSchemes() {
        val openPolicy = WebNavigationPolicy()
        assertTrue(openPolicy.allows("https://accounts.example.com/oauth/authorize?client_id=demo"))
        assertTrue(openPolicy.allows("https://app.example.com/docs/getting-started"))
        assertFalse(openPolicy.allows("data:text/html,<h1>x</h1>"))
        assertFalse(openPolicy.allows("blob:https://app.example.com/1234"))
        assertFalse(openPolicy.allows("intent://example.com/#Intent;end"))
        assertFalse(openPolicy.allows(""))

        val restrictedPolicy = WebNavigationPolicy(
            allowedOrigins = setOf("https://app.example.com", "https://accounts.example.com"),
        )
        assertTrue(restrictedPolicy.allows("https://app.example.com/docs/"))
        assertTrue(restrictedPolicy.allows("https://accounts.example.com/signin"))
        assertFalse(restrictedPolicy.allows("https://untrusted.example.com/popup"))
        assertFalse(restrictedPolicy.allows("http://app.example.com/docs/"))
    }

    private fun derElement(tag: Int, body: ByteArray): ByteArray {
        val lengthBytes = when {
            body.size < 0x80 -> byteArrayOf(body.size.toByte())
            body.size <= 0xff -> byteArrayOf(0x81.toByte(), body.size.toByte())
            else -> byteArrayOf(0x82.toByte(), (body.size ushr 8).toByte(), (body.size and 0xff).toByte())
        }
        return byteArrayOf(tag.toByte()) + lengthBytes + body
    }
}
