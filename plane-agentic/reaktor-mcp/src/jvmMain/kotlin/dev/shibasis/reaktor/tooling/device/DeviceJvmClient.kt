package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.tooling.DeviceTools
import dev.shibasis.reaktor.tooling.DeviceTransport
import dev.shibasis.reaktor.tooling.operation.InfrastructureOperation
import java.io.File

/**
 * Executes a planned [InfrastructureOperation.DeviceCall].
 *
 * Every device write reaches the ledger through here, which is the point: the backends are library
 * calls rather than argv, and without this they would run with no plan, no approval and no receipt.
 */
object DeviceBackends {
    private val lock = Any()
    private var adb: AdbDeviceBackend? = null
    private var apple: AppleDeviceBackend? = null
    private var simctl: SimctlDeviceBackend? = null
    private var browser: BrowserDeviceBackend? = null

    suspend fun of(transport: DeviceTransport): DeviceBackend = synchronized(lock) {
        when (transport) {
            DeviceTransport.Adb -> adb ?: AdbDeviceBackend().also { adb = it }
            DeviceTransport.Idb -> apple ?: AppleDeviceBackend().also { apple = it }
            DeviceTransport.Simctl -> simctl ?: SimctlDeviceBackend().also { simctl = it }
            DeviceTransport.Web -> browser ?: BrowserDeviceBackend().also { browser = it }
        }
    }

    suspend fun all(): List<DeviceBackend> = DeviceTransport.entries.map { of(it) }

    fun close() {
        val toClose = synchronized(lock) {
            val current = listOfNotNull(adb, apple, simctl, browser)
            adb = null
            apple = null
            simctl = null
            browser = null
            current
        }
        toClose.forEach { runCatching { it.close() } }
    }
}

/** Typed action parsed from a planned [InfrastructureOperation.DeviceCall]. */
private sealed interface DeviceAction {
    data object Discover : DeviceAction
    data class Install(val path: String) : DeviceAction
    data class InstallSplit(val paths: List<String>, val grant: Boolean) : DeviceAction
    data class Uninstall(val applicationId: String) : DeviceAction
    data class ClearData(val applicationId: String) : DeviceAction
    data class Launch(val applicationId: String, val args: List<String>) : DeviceAction
    data class Terminate(val applicationId: String) : DeviceAction
    data class OpenUrl(val url: String) : DeviceAction
    data class Input(val input: DeviceInput) : DeviceAction
    data class Permission(
        val actionName: String,
        val grant: Boolean,
        val applicationId: String,
        val permission: String,
    ) : DeviceAction
    data class SetDarkMode(val enabled: Boolean) : DeviceAction
    data class SetFontScale(val scale: Float) : DeviceAction
    data class SetDisplaySize(val width: Int, val height: Int) : DeviceAction
    data object ResetDisplaySize : DeviceAction
    data class SetDisplayDensity(val density: Int) : DeviceAction
    data object ResetDisplayDensity : DeviceAction
    data class ScreenRecord(val remotePath: String, val seconds: Int) : DeviceAction
    data class SetProxy(val hostAndPort: String) : DeviceAction
    data class ClearProxy(val restoreTo: String) : DeviceAction
    data object BugReport : DeviceAction
    data object Boot : DeviceAction
    data object Shutdown : DeviceAction
    data object Erase : DeviceAction
    data class SetAppearance(val dark: Boolean) : DeviceAction
    data object PinStatusBar : DeviceAction
    data object ClearStatusBar : DeviceAction
    data class GrantPrivacy(val service: String, val applicationId: String) : DeviceAction
    data class PushNotification(val applicationId: String, val payloadPath: String) : DeviceAction
    data class SetLocation(val latitude: Double, val longitude: Double) : DeviceAction
    data class Profile(
        val deviceId: String,
        val probeKind: String?,
        val seconds: Int,
        val destination: File,
        val applicationId: String,
        val template: String,
    ) : DeviceAction
    data class PushFile(val localPath: String, val remotePath: String) : DeviceAction

    companion object {
        private val parsers: Map<String, (InfrastructureOperation.DeviceCall) -> DeviceAction> = mapOf(
            "discover" to { Discover },
            "install" to { op -> Install(op.arg("path")) },
            "installSplit" to { op ->
                InstallSplit(
                    paths = op.arg("paths").split('\n').filter(String::isNotBlank),
                    grant = op.arguments["grant"]?.toBoolean() ?: true,
                )
            },
            "uninstall" to { op -> Uninstall(op.arg("applicationId")) },
            "clearData" to { op -> ClearData(op.arg("applicationId")) },
            "launch" to { op -> Launch(op.arg("applicationId"), op.arguments["args"]?.split(' ').orEmpty()) },
            "terminate" to { op -> Terminate(op.arg("applicationId")) },
            "openUrl" to { op -> OpenUrl(op.arg("url")) },
            "input" to { op ->
                Input(
                    DeviceInput(
                        kind = InputKind.valueOf(op.arg("kind")),
                        x = op.arguments["x"]?.toIntOrNull() ?: 0,
                        y = op.arguments["y"]?.toIntOrNull() ?: 0,
                        endX = op.arguments["endX"]?.toIntOrNull() ?: 0,
                        endY = op.arguments["endY"]?.toIntOrNull() ?: 0,
                        durationMillis = op.arguments["durationMillis"]?.toIntOrNull() ?: 0,
                        text = op.arguments["text"].orEmpty(),
                        keyCode = op.arguments["keyCode"].orEmpty(),
                    ),
                )
            },
            "grantPermission" to { op ->
                Permission("grantPermission", true, op.arg("applicationId"), op.arg("permission"))
            },
            "revokePermission" to { op ->
                Permission("revokePermission", false, op.arg("applicationId"), op.arg("permission"))
            },
            "setDarkMode" to { op -> SetDarkMode(op.arg("enabled").toBoolean()) },
            "setFontScale" to { op -> SetFontScale(op.arg("scale").toFloat()) },
            "setDisplaySize" to { op -> SetDisplaySize(op.arg("width").toInt(), op.arg("height").toInt()) },
            "resetDisplaySize" to { ResetDisplaySize },
            "setDisplayDensity" to { op -> SetDisplayDensity(op.arg("density").toInt()) },
            "resetDisplayDensity" to { ResetDisplayDensity },
            "screenRecord" to { op ->
                ScreenRecord(op.arg("remotePath"), op.arguments["seconds"]?.toIntOrNull() ?: 10)
            },
            "setProxy" to { op -> SetProxy(op.arg("hostAndPort")) },
            "clearProxy" to { op -> ClearProxy(op.arguments["restoreTo"].orEmpty()) },
            "bugReport" to { BugReport },
            "boot" to { Boot },
            "shutdown" to { Shutdown },
            "erase" to { Erase },
            "setAppearance" to { op -> SetAppearance(op.arg("dark").toBoolean()) },
            "pinStatusBar" to { PinStatusBar },
            "clearStatusBar" to { ClearStatusBar },
            "grantPrivacy" to { op -> GrantPrivacy(op.arg("service"), op.arg("applicationId")) },
            "pushNotification" to { op -> PushNotification(op.arg("applicationId"), op.arg("payloadPath")) },
            "setLocation" to { op -> SetLocation(op.arg("latitude").toDouble(), op.arg("longitude").toDouble()) },
            "profile" to { op ->
                Profile(
                    deviceId = op.deviceId,
                    probeKind = op.arguments["probe"],
                    seconds = op.arguments["seconds"]?.toIntOrNull() ?: 10,
                    destination = File(op.arg("destination")),
                    applicationId = op.arguments["applicationId"].orEmpty(),
                    template = op.arguments["template"] ?: "Time Profiler",
                )
            },
            "pushFile" to { op -> PushFile(op.arg("localPath"), op.arg("remotePath")) },
        )

        fun parse(operation: InfrastructureOperation.DeviceCall): DeviceAction =
            parsers[operation.action]?.invoke(operation)
                ?: error("Unknown device action '${operation.action}'")

        private fun InfrastructureOperation.DeviceCall.arg(name: String): String =
            arguments[name] ?: error("'$action' needs a '$name' argument")
    }
}

class DeviceJvmClient {
    suspend fun execute(operation: InfrastructureOperation.DeviceCall): String {
        val transport = DeviceTransport.entries.firstOrNull { it.name == operation.transport }
            ?: error("Unknown transport '${operation.transport}'")
        val backend = DeviceBackends.of(transport)
        val action = DeviceAction.parse(operation)
        if (action is DeviceAction.Discover) return DeviceTools.inventory(backend.list())
        val device = backend.list().firstOrNull { it.id == operation.deviceId }
            ?: error("${operation.deviceName.ifBlank { operation.deviceId }} is no longer attached")
        return backend.session(device).use { session -> session.run(action) }
    }

    private suspend fun DeviceSession.run(action: DeviceAction): String = when (action) {
        DeviceAction.Discover -> error("Discover is handled before opening a device session")

        is DeviceAction.Install -> {
            install(action.path)
            "Installed ${action.path}"
        }

        is DeviceAction.InstallSplit -> {
            val adb = requireAdb("Split installs are Android only")
            adb.installSplit(action.paths, action.grant)
            "Installed ${action.paths.size} splits"
        }

        is DeviceAction.Uninstall -> {
            uninstall(action.applicationId)
            "Uninstalled ${action.applicationId}"
        }

        is DeviceAction.ClearData -> {
            requireAdb("Clearing app data is Android only").clearData(action.applicationId).trim()
        }

        is DeviceAction.Launch -> {
            launch(action.applicationId, action.args)
            "Launched ${action.applicationId}"
        }

        is DeviceAction.Terminate -> {
            terminate(action.applicationId)
            "Stopped ${action.applicationId}"
        }

        is DeviceAction.OpenUrl -> {
            openUrl(action.url)
            "Opened ${action.url}"
        }

        is DeviceAction.Input -> {
            input(action.input)
            "Dispatched ${action.input.kind.name}"
        }

        is DeviceAction.Permission -> {
            val adb = requireAdb("Permission control is Android only here")
            if (action.grant) {
                adb.grantPermission(action.applicationId, action.permission)
            } else {
                adb.revokePermission(action.applicationId, action.permission)
            }
            "${action.actionName} ${action.permission} for ${action.applicationId}"
        }

        is DeviceAction.SetDarkMode -> androidOnly { it.setDarkMode(action.enabled) }

        is DeviceAction.SetFontScale -> androidOnly { it.setFontScale(action.scale) }

        is DeviceAction.SetDisplaySize -> androidOnly { it.setDisplaySize(action.width, action.height) }

        DeviceAction.ResetDisplaySize -> androidOnly { it.resetDisplaySize() }

        is DeviceAction.SetDisplayDensity -> androidOnly { it.setDisplayDensity(action.density) }

        DeviceAction.ResetDisplayDensity -> androidOnly { it.resetDisplayDensity() }

        is DeviceAction.ScreenRecord -> androidOnly { it.screenRecord(action.remotePath, action.seconds) }

        is DeviceAction.SetProxy -> {
            val previous = requireAdb("Proxy control is Android only").setProxy(action.hostAndPort)
            "previous=$previous"
        }

        is DeviceAction.ClearProxy -> androidOnly { it.clearProxy(action.restoreTo) }

        DeviceAction.BugReport -> requireAdb("bugreport is Android only").bugReport()

        DeviceAction.Boot -> simulatorOnly { it.boot() }

        DeviceAction.Shutdown -> simulatorOnly { it.shutdown() }

        DeviceAction.Erase -> simulatorOnly { it.erase() }

        is DeviceAction.SetAppearance -> simulatorOnly { it.setAppearance(action.dark) }

        DeviceAction.PinStatusBar -> simulatorOnly { it.pinStatusBar() }

        DeviceAction.ClearStatusBar -> simulatorOnly { it.clearStatusBar() }

        is DeviceAction.GrantPrivacy -> simulatorOnly { it.grantPrivacy(action.service, action.applicationId) }

        is DeviceAction.PushNotification -> simulatorOnly { it.push(action.applicationId, action.payloadPath) }

        is DeviceAction.SetLocation -> {
            when (this) {
                is SimctlDeviceSession -> setLocation(action.latitude, action.longitude)
                is AppleDeviceSession -> setLocation(action.latitude, action.longitude)
                else -> error("Simulated location is an Apple capability")
            }
            "Location set"
        }

        is DeviceAction.Profile -> recordProfile(action)

        is DeviceAction.PushFile -> {
            push(File(action.localPath).readBytes(), action.remotePath)
            "Pushed to ${action.remotePath}"
        }
    }

    private suspend fun DeviceSession.recordProfile(action: DeviceAction.Profile): String {
        val probe: ProfileProbe = when (action.probeKind) {
            "simpleperf" -> SimpleperfProbe(requireAdb("simpleperf is Android only"), action.applicationId)
            "xctrace" -> XctraceProbe(action.deviceId, action.applicationId, action.template)
            else -> PerfettoProbe(requireAdb("Perfetto is Android only"))
        }
        val capture = probe.record(action.seconds, action.destination)
        return "tool=${capture.tool} format=${capture.format} seconds=${capture.durationSeconds} " +
            "target=${capture.targetId} perturbed=${capture.perturbed} path=${capture.file.absolutePath}"
    }

    private fun DeviceSession.requireAdb(message: String): AdbDeviceSession =
        this as? AdbDeviceSession ?: error(message)

    private suspend fun DeviceSession.androidOnly(block: suspend (AdbDeviceSession) -> Unit): String {
        block(requireAdb("This operation is Android only"))
        return "ok"
    }

    private suspend fun DeviceSession.simulatorOnly(block: suspend (SimctlDeviceSession) -> Unit): String {
        val simulator = this as? SimctlDeviceSession ?: error("This operation is simulator only")
        block(simulator)
        return "ok"
    }
}
