package dev.shibasis.reaktor.cluster

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class CommandResult(val exitCode: Int, val output: String)

/**
 * Declarative process role matcher injected by host products into [HostProbe] without embedding
 * private product class names or app bundle names in public `reaktor-cluster`.
 */
data class ProcessSignature(
    val role: String,
    val command: String? = null,
    val argsPattern: String? = null,
    val onlyIfUnmatched: Boolean = false,
) {
    init {
        require(role.matches(SafeRolePattern)) { "Invalid process role: $role" }
        require(command != null || argsPattern != null) { "ProcessSignature requires command or argsPattern" }
        command?.let { require(it.matches(SafeCommandPattern)) { "Invalid command name: $it" } }
        argsPattern?.let { require(it.matches(SafeArgsPattern)) { "Unsafe argsPattern for awk: $it" } }
    }

    internal fun toAwkRule(): String {
        val conditions = buildList {
            command?.let { add("c == \"$it\"") }
            if (onlyIfUnmatched) add("r == \"\"")
            argsPattern?.let { add("/$it/") }
        }.joinToString(" && ")
        return "$conditions { r = \"$role\" }"
    }

    companion object {
        private val SafeRolePattern = Regex("[A-Za-z0-9][A-Za-z0-9:._-]{0,63}")
        private val SafeCommandPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        private val SafeArgsPattern = Regex("[A-Za-z0-9_\\\\.\\-\\s\\[\\]\\^\\+\\*\\?\\(\\)\\|:=]{1,160}")
    }
}

fun interface ClusterCommands {
    fun run(command: List<String>, timeoutSeconds: Long): CommandResult
}

object SystemClusterCommands : ClusterCommands {
    override fun run(command: List<String>, timeoutSeconds: Long): CommandResult =
        capture(command, timeoutSeconds, stopTree = false)

    internal fun runProbe(command: List<String>, timeoutSeconds: Long): CommandResult =
        capture(command, timeoutSeconds, stopTree = true)

    private fun capture(command: List<String>, timeoutSeconds: Long, stopTree: Boolean): CommandResult {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = StringBuilder()
        val drain = Thread.ofVirtual().start {
            runCatching { process.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(4096)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    synchronized(output) { if (output.length < 65_536) output.append(buffer, 0, minOf(count, 65_536 - output.length)) }
                }
            } }
        }
        var timedOut = false
        return try {
            timedOut = !process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
            if (timedOut) CommandResult(124, "Probe timed out") else {
                drain.join(1000)
                CommandResult(process.exitValue(), synchronized(output) { output.toString() })
            }
        } finally {
            if (process.isAlive) {
                if (stopTree) process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
            if (timedOut && !stopTree) process.waitFor(2, TimeUnit.SECONDS)
            process.inputStream.close()
            if (timedOut && !stopTree) drain.join(1000)
        }
    }
}

class HostProbe(
    private val commands: ClusterCommands = DefaultProbeCommands,
    private val now: () -> Long = DefaultNow,
    private val processSignatures: List<ProcessSignature> = emptyList(),
    private val signatureProvider: () -> List<ProcessSignature> = DefaultSignatureProvider,
    private val fastTcpCheck: Boolean = commands === DefaultProbeCommands,
) {
    private val coalesce: Boolean = commands === DefaultProbeCommands && now === DefaultNow && processSignatures.isEmpty()

    fun read(id: String, ssh: String? = null): Host {
        val endpoints = ssh?.let { listOf(TransportEndpoint(it, ClusterTransport.inferKind(it, isPrimary = true), 1, 3)) }.orEmpty()
        return read(id, endpoints)
    }

    fun read(id: String, endpoints: List<TransportEndpoint>): Host {
        val cacheKey = id to endpoints.joinToString(",") { it.ssh }
        if (!coalesce) return readUncached(id, endpoints)
        val ts = now()
        probeCache[cacheKey]?.takeIf { ts - it.observedAt < ProbeCoalesceMillis }?.let { return it.host }
        val mine = CompletableFuture<Host>()
        val existing = probeInflight.putIfAbsent(cacheKey, mine)
        if (existing != null) {
            return try {
                existing.get()
            } catch (error: ExecutionException) {
                val cause = error.cause
                if (cause is InterruptedException) throw cause
                if (cause is IllegalArgumentException) throw cause
                unavailable(id, endpoints.firstOrNull()?.ssh, "Capacity probe unavailable")
            }
        }
        return try {
            val host = readUncached(id, endpoints)
            if (probeCache.size > 32) {
                val cutoff = now() - ProbeCoalesceMillis
                probeCache.entries.removeIf { it.value.observedAt < cutoff }
            }
            probeCache[cacheKey] = CachedHostProbe(host, now())
            mine.complete(host)
            host
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            probeInflight.remove(cacheKey, mine)
        }
    }

    private fun readUncached(id: String, endpoints: List<TransportEndpoint>): Host {
        val script = buildProbeScript(effectiveSignatures())
        if (endpoints.isEmpty()) {
            return try {
                val result = commands.run(listOf("/bin/sh", "-c", script), 8)
                when (result.exitCode) {
                    0 -> parse(id, null, roles(null), result.output, now()).let { parsed ->
                        if (parsed.transport != null) parsed
                        else parsed.copy(transport = HostTransport(kind = "Local"))
                    }
                    124 -> unavailable(id, null, "Capacity probe timed out")
                    else -> unavailable(id, null, "Capacity probe exited ${result.exitCode}")
                }
            } catch (failure: InterruptedException) {
                throw failure
            } catch (_: Exception) {
                unavailable(id, null, "Capacity probe unavailable")
            }
        }

        val primary = endpoints.first()
        val ordered = ClusterTransport.orderedCandidates(endpoints, now())
        var lastError = "Capacity probe unavailable"
        val failedReasons = mutableListOf<String>()
        var checkedPrimary = false

        for (candidate in ordered) {
            if (candidate.ssh == primary.ssh) checkedPrimary = true
            if (fastTcpCheck && ordered.size > 1 && ClusterTransport.canFastRejectTcp(candidate)) {
                val msg = "${candidate.kind} (${candidate.ssh}) unreachable"
                lastError = msg
                failedReasons += msg
                continue
            }
            val tcpRtt = if (fastTcpCheck) measureTcpRttMillis(candidate.address) else null
            val command = listOf(
                "ssh", "-o", "BatchMode=yes",
                "-o", "ConnectTimeout=${candidate.timeoutSeconds}",
                "--", candidate.ssh, script,
            )
            val result = try {
                commands.run(command, (candidate.timeoutSeconds + 6).toLong().coerceAtLeast(8L))
            } catch (failure: InterruptedException) {
                throw failure
            } catch (_: Exception) {
                lastError = "Capacity probe unavailable"
                failedReasons += "${candidate.kind} (${candidate.ssh}) unavailable"
                continue
            }
            if (result.exitCode == 0) {
                val parsed = parse(id, primary.ssh, roles(primary.ssh), result.output, now())
                val iface = parsed.transport?.interfaceName
                val addr = parsed.transport?.address ?: candidate.address
                val reason = if (candidate.ssh != primary.ssh) {
                    val skipped = failedReasons.ifEmpty { listOf("${primary.kind} (${primary.ssh}) unreachable") }.joinToString("; ")
                    "$skipped — using ${candidate.kind} (${candidate.ssh})"
                } else null
                val selection = ClusterTransport.recordSuccess(
                    endpoints = endpoints,
                    chosen = candidate,
                    nowMillis = now(),
                    rttMillis = tcpRtt,
                    interfaceName = iface,
                    address = addr,
                    checkedPrimary = checkedPrimary,
                    primaryFailureReason = reason,
                )
                return parsed.copy(transport = selection.toHostTransport())
            }
            val detail = result.output.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)?.take(100)
            lastError = if (result.exitCode == 124) "Capacity probe timed out" else "Capacity probe exited ${result.exitCode}"
            failedReasons += if (detail != null) {
                "${candidate.kind} (${candidate.ssh}) failed ($detail)"
            } else {
                "${candidate.kind} (${candidate.ssh}) unreachable (exit ${result.exitCode})"
            }
        }
        return unavailable(id, primary.ssh, lastError)
    }

    private fun measureTcpRttMillis(address: String?): Double? {
        val target = address?.takeIf { it.isNotBlank() && (it.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$""")) || it.endsWith(".local", true)) } ?: return null
        return runCatching {
            val resolved = ClusterTransport.resolvePreferredAddress(target)
            val start = System.nanoTime()
            Socket().use { it.connect(InetSocketAddress(resolved, 22), 1_200) }
            val ms = (System.nanoTime() - start) / 1_000_000.0
            (ms * 10.0).roundToInt() / 10.0
        }.getOrNull()
    }

    internal fun unavailable(id: String, ssh: String?, problem: String): Host =
        Host(
            id = id,
            ssh = ssh,
            roles = roles(ssh),
            state = "Unreachable",
            observedAt = now(),
            truth = "Failed",
            problem = problem,
            transport = ssh?.let {
                HostTransport(
                    kind = ClusterTransport.inferKind(it, isPrimary = true),
                    sshTarget = it,
                    configuredTarget = it,
                    degraded = false,
                )
            } ?: HostTransport(kind = "Local"),
        )

    private fun effectiveSignatures(): List<ProcessSignature> =
        if (processSignatures.isNotEmpty()) processSignatures else signatureProvider()

    private fun roles(ssh: String?): List<String> =
        if (ssh == null) listOf("build", "interactive") else listOf("build", "device", "docker")

    companion object {
        private val DefaultProbeCommands: ClusterCommands = ClusterCommands(SystemClusterCommands::runProbe)
        private val DefaultNow: () -> Long = System::currentTimeMillis
        private val registeredSignatures = CopyOnWriteArrayList<ProcessSignature>()
        private val DefaultSignatureProvider: () -> List<ProcessSignature> = { registeredSignatures.toList() }
        private const val ProbeCoalesceMillis = 2_500L
        private data class CachedHostProbe(val host: Host, val observedAt: Long)
        private val probeCache = ConcurrentHashMap<Pair<String, String>, CachedHostProbe>()
        private val probeInflight = ConcurrentHashMap<Pair<String, String>, CompletableFuture<Host>>()

        fun registerProcessSignatures(signatures: List<ProcessSignature>) {
            var changed = false
            for (signature in signatures) {
                if (registeredSignatures.addIfAbsent(signature)) changed = true
            }
            if (changed) probeCache.clear()
        }

        internal fun clearRegisteredProcessSignatures() {
            registeredSignatures.clear()
            probeCache.clear()
        }

        internal fun buildRolesAwk(extraSignatures: List<ProcessSignature> = emptyList()): String = buildString {
            append("""{ c = $4; sub(/.*\//, "", c); r = "" }""")
            for (signature in extraSignatures) {
                append('\n')
                append(signature.toAwkRule())
            }
            append('\n')
            append(GenericRoles)
        }

        internal fun buildProbeScript(extraSignatures: List<ProcessSignature> = emptyList()): String {
            val rolesAwk = buildRolesAwk(extraSignatures)
            return listOf(
                "/usr/sbin/sysctl hw.ncpu hw.memsize kern.memorystatus_vm_pressure_level vm.swapusage vm.loadavg",
                "/usr/bin/vm_stat",
                "/usr/bin/memory_pressure -Q",
                "/usr/bin/top -l 2 -s 1 -n 0",
                "/bin/df -k /System/Volumes/Data",
                """printf '\nREAKTOR_VITALS\n'""",
                VitalsCommand,
                """printf '\nREAKTOR_ROLES\n'""",
                "LC_ALL=C /bin/ps -ww -A -o pid=,pcpu=,rss=,args= | /usr/bin/awk '$rolesAwk'",
                """printf '\nREAKTOR_PROCESSES\n'""",
                """LC_ALL=C /bin/ps -A -o pid=,pcpu=,rss=,comm= -r || printf 'REAKTOR_PROCESS_ERROR\n'""",
            ).joinToString("\n")
        }

        private val VitalsCommand = """
/usr/bin/python3 - <<'PYVITALS' 2>/dev/null || true
import ctypes, os, re, subprocess, time
def out(cmd):
    try: return subprocess.run(cmd, capture_output=True, text=True, timeout=2).stdout
    except Exception: return ""
chip = out(["/usr/sbin/sysctl", "-n", "machdep.cpu.brand_string"]).strip()
if chip: print("chip=" + chip)
ver = out(["/usr/bin/sw_vers", "-productVersion"]).strip()
if ver: print("os_version=macOS " + ver)
boot = re.search(r"sec = (\d+)", out(["/usr/sbin/sysctl", "-n", "kern.boottime"]))
if boot: print("uptime_seconds=" + str(max(0, int(time.time()) - int(boot.group(1)))))
conn = os.environ.get("SSH_CONNECTION", "").split()
if len(conn) >= 3:
    addr = conn[2]
    print("net_addr=" + addr)
    iface = ""
    cur = ""
    for ln in out(["/sbin/ifconfig"]).splitlines():
        if ln and not ln[0].isspace() and ":" in ln:
            cur = ln.split(":", 1)[0]
        elif ("inet " + addr + " ") in ln or ("inet6 " + addr) in ln:
            iface = cur
            break
    if iface: print("net_iface=" + iface)
try:
    objc = ctypes.cdll.LoadLibrary("/usr/lib/libobjc.A.dylib")
    ctypes.cdll.LoadLibrary("/System/Library/Frameworks/Foundation.framework/Foundation")
    objc.objc_getClass.restype = ctypes.c_void_p
    objc.objc_getClass.argtypes = [ctypes.c_char_p]
    objc.sel_registerName.restype = ctypes.c_void_p
    objc.sel_registerName.argtypes = [ctypes.c_char_p]
    sp = ctypes.CFUNCTYPE(ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p)(("objc_msgSend", objc))
    sl = ctypes.CFUNCTYPE(ctypes.c_long, ctypes.c_void_p, ctypes.c_void_p)(("objc_msgSend", objc))
    pi = sp(objc.objc_getClass(b"NSProcessInfo"), objc.sel_registerName(b"processInfo"))
    ts = sl(pi, objc.sel_registerName(b"thermalState"))
    print("thermal_state=" + {0: "Nominal", 1: "Fair", 2: "Serious", 3: "Critical"}.get(ts, "Unknown"))
except Exception:
    pass
gpu_m = re.search(r'"Device Utilization %"\s*=\s*(\d+)', out(["/usr/sbin/ioreg", "-r", "-c", "IOAccelerator", "-w0"]))
if gpu_m: print("gpu_util_pct=" + gpu_m.group(1))
batt = out(["/usr/sbin/ioreg", "-r", "-c", "AppleSmartBattery", "-w0"])
def bi(k):
    m = re.search(r'"' + k + r'"\s*=\s*(-?\d+)', batt)
    return int(m.group(1)) if m else None
def bb(k):
    m = re.search(r'"' + k + r'"\s*=\s*(Yes|No)', batt)
    return m.group(1) == "Yes" if m else None
pwr = bi("SystemPowerIn") or bi("SystemLoad")
if pwr and 0 < pwr < 500000: print(f"power_watts={pwr / 1000.0:.2f}")
pct = bi("CurrentCapacity")
if pct is not None and 0 <= pct <= 100: print("battery_pct=" + str(pct))
ext, chg = bb("ExternalConnected"), bb("IsCharging")
if ext is not None or chg is not None:
    st = "Charging" if chg else ("Full" if ext and pct == 100 else ("AC" if ext else "Discharging"))
    print("battery_state=" + st)
rmax, dcap = bi("AppleRawMaxCapacity"), bi("DesignCapacity")
if rmax and dcap and dcap > 0: print("battery_health_pct=" + str(min(100, round(rmax * 100 / dcap))))
cyc = bi("CycleCount")
if cyc is not None and cyc >= 0: print("battery_cycles=" + str(cyc))
btemp = bi("Temperature")
if btemp and 0 < btemp < 10000: print(f"battery_temp_c={btemp / 100.0:.1f}")
try:
    cf = ctypes.cdll.LoadLibrary("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
    ik = ctypes.cdll.LoadLibrary("/System/Library/Frameworks/IOKit.framework/IOKit")
    cf.CFNumberCreate.restype = ctypes.c_void_p
    cf.CFNumberCreate.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p]
    cf.CFStringCreateWithCString.restype = ctypes.c_void_p
    cf.CFStringCreateWithCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_uint32]
    cf.CFDictionaryCreate.restype = ctypes.c_void_p
    cf.CFDictionaryCreate.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p), ctypes.POINTER(ctypes.c_void_p), ctypes.c_long, ctypes.c_void_p, ctypes.c_void_p]
    cf.CFArrayGetCount.restype = ctypes.c_long
    cf.CFArrayGetCount.argtypes = [ctypes.c_void_p]
    cf.CFArrayGetValueAtIndex.restype = ctypes.c_void_p
    cf.CFArrayGetValueAtIndex.argtypes = [ctypes.c_void_p, ctypes.c_long]
    cf.CFStringGetCString.restype = ctypes.c_bool
    cf.CFStringGetCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_long, ctypes.c_uint32]
    cf.CFRelease.argtypes = [ctypes.c_void_p]
    ik.IOHIDEventSystemClientCreate.restype = ctypes.c_void_p
    ik.IOHIDEventSystemClientCreate.argtypes = [ctypes.c_void_p]
    ik.IOHIDEventSystemClientSetMatching.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    ik.IOHIDEventSystemClientCopyServices.restype = ctypes.c_void_p
    ik.IOHIDEventSystemClientCopyServices.argtypes = [ctypes.c_void_p]
    ik.IOHIDServiceClientCopyProperty.restype = ctypes.c_void_p
    ik.IOHIDServiceClientCopyProperty.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
    ik.IOHIDServiceClientCopyEvent.restype = ctypes.c_void_p
    ik.IOHIDServiceClientCopyEvent.argtypes = [ctypes.c_void_p, ctypes.c_int64, ctypes.c_int32, ctypes.c_int64]
    ik.IOHIDEventGetFloatValue.restype = ctypes.c_double
    ik.IOHIDEventGetFloatValue.argtypes = [ctypes.c_void_p, ctypes.c_int32]
    def cs(s): return cf.CFStringCreateWithCString(None, s.encode(), 0x08000100)
    def ci(n):
        v = ctypes.c_int32(n)
        return cf.CFNumberCreate(None, 3, ctypes.byref(v))
    ks = (ctypes.c_void_p * 2)(cs("PrimaryUsagePage"), cs("PrimaryUsage"))
    vs = (ctypes.c_void_p * 2)(ci(0xff00), ci(5))
    cl = ik.IOHIDEventSystemClientCreate(None)
    ik.IOHIDEventSystemClientSetMatching(cl, cf.CFDictionaryCreate(None, ks, vs, 2, None, None))
    svcs = ik.IOHIDEventSystemClientCopyServices(cl)
    cnt = cf.CFArrayGetCount(svcs) if svcs else 0
    buf = ctypes.create_string_buffer(256)
    kp = cs("Product")
    dies, nands, batts, named = [], [], [], {}
    for i in range(cnt):
        sv = cf.CFArrayGetValueAtIndex(svcs, i)
        nm_cf = ik.IOHIDServiceClientCopyProperty(sv, kp)
        nm = buf.value.decode("utf-8", "ignore") if nm_cf and cf.CFStringGetCString(nm_cf, buf, 256, 0x08000100) else ""
        ev = ik.IOHIDServiceClientCopyEvent(sv, 15, 0, 0)
        if ev:
            t = ik.IOHIDEventGetFloatValue(ev, 15 << 16)
            cf.CFRelease(ev)
            if 5.0 < t < 125.0 and nm:
                lo = nm.lower()
                if "tcal" in lo:
                    continue
                if "tdie" in lo or "eacc" in lo or "pacc" in lo or "soc" in lo or "gpu" in lo:
                    dies.append(t)
                if "nand" in lo or "ssd" in lo:
                    nands.append(t)
                if "battery" in lo:
                    batts.append(t)
                named[nm] = max(named.get(nm, 0.0), t)
    if dies:
        print(f"cpu_temp_c={sum(dies)/len(dies):.1f}")
        print(f"soc_peak_temp_c={max(dies):.1f}")
    if nands:
        print(f"nand_temp_c={max(nands):.1f}")
    if batts and not btemp:
        print(f"battery_temp_c={sum(batts)/len(batts):.1f}")
    for nm, t in sorted(named.items(), key=lambda kv: -kv[1])[:10]:
        print(f"sensor={nm}|{t:.1f}")
except Exception:
    pass
PYVITALS
        """.trimIndent()

        private const val GenericRoles = """c == "java" && /ConductorCliKt workspace mcp/ { r = "mcp-relay" }
c == "java" && /KotlinCompileDaemon/ { r = "kotlin-daemon" }
c == "java" && /GradleDaemon/ { r = "gradle-daemon" }
c == "java" && /GradleWrapperMain/ { r = "gradle-client" }
c == "clangd" { r = "clangd" }
c == "idb_companion" { r = "idb-companion" }
c ~ /^node/ && /scip-index\.mjs/ { r = "typescript-indexer" }
c ~ /^[Pp]ython/ && $5 ~ /reaktor-cluster\/tooling\// { t = $5; sub(/.*\//, "", t); r = "tooling:" t }
r != "" { print $1, $2, $3, r, c }"""

        private const val VitalsMarker = "REAKTOR_VITALS\n"
        private const val RolesMarker = "REAKTOR_ROLES\n"
        private const val ProcessesMarker = "REAKTOR_PROCESSES\n"

        fun parse(id: String, ssh: String?, roles: List<String>, text: String, at: Long): Host {
            val measurements = text
                .substringBefore(VitalsMarker)
                .substringBefore(RolesMarker)
                .substringBefore(ProcessesMarker)
            fun number(pattern: String) = Regex(pattern).findAll(measurements).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()
            val page = number("page size of (\\d+) bytes")
            val swap = Regex("used = ([\\d.]+)([MG])").find(measurements)
            val dfParts = measurements.lineSequence()
                .lastOrNull { it.trim().startsWith("/dev/") }
                ?.trim()
                ?.split(Regex("\\s+"))
            val diskTotalBytes = dfParts?.getOrNull(1)?.toLongOrNull()?.times(1024)
            val diskFreeBytes = dfParts?.getOrNull(3)?.toLongOrNull()?.times(1024)
            val loadMatch = Regex("vm.loadavg: \\{\\s*([\\d.]+)\\s+([\\d.]+)\\s+([\\d.]+)").find(measurements)
            val load1 = loadMatch?.groupValues?.get(1)?.toDoubleOrNull() ?: number("vm.loadavg: \\{ ([\\d.]+)")
            val load5 = loadMatch?.groupValues?.get(2)?.toDoubleOrNull()
            val load15 = loadMatch?.groupValues?.get(3)?.toDoubleOrNull()

            val capacity = Capacity(
                cores = number("hw.ncpu: (\\d+)")?.toInt(),
                memoryBytes = number("hw.memsize: (\\d+)")?.toLong(),
                cpuIdlePercent = number("([\\d.]+)% idle"),
                memoryFreePercent = number("System-wide memory free percentage: (\\d+)%"),
                pressure = number("kern.memorystatus_vm_pressure_level: (\\d+)")?.toInt(),
                compressedBytes = number("Pages occupied by compressor:\\s+(\\d+)")?.let { pages -> page?.let { (pages * it).toLong() } },
                swapBytes = swap?.let { (it.groupValues[1].toDouble() * if (it.groupValues[2] == "G") 1_073_741_824 else 1_048_576).toLong() },
                diskFreeBytes = diskFreeBytes,
                load = load1,
            )
            val (vitals, parsedTransport) = parseVitals(text, load1, load5, load15, diskTotalBytes)
            val complete = listOf(
                capacity.cores, capacity.memoryBytes, capacity.cpuIdlePercent, capacity.memoryFreePercent,
                capacity.pressure, capacity.compressedBytes, capacity.swapBytes, capacity.diskFreeBytes, capacity.load,
            ).all { it != null }
            return Host(
                id = id,
                ssh = ssh,
                roles = roles,
                state = "Reachable",
                capacity = capacity,
                observedAt = at,
                truth = if (complete) "Live" else "Partial",
                problem = if (complete) null else "Some capacity measurements are unavailable",
                processes = parseProcesses(text, at),
                vitals = vitals,
                transport = parsedTransport,
            )
        }

        internal fun parseVitals(
            text: String,
            load1: Double? = null,
            load5: Double? = null,
            load15: Double? = null,
            diskTotalBytes: Long? = null,
        ): Pair<HostVitals?, HostTransport?> {
            val hasVitalsSection = VitalsMarker in text
            val section = if (hasVitalsSection) {
                text.substringAfter(VitalsMarker, "")
                    .substringBefore(RolesMarker)
                    .substringBefore(ProcessesMarker)
            } else ""
            val kv = LinkedHashMap<String, String>()
            val sensors = mutableListOf<ThermalSensor>()
            for (raw in section.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || '=' !in line) continue
                val key = line.substringBefore('=')
                val value = line.substringAfter('=')
                if (key == "sensor") {
                    val name = value.substringBefore('|').trim()
                    val temp = value.substringAfter('|', "").toDoubleOrNull()
                    if (name.isNotEmpty() && temp != null && temp in 0.0..130.0) {
                        sensors += ThermalSensor(name.take(48), temp)
                    }
                } else {
                    kv[key] = value
                }
            }
            val vitals = HostVitals(
                chip = kv["chip"]?.takeIf(String::isNotBlank),
                osVersion = kv["os_version"]?.takeIf(String::isNotBlank),
                uptimeSeconds = kv["uptime_seconds"]?.toLongOrNull()?.takeIf { it >= 0 },
                loadAvg1 = load1,
                loadAvg5 = load5,
                loadAvg15 = load15,
                cpuTempC = kv["cpu_temp_c"]?.toDoubleOrNull()?.takeIf { it in 0.0..130.0 },
                socPeakTempC = kv["soc_peak_temp_c"]?.toDoubleOrNull()?.takeIf { it in 0.0..130.0 },
                nandTempC = kv["nand_temp_c"]?.toDoubleOrNull()?.takeIf { it in 0.0..130.0 },
                batteryTempC = kv["battery_temp_c"]?.toDoubleOrNull()?.takeIf { it in 0.0..130.0 },
                thermalState = kv["thermal_state"]?.takeIf(String::isNotBlank),
                gpuUtilizationPercent = kv["gpu_util_pct"]?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 },
                systemPowerWatts = kv["power_watts"]?.toDoubleOrNull()?.takeIf { it >= 0.0 && it < 500.0 },
                batteryPercent = kv["battery_pct"]?.toIntOrNull()?.takeIf { it in 0..100 },
                batteryState = kv["battery_state"]?.takeIf(String::isNotBlank),
                batteryHealthPercent = kv["battery_health_pct"]?.toIntOrNull()?.takeIf { it in 0..100 },
                batteryCycles = kv["battery_cycles"]?.toIntOrNull()?.takeIf { it >= 0 },
                diskTotalBytes = diskTotalBytes,
                sensors = sensors.take(12),
            ).takeIf { v ->
                listOf(
                    v.chip, v.osVersion, v.uptimeSeconds, v.cpuTempC, v.socPeakTempC, v.nandTempC,
                    v.batteryTempC, v.thermalState, v.gpuUtilizationPercent, v.systemPowerWatts,
                    v.batteryPercent, v.batteryState, v.diskTotalBytes, v.loadAvg5,
                ).any { it != null } || v.sensors.isNotEmpty()
            }
            val netAddr = kv["net_addr"]?.takeIf(String::isNotBlank)
            val netIface = kv["net_iface"]?.takeIf(String::isNotBlank)
            val transport = if (netAddr != null || netIface != null) {
                HostTransport(kind = "SSH", interfaceName = netIface, address = netAddr)
            } else null
            return vitals to transport
        }

        internal fun parseProcesses(text: String, at: Long): HostProcesses {
            val start = text.indexOf(ProcessesMarker)
            if (start < 0) return HostProcesses(at, emptyList(), "Unknown", "Process observation unavailable")
            val lines = text.substring(start + ProcessesMarker.length).lineSequence().filter { it.isNotBlank() }.toList()
            val rows = lines.mapNotNull { line -> ProcessRow.matchEntire(line)?.let { process(it, it.groupValues[4]) } }.sortedByDescending { it.cpuPercent ?: 0.0 }
            val roles = text.substringAfter(RolesMarker, "").substringBefore(ProcessesMarker).lineSequence()
                .mapNotNull { line -> RoleRow.matchEntire(line)?.let { process(it, it.groupValues[5], it.groupValues[4]) } }
                .associateBy { it.pid }
            val problem = when {
                text.length >= 65_536 -> "Process capture limit reached"
                rows.size < lines.size -> "Some process measurements are unavailable"
                rows.size > 64 -> "Showing the 64 busiest of ${rows.size} observed processes"
                else -> null
            }
            val busiest = rows.take(64).map { row -> roles[row.pid]?.let { row.copy(role = it.role) } ?: row }
            return HostProcesses(at, busiest + roles.values.filter { role -> busiest.none { it.pid == role.pid } },
                if (problem == null) "Live" else "Partial", problem)
        }

        private val ProcessRow = Regex("^\\s*(\\d+)\\s+([\\d.]+)\\s+(\\d+)\\s+(.+)$")
        private val RoleRow = Regex("^\\s*(\\d+)\\s+([\\d.]+)\\s+(\\d+)\\s+(\\S+)\\s+(\\S+)\\s*$")

        private fun process(match: MatchResult, name: String, role: String? = null): HostProcess? {
            val pid = match.groupValues[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
            val cpu = match.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
            val memory = match.groupValues[3].toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1024 }?.times(1024)
            return HostProcess(pid, name.trim().substringAfterLast('/').take(128), cpu, memory, role)
        }
    }
}
