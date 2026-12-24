package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.state.MachineInstance
import dev.shibasis.reaktor.tooling.device.CommandRunner
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/** Local physical Android connection workflow driven by [PhoneConnectMachine] over ADB and UIAutomator. */
class AndroidConnect(
    private val adbPath: () -> String? = ::locateAdb,
    private val runCommand: suspend (List<String>, Long) -> String = { argv, timeout ->
        CommandRunner.run(argv, timeout).requireSuccess("adb")
    },
    private val httpClient: AppleWdaClient = AppleWdaClient,
) {
    suspend fun connect(
        selected: String?,
        onProgress: (ConnectStage, String) -> Unit = { _, _ -> },
    ): ConnectReport {
        val started = System.nanoTime()
        val machine = MachineInstance(PhoneConnectMachine)
        val checks = mutableListOf<ConnectCheck>()
        var reportedDevice = selected.orEmpty()
        var reportedKey = ""
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        fun blocked(detail: String): ConnectReport.NeedsAction {
            val blockedAt = machine.state
            machine.tryFire(PhoneConnectMachine.blocked)
            return ConnectReport.NeedsAction("android", reportedDevice, reportedKey, "", blockedAt, checks.toList(), detail, elapsed())
        }

        return runCatchingCancellable {
            onProgress(ConnectStage.Discover, "Scanning ADB devices…")
            val adb = adbPath() ?: return@runCatchingCancellable blocked("adb is not installed or not on PATH. Install Android platform-tools.")
            val rawDevices = runCommand(listOf(adb, "devices", "-l"), 10)
            val allPhysical = rawDevices.lineSequence()
                .map { it.trim().split(Regex("\\s+")) }
                .filter { fields ->
                    fields.size >= 2 &&
                        fields[0] != "List" &&
                        !fields[0].startsWith("emulator-") &&
                        (fields.drop(2).any { it.startsWith("usb:") } || fields[0].contains(':'))
                }
                .toList()
            val bareSelected = selected?.trim()?.removePrefix("adb:")?.takeIf(String::isNotBlank)
            val matching = allPhysical.filter { bareSelected == null || it[0] == bareSelected }
            val usbPreferred = if (bareSelected == null && matching.size > 1) {
                matching.filter { fields -> fields.drop(2).any { it.startsWith("usb:") } }.ifEmpty { matching }
            } else {
                matching
            }
            if (usbPreferred.size != 1) {
                val msg = if (usbPreferred.isEmpty()) {
                    "No matching physical android phone. Connect USB, unlock it and approve USB debugging."
                } else {
                    "Multiple physical phones: ${usbPreferred.joinToString { it[0] }}. Select one with --device ID."
                }
                return@runCatchingCancellable blocked(msg)
            }
            val serial = usbPreferred.single()[0]
            val usbState = usbPreferred.single()[1]
            reportedDevice = serial
            reportedKey = "adb:$serial"
            machine.fire(PhoneConnectMachine.trusted)
            onProgress(ConnectStage.Trust, "Verifying USB debugging authorization for $serial…")
            if (usbState != "device") {
                return@runCatchingCancellable blocked("Unlock the Android phone and approve USB debugging RSA prompt ($usbState).")
            }
            machine.fire(PhoneConnectMachine.developer)
            onProgress(ConnectStage.DeveloperMode, "USB debugging enabled")
            machine.fire(PhoneConnectMachine.tunnelled)
            onProgress(ConnectStage.Tunnel, "ADB transport active ($serial)")
            checks += ConnectCheck("transport", "Authorized physical Android device ($serial)", ConnectStage.Tunnel)
            machine.fire(PhoneConnectMachine.unlocked)
            onProgress(ConnectStage.Unlock, "Checking screen lock state…")

            runCommand(listOf(adb, "-s", serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP"), 7)
            val policy = runCommand(listOf(adb, "-s", serial, "shell", "dumpsys", "window", "policy"), 7)
            if (LOCKED_PATTERN.containsMatchIn(policy)) {
                return@runCatchingCancellable blocked("Enter the Android phone's PIN/passcode on the phone, then run connect again.")
            }
            if (!UNLOCKED_PATTERN.containsMatchIn(policy)) {
                return@runCatchingCancellable blocked("Android did not report its lock state; unlock the phone and retry.")
            }
            checks += ConnectCheck("unlock", "Phone reports no lock screen", ConnectStage.Unlock)
            machine.fire(PhoneConnectMachine.driving)
            onProgress(ConnectStage.Driver, "Checking Android automation driver…")

            val uia2Report = tryConnectUiAutomator2(adb, serial, reportedDevice, reportedKey, machine, checks, ::elapsed, onProgress)
            if (uia2Report != null) return@runCatchingCancellable uia2Report

            // Fallback: authorized, unlocked ADB devices natively support uiautomator dump, screencap, and input.
            onProgress(ConnectStage.Hierarchy, "Reading live UI hierarchy via ADB uiautomator…")
            if (machine.state == ConnectStage.Driver) {
                machine.fire(PhoneConnectMachine.reading)
            }
            val dumpedXml = dumpHierarchyViaAdb(adb, serial)
            if (dumpedXml == null) {
                return@runCatchingCancellable blocked("ADB is authorized on $serial, but uiautomator did not return a live UI hierarchy. Keep the phone unlocked and retry.")
            }
            checks += ConnectCheck("driver", "ADB direct transport ready on $serial", ConnectStage.Driver)
            checks += ConnectCheck("automation", "ADB uiautomator returned a live hierarchy (${dumpedXml.length} characters; UI content omitted)", ConnectStage.Hierarchy)
            machine.fire(PhoneConnectMachine.ready)
            onProgress(ConnectStage.Ready, "Android phone connected")
            ConnectReport.Connected(
                platform = "android",
                device = reportedDevice,
                deviceKey = reportedKey,
                checks = checks.toList(),
                detail = "Android ADB transport, unlock, screen mirror, and live UI hierarchy ready.",
                elapsedMillis = elapsed(),
            )
        }.getOrElse { failure ->
            blocked(failure.message.orEmpty().take(1500).ifBlank { "Android connection failed" })
        }
    }

    private suspend fun tryConnectUiAutomator2(
        adb: String,
        serial: String,
        reportedDevice: String,
        reportedKey: String,
        machine: MachineInstance<ConnectStage>,
        checks: MutableList<ConnectCheck>,
        elapsed: () -> Long,
        onProgress: (ConnectStage, String) -> Unit,
    ): ConnectReport? {
        val forwards = runCatchingCancellable {
            runCommand(listOf(adb, "forward", "--list"), 7)
        }.getOrNull().orEmpty().lineSequence().map { it.split(' ') }
        val localPort = forwards.firstOrNull { it.size == 3 && it[0] == serial && it[2] == "tcp:6790" }
            ?.get(1)?.removePrefix("tcp:")
            ?: runCatchingCancellable {
                runCommand(listOf(adb, "-s", serial, "forward", "tcp:0", "tcp:6790"), 7).trim()
            }.getOrNull()
        val validPort = localPort?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val baseUrl = "http://127.0.0.1:$validPort"

        var statusOk = httpClient.requestJson("$baseUrl/status", timeoutMillis = 1_200) != null
        if (!statusOk) {
            val installed = runCatchingCancellable {
                runCommand(listOf(adb, "-s", serial, "shell", "pm", "path", "io.appium.uiautomator2.server"), 7)
            }.getOrDefault("")
            val testPkg = runCatchingCancellable {
                runCommand(listOf(adb, "-s", serial, "shell", "pm", "path", "io.appium.uiautomator2.server.test"), 7)
            }.getOrDefault("")
            if (!installed.startsWith("package:") || !testPkg.startsWith("package:")) {
                return null
            }
            onProgress(ConnectStage.Driver, "Starting UIAutomator2 server on $serial…")
            runCatching {
                ProcessBuilder(
                    adb, "-s", serial, "shell", "am", "instrument", "-w",
                    "-e", "disableAnalytics", "true",
                    "-e", "reaktorConnect", serial,
                    "io.appium.uiautomator2.server.test/androidx.test.runner.AndroidJUnitRunner",
                ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start()
            }
            statusOk = withTimeoutOrNull(DRIVER_START_POLL_MILLIS) {
                while (httpClient.requestJson("$baseUrl/status", timeoutMillis = 900) == null) {
                    delay(250)
                }
                true
            } == true
            if (!statusOk) return null
        }

        checks += ConnectCheck("driver", "UIAutomator2 active on $serial (port $validPort)", ConnectStage.Driver)
        machine.fire(PhoneConnectMachine.reading)
        onProgress(ConnectStage.Hierarchy, "Reading live UI hierarchy via UIAutomator2…")

        val sessions = httpClient.requestJson("$baseUrl/sessions", timeoutMillis = 2_000)?.get("value") as? JsonArray
            ?: return null
        var sessionId = sessions.firstOrNull()?.jsonObject?.get("id")?.let { (it as? JsonPrimitive)?.contentOrNull }
        if (sessionId.isNullOrBlank()) {
            val created = httpClient.requestJson(
                "$baseUrl/session",
                method = "POST",
                body = """{"capabilities":{"alwaysMatch":{"platformName":"Android","appium:automationName":"UiAutomator2"},"firstMatch":[{}]}}""",
                timeoutMillis = 5_000,
            )
            sessionId = (created?.get("sessionId") as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                ?: ((created?.get("value") as? JsonObject)?.get("sessionId") as? JsonPrimitive)?.contentOrNull
        }
        if (sessionId.isNullOrBlank()) return null
        val source = httpClient.requestJson("$baseUrl/session/$sessionId/source", timeoutMillis = 10_000)
            ?.get("value") as? JsonPrimitive
        if (source?.content?.contains("<hierarchy") != true) return null
        checks += ConnectCheck("automation", "UIAutomator2 returned a live hierarchy (${source.content.length} characters; UI content omitted)", ConnectStage.Hierarchy)
        machine.fire(PhoneConnectMachine.ready)
        onProgress(ConnectStage.Ready, "Android phone connected")
        return ConnectReport.Connected(
            platform = "android",
            device = reportedDevice,
            deviceKey = reportedKey,
            checks = checks.toList(),
            elapsedMillis = elapsed(),
        )
    }

    private suspend fun dumpHierarchyViaAdb(adb: String, serial: String): String? {
        val staged = runCatchingCancellable {
            runCommand(
                listOf(
                    adb, "-s", serial, "shell",
                    "uiautomator dump $HIERARCHY_DUMP_PATH >/dev/null 2>&1 && cat $HIERARCHY_DUMP_PATH && rm -f $HIERARCHY_DUMP_PATH",
                ),
                10,
            )
        }.getOrNull()
        if (staged != null && "<hierarchy" in staged) return staged
        val sdcard = runCatchingCancellable {
            runCommand(
                listOf(
                    adb, "-s", serial, "shell",
                    "uiautomator dump $FALLBACK_DUMP_PATH >/dev/null 2>&1 && cat $FALLBACK_DUMP_PATH && rm -f $FALLBACK_DUMP_PATH",
                ),
                10,
            )
        }.getOrNull()
        return sdcard?.takeIf { "<hierarchy" in it }
    }

    companion object {
        private val LOCKED_PATTERN = Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*true")
        private val UNLOCKED_PATTERN = Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*false")
        private const val DRIVER_START_POLL_MILLIS = 6_000L
        private const val HIERARCHY_DUMP_PATH = "/data/local/tmp/reaktor-window-dump.xml"
        private const val FALLBACK_DUMP_PATH = "/sdcard/window_dump.xml"

        internal fun locateAdb(): String? {
            CommandRunner.locate("adb")?.let { return it }
            val home = System.getProperty("user.home").orEmpty()
            val candidates = listOfNotNull(
                System.getenv("ANDROID_HOME")?.let { File(it, "platform-tools/adb") },
                System.getenv("ANDROID_SDK_ROOT")?.let { File(it, "platform-tools/adb") },
                home.takeIf(String::isNotBlank)?.let { File(it, "Library/Android/sdk/platform-tools/adb") },
                File("/opt/homebrew/bin/adb"),
            )
            return candidates.firstOrNull { it.isFile && it.canExecute() }?.absolutePath
        }
    }
}
