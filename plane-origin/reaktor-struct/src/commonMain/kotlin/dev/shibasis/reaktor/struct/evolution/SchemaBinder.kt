package dev.shibasis.reaktor.struct.evolution

import dev.shibasis.reaktor.struct.schema.CanonicalShapes
import dev.shibasis.reaktor.struct.schema.FieldDef
import dev.shibasis.reaktor.struct.schema.RsError
import dev.shibasis.reaktor.struct.schema.ShapeDef
import dev.shibasis.reaktor.struct.schema.referencesShape
import dev.shibasis.reaktor.struct.spec.RsStatus
import dev.shibasis.reaktor.struct.spec.SlotKind

enum class ConvertOp {
    DIRECT,
    ABSENT,
    WIDEN_I8_TO_I16,
    WIDEN_I8_TO_I32,
    WIDEN_I8_TO_I64,
    WIDEN_I16_TO_I32,
    WIDEN_I16_TO_I64,
    WIDEN_I32_TO_I64,
    WIDEN_U8_TO_U16,
    WIDEN_U8_TO_U32,
    WIDEN_U8_TO_U64,
    WIDEN_U16_TO_U32,
    WIDEN_U16_TO_U64,
    WIDEN_U32_TO_U64,
    WIDEN_F32_TO_F64,
}

data class BindFieldSlot(
    val name: String,
    val producerOffset: Int,
    val producerPresence: Int,
    val producerKind: SlotKind,
    val op: ConvertOp,
)

data class BindPlan(
    val identical: Boolean,
    val producerRowSize: Int,
    val producerPresenceOffset: Int,
    val slots: List<BindFieldSlot>,
)

object SchemaBinder {
    fun bind(
        producerShapes: List<ShapeDef>,
        producerShapeId: Int,
        consumerShapes: List<ShapeDef>,
        consumerShapeId: Int,
        visited: MutableSet<Long> = HashSet(),
    ): Pair<BindPlan?, RsError> {
        val scratch = if (visited.isEmpty()) visited else HashSet<Long>()
        return Binding(producerShapes, consumerShapes, scratch).resolve(producerShapeId, consumerShapeId)
    }
}

private class Binding(
    private val producerShapes: List<ShapeDef>,
    private val consumerShapes: List<ShapeDef>,
    private val visited: MutableSet<Long>,
) {
    /** Recursion markers belong to a single resolution, never to a later revision with reused shape IDs. */
    fun resolve(producerId: Int, consumerId: Int): Pair<BindPlan?, RsError> {
        return try {
            bind(producerId, consumerId)
        } finally {
            visited.clear()
        }
    }

    private fun bind(producerId: Int, consumerId: Int): Pair<BindPlan?, RsError> {
        if (producerId !in 1..producerShapes.size || consumerId !in 1..consumerShapes.size) {
            return null to mismatch(message = "Invalid shape id")
        }
        val producer = producerShapes[producerId - 1]
        val pairKey = (producerId.toLong() shl 16) or consumerId.toLong()
        if (!visited.add(pairKey)) {
            return BindPlan(false, producer.rowSize, producer.presenceOffset, emptyList()) to RsError.OK
        }

        val consumer = consumerShapes[consumerId - 1]
        if (producer.isUnion != consumer.isUnion) return null to mismatch(message = "Shape kind changed")
        val producerDescription = CanonicalShapes.encodeDescription(producerShapes, producerId)
        val consumerDescription = CanonicalShapes.encodeDescription(consumerShapes, consumerId)
        if (producerDescription.contentEquals(consumerDescription)) {
            val slots = consumer.fields.map {
                BindFieldSlot(it.name, it.offset, it.presence, it.kind, ConvertOp.DIRECT)
            }
            return BindPlan(true, producer.rowSize, producer.presenceOffset, slots) to RsError.OK
        }

        if (consumer.isUnion) {
            val err = bindUnion(producer, consumer)
            if (!err.ok) return null to err
            return BindPlan(false, producer.rowSize, 0, emptyList()) to RsError.OK
        }

        val producerFields = producer.fields.associateBy { it.name }
        val slots = ArrayList<BindFieldSlot>(consumer.fields.size)
        for (field in consumer.fields) {
            val err = bindField(producerFields[field.name], field, slots)
            if (!err.ok) return null to err
        }
        return BindPlan(false, producer.rowSize, producer.presenceOffset, slots) to RsError.OK
    }

    private fun bindUnion(producer: ShapeDef, consumer: ShapeDef): RsError {
        if (!producer.isUnion) return mismatch(message = "Expected UNION shape '${consumer.name}'")
        val consumerArms = consumer.fields.associateBy { it.name }
        for (producerArm in producer.fields) {
            val name = producerArm.name
            val consumerArm = consumerArms[name]
                ?: return mismatch(name, "Producer union variant '$name' unknown to consumer")
            val (_, err) = bind(producerArm.aux, consumerArm.aux)
            if (!err.ok) return err
        }
        return RsError.OK
    }

    private fun bindField(producer: FieldDef?, consumer: FieldDef, slots: MutableList<BindFieldSlot>): RsError {
        val name = consumer.name
        val optional = (consumer.presence and 0x7FFF) != 0
        if (producer == null) {
            if (!optional) return mismatch(name, "Missing required field '$name'")
            slots.add(BindFieldSlot(name, 0, 0, SlotKind.NONE, ConvertOp.ABSENT))
            return RsError.OK
        }
        if ((producer.presence and 0x7FFF) != 0 && !optional) {
            return mismatch(name, "Field '$name' is optional in block but required by reader")
        }
        val op = resolveConvert(producer.kind, consumer.kind)
            ?: return mismatch(name, "Incompatible kind for '$name'")
        when (consumer.kind) {
            SlotKind.ARRAY, SlotKind.MAP -> if (producer.elemKind != consumer.elemKind) return mismatch(name)
            SlotKind.FIXED_ARRAY -> if (producer.elemKind != consumer.elemKind || producer.aux != consumer.aux) {
                return mismatch(name, "Fixed array type or length changed")
            }
            else -> Unit
        }
        if (consumer.referencesShape) {
            val (_, err) = bind(producer.aux, consumer.aux)
            if (!err.ok) return err
        }
        slots.add(BindFieldSlot(name, producer.offset, producer.presence, producer.kind, op))
        return RsError.OK
    }
}

private fun mismatch(fieldName: String = "", message: String = ""): RsError =
    RsError(RsStatus.ERR_SCHEMA_MISMATCH, fieldName = fieldName, message = message)

private fun resolveConvert(producer: SlotKind, consumer: SlotKind): ConvertOp? {
    if (producer == consumer) return ConvertOp.DIRECT
    return when (producer) {
        SlotKind.I8, SlotKind.I16, SlotKind.I32 -> widenSigned(producer, consumer)
        SlotKind.U8, SlotKind.U16, SlotKind.U32 -> widenUnsigned(producer, consumer)
        SlotKind.F32 -> if (consumer == SlotKind.F64) ConvertOp.WIDEN_F32_TO_F64 else null
        else -> null
    }
}

private fun widenI8(consumer: SlotKind): ConvertOp? = when (consumer) {
    SlotKind.I16 -> ConvertOp.WIDEN_I8_TO_I16
    SlotKind.I32 -> ConvertOp.WIDEN_I8_TO_I32
    SlotKind.I64 -> ConvertOp.WIDEN_I8_TO_I64
    else -> null
}

private fun widenU8(consumer: SlotKind): ConvertOp? = when (consumer) {
    SlotKind.U16 -> ConvertOp.WIDEN_U8_TO_U16
    SlotKind.U32 -> ConvertOp.WIDEN_U8_TO_U32
    SlotKind.U64 -> ConvertOp.WIDEN_U8_TO_U64
    else -> null
}

private fun widenSigned(producer: SlotKind, consumer: SlotKind): ConvertOp? = when (producer) {
    SlotKind.I8 -> widenI8(consumer)

    SlotKind.I16 -> when (consumer) {
        SlotKind.I32 -> ConvertOp.WIDEN_I16_TO_I32
        SlotKind.I64 -> ConvertOp.WIDEN_I16_TO_I64
        else -> null
    }

    SlotKind.I32 -> if (consumer == SlotKind.I64) ConvertOp.WIDEN_I32_TO_I64 else null

    else -> null
}

private fun widenUnsigned(producer: SlotKind, consumer: SlotKind): ConvertOp? = when (producer) {
    SlotKind.U8 -> widenU8(consumer)

    SlotKind.U16 -> when (consumer) {
        SlotKind.U32 -> ConvertOp.WIDEN_U16_TO_U32
        SlotKind.U64 -> ConvertOp.WIDEN_U16_TO_U64
        else -> null
    }

    SlotKind.U32 -> if (consumer == SlotKind.U64) ConvertOp.WIDEN_U32_TO_U64 else null

    else -> null
}
