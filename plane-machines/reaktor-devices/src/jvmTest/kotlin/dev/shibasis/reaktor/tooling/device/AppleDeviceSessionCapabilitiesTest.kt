package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.tooling.DevelopmentDevice
import dev.shibasis.reaktor.tooling.DeviceTransport
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaClient
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaRegistry
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaRoute
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppleDeviceSessionCapabilitiesTest {

    @Test
    fun parseIosMajorVersionHandlesRuntimeAndVersionStrings() {
        assertEquals(27, parseIosMajorVersion("iOS 27.2.1"))
        assertEquals(27, parseIosMajorVersion("27.2.1"))
        assertEquals(17, parseIosMajorVersion("iOS 17.0"))
        assertEquals(16, parseIosMajorVersion("iOS 16.7.2"))
        assertEquals(18, parseIosMajorVersion("iPadOS 18.4"))
        assertEquals(27, parseIosMajorVersion("iPhone 14 Pro · iOS 27.2.1"))
        assertNull(parseIosMajorVersion(""))
        assertNull(parseIosMajorVersion(null))
        assertNull(parseIosMajorVersion("unknown"))
    }

    @Test
    fun ios17AndIos27GateLegacyIdbScreenshotOffAndRequireWda() = runBlocking {
        val coreId = "ios27-cap-test-core-id"
        val udid = "00008120-CAP-TEST-27"
        AppleWdaRegistry.evict(coreId, udid)
        try {
            val session = buildSession(
                coreId = coreId,
                udid = udid,
                osVersionNumber = "27.2.1",
                runtime = "iOS 27.2.1",
                idbCompanion = "/usr/local/bin/idb_companion",
            )
            assertEquals(27, session.iosMajorVersion)
            assertTrue(session.requiresWdaForMirror)
            assertTrue(session.idbScreenshotUnsupported)

            val caps = session.capabilities.associateBy { it.operation }
            val screenshot = caps.getValue(DeviceOperation.Screenshot)
            assertFalse(screenshot.available, "Legacy idb screenshot must NEVER be marked available on iOS 27.2.1")
            assertEquals("WDA", screenshot.provider)
            assertTrue(screenshot.reason.orEmpty().contains("Needs WDA"))
            assertTrue(screenshot.reason.orEmpty().contains("iOS 27+"))

            val viewTree = caps.getValue(DeviceOperation.ViewTree)
            assertFalse(viewTree.available)
            assertEquals("WDA", viewTree.provider)
            assertTrue(viewTree.reason.orEmpty().contains("Needs WDA"))

            val input = caps.getValue(DeviceOperation.Input)
            assertFalse(input.available)
            assertEquals("WDA", input.provider)

            // Verify screenshot() fails closed with Needs WDA when no local WDA is listening on loopback.
            val localWdaUp = AppleWdaClient.probeStatus("http://127.0.0.1:8100", timeoutMillis = 150) != null
            if (!localWdaUp) {
                val err = assertFailsWith<IllegalStateException> { session.screenshot() }
                assertTrue(err.message.orEmpty().contains("Needs WDA"), "Got '${err.message}'")
            }

            // Registering an active WDA route unlocks Screenshot, ViewTree, and Input via WDA.
            AppleWdaRegistry.register(
                AppleWdaRoute(
                    coreDeviceId = coreId,
                    udid = udid,
                    baseUrl = "http://127.0.0.1:18100",
                    port = 18100,
                ),
            )
            val wdaCaps = session.capabilities.associateBy { it.operation }
            assertTrue(wdaCaps.getValue(DeviceOperation.Screenshot).available)
            assertEquals("WDA", wdaCaps.getValue(DeviceOperation.Screenshot).provider)
            assertTrue(wdaCaps.getValue(DeviceOperation.ViewTree).available)
            assertEquals("WDA", wdaCaps.getValue(DeviceOperation.ViewTree).provider)
            assertTrue(wdaCaps.getValue(DeviceOperation.Input).available)
            assertEquals("WDA", wdaCaps.getValue(DeviceOperation.Input).provider)
        } finally {
            AppleWdaRegistry.evict(coreId, udid)
        }
    }

    @Test
    fun ios16AllowsIdbScreenshotFallbackAndRuntimeFallbackDetectsIos27() {
        val ios16Core = "ios16-cap-test-core-id"
        val ios16Udid = "00008120-CAP-TEST-16"
        val runtimeOnlyCore = "ios27-runtime-fallback-core-id"
        val runtimeOnlyUdid = "00008120-CAP-TEST-RUNTIME"
        AppleWdaRegistry.evict(ios16Core, ios16Udid)
        AppleWdaRegistry.evict(runtimeOnlyCore, runtimeOnlyUdid)
        try {
            val ios16 = buildSession(
                coreId = ios16Core,
                udid = ios16Udid,
                osVersionNumber = "16.7.2",
                runtime = "iOS 16.7.2",
                idbCompanion = "/usr/local/bin/idb_companion",
            )
            assertEquals(16, ios16.iosMajorVersion)
            assertFalse(ios16.requiresWdaForMirror)
            assertFalse(ios16.idbScreenshotUnsupported)
            val ios16Shot = ios16.capabilities.first { it.operation == DeviceOperation.Screenshot }
            assertTrue(ios16Shot.available)
            assertEquals("idb-grpc", ios16Shot.provider)

            // When deviceProperties.osVersionNumber is absent, fall back to device.runtime.
            val runtimeOnly = buildSession(
                coreId = runtimeOnlyCore,
                udid = runtimeOnlyUdid,
                osVersionNumber = null,
                runtime = "iOS 27.2.1",
                idbCompanion = "/usr/local/bin/idb_companion",
            )
            assertEquals(27, runtimeOnly.iosMajorVersion)
            assertTrue(runtimeOnly.requiresWdaForMirror)
            val shot = runtimeOnly.capabilities.first { it.operation == DeviceOperation.Screenshot }
            assertFalse(shot.available)
            assertEquals("WDA", shot.provider)
        } finally {
            AppleWdaRegistry.evict(ios16Core, ios16Udid)
            AppleWdaRegistry.evict(runtimeOnlyCore, runtimeOnlyUdid)
        }
    }

    private fun buildSession(
        coreId: String,
        udid: String,
        osVersionNumber: String?,
        runtime: String,
        idbCompanion: String?,
    ): AppleDeviceSession {
        val osVersionField = if (osVersionNumber != null) {
            ""","osVersionNumber":"$osVersionNumber""""
        } else {
            ""
        }
        val raw = Json.parseToJsonElement(
            """
            {
              "deviceProperties": {
                "developerModeStatus": "enabled",
                "ddiServicesAvailable": true$osVersionField
              },
              "connectionProperties": {
                "pairingState": "paired",
                "tunnelState": "connected"
              },
              "hardwareProperties": {
                "udid": "$udid",
                "marketingName": "Test Phone"
              }
            }
            """.trimIndent(),
        ).jsonObject
        val device = DevelopmentDevice(
            id = coreId,
            name = "Test Phone",
            transport = DeviceTransport.Idb,
            state = "booted",
            runtime = runtime,
            model = "Test Phone",
            udid = udid,
        )
        return AppleDeviceSession(
            xcrun = "fake-xcrun",
            idbCompanion = idbCompanion,
            device = device,
            raw = raw,
            json = Json,
            commands = AppleDeviceCommands({ _, _ -> CommandRunner.JsonResult("""{"result":{}}""", true) }),
        )
    }
}
