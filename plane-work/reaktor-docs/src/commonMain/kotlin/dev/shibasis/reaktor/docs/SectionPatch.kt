package dev.shibasis.reaktor.docs

sealed interface SectionPatch {
    data class ReplaceBody(
        val anchor: String,
        val markdown: String,
        val expectedDigest: String,
        val author: PatchAuthor = PatchAuthor.Model,
    ) : SectionPatch
}

object SectionPatches {
    fun digest(document: MarkdownDocument, anchor: String): String? {
        val section = document.section(anchor) ?: return null
        return DocsHash.sha256Hex(section.body)
    }

    fun apply(
        patch: SectionPatch,
        markdown: String,
        verifier: QuoteVerifier? = null,
    ): Written = when (patch) {
        is SectionPatch.ReplaceBody -> applyReplaceBody(patch, markdown, verifier)
    }

    private fun applyReplaceBody(
        patch: SectionPatch.ReplaceBody,
        markdown: String,
        verifier: QuoteVerifier?,
    ): Written {
        val beforeRead = MarkdownDocs.parse(markdown)
        val beforeDoc = beforeRead.value?.takeIf { beforeRead.errors.isEmpty() }
            ?: return Written.Refused(beforeRead.errors)
        val section = resolveTargetSection(beforeDoc, patch.anchor)
            ?: return Written.Refused(listOf(missingOrDuplicateProblem(beforeDoc, patch.anchor)))
        val actualDigest = DocsHash.sha256Hex(section.body)
        if (actualDigest != patch.expectedDigest) {
            val msg = "Stale digest for #${patch.anchor}: expected ${patch.expectedDigest}, actual $actualDigest."
            return Written.Refused(listOf(DocsProblem(patch.anchor, msg)))
        }
        if (patch.markdown == section.body) return Written.Unchanged
        val (spliceStart, spliceEnd, replacement) = computeBodySplice(markdown, section, patch.markdown)
        val updated = markdown.substring(0, spliceStart) + replacement + markdown.substring(spliceEnd)
        return verifyUpdatedSection(markdown, updated, spliceStart, spliceEnd, beforeDoc, patch, verifier)
    }

    private fun resolveTargetSection(doc: MarkdownDocument, anchor: String): Section? =
        if (anchor in doc.duplicateAnchors) null else doc.section(anchor)

    private fun missingOrDuplicateProblem(doc: MarkdownDocument, anchor: String): DocsProblem =
        if (anchor in doc.duplicateAnchors) {
            DocsProblem(anchor, "Duplicate anchor #$anchor.")
        } else {
            DocsProblem(anchor, "Missing anchor #$anchor.")
        }

    private fun verifyUpdatedSection(
        before: String,
        after: String,
        spliceStart: Int,
        spliceEnd: Int,
        beforeDoc: MarkdownDocument,
        patch: SectionPatch.ReplaceBody,
        verifier: QuoteVerifier?,
    ): Written {
        val prefixOk = after.startsWith(before.substring(0, spliceStart))
        val suffix = before.substring(spliceEnd)
        val suffixOk = after.endsWith(suffix) && after.length - suffix.length >= spliceStart
        if (!prefixOk || !suffixOk) {
            return Written.Refused(listOf(DocsProblem(patch.anchor, "Untouched bytes check failed.")))
        }
        val afterRead = MarkdownDocs.parse(after)
        val afterDoc = afterRead.value?.takeIf { afterRead.errors.isEmpty() }
            ?: return Written.Refused(afterRead.errors)
        val updatedSection = afterDoc.section(patch.anchor)
        if (updatedSection == null || updatedSection.body != patch.markdown) {
            return Written.Refused(
                listOf(DocsProblem(patch.anchor, "Replacement altered section structure for #${patch.anchor}.")),
            )
        }
        val quoteViolations = Zones.checkQuotes(beforeDoc, afterDoc, patch.author, verifier)
        return if (quoteViolations.isNotEmpty()) Written.Refused(quoteViolations) else Written.Changed(after)
    }

    private fun computeBodySplice(
        markdown: String,
        section: Section,
        newBody: String,
    ): Triple<Int, Int, String> {
        val eol = if ("\r\n" in markdown) "\r\n" else "\n"
        val start = section.bodySpan.start
        val end = section.bodySpan.end
        val sectionEnd = section.span.end
        if (newBody.isEmpty()) {
            return Triple(start, sectionEnd, "")
        }
        val heading = section.heading
        val needsLeadingNewline = heading != null && start == heading.span.end && start == sectionEnd
        val prefix = if (needsLeadingNewline) eol else ""
        val needsTrailingNewline = end == sectionEnd && sectionEnd < markdown.length
        val suffix = if (needsTrailingNewline) eol else ""
        return Triple(start, end, prefix + newBody + suffix)
    }
}
