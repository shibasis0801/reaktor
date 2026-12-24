package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.state.assertValid
import dev.shibasis.reaktor.tooling.DevelopmentDevice
import dev.shibasis.reaktor.tooling.DeviceTransport
import dev.shibasis.reaktor.tooling.device.AppleDeviceBackend
import dev.shibasis.reaktor.tooling.device.AppleDeviceSession
import dev.shibasis.reaktor.tooling.device.DeviceOperation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PhoneConnectTest {
    private val testCoreId = "11111111-2222-3333-4444-555555555555"
    private val testUdid = "00008120-TESTUDID0001"

    @AfterTest
    fun clearRegistry() {
        AppleWdaRegistry.evict(testCoreId, testUdid)
    }

    @Test
    fun phoneConnectStateMachineIsStructurallyValidAndReachesAllTerminals() {
        val exploration = PhoneConnectMachine.assertValid()
        assertNotNull(exploration.shortestPath(ConnectStage.Ready))
        assertNotNull(exploration.shortestPath(ConnectStage.Starting))
        assertNotNull(exploration.shortestPath(ConnectStage.Blocked))
    }

    @Test
    fun parsePhysicalIphonesFiltersSimulatorsAndIpadsAndMatchesBothIds() {
        val payload = """
            {"result":{"devices":[
              {"identifier":"mac-host","hardwareProperties":{"platform":"macOS","reality":"physical","deviceType":"mac"},
               "deviceProperties":{"name":"Mac"},"connectionProperties":{"tunnelState":"unavailable"}},
              {"identifier":"ipad-1","hardwareProperties":{"platform":"iOS","reality":"physical","deviceType":"iPad","udid":"ipad-udid"},
               "deviceProperties":{"name":"iPad"},"connectionProperties":{"tunnelState":"connected"}},
              {"identifier":"sim-1","hardwareProperties":{"platform":"iOS","reality":"simulated","deviceType":"iPhone","udid":"sim-udid"},
               "deviceProperties":{"name":"Sim"},"connectionProperties":{"tunnelState":"connected"}},
              {"identifier":"$testCoreId",
               "hardwareProperties":{"platform":"iOS","reality":"physical","deviceType":"iPhone","marketingName":"iPhone 14 Pro","udid":"$testUdid"},
               "deviceProperties":{"name":"Test iPhone","osVersionNumber":"27.2.1"},
               "connectionProperties":{"tunnelState":"connected","pairingState":"paired"}}
            ]}}
        """.trimIndent()

        val candidates = AppleConnect.parsePhysicalIphones(payload)
        assertEquals(1, candidates.size)
        val iphone = candidates.single()
        assertEquals(testCoreId, iphone.coreDeviceId)
        assertEquals(testUdid, iphone.udid)
        assertEquals("iPhone 14 Pro", iphone.marketingName)
        assertEquals("27.2.1", iphone.osVersion)
        assertEquals("idb:$testCoreId", iphone.deviceKey)

        assertTrue(iphone.matches(testCoreId))
        assertTrue(iphone.matches("idb:$testCoreId"))
        assertTrue(iphone.matches(testCoreId.lowercase()))
        assertTrue(iphone.matches(testUdid))
        assertFalse(iphone.matches("unrelated-id"))
    }

    @Test
    fun injectWdaPortsIntoXmlPlistSetsBothUsePortAndMjpegServerPort() {
        val samplePlist = """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0">
            <dict>
              <key>WebDriverAgentRunner</key>
              <dict>
                <key>IsUITestBundle</key>
                <true/>
                <key>EnvironmentVariables</key>
                <dict>
                  <key>USE_PORT</key>
                  <string>8100</string>
                </dict>
              </dict>
              <key>OtherTarget</key>
              <dict>
                <key>IsUITestBundle</key>
                <false/>
              </dict>
            </dict>
            </plist>
        """.trimIndent()

        val updated = AppleConnect.injectWdaPortsIntoXmlPlist(samplePlist, wdaPort = 9123, mjpegPort = 10123)
        assertTrue("<string>9123</string>" in updated)
        assertTrue("<key>MJPEG_SERVER_PORT</key>" in updated)
        assertTrue("<string>10123</string>" in updated)
    }

    @Test
    fun appleConnectReachesReadyAndRegistersWdaRouteWhenDriverIsLive() = runBlocking {
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path == "/status" -> MockResponse().setBody("""{"value":{"state":"success"}}""")
                        path == "/wda/locked" -> MockResponse().setBody("""{"value":false}""")
                        path.startsWith("/source?format=xml") -> MockResponse().setBody(
                            """{"value":"<XCUIElementTypeApplication name=\"Demo\" x=\"0\" y=\"0\" width=\"393\" height=\"852\"/>"}""",
                        )
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            server.start()

            val connect = AppleConnect(
                xcrunPath = { "/usr/bin/xcrun" },
                xcodebuildPath = { "/usr/bin/xcodebuild" },
                runDevicectlJson = { _, args, _ ->
                    when {
                        args.take(2) == listOf("list", "devices") -> """
                            {"result":{"devices":[{
                              "identifier":"$testCoreId",
                              "hardwareProperties":{"platform":"iOS","reality":"physical","deviceType":"iPhone","marketingName":"iPhone 14 Pro","udid":"$testUdid"},
                              "deviceProperties":{"name":"Test iPhone","osVersionNumber":"27.2.1"},
                              "connectionProperties":{"tunnelState":"connected","pairingState":"paired"}
                            }]}}
                        """.trimIndent()

                        args.take(3) == listOf("device", "info", "details") -> """
                            {"result":{
                              "hardwareProperties":{"udid":"$testUdid","marketingName":"iPhone 14 Pro"},
                              "connectionProperties":{"pairingState":"paired","tunnelState":"connected","tunnelIPAddress":"127.0.0.1"},
                              "deviceProperties":{"developerModeStatus":"enabled","ddiServicesAvailable":true}
                            }}
                        """.trimIndent()

                        args.take(3) == listOf("device", "info", "lockState") -> """
                            {"result":{"passcodeRequired":false,"unlockedSinceBoot":true}}
                        """.trimIndent()

                        else -> error("Unexpected devicectl args: $args")
                    }
                },
            )

            // Pre-register the mock server URL so AppleWdaClient hits the live mock immediately
            val expectedPort = server.port
            val baseUrl = server.url("/").toString().trimEnd('/')
            AppleWdaRegistry.register(
                AppleWdaRoute(
                    coreDeviceId = testCoreId,
                    udid = testUdid,
                    baseUrl = baseUrl,
                    mjpegUrl = "http://${server.hostName}:${expectedPort + 1000}",
                    port = expectedPort,
                ),
            )
            // Verify registry lookup works by both CoreDevice UUID and UDID, and full AppleConnect.connect reaches Connected
            assertNotNull(AppleWdaRegistry.get(testCoreId))
            assertNotNull(AppleWdaRegistry.get(null, testUdid))
            val stages = mutableListOf<ConnectStage>()
            val result = connect.connect(testCoreId) { stage, _ -> stages += stage }
            val connected = assertIs<ConnectReport.Connected>(result, "Expected Connected, got: $result")
            assertTrue(connected.ready)
            assertEquals("ios", connected.platform)
            assertEquals(testCoreId, connected.coreDeviceId)
            assertEquals(testUdid, connected.device)
            assertEquals("idb:$testCoreId", connected.deviceKey)
            assertTrue(ConnectStage.Discover in stages && ConnectStage.Driver in stages && ConnectStage.Ready in stages)

            // Verify loopback USB-forwarding candidates include both deterministic port and 8100 (iproxy)
            val loopback = AppleWdaClient.loopbackCandidateUrls(testUdid)
            assertTrue(loopback.any { it.second == 8100 && it.first == "http://127.0.0.1:8100" })
            assertTrue(loopback.any { it.second == AppleWdaClient.wdaPortFor(testUdid) })

            // Verify locked phone returns honest Unlock blocked stage without hanging
            val lockedConnect = AppleConnect(
                xcrunPath = { "/usr/bin/xcrun" },
                xcodebuildPath = { "/usr/bin/xcodebuild" },
                runDevicectlJson = { _, args, _ ->
                    when {
                        args.take(2) == listOf("list", "devices") -> """
                            {"result":{"devices":[{
                              "identifier":"$testCoreId",
                              "hardwareProperties":{"platform":"iOS","reality":"physical","deviceType":"iPhone","udid":"$testUdid"},
                              "deviceProperties":{"name":"Test iPhone"},
                              "connectionProperties":{"tunnelState":"connected","pairingState":"paired"}
                            }]}}
                        """.trimIndent()

                        args.take(3) == listOf("device", "info", "details") -> """
                            {"result":{
                              "hardwareProperties":{"udid":"$testUdid"},
                              "connectionProperties":{"pairingState":"paired","tunnelState":"connected","tunnelIPAddress":"127.0.0.1"},
                              "deviceProperties":{"developerModeStatus":"enabled","ddiServicesAvailable":true}
                            }}
                        """.trimIndent()

                        else -> """{"result":{"passcodeRequired":true,"unlockedSinceBoot":true}}"""
                    }
                },
            )
            val blocked = assertIs<ConnectReport.NeedsAction>(lockedConnect.connect(testCoreId))
            assertEquals(ConnectStage.Unlock, blocked.blockedStage)
            assertFalse(blocked.ready)
            assertTrue(blocked.detail.contains("Unlock iPhone & tap Allow on UI Automation prompt"), blocked.detail)
        }
    }

    @Test
    fun androidConnectReachesReadyViaAdbHierarchyAndEmitsStageProgress() = runBlocking {
        val serial = "TESTSERIAL01"
        val stages = mutableListOf<ConnectStage>()
        val connect = AndroidConnect(
            adbPath = { "/usr/local/bin/adb" },
            runCommand = { argv, _ ->
                val joined = argv.drop(1).joinToString(" ")
                when {
                    joined == "devices -l" ->
                        "List of devices attached\n$serial device usb:1-2.1 product:testprod model:Pixel_9 device:testdev transport_id:1\n"
                    "KEYCODE_WAKEUP" in joined -> ""
                    "dumpsys window policy" in joined -> "      showing=false\n      screenState=SCREEN_STATE_ON\n"
                    joined == "forward --list" -> ""
                    "forward tcp:0 tcp:6790" in joined -> "0"
                    "uiautomator dump" in joined -> "<?xml version='1.0'?><hierarchy rotation=\"0\"><node text=\"Home\"/></hierarchy>"
                    else -> ""
                }
            },
        )
        val report = connect.connect(serial) { stage, _ -> stages += stage }
        val connected = assertIs<ConnectReport.Connected>(report, "Expected Connected, got: $report")
        assertTrue(connected.ready)
        assertEquals("android", connected.platform)
        assertEquals(serial, connected.device)
        assertEquals("adb:$serial", connected.deviceKey)
        assertTrue(ConnectStage.Discover in stages)
        assertTrue(ConnectStage.Trust in stages)
        assertTrue(ConnectStage.Unlock in stages)
        assertTrue(ConnectStage.Hierarchy in stages)
        assertTrue(ConnectStage.Ready in stages)

        // Unauthorized ADB device blocks honestly at Trust stage
        val unauthConnect = AndroidConnect(
            adbPath = { "/usr/local/bin/adb" },
            runCommand = { _, _ ->
                "List of devices attached\n$serial unauthorized usb:1-2.1 transport_id:36\n"
            },
        )
        val unauth = assertIs<ConnectReport.NeedsAction>(unauthConnect.connect(serial))
        assertEquals(ConnectStage.Trust, unauth.blockedStage)
        assertFalse(unauth.ready)
    }

    @Test
    fun appleBackendPopulatesModelAndUdidAndFlipsCapabilitiesWhenWdaIsRegistered() {
        val backend = AppleDeviceBackend()
        val parsed = backend.parse(
            """
            {"result":{"devices":[{
              "identifier":"$testCoreId",
              "hardwareProperties":{"platform":"iOS","marketingName":"iPhone 14 Pro","udid":"$testUdid"},
              "deviceProperties":{"name":"Test iPhone","bootState":"booted","osVersionNumber":"27.2.1"},
              "connectionProperties":{"pairingState":"paired"}
            }]}}
            """.trimIndent(),
        )
        val device = parsed.single()
        assertEquals("iPhone 14 Pro", device.model)
        assertEquals("iPhone 14 Pro", device.displayModel)
        assertEquals("iOS 27.2.1", device.displayOs)
        assertEquals(testUdid, device.udid)
        assertEquals("CoreDevice", device.transport.displayLabel)
        assertTrue(device.matchesSelector("idb:$testCoreId"))
        assertTrue(device.matchesSelector(testUdid))

        val raw = Json.parseToJsonElement(
            """
            {
              "hardwareProperties":{"udid":"$testUdid","marketingName":"iPhone 14 Pro"},
              "connectionProperties":{"pairingState":"paired","tunnelState":"connected","tunnelIPAddress":"fd00::1"},
              "deviceProperties":{"developerModeStatus":"enabled","ddiServicesAvailable":true}
            }
            """.trimIndent(),
        ).jsonObject
        val session = AppleDeviceSession("/usr/bin/xcrun", idbCompanion = null, device = device, raw = raw, json = Json)

        val beforeScreenshot = session.capabilities.first { it.operation == DeviceOperation.Screenshot }
        assertFalse(beforeScreenshot.available)

        AppleWdaRegistry.register(
            AppleWdaRoute(
                coreDeviceId = testCoreId,
                udid = testUdid,
                baseUrl = "http://127.0.0.1:8100",
                mjpegUrl = "http://127.0.0.1:9100",
                port = 8100,
            ),
        )
        val afterScreenshot = session.capabilities.first { it.operation == DeviceOperation.Screenshot }
        val afterViewTree = session.capabilities.first { it.operation == DeviceOperation.ViewTree }
        val afterInput = session.capabilities.first { it.operation == DeviceOperation.Input }
        assertTrue(afterScreenshot.available)
        assertEquals("WDA", afterScreenshot.provider)
        assertTrue(afterViewTree.available)
        assertTrue(afterInput.available)
    }
}
