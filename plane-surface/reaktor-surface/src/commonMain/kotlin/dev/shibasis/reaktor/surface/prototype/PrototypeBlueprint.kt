package dev.shibasis.reaktor.surface.prototype

/**
 * Portable UI tree blueprint for rapid cross-platform prototyping over `reaktor-surface`.
 *
 * Designed to ride over binary `reaktor-rffi` / `reaktor-struct` frames and drive native
 * `reaktor-surface-compose` controls on iOS, Android, Desktop, and Web without native rebuilds.
 */
data class BlueprintDocument(
    val id: String,
    val revision: Long,
    val root: BlueprintNode,
    val tokens: Map<String, String> = emptyMap(),
)

data class BlueprintNode(
    val id: String,
    val kind: String,
    val fields: Map<String, String> = emptyMap(),
    val style: BlueprintStyle = BlueprintStyle(),
    val action: String? = null,
    val children: List<BlueprintNode> = emptyList(),
)

data class BlueprintStyle(
    val paddingDp: Int = 0,
    val spacingDp: Int = 0,
    val fillWidth: Boolean = false,
    val fillHeight: Boolean = false,
)

data class BlueprintEvent(
    val nodeId: String,
    val action: String,
    val value: String = "",
)

enum class LiteralKind {
    StringValue,
    IntValue,
    LongValue,
    FloatValue,
    DoubleValue,
    BooleanValue,
}

data class LiveLiteralEntry(
    val key: String,
    val kind: LiteralKind,
    val value: String,
)
