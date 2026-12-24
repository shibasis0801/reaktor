package dev.shibasis.reaktor.work.graph

import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf

/** Path copying is bounded by trie depth, independent of the highest allocated slot. */
class Column<T : Any> private constructor(private val values: PersistentMap<Int, T>) {
    constructor() : this(persistentHashMapOf())

    operator fun get(index: Int): T? = values[index]

    fun with(updates: Map<Int, T?>): Column<T> {
        if (updates.isEmpty()) return this
        val next = values.builder()
        for ((index, value) in updates) {
            if (value == null) next.remove(index) else next[index] = value
        }
        return Column(next.build())
    }

    fun entries(): Sequence<Pair<Int, T>> = values.keys.sorted().asSequence().map { it to values.getValue(it) }
}

class PredicateSet {
    private var words = LongArray(4)

    fun add(predicate: Predicate) {
        val word = predicate.index ushr 6
        if (word >= words.size) words = words.copyOf(maxOf(word + 1, words.size * 2))
        words[word] = words[word] or (1L shl predicate.index)
    }

    operator fun contains(predicate: Predicate): Boolean {
        val word = predicate.index ushr 6
        return word < words.size && words[word] and (1L shl predicate.index) != 0L
    }

    fun addAll(other: PredicateSet) {
        if (other.words.size > words.size) words = words.copyOf(other.words.size)
        for (index in other.words.indices) words[index] = words[index] or other.words[index]
    }

    fun predicates(): Sequence<Predicate> = sequence {
        for ((word, value) in words.withIndex()) {
            var bits = value
            while (bits != 0L) {
                yield(Predicate(word * 64 + bits.countTrailingZeroBits()))
                bits = bits and (bits - 1)
            }
        }
    }

    fun isEmpty(): Boolean = words.all { it == 0L }

    fun copy(): PredicateSet = PredicateSet().also { it.words = words.copyOf() }

    fun toSet(): Set<Predicate> = predicates().toSet()
}
