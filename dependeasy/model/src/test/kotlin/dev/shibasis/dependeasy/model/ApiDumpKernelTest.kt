package dev.shibasis.dependeasy.model

import dev.shibasis.dependeasy.model.codegen.ApiDumpKernel
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ApiDumpKernelTest {
    private val jvm = """
        public final class dev/x/Foo {
            public fun <init> ()V
            public final fun bar ()I
            public final fun baz ()V
        }

        public final class dev/x/Qux : dev/x/Base {
            public fun <init> ()V
        }
    """.trimIndent()

    private val klib = """
        // Klib ABI Dump
        // Targets: [iosArm64, iosSimulatorArm64, js]
        // Rendering settings:
        // - Signature version: 2
        // - Show manifest properties: true
        // - Show declarations: true

        // Library unique name: <dev.x:lib>
        final class dev.x/Foo { // dev.x/Foo|null[0]
            constructor <init>() // dev.x/Foo.<init>|<init>(){}[0]
            final fun bar(): kotlin/Int // dev.x/Foo.bar|bar(){}[0]
        }

        // Targets: [iosArm64, iosSimulatorArm64]
        final fun dev.x/native(): kotlin/Int // dev.x/native|native(){}[0]
    """.trimIndent()

    @Test fun jvmRemovalsAreFoundWithinTheirClassAndAdditionsAreCounted() {
        val actual = """
            public final class dev/x/Foo {
                public fun <init> ()V
                public final fun bar ()I
                public final fun quux ()V
            }

            public final class dev/x/Qux : dev/x/Base {
            }
        """.trimIndent()
        assertEquals(listOf("dev/x/Foo: public final fun baz ()V", "dev/x/Qux: public fun <init> ()V"), ApiDumpKernel.removals(jvm, actual))
        assertEquals(1, ApiDumpKernel.additions(jvm, actual))
        assertEquals(emptyList(), ApiDumpKernel.removals(jvm, jvm))
    }

    @Test fun klibDeclarationsKeepTheirTargets() {
        val narrowed = klib.replace("// Targets: [iosArm64, iosSimulatorArm64]\n", "// Targets: [iosArm64]\n")
        assertEquals(listOf("final fun dev.x/native(): kotlin/Int // dev.x/native|native(){}[0] (no longer on iosSimulatorArm64)"),
            ApiDumpKernel.removals(klib, narrowed))
        assertEquals(emptyList(), ApiDumpKernel.removals(klib, klib.replace("// Targets: [iosArm64, iosSimulatorArm64]\n", "")))
        assertEquals(listOf("final class dev.x/Foo { // dev.x/Foo|null[0] (now only on iosArm64)"),
            ApiDumpKernel.removals(klib, klib.replace("final class dev.x/Foo", "// Targets: [iosArm64]\nfinal class dev.x/Foo")))
        assertEquals(listOf("dev.x/Foo|null[0]: final fun bar(): kotlin/Int // dev.x/Foo.bar|bar(){}[0]"),
            ApiDumpKernel.removals(klib, klib.replace("bar(): kotlin/Int", "bar(): kotlin/Long")))
        assertEquals(0, ApiDumpKernel.additions(klib, klib))
    }

    @Test fun verifyAcceptsAdditionsAndRejectsRemovals() {
        val directory = createTempDirectory("abi").toFile()
        val result = directory.resolve("checks/verifyApiAdditions.txt")
        val logged = mutableListOf<String>()
        val grown = jvm.replace("public final fun baz ()V", "public final fun baz ()V\n    public final fun more ()V")
        ApiDumpKernel.verify("lib", mapOf("lib.api" to jvm), mapOf("lib.api" to grown), result) { logged += it }
        assertEquals(listOf("lib adds 1 API declaration; ./gradlew :lib:updateKotlinAbi records them in its api folder."), logged)
        assertEquals("verified\n", result.readText())
        val error = assertFailsWith<IllegalStateException> {
            ApiDumpKernel.verify("lib", mapOf("lib.api" to jvm), mapOf("lib.api" to jvm.replace("    public final fun bar ()I\n", "")), result) {}
        }
        assertContains(error.message.orEmpty(), "lib.api: dev/x/Foo: public final fun bar ()I")
        assertFalse(result.exists())
        assertContains(assertFailsWith<IllegalStateException> {
            ApiDumpKernel.verify("lib", emptyMap(), mapOf("lib.api" to jvm), result) {}
        }.message.orEmpty(), "lib is beta and carries no API file")
        directory.deleteRecursively()
    }
}
