package dev.shibasis.reaktor.media.speech

import dev.shibasis.reaktor.state.StateMachine
import kotlin.time.Duration.Companion.seconds

/**
 * Operational phases for a full-duplex voice session with barge-in interruption:
 * `Idle -> Listening -> Thinking -> Speaking -> Interrupted -> Listening | Idle`.
 */
enum class VoicePhase {
    Idle,
    Listening,
    Thinking,
    Speaking,
    Interrupted,
}

object VoiceSessionLifecycle : StateMachine<VoicePhase>(
    states = VoicePhase.entries,
    entry = setOf(VoicePhase.Idle),
    finals = emptySet(),
    inFlight = setOf(VoicePhase.Listening, VoicePhase.Thinking, VoicePhase.Speaking),
    name = "VoiceSessionLifecycle",
) {
    val startListening by move(setOf(VoicePhase.Idle, VoicePhase.Interrupted), into = VoicePhase.Listening)
    val utteranceFinalized by move(VoicePhase.Listening, into = VoicePhase.Thinking)
    val listeningTimedOut by move(VoicePhase.Listening, into = VoicePhase.Idle, after = 30.seconds)
    val beginSpeaking by move(setOf(VoicePhase.Idle, VoicePhase.Thinking), into = VoicePhase.Speaking)
    val thinkingTimedOut by move(VoicePhase.Thinking, into = VoicePhase.Idle, after = 45.seconds)
    val bargeIn by move(setOf(VoicePhase.Thinking, VoicePhase.Speaking), into = VoicePhase.Interrupted)
    val speechFinished by move(VoicePhase.Speaking, into = VoicePhase.Idle)
    val speechTimedOut by move(VoicePhase.Speaking, into = VoicePhase.Idle, after = 120.seconds)
    val cancelToIdle by move(
        setOf(VoicePhase.Listening, VoicePhase.Thinking, VoicePhase.Speaking, VoicePhase.Interrupted),
        into = VoicePhase.Idle,
    )
}

enum class BargeInTrigger {
    VadSpeechOnset,
    UserTap,
    ExternalInterrupt,
}

data class BargeInEvent(
    val trigger: BargeInTrigger,
    val interruptedUtteranceId: String?,
    val spokenOffsetChars: Int,
    val timestampMillis: Long,
)

enum class VoiceAuthority {
    SteerOnly,
    HardwareCustodyRequired,
}

data class VoiceTurn(
    val turnId: Long,
    val transcript: String,
    val interruptedUtteranceId: String?,
    val startedAtMillis: Long,
    val finalizedAtMillis: Long,
    val authority: VoiceAuthority,
    val stoppedAtMillis: Long? = null,
) {
    val latencyMillis: Long
        get() = (finalizedAtMillis - startedAtMillis).coerceAtLeast(0L)

    val releaseToFinalLatencyMillis: Long
        get() = (finalizedAtMillis - (stoppedAtMillis ?: startedAtMillis)).coerceAtLeast(0L)

    val canBypassHardwareCustody: Boolean
        get() = false
}

/**
 * Classifies finalized voice utterances for agent steering while enforcing the custody invariant:
 * spoken commands may steer an active run, but voice alone never satisfies hardware biometric
 * presence required for red-list or production approvals.
 */
object VoiceCustodyPolicy {
    private val ESCALATION_PATTERNS: List<Regex> = listOf(
        Regex("\\bapprov(?:e|ed|ing|al)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bauthori[sz](?:e|ed|ing)\\b", RegexOption.IGNORE_CASE),
        Regex("\\bbypass(?:ed|ing)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bconfirm(?:ed|ing)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdelete\\s+prod(?:uction)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdeploy\\s+to\\s+prod(?:uction)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bdrop\\s+table\\b", RegexOption.IGNORE_CASE),
        Regex("\\bforce\\s+push\\b", RegexOption.IGNORE_CASE),
        Regex("\\bgrant\\s+(?:approval|permission|access|release)\\b", RegexOption.IGNORE_CASE),
        Regex("\\boverride\\b", RegexOption.IGNORE_CASE),
        Regex("\\brelease\\s+to\\s+prod(?:uction)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bship\\s+to\\s+prod(?:uction)?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bsign\\s+off\\b", RegexOption.IGNORE_CASE),
        Regex("\\bsubmit\\s+(?:to\\s+)?(?:app\\s+store|play\\s+store|prod(?:uction)?)\\b", RegexOption.IGNORE_CASE),
    )

    private val PENDING_GATE_AFFIRMATIVE_PATTERNS: List<Regex> = listOf(
        Regex("^(?:yes|yep|yeah|sure|ok|okay|lgtm|proceed|accept|go\\s+ahead)\\b", RegexOption.IGNORE_CASE),
        Regex("\\b(?:ship|release|publish|submit|allow|do)\\s+it\\b", RegexOption.IGNORE_CASE),
    )

    fun classify(transcript: String): VoiceAuthority {
        val normalized = transcript.trim()
        if (normalized.isEmpty()) return VoiceAuthority.SteerOnly
        return if (ESCALATION_PATTERNS.any { it.containsMatchIn(normalized) }) {
            VoiceAuthority.HardwareCustodyRequired
        } else {
            VoiceAuthority.SteerOnly
        }
    }

    fun requiresHardwareCustody(transcript: String, hasPendingRedListGate: Boolean): Boolean {
        val normalized = transcript.trim()
        if (normalized.isEmpty()) return false
        if (classify(normalized) == VoiceAuthority.HardwareCustodyRequired) return true
        return hasPendingRedListGate && PENDING_GATE_AFFIRMATIVE_PATTERNS.any { it.containsMatchIn(normalized) }
    }

    fun satisfiesRedListCustody(turn: VoiceTurn): Boolean = turn.canBypassHardwareCustody
}

data class VoiceSessionState(
    val phase: VoicePhase = VoicePhase.Idle,
    val partialTranscript: String = "",
    val finalTranscript: String? = null,
    val activeUtteranceId: String? = null,
    val lastSpokenRange: SpokenRange? = null,
    val lastBargeIn: BargeInEvent? = null,
    val lastError: RecognitionError? = null,
    val turnCount: Int = 0,
)

/**
 * Deterministic in-memory [SpeechSynthesizer] counterpart to [InMemorySpeechRecognizer] for tests
 * and previews without a native TTS engine.
 */
class InMemorySpeechSynthesizer(
    private val voices: List<Voice> = emptyList(),
) : SpeechSynthesizer<Unit>(Unit) {
    private var speaking: Boolean = false
    private var activeId: String? = null
    private val spoken = ArrayList<Pair<String, String>>()

    val spokenUtterances: List<Pair<String, String>> get() = spoken.toList()

    var stopCount: Int = 0
        private set

    var lastRate: Float = 1.0f
        private set

    var selectedVoiceId: String? = null
        private set

    override fun speak(text: String, utteranceId: String) {
        speaking = true
        activeId = utteranceId
        spoken += utteranceId to text
        emit(SpeechEvent.Started(utteranceId))
    }

    override fun stop() {
        stopCount++
        speaking = false
        activeId = null
    }

    override fun setRate(rate: Float) {
        lastRate = rate
    }

    override fun availableVoices(): List<Voice> = voices

    override fun setVoice(id: String?) {
        if (id == null || voices.any { it.id == id }) {
            selectedVoiceId = id
        }
    }

    override fun isSpeaking(): Boolean = speaking

    override fun shutdown() {
        speaking = false
        activeId = null
    }

    fun feedRange(utteranceId: String, start: Int, end: Int): Boolean =
        emit(SpeechEvent.Range(utteranceId, SpokenRange(utteranceId, start, end)))

    fun feedDone(utteranceId: String): Boolean {
        if (activeId == utteranceId) {
            speaking = false
            activeId = null
        }
        return emit(SpeechEvent.Done(utteranceId))
    }

    fun feedError(utteranceId: String, message: String): Boolean {
        if (activeId == utteranceId) {
            speaking = false
            activeId = null
        }
        return emit(SpeechEvent.Error(utteranceId, message))
    }
}
