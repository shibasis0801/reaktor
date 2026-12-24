package dev.shibasis.reaktor.compiler.plugin.checkers

import dev.shibasis.reaktor.compiler.plugin.struct.StructIds
import org.jetbrains.kotlin.contracts.description.EventOccurrencesRange
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirPropertyAccessExpressionChecker
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirPropertyAccessExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirAnonymousInitializerSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.resolvedType
import org.jetbrains.kotlin.name.ClassId

internal object PortReadInInitChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    private val PORT_READ_METHODS = setOf("invoke", "all", "invokeEach", "invokeAll", "require", "suspended", "isConnected")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        if (callee.name.asString() !in PORT_READ_METHODS) return
        val receiver = expression.dispatchReceiver ?: expression.extensionReceiver ?: return
        if (!isConsumerPortType(receiver.resolvedType, context.session)) return
        if (!isInsidePortCapabilityInit(context)) return
        reporter.reportOn(expression.source, DiagnosticCatalog.PORT_READ_IN_INIT, receiverLabel(receiver))
    }
}

internal object PortPropertyInInitChecker : FirPropertyAccessExpressionChecker(MppCheckerKind.Common) {
    private val PORT_READ_PROPERTIES = setOf("impl", "edge", "edges", "target", "targets")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirPropertyAccessExpression) {
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        if (callee.name.asString() !in PORT_READ_PROPERTIES) return
        val receiver = expression.dispatchReceiver ?: expression.extensionReceiver ?: return
        if (!isConsumerPortType(receiver.resolvedType, context.session)) return
        if (!isInsidePortCapabilityInit(context)) return
        reporter.reportOn(expression.source, DiagnosticCatalog.PORT_READ_IN_INIT, receiverLabel(receiver))
    }
}

private fun receiverLabel(receiver: FirExpression): String =
    (receiver as? FirPropertyAccessExpression)?.calleeReference?.name?.asString() ?: "port"

private fun isInsidePortCapabilityInit(context: CheckerContext): Boolean {
    var insideInitBlock = false
    for (decl in context.containingDeclarations.asReversed()) {
        when (decl) {
            // A calls-in-place lambda such as run { ... } is still part of initialization.
            is FirAnonymousFunctionSymbol -> when (decl.invocationKind) {
                EventOccurrencesRange.EXACTLY_ONCE,
                EventOccurrencesRange.AT_LEAST_ONCE,
                EventOccurrencesRange.MORE_THAN_ONCE -> continue
                else -> return false
            }

            is FirFunctionSymbol<*> -> return false

            is FirAnonymousInitializerSymbol -> insideInitBlock = true

            is FirPropertySymbol -> if (!insideInitBlock) insideInitBlock = true

            is FirRegularClassSymbol -> {
                if (!insideInitBlock) return false
                return isSubtypeOf(decl, StructIds.PORT_CAPABILITY_FQ_NAME.asString(), context.session, HashSet())
            }

            else -> Unit
        }
    }
    return false
}

private fun isConsumerPortType(type: ConeKotlinType, session: FirSession): Boolean {
    val fq = type.classId?.asSingleFqName()?.asString() ?: return false
    if (fq == StructIds.CONSUMER_PORT_FQ_NAME.asString()) return true
    val symbol = type.toRegularClassSymbol(session) ?: return false
    return isSubtypeOf(symbol, StructIds.CONSUMER_PORT_FQ_NAME.asString(), session, HashSet())
}

private fun isSubtypeOf(
    symbol: FirRegularClassSymbol,
    targetFq: String,
    session: FirSession,
    visited: MutableSet<ClassId>,
): Boolean {
    if (!visited.add(symbol.classId)) return false
    if (symbol.classId.asSingleFqName().asString() == targetFq) return true
    for (superRef in symbol.resolvedSuperTypeRefs) {
        val superSym = superRef.coneType.toRegularClassSymbol(session) ?: continue
        if (isSubtypeOf(superSym, targetFq, session, visited)) return true
    }
    return false
}
