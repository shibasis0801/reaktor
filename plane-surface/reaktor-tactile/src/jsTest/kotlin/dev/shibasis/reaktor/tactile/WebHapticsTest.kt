package dev.shibasis.reaktor.tactile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebHapticsTest {
    private val rhythms = mapOf(
        HapticPattern.Tap to listOf(16),
        HapticPattern.Selection to listOf(12),
        HapticPattern.Threshold to listOf(28),
        HapticPattern.Success to listOf(45, 90, 90),
        HapticPattern.Warning to listOf(25, 65, 25),
        HapticPattern.Alert to listOf(70, 60, 70, 60, 70),
        HapticPattern.Alarm to listOf(400, 200, 400, 200, 400, 200, 400, 200, 400),
    )

    @Test
    fun everyPatternBuzzesInItsOwnRhythmOnATouchPhone() {
        assertEquals(HapticPattern.entries.toSet(), rhythms.keys)
        HapticPattern.entries.forEach { pattern ->
            val phone = Browser()
            val haptics = WebHaptics(phone.scope)
            assertTrue(haptics.available)
            haptics.play(pattern)
            assertEquals(listOf(rhythms.getValue(pattern)), phone.played, pattern.name)
        }
    }

    @Test
    fun safariWithoutVibrationAndDesktopsStayQuiet() {
        val safari = Browser(vibrator = false)
        val desktop = Browser(touch = false)
        for (browser in listOf(safari, desktop)) {
            val haptics = WebHaptics(browser.scope)
            assertFalse(haptics.available)
            HapticPattern.entries.forEach(haptics::play)
        }
        assertTrue(desktop.played.isEmpty())
    }

    @Test
    fun reducedMotionLeavesOnlyTheAlarm() {
        val phone = Browser(reducedMotion = true)
        val haptics = WebHaptics(phone.scope)
        HapticPattern.entries.forEach(haptics::play)
        assertEquals(listOf(rhythms.getValue(HapticPattern.Alarm)), phone.played)
    }

    @Test
    fun nothingBuzzesBeforeThePersonFirstTaps() {
        val phone = Browser(tapped = false)
        val haptics = WebHaptics(phone.scope)
        haptics.play(HapticPattern.Tap)
        assertTrue(phone.played.isEmpty())
        phone.scope.navigator.userActivation.hasBeenActive = true
        haptics.play(HapticPattern.Tap)
        assertEquals(listOf(rhythms.getValue(HapticPattern.Tap)), phone.played)
    }

    @Test
    fun browsersThatDoNotTrackTapsStillBuzz() {
        val phone = Browser(tapped = null)
        WebHaptics(phone.scope).play(HapticPattern.Success)
        assertEquals(listOf(rhythms.getValue(HapticPattern.Success)), phone.played)
    }

    @Test
    fun aFailingVibratorNeverReachesTheCaller() {
        val phone = Browser(broken = true)
        val haptics = WebHaptics(phone.scope)
        HapticPattern.entries.forEach(haptics::play)
        assertTrue(phone.played.isEmpty())
    }

    @Test
    fun withoutABrowserItIsUnavailableAndSilent() {
        val bare = WebHaptics(js("({})"))
        assertFalse(bare.available)
        HapticPattern.entries.forEach(bare::play)
        val node = WebHaptics()
        assertFalse(node.available)
        HapticPattern.entries.forEach(node::play)
    }

    private class Browser(
        vibrator: Boolean = true,
        touch: Boolean = true,
        reducedMotion: Boolean = false,
        tapped: Boolean? = true,
        broken: Boolean = false,
    ) {
        val played = mutableListOf<List<Int>>()
        val scope: dynamic = js("({ navigator: {} })")

        init {
            if (vibrator) scope.navigator.vibrate = { pattern: Array<Int> ->
                if (broken) throw IllegalStateException("The vibrator is gone")
                played.add(pattern.toList())
                true
            }
            if (tapped != null) scope.navigator.userActivation = record("hasBeenActive", tapped)
            scope.matchMedia = { query: String ->
                record("matches", (query == "(pointer: coarse)" && touch) || (query == "(prefers-reduced-motion: reduce)" && reducedMotion))
            }
        }
    }
}

private fun record(name: String, value: Boolean): dynamic {
    val entry: dynamic = js("({})")
    entry[name] = value
    return entry
}
