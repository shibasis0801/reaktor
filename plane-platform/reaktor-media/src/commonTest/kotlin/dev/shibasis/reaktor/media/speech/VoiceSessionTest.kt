package dev.shibasis.reaktor.media.speech

import dev.shibasis.reaktor.state.assertValid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VoiceSessionTest {
    @Test
    fun voiceSessionLifecyclePassesValidation() {
        VoiceSessionLifecycle.assertValid()
    }

    @Test
    fun streamingSttAndTtsCompleteFullTurnCleanly() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        val session = VoiceSession(stt, tts, clock = { 10_000L })

        assertTrue(session.startListening())
        assertEquals(VoicePhase.Listening, session.state.value.phase)
        assertTrue(stt.isListening())

        session.onRecognitionEvent(RecognitionEvent.Partial("check the"))
        assertEquals("check the", session.state.value.partialTranscript)

        session.onRecognitionEvent(RecognitionEvent.Result("check the build status"))
        assertEquals(VoicePhase.Thinking, session.state.value.phase)
        assertEquals("check the build status", session.state.value.finalTranscript)
        assertEquals(1, session.state.value.turnCount)

        val uttId = assertNotNull(session.speak("Build is green across all modules."))
        assertEquals(VoicePhase.Speaking, session.state.value.phase)
        assertTrue(tts.isSpeaking())

        session.onSpeechEvent(SpeechEvent.Range(uttId, SpokenRange(uttId, 0, 5)))
        assertEquals(5, session.state.value.lastSpokenRange?.end)

        session.onSpeechEvent(SpeechEvent.Done(uttId))
        assertEquals(VoicePhase.Idle, session.state.value.phase)
        assertNull(session.state.value.activeUtteranceId)
        assertNull(session.state.value.lastSpokenRange)
    }

    @Test
    fun vadBargeInStopsTtsImmediatelyAndDropsStalePlaybackEvents() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        val session = VoiceSession(stt, tts, clock = { 25_000L })

        assertTrue(session.startListening())
        session.onRecognitionEvent(RecognitionEvent.Result("read the changelog"))
        val uttId = assertNotNull(session.speak("First paragraph of a long release note."))
        session.onSpeechEvent(SpeechEvent.Range(uttId, SpokenRange(uttId, 6, 15)))
        assertTrue(tts.isSpeaking())

        val bargeIn = assertNotNull(session.onVadSpeechOnset())
        assertEquals(BargeInTrigger.VadSpeechOnset, bargeIn.trigger)
        assertEquals(uttId, bargeIn.interruptedUtteranceId)
        assertEquals(15, bargeIn.spokenOffsetChars)
        assertEquals(25_000L, bargeIn.timestampMillis)
        assertFalse(tts.isSpeaking())
        assertTrue(tts.stopCount >= 2)
        assertEquals(VoicePhase.Listening, session.state.value.phase)
        assertNull(session.state.value.activeUtteranceId)
        assertTrue(stt.isListening())

        session.onSpeechEvent(SpeechEvent.Range(uttId, SpokenRange(uttId, 16, 25)))
        session.onSpeechEvent(SpeechEvent.Done(uttId))
        assertEquals(VoicePhase.Listening, session.state.value.phase)
        assertNull(session.state.value.lastSpokenRange)
    }

    @Test
    fun interruptWithoutResumeAndStreamedTtsChunksBehaveDeterministically() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        val session = VoiceSession(stt, tts, clock = { 30_000L })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertTrue(session.startListening())
            session.onRecognitionEvent(RecognitionEvent.Result("summarize"))
            session.speakStream(scope, flowOf("Line one.", "Line two."))
            assertEquals(VoicePhase.Speaking, session.state.value.phase)
            assertEquals(2, tts.spokenUtterances.size)

            val interrupted = assertNotNull(session.interrupt(BargeInTrigger.UserTap, resumeListening = false))
            assertEquals(VoicePhase.Interrupted, session.state.value.phase)
            assertFalse(tts.isSpeaking())
            assertEquals(BargeInTrigger.UserTap, interrupted.trigger)

            session.resetToIdle()
            assertEquals(VoicePhase.Idle, session.state.value.phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun multiChunkSpeakStreamCompletesToIdleAcrossAllUtterances() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        val session = VoiceSession(stt, tts, clock = { 40_000L })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            assertTrue(session.startListening())
            session.onRecognitionEvent(RecognitionEvent.Result("read status"))
            session.speakStream(scope, flowOf("Chunk one.", "Chunk two."))
            assertEquals(2, tts.spokenUtterances.size)
            val firstId = tts.spokenUtterances[0].first
            val secondId = tts.spokenUtterances[1].first

            session.onSpeechEvent(SpeechEvent.Done(firstId))
            assertEquals(VoicePhase.Speaking, session.state.value.phase)
            assertEquals(secondId, session.state.value.activeUtteranceId)

            session.onSpeechEvent(SpeechEvent.Done(secondId))
            assertEquals(VoicePhase.Idle, session.state.value.phase)
            assertNull(session.state.value.activeUtteranceId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pushToTalkSteeringEmitsTurnLatencyAndEnforcesVoiceCustodyBoundary() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        var now = 50_000L
        val session = VoiceSession(stt, tts, clock = { now })

        assertTrue(session.startListening())
        assertTrue(session.stopListening())
        assertFalse(stt.isListening())
        now = 50_450L
        session.onRecognitionEvent(RecognitionEvent.Result("run the unit tests on core"))

        val steerTurn = assertNotNull(session.lastTurn)
        assertEquals(1L, steerTurn.turnId)
        assertEquals(450L, steerTurn.latencyMillis)
        assertEquals(VoiceAuthority.SteerOnly, steerTurn.authority)
        assertFalse(VoiceCustodyPolicy.satisfiesRedListCustody(steerTurn))

        val uttId = assertNotNull(session.speak("Running unit tests now."))
        now = 51_000L
        assertNotNull(session.onVadSpeechOnset())
        now = 51_300L
        session.onRecognitionEvent(RecognitionEvent.Result("approve and deploy to production"))

        val custodyTurn = assertNotNull(session.lastTurn)
        assertEquals(uttId, custodyTurn.interruptedUtteranceId)
        assertEquals(300L, custodyTurn.latencyMillis)
        assertEquals(VoiceAuthority.HardwareCustodyRequired, custodyTurn.authority)
        assertFalse(custodyTurn.canBypassHardwareCustody)
        assertFalse(VoiceCustodyPolicy.satisfiesRedListCustody(custodyTurn))
    }

    @Test
    fun unavailableRecognizerReturnsFalseWhenBargeInResumesListening() {
        val stt = InMemorySpeechRecognizer(available = false)
        val tts = InMemorySpeechSynthesizer()
        val session = VoiceSession(stt, tts, clock = { 60_000L })

        assertFalse(session.startListening())
        assertEquals(RecognitionError.Unavailable, session.state.value.lastError)

        val availableStt = InMemorySpeechRecognizer(available = true)
        val blankSession = VoiceSession(availableStt, tts, clock = { 60_000L })
        assertTrue(blankSession.startListening())
        blankSession.onRecognitionEvent(RecognitionEvent.Result("   "))
        assertEquals(VoicePhase.Idle, blankSession.state.value.phase)
        assertEquals(RecognitionError.NoMatch, blankSession.state.value.lastError)
    }

    @Test
    fun cancelListeningAndCompleteTurnProtectNewerBargeInCaptures() {
        val stt = InMemorySpeechRecognizer()
        val tts = InMemorySpeechSynthesizer()
        var now = 70_000L
        val session = VoiceSession(stt, tts, clock = { now })

        assertTrue(session.isAvailable)
        val proactiveId = assertNotNull(session.speak("Build finished with two warnings."))
        assertEquals(VoicePhase.Speaking, session.state.value.phase)
        assertTrue(session.startListening())
        assertEquals(proactiveId, session.state.value.lastBargeIn?.interruptedUtteranceId)
        session.onRecognitionEvent(RecognitionEvent.Partial("abort this"))
        assertTrue(session.cancelListening())
        assertEquals(VoicePhase.Idle, session.state.value.phase)
        assertEquals("", session.state.value.partialTranscript)
        assertNull(session.lastTurn)

        assertTrue(session.startListening())
        now = 71_500L
        assertTrue(session.stopListening())
        now = 71_740L
        session.onRecognitionEvent(RecognitionEvent.Result("focus on the failing parser test"))
        val turn1 = assertNotNull(session.lastTurn)
        assertEquals(1_740L, turn1.latencyMillis)
        assertEquals(240L, turn1.releaseToFinalLatencyMillis)
        assertEquals(VoicePhase.Thinking, session.state.value.phase)

        assertTrue(session.startListening())
        assertEquals(VoicePhase.Listening, session.state.value.phase)
        assertFalse(session.completeTurn(turn1.turnId))
        assertEquals(VoicePhase.Listening, session.state.value.phase)

        now = 72_000L
        session.onRecognitionEvent(RecognitionEvent.Result("rerun unit tests now"))
        val turn2 = assertNotNull(session.lastTurn)
        assertFalse(session.completeTurn(turn1.turnId))
        assertTrue(session.completeTurn(turn2.turnId))
        assertEquals(VoicePhase.Idle, session.state.value.phase)
    }

    @Test
    fun custodyPolicyBlocksSpokenRedListApprovalsWhileAllowingSafeSteers() {
        assertTrue(VoiceCustodyPolicy.requiresHardwareCustody("approve the release", hasPendingRedListGate = false))
        assertTrue(VoiceCustodyPolicy.requiresHardwareCustody("submit to app store", hasPendingRedListGate = false))
        assertTrue(VoiceCustodyPolicy.requiresHardwareCustody("yes go ahead", hasPendingRedListGate = true))
        assertTrue(VoiceCustodyPolicy.requiresHardwareCustody("ship it now", hasPendingRedListGate = true))
        assertFalse(VoiceCustodyPolicy.requiresHardwareCustody("yes go ahead", hasPendingRedListGate = false))
        assertFalse(
            VoiceCustodyPolicy.requiresHardwareCustody(
                "show me the diff and run tests first",
                hasPendingRedListGate = true,
            ),
        )
    }
}
