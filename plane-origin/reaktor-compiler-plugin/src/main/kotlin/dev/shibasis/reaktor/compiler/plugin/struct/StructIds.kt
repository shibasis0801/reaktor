package dev.shibasis.reaktor.compiler.plugin.struct

import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

internal object StructIds {
    val STRUCT_PKG = FqName("dev.shibasis.reaktor.struct")
    val STRUCT_DYNAMIC_PKG = FqName("dev.shibasis.reaktor.struct.dynamic")
    val STRUCT_WIRE_PKG = FqName("dev.shibasis.reaktor.struct.wire")
    val STRUCT_SCHEMA_PKG = FqName("dev.shibasis.reaktor.struct.schema")
    val SERVICE_CONTRACT_PKG = FqName("dev.shibasis.reaktor.service.contract")

    val STRUCT_FQ_NAME = FqName("dev.shibasis.reaktor.struct.Struct")
    val INTERNED_STRUCT_FQ_NAME = FqName("dev.shibasis.reaktor.struct.InternedStruct")
    val TILED_STRUCT_FQ_NAME = FqName("dev.shibasis.reaktor.struct.TiledStruct")
    val TAG_FQ_NAME = FqName("dev.shibasis.reaktor.struct.Tag")
    val TAG_CLASS_ID = ClassId(STRUCT_PKG, Name.identifier("Tag"))

    val PORT_PKG = FqName("dev.shibasis.reaktor.portgraph.port")
    val CONSUMER_PORT_FQ_NAME = FqName("dev.shibasis.reaktor.portgraph.port.ConsumerPort")
    val PORT_CAPABILITY_FQ_NAME = FqName("dev.shibasis.reaktor.portgraph.port.PortCapability")

    val EFFECT_FQ_NAME = FqName("dev.shibasis.reaktor.service.contract.Effect")
    val MCP_EXPOSURE_FQ_NAME = FqName("dev.shibasis.reaktor.service.contract.McpExposure")

    val STRUCT_CLASS_ID = ClassId(STRUCT_PKG, Name.identifier("Struct"))
    val STRUCT_COMPANION_CLASS_ID = STRUCT_CLASS_ID.createNestedClassId(Name.identifier("Companion"))
    val STRUCT_CODEC_CLASS_ID = ClassId(STRUCT_PKG, Name.identifier("StructCodec"))
    val STRUCT_CODEC_RUNTIME_CLASS_ID = ClassId(STRUCT_PKG, Name.identifier("StructCodecRuntime"))
    val STRUCT_BLOCK_CLASS_ID = ClassId(STRUCT_DYNAMIC_PKG, Name.identifier("StructBlock"))
    val BLOCK_BUILDER_CLASS_ID = ClassId(STRUCT_WIRE_PKG, Name.identifier("BlockBuilder"))
    val FIELD_DEF_CLASS_ID = ClassId(STRUCT_SCHEMA_PKG, Name.identifier("FieldDef"))
    val SHAPE_DEF_CLASS_ID = ClassId(STRUCT_SCHEMA_PKG, Name.identifier("ShapeDef"))

    val SERVICE_PKG = FqName("dev.shibasis.reaktor.service")
    val SERVICE_CLASS_ID = ClassId(SERVICE_CONTRACT_PKG, Name.identifier("Service"))
    val ROUTE_CLASS_ID = ClassId(SERVICE_CONTRACT_PKG, Name.identifier("Route"))
    val HTTP_METHOD_CLASS_ID = ClassId(SERVICE_PKG, Name.identifier("HttpMethod"))
    val BINARY_CODEC_CLASS_ID = ClassId(SERVICE_CONTRACT_PKG, Name.identifier("BinaryCodec"))
    val BINARY_CODEC_COMPANION_CLASS_ID = BINARY_CODEC_CLASS_ID.createNestedClassId(Name.identifier("Companion"))
    val UNIT_BINARY_CODEC_CLASS_ID = ClassId(SERVICE_CONTRACT_PKG, Name.identifier("UnitBinaryCodec"))

    val JVM_RECORD_FQ_NAME = FqName("kotlin.jvm.JvmRecord")
    val JVM_RECORD_CLASS_ID = ClassId(FqName("kotlin.jvm"), Name.identifier("JvmRecord"))
    val JAVA_LANG_RECORD_CLASS_ID = ClassId(FqName("java.lang"), Name.identifier("Record"))
    val ANDROID_OS_BUILD_CLASS_ID = ClassId(FqName("android.os"), Name.identifier("Build"))

    val STR16_PACKAGE = FqName("dev.shibasis.reaktor.struct.memory")
    val STR16_EQ_WORDS = CallableId(STR16_PACKAGE, FqName("Str16"), Name.identifier("eqWords"))
    val STR16_EQ_WORDS_32 = CallableId(STR16_PACKAGE, FqName("Str16"), Name.identifier("eqWords32"))
}
