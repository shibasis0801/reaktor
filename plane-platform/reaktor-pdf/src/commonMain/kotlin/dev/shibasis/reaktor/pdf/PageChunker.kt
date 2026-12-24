package dev.shibasis.reaktor.pdf

import kotlin.math.abs

internal data class PageSlice(
    val text: String,
    val utf8Bytes: Int,
    val words: List<PdfWord>,
)

internal object PageChunker {
    fun chunk(page: PdfPage, maxChunkBytes: Int): List<PageSlice> {
        if (page.words.isNotEmpty()) {
            return chunkPositionedWords(page.words, maxChunkBytes)
        }
        return chunkPlainText(page.text, maxChunkBytes)
    }

    private fun chunkPositionedWords(words: List<PdfWord>, maxChunkBytes: Int): List<PageSlice> {
        val accumulator = WordSliceAccumulator(maxChunkBytes)
        words.forEach(accumulator::append)
        return accumulator.finish()
    }

    private fun chunkPlainText(rawText: String, maxChunkBytes: Int): List<PageSlice> {
        val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (normalized.isEmpty()) return emptyList()
        val units = splitTextUnits(normalized, maxChunkBytes)
        return packUnits(units, maxChunkBytes)
    }

    private fun splitTextUnits(text: String, maxChunkBytes: Int): List<Pair<String, Char>> {
        val units = mutableListOf<Pair<String, Char>>()
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.utf8Length() <= maxChunkBytes) {
                units += line to '\n'
            } else {
                appendOversizedLine(line, maxChunkBytes, units)
            }
        }
        return units
    }

    private fun appendOversizedLine(
        line: String,
        maxChunkBytes: Int,
        units: MutableList<Pair<String, Char>>,
    ) {
        val tokens = line.split(WhitespaceRegex).filter(String::isNotEmpty)
        tokens.forEachIndexed { index, token ->
            val separator = if (index == 0) '\n' else ' '
            if (token.utf8Length() <= maxChunkBytes) {
                units += token to separator
            } else {
                splitUtf8Segments(token, maxChunkBytes).forEachIndexed { pieceIndex, piece ->
                    units += piece to if (pieceIndex == 0) separator else '\u0000'
                }
            }
        }
    }

    private fun packUnits(units: List<Pair<String, Char>>, maxChunkBytes: Int): List<PageSlice> {
        val slices = mutableListOf<PageSlice>()
        val buffer = StringBuilder()
        var currentBytes = 0

        fun flush() {
            if (buffer.isEmpty()) return
            slices += PageSlice(buffer.toString(), currentBytes, emptyList())
            buffer.clear()
            currentBytes = 0
        }

        for ((unit, separator) in units) {
            val unitBytes = unit.utf8Length()
            val sepBytes = if (currentBytes > 0 && separator != '\u0000') 1 else 0
            if (currentBytes > 0 && currentBytes + sepBytes + unitBytes > maxChunkBytes) {
                flush()
            }
            if (currentBytes > 0 && separator != '\u0000') {
                buffer.append(separator)
                currentBytes += 1
            }
            buffer.append(unit)
            currentBytes += unitBytes
        }
        flush()
        return slices
    }

    internal fun splitUtf8Segments(text: String, maxBytes: Int): List<String> {
        val segments = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val end = advanceWithinUtf8Budget(text, start, maxBytes)
            segments += text.substring(start, end)
            start = end
        }
        return segments
    }

    private fun advanceWithinUtf8Budget(text: String, start: Int, maxBytes: Int): Int {
        var index = start
        var usedBytes = 0
        while (index < text.length) {
            val ch = text[index]
            val isSurrogatePair = ch.isHighSurrogate() && index + 1 < text.length && text[index + 1].isLowSurrogate()
            val stepChars = if (isSurrogatePair) 2 else 1
            val stepBytes = utf8CharBytes(ch, isSurrogatePair)
            if (usedBytes + stepBytes > maxBytes) break
            usedBytes += stepBytes
            index += stepChars
        }
        return maxOf(index, start + 1)
    }

    private fun utf8CharBytes(ch: Char, isSurrogatePair: Boolean): Int = when {
        isSurrogatePair -> 4
        ch.code <= 0x7F -> 1
        ch.code <= 0x7FF -> 2
        else -> 3
    }

    internal fun String.utf8Length(): Int = encodeToByteArray().size

    private val WhitespaceRegex = Regex("\\s+")
}

private class WordSliceAccumulator(
    private val maxChunkBytes: Int,
) {
    private val slices = mutableListOf<PageSlice>()
    private val textBuffer = StringBuilder()
    private val chunkWords = mutableListOf<PdfWord>()
    private var currentBytes = 0
    private var previousWord: PdfWord? = null

    fun append(word: PdfWord) {
        val clean = word.text.trim()
        if (clean.isEmpty()) return
        val wordBytes = with(PageChunker) { clean.utf8Length() }
        if (wordBytes > maxChunkBytes) {
            appendOversizedWord(word, clean)
            return
        }
        appendNormalWord(word, clean, wordBytes)
    }

    fun finish(): List<PageSlice> {
        flush()
        return slices
    }

    private fun appendOversizedWord(word: PdfWord, clean: String) {
        flush()
        PageChunker.splitUtf8Segments(clean, maxChunkBytes).forEach { piece ->
            val pieceBytes = with(PageChunker) { piece.utf8Length() }
            slices += PageSlice(piece, pieceBytes, listOf(word.copy(text = piece)))
        }
    }

    private fun appendNormalWord(word: PdfWord, clean: String, wordBytes: Int) {
        val separator = previousWord?.let { prev -> separatorBetween(prev, word) }
        val separatorBytes = if (separator != null) 1 else 0
        if (currentBytes > 0 && currentBytes + separatorBytes + wordBytes > maxChunkBytes) {
            flush()
        }
        if (currentBytes > 0 && separator != null) {
            textBuffer.append(separator)
            currentBytes += 1
        }
        textBuffer.append(clean)
        chunkWords += word.copy(text = clean)
        currentBytes += wordBytes
        previousWord = word
    }

    private fun flush() {
        if (textBuffer.isEmpty()) return
        slices += PageSlice(textBuffer.toString(), currentBytes, chunkWords.toList())
        textBuffer.clear()
        chunkWords.clear()
        currentBytes = 0
        previousWord = null
    }

    private fun separatorBetween(previous: PdfWord, current: PdfWord): Char {
        val lineHeight = maxOf(previous.bottom - previous.top, current.bottom - current.top, 1f)
        val sameLine = abs(current.bottom - previous.bottom) <= lineHeight * 0.5f && current.left >= previous.left
        return if (sameLine) ' ' else '\n'
    }
}
