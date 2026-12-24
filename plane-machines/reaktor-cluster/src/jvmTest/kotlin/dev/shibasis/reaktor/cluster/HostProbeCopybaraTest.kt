package dev.shibasis.reaktor.cluster

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostProbeCopybaraTest {

    @Test
    fun defaultHostProbeScriptContainsNoPrivateProductIdentifiers() {
        val awk = HostProbe.buildRolesAwk()
        val script = HostProbe.buildProbeScript()

        assertFalse(awk.contains("bestbuds", ignoreCase = true), "Public HostProbe awk must not reference private product packages")
        assertFalse(script.contains("bestbuds", ignoreCase = true), "Public HostProbe script must not reference private product packages")
        assertFalse(awk.contains("hangar-host"), "Public HostProbe awk must not hardcode product roles")
        assertFalse(awk.contains("hangar-window"), "Public HostProbe awk must not hardcode product roles")
        assertFalse(awk.contains("\"Hangar\""), "Public HostProbe awk must not hardcode private app names")

        // Generic open-source Reaktor/build roles remain intact
        assertTrue(awk.contains("mcp-relay"))
        assertTrue(awk.contains("kotlin-daemon"))
        assertTrue(awk.contains("gradle-daemon"))
        assertTrue(awk.contains("clangd"))
        assertTrue(awk.contains("idb-companion"))
    }

    @Test
    fun injectedProcessSignaturesGenerateExpectedAwkRulesAndRejectShellInjection() {
        val signatures = listOf(
            ProcessSignature(role = "custom-host", command = "java", argsPattern = """org\.example\.AppKt --host"""),
            ProcessSignature(role = "custom-ui", command = "java", argsPattern = """org\.example\.AppKt""", onlyIfUnmatched = true),
            ProcessSignature(role = "custom-ui", command = "ExampleApp"),
        )
        val awk = HostProbe.buildRolesAwk(signatures)
        assertTrue(awk.contains("""c == "java" && /org\.example\.AppKt --host/ { r = "custom-host" }"""))
        assertTrue(awk.contains("""c == "java" && r == "" && /org\.example\.AppKt/ { r = "custom-ui" }"""))
        assertTrue(awk.contains("""c == "ExampleApp" { r = "custom-ui" }"""))

        assertFailsWith<IllegalArgumentException> {
            ProcessSignature(role = "bad", command = "java", argsPattern = "foo'; rm -rf / #")
        }
        assertFailsWith<IllegalArgumentException> {
            ProcessSignature(role = "bad", command = "java", argsPattern = "foo/bar")
        }
        assertFailsWith<IllegalArgumentException> {
            ProcessSignature(role = "bad", command = "java\" && system(\"id\")")
        }
        assertFailsWith<IllegalArgumentException> {
            ProcessSignature(role = "bad")
        }
    }
}
