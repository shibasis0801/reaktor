package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.core.framework.json
import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.DevelopmentDevice
import dev.shibasis.reaktor.tooling.DeviceInspection
import dev.shibasis.reaktor.tooling.DeviceTransport
import dev.shibasis.reaktor.tooling.DeviceViewSnapshot
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaClient
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaRegistry
import dev.shibasis.reaktor.tooling.device.connect.AppleWdaRoute
import dev.shibasis.reaktor.tooling.idb.IdbCompanion
import dev.shibasis.reaktor.tooling.idb.IdbCompanionClient
import dev.shibasis.reaktor.tooling.idb.proto.IdbProto
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Physical Apple devices.
 *
 * There is no `adblib` for iOS, and there is no `adb shell` either — Apple exposes a graph of
 * privileged services whose aggregate capability approximates ADB, gated individually on iOS
 * version, Developer Mode, pairing state and whether the developer disk image is mounted. So this
 * backend is a router rather than a client: `devicectl` serves everything Apple supports (and its
 * JSON file is the only interface Apple calls stable), and `idb` serves the real-time surfaces
 * Apple does not expose conveniently — HID injection, video, accessibility, crash logs.
 *
 * The important consequence is that capability is read from the device, not assumed. A paired
 * iPhone with Developer Mode on but no DDI mounted genuinely cannot install an app, and saying so
 * is more useful than a failure three steps later.
 */
class AppleDeviceBackend : DeviceBackend {

    override val transport: DeviceTransport = DeviceTransport.Idb
    override val name: String = "Apple · CoreDevice + WDA"


    private val devicectl: String? get() = CommandRunner.locate("xcrun")
    private val idbCompanion: String? get() = IdbCompanion.locate()

    override fun unavailableReason(): String? = when {
        devicectl == null -> "Xcode command line tools are not installed"
        else -> null
    }

    /**
     * Polls rather than subscribes.
     *
     * `devicectl` has no watch mode, so this is honestly a poll and is named as one. Apple's own
     * tooling learns about attach through CoreDevice notifications that are not exposed to a CLI.
     */
    override fun devices(): Flow<List<DevelopmentDevice>> = flow {
        while (true) {
            emit(list())
            kotlinx.coroutines.delay(PollMillis)
        }
    }

    override suspend fun list(): List<DevelopmentDevice> {
        val tool = devicectl ?: return emptyList()
        val payload = AppleDeviceCommands.Shared.read(null, listOf(tool, "devicectl", "list", "devices"))
        require(payload.isNotBlank()) { "devicectl did not list any devices this time" }
        return parse(payload)
    }

    internal fun parse(payload: String): List<DevelopmentDevice> {
        val devices = json.parseToJsonElement(payload).jsonObject["result"]
            ?.jsonObject?.get("devices")?.jsonArray ?: return emptyList()
        return devices.mapNotNull { element ->
            val device = element.jsonObject
            val identifier = device["identifier"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val properties = device["deviceProperties"]?.jsonObject
            val hardware = device["hardwareProperties"]?.jsonObject
            val connection = device["connectionProperties"]?.jsonObject
            if (hardware?.get("platform")?.jsonPrimitive?.contentOrNull == "macOS") return@mapNotNull null
            DevelopmentDevice(
                id = identifier,
                name = properties?.get("name")?.jsonPrimitive?.contentOrNull
                    ?: hardware?.get("marketingName")?.jsonPrimitive?.contentOrNull
                    ?: identifier,
                transport = DeviceTransport.Idb,
                state = properties?.get("bootState")?.jsonPrimitive?.contentOrNull
                    ?: connection?.get("pairingState")?.jsonPrimitive?.contentOrNull
                    ?: "unknown",
                runtime = listOfNotNull(
                    hardware?.get("platform")?.jsonPrimitive?.contentOrNull,
                    properties?.get("osVersionNumber")?.jsonPrimitive?.contentOrNull,
                ).joinToString(" "),
                model = hardware?.get("marketingName")?.jsonPrimitive?.contentOrNull.orEmpty(),
                udid = hardware?.get("udid")?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.sortedBy { it.name }
    }

    /**
     * Opens a session by asking the device about itself, not by reusing the listing.
     *
     * This matters more than it looks. `list devices` reports whatever CoreDevice last cached, so
     * a wired, unlocked iPhone with Developer Mode on can still appear as
     * `ddiServicesAvailable: false` and `tunnelState: disconnected`. Asking for details
     * establishes the tunnel and returns the device's real state — the difference between a
     * router that refuses every operation and one that works.
     */
    override suspend fun session(device: DevelopmentDevice): DeviceSession {
        val tool = devicectl ?: error("Xcode command line tools are not installed")
        val payload = AppleDeviceCommands.Shared.read(
            device.id,
            listOf(tool, "devicectl", "device", "info", "details", "--device", device.id),
            timeoutSeconds = 90,
            remember = false,
        )
        val raw = json.parseToJsonElement(payload).jsonObject["result"]?.jsonObject
            ?: error("${device.name} did not answer a details request; is it unlocked and trusted?")
        return AppleDeviceSession(tool, idbCompanion, device, raw, json)
    }

    override fun close() = Unit

    private companion object {
        const val PollMillis = 4_000L
    }
}

/**
 * One physical Apple device, with each operation routed to whichever tool can actually serve it.
 *
 * Refusals here are the feature. `developerModeStatus`, `ddiServicesAvailable` and `tunnelState`
 * each independently disable large parts of the surface, and a developer who is told "Developer
 * Mode is disabled on this device" fixes it in a minute, where "operation failed" costs an hour.
 */
class AppleDeviceSession internal constructor(
    private val xcrun: String,
    private val idbCompanion: String?,
    override val device: DevelopmentDevice,
    raw: kotlinx.serialization.json.JsonObject,
    private val json: Json,
    private val commands: AppleDeviceCommands,
) : DeviceSession {
    constructor(
        xcrun: String,
        idbCompanion: String?,
        device: DevelopmentDevice,
        raw: kotlinx.serialization.json.JsonObject,
        json: Json,
    ) : this(xcrun, idbCompanion, device, raw, json, AppleDeviceCommands.Shared)

    private val properties = raw["deviceProperties"]?.jsonObject
    private val connection = raw["connectionProperties"]?.jsonObject
    private val hardware = raw["hardwareProperties"]?.jsonObject
    val udid: String = hardware?.get("udid")?.jsonPrimitive?.contentOrNull ?: device.udid.ifBlank { device.id }
    val marketingName: String = hardware?.get("marketingName")?.jsonPrimitive?.contentOrNull ?: device.model
    val tunnelAddress: String = connection?.get("tunnelIPAddress")?.jsonPrimitive?.contentOrNull.orEmpty()
    val osVersionNumber: String = properties?.get("osVersionNumber")?.jsonPrimitive?.contentOrNull
        ?.takeIf(String::isNotBlank)
        ?: device.runtime
    val iosMajorVersion: Int? = parseIosMajorVersion(osVersionNumber)
    val requiresWdaForMirror: Boolean = (iosMajorVersion ?: 0) >= 17
    private val companion = AppleCompanion { IdbCompanion.startLocal(udid) }
    @Volatile private var cachedPointSize: Pair<Float, Float>? = null
    @Volatile var lastKnownUnlocked: Boolean? = null
        private set
    @Volatile var idbScreenshotUnsupported: Boolean = requiresWdaForMirror
        private set

    private suspend fun idb(): IdbCompanionClient = companion.client()

    fun liveWdaRoute(): AppleWdaRoute? = AppleWdaRegistry.get(device.id, udid)

    suspend fun probeWda(): AppleWdaRoute? {
        liveWdaRoute()?.let { route ->
            if (AppleWdaClient.probeStatus(route.baseUrl, timeoutMillis = 800) != null) return route
            AppleWdaRegistry.evict(device.id, udid)
        }
        val tunnel = if (tunnelConnected) tunnelAddress else ""
        return AppleWdaClient.findLiveRoute(device.id, udid, tunnel, timeoutMillis = 900)
    }

    /** Queries CoreDevice lock state non-destructively so UI can show Unlock readiness immediately. */
    suspend fun probeLockState(): Boolean? {
        if (!paired || !tunnelConnected) return null
        val payload = runCatchingCancellable {
            commands.read(
                device.id,
                deviceCommand("info", "lockState"),
                timeoutSeconds = 12,
                remember = false,
            )
        }.getOrNull() ?: return lastKnownUnlocked
        val result = runCatching {
            json.parseToJsonElement(payload).jsonObject["result"]?.jsonObject
        }.getOrNull() ?: return lastKnownUnlocked
        val unlocked = result["passcodeRequired"]?.jsonPrimitive?.booleanOrNull == false &&
            result["unlockedSinceBoot"]?.jsonPrimitive?.booleanOrNull == true
        lastKnownUnlocked = unlocked
        return unlocked
    }

    suspend fun screenPointSize(): Pair<Float, Float>? {
        cachedPointSize?.let { return it }
        val route = liveWdaRoute() ?: probeWda() ?: return null
        return AppleWdaClient.windowSize(route.baseUrl)?.also { cachedPointSize = it }
    }

    private val relays = IdbRelays { remotePort, localPort ->
        IdbRelay(idbCompanion ?: error(refusalFor(DeviceOperation.Forward)), udid, remotePort, localPort)
    }

    val developerMode: Boolean =
        properties?.get("developerModeStatus")?.jsonPrimitive?.contentOrNull == "enabled"
    val ddiAvailable: Boolean =
        properties?.get("ddiServicesAvailable")?.jsonPrimitive?.booleanOrNull == true
    val paired: Boolean =
        connection?.get("pairingState")?.jsonPrimitive?.contentOrNull == "paired"
    val tunnelConnected: Boolean =
        connection?.get("tunnelState")?.jsonPrimitive?.contentOrNull == "connected"

    override val capabilities: List<DeviceCapabilityReport>
        get() {
            val wdaActive = liveWdaRoute() != null
            return DeviceOperation.entries.map { operation ->
                when (operation) {
                    DeviceOperation.Discover ->
                        DeviceCapabilityReport(operation, true, null, "CoreDevice")

                    DeviceOperation.Shell ->
                        DeviceCapabilityReport(
                            operation,
                            false,
                            "iOS has no shell. Use the app's own agent, or a specific service instead",
                            "none",
                        )

                    DeviceOperation.Install,
                    DeviceOperation.Uninstall,
                    DeviceOperation.Launch,
                    DeviceOperation.Terminate,
                    DeviceOperation.ListApps,
                    DeviceOperation.ListProcesses,
                    -> appleReport(operation, "CoreDevice")

                    DeviceOperation.Input,
                    DeviceOperation.ViewTree,
                    -> if (wdaActive) {
                        DeviceCapabilityReport(operation, true, null, "WDA")
                    } else {
                        DeviceCapabilityReport(
                            operation,
                            false,
                            "Needs WDA — start WebDriverAgent (reaktor connect ios) for physical iOS UI inspection and touch input",
                            "WDA",
                        )
                    }

                    DeviceOperation.Screenshot -> when {
                        wdaActive -> DeviceCapabilityReport(operation, true, null, "WDA")
                        requiresWdaForMirror || idbScreenshotUnsupported -> DeviceCapabilityReport(
                            operation,
                            false,
                            "Needs WDA — iOS ${iosMajorVersion ?: 17}+ disables legacy screenshotr; start WebDriverAgent for live screen mirror",
                            "WDA",
                        )
                        else -> idbReport(operation)
                    }

                    DeviceOperation.ScreenRecord,
                    DeviceOperation.Crash,
                    DeviceOperation.Files,
                    DeviceOperation.PullFile,
                    DeviceOperation.PushFile,
                    DeviceOperation.Logs,
                    DeviceOperation.LogStream,
                    -> idbReport(operation)

                    DeviceOperation.Forward -> idbReport(operation)

                    DeviceOperation.Reverse ->
                        DeviceCapabilityReport(
                            operation,
                            false,
                            "Apple has no reverse forwarding; the device dials the host instead",
                            "none",
                        )

                    DeviceOperation.ClearData ->
                        DeviceCapabilityReport(
                            operation,
                            false,
                            "Uninstall and reinstall to clear an app's container",
                            "CoreDevice",
                        )

                    DeviceOperation.DeepLink -> if (wdaActive) {
                        DeviceCapabilityReport(operation, true, null, "WDA")
                    } else {
                        idbReport(operation)
                    }

                    DeviceOperation.Debugger -> appleReport(operation, "CoreDevice + lldb")
                    DeviceOperation.Location, DeviceOperation.Permissions -> idbReport(operation)
                    DeviceOperation.Profile -> appleReport(operation, "xctrace")
                    DeviceOperation.Overrides ->
                        DeviceCapabilityReport(
                            operation,
                            false,
                            "Overrides are applied by the in-app agent, not by the host",
                            "reaktor-devtools",
                        )
                }
            }
        }

    /** Everything Apple gates behind pairing, Developer Mode and a mounted developer disk image. */
    private fun appleReport(operation: DeviceOperation, provider: String) = DeviceCapabilityReport(
        operation = operation,
        available = paired && developerMode && ddiAvailable,
        reason = when {
            !paired -> "${device.name} is not paired with this host"
            !developerMode -> "Developer Mode is disabled on ${device.name}"
            !ddiAvailable ->
                "Developer services are not mounted on ${device.name}; connect it in Xcode once to mount the disk image"

            else -> null
        },
        provider = provider,
    )

    /**
     * Operations served by the idb companion over gRPC.
     *
     * Only the companion binary is required — the Python client is not in the chain at all, which
     * removes the most common reason this surface used to report as unavailable on a machine that
     * had everything installed.
     */
    private fun idbReport(operation: DeviceOperation) = DeviceCapabilityReport(
        operation = operation,
        available = paired && developerMode && idbCompanion != null,
        reason = when {
            !paired -> "${device.name} is not paired with this host"
            !developerMode -> "Developer Mode is disabled on ${device.name}"
            idbCompanion == null -> "Install the companion to reach this device: brew install idb-companion"
            else -> null
        },
        provider = "idb-grpc",
    )

    private fun require(operation: DeviceOperation) {
        require(supports(operation)) { refusalFor(operation) }
    }

    override suspend fun shell(command: String): String = error(refusalFor(DeviceOperation.Shell))

    override fun shellLines(command: String): Flow<String> = error(refusalFor(DeviceOperation.Shell))

    override fun logs(): Flow<String> = kotlinx.coroutines.flow.flow {
        require(DeviceOperation.LogStream)
        emitAll(idb().log())
    }

    override suspend fun listApps(): List<String> {
        require(DeviceOperation.ListApps)
        val payload = commands.read(device.id, deviceCommand("info", "apps"))
        val apps = json.parseToJsonElement(payload).jsonObject["result"]?.jsonObject
            ?.get("apps")?.jsonArray.orEmpty()
        return apps.mapNotNull { it.jsonObject["bundleIdentifier"]?.jsonPrimitive?.contentOrNull }.sorted()
    }

    suspend fun bundlePath(applicationId: String): String? {
        require(DeviceOperation.ListApps)
        return parseBundlePath(commands.read(device.id, bundlePathCommand(applicationId)))
    }

    private fun parseBundlePath(payload: String): String? =
        json.parseToJsonElement(payload).jsonObject["result"]?.jsonObject
            ?.get("apps")?.jsonArray?.firstOrNull()
            ?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull

    private fun bundlePathCommand(applicationId: String): List<String> =
        deviceCommand("info", "apps") + listOf("--bundle-id", applicationId)

    suspend fun running(applicationId: String): Boolean? {
        val path = bundlePath(applicationId) ?: return null
        return listProcesses().any { it.name.startsWith(path) }
    }

    override suspend fun listProcesses(): List<DeviceProcess> {
        require(DeviceOperation.ListProcesses)
        return parseProcesses(commands.read(device.id, deviceCommand("info", "processes")))
    }

    private fun parseProcesses(payload: String): List<DeviceProcess> {
        val processes = json.parseToJsonElement(payload).jsonObject["result"]?.jsonObject
            ?.get("runningProcesses")?.jsonArray.orEmpty()
        return processes.mapNotNull { element ->
            val process = element.jsonObject
            val pid = process["processIdentifier"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                ?: return@mapNotNull null
            DeviceProcess(pid, process["executable"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
    }

    override suspend fun install(artifactPath: String) {
        require(DeviceOperation.Install)
        mutate(deviceCommand("install", "app") + artifactPath, timeoutSeconds = 300)
    }

    override suspend fun uninstall(applicationId: String) {
        require(DeviceOperation.Uninstall)
        mutate(deviceCommand("uninstall", "app") + applicationId)
    }

    override suspend fun launch(applicationId: String, arguments: List<String>) {
        require(DeviceOperation.Launch)
        mutate(deviceCommand("process", "launch") + applicationId + arguments, timeoutSeconds = 120)
    }

    override suspend fun terminate(applicationId: String) {
        require(DeviceOperation.Terminate)
        require(DeviceOperation.ListApps)
        commands.mutate(device.id) { run ->
            val path = parseBundlePath(run(bundlePathCommand(applicationId), 60)) ?: return@mutate
            require(DeviceOperation.ListProcesses)
            val processes = parseProcesses(run(deviceCommand("info", "processes"), 60))
            for (process in processes.filter { it.name.startsWith(path) }) {
                run(deviceCommand("process", "terminate") + listOf("--pid", process.pid.toString()), 60)
            }
        }
    }

    private fun deviceCommand(group: String, action: String): List<String> =
        listOf(xcrun, "devicectl", "device", group, action, "--device", device.id)

    private suspend fun mutate(argv: List<String>, timeoutSeconds: Long = 60) {
        commands.mutate(device.id) { run -> run(argv, timeoutSeconds) }
    }

    /**
     * File transfer is not yet on the gRPC path.
     *
     * `pull` and `push` are streaming RPCs whose chunking the companion versions disagree about,
     * and getting that wrong corrupts a file silently. Listing works over gRPC today; transfer
     * says what it needs rather than risking that.
     */
    override suspend fun pull(remotePath: String): ByteArray =
        error("Apple file transfer over gRPC is not implemented; read the container through the app's agent")

    override suspend fun push(bytes: ByteArray, remotePath: String): Unit =
        error("Apple file transfer over gRPC is not implemented; write through the app's agent")

    /** Directory listing inside an app container, over gRPC. */
    suspend fun list(applicationId: String, path: String): List<String> {
        require(DeviceOperation.Files)
        return idb().list(applicationId, path)
    }

    /** Crash reports the target recorded, which is the read Apple gives no other way to take. */
    suspend fun crashes(applicationId: String = ""): List<IdbProto.CrashLogInfo> {
        require(DeviceOperation.Crash)
        return idb().crashes(applicationId)
    }

    suspend fun crash(name: String): String {
        require(DeviceOperation.Crash)
        return idb().crash(name)
    }

    /** The accessibility tree, preferring WDA XML over CoreDevice when live and falling back to idb JSON. */
    suspend fun accessibilityTree(): String {
        val wda = liveWdaRoute() ?: probeWda()
        if (wda != null) {
            return AppleWdaClient.sourceXml(wda.baseUrl, timeoutSeconds = 15)
                ?: error("WebDriverAgent did not return an accessibility hierarchy for ${device.name}")
        }
        require(DeviceOperation.ViewTree)
        return idb().accessibilityInfo(nested = true)
    }

    /** Parsed external accessibility hierarchy using WDA XML when active, or idb JSON otherwise. */
    suspend fun accessibilitySnapshot(): DeviceViewSnapshot {
        val wda = liveWdaRoute() ?: probeWda()
        if (wda != null) {
            return AppleWdaClient.verifiedHierarchy(wda.baseUrl, timeoutSeconds = 15)
                ?: error("WebDriverAgent did not return a parseable UI hierarchy for ${device.name}")
        }
        require(DeviceOperation.ViewTree)
        return DeviceInspection.viewTree(DeviceTransport.Idb, idb().accessibilityInfo(nested = true))
    }

    override suspend fun screenshot(): ByteArray {
        val wda = liveWdaRoute() ?: probeWda()
        if (wda != null) {
            val png = runCatchingCancellable { AppleWdaClient.screenshotPng(wda.baseUrl) }.getOrNull()
            if (png != null && png.isNotEmpty()) return png
        }
        if (requiresWdaForMirror || idbScreenshotUnsupported) {
            idbScreenshotUnsupported = true
            error(
                "Needs WDA — iOS ${iosMajorVersion ?: 17}+ disables legacy screenshotr. " +
                    "Unlock the device, allow UI Automation, and start WebDriverAgent.",
            )
        }
        require(DeviceOperation.Screenshot)
        return try {
            idb().screenshot()
        } catch (failure: Throwable) {
            val msg = failure.message.orEmpty()
            if (
                "screenshotr" in msg.lowercase() ||
                "0x-17ffffde" in msg.lowercase() ||
                "service is invalid" in msg.lowercase()
            ) {
                idbScreenshotUnsupported = true
                error("Needs WDA — legacy screenshotr is unavailable. Unlock the device, allow UI Automation, and start WebDriverAgent.")
            }
            throw failure
        }
    }

    override suspend fun input(event: DeviceInput) {
        val wda = liveWdaRoute() ?: probeWda()
        if (wda != null) {
            val ok = when (event.kind) {
                InputKind.Tap -> AppleWdaClient.tap(wda.baseUrl, event.x, event.y)
                InputKind.Swipe -> AppleWdaClient.swipe(
                    wda.baseUrl,
                    event.x,
                    event.y,
                    event.endX,
                    event.endY,
                    if (event.durationMillis > 0) event.durationMillis else 300,
                )
                InputKind.Home -> AppleWdaClient.pressHome(wda.baseUrl)
                InputKind.Text -> AppleWdaClient.sendKeys(wda.baseUrl, event.text)
                InputKind.Key -> when (event.keyCode.uppercase()) {
                    "KEYCODE_ENTER", "ENTER" -> AppleWdaClient.sendKeys(wda.baseUrl, "\n")
                    "KEYCODE_DEL", "BACKSPACE" -> AppleWdaClient.sendKeys(wda.baseUrl, "\b")
                    else -> false
                }
                InputKind.Back -> error("iOS has no system back button; drive the app's own navigation")
            }
            if (ok) return
            error("WebDriverAgent rejected ${event.kind.name} on ${device.name}")
        }
        require(DeviceOperation.Input)
        val client = idb()
        when (event.kind) {
            InputKind.Tap -> client.tap(event.x.toDouble(), event.y.toDouble())
            InputKind.Swipe -> client.swipe(
                event.x.toDouble(),
                event.y.toDouble(),
                event.endX.toDouble(),
                event.endY.toDouble(),
                if (event.durationMillis > 0) event.durationMillis / 1000.0 else 0.3,
            )

            InputKind.Home -> client.pressButton(IdbProto.HIDEvent.HIDButtonType.HOME)
            InputKind.Key, InputKind.Text ->
                error("Text and key injection need a keyboard event map that is not wired yet")

            InputKind.Back -> error("iOS has no system back button; drive the app's own navigation")
        }
    }

    override suspend fun openUrl(url: String) {
        val wda = liveWdaRoute() ?: probeWda()
        if (wda != null && AppleWdaClient.openUrl(wda.baseUrl, url)) return
        require(DeviceOperation.DeepLink)
        idb().openUrl(url)
    }

    suspend fun openUrl(applicationId: String, url: String) {
        require(DeviceOperation.Launch)
        mutate(
            deviceCommand("process", "launch") + listOf("--payload-url", url, applicationId),
            timeoutSeconds = 120,
        )
    }

    suspend fun setLocation(latitude: Double, longitude: Double) {
        require(DeviceOperation.Location)
        idb().setLocation(latitude, longitude)
    }

    /**
     * usbmux forwarding through idb.
     *
     * This is the Apple equivalent of `adb forward`, and it is what puts the in-app agent's
     * loopback listener in reach of the workbench on a physical device.
     */
    override suspend fun forward(localPort: Int, remote: RemoteSocket): Int {
        require(DeviceOperation.Forward)
        val port = when (remote) {
            is RemoteSocket.Tcp -> remote.port
            else -> error("Apple forwarding addresses a TCP port; there are no abstract sockets")
        }
        return relays.forward(port, localPort)
    }

    override suspend fun removeForward(localPort: Int) {
        relays.remove(localPort)
    }

    override fun close() {
        relays.close()
        companion.close()
    }
}

private val AppleOsVersionPattern = Regex(
    """(?:iOS|iPadOS|tvOS|watchOS|visionOS)\s+(\d{1,3})(?:\.\d+)*""",
    RegexOption.IGNORE_CASE,
)
private val LeadingMajorVersionPattern = Regex("""^\s*(\d{1,3})(?:\.\d+)*\b""")

internal fun parseIosMajorVersion(osVersion: String?): Int? {
    val raw = osVersion?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val osMatch = AppleOsVersionPattern.find(raw)?.groupValues?.get(1)?.toIntOrNull()
    if (osMatch != null) return osMatch
    return LeadingMajorVersionPattern.find(raw)?.groupValues?.get(1)?.toIntOrNull()
}
