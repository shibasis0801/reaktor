package dev.shibasis.reaktor.compiler.plugin.checkers

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.diagnostics.KtDiagnosticFactoryToRendererMap
import org.jetbrains.kotlin.diagnostics.KtDiagnosticsContainer
import org.jetbrains.kotlin.diagnostics.error1
import org.jetbrains.kotlin.diagnostics.error2
import org.jetbrains.kotlin.diagnostics.rendering.BaseDiagnosticRendererFactory
import org.jetbrains.kotlin.diagnostics.rendering.CommonRenderers
import org.jetbrains.kotlin.diagnostics.warning1

internal object DiagnosticCatalog : KtDiagnosticsContainer() {
    val STRUCT_MISSING_PRIMARY_CTOR by error1<PsiElement, String>()
    val STRUCT_NON_PROPERTY_PARAM by error2<PsiElement, String, String>()
    val STRUCT_UNSUPPORTED_FIELD by error2<PsiElement, String, String>()
    val STRUCT_VALUE_CYCLE by error1<PsiElement, String>()
    val STRUCT_ABSTRACT_TYPE_ARG by error1<PsiElement, String>()
    val STRUCT_ENUM_MISSING_TAG by warning1<PsiElement, String>()
    val STRUCT_ENUM_DUPLICATE_TAG by error2<PsiElement, String, String>()
    val STRUCT_ENUM_INCOMPLETE_TAG by error2<PsiElement, String, String>()
    val STRUCT_ENUM_NEGATIVE_TAG by error2<PsiElement, String, String>()
    val PORT_READ_IN_INIT by error1<PsiElement, String>()
    val OPERATION_MCP_EFFECT_MISMATCH by error2<PsiElement, String, String>()
    val OPERATION_INVALID_ROUTE by error1<PsiElement, String>()

    override fun getRendererFactory(): BaseDiagnosticRendererFactory = DiagnosticRenderers
}

private object DiagnosticRenderers : BaseDiagnosticRendererFactory() {
    @Suppress("PropertyName")
    override val MAP by KtDiagnosticFactoryToRendererMap("Reaktor") { map ->
        map.put(
            DiagnosticCatalog.STRUCT_MISSING_PRIMARY_CTOR,
            "Struct class ''{0}'' must declare a primary constructor.",
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_NON_PROPERTY_PARAM,
            "Struct ''{0}'' primary constructor parameter ''{1}'' must be declared as val or var.",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD,
            "Struct field ''{0}'' uses unsupported wire type ''{1}''.",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_VALUE_CYCLE,
            "Non-nullable Struct cycle at field ''{0}''. Use a nullable reference or list.",
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_ABSTRACT_TYPE_ARG,
            "Struct.{0}<Struct>() requires a concrete Struct subtype; use Struct.open() or Struct.build() instead.",
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_ENUM_MISSING_TAG,
            "Struct enum ''{0}'' lacks explicit @Tag(n) annotations; annotate entries for reorder-safe wire encoding.",
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_ENUM_DUPLICATE_TAG,
            "Struct enum ''{0}'' declares duplicate @Tag({1}).",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_ENUM_INCOMPLETE_TAG,
            "Struct enum ''{0}'' entry ''{1}'' must declare @Tag(n) when sibling entries are tagged.",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.STRUCT_ENUM_NEGATIVE_TAG,
            "Struct enum ''{0}'' entry ''{1}'' declares a negative @Tag. Use a non-negative tag.",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.PORT_READ_IN_INIT,
            "ConsumerPort ''{0}'' cannot be read or invoked inside init; defer until ports are wired.",
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.OPERATION_MCP_EFFECT_MISMATCH,
            "McpExposure.{0} does not admit Effect.{1}.",
            CommonRenderers.STRING,
            CommonRenderers.STRING,
        )
        map.put(
            DiagnosticCatalog.OPERATION_INVALID_ROUTE,
            "Invalid Service route path ''{0}''. Use a leading slash and unique, well-formed path parameters.",
            CommonRenderers.STRING,
        )
    }
}
