package dev.shibasis.reaktor.struct.schema

import dev.shibasis.reaktor.struct.spec.StructSpec

/** Fixed-width ASCII keys keep numeric order in the existing unsigned UTF-8 field directory. */
fun fieldKey(tag: Int): String {
    require(tag > 0) { "Field tags are positive 31-bit integers" }
    return "#" + tag.toString(16).padStart(8, '0')
}

/** Names are local labels. Only the tag participates in identity, ordering and evolution. */
fun taggedShape(
    name: String,
    fields: List<Pair<Int, FieldDef>>,
    shapes: List<ShapeDef> = emptyList(),
): ShapeDef {
    var optional = 0
    val ordered = fields.sortedBy { it.first }.mapTo(mutableListOf()) { (tag, field) ->
        require(field.presence in 0..65535)
        val bit = if (field.presence and 0x7fff == 0) 0 else ++optional
        require(optional <= StructSpec.MAX_OPTIONAL_FIELDS)
        field.copy(name = fieldKey(tag), presence = (field.presence and 0x8000) or bit)
    }
    return ShapeDef(name = name, fields = ordered).also { it.finalizeLayout(shapes) }
}

/** Reject aliases before hashing or narrowing any component of a description to u16. */
internal fun ShapeDef.validateDeclaration() {
    require(name.encodeToByteArray(throwOnInvalidSequence = true).size <= 65535)
    require(fields.size <= StructSpec.MAX_FIELDS_PER_SHAPE)
    require(alignment in 1..StructSpec.MAX_ALIGN && alignment and (alignment - 1) == 0)
    val names = HashSet<String>()
    val optional = HashSet<Int>()
    for (field in fields) {
        require(field.name.encodeToByteArray(throwOnInvalidSequence = true).size in 1..65535)
        require(names.add(field.name)) { "Duplicate wire field ${field.name}" }
        require(field.aux in 0..65535 && field.presence in 0..65535)
        val bit = field.presence and 0x7fff
        require(bit == 0 || optional.add(bit)) { "Duplicate presence bit" }
    }
    require(optional.all { it <= optional.size }) { "Presence bits must be contiguous" }
}
