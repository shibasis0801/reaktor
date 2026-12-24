package dev.shibasis.reaktor.tooling.device.connect

import dev.shibasis.reaktor.core.utils.runCatchingCancellable
import dev.shibasis.reaktor.tooling.device.CommandRunner
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Remote worker phone connection runner for `remote-dev mobile exec` transports. */
class RemoteConnectTransport(private val transport: List<String>) {
    suspend fun connect(platform: String, selected: String?): ConnectReport {
        val started = System.nanoTime()
        val checks = mutableListOf<ConnectCheck>()
        var device = selected.orEmpty()
        var deviceKey = ""
        var coreDeviceId = ""
        fun elapsed() = (System.nanoTime() - started) / 1_000_000
        fun blocked(stage: ConnectStage, detail: String) =
            ConnectReport.NeedsAction(platform, device, deviceKey, coreDeviceId, stage, checks.toList(), detail, elapsed())

        return runCatchingCancellable {
            if (platform == "android") {
                connectRemoteAndroid(selected, checks, ::elapsed)
            } else {
                val devices = (apple(listOf("list", "devices"))["devices"] as? JsonArray).orEmpty().map { it.jsonObject }
                    .filter { entry ->
                        val hardware = entry["hardwareProperties"] as? JsonObject ?: return@filter false
                        val connection = entry["connectionProperties"] as? JsonObject ?: return@filter false
                        val tunnel = connection.text("tunnelState")
                        hardware.text("reality") == "physical" && hardware.text("deviceType") == "iPhone" &&
                            (tunnel == "connected" || tunnel == "disconnected")
                    }
                val bare = selected?.trim()?.removePrefix("idb:")?.takeIf(String::isNotBlank)
                val found = if (bare == null) {
                    devices.filter { it.getValue("connectionProperties").jsonObject.text("tunnelState") == "connected" }.ifEmpty { devices }
                } else {
                    devices.filter { entry ->
                        entry.text("identifier").equals(bare, ignoreCase = true) ||
                            (entry["hardwareProperties"] as? JsonObject)?.text("udid").equals(bare, ignoreCase = true)
                    }
                }
                if (found.size != 1) {
                    return@runCatchingCancellable blocked(
                        ConnectStage.Discover,
                        selectionMessage(platform, found.map { it.getValue("hardwareProperties").jsonObject.text("udid").ifBlank { it.text("identifier") } }),
                    )
                }
                coreDeviceId = found.single().text("identifier")
                deviceKey = "idb:$coreDeviceId"
                val details = apple(listOf("device", "info", "details", "--device", coreDeviceId))
                val hardware = details.getValue("hardwareProperties").jsonObject
                device = hardware.text("udid")
                val connection = details.getValue("connectionProperties").jsonObject
                val properties = details.getValue("deviceProperties").jsonObject
                if (connection.text("pairingState") != "paired") {
                    return@runCatchingCancellable blocked(ConnectStage.Trust, "Unlock the iPhone, approve Trust This Computer and enter its passcode on the phone.")
                }
                if (properties.text("developerModeStatus") != "enabled") {
                    return@runCatchingCancellable blocked(ConnectStage.DeveloperMode, "Enable Settings → Privacy & Security → Developer Mode on the iPhone, including its restart and confirmation.")
                }
                if (connection.text("tunnelState") != "connected" || properties["ddiServicesAvailable"] != JsonPrimitive(true)) {
                    return@runCatchingCancellable blocked(ConnectStage.Tunnel, "The iPhone's developer tunnel/disk services are unavailable. Unlock it and check its Xcode Devices connection.")
                }
                checks += ConnectCheck("transport", "Paired physical iPhone; Developer Mode, developer disk and tunnel are live", ConnectStage.Tunnel)
                val lock = apple(listOf("device", "info", "lockState", "--device", device))
                if (lock["passcodeRequired"] != JsonPrimitive(false) || lock["unlockedSinceBoot"] != JsonPrimitive(true)) {
                    return@runCatchingCancellable blocked(ConnectStage.Unlock, "Enter the iPhone's passcode on the phone and keep it awake, then run connect again.")
                }
                checks += ConnectCheck("unlock", "iPhone reports passcode not required and unlocked since boot", ConnectStage.Unlock)
                val port = AppleWdaClient.wdaPortFor(device)
                val mjpegPort = AppleWdaClient.mjpegPortFor(port)
                val address = connection.text("tunnelIPAddress")
                val urls = listOf("http://[$address]:$port", "http://[$address]:8100")
                var url = urls.firstOrNull { http("$it/status")?.get("value") is JsonObject }
                if (url == null) {
                    val cached = python(FindXctestrun).jsonObject
                    val path = cached.text("path")
                    if (path.isBlank()) {
                        return@runCatchingCancellable blocked(
                            ConnectStage.Driver,
                            "No prebuilt physical WebDriverAgent is available in the pinned runner cache. Prepare the iOS driver once; connect will not start a build.",
                        )
                    }
                    val copy = python(CopyXctestrun, path, device, port.toString(), mjpegPort.toString()).jsonPrimitive.content
                    val launch = start(platform, device, listOf("xcodebuild", "test-without-building", "-xctestrun", copy, "-destination", "platform=iOS,id=$device", "-parallel-testing-enabled", "NO"))
                    val log = launch.text("log")
                    checks += ConnectCheck("driver", "XCTest starting from prebuilt WebDriverAgent", ConnectStage.Driver)
                    url = withTimeoutOrNull(30_000) {
                        var available = urls.firstOrNull { http("$it/status")?.get("value") is JsonObject }
                        while (available == null) {
                            val failure = python(XctestFailure, launch.text("pid"), device, log).jsonPrimitive.content
                            require(failure.isBlank()) { failure }
                            delay(250)
                            available = urls.firstOrNull { http("$it/status")?.get("value") is JsonObject }
                        }
                        available
                    }
                    if (url == null) {
                        return@runCatchingCancellable ConnectReport.DriverStarting(
                            platform = platform,
                            device = device,
                            deviceKey = deviceKey,
                            coreDeviceId = coreDeviceId,
                            checks = checks.toList(),
                            detail = "XCTest has not exposed its automation driver yet. Keep the iPhone awake and run connect again shortly.",
                            elapsedMillis = elapsed(),
                        )
                    }
                }
                if (http("$url/wda/locked")?.get("value") == JsonPrimitive(true)) {
                    return@runCatchingCancellable blocked(ConnectStage.Unlock, "WebDriverAgent reports the iPhone is locked. Enter its passcode on the phone and retry.")
                }
                val source = http("$url/source?format=xml&excluded_attributes=visible,accessible", timeout = 60)?.get("value") as? JsonPrimitive
                if (source?.content?.contains("<") != true) {
                    return@runCatchingCancellable blocked(
                        ConnectStage.Hierarchy,
                        "UI Automation was requested, but the iPhone has not returned its live UI hierarchy. Enter the passcode and accept Enable UI Automation on the phone. If no prompt appears, check Settings → Developer → Enable UI Automation, then run connect again.",
                    )
                }
                checks += ConnectCheck("automation", "XCTest/WebDriverAgent returned a live hierarchy (${source.content.length} characters; UI content omitted)", ConnectStage.Hierarchy)
                ConnectReport.Connected(
                    platform = platform,
                    device = device,
                    deviceKey = deviceKey,
                    coreDeviceId = coreDeviceId,
                    checks = checks.toList(),
                    elapsedMillis = elapsed(),
                )
            }
        }.getOrElse { failure ->
            blocked(ConnectStage.Blocked, failure.message.orEmpty().take(1500).ifBlank { "Device host unavailable" })
        }
    }

    private suspend fun connectRemoteAndroid(
        selected: String?,
        checks: MutableList<ConnectCheck>,
        elapsed: () -> Long,
    ): ConnectReport {
        val bare = selected?.trim()?.removePrefix("adb:")?.takeIf(String::isNotBlank)
        val devices = native(listOf("adb", "devices", "-l")).lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .filter { it.size >= 2 && it[0] != "List" && !it[0].startsWith("emulator-") && it.drop(2).any { f -> f.startsWith("usb:") } }
            .toList()
        val found = devices.filter { bare == null || it[0] == bare }
        if (found.size != 1) {
            return ConnectReport.NeedsAction("android", selected.orEmpty(), "", "", ConnectStage.Discover, checks, selectionMessage("android", found.map { it[0] }), elapsed())
        }
        val device = found.single()[0]
        val key = "adb:$device"
        if (found.single()[1] != "device") {
            return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Trust, checks, "Unlock the Android phone and approve this worker's USB debugging RSA prompt (${found.single()[1]}).", elapsed())
        }
        checks += ConnectCheck("transport", "Authorized physical USB device", ConnectStage.Tunnel)
        native(listOf("adb", "-s", device, "shell", "input", "keyevent", "KEYCODE_WAKEUP"))
        val policy = native(listOf("adb", "-s", device, "shell", "dumpsys", "window", "policy"))
        if (Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*true").containsMatchIn(policy)) {
            return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Unlock, checks, "Enter the Android phone's PIN/passcode on the phone, then run connect again.", elapsed())
        }
        if (!Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*false").containsMatchIn(policy)) {
            return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Unlock, checks, "Android did not report its lock state; unlock the phone and retry.", elapsed())
        }
        checks += ConnectCheck("unlock", "Phone reports no lock screen", ConnectStage.Unlock)
        val forwards = native(listOf("adb", "forward", "--list")).lineSequence().map { it.split(' ') }
        val local = forwards.firstOrNull { it.size == 3 && it[0] == device && it[2] == "tcp:6790" }?.get(1)?.removePrefix("tcp:")
            ?: native(listOf("adb", "-s", device, "forward", "tcp:0", "tcp:6790")).trim()
        require(local.toIntOrNull()?.let { it in 1..65535 } == true) { "ADB did not allocate a driver forward" }
        val url = "http://127.0.0.1:$local"
        if (http("$url/status") == null) {
            val installed = native(listOf("adb", "-s", device, "shell", "pm", "path", "io.appium.uiautomator2.server"))
            val test = native(listOf("adb", "-s", device, "shell", "pm", "path", "io.appium.uiautomator2.server.test"))
            if (!installed.startsWith("package:") || !test.startsWith("package:")) {
                return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Driver, checks, "The pinned UIAutomator2 driver is not installed. Run remote-dev mobile doctor; connect never builds or installs the application.", elapsed())
            }
            start("android", device, listOf("adb", "-s", device, "shell", "am", "instrument", "-w", "-e", "disableAnalytics", "true", "-e", "reaktorConnect", device, "io.appium.uiautomator2.server.test/androidx.test.runner.AndroidJUnitRunner"))
            checks += ConnectCheck("driver", "UIAutomator2 starting", ConnectStage.Driver)
            return ConnectReport.DriverStarting("android", device, key, "", checks, "UIAutomator2 is starting independently. Run connect again in a moment.", elapsed())
        }
        val sessions = http("$url/sessions")?.get("value") as? JsonArray
            ?: return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Hierarchy, checks, "UIAutomator2 did not return its sessions; its process alone does not prove readiness.", elapsed())
        var session = sessions.firstOrNull()?.jsonObject?.text("id")
        if (session.isNullOrBlank()) {
            val created = http("$url/session", "POST", """{"capabilities":{"alwaysMatch":{"platformName":"Android","appium:automationName":"UiAutomator2"},"firstMatch":[{}]}}""")
            session = created?.text("sessionId")?.takeIf(String::isNotBlank) ?: (created?.get("value") as? JsonObject)?.text("sessionId")
        }
        if (session.isNullOrBlank()) {
            return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Hierarchy, checks, "UIAutomator2 could not establish an automation session.", elapsed())
        }
        val source = http("$url/session/$session/source")?.get("value") as? JsonPrimitive
        if (source?.content?.contains("<hierarchy") != true) {
            return ConnectReport.NeedsAction("android", device, key, "", ConnectStage.Hierarchy, checks, "The driver is reachable but the phone did not return its UI hierarchy.", elapsed())
        }
        checks += ConnectCheck("automation", "UIAutomator2 returned a live hierarchy (${source.content.length} characters; UI content omitted)", ConnectStage.Hierarchy)
        return ConnectReport.Connected("android", device, key, "", null, checks, elapsedMillis = elapsed())
    }

    private fun selectionMessage(platform: String, devices: List<String>) = if (devices.isEmpty()) {
        "No matching physical $platform phone. Connect USB, unlock it and approve the host's trust/debugging prompt."
    } else {
        "Multiple physical phones: ${devices.joinToString()}. Select one with --device ID."
    }

    private suspend fun native(argv: List<String>, timeout: Long = 10): String =
        CommandRunner.run(transport + argv, timeout).requireSuccess("Device host")

    private suspend fun python(code: String, vararg args: String) =
        Json.parseToJsonElement(native(listOf("python3", "-c", code) + args))

    private suspend fun apple(argv: List<String>): JsonObject = python(AppleJson, *argv.toTypedArray()).jsonObject.let {
        require(it["info"]?.jsonObject?.text("outcome") == "success") { "iPhone developer connection failed: ${it["error"] ?: it["info"]}" }
        it.getValue("result").jsonObject
    }

    private suspend fun http(url: String, method: String = "GET", body: String = "", timeout: Long = 1): JsonObject? =
        runCatchingCancellable {
            Json.parseToJsonElement(native(listOf("python3", "-c", HttpJson, url, method, body, timeout.toString()), timeout + 6)) as? JsonObject
        }.getOrNull()?.takeIf {
            it["value"]?.let { value -> (value as? JsonObject)?.get("error") } == null
        }

    private suspend fun start(platform: String, device: String, argv: List<String>) =
        python(StartProcess, platform, device, *argv.toTypedArray()).jsonObject

    private fun JsonObject.text(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull.orEmpty()

    private companion object {
        val AppleJson = """
            import json,subprocess,sys,tempfile
            with tempfile.NamedTemporaryFile(suffix='.json') as f:
                p=subprocess.run(['xcrun','devicectl',*sys.argv[1:],'--quiet','--timeout','15','--json-output',f.name],capture_output=True,text=True)
                data=f.read().decode()
                if not data: raise RuntimeError(p.stderr or p.stdout)
                print(data)
        """.trimIndent()
        val HttpJson = """
            import json,sys,urllib.request
            request=urllib.request.Request(sys.argv[1],method=sys.argv[2],data=sys.argv[3].encode() if sys.argv[3] else None,headers={'Content-Type':'application/json'})
            opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
            with opener.open(request,timeout=float(sys.argv[4])) as response: print(response.read(2097152).decode())
        """.trimIndent()
        val FindXctestrun = """
            import json,os,pathlib,shutil
            runner=shutil.which('maestro-runner')
            roots=[pathlib.Path(runner).resolve().parent.parent/'cache'] if runner else []
            roots.append(pathlib.Path.home()/'.maestro-runner'/'cache')
            paths=[]
            for r in roots:
                if r.is_dir(): paths.extend(r.rglob('*.xctestrun'))
            paths=[p for p in paths if 'iphoneos' in p.name and not p.name.startswith('reaktor-connect-')]
            print(json.dumps({'path':str(max(paths,key=lambda p:p.stat().st_mtime)) if paths else ''}))
        """.trimIndent()
        val CopyXctestrun = """
            import json,pathlib,plistlib,sys
            source=pathlib.Path(sys.argv[1]); data=plistlib.loads(source.read_bytes())
            for target in data.values():
                if isinstance(target,dict) and target.get('IsUITestBundle'):
                    env=target.setdefault('EnvironmentVariables',{})
                    env['USE_PORT']=sys.argv[3]
                    if len(sys.argv)>4: env['MJPEG_SERVER_PORT']=sys.argv[4]
            output=source.with_name('reaktor-connect-'+sys.argv[2]+'.xctestrun')
            output.write_bytes(plistlib.dumps(data));print(json.dumps(str(output)))
        """.trimIndent()
        val XctestFailure = """
            import json,subprocess,sys
            pid,device,log=sys.argv[1:]
            process=subprocess.run(['ps','-ww','-p',pid,'-o','stat=','-o','command='],capture_output=True,text=True).stdout.strip()
            detail=''
            if not process or process.startswith('Z') or device not in process:
                tail=''
                try:
                    with open(log,'rb') as stream:
                        stream.seek(max(0,stream.seek(0,2)-16384))
                        tail=stream.read(16384).decode(errors='replace').lower()
                except FileNotFoundError:
                    pass
                if '0xe8008011' in tail or 'provisioning profile has expired' in tail:
                    detail='The prebuilt WebDriverAgent provisioning profile expired. Rebuild the iOS driver with a valid development provisioning profile and retry.'
                else:
                    detail='XCTest exited before WebDriverAgent became available. See the driver log for the launch error.'
            print(json.dumps(detail))
        """.trimIndent()
        val StartProcess = """
            import fcntl,json,os,pathlib,subprocess,sys,tempfile
            root=pathlib.Path(tempfile.gettempdir())/('reaktor-connect-'+str(os.getuid()));root.mkdir(mode=0o700,exist_ok=True)
            key=sys.argv[1]+'-'+sys.argv[2]; state=root/(key+'.json'); log=root/(key+'.log')
            with (root/(key+'.lock')).open('w') as lock:
                fcntl.flock(lock,fcntl.LOCK_EX)
                old=json.loads(state.read_text()) if state.exists() else {}
                command=subprocess.run(['ps','-p',str(old.get('pid',0)),'-o','command='],capture_output=True,text=True).stdout
                if sys.argv[2] not in command:
                    with log.open('w') as output:
                        process=subprocess.Popen(sys.argv[3:],stdin=subprocess.DEVNULL,stdout=output,stderr=subprocess.STDOUT,start_new_session=True)
                    old={'pid':process.pid,'platform':sys.argv[1],'device':sys.argv[2],'log':str(log)};state.write_text(json.dumps(old))
                print(json.dumps(old))
        """.trimIndent()
    }
}
