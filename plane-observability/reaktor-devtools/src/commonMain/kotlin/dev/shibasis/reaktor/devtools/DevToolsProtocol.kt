package dev.shibasis.reaktor.devtools

import kotlin.io.encoding.Base64
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * The wire vocabulary shared by the in-app agent and the desktop workbench.
 *
 * Both ends compile against this file, so a protocol change is a compile error rather than a
 * runtime surprise. Nothing here performs I/O; the carrier ([DevToolsCarrier]) and the request
 * surface ([DevToolsService]) are separate on purpose, because they have different failure modes:
 * a dropped stream degrades fidelity, a failed request fails an operation.
 */
object DevToolsProtocol {
    const val Version: Int = 1

    const val WireJsonV1: String = "json/1"
    const val WireRffi1: String = "rffi/1"
    const val WireRsDelta: String = "rsdelta/1"

    /** Abstract socket name on Android; reached with `adb forward tcp:<port> localabstract:<name>`. */
    const val AndroidSocketName: String = "reaktor-devtools"

    /** Loopback port the Apple and desktop agents listen on when no port is supplied. */
    const val DefaultLoopbackPort: Int = 47_821

    const val BrowserPort: Int = 47_822

    const val AppPortFirst: Int = 47_830
    const val AppPortCount: Int = 160

    fun androidSocketName(applicationId: String): String = "$AndroidSocketName.$applicationId"

    fun loopbackPort(applicationId: String): Int {
        var hash = 0x811c9dc5.toInt()
        for (unit in applicationId) {
            hash = hash xor unit.code
            hash *= 0x01000193
        }
        return AppPortFirst + (hash and Int.MAX_VALUE) % AppPortCount
    }
    const val BrowserPath: String = "/agent"
    const val BrowserTabParameter: String = "tab"
    const val BrowserNameParameter: String = "name"

    /** Header the traffic tap stamps so proxy bytes can be attributed back to a graph port. */
    const val CorrelationHeader: String = "X-Reaktor-Correlation"

    /** Android broadcast action used to deliver signed wake tokens to a dormant ReleaseSafe agent. */
    const val WakeAction: String = "dev.shibasis.reaktor.devtools.WAKE"
}

/**
 * How well a single fact is known. The rung is per fact, not per target: an attachment can serve
 * `Semantics` at [Attributed] while only reaching [Snapshot] for memory, and saying so is the
 * point. A consumer that needs L3 must be able to discover that it will not get it.
 */
@Serializable
enum class Fidelity {
    /** Declared by the build, never observed. */
    Static,

    /** One bounded read, valid at the instant it was taken. */
    Snapshot,

    /** A bounded recording with a start and an end. */
    Capture,

    /** Continuous, live, ordered. */
    Stream,

    /** Live and joined to graph identity — port, actor, causal chain. */
    Attributed,

    /** Live, attributed, and accepts commands that change the running system. */
    Interactive,
}

/** Whether an operation observes or changes the app, and how dangerous the change is. */
@Serializable
enum class CommandSafety {
    /** Bounded, no side effect on the running system. */
    Read,

    /** Changes app state that the app itself could change. Reversible, needs approval. */
    Write,

    /** Stops the world or changes timing. Facts taken under it are stamped `perturbed`. */
    Perturbing,
}

/**
 * Build identity, split three ways.
 *
 * A digest alone cannot identify an implementation: two builds of one source tree differ by
 * configuration, and two runs of one build differ by activation. Keeping them separate is what
 * lets the workbench say "same code, different config" instead of reporting `unknown`.
 */
/**
 * Build-time operating mode for the in-app DevTools agent.
 *
 * - [Disabled]: completely compiled/turned off; zero sockets, zero observers, zero buffers.
 * - [ReleaseSafe]: dormant read-only profile safe to ship in release builds. No socket opens at
 *   boot until explicitly woken, writes are refused unconditionally, screen pixels stay off unless
 *   explicitly allowed, sensitive UI fields are scrubbed, and connections require authentication.
 * - [DebugFull]: full interactive developer mode with live screen mirror and mutating commands.
 */
@Serializable
enum class DevToolsMode {
    Disabled,
    ReleaseSafe,
    DebugFull,
}

@Serializable
data class AgentRevision(
    /** What was built — a version, a git description, or a build fingerprint. */
    val artifact: String,
    /** How it was configured — flavour, build type, remote-config version. */
    val configuration: String,
    /** This particular run. Changes on every process start. */
    val activation: String,
    /** Digest over the graph's declared ports, derived from descriptors rather than declared. */
    val graphDigest: String,
    /** Optional R8/ProGuard mapping identifier used by the workbench for automatic Retrace symbolication. */
    val mappingUuid: String? = null,
    /** Optional Apple dSYM UUID used by the workbench for automatic `atos` symbolication. */
    val dsymUuid: String? = null,
) {
    companion object {
        val Unknown = AgentRevision("unknown", "unknown", "unknown", "unknown")
    }
}

/** One thing this agent can do, and how well. A refusal carries its reason rather than vanishing. */
@Serializable
data class AgentCapability(
    val name: String,
    val fidelity: Fidelity,
    val safety: CommandSafety = CommandSafety.Read,
    /** Present when the capability is known but unavailable here; shown instead of hiding it. */
    val unavailableReason: String? = null,
) {
    val available: Boolean get() = unavailableReason == null

    companion object {
        const val Semantics = "semantics"
        const val Screenshot = "screenshot"
        const val Screen = "screen"
        const val GraphShape = "graph.shape"
        const val PortWatch = "port.watch"
        const val Logs = "logs"
        const val PortEvents = "port.events"
        const val Traffic = "traffic"
        const val FrameVitals = "vitals.frame"
        const val MemoryVitals = "vitals.memory"
        const val StartupVitals = "vitals.startup"
        const val Crash = "crash"
        const val Input = "input"
        const val Navigate = "navigate"
        const val Overrides = "overrides"
        const val FaultInjection = "fault"
        const val StateWrite = "state.write"
        const val HeapDump = "heap.dump"
        const val FfiCalls = "ffi.calls"
        const val Bookmarks = "bookmarks"
    }
}

/**
 * The handshake. Everything the workbench needs to identify a target before it subscribes to
 * anything, including what it will be refused.
 */
@Serializable
data class AgentDescriptor(
    val agentId: String,
    val applicationId: String,
    val displayName: String,
    val platform: String,
    val osVersion: String,
    val deviceModel: String,
    val revision: AgentRevision,
    val capabilities: List<AgentCapability>,
    val protocolVersion: Int = DevToolsProtocol.Version,
    /** Agent clock at the moment the descriptor was built, for the offset handshake. */
    val epochMillis: Long,
    val monotonicNanos: Long,
    /** False in release builds, where the agent serves reads and refuses every write. */
    val writable: Boolean,
    val applicationSession: String? = null,
    val mode: DevToolsMode = if (writable) DevToolsMode.DebugFull else DevToolsMode.ReleaseSafe,
    val wireProtocols: List<String> = listOf(DevToolsProtocol.WireJsonV1, DevToolsProtocol.WireRffi1, DevToolsProtocol.WireRsDelta),
) {
    fun capability(name: String): AgentCapability? = capabilities.firstOrNull { it.name == name }
}

/**
 * A single observation.
 *
 * Every fact carries its own ordering and its own clock reading, so the desktop can merge streams
 * from several agents onto one timeline without trusting wall clocks. [perturbed] is set whenever
 * the fact was produced while something was holding the app still; no duration may be derived
 * from a perturbed interval.
 */
@Serializable
sealed interface AgentFact {
    val sequence: Long
    val monotonicNanos: Long
    val perturbed: Boolean

    @Serializable
    @SerialName("log")
    data class Log(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val level: LogLevel,
        val subsystem: String,
        val message: String,
        val fields: Map<String, String> = emptyMap(),
        /** Set when the entry was emitted inside a correlated call. */
        val correlationId: String? = null,
        val throwable: String? = null,
        override val perturbed: Boolean = false,
    ) : AgentFact

    /** Graph port lifecycle. Invocation events arrive once the kernel makes the call interceptable. */
    @Serializable
    @SerialName("port")
    data class Port(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val kind: PortEventKind,
        val portKey: String,
        val portType: String,
        val nodeId: String? = null,
        val nodeLabel: String? = null,
        val peerPortKey: String? = null,
        /** Wall time the call took, for [PortEventKind.Invoked] and [PortEventKind.Failed]. */
        val durationNanos: Long? = null,
        val failure: String? = null,
        val value: String? = null,
        override val perturbed: Boolean = false,
        val cancelled: Boolean = false,
        val correlationId: String? = null,
    ) : AgentFact

    /**
     * A boundary crossing observed inside the process.
     *
     * In-process capture is what makes this useful: it sees the request before TLS, so pinning and
     * network-security configuration cannot hide it, and it knows which port issued the call.
     */
    @Serializable
    @SerialName("traffic")
    data class Traffic(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val correlationId: String,
        val operation: String,
        val transport: String,
        val method: String?,
        val url: String,
        val requestBytes: Long,
        val responseBytes: Long,
        val statusCode: Int?,
        val durationMillis: Long,
        val failure: String? = null,
        /** The graph port that issued the call, when the call went through a typed handler. */
        val portKey: String? = null,
        val requestHeaders: Map<String, String> = emptyMap(),
        val responseHeaders: Map<String, String> = emptyMap(),
        val requestBody: String? = null,
        val responseBody: String? = null,
        val startedNanos: Long? = null,
        val respondedNanos: Long? = null,
        val source: String = "service",
        override val perturbed: Boolean = false,
        val cancelled: Boolean = false,
    ) : AgentFact

    @Serializable
    @SerialName("screen")
    data class Screen(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val widthPixels: Int,
        val heightPixels: Int,
        val imageWidth: Int,
        val imageHeight: Int,
        val jpegBase64: String = "",
        val density: Float,
        val nodes: List<SemanticsNodeFact>? = null,
        override val perturbed: Boolean = false,
        @Transient
        val jpegBytes: ByteArray? = null,
    ) : AgentFact {
        fun resolvedJpegBytes(): ByteArray? =
            jpegBytes ?: jpegBase64.takeIf { it.isNotEmpty() }?.let { runCatching { Base64.decode(it) }.getOrNull() }

        fun withBase64(): Screen =
            if (jpegBase64.isNotEmpty() || jpegBytes == null) this else copy(jpegBase64 = Base64.encode(jpegBytes))

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Screen) return false
            return sequence == other.sequence &&
                monotonicNanos == other.monotonicNanos &&
                widthPixels == other.widthPixels &&
                heightPixels == other.heightPixels &&
                imageWidth == other.imageWidth &&
                imageHeight == other.imageHeight &&
                jpegBase64 == other.jpegBase64 &&
                density == other.density &&
                nodes == other.nodes &&
                perturbed == other.perturbed &&
                (jpegBytes?.contentEquals(other.jpegBytes) ?: (other.jpegBytes == null))
        }

        override fun hashCode(): Int {
            var result = sequence.hashCode()
            result = 31 * result + monotonicNanos.hashCode()
            result = 31 * result + widthPixels
            result = 31 * result + heightPixels
            result = 31 * result + imageWidth
            result = 31 * result + imageHeight
            result = 31 * result + jpegBase64.hashCode()
            result = 31 * result + density.hashCode()
            result = 31 * result + (nodes?.hashCode() ?: 0)
            result = 31 * result + perturbed.hashCode()
            result = 31 * result + (jpegBytes?.contentHashCode() ?: 0)
            return result
        }
    }

    @Serializable
    @SerialName("frame")
    data class Frame(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val durationMillis: Double,
        val jank: Boolean,
        val frameIntervalMillis: Double,
        override val perturbed: Boolean = false,
    ) : AgentFact

    @Serializable
    @SerialName("memory")
    data class Memory(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val usedBytes: Long,
        val totalBytes: Long,
        val nativeBytes: Long = 0,
        override val perturbed: Boolean = false,
    ) : AgentFact

    @Serializable
    @SerialName("socket")
    data class Socket(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val connection: String,
        val url: String,
        val event: String,
        val text: String? = null,
        val bytes: Long = 0,
        val binary: Boolean = false,
        val heartbeat: Boolean = false,
        val code: Int? = null,
        override val perturbed: Boolean = false,
    ) : AgentFact

    @Serializable
    @SerialName("startup")
    data class Startup(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val firstFrameMillis: Double,
        val kind: String,
        override val perturbed: Boolean = false,
        val milestones: Map<String, Double> = emptyMap(),
    ) : AgentFact

    /**
     * An FFI / cross-language RPC boundary crossing (`T1` in-process, `T2` SHM/UDS, `T3` Net).
     */
    @Serializable
    @SerialName("ffi")
    data class FfiCall(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val opId: Int,
        val service: String,
        val method: String,
        val localityTier: String,
        val durationNanos: Long,
        val statusCode: Int,
        val requestBytes: Long = 0,
        val responseBytes: Long = 0,
        val correlationId: String? = null,
        override val perturbed: Boolean = false,
    ) : AgentFact

    /** User or app-emitted timeline bookmark (`agent.mark(label)`). */
    @Serializable
    @SerialName("bookmark")
    data class Bookmark(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val label: String,
        val attributes: Map<String, String> = emptyMap(),
        val correlationId: String? = null,
        override val perturbed: Boolean = false,
    ) : AgentFact

    /**
     * A crash or an ANR, replayed on the next connection.
     *
     * The agent cannot deliver this while it is dying, so it is persisted and sent at handshake.
     * That is the whole reason the agent writes to disk at all.
     */
    @Serializable
    @SerialName("graph")
    data class Graph(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val shape: kotlinx.serialization.json.JsonElement,
        override val perturbed: Boolean = false,
    ) : AgentFact

    @Serializable
    @SerialName("crash")
    data class Crash(
        override val sequence: Long,
        override val monotonicNanos: Long,
        val epochMillis: Long,
        val kind: String,
        val message: String,
        val stack: String,
        val threadName: String,
        /** The facts buffered immediately before the crash, oldest first. */
        val precedingFacts: List<String> = emptyList(),
        override val perturbed: Boolean = false,
    ) : AgentFact
}

@Serializable
enum class LogLevel { Verbose, Debug, Info, Warn, Error, Assert }

@Serializable
enum class PortEventKind { Created, Connected, Disconnected, Invoked, Failed }

/** A stream the workbench can subscribe to, named by the capability that produces it. */
@Serializable
data class StreamSubscription(
    val capability: String,
    /** Resume point; facts at or below this sequence are not resent. */
    val sinceSequence: Long = 0,
    /** Producer-side filter, interpreted by the capability. */
    val selector: String = "",
    val bufferPolicy: BufferPolicy = BufferPolicy.DropOldest,
)

/**
 * What the agent does when the desktop cannot keep up.
 *
 * The producer never blocks: an app that stutters because a developer tool is slow is worse than
 * a tool that admits it lost data, so both policies drop and report.
 */
@Serializable
enum class BufferPolicy {
    /** Keep the newest; for event streams where history matters less than currency. */
    DropOldest,

    /** Keep only the latest value; for state that supersedes itself. */
    Conflate,
}

/** One frame on the carrier. */
@Serializable
sealed interface CarrierFrame {
    @Serializable
    @SerialName("hello")
    data class Hello(val descriptor: AgentDescriptor) : CarrierFrame

    @Serializable
    @SerialName("subscribe")
    data class Subscribe(val subscription: StreamSubscription) : CarrierFrame

    @Serializable
    @SerialName("unsubscribe")
    data class Unsubscribe(val capability: String) : CarrierFrame

    @Serializable
    @SerialName("fact")
    data class Facts(
        val capability: String,
        val facts: List<AgentFact>,
        /** Non-zero when the buffer policy discarded facts before this batch. */
        val droppedSinceCursor: Long = 0,
    ) : CarrierFrame

    @Serializable
    @SerialName("command")
    data class Command(val request: AgentCommand) : CarrierFrame

    @Serializable
    @SerialName("result")
    data class Result(val result: AgentCommandResult) : CarrierFrame

    /** Clock handshake; the desktop derives the offset from the round trip. */
    @Serializable
    @SerialName("ping")
    data class Ping(val token: String, val agentMonotonicNanos: Long = 0) : CarrierFrame

    @Serializable
    @SerialName("goodbye")
    data class Goodbye(val reason: String) : CarrierFrame {
        companion object {
            const val Replaced = "replaced"
            const val Unauthorized = "unauthorized"
            const val LeaseExpired = "lease_expired"
        }
    }

    /** Server-to-client zero-trust authentication challenge issued immediately upon connect. */
    @Serializable
    @SerialName("auth.challenge")
    data class AuthChallenge(
        val agentId: String,
        val mode: DevToolsMode,
        val nonceHex: String,
        val expiresAtMillis: Long,
    ) : CarrierFrame

    /** Client-to-server signed response to [AuthChallenge]. */
    @Serializable
    @SerialName("auth.response")
    data class AuthResponse(
        val keyId: String,
        val signatureHex: String,
    ) : CarrierFrame

    /** Server-to-client verdict after verifying [AuthResponse]. */
    @Serializable
    @SerialName("auth.result")
    data class AuthResult(
        val accepted: Boolean,
        val reason: String = "",
        val leaseExpiresAtMillis: Long? = null,
    ) : CarrierFrame
}

/**
 * A write, addressed by capability.
 *
 * Commands are data rather than methods so the desktop can plan one, show it for approval and
 * record the receipt without the agent needing to know about any of that.
 */
@Serializable
data class AgentCommand(
    val id: String,
    val capability: String,
    val action: String,
    val arguments: Map<String, String> = emptyMap(),
)

@Serializable
data class NetworkConditions(
    val latencyMillis: Long = 0,
    val failureRate: Double = 0.0,
    val offline: Boolean = false,
    val blocked: List<String> = emptyList(),
)

@Serializable
data class AgentCommandResult(
    val id: String,
    val accepted: Boolean,
    val detail: String = "",
    val payload: String? = null,
)
