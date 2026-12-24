package dev.shibasis.reaktor.code.editor.markdown

sealed interface MarkdownInline {
    data class Text(val text: String) : MarkdownInline

    data class Code(val text: String) : MarkdownInline

    data class Emphasis(val children: List<MarkdownInline>) : MarkdownInline

    data class Strong(val children: List<MarkdownInline>) : MarkdownInline

    data class Strike(val children: List<MarkdownInline>) : MarkdownInline

    data class Link(val target: MarkdownLink, val children: List<MarkdownInline>) : MarkdownInline

    data object Break : MarkdownInline
}

sealed interface MarkdownNode {
    data class Heading(val level: Int, val text: List<MarkdownInline>, val anchor: String? = null) : MarkdownNode

    data class Paragraph(val text: List<MarkdownInline>) : MarkdownNode

    data class Quote(val blocks: List<MarkdownNode>) : MarkdownNode

    data class Items(val start: Int?, val items: List<MarkdownItem>) : MarkdownNode

    data class Code(val info: String, val text: String) : MarkdownNode

    data class Table(
        val align: List<MarkdownAlign>,
        val head: List<List<MarkdownInline>>,
        val rows: List<List<List<MarkdownInline>>>,
    ) : MarkdownNode

    data object Rule : MarkdownNode
}

data class MarkdownItem(val checked: Boolean?, val blocks: List<MarkdownNode>)

enum class MarkdownAlign { None, Start, Center, End }

data class MarkdownSpan(val node: MarkdownNode, val first: Int, val last: Int)

val List<MarkdownInline>.plain: String get() = joinToString("") { it.plain }

val MarkdownInline.plain: String get() = when (this) {
    is MarkdownInline.Text -> text
    is MarkdownInline.Code -> text
    is MarkdownInline.Emphasis -> children.plain
    is MarkdownInline.Strong -> children.plain
    is MarkdownInline.Strike -> children.plain
    is MarkdownInline.Link -> children.plain
    MarkdownInline.Break -> "\n"
}

enum class MarkdownLinkKind { Web, File, Fragment, Unsafe }

data class MarkdownLink(val destination: String) {
    val kind: MarkdownLinkKind = when {
        destination.isBlank() || destination.startsWith('#') -> MarkdownLinkKind.Fragment
        else -> when (scheme(destination)) {
            null, "file" -> MarkdownLinkKind.File
            "http", "https", "mailto" -> MarkdownLinkKind.Web
            else -> MarkdownLinkKind.Unsafe
        }
    }
    private val location: Pair<String, Int?>? = if (kind == MarkdownLinkKind.File) locate(destination) else null
    val path: String? get() = location?.first
    val line: Int? get() = location?.second
    val opens: Boolean get() = kind == MarkdownLinkKind.Web || kind == MarkdownLinkKind.File
}

private val SchemePrefix = Regex("^([A-Za-z][A-Za-z0-9+.-]{1,31}):")
private val LineSuffix = Regex("^\\d+(?::\\d+)?$")
private val FileLine = Regex("^(.*?)(?:#L(\\d+)(?:C\\d+)?(?:-L?\\d+(?:C\\d+)?)?|:(\\d+)(?::\\d+)?)$")

private fun scheme(value: String): String? {
    val match = SchemePrefix.find(value) ?: return null
    if (LineSuffix.matches(value.substring(match.value.length))) return null
    return match.groupValues[1].lowercase()
}

private fun locate(value: String): Pair<String, Int?> {
    val local = if (value.startsWith("file:", ignoreCase = true)) fileUrl(value) else value
    val match = FileLine.matchEntire(local)
    val path = decodePercent(match?.groupValues?.get(1) ?: local.substringBefore('#'))
    val line = match?.let { found -> found.groupValues[2].ifEmpty { found.groupValues[3] }.toIntOrNull() }
    return path to line
}

private fun fileUrl(value: String): String {
    val fragment = value.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }
    val rest = value.substringBefore('#').substringBefore('?').substring("file:".length)
    val path = if (rest.startsWith("//")) withoutHost(rest.drop(2)) else rest
    val drive = path.length > 2 && path[0] == '/' && path[1].isLetter() && path[2] == ':'
    return (if (drive) path.drop(1) else path) + fragment
}

private fun withoutHost(value: String): String = value.indexOf('/').let { if (it < 0) "" else value.substring(it) }

private fun decodePercent(value: String): String {
    if ('%' !in value) return value
    val bytes = value.encodeToByteArray()
    val decoded = ByteArray(bytes.size)
    var size = 0
    var index = 0
    while (index < bytes.size) {
        val high = if (bytes[index] == '%'.code.toByte() && index + 2 < bytes.size) hex(bytes[index + 1]) else -1
        val low = if (high >= 0) hex(bytes[index + 2]) else -1
        if (low >= 0) {
            decoded[size++] = (high * 16 + low).toByte()
            index += 3
        } else {
            decoded[size++] = bytes[index++]
        }
    }
    return decoded.decodeToString(0, size)
}

private fun hex(byte: Byte): Int = when (val char = byte.toInt().toChar()) {
    in '0'..'9' -> char - '0'
    in 'a'..'f' -> char - 'a' + 10
    in 'A'..'F' -> char - 'A' + 10
    else -> -1
}
