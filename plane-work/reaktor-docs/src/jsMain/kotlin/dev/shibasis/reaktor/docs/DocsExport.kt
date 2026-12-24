@file:OptIn(ExperimentalJsExport::class)

package dev.shibasis.reaktor.docs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.js.ExperimentalJsExport
import kotlin.js.JsExport

@JsExport
fun parse(markdown: String): String {
    val result = MarkdownDocs.parse(markdown)
    val doc = result.value
    val payload = buildJsonObject {
        put("ok", result.ok)
        if (doc != null) {
            doc.frontmatter?.let { put("frontmatter", it) }
            put("anchors", buildJsonObject { doc.anchors.forEach { (k, v) -> put(k, v) } })
            put(
                "sections",
                JsonArray(
                    doc.sections.map { sec ->
                        buildJsonObject {
                            sec.heading?.anchor?.let { put("anchor", it) }
                            sec.heading?.title?.let { put("title", it) }
                            sec.heading?.level?.let { put("level", it) }
                            put("body", sec.body)
                            put("rawMarkdown", sec.rawMarkdown)
                        }
                    },
                ),
            )
        }
        put("problems", problemsJson(result.problems))
    }
    return payload.toString()
}

@JsExport
fun graph(markdown: String, owner: String, profile: String = "site"): String {
    val parsed = MarkdownDocs.parse(markdown)
    val doc = parsed.value
    if (doc == null || parsed.errors.isNotEmpty()) {
        return buildJsonObject {
            put("ok", false)
            put("declared", false)
            put("ports", JsonArray(emptyList()))
            put("relations", JsonArray(emptyList()))
            put("problems", problemsJson(parsed.problems))
        }.toString()
    }
    val read = MarkdownDocs.graph(doc, owner, parseProfile(profile))
    val decl = read.value ?: GraphDeclaration()
    return buildJsonObject {
        put("ok", read.ok)
        put("declared", decl.declared)
        put("ports", JsonArray(decl.ports.map(::portJson)))
        put("relations", JsonArray(decl.relations.map(::relationJson)))
        put("problems", problemsJson(read.problems))
    }.toString()
}

@JsExport
fun applyRelationPatch(patchJson: String, markdown: String, owner: String, profile: String = "site"): String {
    val patch = parsePatch(patchJson) ?: return writtenJson(
        Written.Refused(listOf(DocsProblem("patch", "Invalid relation patch JSON."))),
    )
    return writtenJson(RelationPatches.apply(patch, markdown, owner, parseProfile(profile)))
}

@JsExport
fun applySectionPatch(
    anchor: String,
    body: String,
    expectedDigest: String,
    markdown: String,
    author: String = "model",
): String {
    val patch = SectionPatch.ReplaceBody(anchor, body, expectedDigest, PatchAuthor.fromWire(author))
    return writtenJson(SectionPatches.apply(patch, markdown))
}

private fun parseProfile(raw: String): DocsProfile =
    if (raw.equals("plan", ignoreCase = true) || raw.equals("plandag", ignoreCase = true)) {
        DocsProfile.PlanDag
    } else {
        DocsProfile.Site
    }

private fun parsePatch(raw: String): RelationPatch? {
    val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    return when (obj.str("op")?.lowercase()) {
        "remove" -> obj.str("id")?.let(RelationPatch::Remove)
        "add" -> obj["relation"]?.jsonObject?.let(::parseRelation)?.let(RelationPatch::Add)
        "replace" -> obj["relation"]?.jsonObject?.let(::parseRelation)?.let(RelationPatch::Replace)
        else -> null
    }
}

private fun parseRelation(obj: JsonObject): GraphRelation? {
    val id = obj.str("id") ?: return null
    val kind = obj.str("kind")?.let(RelationKind::fromWire) ?: return null
    val rawParts = obj["participants"]?.jsonArray
    if (rawParts != null) {
        val parts = rawParts.mapNotNull { elem ->
            val p = elem as? JsonObject ?: return@mapNotNull null
            val port = p.str("port") ?: return@mapNotNull null
            val role = p.str("role") ?: return@mapNotNull null
            val ordinal = (p["ordinal"] as? JsonPrimitive)?.intOrNull ?: 0
            Participant(p.str("document"), port, role, ordinal)
        }
        return GraphRelation.Hyper(id, kind, parts)
    }
    val from = obj.str("from") ?: return null
    val to = obj.str("to")?.let(Endpoint::parse) ?: return null
    return GraphRelation.Binary(id, kind, from, to)
}

private fun portJson(port: GraphPort): JsonObject = buildJsonObject {
    put("id", port.id)
    put("anchor", port.anchor)
    put("profile", port.profile)
    port.label?.let { put("label", it) }
}

private fun relationJson(rel: GraphRelation): JsonObject = buildJsonObject {
    put("id", rel.id)
    put("kind", rel.kind.wire)
    when (rel) {
        is GraphRelation.Binary -> {
            put("from", rel.from)
            put("to", rel.to.toString())
        }

        is GraphRelation.Hyper -> put(
            "participants",
            JsonArray(
                rel.participants.map { p ->
                    buildJsonObject {
                        p.document?.let { put("document", it) }
                        put("port", p.port)
                        put("role", p.role)
                        put("ordinal", p.ordinal)
                    }
                },
            ),
        )
    }
}

private fun writtenJson(written: Written): String = buildJsonObject {
    when (written) {
        is Written.Changed -> {
            put("status", "changed")
            put("markdown", written.markdown)
        }

        Written.Unchanged -> put("status", "unchanged")

        is Written.Refused -> {
            put("status", "refused")
            put("problems", problemsJson(written.problems))
        }
    }
}.toString()

private fun problemsJson(problems: List<DocsProblem>): JsonArray = JsonArray(
    problems.map { p ->
        buildJsonObject {
            put("path", p.path)
            put("message", p.message)
            put("severity", p.severity.name.lowercase())
        }
    },
)

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
