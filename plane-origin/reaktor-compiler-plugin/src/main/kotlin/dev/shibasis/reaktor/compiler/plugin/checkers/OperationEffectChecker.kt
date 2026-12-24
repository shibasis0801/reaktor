package dev.shibasis.reaktor.compiler.plugin.checkers

import dev.shibasis.reaktor.compiler.plugin.struct.StructIds
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.evaluateAs
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.expressions.FirWrappedArgumentExpression
import org.jetbrains.kotlin.fir.expressions.impl.FirResolvedArgumentList
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirEnumEntrySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType

internal object OperationEffectChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    private val HTTP_BUILDERS = setOf("get", "post", "put", "patch", "delete")
    private val LIVE_READ_BUILDERS = setOf("stream", "liveState", "bidiStream")
    private val ALL_OPERATION_BUILDERS = HTTP_BUILDERS + LIVE_READ_BUILDERS + setOf("call", "clientStream")
    private val RETRIABLE_EFFECTS = setOf("ReadOnly", "LiveRead")
    private val NEEDS_CONFIRMATION_EFFECTS = setOf(
        "ProductionReversibleWrite",
        "CredentialWrite",
        "DataMigration",
        "Destructive",
        "UnknownRemoteEffect",
    )
    private val PATH_PARAM_REGEX = Regex("\\{([A-Za-z_][A-Za-z0-9_]*)}")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val name = callee.name.asString()
        if (name == "mcp" && callee.callableId?.packageName == StructIds.SERVICE_CONTRACT_PKG) {
            checkMcpExposure(expression)
        } else if (name in HTTP_BUILDERS && expression.isServiceBuilder()) {
            checkHttpRoute(expression)
        } else if (callee.callableId?.classId == StructIds.ROUTE_CLASS_ID && name == "Route") {
            checkHttpRoute(expression)
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkMcpExposure(expression: FirFunctionCall) {
        val exposureExpr = expression.argument("exposure") ?: return
        if (exposureExpr.resolvedType.classId?.asSingleFqName() != StructIds.MCP_EXPOSURE_FQ_NAME) return
        val exposureName = enumEntryName(exposureExpr) ?: return
        val builderCall = unwrapOperationBuilder(expression.extensionReceiver ?: expression.dispatchReceiver) ?: return
        val effectName = resolveEffectName(builderCall)
        if (!exposureAdmits(exposureName, effectName)) {
            reporter.reportOn(
                exposureExpr.source ?: expression.source,
                DiagnosticCatalog.OPERATION_MCP_EFFECT_MISMATCH,
                exposureName,
                effectName,
            )
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun checkHttpRoute(expression: FirFunctionCall) {
        val pathArg = expression.argument("path") ?: return
        val path = pathArg.evaluateAs<FirLiteralExpression>(context.session)?.value as? String ?: return
        if (!isValidRouteTemplate(path)) {
            reporter.reportOn(pathArg.source ?: expression.source, DiagnosticCatalog.OPERATION_INVALID_ROUTE, path)
        }
    }

    private fun FirFunctionCall.argument(name: String): FirExpression? {
        val arguments = (argumentList as? FirResolvedArgumentList)?.mapping ?: return null
        val value = arguments.entries.firstOrNull { it.value.name.asString() == name }?.key
        return (value as? FirWrappedArgumentExpression)?.expression ?: value
    }

    private fun FirFunctionCall.isServiceBuilder(): Boolean =
        calleeReference.toResolvedCallableSymbol()?.callableId?.classId == StructIds.SERVICE_CLASS_ID

    private fun unwrapOperationBuilder(receiver: FirExpression?): FirFunctionCall? {
        var current = receiver
        val visited = hashSetOf<FirExpression>()
        while (current != null && visited.add(current)) {
            current = when (current) {
                is FirFunctionCall -> {
                    val name = current.calleeReference.toResolvedCallableSymbol()?.name?.asString()
                    if (name in ALL_OPERATION_BUILDERS && current.isServiceBuilder()) return current
                    current.extensionReceiver ?: current.dispatchReceiver
                }
                is FirPropertyAccessExpression -> current.stableInitializer()
                else -> null
            }
        }
        return null
    }

    private fun resolveEffectName(builder: FirFunctionCall): String {
        val explicit = builder.argument("effect")
        if (explicit != null) return enumEntryName(explicit) ?: "UnknownRemoteEffect"
        val name = builder.calleeReference.toResolvedCallableSymbol()?.name?.asString()
        return if (name in LIVE_READ_BUILDERS) "LiveRead" else "UnknownRemoteEffect"
    }

    private fun FirPropertyAccessExpression.stableInitializer(): FirExpression? {
        val symbol = calleeReference.toResolvedCallableSymbol() as? FirPropertySymbol ?: return null
        return if (symbol.isVal) symbol.resolvedInitializer else null
    }

    private fun enumEntryName(expr: FirExpression): String? {
        var current: FirExpression? = expr
        val visited = hashSetOf<FirExpression>()
        while (current is FirPropertyAccessExpression && visited.add(current)) {
            val symbol = current.calleeReference.toResolvedCallableSymbol()
            if (symbol is FirEnumEntrySymbol) return symbol.name.asString()
            current = current.stableInitializer()
        }
        return null
    }

    internal fun exposureAdmits(exposure: String, effect: String): Boolean = when (exposure) {
        "Hidden", "Confirm" -> true
        "Read" -> effect in RETRIABLE_EFFECTS
        "Act" -> effect !in NEEDS_CONFIRMATION_EFFECTS
        else -> true
    }

    internal fun isValidRouteTemplate(path: String): Boolean {
        if (!path.startsWith("/") || path.any { it.isWhitespace() }) return false
        val seen = HashSet<String>()
        for (match in PATH_PARAM_REGEX.findAll(path)) {
            if (!seen.add(match.groupValues[1])) return false
        }
        return PATH_PARAM_REGEX.replace(path, "").none { it == '{' || it == '}' }
    }
}
