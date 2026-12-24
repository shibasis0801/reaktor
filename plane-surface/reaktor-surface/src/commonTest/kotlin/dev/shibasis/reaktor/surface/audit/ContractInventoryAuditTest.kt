package dev.shibasis.reaktor.surface.audit

import dev.shibasis.reaktor.surface.AccessibleName
import dev.shibasis.reaktor.surface.ComponentContract
import dev.shibasis.reaktor.surface.FieldSchema
import dev.shibasis.reaktor.surface.FieldType
import dev.shibasis.reaktor.surface.SemanticObligations
import dev.shibasis.reaktor.surface.SlotSchema
import dev.shibasis.reaktor.surface.Variant
import dev.shibasis.reaktor.surface.target.SourceAnchor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContractInventoryAuditTest {
    @Test
    fun semanticObligationsRejectBlankReasonWhenNameIsNone() {
        assertFailsWith<IllegalArgumentException> {
            SemanticObligations(name = AccessibleName.None, reason = null)
        }
        assertFailsWith<IllegalArgumentException> {
            SemanticObligations(name = AccessibleName.None, reason = "   ")
        }
        val decorative = SemanticObligations(name = AccessibleName.None, reason = "Decorative divider rule")
        assertEquals(AccessibleName.None, decorative.name)
    }

    @Test
    fun healthyContractInventoryPassesAudit() {
        val contracts = listOf(
            ComponentContract(
                id = "surface.button",
                kind = "Button",
                fields = listOf(
                    FieldSchema("tone", FieldType.Choice, default = "Primary", choices = listOf("Primary", "Ghost")),
                ),
                events = listOf("click"),
                slots = listOf(SlotSchema("label", accepts = setOf("Text", "Icon"), max = 2)),
                variants = listOf(Variant("Primary", mapOf("tone" to "Primary"))),
                semantics = SemanticObligations(
                    name = AccessibleName.Content,
                    role = "button",
                    actions = setOf("click"),
                ),
            ),
            ComponentContract(
                id = "surface.separator",
                kind = "Separator",
                semantics = SemanticObligations(name = AccessibleName.None, reason = "Visual section divider"),
            ),
        )

        val report = auditContractInventory(contracts)
        assertTrue(report.healthy, "expected no findings, got ${report.findings}")
        assertEquals(2, report.totalContracts)
        assertEquals(1, report.interactiveContracts)
    }

    @Test
    fun detectsDuplicateIdsBadChoicesInvalidSlotsAndMissingActionObligations() {
        val broken = listOf(
            ComponentContract(
                id = "surface.button",
                kind = "Button",
                version = 0,
                fields = listOf(
                    FieldSchema("tone", FieldType.Choice, default = "Invalid", choices = listOf("Primary", "Ghost")),
                    FieldSchema("tone", FieldType.Text),
                ),
                events = listOf("click"),
                slots = listOf(
                    SlotSchema("label", max = 0),
                    SlotSchema("label", max = 1),
                ),
                variants = listOf(
                    Variant("Broken", mapOf("missing" to "x", "tone" to "Neon")),
                ),
                semantics = SemanticObligations(name = AccessibleName.None, reason = "should fail for interactive"),
            ),
            ComponentContract(
                id = "surface.button",
                kind = "Button",
            ),
        )

        val report = auditContractInventory(broken)
        assertFalse(report.healthy)
        val codes = report.findings.map(ContractFinding::code).toSet()
        assertTrue(ContractAuditCode.DuplicateId in codes)
        assertTrue(ContractAuditCode.DuplicateKind in codes)
        assertTrue(ContractAuditCode.InvalidVersion in codes)
        assertTrue(ContractAuditCode.DuplicateField in codes)
        assertTrue(ContractAuditCode.InvalidFieldDefault in codes)
        assertTrue(ContractAuditCode.DuplicateSlot in codes)
        assertTrue(ContractAuditCode.InvalidSlotCap in codes)
        assertTrue(ContractAuditCode.UnknownVariantField in codes)
        assertTrue(ContractAuditCode.InvalidVariantValue in codes)
        assertTrue(ContractAuditCode.MissingActionObligation in codes)
        assertTrue(ContractAuditCode.InteractiveWithoutName in codes)
    }

    @Test
    fun rolesMatchBridgesComposeAndSurfaceRoleNames() {
        assertTrue(rolesMatch("Button", "button"))
        assertTrue(rolesMatch("Checkbox", "checkbox"))
        assertTrue(rolesMatch("Switch", "switch"))
        assertTrue(rolesMatch("DropdownList", "select"))
        assertTrue(rolesMatch("DropdownList", "combobox"))
        assertTrue(rolesMatch("RadioButton", "radio"))
        assertTrue(rolesMatch("Image", "img"))
        assertTrue(rolesMatch("Tab", "tab"))
        assertTrue(rolesMatch(null, null))
        assertFalse(rolesMatch(null, "button"))
        assertFalse(rolesMatch("Checkbox", "button"))
    }

    @Test
    fun renderedTargetAuditEnforcesTouchAndPointerStandards() {
        assertNull(auditRenderedTarget(48f, 48f, TargetSizeStandard.Touch))
        assertNotNull(auditRenderedTarget(44f, 48f, TargetSizeStandard.Touch))
        assertNull(auditRenderedTarget(24f, 24f, TargetSizeStandard.Pointer))
        val tooSmall = assertNotNull(auditRenderedTarget(20f, 24f, TargetSizeStandard.Pointer))
        assertEquals(24f, tooSmall.requiredDp)
    }

    @Test
    fun auditsPrefixedEventsSourceAnchorsAndReconcilesExpectedKinds() {
        val anchored = ComponentContract(
            id = "surface.button",
            kind = "Button",
            events = listOf("onActivate", "onClick"),
            semantics = SemanticObligations(
                name = AccessibleName.Content,
                role = "button",
                actions = setOf("click"),
            ),
            anchor = SourceAnchor("reaktor/Button.kt", symbol = "Button", module = "reaktor-surface-compose"),
        )
        val unanchoredBroken = ComponentContract(
            id = "surface.action-group",
            kind = "ActionGroup",
            events = listOf("onSelect"),
            semantics = SemanticObligations(name = AccessibleName.Label, role = "group"),
        )

        val brokenReport = auditContractInventory(listOf(anchored, unanchoredBroken), requireSourceAnchors = true)
        assertFalse(brokenReport.healthy)
        val codes = brokenReport.findings.map(ContractFinding::code).toSet()
        assertTrue(ContractAuditCode.MissingActionObligation in codes)
        assertTrue(ContractAuditCode.MissingSourceAnchor in codes)

        val reconciled = reconcileContractInventory(
            contracts = listOf(anchored),
            expectedKinds = setOf("Button", "Text"),
            requireSourceAnchors = true,
        )
        assertFalse(reconciled.reconciled)
        assertEquals(setOf("Text"), reconciled.missingKinds)
        assertEquals(1, reconciled.anchoredContracts)

        assertTrue(rolesMatch("textbox", "TextField"))
        assertTrue(rolesMatch("divider", "separator"))
        assertTrue(rolesMatch("nav", "navigation"))
        assertTrue(rolesMatch("grid", "table"))
    }
}
