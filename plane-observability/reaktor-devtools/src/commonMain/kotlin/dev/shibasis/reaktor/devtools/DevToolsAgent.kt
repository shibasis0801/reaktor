package dev.shibasis.reaktor.devtools

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlin.uuid.Uuid

/**
 * What the agent will let the workbench do.
 *
 * A release build sets [mode] to [DevToolsMode.ReleaseSafe] (or [writable] to false), which is
 * enforced centrally in [DevToolsAgent] rather than trusted to individual command implementations.
 */
data class AgentPolicy(
    val writable: Boolean = true,
    /** Payload capture. Off until the redaction contract exists; descriptors are not payloads. */
    val captureValues: Boolean = false,
    val logLevel: LogLevel = LogLevel.Debug,
    val factCapacity: Int = 512,
    val mode: DevToolsMode = if (writable) DevToolsMode.DebugFull else DevToolsMode.ReleaseSafe,
    /** Explicit opt-in for HTTP body cloning (never enabled in ReleaseSafe). */
    val captureBodies: Boolean = false,
    /** Screen mirroring and screenshots stay disabled in ReleaseSafe unless explicitly allowed. */
    val captureScreenInRelease: Boolean = false,
    /** In ReleaseSafe, stay dormant (no listener, disabled streams) until explicitly woken. */
    val dormant: Boolean = false,
    /** Maximum lease duration when woken in ReleaseSafe mode. */
    val maxLeaseMillis: Long = 15 * 60 * 1_000L,
    /** Public keys authorized to attach via challenge-response handshake. Empty disables auth. */
    val allowedPublicKeys: List<AuthPublicKey> = emptyList(),
) {
    /** Effective write permission: always false outside [DevToolsMode.DebugFull]. */
    val effectiveWritable: Boolean get() = writable && mode == DevToolsMode.DebugFull

    companion object {
        fun releaseSafe(
            allowedPublicKeys: List<AuthPublicKey> = emptyList(),
            dormant: Boolean = true,
            captureScreenInRelease: Boolean = false,
            maxLeaseMillis: Long = 15 * 60 * 1_000L,
        ): AgentPolicy = AgentPolicy(
            writable = false,
            captureValues = false,
            logLevel = LogLevel.Info,
            factCapacity = 256,
            mode = DevToolsMode.ReleaseSafe,
            captureBodies = false,
            captureScreenInRelease = captureScreenInRelease,
            dormant = dormant,
            maxLeaseMillis = maxLeaseMillis,
            allowedPublicKeys = allowedPublicKeys,
        )

        fun disabled(): AgentPolicy = AgentPolicy(
            writable = false,
            mode = DevToolsMode.Disabled,
            dormant = true,
            factCapacity = 0,
        )
    }
}

/** A write the agent knows how to perform, declared with the capability that owns it. */
interface CommandHandler {
    val capability: String
    val actions: Set<String>
    suspend fun execute(command: AgentCommand): AgentCommandResult
}

/** Produces a bounded snapshot of the running UI. Supplied by the Compose layer. */
interface SemanticsProvider {
    suspend fun capture(rootId: String, maxDepth: Int, maxNodes: Int): SemanticsSnapshot
}

/** Produces a PNG of the current surface. Supplied by the Compose layer. */
interface ScreenshotProvider {
    suspend fun capture(): ScreenshotResponse
}

/**
 * The agent embedded in the app.
 *
 * It owns the streams, the policy and the command registry, and it is deliberately ignorant of how
 * it is reached: [DevToolsHost] serves it over whatever channel the platform provides. Constructing
 * one costs a handful of allocations and starts nothing; [start] is what makes it live.
 */
class DevToolsAgent(
    val applicationId: String,
    val displayName: String,
    val revision: AgentRevision = AgentRevision.Unknown,
    val policy: AgentPolicy = AgentPolicy(),
    val agentId: String = Uuid.random().toString(),
    /** Off in a build that cannot afford a per-frame callback; on by default in a debug build. */
    private val recordVitals: Boolean = true,
    private val platform: DevToolsPlatformInfo = devToolsPlatformInfo(),
    private val applicationSessionProvider: () -> String? = { null },
) {
    private val scope = CoroutineScope(
        SupervisorJob() + CoroutineName("reaktor-devtools") + CoroutineExceptionHandler { _, failure ->
            log.warn("devtools", "The agent recovered from ${failure::class.simpleName}: ${failure.message}")
        },
    )

    private val initialStreamsEnabled: Boolean = policy.mode != DevToolsMode.Disabled && !policy.dormant
    private val effectiveCapacity: Int = policy.factCapacity.coerceAtLeast(1)

    val portEvents = FactStream(AgentCapability.PortEvents, effectiveCapacity, initialEnabled = initialStreamsEnabled)
    val traffic = FactStream(AgentCapability.Traffic, effectiveCapacity, initialEnabled = initialStreamsEnabled)
    val logs = FactStream(AgentCapability.Logs, effectiveCapacity, initialEnabled = initialStreamsEnabled)
    val frames = FactStream(AgentCapability.FrameVitals, effectiveCapacity, initialEnabled = initialStreamsEnabled)
    val memory = FactStream(AgentCapability.MemoryVitals, 64, BufferPolicy.Conflate, initialEnabled = initialStreamsEnabled)
    val crashes = FactStream(AgentCapability.Crash, 16, initialEnabled = policy.mode != DevToolsMode.Disabled)
    val startup = FactStream(AgentCapability.StartupVitals, 4, initialEnabled = policy.mode != DevToolsMode.Disabled)
    val screen = FactStream(AgentCapability.Screen, 1, BufferPolicy.Conflate, recentCapacity = 0, initialEnabled = initialStreamsEnabled)
    val graph = FactStream(AgentCapability.GraphShape, 1, BufferPolicy.Conflate, recentCapacity = 0, initialEnabled = initialStreamsEnabled)
    val ffiCalls = FactStream(AgentCapability.FfiCalls, effectiveCapacity, initialEnabled = initialStreamsEnabled)
    val bookmarks = FactStream(AgentCapability.Bookmarks, 128, initialEnabled = initialStreamsEnabled)

    private val streams = listOf(portEvents, traffic, logs, frames, memory, crashes, startup, screen, graph, ffiCalls, bookmarks)
        .associateBy { it.capability }

    val log = LogSink(logs, policy.logLevel, platform::mirrorLog)

    /** The interceptor to install on the app's service client, so HTTP and FFI traffic are captured at source. */
    val trafficTap = TrafficTap(traffic, ffiStream = ffiCalls)

    var semanticsProvider: SemanticsProvider? = null
    var screenshotProvider: ScreenshotProvider? = null
    var screenFeed: ScreenFeedHandle? = null

    private val commands = mutableListOf<CommandHandler>()
    private val started = MutableStateFlow(false)
    val running: StateFlow<Boolean> = started

    private val awakeState = MutableStateFlow(policy.mode != DevToolsMode.Disabled && !policy.dormant)
    val awake: StateFlow<Boolean> = awakeState

    private val leaseDeadlineState = MutableStateFlow<Long?>(null)
    val leaseDeadlineMillis: StateFlow<Long?> = leaseDeadlineState
    private var leaseJob: Job? = null

    private val crashes0 = crashStore(applicationId)
    private var crashHook: Cancellable? = null
    private var vitals: VitalsRecorder? = null

    val watches = PortWatches()

    init {
        if (policy.effectiveWritable) {
            commands += portWatchHandler()
        }
    }

    /**
     * Wakes a dormant [DevToolsMode.ReleaseSafe] agent for at most [leaseMillis] (clamped to
     * [AgentPolicy.maxLeaseMillis]), enabling streams and allowing [DevToolsHost] to accept a
     * connection. Ignored when [AgentPolicy.mode] is [DevToolsMode.Disabled].
     */
    fun wake(leaseMillis: Long = policy.maxLeaseMillis): Long? {
        if (policy.mode == DevToolsMode.Disabled) return null
        val bounded = leaseMillis.coerceIn(1_000L, policy.maxLeaseMillis)
        val deadline = epochMillis() + bounded
        leaseDeadlineState.value = deadline
        streams.values.forEach { it.enabled = true }
        awakeState.value = true
        leaseJob?.cancel()
        leaseJob = scope.launch {
            delay(bounded)
            if (leaseDeadlineState.value == deadline) sleep()
        }
        return deadline
    }

    /**
     * Verifies a signed wake token (e.g. from Android `am broadcast` or iOS deep link) against
     * [AgentPolicy.allowedPublicKeys] before waking a dormant [DevToolsMode.ReleaseSafe] agent.
     *
     * Never wakes on an unsigned or invalid token when [AgentPolicy.allowedPublicKeys] is configured
     * or when [AgentPolicy.mode] is [DevToolsMode.ReleaseSafe].
     */
    fun wakeSigned(
        timestampMillis: Long,
        keyId: String,
        signatureHex: String,
        leaseMillis: Long = policy.maxLeaseMillis,
    ): AuthVerification {
        if (policy.mode == DevToolsMode.Disabled) {
            return AuthVerification(false, "DevTools is disabled in this build")
        }
        val verdict = DevToolsAuthenticator.verifyWake(
            applicationId = applicationId,
            timestampMillis = timestampMillis,
            keyId = keyId,
            signatureHex = signatureHex,
            allowedKeys = policy.allowedPublicKeys,
            nowMillis = epochMillis(),
        )
        if (!verdict.accepted) return verdict
        wake(leaseMillis)
        return verdict
    }

    /**
     * Parses a signed wake URL (`<scheme>://devtools/wake?ts=...&keyId=...&sig=...[&leaseMillis=...]`)
     * and wakes the agent only when the Ed25519/HMAC signature verifies.
     */
    fun wakeFromSignedUrl(url: String): AuthVerification {
        val query = url.substringAfter('?', "")
        if (query.isEmpty()) return AuthVerification(false, "Missing wake query parameters")
        val params = query.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
        }.toMap()
        val ts = params["ts"]?.toLongOrNull()
            ?: return AuthVerification(false, "Missing wake timestamp")
        val keyId = params["keyId"]?.takeIf(String::isNotBlank)
            ?: return AuthVerification(false, "Missing wake keyId")
        val sig = params["sig"]?.takeIf(String::isNotBlank)
            ?: return AuthVerification(false, "Missing wake signature")
        val lease = params["leaseMillis"]?.toLongOrNull() ?: policy.maxLeaseMillis
        return wakeSigned(ts, keyId, sig, lease)
    }

    /** Returns a woken release agent to its zero-overhead dormant state. */
    fun sleep() {
        leaseJob?.cancel()
        leaseJob = null
        leaseDeadlineState.value = null
        if (policy.dormant) {
            awakeState.value = false
            streams.values.forEach { stream ->
                if (stream !== crashes && stream !== startup) stream.enabled = false
            }
        }
    }

    /** Records an explicit timeline bookmark (`agent.mark("checkout_loaded")`). */
    fun mark(label: String, attributes: Map<String, String> = emptyMap(), correlationId: String? = null) {
        bookmarks.emit { sequence, nanos ->
            AgentFact.Bookmark(
                sequence = sequence,
                monotonicNanos = nanos,
                label = label,
                attributes = attributes.mapValues { (k, v) ->
                    if (sensitiveFieldName.containsMatchIn(k)) "***" else v.masked()
                },
                correlationId = correlationId,
            )
        }
    }

    fun register(handler: CommandHandler): DevToolsAgent = apply { commands += handler }

    fun unregister(handler: CommandHandler) {
        commands -= handler
    }

    fun subscribed(capability: String) {
        if (capability == AgentCapability.Screen) screenFeed?.refresh()
    }

    fun epochMillis(): Long = platform.epochMillis()

    fun publishGraph(shape: kotlinx.serialization.json.JsonElement) = graph.emit { sequence, nanos -> AgentFact.Graph(sequence, nanos, shape) }

    fun stream(capability: String): FactStream? = streams[capability]

    /**
     * Brings the agent to life.
     *
     * Order matters: the streams start first so the crash replay has somewhere to go, the crash
     * hook goes in before vitals so a crash during startup is still caught, and pending reports
     * from the previous run are replayed last so they arrive as the oldest facts.
     */
    fun start(): Job = scope.launch {
        if (policy.mode == DevToolsMode.Disabled || started.value) return@launch
        started.value = true
        streams.values.forEach { it.start(scope) }
        // Every optional capability is installed defensively. A developer tool that takes the app
        // down because a platform API had thread affinity it did not document is worse than one
        // that quietly reports the capability as absent — and that is exactly what happened here
        // with `Choreographer.getInstance()` off the main looper.
        crashHook = runCatching { installCrashHandler(this@DevToolsAgent, crashes0) }.getOrNull()
        if (recordVitals) {
            val onDemand = policy.mode == DevToolsMode.ReleaseSafe || policy.dormant
            runCatching { VitalsRecorder(this@DevToolsAgent, onDemand = onDemand).also { vitals = it }.start(scope) }
        }
        runCatching { replayPendingCrashes() }
    }

    /**
     * Delivers reports written by a previous run.
     *
     * A crashing process cannot send anything, so the crash the developer most wants to see is
     * always one connection behind. Replaying at startup is what closes that gap.
     */
    private suspend fun replayPendingCrashes() {
        val pending = crashes0.readAll()
        if (pending.isEmpty()) return
        pending.forEach { raw ->
            crashes.emit { sequence, nanos -> parseCrashReport(raw, sequence, nanos) }
        }
        crashes0.clear()
    }

    fun stop() {
        started.value = false
        vitals?.stop()
        crashHook?.cancel()
        scope.cancel()
    }

    /**
     * The handshake payload.
     *
     * Capabilities are derived from what is actually wired rather than declared by hand, so an
     * agent cannot advertise a provider it does not have. A missing one is reported with the reason
     * instead of being omitted — "no screenshot provider" is a more useful answer than silence.
     */
    fun describe(): AgentDescriptor = AgentDescriptor(
        agentId = agentId,
        applicationId = applicationId,
        displayName = displayName,
        platform = platform.name,
        osVersion = platform.osVersion,
        deviceModel = platform.deviceModel,
        revision = revision,
        capabilities = capabilities(),
        epochMillis = platform.epochMillis(),
        monotonicNanos = DevToolsClock.nanos(),
        writable = policy.effectiveWritable,
        applicationSession = runCatching { applicationSessionProvider() }.getOrNull()
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,96}")) },
        mode = policy.mode,
    )

    /**
     * What this agent can do, one entry per name.
     *
     * The merge at the end is load-bearing. A capability can be both a stream and a control —
     * `logs` is exactly that: it streams, and it accepts a level change. Adding both produced two
     * entries under one name, and since [AgentDescriptor.capability] answers with the first match,
     * whichever was added second became unreachable. A workbench asking whether it could change the
     * log level got the stream's `Read` entry and concluded it could not.
     *
     * Merged, the entry says both things without contradicting itself: [Fidelity.Interactive]
     * already means "accepts commands that change the running system", so the fidelity carries the
     * control and the safety keeps describing how the capability is *reached*. Safety therefore
     * settles on the most permissive contributor — a read-only build can still subscribe to logs —
     * and the write is refused where it is actually enforced, in [execute], for every handler at
     * once.
     */
    private fun capabilities(): List<AgentCapability> = declaredCapabilities()
        .groupBy { it.name }
        .map { (_, declared) -> declared.reduce(::mergeCapability) }

    private fun mergeCapability(left: AgentCapability, right: AgentCapability): AgentCapability {
        // Reachable through any of its facets is reachable. A refusal only survives when every
        // facet was refused, and then the first reason is the one that explains it.
        val reachable = listOf(left, right).filter { it.available }
        // Only a facet that is actually served may raise the rung. Otherwise a read-only build,
        // where the stream is live and the command is refused, would still advertise `Interactive`
        // — claiming it accepts commands that it will in fact turn away.
        val contributing = reachable.ifEmpty { listOf(left, right) }
        return AgentCapability(
            name = left.name,
            fidelity = contributing.maxOf { it.fidelity },
            safety = contributing.minOf { it.safety },
            unavailableReason = if (reachable.isNotEmpty()) null
            else left.unavailableReason ?: right.unavailableReason,
        )
    }

    private fun declaredCapabilities(): List<AgentCapability> = buildList {
        add(
            AgentCapability(
                AgentCapability.Semantics,
                if (semanticsProvider != null) Fidelity.Snapshot else Fidelity.Static,
                unavailableReason = if (semanticsProvider == null) "No semantics provider is installed" else null,
            )
        )
        val screenAllowed = policy.mode == DevToolsMode.DebugFull || policy.captureScreenInRelease
        add(
            AgentCapability(
                AgentCapability.Screenshot,
                Fidelity.Snapshot,
                unavailableReason = when {
                    !screenAllowed -> "Screen capture is disabled in ReleaseSafe mode"
                    screenshotProvider == null -> "No screenshot provider is installed"
                    else -> null
                },
            )
        )
        add(
            AgentCapability(
                AgentCapability.Screen,
                Fidelity.Stream,
                unavailableReason = when {
                    !screenAllowed -> "Screen capture is disabled in ReleaseSafe mode"
                    screenFeed == null -> "The app root is not wrapped in ReaktorDevTools"
                    else -> null
                },
            )
        )
        add(AgentCapability(AgentCapability.Logs, Fidelity.Stream))
        add(AgentCapability(AgentCapability.PortEvents, Fidelity.Attributed))
        add(AgentCapability(AgentCapability.GraphShape, Fidelity.Stream))
        add(AgentCapability(AgentCapability.Traffic, Fidelity.Attributed))
        add(AgentCapability(AgentCapability.FfiCalls, Fidelity.Attributed))
        add(AgentCapability(AgentCapability.Bookmarks, Fidelity.Stream))
        add(AgentCapability(AgentCapability.FrameVitals, platform.frameVitalsFidelity))
        add(AgentCapability(AgentCapability.MemoryVitals, platform.memoryVitalsFidelity))
        add(AgentCapability(AgentCapability.Crash, Fidelity.Capture))
        add(
            AgentCapability(
                AgentCapability.StartupVitals,
                Fidelity.Capture,
                unavailableReason = if (millisSinceProcessStart() == null) "This platform does not report when the process started" else null,
            )
        )
        commands.forEach { handler ->
            add(
                AgentCapability(
                    handler.capability,
                    Fidelity.Interactive,
                    CommandSafety.Write,
                    unavailableReason = if (policy.effectiveWritable) null else "This build serves reads only",
                )
            )
        }
    }

    /**
     * Runs a command, or says why it will not.
     *
     * The writable check lives here because it must hold for every handler, including ones added
     * later by an app that never thought about release builds.
     */
    suspend fun execute(command: AgentCommand): AgentCommandResult {
        if (!policy.effectiveWritable) {
            return AgentCommandResult(command.id, false, "This build serves reads only")
        }
        val handler = commands.firstOrNull {
            it.capability == command.capability && command.action in it.actions
        } ?: return AgentCommandResult(
            command.id,
            false,
            "No handler for ${command.capability}/${command.action}",
        )
        return runCatching { handler.execute(command) }.getOrElse {
            AgentCommandResult(command.id, false, it.message ?: it::class.simpleName ?: "failed")
        }
    }

    suspend fun semantics(request: SemanticsRequest): SemanticsSnapshot {
        val raw = semanticsProvider?.capture(request.rootId, request.maxDepth, request.maxNodes)
            ?: SemanticsSnapshot(emptyList(), truncated = false, capturedAtNanos = DevToolsClock.nanos())
        if (policy.mode == DevToolsMode.ReleaseSafe) {
            return raw.copy(nodes = raw.nodes.map { it.scrubForRelease() })
        }
        return raw
    }

    suspend fun screenshot(): ScreenshotResponse {
        if (policy.mode != DevToolsMode.DebugFull && !policy.captureScreenInRelease) {
            return ScreenshotResponse("", 0, 0, "Screen capture is disabled in ReleaseSafe mode")
        }
        return screenshotProvider?.capture()
            ?: ScreenshotResponse("", 0, 0, "No screenshot provider is installed")
    }

    fun scope(): CoroutineScope = scope
}

/** Handle implemented by UI screen-streaming adapters so headless DevTools stays Compose-free. */
fun interface ScreenFeedHandle {
    fun refresh()
}

/** Platform identity and the platform-specific readings the agent cannot take itself. */
interface DevToolsPlatformInfo {
    val name: String
    val osVersion: String
    val deviceModel: String
    val frameVitalsFidelity: Fidelity
    val memoryVitalsFidelity: Fidelity
    fun epochMillis(): Long
    fun mirrorLog(level: LogLevel, subsystem: String, message: String)
}

expect fun devToolsPlatformInfo(): DevToolsPlatformInfo
