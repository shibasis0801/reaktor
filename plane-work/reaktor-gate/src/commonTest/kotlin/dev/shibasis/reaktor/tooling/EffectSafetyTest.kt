package dev.shibasis.reaktor.tooling

import dev.shibasis.reaktor.service.contract.Effect
import kotlin.test.Test
import kotlin.test.assertEquals

class EffectSafetyTest {
    @Test
    fun everyEffectHasTheSafetyClassOfTheSameName() {
        assertEquals(SafetyClass.entries, Effect.entries.map { it.safety })
    }

    @Test
    fun safetyClassesRankInTheirDeclaredOrder() {
        assertEquals(SafetyClass.entries.indices.toList(), SafetyClass.entries.map { it.rank })
    }

    @Test
    fun onlyReadsAndLocalWritesGoWithoutApproval() {
        assertEquals(
            listOf(
                SafetyClass.ReadOnly, SafetyClass.LocalEphemeral, SafetyClass.LocalArtifactWrite, SafetyClass.LiveRead,
            ),
            SafetyClass.entries.filterNot { it.requiresApproval },
        )
    }
}
