package dev.shibasis.reaktor.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okio.ByteString.Companion.encodeUtf8

const val MCP_DESCRIPTOR_VERSION = "reaktor.mcp/1"
const val MCP_DISCOVERY = "dev.shibasis.reaktor/discovery"

/** Count and serialized UTF-8 budgets are independent. A descriptor is always returned whole. */
@Serializable
data class McpDiscoveryBudget(
    val pageItems: Int = 50,
    val pageBytes: Int = 64 * 1024,
    val descriptionBytes: Int = 768,
    val resourceBytes: Int = 64 * 1024,
) {
    init {
        require(pageItems in 1..512 && pageBytes in 512..1_048_576)
        require(descriptionBytes in 32..8192 && resourceBytes in 512..1_048_576)
    }

    internal fun describe() = buildJsonObject {
        put("descriptorVersion", MCP_DESCRIPTOR_VERSION)
        put("pageItems", pageItems)
        put("pageBytes", pageBytes)
        put("descriptionBytes", descriptionBytes)
        put("resourceBytes", resourceBytes)
    }

    internal fun compact(descriptor: JsonObject): JsonObject {
        val prose = (descriptor["description"] as? JsonPrimitive)?.content ?: return descriptor
        if (prose.encodeToByteArray().size <= descriptionBytes) return descriptor
        val short = boundMcpText(prose, descriptionBytes - 3).trimEnd() + "…"
        return JsonObject(descriptor + ("description" to JsonPrimitive(short)))
    }
}

/** Cursors identify a projection, never authorize it. The caller's projection is rebuilt on every request. */
internal class McpPages(private val budget: McpDiscoveryBudget) {
    fun list(field: String, listing: JsonObject, params: JsonObject?, extra: Int): JsonObject {
        val values = listing.getValue(field) as JsonArray
        val limit = limit(params)
        val revision = digest(field, values.toString())
        val start = offset(params, revision, values.size)
        val header = listing - field + ("descriptorVersion" to JsonPrimitive(MCP_DESCRIPTOR_VERSION))
        val page = mutableListOf<JsonElement>()
        var bytes = extra + JsonObject(header + (field to JsonArray(emptyList()))).wireBytes()
        check(bytes <= budget.pageBytes) { "Discovery metadata exceeds the page budget" }
        for (index in start until minOf(values.size, start + limit)) {
            val item = values[index]
            val next = if (index + 1 < values.size) cursor(revision, index + 1) else null
            bytes += item.wireBytes() + if (page.isEmpty()) 0 else 1
            if (bytes + cursorBytes(next) > budget.pageBytes) break
            page.add(item)
        }
        check(page.isNotEmpty() || values.isEmpty()) { "One $field descriptor exceeds the discovery budget" }
        val end = start + page.size
        return buildJsonObject {
            put(field, JsonArray(page))
            header.forEach { (key, value) -> put(key, value) }
            if (end < values.size) put("nextCursor", cursor(revision, end))
        }
    }

    fun read(header: JsonObject, text: String, params: JsonObject?, extra: Int): JsonObject {
        val uri = header.getValue("uri")
        val available = budget.resourceBytes - extra - header.wireBytes() - 24
        check(available > 0) { "Resource metadata exceeds the page budget" }
        if (params?.get("cursor") == null && text.length <= available && JsonPrimitive(text).wireBytes() <= available) {
            val full = JsonObject(header + ("text" to JsonPrimitive(text)))
            return buildJsonObject { put("contents", JsonArray(listOf(full))) }
        }
        val revision = digest(uri.toString(), text)
        val start = offset(params, revision, text.length)
        require(start == 0 || !text[start].isLowSurrogate()) { "Invalid resource cursor" }
        val allowance = available - cursorBytes(cursor(revision, text.length))
        check(allowance > 0) { "Resource metadata exceeds the page budget" }
        var low = start
        var high = minOf(text.length, start + allowance)
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (JsonPrimitive(text.substring(start, mid)).wireBytes() <= allowance) low = mid else high = mid - 1
        }
        if (low > start && text[low - 1].isHighSurrogate()) low--
        check(low > start || text.isEmpty()) { "Resource cannot fit the page budget" }
        val content = JsonObject(header + ("text" to JsonPrimitive(text.substring(start, low))))
        return buildJsonObject {
            put("contents", JsonArray(listOf(content)))
            if (low < text.length) put("nextCursor", cursor(revision, low))
        }
    }

    private fun limit(params: JsonObject?): Int {
        val raw = params?.get("limit") ?: return budget.pageItems
        val limit = (raw as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        require(limit != null && limit > 0) { "Invalid discovery limit" }
        return minOf(limit, budget.pageItems)
    }

    private fun offset(params: JsonObject?, revision: String, size: Int): Int {
        val raw = params?.get("cursor") ?: return 0
        val value = (raw as? JsonPrimitive)?.takeIf { it.isString }?.content
        val offset = value?.substringAfterLast('.')?.toIntOrNull()
        require(offset != null && offset in 1 until size && value == cursor(revision, offset)) {
            "Invalid or stale cursor. Restart from the first page."
        }
        return offset
    }

    private fun digest(key: String, value: String) = "$MCP_DESCRIPTOR_VERSION\n$key\n$value".encodeUtf8().sha256().hex()

    private fun cursor(revision: String, index: Int) = "v1.$revision.$index"

    private fun cursorBytes(cursor: String?) = if (cursor == null) 0 else 16 + cursor.length

    private fun JsonElement.wireBytes(): Int = toString().encodeToByteArray().size
}
