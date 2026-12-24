@file:OptIn(org.jetbrains.kotlin.fir.declarations.DirectDeclarationsAccess::class)

package dev.shibasis.reaktor.compiler.plugin.checkers

import dev.shibasis.reaktor.compiler.plugin.struct.StructIds
import org.jetbrains.kotlin.KtFakeSourceElementKind
import org.jetbrains.kotlin.KtSourceElement
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.diagnostics.DiagnosticReporter
import org.jetbrains.kotlin.diagnostics.reportOn
import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.MppCheckerKind
import org.jetbrains.kotlin.fir.analysis.checkers.context.CheckerContext
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirRegularClassChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.declarations.FirRegularClass
import org.jetbrains.kotlin.fir.declarations.evaluateAs
import org.jetbrains.kotlin.fir.declarations.primaryConstructorIfAny
import org.jetbrains.kotlin.fir.declarations.utils.isInlineOrValue
import org.jetbrains.kotlin.fir.declarations.utils.modality
import org.jetbrains.kotlin.fir.expressions.FirAnnotation
import org.jetbrains.kotlin.fir.expressions.FirFunctionCall
import org.jetbrains.kotlin.fir.expressions.FirLiteralExpression
import org.jetbrains.kotlin.fir.references.toResolvedCallableSymbol
import org.jetbrains.kotlin.fir.resolve.toRegularClassSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirEnumEntrySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirPropertySymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol
import org.jetbrains.kotlin.fir.types.ConeKotlinType
import org.jetbrains.kotlin.fir.types.ConeKotlinTypeProjection
import org.jetbrains.kotlin.fir.types.ConeStarProjection
import org.jetbrains.kotlin.fir.types.FirTypeProjectionWithVariance
import org.jetbrains.kotlin.fir.types.classId
import org.jetbrains.kotlin.fir.types.coneType
import org.jetbrains.kotlin.fir.types.isMarkedNullable
import org.jetbrains.kotlin.name.ClassId

internal object StructShapeChecker : FirRegularClassChecker(MppCheckerKind.Common) {
    private val SUPPORTED_SCALARS = setOf(
        "kotlin.Boolean",
        "kotlin.Byte",
        "kotlin.Short",
        "kotlin.Int",
        "kotlin.Long",
        "kotlin.UByte",
        "kotlin.UShort",
        "kotlin.UInt",
        "kotlin.ULong",
        "kotlin.Float",
        "kotlin.Double",
        "kotlin.String",
        "kotlin.ByteArray",
        "kotlin.time.Duration",
        "kotlin.uuid.Uuid",
        StructIds.STRUCT_FQ_NAME.asString(),
    )

    private val COLLECTION_FQ_NAMES = setOf(
        "kotlin.collections.List",
        "kotlin.collections.MutableList",
        "kotlin.collections.Set",
        "kotlin.collections.MutableSet",
    )

    private val STRUCT_MARKER_FQ_NAMES = setOf(
        StructIds.STRUCT_FQ_NAME,
        StructIds.INTERNED_STRUCT_FQ_NAME,
        StructIds.TILED_STRUCT_FQ_NAME,
        StructIds.STRUCT_BLOCK_CLASS_ID.asSingleFqName(),
    )

    private val MAP_FQ_NAMES = setOf(
        "kotlin.collections.Map",
        "kotlin.collections.MutableMap",
    )

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(declaration: FirRegularClass) {
        val symbol = declaration.symbol
        if (!isConcreteStruct(symbol, context.session)) return
        val ctor = declaration.primaryConstructorIfAny(context.session)
        if (ctor == null) {
            reporter.reportOn(
                declaration.source,
                DiagnosticCatalog.STRUCT_MISSING_PRIMARY_CTOR,
                declaration.name.asString(),
            )
            return
        }
        val propNames = symbol.declarationSymbols
            .filterIsInstance<FirPropertySymbol>()
            .filter { it.source?.kind == KtFakeSourceElementKind.PropertyFromParameter }
            .mapTo(HashSet()) { it.name.asString() }
        val checkedEnums = HashSet<ClassId>()
        for (param in ctor.valueParameterSymbols) {
            val paramName = param.name.asString()
            if (paramName !in propNames) {
                reporter.reportOn(
                    param.source ?: declaration.source,
                    DiagnosticCatalog.STRUCT_NON_PROPERTY_PARAM,
                    declaration.name.asString(),
                    paramName,
                )
                continue
            }
            validateFieldType(
                owner = declaration,
                source = param.source ?: declaration.source,
                fieldName = paramName,
                type = param.resolvedReturnType,
                checkedEnums = checkedEnums,
            )
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateFieldType(
        owner: FirRegularClass,
        source: KtSourceElement?,
        fieldName: String,
        type: ConeKotlinType,
        checkedEnums: MutableSet<ClassId>,
        embedded: Boolean = true,
    ) {
        val classId = type.classId
        if (classId == null) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD, fieldName, type.toString())
            return
        }
        val fq = classId.asSingleFqName().asString()
        if (fq in SUPPORTED_SCALARS) return
        if (fq in COLLECTION_FQ_NAMES) {
            validateCollectionType(owner, source, fieldName, type, checkedEnums)
            return
        }
        if (fq in MAP_FQ_NAMES) {
            validateMapType(owner, source, fieldName, type, checkedEnums)
            return
        }
        val target = type.toRegularClassSymbol(context.session)
        if (target == null) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD, fieldName, fq)
            return
        }
        if (embedded && !type.isMarkedNullable && embeds(target, owner.symbol, context.session, hashSetOf())) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_VALUE_CYCLE, fieldName)
            return
        }
        validateResolvedTarget(source, fieldName, fq, target, checkedEnums)
    }

    /** Only non-null value edges require an inline layout. Recursive references remain legal. */
    private fun embeds(
        current: FirRegularClassSymbol,
        owner: FirRegularClassSymbol,
        session: FirSession,
        seen: MutableSet<ClassId>,
    ): Boolean {
        if (current == owner) return true
        if (current.classKind != ClassKind.CLASS || current.modality == Modality.SEALED || !seen.add(current.classId)) {
            return false
        }
        val ctor = current.primaryConstructorIfAny(session) ?: return false
        return ctor.valueParameterSymbols.any { parameter ->
            val type = parameter.resolvedReturnType
            val fq = type.classId?.asSingleFqName()?.asString()
            if (type.isMarkedNullable || fq in SUPPORTED_SCALARS || fq in COLLECTION_FQ_NAMES || fq in MAP_FQ_NAMES) {
                return@any false
            }
            type.toRegularClassSymbol(session)?.let { embeds(it, owner, session, seen) } == true
        }
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateResolvedTarget(
        source: KtSourceElement?,
        fieldName: String,
        fq: String,
        target: FirRegularClassSymbol,
        checkedEnums: MutableSet<ClassId>,
    ) {
        when {
            target.classKind == ClassKind.ENUM_CLASS -> validateEnumTags(source, target, checkedEnums)

            isSupportedWireTarget(target, context.session) -> Unit

            else -> reporter.reportOn(source, DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD, fieldName, fq)
        }
    }

    private fun isSupportedWireTarget(target: FirRegularClassSymbol, session: FirSession): Boolean =
        target.isInlineOrValue ||
            target.modality == Modality.SEALED ||
            target.classKind == ClassKind.OBJECT ||
            (target.classKind == ClassKind.CLASS && target.modality != Modality.ABSTRACT &&
                target.primaryConstructorIfAny(session) != null)

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateCollectionType(
        owner: FirRegularClass,
        source: KtSourceElement?,
        fieldName: String,
        type: ConeKotlinType,
        checkedEnums: MutableSet<ClassId>,
    ) {
        val arg = type.typeArguments.firstOrNull()
        val elemType = (arg as? ConeKotlinTypeProjection)?.type
        if (arg is ConeStarProjection || elemType == null || elemType.isMarkedNullable) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD, fieldName, type.toString())
            return
        }
        validateFieldType(owner, source, "$fieldName[]", elemType, checkedEnums, embedded = false)
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateMapType(
        owner: FirRegularClass,
        source: KtSourceElement?,
        fieldName: String,
        type: ConeKotlinType,
        checkedEnums: MutableSet<ClassId>,
    ) {
        val keyArg = type.typeArguments.getOrNull(0) as? ConeKotlinTypeProjection
        val valArg = type.typeArguments.getOrNull(1) as? ConeKotlinTypeProjection
        val keyType = keyArg?.type
        val valType = valArg?.type
        if (keyType == null || valType == null || keyType.isMarkedNullable || valType.isMarkedNullable) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_UNSUPPORTED_FIELD, fieldName, type.toString())
            return
        }
        validateFieldType(owner, source, "$fieldName.key", keyType, checkedEnums)
        validateFieldType(owner, source, "$fieldName.value", valType, checkedEnums, embedded = false)
    }

    context(context: CheckerContext, reporter: DiagnosticReporter)
    private fun validateEnumTags(
        source: KtSourceElement?,
        enumSymbol: FirRegularClassSymbol,
        checkedEnums: MutableSet<ClassId>,
    ) {
        if (!checkedEnums.add(enumSymbol.classId)) return
        val entries = enumSymbol.declarationSymbols.filterIsInstance<FirEnumEntrySymbol>()
        if (entries.isEmpty()) return
        val tags = entries.map { entry -> entry to extractTagValue(entry.resolvedAnnotationsWithArguments) }
        if (tags.all { it.second == null }) {
            reporter.reportOn(source, DiagnosticCatalog.STRUCT_ENUM_MISSING_TAG, enumSymbol.name.asString())
            return
        }
        val seen = HashSet<Int>()
        for ((entry, tag) in tags) {
            when {
                tag == null -> reporter.reportOn(
                    source,
                    DiagnosticCatalog.STRUCT_ENUM_INCOMPLETE_TAG,
                    enumSymbol.name.asString(),
                    entry.name.asString(),
                )

                tag < 0 -> reporter.reportOn(
                    source,
                    DiagnosticCatalog.STRUCT_ENUM_NEGATIVE_TAG,
                    enumSymbol.name.asString(),
                    entry.name.asString(),
                )

                !seen.add(tag) -> reporter.reportOn(
                    source,
                    DiagnosticCatalog.STRUCT_ENUM_DUPLICATE_TAG,
                    enumSymbol.name.asString(),
                    tag.toString(),
                )
            }
        }
    }

    context(context: CheckerContext)
    private fun extractTagValue(annotations: List<FirAnnotation>): Int? {
        val tag = annotations.firstOrNull { it.annotationTypeRef.coneType.classId == StructIds.TAG_CLASS_ID }
        val argument = tag?.argumentMapping?.mapping?.values?.firstOrNull() ?: return null
        return (argument.evaluateAs<FirLiteralExpression>(context.session)?.value as? Number)?.toInt()
    }

    private fun isConcreteStruct(symbol: FirRegularClassSymbol, session: FirSession): Boolean {
        val fq = symbol.classId.asSingleFqName()
        if (fq in STRUCT_MARKER_FQ_NAMES) return false
        if (symbol.classKind != ClassKind.CLASS) return false
        if (symbol.modality == Modality.ABSTRACT || symbol.modality == Modality.SEALED) return false
        return implementsStruct(symbol, session, HashSet())
    }

    private fun implementsStruct(
        symbol: FirRegularClassSymbol,
        session: FirSession,
        visited: MutableSet<ClassId>,
    ): Boolean {
        if (!visited.add(symbol.classId)) return false
        return symbol.resolvedSuperTypeRefs.any { superRef ->
            val superId = superRef.coneType.classId
            superId == StructIds.STRUCT_CLASS_ID ||
                superRef.coneType.toRegularClassSymbol(session)?.let { implementsStruct(it, session, visited) } == true
        }
    }
}

internal object StructCallChecker : FirFunctionCallChecker(MppCheckerKind.Common) {
    private val ABSTRACT_FORBIDDEN_METHODS = setOf("codec", "encodeList", "decodeList")

    context(context: CheckerContext, reporter: DiagnosticReporter)
    override fun check(expression: FirFunctionCall) {
        val callee = expression.calleeReference.toResolvedCallableSymbol() ?: return
        val ownerId = callee.callableId?.classId ?: return
        if (ownerId != StructIds.STRUCT_COMPANION_CLASS_ID) return
        val methodName = callee.name.asString()
        if (methodName !in ABSTRACT_FORBIDDEN_METHODS) return
        val typeArg = expression.typeArguments.firstOrNull() ?: return
        val coneType = (typeArg as? FirTypeProjectionWithVariance)?.typeRef?.coneType ?: return
        if (coneType.classId == StructIds.STRUCT_CLASS_ID) {
            reporter.reportOn(expression.source, DiagnosticCatalog.STRUCT_ABSTRACT_TYPE_ARG, methodName)
        }
    }
}
