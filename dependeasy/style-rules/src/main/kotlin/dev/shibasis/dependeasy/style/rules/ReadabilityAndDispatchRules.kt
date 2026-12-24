package dev.shibasis.dependeasy.style.rules

import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import dev.detekt.api.config
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtWhenExpression
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Flags semicolon-packed multi-statement lines (`a(); b()`).
 *
 * Semicolons terminating enum entry lists before member declarations are allowed.
 */
class MultiStatementLine(config: Config) : Rule(
    config,
    "Do not pack multiple statements onto one line with semicolons.",
) {
    override fun visitKtFile(file: KtFile) {
        super.visitKtFile(file)
        visitTree(file)
    }

    private fun visitTree(element: PsiElement) {
        if (element.node?.elementType == KtTokens.SEMICOLON) {
            if (!isEnumBodyDelimiter(element) && hasCodeOnSameLineAfter(element)) {
                report(
                    Finding(
                        entity = Entity.from(element),
                        message = "Avoid packing multiple statements onto one line with ';'.",
                    ),
                )
            }
        }
        var child = element.firstChild
        while (child != null) {
            visitTree(child)
            child = child.nextSibling
        }
    }

    private fun isEnumBodyDelimiter(semicolon: PsiElement): Boolean =
        semicolon.parent is KtEnumEntry

    private fun hasCodeOnSameLineAfter(semicolon: PsiElement): Boolean {
        var next = semicolon.nextSibling
        while (next != null) {
            val text = next.text
            if (text.contains('\n')) return false
            if (text.isNotBlank() && !text.trimStart().startsWith("//")) return true
            next = next.nextSibling
        }
        return false
    }
}

/**
 * Flags string-keyed `when` dispatchers with too many literal string branches.
 *
 * Replace string-goto dispatchers with typed `Service` calls, `reaktor-state` `Move`s, or sealed commands.
 */
class StringWhenDispatch(config: Config) : Rule(
    config,
    "Avoid large string-literal when dispatchers; use typed Service calls, StateMachine moves, or sealed commands.",
) {
    private val maxStringBranches: Int by config(defaultValue = 6)

    override fun visitWhenExpression(expression: KtWhenExpression) {
        super.visitWhenExpression(expression)
        val stringEntries = expression.entries.count { entry ->
            !entry.isElse && entry.conditions.any { condition ->
                condition.collectDescendantsOfType<KtStringTemplateExpression>().isNotEmpty()
            }
        }
        if (stringEntries > maxStringBranches) {
            report(
                Finding(
                    entity = Entity.from(expression),
                    message = "String-keyed when expression has $stringEntries string branches (max $maxStringBranches). " +
                        "Use a typed Service, StateMachine Move, or sealed command instead of string dispatch.",
                ),
            )
        }
    }
}

/**
 * Enforces self-documenting code over comment crutches: bans ASCII divider banners that mask
 * monolithic files and numbered step-narration comments inside functions.
 */
class CommentCrutch(config: Config) : Rule(
    config,
    "Prefer self-documenting functions and focused files over ASCII section banners or step-by-step comments.",
) {
    override fun visitKtFile(file: KtFile) {
        super.visitKtFile(file)
        file.collectDescendantsOfType<PsiComment>().forEach { comment ->
            val text = comment.text.trim()
            if (BANNER_REGEX.containsMatchIn(text)) {
                report(
                    Finding(
                        entity = Entity.from(comment),
                        message = "Avoid ASCII section-divider banners; split into focused files or declarations instead.",
                    ),
                )
            }
        }
    }

    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val body = function.bodyBlockExpression ?: return
        val numberedSteps = body.collectDescendantsOfType<PsiComment>().filter { comment ->
            STEP_COMMENT_REGEX.matches(comment.text.trim())
        }
        if (numberedSteps.size >= 2) {
            report(
                Finding(
                    entity = Entity.from(numberedSteps.first()),
                    message = "Function '${function.name}' uses ${numberedSteps.size} numbered step comments. " +
                        "Extract clearly named private helper functions instead of narrating steps.",
                ),
            )
        }
    }

    companion object {
        private val BANNER_REGEX = Regex("""(?://|/\*)\s*[=\-*#]{4,}""")
        private val STEP_COMMENT_REGEX = Regex("""^//\s*\d+\.\s+\S.*""")
    }
}
