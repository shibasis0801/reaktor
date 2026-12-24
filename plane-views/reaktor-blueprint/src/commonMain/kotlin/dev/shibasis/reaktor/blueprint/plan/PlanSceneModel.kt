package dev.shibasis.reaktor.blueprint.plan

import androidx.compose.ui.graphics.Color
import dev.shibasis.reaktor.blueprint.BlueprintEdge
import dev.shibasis.reaktor.blueprint.BlueprintGroup
import dev.shibasis.reaktor.blueprint.BlueprintNode

enum class PlanNodeKind { Component, Task, Check, Decision }

enum class PlanNodeStatus { Todo, Doing, Check, Done, Dropped }

enum class PlanNodePriority { Low, Normal, High, Urgent }

enum class PlanBadgeTone { Default, Accent, Ok, Warn, Danger, Muted }

data class PlanNodeShade(
    val fill: Color,
    val rail: Color,
    val outline: Color,
    val glow: Color?,
    val badgeTone: PlanBadgeTone,
)

data class PlanSceneItem(
    val key: String,
    val title: String,
    val kind: PlanNodeKind,
    val status: PlanNodeStatus,
    val parent: String? = null,
    val priority: PlanNodePriority? = null,
    val subtitle: String = "",
    val blocked: Boolean = false,
    val needsAttention: Boolean = false,
    val urgentAttention: Boolean = false,
    val muted: Boolean = false,
)

data class PlanSceneLink(
    val from: String,
    val to: String,
    val label: String? = null,
    val waits: Boolean = false,
    val family: String = "after",
)

data class PlanSceneInput(
    val plan: String,
    val title: String = plan,
    val items: List<PlanSceneItem>,
    val links: List<PlanSceneLink>,
    val includeDropped: Boolean = true,
)

data class PlanProjection(
    val nodes: List<BlueprintNode>,
    val edges: List<BlueprintEdge>,
    val groups: List<BlueprintGroup>,
    val shades: Map<String, PlanNodeShade>,
)
