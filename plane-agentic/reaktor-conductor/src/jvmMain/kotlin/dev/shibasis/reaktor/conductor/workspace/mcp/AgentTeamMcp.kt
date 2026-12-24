package dev.shibasis.reaktor.conductor.workspace.mcp

import dev.shibasis.reaktor.conductor.workspace.AgentProfile
import dev.shibasis.reaktor.conductor.workspace.AgentWorkspace
import dev.shibasis.reaktor.conductor.workspace.BoardActor
import dev.shibasis.reaktor.conductor.workspace.PlanChange
import dev.shibasis.reaktor.conductor.workspace.PlanRefusal
import dev.shibasis.reaktor.conductor.workspace.TeamApi
import dev.shibasis.reaktor.conductor.workspace.actor
import dev.shibasis.reaktor.conductor.workspace.board.AgentWorkspaceJson
import dev.shibasis.reaktor.conductor.workspace.holder
import dev.shibasis.reaktor.conductor.workspace.kind
import dev.shibasis.reaktor.conductor.workspace.of
import dev.shibasis.reaktor.conductor.workspace.plan.PlanReader
import dev.shibasis.reaktor.conductor.workspace.review.schema
import dev.shibasis.reaktor.conductor.workspace.session
import dev.shibasis.reaktor.conductor.workspace.team.AgentLabel
import dev.shibasis.reaktor.conductor.workspace.team.AgentTeam
import dev.shibasis.reaktor.conductor.workspace.team.TeamLinkKind
import dev.shibasis.reaktor.conductor.workspace.team.TeamMemory
import dev.shibasis.reaktor.conductor.workspace.team.TeamOp
import dev.shibasis.reaktor.conductor.workspace.team.TeamPatch
import dev.shibasis.reaktor.conductor.workspace.team.Topologies
import dev.shibasis.reaktor.conductor.workspace.team.shape
import dev.shibasis.reaktor.graph.core.GraphShape
import dev.shibasis.reaktor.mcp.*
import dev.shibasis.reaktor.tooling.operation.jsonSchema
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.*

internal fun agentTeamTools(workspace: AgentWorkspace): List<McpTool> {
    fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    fun JsonObject.long(key: String) = (get(key) as? JsonPrimitive)?.longOrNull
    fun JsonObject.flag(key: String) = (get(key) as? JsonPrimitive)?.booleanOrNull == true
    fun JsonObject.only(vararg keys: String) = also { args ->
        (args.keys - keys.toSet()).takeIf { it.isNotEmpty() }?.let { error("Unknown arguments: ${it.joinToString()}") }
    }
    fun JsonObject.actor(): BoardActor? = get("by")?.let { AgentWorkspaceJson.decodeFromJsonElement(BoardActor.serializer(), it) }
    fun changes(values: List<PlanChange>) = AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanChange.serializer()), values)
    fun profile(id: String): AgentProfile? = runCatching { workspace.profiles.read(id) }.getOrNull()
    fun busy(profile: String): String? {
        workspace.plans.list().mapNotNull { workspace.plans.plan(it.thread) }.forEach { plan ->
            plan.seats.firstOrNull { it.retired == null && it.profile == profile && (it.run != null || it.session != null || it.agent != null) }?.let { seat ->
                return "$profile holds seat ${seat.id} on ${plan.thread}, bound to ${seat.run ?: seat.session ?: seat.agent}; retire that seat first"
            }
            plan.items.firstOrNull { it.holder?.profile == profile }?.let { item ->
                return "$profile is doing ${plan.thread}#${item.id}; it finishes or returns that item first"
            }
        }
        return null
    }
    val api = TeamApi()
    val by = "by" to PlanReader.serializer().descriptor.jsonSchema()
    fun withActor(schema: JsonObject): JsonObject = JsonObject(schema + mapOf(
        "properties" to JsonObject(schema.getValue("properties").jsonObject + by),
        "required" to JsonArray(((schema["required"] as? JsonArray).orEmpty() + JsonPrimitive("by")).distinct()),
    ))
    return listOf(
        McpTool("agent_team_read", "Read the agent team. Topologies are graphs of nodes and edges with no roles in them: the built-in ${Topologies.builtIns.joinToString { it.id }} and the team's own. " +
            "A variant is a topology with any saved agent or bare model level on each node, a prompt appended to every node's prompt so the nodes work as one, and optional prompts per node. " +
            "Pass since, the revision you last read, to get news; briefs=true adds what each variant node's agent receives; shape=true adds its reaktor-graph shape.",
            api.read.request.descriptor.jsonSchema(), true, true) { args ->
            args.only("since", "history", "shape", "briefs", "by")
            val read = workspace.team.read(args.long("since"), args.actor())
            buildJsonObject {
                put("team", AgentWorkspaceJson.encodeToJsonElement(AgentTeam.serializer(), if (args.flag("history")) read.team else read.team.copy(changes = emptyList())))
                put("tuples", buildJsonObject { read.team.active.forEach { member -> profile(member.profile)?.let { put(member.profile, AgentLabel.of(it)) } } })
                if (args.long("since") != null) put("news", changes(read.news))
                if (args.flag("shape")) put("shape", AgentWorkspaceJson.encodeToJsonElement(GraphShape.serializer(), read.team.shape(::profile)))
                if (args.flag("briefs")) put("briefs", buildJsonObject {
                    read.team.variants.forEach { variant ->
                        put(variant.key, buildJsonObject { read.team.briefs(variant, ::profile).forEach { (node, brief) -> put(node, brief.text) } })
                    }
                })
            }
        },
        McpTool("agent_team_write", "Change the agent team. topology adds or replaces one of the team's own topologies (id, title, summary, nodes with key and name, edges with from, to and an optional label); " +
            "untopology removes one no variant uses. variant adds a variant of a topology under a key, or renames it and replaces its prompt; unvariant removes it. " +
            "attach puts any saved agent, or a bare model level (model: catalog key such as claude-opus-5-6:max) whose system prompt is then the variant prompt, on a node of a variant; with neither it clears the node. node-prompt sets one node's extra prompt. " +
            "The member chart keeps add-member, retire-member (a person only), relate, unrelate, group and ungroup. " +
            "Pass base, the revision you read: an op on a record someone else changed after it is refused for that op only, and news lists their changes. " +
            "The answer lists what applied, what was refused and why, and the new revision.",
            withActor(api.write.request.descriptor.jsonSchema()),
            readOnly = false, idempotent = false) { args ->
            args.only("ops", "base", "message", "by")
            val writer = args.actor() ?: error("by is required: who makes this change")
            val patch = TeamPatch(
                ops = AgentWorkspaceJson.decodeFromJsonElement(ListSerializer(TeamOp.serializer()), TeamJson.ops(args["ops"] ?: JsonArray(emptyList()))),
                base = args.long("base"), message = args.text("message"),
            )
            val applied = workspace.team.write(patch, writer, saved = { profile(it) != null }, busy = ::busy)
            buildJsonObject {
                put("revision", applied.team.revision)
                put("applied", JsonArray(applied.applied.map(::JsonPrimitive)))
                put("refused", AgentWorkspaceJson.encodeToJsonElement(ListSerializer(PlanRefusal.serializer()), applied.refused))
                put("news", changes(applied.news))
                put("members", applied.team.active.size)
            }
        },
    )
}

internal object TeamJson {
    private val kinds = TeamLinkKind.entries.flatMap { kind ->
        listOf(kind.name, kind.label, kind.label.replace(' ', '-'), kind.label.replace(' ', '_')).map { it.lowercase() to kind.name }
    }.toMap()
    private val memories = TeamMemory.entries.associate { it.name.lowercase() to it.name }

    fun ops(ops: JsonElement): JsonElement = (ops as? JsonArray)?.let { array ->
        JsonArray(array.map { op ->
            val fields = op as? JsonObject ?: return@map op
            JsonObject(fields + listOfNotNull(fields.named("kind", kinds)?.let { "kind" to it }, fields.named("memory", memories)?.let { "memory" to it }))
        })
    } ?: ops

    private fun JsonObject.named(key: String, names: Map<String, String>): JsonPrimitive? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.let(names::get)?.let(::JsonPrimitive)
}
