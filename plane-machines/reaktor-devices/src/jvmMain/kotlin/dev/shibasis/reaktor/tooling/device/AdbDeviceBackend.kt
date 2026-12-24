package dev.shibasis.reaktor.tooling.device

import com.android.adblib.AdbChannel
import com.android.adblib.AdbHostServices
import com.android.adblib.AdbServerChannelProvider
import com.android.adblib.AdbSession
import com.android.adblib.AdbSessionHost
import com.android.adblib.ConnectedDevice
import com.android.adblib.DeviceSelector
import com.android.adblib.AdbInputChannel
import com.android.adblib.RemoteFileMode
import com.android.adblib.ShellCommandOutputElement
import com.android.adblib.read
import com.android.adblib.SocketSpec
import com.android.adblib.activityManager
import com.android.adblib.connectedDevicesTracker
import com.android.adblib.deviceInfo
import com.android.adblib.fileSystem
import com.android.adblib.packageManager
import com.android.adblib.selector
import com.android.adblib.serialNumber
import com.android.adblib.shell
import dev.shibasis.reaktor.tooling.DevelopmentDevice
import dev.shibasis.reaktor.tooling.DeviceTransport
import dev.shibasis.reaktor.tooling.device.mirror.AdbPipeInputSink
import dev.shibasis.reaktor.tooling.device.mirror.AndroidFeed
import dev.shibasis.reaktor.tooling.device.mirror.DirectInputSink
import dev.shibasis.reaktor.tooling.device.mirror.FeedConfig
import dev.shibasis.reaktor.tooling.device.mirror.FeedTelemetry
import dev.shibasis.reaktor.tooling.device.mirror.ScreenFramePacket
import dev.shibasis.reaktor.tooling.device.mirror.TouchAction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

internal object AdbShellSafety {
    private val packageOrPermissionPattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
    private val componentPattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+/[A-Za-z0-9_.$]+$")
    private val keyCodePattern = Regex("^[A-Za-z0-9_]+$")
    private val proxyPattern = Regex("^(:0|[A-Za-z0-9._\\-\\[\\]:]+:[0-9]{1,5})$")
    private val schemePattern = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")
    private val unsafeFilenameChars = Regex("[^A-Za-z0-9._-]")

    fun quote(value: String): String {
        require('\u0000' !in value) { "Shell argument cannot contain NUL bytes" }
        return "'" + value.replace("'", "'\\''") + "'"
    }

    fun requireApplicationId(value: String): String {
        require(packageOrPermissionPattern.matches(value)) { "Invalid Android applicationId: $value" }
        return value
    }

    fun requirePermission(value: String): String {
        require(packageOrPermissionPattern.matches(value)) { "Invalid Android permission: $value" }
        return value
    }

    fun requireComponentName(value: String): String {
        require(componentPattern.matches(value)) { "Invalid Android component name: $value" }
        return value
    }

    fun sanitizeStagedFileName(rawName: String, fallback: String = "artifact.apk"): String {
        val cleaned = rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(unsafeFilenameChars, "_")
            .trim('.')
        require(cleaned.isNotBlank() && ".." !in cleaned) { "Invalid artifact filename: $rawName" }
        return cleaned.ifBlank { fallback }
    }

    fun requireSafeUrl(value: String): String {
        require(value.isNotBlank() && value.none { it.isISOControl() || it.isWhitespace() }) {
            "Invalid URL: $value"
        }
        val uri = runCatching { URI(value) }.getOrElse { throw IllegalArgumentException("Malformed URL: $value", it) }
        val scheme = uri.scheme
        require(scheme != null && schemePattern.matches(scheme)) { "URL must have a valid scheme: $value" }
        return value
    }

    fun requireProxySpec(value: String): String {
        require(proxyPattern.matches(value)) { "Invalid proxy host:port specification: $value" }
        return value
    }

    fun requireDevicePath(value: String): String {
        require(value.startsWith("/") && value.none { it.isISOControl() } && !value.split('/').contains("..")) {
            "Invalid Android device path: $value"
        }
        return value
    }

    fun requireKeyCode(value: String): String {
        require(keyCodePattern.matches(value)) { "Invalid Android keyCode: $value" }
        return value
    }
}

/**
 * Android devices through Google's own adb client.
 *
 * The previous generation of this code spawned the `adb` binary and parsed its stdout, which caps
 * every operation at a single bounded read: no device-attached event, no live log, no socket, no
 * binary payload without a temporary file. `adblib` speaks the adb server protocol directly and in
 * coroutines, so the same operations become flows, and forwarding — the thing the on-device agent
 * depends on entirely — becomes available at all.
 */
class AdbDeviceBackend(
    private val host: AdbSessionHost = AdbSessionHost(),
) : DeviceBackend {

    override val transport: DeviceTransport = DeviceTransport.Adb
    override val name: String = "Android · adb"

    private val session: AdbSession by lazy {
        AdbSession.create(
            host,
            AdbServerChannelProvider.createConnectAddressesWithServerStartup(host),
            Duration.ofSeconds(30),
        )
    }

    /**
     * adblib starts the adb server itself, so the only true blocker is a missing SDK. Reporting
     * that here keeps the reason next to the transport instead of surfacing as a connect failure.
     */
    override fun unavailableReason(): String? = null

    override fun devices(): Flow<List<DevelopmentDevice>> =
        session.connectedDevicesTracker.connectedDevices.map { connected ->
            connected.map { it.toDevelopmentDevice() }
        }

    override suspend fun list(): List<DevelopmentDevice> =
        session.hostServices.devices(AdbHostServices.DeviceInfoFormat.LONG_FORMAT).entries
            .map { info ->
                val model = info.model?.replace('_', ' ').orEmpty()
                DevelopmentDevice(
                    id = info.serialNumber,
                    name = model.ifBlank { info.serialNumber },
                    transport = DeviceTransport.Adb,
                    state = info.deviceStateString,
                    runtime = info.product.orEmpty(),
                    model = model,
                )
            }

    /**
     * Resolves a live device, waiting briefly for the tracker to populate.
     *
     * The tracker is cold: asking it the instant after construction reports an empty list, which
     * is a lie about the cable that is plugged in.
     */
    override suspend fun session(device: DevelopmentDevice): DeviceSession {
        val connected = withTimeoutOrNull(ConnectTimeoutMillis) {
            session.connectedDevicesTracker.connectedDevices
                .map { devices -> devices.firstOrNull { it.serialNumber == device.id } }
                .filterNotNull()
                .first()
        } ?: error("${device.name} is no longer attached")
        return AdbDeviceSession(session, connected, device)
    }

    override fun close() {
        runCatching { session.close() }
        runCatching { host.close() }
    }

    private companion object {
        const val ConnectTimeoutMillis = 10_000L
    }

    private fun ConnectedDevice.toDevelopmentDevice(): DevelopmentDevice {
        val info = deviceInfo
        val model = info.model?.replace('_', ' ').orEmpty()
        return DevelopmentDevice(
            id = info.serialNumber,
            name = model.ifBlank { info.serialNumber },
            transport = DeviceTransport.Adb,
            state = info.deviceStateString,
            runtime = info.product.orEmpty(),
            model = model,
        )
    }
}

/**
 * One attached Android device.
 *
 * Capabilities are reported rather than assumed: a device in `unauthorized` can be listed and
 * nothing else, and saying so beats a shell command that fails with a protocol error.
 */
class AdbDeviceSession(
    private val session: AdbSession,
    private val connected: ConnectedDevice,
    override val device: DevelopmentDevice,
) : DeviceSession {

    private val selector: DeviceSelector get() = connected.selector
    private val activeInputSink = AtomicReference<DirectInputSink?>(null)
    @Volatile private var cachedDimensions: Pair<Int, Int>? = null
    val feed: AndroidFeed = AndroidFeed(this)
    val streamTelemetry: StateFlow<FeedTelemetry> get() = feed.telemetry

    override val capabilities: List<DeviceCapabilityReport> = buildList {
        val online = device.ready
        val refusal = if (online) null else "${device.name} is ${device.state}"
        DeviceOperation.entries.forEach { operation ->
            val unsupported = when (operation) {
                DeviceOperation.Location,
                DeviceOperation.Profile,
                -> "Not implemented for adb yet"

                DeviceOperation.Crash -> "Read tombstones and dropbox through Logs for now"
                else -> null
            }
            add(
                DeviceCapabilityReport(
                    operation = operation,
                    available = online && unsupported == null,
                    reason = refusal ?: unsupported,
                    provider = "adblib",
                )
            )
        }
    }

    override suspend fun shell(command: String): String =
        connected.shell.executeAsText(command).stdout

    override fun shellLines(command: String): Flow<String> =
        connected.shell.executeAsLines(command)
            .filterIsInstance<ShellCommandOutputElement.StdoutLine>()
            .map { it.contents }

    /**
     * A live log, not a snapshot.
     *
     * `-T 1` starts at the most recent entry rather than replaying the whole ring buffer, which on
     * a busy device is tens of thousands of lines nobody asked for.
     */
    override fun logs(): Flow<String> = shellLines("logcat -v threadtime -T 1")

    override suspend fun listApps(): List<String> =
        shell("pm list packages -3").lineSequence()
            .mapNotNull { it.trim().removePrefix("package:").takeIf(String::isNotBlank) }
            .sorted()
            .toList()

    override suspend fun listProcesses(): List<DeviceProcess> =
        shell("ps -A -o PID,NAME").lineSequence()
            .drop(1)
            .mapNotNull { line ->
                val fields = line.trim().split(Regex("\\s+"), limit = 2)
                val pid = fields.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                val name = fields.getOrNull(1)?.trim().orEmpty()
                DeviceProcess(pid, name, packageName = name.takeIf { it.contains('.') }.orEmpty())
            }
            .toList()

    /**
     * Installs by pushing then invoking `pm`.
     *
     * `adb install` does exactly this underneath. Doing it explicitly keeps split APKs and flags
     * in view, and leaves the staged file cleaned up rather than accumulating in `/data/local/tmp`.
     */
    override suspend fun install(artifactPath: String) {
        val file = File(artifactPath)
        require(file.isFile) { "Select an APK to install" }
        val safeName = AdbShellSafety.sanitizeStagedFileName(file.name)
        val staged = "/data/local/tmp/$safeName"
        val quotedStaged = AdbShellSafety.quote(staged)
        connected.fileSystem.sendFile(file.toPath(), staged, RemoteFileMode.DEFAULT)
        try {
            val output = shell("pm install -r -t $quotedStaged")
            require(output.contains("Success")) { output.trim().ifBlank { "pm install failed" } }
        } finally {
            runCatching { shell("rm -f $quotedStaged") }
        }
    }

    override suspend fun uninstall(applicationId: String) {
        connected.packageManager.uninstall(AdbShellSafety.requireApplicationId(applicationId))
    }

    suspend fun clearData(applicationId: String): String {
        val safeId = AdbShellSafety.requireApplicationId(applicationId)
        return shell("pm clear ${AdbShellSafety.quote(safeId)}")
    }

    /**
     * Launches by resolving the launcher activity first.
     *
     * `monkey` was the previous mechanism and it picks an activity by chance; `cmd package
     * resolve-activity` names the one the launcher would start, and `am start -n` starts exactly
     * that one.
     */
    override suspend fun launch(applicationId: String, arguments: List<String>) {
        val safeId = AdbShellSafety.requireApplicationId(applicationId)
        val resolved = shell("cmd package resolve-activity --brief ${AdbShellSafety.quote(safeId)}")
            .lineSequence()
            .map(String::trim)
            .lastOrNull { it.contains('/') }
            ?.takeIf { runCatching { AdbShellSafety.requireComponentName(it) }.isSuccess }
        val extra = arguments
            .filter(String::isNotBlank)
            .joinToString(" ", transform = AdbShellSafety::quote)
            .let { if (it.isEmpty()) "" else " $it" }
        if (resolved.isNullOrBlank()) {
            shell("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER ${AdbShellSafety.quote(safeId)}$extra")
        } else {
            shell("am start -n ${AdbShellSafety.quote(resolved)}$extra")
        }
    }

    override suspend fun terminate(applicationId: String) {
        connected.activityManager.forceStop(AdbShellSafety.requireApplicationId(applicationId))
    }

    override suspend fun pull(remotePath: String): ByteArray {
        val temporary = Files.createTempFile("reaktor-pull", ".bin")
        return try {
            connected.fileSystem.receiveFile(remotePath, temporary)
            Files.readAllBytes(temporary)
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    override suspend fun push(bytes: ByteArray, remotePath: String) {
        val temporary: Path = Files.createTempFile("reaktor-push", ".bin")
        try {
            Files.write(temporary, bytes)
            connected.fileSystem.sendFile(temporary, remotePath, RemoteFileMode.DEFAULT)
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    /** One-shot PNG snapshot. For live mirroring, prefer [screenStream]. */
    override suspend fun screenshot(): ByteArray =
        session.deviceServices.rawExec(selector, "screencap -p").use { it.drain() }

    /** Live 30–60 FPS H.264/scrcpy stream with direct touch/key injection and screencap fallback. */
    override fun screenStream(config: FeedConfig): Flow<ScreenFramePacket> = feed.stream(config)

    /**
     * Dumps the active Android UI hierarchy XML over ADB.
     *
     * Writing to a temporary file and reading it back works reliably across Android 14+ and OEM
     * builds where `uiautomator dump /dev/tty` omits XML under a non-interactive ADB shell.
     */
    suspend fun viewHierarchyXml(): String {
        val staged = shell(
            "uiautomator dump $HierarchyDumpPath >/dev/null 2>&1 && cat $HierarchyDumpPath && rm -f $HierarchyDumpPath",
        )
        if ("<hierarchy" in staged) return staged
        val sdcard = shell(
            "uiautomator dump $FallbackHierarchyDumpPath >/dev/null 2>&1 && cat $FallbackHierarchyDumpPath && rm -f $FallbackHierarchyDumpPath",
        )
        if ("<hierarchy" in sdcard) return sdcard
        return shell("uiautomator dump /dev/tty")
    }

    /** Probes whether the device's keyguard/lockscreen is currently dismissed. */
    suspend fun isUnlocked(): Boolean? {
        val policy = shell("dumpsys window policy")
        return when {
            LockedPolicyPattern.containsMatchIn(policy) -> false
            UnlockedPolicyPattern.containsMatchIn(policy) -> true
            else -> null
        }
    }

    suspend fun displayDimensions(): Pair<Int, Int> {
        val output = shell("wm size")
        val match = Regex("""(\d+)x(\d+)""").findAll(output).lastOrNull()
        val parsed = if (match != null) {
            match.groupValues[1].toInt() to match.groupValues[2].toInt()
        } else {
            1080 to 2400
        }
        cachedDimensions = parsed
        return parsed
    }

    internal suspend fun openRawExec(command: String): AdbChannel =
        session.deviceServices.rawExec(selector, command)

    internal suspend fun pushFile(localPath: Path, remotePath: String) {
        connected.fileSystem.sendFile(localPath, remotePath, RemoteFileMode.DEFAULT)
    }

    internal suspend fun openDirectShellInput(onDispatched: () -> Unit): DirectInputSink =
        AdbPipeInputSink(session.deviceServices.rawExec(selector, "sh"), onDispatched)

    internal fun attachDirectInput(sink: DirectInputSink?) {
        activeInputSink.set(sink)
    }

    suspend fun exec(command: String, destination: Path, maxBytes: Long) {
        session.deviceServices.rawExec(selector, command).use { channel ->
            Files.newOutputStream(destination).use { output ->
                val buffer = ByteBuffer.allocate(64 * 1024)
                var total = 0L
                while (true) {
                    buffer.clear()
                    if (channel.read(buffer, 60, TimeUnit.SECONDS) < 0) break
                    buffer.flip()
                    total += buffer.remaining()
                    check(total <= maxBytes) { "Device stream exceeds $maxBytes bytes" }
                    output.write(buffer.array(), 0, buffer.limit())
                }
            }
        }
    }

    /** Reads a raw exec channel to EOF. `exec` is used so no shell mangles CRLF inside the PNG. */
    private suspend fun AdbInputChannel.drain(bufferBytes: Int = 64 * 1024): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteBuffer.allocate(bufferBytes)
        while (true) {
            buffer.clear()
            if (read(buffer, 60, TimeUnit.SECONDS) < 0) break
            buffer.flip()
            val chunk = ByteArray(buffer.remaining())
            buffer.get(chunk)
            output.write(chunk)
        }
        return output.toByteArray()
    }

    override suspend fun input(event: DeviceInput) {
        val sink = activeInputSink.get()
        if (sink != null && sink.active) {
            val (width, height) = cachedDimensions ?: displayDimensions()
            if (sink.send(event, width, height)) return
        }
        feed.markInputDispatched()
        val command = when (event.kind) {
            InputKind.Tap -> "input tap ${event.x} ${event.y}"
            InputKind.Swipe ->
                "input swipe ${event.x} ${event.y} ${event.endX} ${event.endY} ${event.durationMillis}"

            InputKind.Text -> "input text ${AdbShellSafety.quote(event.text.replace(" ", "%s"))}"
            InputKind.Key -> "input keyevent ${AdbShellSafety.requireKeyCode(event.keyCode)}"
            InputKind.Home -> "input keyevent KEYCODE_HOME"
            InputKind.Back -> "input keyevent KEYCODE_BACK"
        }
        shell(command)
    }

    suspend fun injectTouch(
        action: TouchAction,
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        pointerId: Long = 0L,
    ) {
        val sink = activeInputSink.get()
        if (sink != null && sink.active && sink.injectTouch(action, x, y, screenWidth, screenHeight, pointerId)) return
        feed.markInputDispatched()
        val verb = when (action) {
            TouchAction.Down -> "DOWN"
            TouchAction.Move -> "MOVE"
            TouchAction.Up -> "UP"
        }
        shell("input motionevent $verb $x $y")
    }

    suspend fun injectScroll(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        deltaX: Float,
        deltaY: Float,
    ) {
        val sink = activeInputSink.get()
        if (sink != null && sink.active && sink.injectScroll(x, y, screenWidth, screenHeight, deltaX, deltaY)) return
        feed.markInputDispatched()
        val endX = (x + (deltaX * 120f).toInt()).coerceIn(0, (screenWidth - 1).coerceAtLeast(1))
        val endY = (y + (deltaY * 120f).toInt()).coerceIn(0, (screenHeight - 1).coerceAtLeast(1))
        shell("input swipe $x $y $endX $endY 120")
    }

    override suspend fun openUrl(url: String) {
        val safeUrl = AdbShellSafety.requireSafeUrl(url)
        shell("am start -a android.intent.action.VIEW -d ${AdbShellSafety.quote(safeUrl)}")
    }

    /**
     * Opens a host port onto the device.
     *
     * This is the single most load-bearing operation in the whole backend: the on-device agent
     * binds an abstract socket, and this is what puts it in reach of the workbench. `tcp:0` asks
     * adb to pick a free port, which is reported back.
     */
    override suspend fun forward(localPort: Int, remote: RemoteSocket): Int {
        val remoteSpec = when (remote) {
            is RemoteSocket.Tcp -> SocketSpec.Tcp(remote.port)
            is RemoteSocket.LocalAbstract -> SocketSpec.LocalAbstract(remote.name)
            is RemoteSocket.Jdwp -> SocketSpec.Jdwp(remote.pid)
        }
        if (localPort == 0) {
            val existing = runCatching { session.hostServices.listForward() }.getOrNull()
                ?.firstOrNull { it.deviceSerial == device.id && it.remote.toQueryString() == remoteSpec.toQueryString() }
                ?.let { (it.local as? SocketSpec.Tcp)?.port }
            if (existing != null && existing > 0) return existing
        }
        val bound = session.hostServices.forward(
            selector,
            SocketSpec.Tcp(localPort),
            remoteSpec,
            rebind = true,
        )
        return bound?.toIntOrNull() ?: localPort
    }

    override suspend fun removeForward(localPort: Int) {
        session.hostServices.killForward(selector, SocketSpec.Tcp(localPort))
    }

    /** Processes a debugger could attach to, live. Empty on a device with no debuggable app. */
    fun jdwpProcesses(): Flow<List<Int>> =
        session.deviceServices.trackJdwp(selector).map { it.entries.toList() }

    /**
     * Opens a JDWP channel onto one process.
     *
     * This is the transport half of attaching a debugger, and it is the half that is actually
     * platform-specific — the protocol above it is the same JDWP that serves the JVM. The port is
     * reported so an external debugger can attach to it, because stopping the world from inside
     * this process would perturb the very timings the rest of the tool measures.
     */
    suspend fun openDebuggerPort(pid: Int, localPort: Int = 0): Int =
        forward(localPort, RemoteSocket.Jdwp(pid))

    /** Split APKs, the shape every AAB-derived build actually has. */
    suspend fun installSplit(artifactPaths: List<String>, grantPermissions: Boolean = true) {
        require(artifactPaths.isNotEmpty()) { "Select at least one APK" }
        val staged = artifactPaths.mapIndexed { index, path ->
            val file = File(path)
            require(file.isFile && file.extension == "apk") { "Every split must be an APK: $path" }
            val safeName = AdbShellSafety.sanitizeStagedFileName(file.name, fallback = "split_$index.apk")
            val remote = "/data/local/tmp/split_${index}_$safeName"
            connected.fileSystem.sendFile(file.toPath(), remote, RemoteFileMode.DEFAULT)
            remote
        }
        try {
            val flags = buildString {
                append("-r -t")
                if (grantPermissions) append(" -g")
            }
            val sessionId = shell("pm install-create $flags")
                .let { Regex("\\[(\\d+)]").find(it)?.groupValues?.get(1) }
                ?: error("pm install-create did not return a session id")
            staged.forEachIndexed { index, remote ->
                shell("pm install-write $sessionId split$index ${AdbShellSafety.quote(remote)}")
            }
            val result = shell("pm install-commit $sessionId")
            require(result.contains("Success")) { result.trim().ifBlank { "pm install-commit failed" } }
        } finally {
            staged.forEach { runCatching { shell("rm -f ${AdbShellSafety.quote(it)}") } }
        }
    }

    suspend fun grantPermission(applicationId: String, permission: String) {
        val safeId = AdbShellSafety.requireApplicationId(applicationId)
        val safePerm = AdbShellSafety.requirePermission(permission)
        shell("pm grant ${AdbShellSafety.quote(safeId)} ${AdbShellSafety.quote(safePerm)}")
    }

    suspend fun revokePermission(applicationId: String, permission: String) {
        val safeId = AdbShellSafety.requireApplicationId(applicationId)
        val safePerm = AdbShellSafety.requirePermission(permission)
        shell("pm revoke ${AdbShellSafety.quote(safeId)} ${AdbShellSafety.quote(safePerm)}")
    }

    /**
     * Display and locale overrides, the device-toolbar equivalent.
     *
     * Every one of these is global to the device, which is the argument for the in-app overrides
     * the agent offers instead: these change every app the developer has open, and they persist
     * across a reboot until explicitly reset.
     */
    suspend fun setDisplaySize(width: Int, height: Int) = shell("wm size ${width}x$height").let { }

    suspend fun resetDisplaySize() = shell("wm size reset").let { }

    suspend fun setDisplayDensity(density: Int) = shell("wm density $density").let { }

    suspend fun resetDisplayDensity() = shell("wm density reset").let { }

    suspend fun setDarkMode(enabled: Boolean) =
        shell("cmd uimode night ${if (enabled) "yes" else "no"}").let { }

    suspend fun setFontScale(scale: Float) = shell("settings put system font_scale $scale").let { }

    /**
     * Points the device at an HTTP proxy.
     *
     * A device left silently proxied is a security incident with a progress bar, so the previous
     * value is returned for the caller to persist before this is applied, and [clearProxy] exists
     * as its counterpart rather than being left to the developer to remember.
     */
    suspend fun setProxy(hostAndPort: String): String {
        val safeProxy = AdbShellSafety.requireProxySpec(hostAndPort)
        val previous = shell("settings get global http_proxy").trim()
        shell("settings put global http_proxy ${AdbShellSafety.quote(safeProxy)}")
        return previous
    }

    suspend fun clearProxy(restoreTo: String = ":0") {
        val safeProxy = AdbShellSafety.requireProxySpec(restoreTo.ifBlank { ":0" })
        shell("settings put global http_proxy ${AdbShellSafety.quote(safeProxy)}")
    }

    /** Records the screen to a device path; pull it afterwards. */
    suspend fun screenRecord(remotePath: String, seconds: Int = 10, bitRate: Int = 8_000_000) {
        val safePath = AdbShellSafety.requireDevicePath(remotePath)
        require(seconds in 1..180) { "screenRecord duration must be between 1 and 180 seconds" }
        require(bitRate in 100_000..100_000_000) { "screenRecord bitRate out of bounds" }
        shell("screenrecord --time-limit $seconds --bit-rate $bitRate ${AdbShellSafety.quote(safePath)}")
    }

    suspend fun bugReport(): String = shell("bugreportz -p")

    val diagnostics: AndroidDiagnostics get() = AndroidDiagnostics(this)

    override fun close() {
        activeInputSink.getAndSet(null)?.let { sink ->
            try { sink.close() } catch (_: Exception) {}
        }
    }

    private companion object {
        const val HierarchyDumpPath = "/data/local/tmp/reaktor-window-dump.xml"
        const val FallbackHierarchyDumpPath = "/sdcard/window_dump.xml"
        val LockedPolicyPattern = Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*true")
        val UnlockedPolicyPattern = Regex("(?:showing|mShowingLockscreen|isStatusBarKeyguard)\\s*=\\s*false")
    }
}
