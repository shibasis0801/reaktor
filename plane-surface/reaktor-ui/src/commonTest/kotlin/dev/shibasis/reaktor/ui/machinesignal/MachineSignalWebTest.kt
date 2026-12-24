package dev.shibasis.reaktor.ui.machinesignal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class MachineSignalWebTest {
    @Test fun webShellProjectionTracksHostModeAndDensity() {
        val dark = MachineSignalSnapshot.of(MachineSignalVariant.Editor, MachineSignalDensity.Compact, mode = MachineSignalMode.Dark)
        val light = MachineSignalSnapshot.of(MachineSignalVariant.Board, MachineSignalDensity.Comfortable, mode = MachineSignalMode.Light)
        val first = dark.webChrome()
        val second = light.webChrome()
        val custom = light.webChrome("--app")
        assertEquals("dark", first["--surface-scheme"])
        assertEquals("light", second["--surface-scheme"])
        assertNotEquals(first["--surface-background"], second["--surface-background"])
        assertNotEquals(first["--surface-space"], second["--surface-space"])
        assertEquals("${light.metrics.focusRing.value}px", second["--surface-focus-width"])
        assertTrue(second.keys.all { it.startsWith("--surface-") })
        assertTrue(custom.keys.all { it.startsWith("--app-") })
        assertEquals(second["--surface-background"], custom["--app-background"])
    }
}
