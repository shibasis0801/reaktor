package dev.shibasis.reaktor.conductor

import dev.shibasis.reaktor.conductor.workspace.kind

fun AgentUsageLimit(provider: RuntimeKind, code: String, resetsAtEpochMillis: Long? = null): AgentUsageLimit =
    AgentUsageLimit(provider.kind, code, resetsAtEpochMillis)
