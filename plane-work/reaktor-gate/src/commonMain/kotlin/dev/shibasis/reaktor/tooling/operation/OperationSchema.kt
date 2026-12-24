package dev.shibasis.reaktor.tooling.operation

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

@OptIn(ExperimentalSerializationApi::class)
fun SerialDescriptor.jsonSchema(): JsonObject = schema(this, emptySet())

@OptIn(ExperimentalSerializationApi::class)
fun SerialDescriptor.subject(): String? =
    (0 until elementsCount).firstOrNull { index -> getElementAnnotations(index).any { it is Subject } }
        ?.let(::getElementName)

@OptIn(ExperimentalSerializationApi::class)
private fun schema(descriptor: SerialDescriptor, seen: Set<String>): JsonObject {
    val name = descriptor.serialName.removeSuffix("?")
    val base = when {
        name == "kotlinx.serialization.json.JsonElement" -> JsonObject(emptyMap())
        name == "kotlinx.serialization.json.JsonObject" -> type("object")
        name == "kotlinx.serialization.json.JsonArray" -> type("array")
        descriptor.isInline -> schema(descriptor.getElementDescriptor(0), seen)
        else -> shape(descriptor, name, seen)
    }
    return described(base, descriptor.annotations)
}

@OptIn(ExperimentalSerializationApi::class)
private fun shape(descriptor: SerialDescriptor, name: String, seen: Set<String>): JsonObject = when (descriptor.kind) {
    PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")

    PrimitiveKind.BOOLEAN -> type("boolean")

    PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT, PrimitiveKind.LONG -> type("integer")

    PrimitiveKind.FLOAT, PrimitiveKind.DOUBLE -> type("number")

    SerialKind.ENUM -> choices(descriptor)

    StructureKind.LIST -> buildJsonObject {
        put("type", "array")
        put("items", schema(descriptor.getElementDescriptor(0), seen))
    }

    StructureKind.MAP -> buildJsonObject {
        put("type", "object")
        put("additionalProperties", schema(descriptor.getElementDescriptor(1), seen))
    }

    StructureKind.CLASS, StructureKind.OBJECT, PolymorphicKind.SEALED -> objectShape(descriptor, name, seen)

    else -> JsonObject(emptyMap())
}

@OptIn(ExperimentalSerializationApi::class)
private fun objectShape(descriptor: SerialDescriptor, name: String, seen: Set<String>): JsonObject {
    if (name in seen) return type("object")
    val visited = seen + name
    if (descriptor.kind == PolymorphicKind.SEALED) return variants(descriptor, visited)
    return properties(descriptor, visited)
}

@OptIn(ExperimentalSerializationApi::class)
private fun choices(descriptor: SerialDescriptor): JsonObject = buildJsonObject {
    put("type", "string")
    putJsonArray("enum") {
        for (index in 0 until descriptor.elementsCount) {
            add(descriptor.getElementName(index))
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun variants(descriptor: SerialDescriptor, seen: Set<String>): JsonObject = buildJsonObject {
    val variants = descriptor.getElementDescriptor(1)
    putJsonArray("oneOf") {
        for (index in 0 until variants.elementsCount) {
            val variant = variants.getElementDescriptor(index)
            add(discriminated(properties(variant, seen + variant.serialName), variant.serialName))
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private fun properties(descriptor: SerialDescriptor, seen: Set<String>): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        for (index in 0 until descriptor.elementsCount) {
            val element = descriptor.getElementDescriptor(index)
            val annotations = descriptor.getElementAnnotations(index)
            val property = described(schema(element, seen), annotations)
            val allowsNull = annotations.filterIsInstance<Schema>().firstOrNull()?.nullable != false
            val value = if (element.isNullable && allowsNull) nullable(property) else property
            put(descriptor.getElementName(index), value)
        }
    }
    val required = (0 until descriptor.elementsCount).filterNot {
        descriptor.isElementOptional(it) || descriptor.getElementDescriptor(it).isNullable
    }.map(descriptor::getElementName)
    if (required.isNotEmpty() || descriptor.annotations.filterIsInstance<Schema>().any { it.emptyRequired }) {
        putJsonArray("required") { required.forEach { add(it) } }
    }
    put("additionalProperties", false)
}

private fun discriminated(variant: JsonObject, serialName: String): JsonObject {
    val properties = buildJsonObject {
        putJsonObject("type") { put("const", serialName) }
        (variant["properties"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
    }
    val required = listOf(JsonPrimitive("type")) + (variant["required"] as? JsonArray).orEmpty()
    return JsonObject(variant + ("properties" to properties) + ("required" to JsonArray(required)))
}

private fun nullable(property: JsonObject): JsonObject {
    val type = property["type"] as? JsonPrimitive ?: return property
    return JsonObject(property + ("type" to JsonArray(listOf(type, JsonPrimitive("null")))))
}

private fun described(schema: JsonObject, annotations: List<Annotation>): JsonObject = buildJsonObject {
    schema.forEach { (key, value) -> put(key, value) }
    annotations.filterIsInstance<Describe>().firstOrNull()?.let { put("description", it.text) }
    annotations.filterIsInstance<Schema>().firstOrNull()?.let { hints ->
        if (hints.minimum != Long.MIN_VALUE) put("minimum", hints.minimum)
        if (hints.maximum != Long.MAX_VALUE) put("maximum", hints.maximum)
        if (hints.itemsDescription.isNotEmpty() || hints.openItems) {
            putJsonObject("items") {
                (schema["items"] as? JsonObject)?.forEach { (key, value) -> put(key, value) }
                if (hints.itemsDescription.isNotEmpty()) put("description", hints.itemsDescription)
                if (hints.openItems) put("additionalProperties", true)
            }
        }
    }
}

private fun type(name: String) = buildJsonObject { put("type", name) }
