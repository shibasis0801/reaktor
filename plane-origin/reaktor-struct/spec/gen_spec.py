#!/usr/bin/env python3
"""Generate bit-exact C++23, KMM, and KSP wire constants from spec/rev4.spec.json."""

import argparse
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PLANE_ORIGIN = os.path.dirname(ROOT)
SPEC_PATH = os.path.join(ROOT, "spec", "rev4.spec.json")
CPP_OUT = os.path.join(ROOT, "src", "commonMain", "cpp", "include", "reaktor_struct", "spec.hpp")
KMM_OUT = os.path.join(
    ROOT, "src", "commonMain", "kotlin", "dev", "shibasis", "reaktor", "struct", "spec", "SpecGenerated.kt"
)
KSP_OUT = os.path.join(
    PLANE_ORIGIN, "reaktor-ksp", "src", "main", "kotlin", "dev", "shibasis", "reaktor", "ksp", "struct", "StructWireSpec.kt"
)


def load_spec():
    with open(SPEC_PATH, "r", encoding="utf-8") as f:
        return json.load(f)


def gen_cpp(s):
    lines = [
        "// AUTO-GENERATED FROM spec/rev4.spec.json — DO NOT EDIT BY HAND.",
        "#pragma once",
        "#include <cstdint>",
        "#include <cstddef>",
        "",
        "namespace reaktor::struct_v4::spec {",
        "",
        "inline constexpr char MAGIC_ASCII[8] = {'R','K','S','T','R','U','C','T'};",
        "inline constexpr char SHAPE_DESC_MAGIC[4] = {'R','S','D','1'};",
        "inline constexpr char DELTA_MAGIC[8] = {'R','S','D','L','T','A','0','1'};",
        f'inline constexpr uint16_t MAJOR_VERSION = {s["major_version"]};',
        f'inline constexpr uint16_t MINOR_VERSION = {s["minor_version"]};',
        f'inline constexpr uint32_t ALIGN_UNIT = {s["alignment_unit_bytes"]};',
        f'inline constexpr uint32_t MAX_ALIGN = {s["max_alignment_bytes"]};',
        f'inline constexpr uint64_t MAX_IMAGE_BYTES = {s["max_image_bytes"]}ULL;',
        f'inline constexpr uint32_t MAX_SHAPES = {s["max_shapes"]};',
        f'inline constexpr uint32_t MAX_FIELDS_PER_SHAPE = {s["max_fields_per_shape"]};',
        f'inline constexpr uint32_t MAX_OPTIONAL_FIELDS = {s["max_optional_fields"]};',
        f'inline constexpr uint32_t STR_INLINE_MAX = {s["str_inline_max_bytes"]};',
        f'inline constexpr uint32_t STR_PREFIX_BYTES = {s["str_prefix_bytes"]};',
        f'inline constexpr uint32_t ANY_STR_INLINE_MAX = {s["any_str_inline_max_bytes"]};',
        f'inline constexpr uint32_t ANY_STR_PREFIX_BYTES = {s["any_str_prefix_bytes"]};',
        f'inline constexpr uint32_t SEQLOCK_STRIPE_BYTES = {s["seqlock_stripe_bytes"]};',
        f'inline constexpr uint32_t SEQLOCK_SLOT_STRIDE = {s["seqlock_slot_stride_bytes"]};',
        f'inline constexpr uint32_t TILED_ROWS_PER_TILE = {s["tiled_rows_per_tile"]};',
        "",
        "// Block header offsets (64 bytes)",
    ]
    for k, v in s["header"].items():
        lines.append(f"inline constexpr uint32_t HDR_{k.upper()} = {v};")
    lines.append("")
    lines.append("// Shape header offsets (32 bytes)")
    for k, v in s["shape_header"].items():
        lines.append(f"inline constexpr uint32_t SHAPE_{k.upper()} = {v};")
    lines.append("")
    lines.append("// Field entry offsets (16 bytes)")
    for k, v in s["field_entry"].items():
        lines.append(f"inline constexpr uint32_t FIELD_{k.upper()} = {v};")
    lines.append("")
    lines.append("// Array header offsets (8 bytes immediately before element 0)")
    for k, v in s["array_header"].items():
        lines.append(f"inline constexpr uint32_t ARR_{k.upper()} = {v};")
    lines.append("")
    lines.append("// Feature bits")
    known_mask = 0
    for k, v in s["feature_bits"].items():
        if k in s["implemented_feature_bits"]:
            known_mask |= v
        lines.append(f"inline constexpr uint32_t FEAT_{k} = {v}u;")
    lines.append(f"inline constexpr uint32_t FEAT_KNOWN_MASK = {known_mask}u;")
    lines.append("")
    lines.append("// Shape flags")
    shape_flags_mask = 0
    for k, v in s["shape_flags"].items():
        shape_flags_mask |= v
        lines.append(f"inline constexpr uint8_t SFLAG_{k} = {v}u;")
    lines.append(f"inline constexpr uint8_t SFLAG_KNOWN_MASK = {shape_flags_mask}u;")
    lines.append("")
    lines.append("enum class Kind : uint8_t {")
    for k in s["kinds"]:
        lines.append(f'    {k["name"]} = {k["code"]},')
    lines.append("};")
    lines.append("")
    lines.append("inline constexpr uint32_t kind_fixed_size(Kind k) noexcept {")
    lines.append("    switch (k) {")
    for k in s["kinds"]:
        lines.append(f'        case Kind::{k["name"]}: return {k["size"]};')
    lines.append("        default: return 0;")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    lines.append("inline constexpr uint32_t kind_fixed_align(Kind k) noexcept {")
    lines.append("    switch (k) {")
    for k in s["kinds"]:
        lines.append(f'        case Kind::{k["name"]}: return {k["align"]};')
    lines.append("        default: return 0;")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    lines.append("inline constexpr bool kind_is_scalar(Kind k) noexcept {")
    lines.append("    uint8_t c = static_cast<uint8_t>(k);")
    lines.append("    return c >= 1 && c <= 11;")
    lines.append("}")
    lines.append("")
    lines.append("enum class Status : int32_t {")
    for st in s["status_codes"]:
        lines.append(f'    {st["name"]} = {st["code"]},')
    lines.append("};")
    lines.append("")
    lines.append("inline constexpr const char* status_name(Status s) noexcept {")
    lines.append("    switch (s) {")
    for st in s["status_codes"]:
        lines.append(f'        case Status::{st["name"]}: return "{st["name"]}";')
    lines.append('        default: return "UNKNOWN";')
    lines.append("    }")
    lines.append("}")
    lines.append("")
    lines.append("} // namespace reaktor::struct_v4::spec")
    return "\n".join(lines) + "\n"


def gen_kmm(s):
    lines = [
        "// AUTO-GENERATED FROM spec/rev4.spec.json — DO NOT EDIT BY HAND.",
        "package dev.shibasis.reaktor.struct.spec",
        "",
        '// Generated codecs reference this public ABI name.',
        '@Suppress("RedundantPackagePrefix")',
        "object StructSpec {",
        f'    const val SPEC_VERSION: String = "{s["spec_version"]}"',
        "    val MAGIC_BYTES: ByteArray = byteArrayOf(82, 75, 83, 84, 82, 85, 67, 84) // RKSTRUCT",
        "    val SHAPE_DESC_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 49) // RSD1",
        "    val DELTA_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 76, 84, 65, 48, 49) // RSDLTA01",
        f'    const val MAJOR_VERSION: Int = {s["major_version"]}',
        f'    const val MINOR_VERSION: Int = {s["minor_version"]}',
        f'    const val ALIGN_UNIT: Int = {s["alignment_unit_bytes"]}',
        f'    const val MAX_ALIGN: Int = {s["max_alignment_bytes"]}',
        f'    const val MAX_IMAGE_BYTES: Long = {s["max_image_bytes"]}L',
        f'    const val MAX_SHAPES: Int = {s["max_shapes"]}',
        f'    const val MAX_FIELDS_PER_SHAPE: Int = {s["max_fields_per_shape"]}',
        f'    const val MAX_OPTIONAL_FIELDS: Int = {s["max_optional_fields"]}',
        f'    const val STR_INLINE_MAX: Int = {s["str_inline_max_bytes"]}',
        f'    const val STR_PREFIX_BYTES: Int = {s["str_prefix_bytes"]}',
        f'    const val ANY_STR_INLINE_MAX: Int = {s["any_str_inline_max_bytes"]}',
        f'    const val ANY_STR_PREFIX_BYTES: Int = {s["any_str_prefix_bytes"]}',
        f'    const val SEQLOCK_STRIPE_BYTES: Int = {s["seqlock_stripe_bytes"]}',
        f'    const val SEQLOCK_SLOT_STRIDE: Int = {s["seqlock_slot_stride_bytes"]}',
        f'    const val TILED_ROWS_PER_TILE: Int = {s["tiled_rows_per_tile"]}',
        "",
    ]
    for k, v in s["header"].items():
        lines.append(f"    const val HDR_{k.upper()}: Int = {v}")
    lines.append("")
    for k, v in s["shape_header"].items():
        lines.append(f"    const val SHAPE_{k.upper()}: Int = {v}")
    lines.append("")
    for k, v in s["field_entry"].items():
        lines.append(f"    const val FIELD_{k.upper()}: Int = {v}")
    lines.append("")
    for k, v in s["array_header"].items():
        lines.append(f"    const val ARR_{k.upper()}: Int = {v}")
    lines.append("")
    known_mask = 0
    for k, v in s["feature_bits"].items():
        if k in s["implemented_feature_bits"]:
            known_mask |= v
        lines.append(f"    const val FEAT_{k}: Int = {v}")
    lines.append(f"    const val FEAT_KNOWN_MASK: Int = {known_mask}")
    lines.append("")
    sflag_mask = 0
    for k, v in s["shape_flags"].items():
        sflag_mask |= v
        lines.append(f"    const val SFLAG_{k}: Int = {v}")
    lines.append(f"    const val SFLAG_KNOWN_MASK: Int = {sflag_mask}")
    lines.append("}")
    lines.append("")
    lines.append("enum class SlotKind(val code: Int, val fixedSize: Int, val fixedAlign: Int, val isScalar: Boolean) {")
    for i, k in enumerate(s["kinds"]):
        sep = ";" if i == len(s["kinds"]) - 1 else ","
        sc = "true" if k["scalar"] else "false"
        lines.append(f'    {k["name"]}({k["code"]}, {k["size"]}, {k["align"]}, {sc}){sep}')
    lines.append("")
    lines.append("    companion object {")
    lines.append("        private val BY_CODE = arrayOfNulls<SlotKind>(entries.maxOf { it.code } + 1).apply {")
    lines.append("            for (kind in entries) this[kind.code] = kind")
    lines.append("        }")
    lines.append("        fun fromCode(code: Int): SlotKind? = BY_CODE.getOrNull(code)")
    lines.append("    }")
    lines.append("}")
    lines.append("")
    lines.append("enum class RsStatus(val code: Int, val rule: String) {")
    for i, st in enumerate(s["status_codes"]):
        sep = ";" if i == len(s["status_codes"]) - 1 else ","
        lines.append(f'    {st["name"]}({st["code"]}, "{st["rule"]}"){sep}')
    lines.append("")
    lines.append("    companion object {")
    lines.append("        private val BY_CODE = entries.associateBy { it.code }")
    lines.append("        fun fromCode(code: Int): RsStatus = BY_CODE[code] ?: ERR_BAD_MAGIC")
    lines.append("    }")
    lines.append("}")
    return "\n".join(lines) + "\n"


def gen_ksp(s):
    lines = [
        "// AUTO-GENERATED FROM reaktor-struct/spec/rev4.spec.json — DO NOT EDIT BY HAND.",
        "package dev.shibasis.reaktor.ksp.struct",
        "",
        "internal object StructWireSpec {",
        "    val SHAPE_DESC_MAGIC: ByteArray = byteArrayOf(82, 83, 68, 49) // RSD1",
        f'    const val HDR_OFF_ROOT_ANY: Int = {s["header"]["off_root_any"]}',
        f'    const val ARR_SIZE_BYTES: Int = {s["array_header"]["size_bytes"]}',
        f'    const val SFLAG_NO_HEAP_REFS: Int = {s["shape_flags"]["NO_HEAP_REFS"]}',
        "}",
        "",
        "internal enum class KspSlotKind(val code: Int, val fixedSize: Int, val fixedAlign: Int, val isScalar: Boolean) {",
    ]
    for i, k in enumerate(s["kinds"]):
        sep = ";" if i == len(s["kinds"]) - 1 else ","
        sc = "true" if k["scalar"] else "false"
        lines.append(f'    {k["name"]}({k["code"]}, {k["size"]}, {k["align"]}, {sc}){sep}')
    lines.append("}")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Reject stale outputs without rewriting sources")
    args = parser.parse_args()
    s = load_spec()
    if list(s["magic_ascii"].encode("ascii")) != s["magic_bytes"] or s["magic_ascii"] != "RKSTRUCT":
        parser.error("Rev 4 magic must agree with the wire signature")
    for out_path, content in [
        (CPP_OUT, gen_cpp(s)),
        (KMM_OUT, gen_kmm(s)),
        (KSP_OUT, gen_ksp(s)),
    ]:
        if args.check:
            with open(out_path, encoding="utf-8") as generated:
                if generated.read() != content:
                    parser.error(f"Stale generated file: {os.path.basename(out_path)}")
            continue
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        with open(out_path, "w", encoding="utf-8") as f:
            f.write(content)
        print(f"Generated: {out_path}")


if __name__ == "__main__":
    main()
