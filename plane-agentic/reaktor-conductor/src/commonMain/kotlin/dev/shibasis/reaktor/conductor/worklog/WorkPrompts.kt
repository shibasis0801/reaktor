package dev.shibasis.reaktor.conductor.worklog

import dev.shibasis.reaktor.conductor.ConductorJson
import dev.shibasis.reaktor.conductor.ContextEntry
import dev.shibasis.reaktor.conductor.ContextHeadings
import dev.shibasis.reaktor.conductor.ContextPacket
import dev.shibasis.reaktor.conductor.PendingQuestion
import kotlinx.serialization.json.*

object WorkPrompts {

    private fun taskBoundary(text: String, start: Int): Boolean = start == 0 ||
        start >= 2 && text[start - 2] == '\n' || start >= 3 && text[start - 2] == '\r' && text[start - 3] == '\n'

    internal fun isEnvelope(text: String?): Boolean = text != null && text.startsWith("You are ") &&
        text.substringBefore('\n').trimEnd('\r').endsWith('.') &&
        generateSequence(ContextHeadings.find(text)) { ContextHeadings.find(text, it.end) }
            .any { it.heading == ContextHeadings.Task && taskBoundary(text, it.start) }

    fun of(raw: String?): WorkPrompt {
        if (raw == null) return WorkPrompt(null)
        val slices = mutableListOf<WorkContextSlice>()
        var task = raw
        var envelopeChars = 0
        var omitted = 0
        val notices = mutableListOf<String>()
        val lines = generateSequence(ContextHeadings.find(raw)) { ContextHeadings.find(raw, it.end) }
        val boundary = lines.firstOrNull { it.heading == ContextHeadings.Task && taskBoundary(raw, it.start) }
        if (raw.startsWith("You are ") && raw.substringBefore('\n').trimEnd('\r').endsWith('.') && boundary != null) {
            val prefix = raw.substring(0, boundary.start)
            envelopeChars += boundary.end
            task = raw.substring(boundary.end).trimEnd('\r', '\n')
            val headings = generateSequence(ContextHeadings.find(prefix)) { ContextHeadings.find(prefix, it.end) }
                .filter { it.heading != ContextHeadings.Task }.toList()
            prefix.substring(0, headings.firstOrNull()?.start ?: prefix.length).trim().takeIf(String::isNotEmpty)?.let {
                slices += WorkContextSlice("Instructions", it)
            }
            headings.forEachIndexed { index, heading ->
                val text = prefix.substring(heading.end, headings.getOrNull(index + 1)?.start ?: prefix.length).trim()
                val packet = if (heading.heading == ContextHeadings.Evidence) runCatching {
                    ConductorJson.decodeFromString(ContextPacket.serializer(), text)
                }.getOrNull() else null
                if (packet == null) slices += WorkContextSlice(heading.heading.removePrefix("## "), text)
                else {
                    slices += WorkContextSlice("Evidence scope", ConductorJson.encodeToString(ContextPacket.serializer(), packet.copy(entries = emptyList())))
                    slices += packet.entries.map { WorkContextSlice(it.title, ConductorJson.encodeToString(ContextEntry.serializer(), it)) }
                    omitted += packet.omittedEntries
                    notices += packet.notices
                }
            }
        }
        return if (slices.isEmpty()) WorkPrompt(raw) else WorkPrompt(task,
            WorkContext(raw, slices, (envelopeChars + 3) / 4, omitted, notices))
    }
}

internal fun workQuestions(input: JsonObject, id: String): List<PendingQuestion> = (input["questions"] as? JsonArray).orEmpty().mapIndexedNotNull { index, element ->
    val question = element as? JsonObject ?: return@mapIndexedNotNull null
    fun text(key: String) = (question[key] as? JsonPrimitive)?.contentOrNull
    val title = text("question") ?: text("title") ?: return@mapIndexedNotNull null
    PendingQuestion(text("id") ?: "$id$index", title, (question["options"] as? JsonArray).orEmpty().mapNotNull { option ->
        when (option) {
            is JsonPrimitive -> option.contentOrNull
            is JsonObject -> (option["label"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
    })
}
