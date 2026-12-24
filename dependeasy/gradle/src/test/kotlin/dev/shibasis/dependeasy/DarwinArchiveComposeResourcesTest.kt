package dev.shibasis.dependeasy

import dev.shibasis.dependeasy.model.KernelSpec
import dev.shibasis.dependeasy.model.apple.DarwinArchiveKernel
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class DarwinArchiveComposeResourcesTest {
    @TempDir lateinit var directory: File
    private val font = "composeResources/fixture.design.generated.resources/font/gabarito_variable.ttf"
    private val shipped = mapOf("compose-multiplatform.xml" to "<vector/>", font to "font-bytes",
        "composeResources/fixture.design.generated.resources/files/terms.md" to "terms")

    private fun resources() = directory.resolve("resources").apply {
        (shipped + (".DS_Store" to "finder")).forEach { (path, text) -> resolve(path).apply { parentFile.mkdirs(); writeText(text) } }
    }

    private fun archive(archived: Map<String, String>, exported: Map<String, String>): KernelSpec.DarwinArchive {
        val archive = directory.resolve("iosApp.xcarchive")
        archive.resolve("dSYMs/iosApp.app.dSYM/Contents/Resources/DWARF/iosApp").apply { parentFile.mkdirs(); writeText("symbols") }
        archived.forEach { (path, text) -> archive.resolve("Products/Applications/iosApp.app/compose-resources/$path").apply { parentFile.mkdirs(); writeText(text) } }
        val ipa = directory.resolve("ipa/iosApp.ipa").apply { parentFile.mkdirs() }
        ZipOutputStream(ipa.outputStream()).use { zip ->
            (mapOf("Info.plist" to "info", "GoogleService-Info.plist" to "firebase", "iosApp" to "ordinary binary") +
                exported.mapKeys { "compose-resources/${it.key}" }).forEach { (path, text) ->
                zip.putNextEntry(ZipEntry("Payload/iosApp.app/$path")); zip.write(text.toByteArray()); zip.closeEntry()
            }
        }
        val uploader = directory.resolve("upload-symbols").apply { writeText("uploader"); setExecutable(true) }
        val config = directory.resolve("GoogleService-Info.plist").apply { writeText("firebase") }
        return KernelSpec.DarwinArchive("fixture.app", ipa.absolutePath, archive.absolutePath, false, "1.0", 45, config.absolutePath,
            uploader.absolutePath, directory.resolve("scratch").absolutePath, directory.resolve("ipa/archive-check.json").absolutePath,
            packagedFirebaseConfig = directory.resolve("ipa/GoogleService-Info.packaged.plist").absolutePath)
    }

    private fun tools(tokens: List<String>) = when {
        tokens.first() != "/usr/bin/plutil" -> "UUID: 11111111-1111-1111-1111-111111111111 (arm64) fixture\n"
        tokens.last().endsWith("GoogleService-Info.plist") -> """{"BUNDLE_ID":"fixture.app","GOOGLE_APP_ID":"1:1:ios:1"}"""
        else -> """{"CFBundleIdentifier":"fixture.app","CFBundleShortVersionString":"1.0","CFBundleVersion":"45","CFBundleExecutable":"iosApp"}"""
    }

    private fun failure(spec: KernelSpec.DarwinArchive): String {
        val receipt = File(spec.receipt).apply { writeText("receipt from an earlier qualification") }
        val failure = assertFailsWith<IllegalArgumentException> { DarwinArchiveKernel.check(spec, listOf(resources()), ::tools) }
        assertFalse(receipt.exists())
        assertFalse(File(spec.scratch).exists())
        return assertNotNull(failure.message)
    }

    @Test fun `an archive and IPA that carry every Compose resource qualify`() {
        val spec = archive(shipped, shipped)
        DarwinArchiveKernel.check(spec, listOf(resources()), ::tools)
        assertTrue(File(spec.receipt).readText().contains("\"appBuild\":45"))
    }

    @Test fun `an archive without its compose-resources folder fails and names the folder`() {
        assertEquals("Missing Compose resources: iosApp.xcarchive/Products/Applications/iosApp.app/compose-resources (expected 3 files)",
            failure(archive(emptyMap(), shipped)))
    }

    @Test fun `an IPA missing one font fails and names the font`() {
        assertEquals("Missing Compose resource: iosApp.ipa/Payload/iosApp.app/compose-resources/$font",
            failure(archive(shipped, shipped - font)))
    }

    @Test fun `a font cut short by an interrupted copy fails`() {
        assertEquals("Compose resource size differs from the build: iosApp.xcarchive/Products/Applications/iosApp.app/compose-resources/$font (4 bytes, expected 10)",
            failure(archive(shipped + (font to "font"), shipped)))
    }

    @Test fun `an app without Compose resources needs no compose-resources folder`() {
        val spec = archive(emptyMap(), emptyMap())
        DarwinArchiveKernel.check(spec, emptyList(), ::tools)
        assertTrue(File(spec.receipt).isFile)
    }
}
