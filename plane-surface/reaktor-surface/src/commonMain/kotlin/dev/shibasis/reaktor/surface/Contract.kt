package dev.shibasis.reaktor.surface

import dev.shibasis.reaktor.surface.audit.TargetSizeStandard
import dev.shibasis.reaktor.surface.target.ElementTreeDelta
import dev.shibasis.reaktor.surface.target.InspectionSnapshot
import dev.shibasis.reaktor.surface.target.OperationOutcome
import dev.shibasis.reaktor.surface.target.SnapshotQuery
import dev.shibasis.reaktor.surface.target.SourceAnchor
import dev.shibasis.reaktor.surface.target.TargetCapability
import dev.shibasis.reaktor.surface.target.TargetOperation
import dev.shibasis.reaktor.surface.target.VerificationReport

enum class FieldType { Text, Role, Ink, Count, Flag, Fraction, Choice, Size, Color, Number, Style, Shape, Picture }

data class FieldSchema(
    val name: String,
    val type: FieldType,
    val default: String? = null,
    val choices: List<String> = emptyList(),
    val code: String? = null,
) {
    fun kotlin(value: String): String? = when {
        code != null -> code.replace("%s", value)
        type == FieldType.Text -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""
        type == FieldType.Flag || type == FieldType.Count || type == FieldType.Number -> value
        else -> null
    }
}

data class SlotSchema(val name: String, val accepts: Set<String> = emptySet(), val max: Int = Int.MAX_VALUE, val portable: Boolean = true) {
    fun refusal(kind: String, filled: Int): String? = when {
        accepts.isNotEmpty() && kind !in accepts -> "Its $name takes ${accepts.sorted().joinToString()}, not $kind"
        filled >= max -> "Its $name holds at most $max"
        else -> null
    }
}

data class Variant(val name: String, val values: Map<String, String>)

enum class AccessibleName { Content, Label, None }

data class SemanticObligations(
    val name: AccessibleName = AccessibleName.Content,
    val role: String? = null,
    val actions: Set<String> = emptySet(),
    val reason: String? = null,
) {
    init {
        require(name != AccessibleName.None || !reason.isNullOrBlank()) {
            "A component without an accessible name must say why"
        }
    }
}

data class ComponentContract(
    val id: String,
    val kind: String,
    val version: Int = 1,
    val behavior: Int = 1,
    val fields: List<FieldSchema> = emptyList(),
    val events: List<String> = emptyList(),
    val slots: List<SlotSchema> = emptyList(),
    val variants: List<Variant> = emptyList(),
    val states: Set<String> = emptySet(),
    val semantics: SemanticObligations = SemanticObligations(),
    val anchor: SourceAnchor? = null,
) {
    fun field(name: String): FieldSchema? = fields.firstOrNull { it.name == name }

    fun slot(name: String?): SlotSchema? = slots.firstOrNull { it.name == name }
}

enum class SurfaceTargetKind {
    Studio,
    Device,
    Self,
    Web,
}

fun defaultTargetSizeStandard(kind: SurfaceTargetKind): TargetSizeStandard = when (kind) {
    SurfaceTargetKind.Device -> TargetSizeStandard.Touch
    SurfaceTargetKind.Studio,
    SurfaceTargetKind.Self,
    SurfaceTargetKind.Web,
    -> TargetSizeStandard.Pointer
}

/**
 * Unified inspection, delta, typed operation, and verification contract implemented consistently
 * across Studio, Device, Self, and Web surface targets.
 */
interface SurfaceTarget {
    val id: String
    val name: String
    val kind: SurfaceTargetKind
    val capabilities: Set<TargetCapability>
    val revision: Long

    suspend fun snapshot(query: SnapshotQuery = SnapshotQuery()): InspectionSnapshot

    suspend fun diff(sinceRevision: Long): ElementTreeDelta

    suspend fun perform(operation: TargetOperation): OperationOutcome

    suspend fun verify(
        contracts: Map<String, ComponentContract>,
        standard: TargetSizeStandard = defaultTargetSizeStandard(kind),
    ): VerificationReport
}

object SlotKinds {
    val Words: Set<String> = setOf("Text")
    val Label: Set<String> = Words + setOf("Icon", "Row", "Spacer")
    val Glyph: Set<String> = setOf("Icon", "Image", "Drawing")
    val Status: Set<String> = Words + setOf("Badge", "Icon", "Progress", "ProgressIndicator")
    val Controls: Set<String> = Label + setOf("Button", "Switch", "Checkbox", "TextField", "Badge")
}
