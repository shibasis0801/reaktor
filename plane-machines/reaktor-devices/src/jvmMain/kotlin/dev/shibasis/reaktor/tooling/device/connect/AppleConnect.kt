package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.tooling.device.AppleDeviceCommands
import dev.shibasis.reaktor.tooling.device.CommandRunner
import dev.shibasis.reaktor.tooling.device.IdbRelay
import dev.shibasis.reaktor.tooling.idb.IdbCompanion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource

data class CoreDeviceCandidate(
    val coreDeviceId: String,
    val udid: String,
    val name: String,
    val marketingName: String,
    val osVersion: String,
    val tunnelState: String,
    val pairingState: String,
) {
    val deviceKey: String get() = "idb:$coreDeviceId"

    fun matches(selector: String): Boolean {
        val raw = selector.trim()
        val bare = if (raw.startsWith("idb:", ignoreCase = true)) raw.substring(4) else raw
        if (bare.isEmpty()) return false
        return coreDeviceId.equals(bare, ignoreCase = true) ||
            (udid.isNotBlank() && udid.equals(bare, ignoreCase = true))
    }
}

/** Local physical iPhone connection workflow driven by [PhoneConnectMachine] over CoreDevice and WebDriverAgent. */
class AppleConnect(
    private val xcrunPath: () -> String? = { CommandRunner.locate("xcrun") },
    private val xcodebuildPath: () -> String? = { CommandRunner.locate("xcodebuild") },
    private val runDevicectlJson: suspend (String?, List<String>, Long) -> String = { deviceId, args, timeout ->
        val tool = xcrunPath() ?: error("Xcode command line tools (xcrun) are not installed.")
        AppleDeviceCommands.Shared.read(deviceId, listOf(tool, "devicectl") + args, timeoutSeconds = timeout, remember = false)
    },
    private val wdaClient: AppleWdaClient = AppleWdaClient,
) {
    private val parser = Json { ignoreUnknownKeys = true }

    suspend fun connect(
        selected: String?,
        onProgress: (ConnectStage, String) -> Unit = { _, _ -> },
    ): ConnectReport {
        val started = System.nanoTime()
        val machine = MachineInstance(PhoneConnectMachine)
        val checks = mutableListOf<ConnectCheck>()
        var reportedDevice = selected.orEmpty()
        var reportedKey = ""
        var reportedCoreId = ""
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        fun blocked(detail: String): ConnectReport.NeedsAction {
            val blockedAt = machine.state
            machine.tryFire(PhoneConnectMachine.blocked)
            return ConnectReport.NeedsAction("ios", reportedDevice, reportedKey, reportedCoreId, blockedAt, checks.toList(), detail, elapsed())
        }

        return runCatchingCancellable {
            onProgress(ConnectStage.Discover, "Scanning CoreDevice physical iPhones…")
            if (xcrunPath() == null) {
                return@runCatchingCancellable blocked("Xcode command line tools are not installed. Install Xcode and run xcode-select --install.")
            }
            val listPayload = runDevicectlJson(null, listOf("list", "devices"), LIST_TIMEOUT_SECONDS)
            val candidate = selectCandidate(parsePhysicalIphones(listPayload), selected)
                ?: return@runCatchingCancellable blocked(selectionDetail(parsePhysicalIphones(listPayload), selected))
            reportedCoreId = candidate.coreDeviceId
            reportedKey = candidate.deviceKey
            reportedDevice = candidate.udid.ifBlank { candidate.coreDeviceId }
            machine.fire(PhoneConnectMachine.trusted)
            onProgress(ConnectStage.Trust, "Checking host pairing & trust for ${candidate.name}…")

            val detailsPayload = runDevicectlJson(
                candidate.coreDeviceId,
                listOf("device", "info", "details", "--device", candidate.coreDeviceId),
                DETAILS_TIMEOUT_SECONDS,
            )
            val details = parseResultObject(detailsPayload)
                ?: return@runCatchingCancellable blocked("CoreDevice did not return device details for ${candidate.name}. Unlock the iPhone and verify USB connection.")
            val hardware = details["hardwareProperties"] as? JsonObject
            val connection = details["connectionProperties"] as? JsonObject
            val properties = details["deviceProperties"] as? JsonObject
            val udid = hardware?.text("udid").orEmpty().ifBlank { candidate.udid }
            if (candidate.udid.isNotBlank() && udid.isNotBlank() && !candidate.udid.equals(udid, ignoreCase = true)) {
                return@runCatchingCancellable blocked("CoreDevice hardware UDID changed during inspection; retry connect.")
            }
            if (udid.isNotBlank()) reportedDevice = udid

            if (connection?.text("pairingState") != "paired") {
                return@runCatchingCancellable blocked("Unlock the iPhone, approve Trust This Computer and enter its passcode on the phone.")
            }
            machine.fire(PhoneConnectMachine.developer)
            onProgress(ConnectStage.DeveloperMode, "Checking Developer Mode…")

            if (properties?.text("developerModeStatus") != "enabled") {
                return@runCatchingCancellable blocked("Enable Settings → Privacy & Security → Developer Mode on the iPhone, including its restart and confirmation.")
            }
            machine.fire(PhoneConnectMachine.tunnelled)
            onProgress(ConnectStage.Tunnel, "Verifying CoreDevice tunnel & Developer Disk Image…")

            val tunnelAddress = connection.text("tunnelIPAddress")
            val ddiAvailable = properties["ddiServicesAvailable"]?.jsonPrimitive?.booleanOrNull == true
            if (connection.text("tunnelState") != "connected" || !ddiAvailable || tunnelAddress.isBlank()) {
                return@runCatchingCancellable blocked("The iPhone's developer tunnel or disk services are unavailable. Unlock it and verify its Xcode Devices connection.")
            }
            checks += ConnectCheck("transport", "Paired physical iPhone (${candidate.marketingName.ifBlank { candidate.name }}); Developer Mode, disk services and CoreDevice tunnel are live", ConnectStage.Tunnel)
            machine.fire(PhoneConnectMachine.unlocked)
            onProgress(ConnectStage.Unlock, "Checking iPhone lock state…")

            val lockPayload = runDevicectlJson(
                candidate.coreDeviceId,
                listOf("device", "info", "lockState", "--device", candidate.coreDeviceId),
                LOCK_TIMEOUT_SECONDS,
            )
            val lock = parseResultObject(lockPayload)
            val unlocked = lock?.get("passcodeRequired")?.jsonPrimitive?.booleanOrNull == false &&
                lock["unlockedSinceBoot"]?.jsonPrimitive?.booleanOrNull == true
            if (!unlocked) {
                return@runCatchingCancellable blocked("Unlock iPhone & tap Allow on UI Automation prompt — enter passcode and keep it awake, then retry.")
            }
            checks += ConnectCheck("unlock", "iPhone reports passcode not required and unlocked since boot", ConnectStage.Unlock)
            machine.fire(PhoneConnectMachine.driving)
            onProgress(ConnectStage.Driver, "Connecting WebDriverAgent over HTTP/1.1…")

            val routeResult = ensureWdaRoute(
                coreDeviceId = candidate.coreDeviceId,
                udid = udid.ifBlank { candidate.coreDeviceId },
                osVersion = properties.text("osVersionNumber").ifBlank { candidate.osVersion },
                tunnelAddress = tunnelAddress,
                checks = checks,
                onProgress = onProgress,
            )
            val route = when (routeResult) {
                is DriverOutcome.Ready -> routeResult.route
                is DriverOutcome.Starting -> {
                    machine.fire(PhoneConnectMachine.starting)
                    return@runCatchingCancellable ConnectReport.DriverStarting(
                        platform = "ios",
                        device = reportedDevice,
                        deviceKey = reportedKey,
                        coreDeviceId = reportedCoreId,
                        checks = checks.toList(),
                        detail = routeResult.detail,
                        elapsedMillis = elapsed(),
                    )
                }
                is DriverOutcome.Blocked -> return@runCatchingCancellable blocked(routeResult.detail)
            }
            machine.fire(PhoneConnectMachine.reading)
            onProgress(ConnectStage.Hierarchy, "Reading live UI hierarchy from WebDriverAgent…")

            if (wdaClient.isLocked(route.baseUrl) == true) {
                return@runCatchingCancellable blocked("Unlock iPhone & tap Allow on UI Automation prompt — WebDriverAgent reports the screen is locked.")
            }
            val hierarchy = wdaClient.verifiedHierarchy(route.baseUrl, timeoutSeconds = HIERARCHY_TIMEOUT_SECONDS)
                ?: return@runCatchingCancellable blocked(
                    "Unlock iPhone & tap Allow on UI Automation prompt (or enable Settings → Developer → Enable UI Automation), then retry.",
                )
            checks += ConnectCheck(
                "automation",
                "WebDriverAgent returned a live hierarchy (${hierarchy.elements.size} elements; UI content omitted)",
                ConnectStage.Hierarchy,
            )
            AppleWdaRegistry.register(route)
            machine.fire(PhoneConnectMachine.ready)
            onProgress(ConnectStage.Ready, "iPhone connected")
            ConnectReport.Connected(
                platform = "ios",
                device = reportedDevice,
                deviceKey = reportedKey,
                coreDeviceId = reportedCoreId,
                route = route,
                checks = checks.toList(),
                elapsedMillis = elapsed(),
            )
        }.getOrElse { failure ->
            blocked(failure.message.orEmpty().take(1500).ifBlank { "iPhone connection failed" })
        }
    }

    private suspend fun ensureWdaRoute(
        coreDeviceId: String,
        udid: String,
        osVersion: String,
        tunnelAddress: String,
        checks: MutableList<ConnectCheck>,
        onProgress: (ConnectStage, String) -> Unit,
    ): DriverOutcome {
        wdaClient.findLiveRoute(coreDeviceId, udid, tunnelAddress, timeoutMillis = 1_000)?.let { existing ->
            checks += ConnectCheck("driver", "Reusing active WebDriverAgent session on port ${existing.port}", ConnectStage.Driver)
            return DriverOutcome.Ready(existing)
        }
        val xcodebuild = xcodebuildPath()
            ?: return DriverOutcome.Blocked("xcodebuild is not available on PATH. Install Xcode command line tools.")
        val xctestrun = locateXctestrun(osVersion)
            ?: return DriverOutcome.Blocked(
                "No prebuilt physical WebDriverAgent is available in the pinned runner cache. " +
                    "Prepare the iOS driver once; connect will not start a build.",
            )
        val port = wdaClient.wdaPortFor(udid)
        val mjpegPort = wdaClient.mjpegPortFor(port)
        val mutex = launchLocks.computeIfAbsent(udid) { Mutex() }
        val launch = mutex.withLock {
            wdaClient.findLiveRoute(coreDeviceId, udid, tunnelAddress, timeoutMillis = 800)?.let { existing ->
                checks += ConnectCheck("driver", "Reusing active WebDriverAgent session on port ${existing.port}", ConnectStage.Driver)
                return DriverOutcome.Ready(existing)
            }
            onProgress(ConnectStage.Driver, "Launching prebuilt WebDriverAgent on port $port…")
            val copied = prepareXctestrunCopy(xctestrun, udid, port, mjpegPort)
            launchDetachedXctest(xcodebuild, copied, udid)
        }
        checks += ConnectCheck("driver", "XCTest starting from prebuilt WebDriverAgent (pid ${launch.pid})", ConnectStage.Driver)
        val usbForwardCandidates = ensureUsbWdaRelays(udid, port)
        val ready = withTimeoutOrNull(DRIVER_START_TIMEOUT_MILLIS) {
            var found = wdaClient.findLiveRoute(coreDeviceId, udid, tunnelAddress, timeoutMillis = 1_000, extraCandidates = usbForwardCandidates)
            while (found == null) {
                val exitFailure = checkExitedProcess(launch)
                if (exitFailure != null) return@withTimeoutOrNull DriverOutcome.Blocked(exitFailure)
                delay(250)
                found = wdaClient.findLiveRoute(coreDeviceId, udid, tunnelAddress, timeoutMillis = 1_000, extraCandidates = usbForwardCandidates)
            }
            DriverOutcome.Ready(found)
        }
        return ready ?: DriverOutcome.Starting(
            "Unlock iPhone & tap Allow on UI Automation prompt — XCTest is starting WebDriverAgent; retry shortly.",
        )
    }

    private fun ensureUsbWdaRelays(udid: String, primaryPort: Int): List<Pair<String, Int>> {
        val companion = IdbCompanion.locate() ?: return emptyList()
        val ports = listOf(primaryPort, 8100).distinct()
        return ports.mapNotNull { remotePort ->
            val key = "$udid:$remotePort"
            val relay = usbRelays.compute(key) { _, existing ->
                if (existing != null && existing.open) existing
                else runCatching { IdbRelay(companion, udid, remotePort, 0) }.getOrNull()
            } ?: return@mapNotNull null
            "http://127.0.0.1:${relay.localPort}" to remotePort
        }
    }

    private fun parseResultObject(payload: String): JsonObject? {
        val root = runCatching { parser.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
        val outcome = (root["info"] as? JsonObject)?.text("outcome")
        if (outcome != null && outcome != "success") {
            error("iPhone developer connection failed: ${root["error"] ?: root["info"]}")
        }
        return root["result"] as? JsonObject
    }

    private fun selectCandidate(candidates: List<CoreDeviceCandidate>, selected: String?): CoreDeviceCandidate? {
        val matches = if (selected.isNullOrBlank()) {
            val present = candidates.filter { it.tunnelState == "connected" || it.tunnelState == "disconnected" }
            present.filter { it.tunnelState == "connected" }.ifEmpty { present }
        } else {
            candidates.filter { it.matches(selected) }
        }
        return matches.singleOrNull()
    }

    private fun selectionDetail(candidates: List<CoreDeviceCandidate>, selected: String?): String {
        val matches = if (selected.isNullOrBlank()) {
            candidates.filter { it.tunnelState == "connected" || it.tunnelState == "disconnected" }
        } else {
            candidates.filter { it.matches(selected) }
        }
        return when {
            matches.isEmpty() && !selected.isNullOrBlank() ->
                "No physical iPhone matches '$selected'. Connected candidates: ${candidates.filter { it.tunnelState != "unavailable" }.joinToString { "${it.name} (${it.coreDeviceId})" }.ifBlank { "none" }}."
            matches.isEmpty() ->
                "No matching physical ios phone. Connect USB, unlock it and approve the host's trust/debugging prompt."
            else ->
                "Multiple physical phones: ${matches.joinToString { it.udid.ifBlank { it.coreDeviceId } }}. Select one with --device ID."
        }
    }

    private sealed interface DriverOutcome {
        data class Ready(val route: AppleWdaRoute) : DriverOutcome
        data class Starting(val detail: String) : DriverOutcome
        data class Blocked(val detail: String) : DriverOutcome
    }

    private data class LaunchedDriver(val pid: Long, val udid: String, val logFile: File)

    companion object {
        private val launchLocks = ConcurrentHashMap<String, Mutex>()
        private val activeProcesses = ConcurrentHashMap<String, LaunchedDriver>()
        private val usbRelays = ConcurrentHashMap<String, IdbRelay>()

        private const val LIST_TIMEOUT_SECONDS = 15L
        private const val DETAILS_TIMEOUT_SECONDS = 90L
        private const val LOCK_TIMEOUT_SECONDS = 15L
        private const val HIERARCHY_TIMEOUT_SECONDS = 60L
        private const val DRIVER_START_TIMEOUT_MILLIS = 30_000L

        internal fun parsePhysicalIphones(payload: String): List<CoreDeviceCandidate> {
            val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return emptyList()
            val devices = (root["result"] as? JsonObject)?.get("devices") as? JsonArray ?: return emptyList()
            return devices.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val hardware = obj["hardwareProperties"] as? JsonObject ?: return@mapNotNull null
                val connection = obj["connectionProperties"] as? JsonObject ?: return@mapNotNull null
                val properties = obj["deviceProperties"] as? JsonObject
                if (hardware.text("reality") != "physical" || hardware.text("deviceType") != "iPhone") {
                    return@mapNotNull null
                }
                val id = obj.text("identifier").takeIf(String::isNotBlank) ?: return@mapNotNull null
                CoreDeviceCandidate(
                    coreDeviceId = id,
                    udid = hardware.text("udid"),
                    name = properties?.text("name").orEmpty().ifBlank { hardware.text("marketingName").ifBlank { id } },
                    marketingName = hardware.text("marketingName"),
                    osVersion = properties?.text("osVersionNumber").orEmpty(),
                    tunnelState = connection.text("tunnelState"),
                    pairingState = connection.text("pairingState"),
                )
            }
        }

        internal fun locateXctestrun(
            osVersion: String,
            searchRoots: List<File> = defaultRunnerCacheRoots(),
        ): File? {
            val files = searchRoots
                .filter { it.isDirectory }
                .flatMap { root ->
                    root.walkTopDown()
                        .maxDepth(6)
                        .filter { file ->
                            file.isFile &&
                                file.extension == "xctestrun" &&
                                "iphoneos" in file.name &&
                                !file.name.startsWith("reaktor-connect-")
                        }
                        .toList()
                }
                .distinctBy { it.canonicalPath }
            if (files.isEmpty()) return null
            val exactVersion = osVersion.trim().takeIf(String::isNotBlank)
            val versionMatched = if (exactVersion != null) {
                files.filter { file -> file.path.contains("ios$exactVersion", ignoreCase = true) }
            } else {
                emptyList()
            }
            val pool = versionMatched.ifEmpty { files }
            return pool.maxByOrNull { it.lastModified() }
        }

        private fun defaultRunnerCacheRoots(): List<File> = buildList {
            CommandRunner.locate("maestro-runner")?.let { runner ->
                runCatching { File(runner).canonicalFile.parentFile?.parentFile?.resolve("cache") }.getOrNull()?.let(::add)
            }
            val home = System.getProperty("user.home").orEmpty()
            if (home.isNotBlank()) {
                add(File(home, ".maestro-runner/cache"))
                add(File(home, ".maestro-runner/maestro-runner/cache"))
            }
        }.distinctBy { it.absolutePath }

        internal suspend fun prepareXctestrunCopy(
            source: File,
            udid: String,
            wdaPort: Int,
            mjpegPort: Int,
        ): File = withContext(Dispatchers.IO) {
            val safeUdid = udid.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val output = File(source.parentFile, "reaktor-connect-$safeUdid.xctestrun")
            val plutil = CommandRunner.locate("plutil")
            if (plutil != null) {
                CommandRunner.run(listOf(plutil, "-convert", "xml1", "-o", output.absolutePath, source.absolutePath), timeoutSeconds = 10)
                    .requireSuccess("plutil convert xctestrun")
            } else {
                source.copyTo(output, overwrite = true)
            }
            val updated = injectWdaPortsIntoXmlPlist(output.readText(), wdaPort, mjpegPort)
            output.writeText(updated)
            output
        }

        internal fun injectWdaPortsIntoXmlPlist(xml: String, wdaPort: Int, mjpegPort: Int): String {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
            val rootDict = firstChildElement(doc.documentElement, "dict")
                ?: error("Malformed xctestrun plist: missing root dict")
            for (targetDict in plistDictValues(rootDict)) {
                val isUiTest = plistEntryValue(targetDict, "IsUITestBundle")?.tagName == "true"
                if (!isUiTest) continue
                val envDict = plistEntryValue(targetDict, "EnvironmentVariables")
                    ?: appendPlistDict(doc, targetDict, "EnvironmentVariables")
                upsertPlistString(doc, envDict, "USE_PORT", wdaPort.toString())
                upsertPlistString(doc, envDict, "MJPEG_SERVER_PORT", mjpegPort.toString())
            }
            val writer = java.io.StringWriter()
            TransformerFactory.newInstance().newTransformer().transform(DOMSource(doc), StreamResult(writer))
            return writer.toString()
        }

        private fun launchDetachedXctest(xcodebuild: String, xctestrun: File, udid: String): LaunchedDriver {
            val existing = activeProcesses[udid]
            if (existing != null && ProcessHandle.of(existing.pid).map { it.isAlive }.orElse(false)) {
                return existing
            }
            val stateDir = privateStateDir()
            val safeUdid = udid.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val logFile = File(stateDir, "ios-$safeUdid.log")
            val process = ProcessBuilder(
                xcodebuild,
                "test-without-building",
                "-xctestrun",
                xctestrun.absolutePath,
                "-destination",
                "platform=iOS,id=$udid",
                "-parallel-testing-enabled",
                "NO",
            )
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .redirectOutput(logFile)
                .redirectErrorStream(true)
                .start()
            val launched = LaunchedDriver(process.pid(), udid, logFile)
            activeProcesses[udid] = launched
            return launched
        }

        private fun checkExitedProcess(launched: LaunchedDriver): String? {
            val alive = ProcessHandle.of(launched.pid).map { it.isAlive }.orElse(false)
            if (alive) return null
            activeProcesses.remove(launched.udid, launched)
            val tail = runCatching {
                val bytes = launched.logFile.takeIf(File::isFile)?.readBytes() ?: ByteArray(0)
                val slice = if (bytes.size > 16_384) bytes.copyOfRange(bytes.size - 16_384, bytes.size) else bytes
                slice.decodeToString().lowercase()
            }.getOrDefault("")
            return if ("0xe8008011" in tail || "provisioning profile has expired" in tail) {
                "The prebuilt WebDriverAgent provisioning profile expired. Rebuild the iOS driver with a valid development provisioning profile and retry."
            } else {
                "XCTest exited before WebDriverAgent became available. Check Xcode signing and device trust, then retry."
            }
        }

        private fun privateStateDir(): File {
            val user = System.getProperty("user.name").orEmpty().replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "user" }
            val dir = File(System.getProperty("java.io.tmpdir"), "reaktor-connect-$user")
            if (!dir.exists()) {
                runCatching {
                    Files.createDirectories(
                        dir.toPath(),
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
                    )
                }.onFailure { dir.mkdirs() }
            }
            return dir
        }

        private fun firstChildElement(parent: Node, tagName: String): Element? {
            for (i in 0 until parent.childNodes.length) {
                val child = parent.childNodes.item(i) as? Element ?: continue
                if (child.tagName == tagName) return child
            }
            return null
        }

        private fun plistDictValues(dict: Element): List<Element> {
            val values = mutableListOf<Element>()
            var expectValue = false
            for (i in 0 until dict.childNodes.length) {
                val child = dict.childNodes.item(i) as? Element ?: continue
                if (child.tagName == "key") {
                    expectValue = true
                } else if (expectValue) {
                    if (child.tagName == "dict") values += child
                    expectValue = false
                }
            }
            return values
        }

        private fun plistEntryValue(dict: Element, key: String): Element? {
            var matched = false
            for (i in 0 until dict.childNodes.length) {
                val child = dict.childNodes.item(i) as? Element ?: continue
                if (child.tagName == "key") {
                    matched = child.textContent == key
                } else if (matched) {
                    return child
                }
            }
            return null
        }

        private fun appendPlistDict(doc: Document, parentDict: Element, key: String): Element {
            val keyEl = doc.createElement("key").apply { textContent = key }
            val dictEl = doc.createElement("dict")
            parentDict.appendChild(keyEl)
            parentDict.appendChild(dictEl)
            return dictEl
        }

        private fun upsertPlistString(doc: Document, dict: Element, key: String, value: String) {
            val existing = plistEntryValue(dict, key)
            if (existing != null) {
                existing.textContent = value
                return
            }
            dict.appendChild(doc.createElement("key").apply { textContent = key })
            dict.appendChild(doc.createElement("string").apply { textContent = value })
        }

        private fun JsonObject.text(name: String): String =
            (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()
    }
}
