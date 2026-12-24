package dev.shibasis.reaktor.conductor.workspace.board

import dev.shibasis.reaktor.conductor.*
import kotlinx.serialization.json.Json

// Tool clients must see default statuses/flags without knowing Kotlin constructor defaults.
val AgentWorkspaceJson: Json = Json(ConductorJson) { encodeDefaults = true }
