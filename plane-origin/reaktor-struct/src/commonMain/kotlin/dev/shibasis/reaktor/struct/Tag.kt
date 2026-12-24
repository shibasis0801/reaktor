package dev.shibasis.reaktor.struct

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo

/**
 * Stable wire identity for enum entries (nonnegative) and record properties (positive).
 * Every member of a tagged declaration needs a distinct tag. Never reuse a retired tag.
 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.FIELD, AnnotationTarget.PROPERTY)
@Retention(AnnotationRetention.RUNTIME)
annotation class Tag(val value: Int)

/** Explicit common-Kotlin tag table for generated or hand-written codecs, independent of enum ordinal. */
class EnumTags<E>(entries: List<Pair<Int, E>>) {
    private val byTag = entries.toMap()
    private val byValue = entries.associate { (tag, value) -> value to tag }

    init {
        require(entries.all { it.first >= 0 } && byTag.size == entries.size && byValue.size == entries.size) {
            "Enum tags and entries must be unique and nonnegative"
        }
    }

    fun encode(value: E): Int = requireNotNull(byValue[value]) { "Unknown enum entry" }
    fun decode(tag: Int): E = requireNotNull(byTag[tag]) { "Unknown enum tag $tag" }
}
