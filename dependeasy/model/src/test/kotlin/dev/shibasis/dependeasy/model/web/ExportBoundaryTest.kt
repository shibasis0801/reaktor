package dev.shibasis.dependeasy.model.web

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExportBoundaryTest {
    private val declaration = ExportDeclaration(
        "framework", "unused", "framework", "Owner <owner@example.com>",
        placed = true,
        modules = listOf(ExportModule("core", listOf("core", "plane-origin/core"))),
        privateModules = listOf(ExportModule("closed", listOf("closed", "plane-origin/closed"))),
        markers = listOf(ExportMarker("internal", "(?i)internal-example")),
        carries = listOf(ExportCarry("dependeasy", "dependeasy")),
    )
    private val clean = setOf(
        "plane-origin/core/build.gradle.kts",
        "plane-origin/core/src/commonMain/kotlin/sample/build/Build.kt",
        "gradle/wrapper/gradle-wrapper.jar",
        "dependeasy/gradle/wrapper/gradle-wrapper.jar",
    )

    @Test
    fun generatedPathsPrivateModulesAndRemovedBinaryHistoryAreRefusedWithoutLeakingPaths() {
        assertTrue(ExportBoundary.problems(declaration, null, clean, emptySet()).isEmpty())
        val forbidden = setOf(
            "plane-origin/closed/X.kt", "docs/Internal-Example.md", "src/lib.jar", "core/build/a",
            "core/src/jsMain/resources/compiled.wasm",
        )
        val history = setOf(
            "core/Old.class", "node_modules/p/index.js", "dependeasy/.env", "closed/Old.kt",
            ".env.local", "signing/release.keystore", "assets/old.WASM",
        )
        val failures = ExportBoundary.problems(declaration, null, clean + forbidden, history)
        assertEquals(forbidden.size + history.size, failures.size)
        assertEquals(history.size, failures.count { "history" in it })
        assertFalse((forbidden + history).any { it in failures.joinToString() })
    }

    @Test
    fun missingDuplicateAndDynamicallyRequiredPrivateBuildsFailClosed() {
        assertEquals(1, ExportBoundary.problems(declaration, null, emptySet(), emptySet()).size)
        assertEquals(1, ExportBoundary.problems(declaration, null, clean + "core/build.gradle", emptySet()).size)
        val duplicate = clean + "plane-origin/core/build.gradle"
        assertEquals(1, ExportBoundary.problems(declaration, null, duplicate, emptySet()).size)
        val settings = "includeReaktorModules (moduleProfile)"
        assertEquals(1, ExportBoundary.problems(declaration, settings, clean, emptySet()).size)
        val publicOnly = declaration.copy(privateModules = emptyList())
        assertTrue(ExportBoundary.problems(publicOnly, settings, clean, clean).isEmpty())
    }
}
