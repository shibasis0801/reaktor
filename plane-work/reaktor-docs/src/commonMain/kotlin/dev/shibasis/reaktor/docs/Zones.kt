package dev.shibasis.reaktor.docs

enum class PatchAuthor {
    Human,
    Model,
    ;

    companion object {
        fun fromWire(raw: String?): PatchAuthor =
            if (raw != null && raw.equals("human", ignoreCase = true)) Human else Model
    }
}

fun interface QuoteVerifier {
    fun verify(quote: Block.Quote): Boolean
}

data class ZoneMetrics(
    val totalChars: Int,
    val quoteChars: Int,
    val interpretationChars: Int,
    val verifiedQuoteChars: Int,
) {
    val quoteShare: Double
        get() = if (totalChars == 0) 0.0 else quoteChars.toDouble() / totalChars.toDouble()

    val verifiedQuoteShare: Double
        get() = if (totalChars == 0) 0.0 else verifiedQuoteChars.toDouble() / totalChars.toDouble()
}

object Zones {
    fun quotes(document: MarkdownDocument): List<Block.Quote> =
        document.sections.flatMap { it.blocks }.filterIsInstance<Block.Quote>()

    fun interpretations(document: MarkdownDocument): List<Block> =
        document.sections.flatMap { it.blocks }.filter { it is Block.Prose || it is Block.Fence }

    fun checkQuotes(
        before: MarkdownDocument,
        after: MarkdownDocument,
        author: PatchAuthor,
        verifier: QuoteVerifier? = null,
    ): List<DocsProblem> {
        if (author == PatchAuthor.Human) return emptyList()
        val problems = mutableListOf<DocsProblem>()
        val beforeQuotes = quotes(before).map(::signature)
        val afterQuotes = quotes(after)
        val remaining = afterQuotes.map(::signature).toMutableList()
        for (sig in beforeQuotes) {
            val matchIdx = remaining.indexOf(sig)
            if (matchIdx < 0) {
                problems += DocsProblem(
                    "zones.quote",
                    "Model patch cannot alter or remove existing quote from ${sig.source}.",
                )
            } else {
                remaining.removeAt(matchIdx)
            }
        }
        val remainingBefore = beforeQuotes.toMutableList()
        for (quote in afterQuotes) {
            val sig = signature(quote)
            val prevIdx = remainingBefore.indexOf(sig)
            if (prevIdx >= 0) {
                remainingBefore.removeAt(prevIdx)
                continue
            }
            val verified = verifier?.verify(quote) == true
            if (!verified) {
                problems += DocsProblem(
                    "zones.quote",
                    "Model-authored quote from ${quote.source} failed source verification.",
                )
            }
        }
        return problems
    }

    fun measure(document: MarkdownDocument, verifier: QuoteVerifier? = null): ZoneMetrics {
        val quoteBlocks = quotes(document)
        val quoteChars = quoteBlocks.sumOf { it.verbatim.length }
        val verifiedChars = quoteBlocks.filter { verifier?.verify(it) == true }.sumOf { it.verbatim.length }
        val interpretationChars = interpretations(document).sumOf { block ->
            when (block) {
                is Block.Prose -> block.markdown.length
                is Block.Fence -> block.body.length
                else -> 0
            }
        }
        return ZoneMetrics(
            totalChars = quoteChars + interpretationChars,
            quoteChars = quoteChars,
            interpretationChars = interpretationChars,
            verifiedQuoteChars = verifiedChars,
        )
    }

    private data class QuoteSignature(val source: String, val locator: String?, val verbatim: String)

    private fun signature(quote: Block.Quote): QuoteSignature =
        QuoteSignature(quote.source, quote.locator, quote.verbatim)
}
