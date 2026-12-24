package dev.shibasis.reaktor.media.audio

import kotlin.test.Test
import kotlin.test.assertEquals

class AudioPlayerSpeedTest {
    @Test fun playersStartAtNormalSpeed() {
        assertEquals(AudioPlayerAdapter.NormalSpeed, Paced().speed.value)
    }

    @Test fun speedIsClampedToTheRangeEveryPlatformPlaysClearly() {
        val player = Paced()
        player.setSpeed(1.5f)
        assertEquals(1.5f, player.speed.value)
        player.setSpeed(3f)
        assertEquals(AudioPlayerAdapter.FastestSpeed, player.speed.value)
        player.setSpeed(0.1f)
        assertEquals(AudioPlayerAdapter.SlowestSpeed, player.speed.value)
        player.setSpeed(Float.NaN)
        assertEquals(AudioPlayerAdapter.NormalSpeed, player.speed.value)
        assertEquals(listOf(1.5f, 2f, 0.5f, 1f), player.applied)
    }

    private class Paced : AudioPlayerAdapter<Unit>(Unit) {
        val applied = mutableListOf<Float>()

        override suspend fun play(key: String, bytes: ByteArray, fromMillis: Long) = Unit
        override fun pause() = Unit
        override fun resume() = Unit
        override fun stop() = Unit
        override fun seekTo(positionMillis: Long) = Unit
        override fun applySpeed(speed: Float) {
            applied += speed
        }
    }
}
