package dev.shibasis.reaktor.security

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
object CompactBytesSerializer : KSerializer<ByteArray> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("dev.shibasis.reaktor.security.CompactBytes", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: ByteArray) {
        encoder.encodeString(Base64.encode(value))
    }

    override fun deserialize(decoder: Decoder): ByteArray {
        if (decoder is JsonDecoder) {
            return when (val element = decoder.decodeJsonElement()) {
                is JsonPrimitive -> {
                    if (!element.isString) throw SerializationException("Expected Base64 string for byte array")
                    Base64.decode(element.content)
                }
                is JsonArray -> ByteArray(element.size) { index ->
                    val value = element[index].jsonPrimitive.int
                    if (value !in Byte.MIN_VALUE..Byte.MAX_VALUE) {
                        throw SerializationException("Byte element out of range: $value")
                    }
                    value.toByte()
                }
                else -> throw SerializationException("Unexpected JSON element for byte array")
            }
        }
        return Base64.decode(decoder.decodeString())
    }
}
