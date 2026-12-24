package dev.shibasis.dependeasy.style.rules

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Enforces one architectural layer per file: forbids mixing `@Composable` UI with low-level
 * concurrency, subprocess, SQL, or HTTP transport primitives in the same file.
 */
class MixedLayerConcerns(config: Config) : Rule(
    config,
    "Keep UI composables separated from concurrency, SQL, subprocess, and transport plumbing.",
) {
    override fun visitKtFile(file: KtFile) {
        super.visitKtFile(file)
        val hasComposable = file.collectDescendantsOfType<KtNamedFunction>().any { fn ->
            fn.annotationEntries.any { it.shortName?.asString() == "Composable" }
        }
        if (!hasComposable) return

        val offendingImport = file.importDirectives.firstOrNull { directive ->
            val path = directive.importPath?.pathStr ?: return@firstOrNull false
            FORBIDDEN_UI_IMPORTS.any { prefix -> path.startsWith(prefix) }
        }
        if (offendingImport != null) {
            report(
                Finding(
                    entity = Entity.from(offendingImport),
                    message = "Composable file imports infrastructure primitive '${offendingImport.importPath?.pathStr}'. " +
                        "Move state/IO/concurrency into runtime/ or store/.",
                ),
            )
        }
    }

    companion object {
        private val FORBIDDEN_UI_IMPORTS = listOf(
            "kotlinx.coroutines.sync.Mutex",
            "java.lang.ProcessBuilder",
            "java.sql.",
            "io.ktor.client.",
            "app.cash.sqldelight.",
        )
    }
}

/**
 * Bans Enterprise Java noise suffixes and prefixes on new type declarations.
 */
class EnterpriseNoiseName(config: Config) : Rule(
    config,
    "Name types after their domain role instead of Manager/Helper/Utils/Support/Impl/Default/Simple.",
) {
    override fun visitClassOrObject(classOrObject: KtClassOrObject) {
        super.visitClassOrObject(classOrObject)
        val name = classOrObject.name ?: return
        val badSuffix = BANNED_SUFFIXES.firstOrNull { suffix ->
            name.length > suffix.length && name.endsWith(suffix)
        }
        val badPrefix = BANNED_PREFIXES.firstOrNull { prefix ->
            name.length > prefix.length &&
                name.startsWith(prefix) &&
                name[prefix.length].isUpperCase()
        }
        if (badSuffix != null || badPrefix != null) {
            val detail = badSuffix?.let { "suffix '$it'" } ?: "prefix '$badPrefix'"
            report(
                Finding(
                    entity = Entity.atName(classOrObject),
                    message = "Type '$name' uses banned noise $detail. Name it after its concrete domain role.",
                ),
            )
        }
    }

    companion object {
        private val BANNED_SUFFIXES = listOf(
            "Helper",
            "Utils",
            "Util",
            "Manager",
            "Support",
            "Impl",
            "Coordinator",
            "Configurator",
            "Gateway",
        )
        private val BANNED_PREFIXES = listOf("Default", "Simple", "Base")
    }
}

/**
 * Flags type declarations that stutter a specific domain segment already present in their package
 * (e.g. `CloudflarePlansService` inside `*.cloudflare.plans` or `KernelAtlas` inside `*.kernel`).
 */
class RedundantPackagePrefix(config: Config) : Rule(
    config,
    "Do not repeat the enclosing domain package name as a prefix on type declarations.",
) {
    override fun visitClassOrObject(classOrObject: KtClassOrObject) {
        super.visitClassOrObject(classOrObject)
        if (!classOrObject.isTopLevel()) return
        val name = classOrObject.name ?: return
        val rawSegments = classOrObject.containingKtFile.packageFqName
            .pathSegments()
            .map { it.asString().lowercase() }
        if (rawSegments.isEmpty()) return

        val ancestorSegments = rawSegments.dropLast(1)
        val leafSegment = rawSegments.last()
        val stutterCandidates = (
            ancestorSegments.filter { it.length >= 4 && it !in GENERIC_SEGMENTS } +
                listOf(leafSegment).filter { it in BANNED_LEAF_PREFIXES }
            ).distinct()
        if (stutterCandidates.isEmpty()) return

        val leadingWord = LEADING_WORD_REGEX.find(name)?.value ?: return
        if (leadingWord.length == name.length) return
        val lowerLeading = leadingWord.lowercase()
        val matched = stutterCandidates.firstOrNull { segment ->
            segment == lowerLeading && name[leadingWord.length].isUpperCase()
        } ?: return

        report(
            Finding(
                entity = Entity.atName(classOrObject),
                message = "Type '$name' stutters package segment '$matched'. Drop the redundant '$leadingWord' prefix.",
            ),
        )
    }

    companion object {
        private val LEADING_WORD_REGEX = Regex("^[A-Z][a-z0-9]+")
        private val BANNED_LEAF_PREFIXES = setOf(
            "cloudflare",
            "kernel",
            "workbench",
            "studio",
        )
        private val GENERIC_SEGMENTS = setOf(
            "dev",
            "com",
            "org",
            "app",
            "core",
            "data",
            "model",
            "state",
            "graph",
            "service",
            "store",
            "runtime",
            "common",
            "shared",
            "features",
            "modules",
            "rules",
            "style",
            "reaktor",
            "shibasis",
            "dependeasy",
            "work",
            "test",
            "tests",
        )
    }
}
