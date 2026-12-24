package dev.shibasis.dependeasy.model.style

import dev.shibasis.dependeasy.model.codegen.StyleStructureKernel
import dev.shibasis.dependeasy.model.codegen.StyleStructurePolicy
import org.junit.jupiter.api.io.TempDir
import org.xml.sax.SAXParseException
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StyleDebtTest {
    @TempDir
    lateinit var directory: File

    private fun xml(vararg ids: String) = """
        <SmellBaseline>
          <ManuallySuppressedIssues/>
          <CurrentIssues>${ids.joinToString("") { "<ID>$it</ID>" }}</CurrentIssues>
        </SmellBaseline>
    """.trimIndent()

    @Test
    fun replacingOneFindingWithAnotherOrMovingToManualIsRefusedWithoutWriting() {
        val current = xml("UnusedImport:A.kt:a", "LongMethod:B.kt:f")
        val target = directory.resolve("detekt.xml").apply { writeText(current) }
        val candidate = directory.resolve("candidate.xml")
        candidate.writeText(xml("UnusedImport:A.kt:b"))
        assertFailsWith<IllegalStateException> { StyleDebt.replace(target, candidate) }
        candidate.writeText(
            current.replace("<ManuallySuppressedIssues/>", "<CurrentIssues/>")
                .replace("<CurrentIssues>", "<ManuallySuppressedIssues>")
                .replace("</CurrentIssues>", "</ManuallySuppressedIssues>"),
        )
        assertFailsWith<IllegalStateException> { StyleDebt.replace(target, candidate) }
        assertEquals(current, target.readText())
        candidate.writeText(xml("LongMethod:B.kt:f"))
        StyleDebt.replace(target, candidate)
        assertEquals(candidate.readText(), target.readText())
    }

    @Test
    fun onlyDeletingImportsInPlaceCanShortenAnOrderingFinding() {
        val before = StyleDebt.detekt(xml("ImportOrdering:A.kt:import z import x import a"))
        val reduced = StyleDebt.detekt(xml("ImportOrdering:A.kt:import z import a"))
        StyleDebt.checkGrowth("baseline", before, reduced)
        for (line in listOf("A.kt:import a import z", "A.kt:import z import b", "B.kt:import z import a")) {
            assertFailsWith<IllegalStateException> {
                StyleDebt.checkGrowth("baseline", before, StyleDebt.detekt(xml("ImportOrdering:$line")))
            }
        }
    }

    @Test
    fun rejectsMalformedBaselinesDuplicatesAndEntityExpansion() {
        assertFailsWith<IllegalArgumentException> { StyleDebt.detekt("<other/>") }
        assertFailsWith<IllegalArgumentException> { StyleDebt.detekt("<SmellBaseline/>") }
        assertFailsWith<IllegalArgumentException> { StyleDebt.detekt(xml("Rule:x", "Rule:x")) }
        assertFailsWith<SAXParseException> { StyleDebt.detekt("<!DOCTYPE test>" + xml("Rule:x")) }
    }

    @Test
    fun crowdedPackagesCanShrinkOrRenameFilesButCannotGrow() {
        val baseline = setOf("PackageFileCeiling|crowded")
        val old = "package crowded\nclass Old"
        val added = "@file:OptIn(Experimental::class)\npackage crowded\nclass Added"
        StyleDebt.checkPackages(baseline, listOf(old to "", "" to added))
        StyleDebt.checkPackages(baseline, listOf(old to "package focused"))
        assertFailsWith<IllegalStateException> {
            StyleDebt.checkPackages(baseline, listOf("package focused" to added))
        }
    }

    @Test
    fun blanketAndFileSuppressionsCannotMultiplyOrGrow() {
        val before = StyleDebt.broadSuppressions("@file:Suppress(\"Warning\")")
        val after = StyleDebt.broadSuppressions("@file:Suppress(\n\"Warning\", \"New\"\n)\n@Suppress(\"ALL\")")
        assertEquals(listOf("file:Warning", "file:New", "ALL"), after)
        assertFailsWith<IllegalStateException> { StyleDebt.checkGrowth("A.kt", before, after) }
        assertFailsWith<IllegalStateException> { StyleDebt.checkGrowth("A.kt", before, before + before) }
        assertTrue(StyleDebt.broadSuppressions("@Suppress(\"UNCHECKED_CAST\")").isEmpty())
    }

    @Test
    fun publicBoundaryViolationsAreNeverBaselineEligible() {
        val source = directory.resolve("src").apply { mkdirs() }
        source.resolve("Entry.kt").writeText("package sample\nval marker = \"internal-example\"")
        val policy = StyleStructurePolicy("sample", forbiddenPublicTokens = listOf("internal-example"))
        val baseline = directory.resolve("baseline")
        val report = StyleStructureKernel.analyze(listOf(source), policy, setOf("CopybaraPublicHygiene|Entry.kt"))
        assertFalse(report.isClean)
        assertFalse(report.violations.toString().contains("internal-example"))
        assertFailsWith<IllegalStateException> {
            StyleStructureKernel.writeBaseline(listOf(source), policy, baseline) {}
        }
        assertFalse(baseline.exists())
    }
}
