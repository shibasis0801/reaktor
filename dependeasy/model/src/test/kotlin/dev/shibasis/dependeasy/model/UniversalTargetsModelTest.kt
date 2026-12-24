package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.testing.Aspect
import dev.shibasis.dependeasy.model.testing.aspect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UniversalTargetsModelTest {
    @Test
    fun `targets all remains backwards compatible while universal covers every target`() {
        assertEquals(
            setOf(LibraryTarget.Android, LibraryTarget.Apple, LibraryTarget.Web, LibraryTarget.Jvm),
            Targets.All,
        )
        assertEquals(LibraryTarget.entries.toSet(), Targets.Universal)
        assertEquals(Targets.Universal - LibraryTarget.Android, Targets.UniversalNonAndroid)
        assertEquals(setOf(LibraryTarget.WasmJs, LibraryTarget.WasmWasi), Targets.Wasm)
        assertEquals(
            setOf(LibraryTarget.Apple, LibraryTarget.Macos, LibraryTarget.Watchos, LibraryTarget.Tvos),
            Targets.AllApple,
        )
        assertEquals(setOf(LibraryTarget.Macos, LibraryTarget.Linux, LibraryTarget.Windows), Targets.DesktopNative)
        assertEquals(setOf(LibraryTarget.Macos, LibraryTarget.Linux), Targets.ServerNative)
        assertTrue(Targets.AllApple.all { it in Targets.Native })
        assertTrue(Targets.DesktopNative.all { it in Targets.Native })
        assertTrue(LibraryTarget.AndroidNative in Targets.Native)
        assertFalse(LibraryTarget.Jvm in Targets.Native)
    }

    @Test
    fun `library spec validates wasm, swift export, and native executable invariants`() {
        val valid = LibrarySpec(
            namespace = "dev.example.universal",
            targets = Targets.UniversalNonAndroid,
            bytecode = 25,
            wasmJsModule = "example-wasm",
            swiftExport = SwiftExportSpec(moduleName = "ExampleKit", flattenPackage = "dev.example"),
            nativeExecutables = listOf(
                NativeExecutableSpec(
                    baseName = "example-cli",
                    entryPoint = "dev.example.main",
                    targets = Targets.ServerNative,
                ),
            ),
        )
        assertEquals("example-wasm", valid.wasmJsModule)
        assertEquals("ExampleKit", valid.swiftExport?.moduleName)

        assertFailsWith<IllegalArgumentException> {
            LibrarySpec(namespace = "dev.example", targets = Targets.Jvm, bytecode = 25, wasmJsModule = "bad")
        }
        assertFailsWith<IllegalArgumentException> {
            LibrarySpec(
                namespace = "dev.example",
                targets = Targets.Jvm,
                bytecode = 25,
                swiftExport = SwiftExportSpec("BadKit"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            LibrarySpec(
                namespace = "dev.example",
                targets = Targets.Jvm,
                bytecode = 25,
                nativeExecutables = listOf(NativeExecutableSpec("cli", targets = Targets.Macos)),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            NativeExecutableSpec("cli", targets = Targets.Jvm)
        }
    }

    @Test
    fun `universal verification roles map to unit aspect`() {
        assertEquals(Aspect.Unit, Verification.WasmJs.aspect)
        assertEquals(Aspect.Unit, Verification.WasmWasi.aspect)
        assertEquals(Aspect.Unit, Verification.KotlinNative.aspect)
    }
}
