package dev.shibasis.reaktor.mcp

import dev.shibasis.reaktor.service.SpanSink
import dev.shibasis.reaktor.service.contract.mcp.McpConfirmation
import dev.shibasis.reaktor.service.contract.mcp.McpPrincipal
import kotlinx.serialization.json.JsonElement

class McpAdapter<Controller : ToolNode>(
    controller: Controller,
    name: String,
    version: String,
    instructions: String = "",
    resources: List<McpReadResource> = emptyList(),
    private val projection: Set<String>? = null,
    spanSink: SpanSink? = null,
    discoveryBudget: McpDiscoveryBudget = McpDiscoveryBudget(),
    principal: McpPrincipal = McpPrincipal(),
    confirmation: McpConfirmation? = null,
) : ToolAdapter<Controller>(controller, principal, confirmation) {
    private val protocol = ReaktorMcpServer(
        name, version, instructions, emptyList(), resources, spanSink = spanSink, discoveryBudget = discoveryBudget,
        principal = principal, confirmation = confirmation,
    )

    suspend fun handle(body: String): JsonElement? {
        val selected = requireController().definitions.filter { projection == null || it.name in projection }
        return protocol.handleAsyncWithMeta(body, selected, ::executeAuthorized)
    }
}
