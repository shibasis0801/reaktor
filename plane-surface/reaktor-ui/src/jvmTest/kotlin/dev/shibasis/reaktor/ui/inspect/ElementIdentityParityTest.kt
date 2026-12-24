package dev.shibasis.reaktor.ui.inspect

import dev.shibasis.reaktor.surface.compose.REAKTOR_ELEMENT_ID_PROPERTY as SurfaceElementProperty
import dev.shibasis.reaktor.surface.compose.ReaktorElementIdKey as SurfaceElementIdKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ElementIdentityParityTest {
    @Test
    fun reaktorUiSharesSingleCanonicalSemanticsKeyWithSurfaceCompose() {
        assertSame(SurfaceElementIdKey, ReaktorElementIdKey)
        assertEquals(SurfaceElementProperty, REAKTOR_ELEMENT_ID_PROPERTY)
    }
}
