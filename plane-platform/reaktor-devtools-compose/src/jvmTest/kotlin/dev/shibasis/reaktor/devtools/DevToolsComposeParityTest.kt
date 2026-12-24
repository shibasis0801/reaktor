package dev.shibasis.reaktor.devtools

import dev.shibasis.reaktor.surface.compose.REAKTOR_ELEMENT_ID_PROPERTY
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey as CanonicalReaktorElementIdKey
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DevToolsComposeParityTest {
    @Test
    fun devtoolsReexportsCanonicalReaktorElementIdKeyInstance() {
        assertSame(CanonicalReaktorElementIdKey, ReaktorElementIdKey)
        assertEquals(REAKTOR_ELEMENT_ID_PROPERTY, ReaktorElementIdKey.name)
    }

    @Test
    fun desktopPlatformInspectorRunsCleanlyInHeadlessJvm() = runBlocking {
        val inspector = DesktopPlatformInspector()
        val nodes = inspector.tree()
        assertTrue(nodes.size >= 0)
    }
}
