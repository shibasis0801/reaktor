@file:Suppress("UNCHECKED_CAST")

package dev.shibasis.reaktor.portgraph.port

import dev.shibasis.reaktor.portgraph.Unique
import dev.shibasis.reaktor.portgraph.attach.Attachable
import dev.shibasis.reaktor.portgraph.attach.Attachments
import dev.shibasis.reaktor.portgraph.traversal.Visitable
import kotlinx.atomicfu.atomic
import kotlin.js.ExperimentalJsStatic
import kotlin.js.JsExport
import kotlin.js.JsName
import kotlin.js.JsStatic
import kotlin.properties.ReadOnlyProperty
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.KTypeProjection
import kotlin.reflect.KVariance
import kotlin.reflect.typeOf

private val portRegistrationSequence = atomic(0L)

@JsExport
sealed class Port<Functionality : Any>(
    val owner: PortCapability,
    val key: Key,
    val type: Type,
) : Visitable, Attachable by Attachments() {
    val registrationOrder: Long = portRegistrationSequence.getAndIncrement()

    abstract fun isConnected(): Boolean

    @JsName("createWithStrings")
    constructor(owner: PortCapability, key: String, type: String) : this(owner, Key(key), Type(type))

    override fun toString(): String {
        val ownerId = (owner as? Unique)?.let { "${it.label} (${it.id})" } ?: "Unknown"
        return "[${this::class.simpleName}] key='${key.key}' type='${type.type}' owner='$ownerId'"
    }

    val qualifier = "Port:$key:$type"
}

private val _sequence = atomic(0)

fun KClass<*>.name(): String {
    val simple = simpleName
    if (!simple.isNullOrBlank()) return simple
    return "anonymous_${_sequence.getAndIncrement()}"
}

private fun KClass<*>.canonicalSegment(): String = name()

@PublishedApi
internal fun canonicalTypeName(kType: KType, fallbackClass: KClass<*>? = null, qualifyNested: Boolean = false): String {
    val classifier = kType.classifier
    val base = when (classifier) {
        is KClass<*> -> if (qualifyNested) classifier.canonicalSegment() else classifier.name()
        is KTypeParameter -> classifier.name
        else -> fallbackClass?.name() ?: "Any"
    }
    val arguments = kType.arguments
    val rendered = if (arguments.isEmpty()) {
        base
    } else {
        arguments.joinToString(separator = ",", prefix = "$base<", postfix = ">", transform = ::formatProjection)
    }
    return if (kType.isMarkedNullable) "$rendered?" else rendered
}

private fun formatProjection(projection: KTypeProjection): String {
    val argType = projection.type ?: return "*"
    val rendered = canonicalTypeName(argType, qualifyNested = true)
    return when (projection.variance) {
        KVariance.IN -> "in $rendered"
        KVariance.OUT -> "out $rendered"
        KVariance.INVARIANT, null -> rendered
    }
}

@JsExport
data class Key(val key: String) {
    val isBlank: Boolean get() = key.isBlank()
}

@JsExport
data class Type(val type: String, val kClass: KClass<*>? = null) {
    companion object {
        fun create(kClass: KClass<*>) = Type(kClass.name(), kClass)

        @JsExport.Ignore
        fun create(kType: KType, kClass: KClass<*>? = kType.classifier as? KClass<*>): Type =
            Type(canonicalTypeName(kType, kClass), kClass)

        @JsExport.Ignore
        inline fun <reified T> Type(): Type = create(typeOf<T>(), T::class)

        @JsExport.Ignore
        fun <T : Any> Type(value: T) = create(value::class)
    }

    override fun toString() = type
}

@JsExport
data class KeyType(val key: Key, val type: Type) {
    companion object {
        @OptIn(ExperimentalJsStatic::class)
        @JsStatic
        operator fun invoke(key: String, type: String) = KeyType(Key(key), Type(type))
    }
}

typealias PortDelegate<Port> = ReadOnlyProperty<PortCapability, Port>
