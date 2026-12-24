package dev.shibasis.reaktor.tooling.device

import dev.shibasis.reaktor.tooling.io.deleteTreeSafely
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeviceSecurityTest {
    @Test
    fun adbShellSafetyRejectsShellInjection() {
        assertEquals("com.example.app", AdbShellSafety.requireApplicationId("com.example.app"))
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireApplicationId("com.example.app; id") }
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireApplicationId("com.example.app\$(whoami)") }
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requirePermission("android.permission.CAMERA; rm -rf /") }
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireSafeUrl("https://example.test/foo bar") }
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireSafeUrl("not-a-uri") }
        assertEquals("'https://example.test/'\\'';id;'\\'''", AdbShellSafety.quote(AdbShellSafety.requireSafeUrl("https://example.test/';id;'")))
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireProxySpec("127.0.0.1:8080; id") }
        assertFailsWith<IllegalArgumentException> { AdbShellSafety.requireDevicePath("/sdcard/../etc/passwd") }
        assertEquals("'a'\\''b'", AdbShellSafety.quote("a'b"))
        assertEquals("my_app_1.apk", AdbShellSafety.sanitizeStagedFileName("my;app\$1.apk"))
    }

    @Test
    fun simctlConfinementRejectsHostTraversalAndSymlinks() {
        val devicesRoot = Files.createTempDirectory("simctl-sec-test")
        try {
            val udid = "00000000-1111-2222-3333-444444444444"
            val dataDir = Files.createDirectories(devicesRoot.resolve(udid).resolve("data"))
            val insideFile = dataDir.resolve("Containers").resolve("hello.txt")
            Files.createDirectories(insideFile.parent)
            Files.writeString(insideFile, "ok")

            val outsideFile = devicesRoot.resolve("outside-secret.txt")
            Files.writeString(outsideFile, "secret")
            val escapeLink = dataDir.resolve("escape.txt")
            Files.createSymbolicLink(escapeLink, outsideFile)

            assertEquals(insideFile.toRealPath(), SimctlPathConfinement.resolveReadable(udid, "Containers/hello.txt", devicesRoot))
            assertFailsWith<IllegalArgumentException> {
                SimctlPathConfinement.resolveReadable(udid, "/etc/passwd", devicesRoot)
            }
            assertFailsWith<IllegalArgumentException> {
                SimctlPathConfinement.resolveReadable(udid, "../outside-secret.txt", devicesRoot)
            }
            assertFailsWith<IllegalArgumentException> {
                SimctlPathConfinement.resolveReadable(udid, escapeLink.toString(), devicesRoot)
            }
            assertFailsWith<IllegalArgumentException> {
                SimctlPathConfinement.resolveWritable(udid, outsideFile.toString(), devicesRoot)
            }
        } finally {
            devicesRoot.toFile().deleteTreeSafely(within = File(System.getProperty("java.io.tmpdir")))
        }
    }
}
