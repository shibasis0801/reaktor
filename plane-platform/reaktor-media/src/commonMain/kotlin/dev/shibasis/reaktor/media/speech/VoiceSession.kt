package dev.shibasis.reaktor.media.speech

import dev.shibasis.reaktor.core.framework.CreateSlot
import dev.shibasis.reaktor.core.framework.Feature
import dev.shibasis.reaktor.core.time.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Full-duplex voice session coordinating streaming STT ([SpeechRecognizer]), streaming TTS
 * ([SpeechSynthesizer]), [VoiceSessionLifecycle], and explicit barge-in interruption without
 * leaking stale playback state across turns.
 */
class VoiceSession(
    private val recognizer: SpeechRecognizer<*>,
    private val synthesizer: SpeechSynthesizer<*>,
    private val defaultRequest: RecognitionRequest = RecognitionRequest(),
    private val clock: () -> Long = { SystemClock.nowMillis() },
) {
    private val _state = MutableStateFlow(VoiceSessionState())
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    private val _bargeIns = MutableSharedFlow<BargeInEvent>(extraBufferCapacity = 16)
    val bargeIns: SharedFlow<BargeInEvent> = _bargeIns.asSharedFlow()

    private val _turns = MutableSharedFlow<VoiceTurn>(extraBufferCapacity = 16)
    val turns: SharedFlow<VoiceTurn> = _turns.asSharedFlow()

    val isAvailable: Boolean
        get() = recognizer.isAvailable()

    var lastTurn: VoiceTurn? = null
        private set

    private var utteranceSeq: Long = 0L
    private var collectorJobs: List<Job> = emptyList()
    private var streamJob: Job? = null
    private val activeUtterances = LinkedHashSet<String>()
    private var streamCompleted: Boolean = true
    private var listeningStartedAtMillis: Long = 0L
    private var listeningStoppedAtMillis: Long? = null
    private var interruptedUtteranceForNextTurn: String? = null

    fun bind(scope: CoroutineScope) {
        unbind()
        collectorJobs = listOf(
            scope.launch { recognizer.events.collect(::onRecognitionEvent) },
            scope.launch { synthesizer.events.collect(::onSpeechEvent) },
        )
    }

    fun unbind() {
        streamJob?.cancel()
        streamJob = null
        collectorJobs.forEach { it.cancel() }
        collectorJobs = emptyList()
    }

    fun startListening(request: RecognitionRequest = defaultRequest): Boolean {
        val current = _state.value.phase
        if (current == VoicePhase.Listening) return true
        if (current == VoicePhase.Speaking || current == VoicePhase.Thinking) {
            interrupt(BargeInTrigger.UserTap, resumeListening = true, request = request)
            return _state.value.phase == VoicePhase.Listening
        }
        if (!VoiceSessionLifecycle.allows(current, VoicePhase.Listening)) return false
        if (!recognizer.isAvailable()) {
            _state.update { it.copy(phase = VoicePhase.Idle, lastError = RecognitionError.Unavailable) }
            return false
        }
        activeUtterances.clear()
        streamCompleted = true
        synthesizer.stop()
        listeningStartedAtMillis = clock()
        listeningStoppedAtMillis = null
        _state.update {
            it.copy(
                phase = VoicePhase.Listening,
                partialTranscript = "",
                finalTranscript = null,
                activeUtteranceId = null,
                lastSpokenRange = null,
                lastError = null,
            )
        }
        recognizer.start(request)
        return true
    }

    /** Finalizes an active push-to-talk capture so the recognizer can emit its final [RecognitionEvent.Result]. */
    fun stopListening(): Boolean {
        if (_state.value.phase != VoicePhase.Listening) return false
        listeningStoppedAtMillis = clock()
        recognizer.stop()
        return true
    }

    /** Aborts an active push-to-talk capture without emitting a [VoiceTurn] or error. */
    fun cancelListening(): Boolean {
        if (_state.value.phase != VoicePhase.Listening) return false
        listeningStartedAtMillis = 0L
        listeningStoppedAtMillis = null
        interruptedUtteranceForNextTurn = null
        recognizer.cancel()
        _state.update { it.copy(phase = VoicePhase.Idle, partialTranscript = "", lastError = null) }
        return true
    }

    /**
     * Completes a [VoicePhase.Thinking] turn back to [VoicePhase.Idle] once downstream handling
     * finishes, without disrupting a newer barge-in capture.
     */
    fun completeTurn(turnId: Long? = null): Boolean {
        if (_state.value.phase != VoicePhase.Thinking) return false
        if (turnId != null && lastTurn?.turnId != turnId) return false
        _state.update { it.copy(phase = VoicePhase.Idle) }
        return true
    }

    fun speak(text: String): String? {
        if (text.isBlank()) return null
        val current = _state.value.phase
        if (current != VoicePhase.Speaking && !VoiceSessionLifecycle.allows(current, VoicePhase.Speaking)) {
            return null
        }
        if (recognizer.isListening()) recognizer.cancel()
        val id = "utt-${++utteranceSeq}"
        activeUtterances.clear()
        activeUtterances.add(id)
        streamCompleted = true
        _state.update {
            it.copy(
                phase = VoicePhase.Speaking,
                activeUtteranceId = id,
                lastSpokenRange = null,
                lastError = null,
            )
        }
        synthesizer.speak(text, id)
        return id
    }

    fun speakStream(scope: CoroutineScope, chunks: Flow<String>): Job {
        streamJob?.cancel()
        streamCompleted = false
        activeUtterances.clear()
        val job = scope.launch {
            try {
                chunks.collect(::enqueueStreamChunk)
            } finally {
                streamCompleted = true
                if (activeUtterances.isEmpty() && _state.value.phase == VoicePhase.Speaking) {
                    finishSpeaking()
                }
            }
        }
        streamJob = job
        return job
    }

    private fun enqueueStreamChunk(chunk: String) {
        if (chunk.isBlank()) return
        val current = _state.value.phase
        if (current != VoicePhase.Thinking && current != VoicePhase.Speaking) return
        val id = "utt-${++utteranceSeq}"
        activeUtterances.add(id)
        _state.update { it.copy(phase = VoicePhase.Speaking, activeUtteranceId = id) }
        synthesizer.speak(chunk, id)
    }

    /**
     * Explicit barge-in interruption controller: halts active TTS immediately, invalidates all
     * in-flight utterance ids so delayed playback events cannot leak state, emits a [BargeInEvent],
     * and optionally transitions directly into [VoicePhase.Listening].
     */
    fun onVadSpeechOnset(request: RecognitionRequest = defaultRequest): BargeInEvent? =
        interrupt(BargeInTrigger.VadSpeechOnset, resumeListening = true, request = request)

    fun interrupt(
        trigger: BargeInTrigger,
        resumeListening: Boolean = false,
        request: RecognitionRequest = defaultRequest,
    ): BargeInEvent? {
        val snapshot = _state.value
        if (!VoiceSessionLifecycle.allows(snapshot.phase, VoicePhase.Interrupted)) return null
        streamJob?.cancel()
        streamJob = null
        activeUtterances.clear()
        streamCompleted = true
        synthesizer.stop()
        val event = BargeInEvent(
            trigger = trigger,
            interruptedUtteranceId = snapshot.activeUtteranceId,
            spokenOffsetChars = snapshot.lastSpokenRange?.end ?: 0,
            timestampMillis = clock(),
        )
        interruptedUtteranceForNextTurn = snapshot.activeUtteranceId
        _state.update {
            it.copy(
                phase = VoicePhase.Interrupted,
                activeUtteranceId = null,
                lastSpokenRange = null,
                lastBargeIn = event,
            )
        }
        _bargeIns.tryEmit(event)
        if (resumeListening) {
            startListening(request)
        }
        return event
    }

    fun resetToIdle() {
        streamJob?.cancel()
        streamJob = null
        activeUtterances.clear()
        streamCompleted = true
        listeningStartedAtMillis = 0L
        listeningStoppedAtMillis = null
        interruptedUtteranceForNextTurn = null
        if (recognizer.isListening()) recognizer.cancel()
        if (synthesizer.isSpeaking()) synthesizer.stop()
        _state.update {
            it.copy(
                phase = VoicePhase.Idle,
                partialTranscript = "",
                activeUtteranceId = null,
                lastSpokenRange = null,
            )
        }
    }

    fun shutdown() {
        unbind()
        resetToIdle()
    }

    internal fun onRecognitionEvent(event: RecognitionEvent) {
        if (_state.value.phase != VoicePhase.Listening) return
        when (event) {
            is RecognitionEvent.Partial -> _state.update { it.copy(partialTranscript = event.text) }

            is RecognitionEvent.Result -> finalizeRecognitionResult(event.text)

            is RecognitionEvent.Error -> {
                listeningStartedAtMillis = 0L
                listeningStoppedAtMillis = null
                interruptedUtteranceForNextTurn = null
                _state.update { it.copy(phase = VoicePhase.Idle, lastError = event.error) }
            }
        }
    }

    private fun finalizeRecognitionResult(transcript: String) {
        val now = clock()
        if (transcript.isBlank()) {
            listeningStartedAtMillis = 0L
            listeningStoppedAtMillis = null
            interruptedUtteranceForNextTurn = null
            _state.update {
                it.copy(
                    phase = VoicePhase.Idle,
                    partialTranscript = "",
                    lastError = RecognitionError.NoMatch,
                )
            }
            return
        }
        val nextTurnCount = _state.value.turnCount + 1
        val started = listeningStartedAtMillis.takeIf { it > 0L } ?: now
        val turn = VoiceTurn(
            turnId = nextTurnCount.toLong(),
            transcript = transcript,
            interruptedUtteranceId = interruptedUtteranceForNextTurn,
            startedAtMillis = started,
            finalizedAtMillis = now,
            authority = VoiceCustodyPolicy.classify(transcript),
            stoppedAtMillis = listeningStoppedAtMillis,
        )
        listeningStartedAtMillis = 0L
        listeningStoppedAtMillis = null
        interruptedUtteranceForNextTurn = null
        lastTurn = turn
        _state.update {
            it.copy(
                phase = VoicePhase.Thinking,
                partialTranscript = transcript,
                finalTranscript = transcript,
                turnCount = nextTurnCount,
            )
        }
        _turns.tryEmit(turn)
    }

    internal fun onSpeechEvent(event: SpeechEvent) {
        val current = _state.value
        if (current.phase != VoicePhase.Speaking || event.utteranceId !in activeUtterances) return
        when (event) {
            is SpeechEvent.Started -> Unit

            is SpeechEvent.Range -> _state.update { it.copy(lastSpokenRange = event.range) }

            is SpeechEvent.Done -> {
                activeUtterances.remove(event.utteranceId)
                if (streamCompleted && activeUtterances.isEmpty()) {
                    finishSpeaking()
                } else {
                    _state.update { it.copy(activeUtteranceId = activeUtterances.firstOrNull()) }
                }
            }

            is SpeechEvent.Error -> {
                activeUtterances.clear()
                streamCompleted = true
                finishSpeaking()
            }
        }
    }

    private fun finishSpeaking() {
        _state.update {
            it.copy(phase = VoicePhase.Idle, activeUtteranceId = null, lastSpokenRange = null)
        }
    }
}

var Feature.VoiceSession by CreateSlot<VoiceSession>()
