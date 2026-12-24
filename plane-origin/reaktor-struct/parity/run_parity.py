#!/usr/bin/env python3
"""
Dual-Core Parity, Differential Fuzzing, and Polyglot Interop Gate for reaktor-struct (Rev 4).

Proves:
  1. Bit-for-bit canonical wire equality: sha256(cpp_encode(x)) == sha256(kmm_encode(x))
     across Person (n=0, 1, 256, 20000; features=0, DIGEST, DIGEST|INTERN_POOL) and
     complex nested+optional+map fixtures.
  2. Cross-core verification & ping-pong compaction equality.
  3. 100% identical (status_code, byte_offset) across targeted V1..V14 adversarial mutations.
  4. 100% identical (status_code, byte_offset) across 1,000 randomized differential fuzz cases.
  5. Live C++23 compilation & execution of KSP2-generated Person.rstruct.hpp reading a
     binary block encoded by Kotlin KMM.
"""
from __future__ import annotations

import argparse
import json
import random
import struct
import subprocess
import sys
import tempfile
from pathlib import Path


SPEC = json.loads((Path(__file__).resolve().parent.parent / "spec" / "rev4.spec.json").read_text())
HEADER = SPEC["header"]
SHAPE = SPEC["shape_header"]
FIELD = SPEC["field_entry"]
ARRAY = SPEC["array_header"]
DIGEST = SPEC["feature_bits"]["CANONICAL_DIGEST"]
INTERNED = DIGEST | SPEC["feature_bits"]["STRING_INTERN_POOL"]


def run(cmd: list[str], cwd: Path | None = None) -> str:
    res = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(
            f"Command failed ({res.returncode}): {' '.join(cmd)}\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )
    return res.stdout.strip()


def mutate_u16(b: bytearray, off: int, v: int) -> None:
    struct.pack_into("<H", b, off, v & 0xFFFF)


def mutate_u32(b: bytearray, off: int, v: int) -> None:
    struct.pack_into("<I", b, off, v & 0xFFFFFFFF)


def mutate_u64(b: bytearray, off: int, v: int) -> None:
    struct.pack_into("<Q", b, off, v & 0xFFFFFFFFFFFFFFFF)


def root_offset(block: bytes | bytearray) -> int:
    return struct.unpack_from("<I", block, HEADER["off_root_any"] + 8)[0] * SPEC["alignment_unit_bytes"]


def root_shape_offset(block: bytes | bytearray) -> int:
    table_ref = struct.unpack_from("<I", block, HEADER["off_shape_table_ref"])[0]
    shape_id = struct.unpack_from("<H", block, HEADER["off_root_any"] + 2)[0]
    return table_ref * SPEC["alignment_unit_bytes"] + (shape_id - 1) * SHAPE["size_bytes"]


def field_offset(block: bytes | bytearray, shape: int, name: bytes) -> int:
    count = struct.unpack_from("<H", block, shape + SHAPE["off_field_count"])[0]
    fields_ref = struct.unpack_from("<I", block, shape + SHAPE["off_fields_ref"])[0]
    for index in range(count):
        field = fields_ref * SPEC["alignment_unit_bytes"] + index * FIELD["size_bytes"]
        name_ref = struct.unpack_from("<I", block, field + FIELD["off_name_ref"])[0]
        size = struct.unpack_from("<H", block, field + FIELD["off_name_length"])[0]
        start = name_ref * SPEC["alignment_unit_bytes"]
        if block[start:start + size] == name:
            return struct.unpack_from("<I", block, field + FIELD["off_offset"])[0]
    raise AssertionError(f"Parity fixture has no field {name!r}")


def make_targeted_mutations(person_nodigest: bytes, person_digest: bytes, complex_digest: bytes, out_dir: Path) -> list[tuple[str, Path]]:
    cases: list[tuple[str, bytes]] = []

    def add(name: str, data: bytes | bytearray) -> None:
        cases.append((name, bytes(data)))

    # 1. V1: Truncated header
    add("v1_trunc_header", person_nodigest[:32])
    # 2. V1: Bad magic
    b = bytearray(person_nodigest); b[0] = ord('X'); add("v1_bad_magic", b)
    # 3. V2: Unsupported major version
    b = bytearray(person_nodigest); mutate_u16(b, 8, 9); add("v2_bad_major", b)
    # 4. V3: Unknown feature bit
    b = bytearray(person_nodigest); mutate_u32(b, 12, 0x40000000); add("v3_unknown_feat", b)
    # 5. V4: Nonzero digest/reserved when FEAT_CANONICAL_DIGEST is off
    b = bytearray(person_nodigest); b[50] = 1; add("v4_nonzero_reserved", b)
    # 6. V4: Wrong image_length in header
    b = bytearray(person_nodigest); mutate_u64(b, 16, len(b) + 8); add("v4_bad_img_len", b)
    # 7. V4: Non-8-byte-aligned total image length
    add("v4_unaligned_len", person_nodigest + b"\x00\x00\x00")
    # 8. V5: Canonical digest mismatch (flip last byte)
    b = bytearray(person_digest); b[-1] ^= 0x01; add("v5_digest_mismatch", b)
    # 9. V6: Bad shape table ref (out of bounds)
    b = bytearray(person_nodigest); mutate_u32(b, HEADER["off_shape_table_ref"], 999999); add("v6_bad_shape_ref", b)
    # 10. V6: Forged shape fingerprint
    b = bytearray(person_nodigest)
    b[root_shape_offset(b) + SHAPE["off_fingerprint"]] ^= 0xFF
    add("v6_forged_fingerprint", b)

    # Locate Person array elem0 and fields
    elem0 = root_offset(person_nodigest)
    shape = root_shape_offset(person_nodigest)
    active = field_offset(person_nodigest, shape, b"active")
    name = field_offset(person_nodigest, shape, b"name")
    email = field_offset(person_nodigest, shape, b"email")
    row_size = struct.unpack_from("<I", person_nodigest, shape + SHAPE["off_row_size"])[0]
    # 11. V10/V13: Invalid bool (> 1)
    b = bytearray(person_nodigest); b[elem0 + active] = 2; add("v13_invalid_bool", b)
    # 12. V11/V7: Nonzero row padding
    b = bytearray(person_nodigest); b[elem0 + row_size - 1] = 0x55; add("v7_row_padding", b)
    # 13. V11: Nonzero inline Str16 tail padding (name is <= 12 bytes)
    b = bytearray(person_nodigest); b[elem0 + name + 15] = 0xAA; add("v7_inline_str_pad", b)
    # 14. V12: Invalid UTF-8 in inline string
    b = bytearray(person_nodigest)
    b[elem0 + name + 4] = 0xFF
    add("v12_invalid_utf8_inline", b)
    # 15. V11: Prefix mismatch in heap email string
    b = bytearray(person_nodigest)
    b[elem0 + email + 4] ^= 0x01
    add("v11_prefix_mismatch", b)
    # 16. V10: Bad heap string ref = 0
    b = bytearray(person_nodigest)
    mutate_u32(b, elem0 + email + 12, 0)
    add("v10_str_zero_ref", b)
    # 17. V10: Out-of-bounds heap string length
    b = bytearray(person_nodigest)
    mutate_u32(b, elem0 + email, 9999999)
    add("v10_str_oob_len", b)
    # 18. V12: Invalid UTF-8 in heap string (after prefix)
    b = bytearray(person_nodigest)
    email_ref = struct.unpack_from("<I", b, elem0 + email + 12)[0]
    b[email_ref * 8 + 10] = 0xC0
    b[email_ref * 8 + 11] = 0xAF
    add("v12_invalid_utf8_heap", b)
    # 19. V9: Overlapping ownership (point row 1 email to row 0 email without intern pool!)
    b = bytearray(person_nodigest)
    b[elem0 + row_size + email:elem0 + row_size + email + 16] = b[elem0 + email:elem0 + email + 16]
    add("v9_overlap_uninterned_str", b)
    # 20. V14: Array length > capacity
    b = bytearray(person_nodigest)
    mutate_u32(b, elem0 - ARRAY["size_bytes"] + ARRAY["off_length"], 999)
    add("v14_array_len_gt_cap", b)
    # 21. V8: Root ref == 0
    b = bytearray(person_nodigest)
    mutate_u32(b, HEADER["off_root_any"] + 8, 0)
    add("v8_root_zero_ref", b)

    # Complex fixture (without digest bit so verifier enters structural checks)
    c0 = bytearray(complex_digest)
    mutate_u32(c0, 12, 0)
    c0[48:64] = bytes(16)
    add("complex_nodigest_valid", c0)
    # 22. Unused presence bit nonzero on complex Node
    c1 = bytearray(c0)
    node_off = root_offset(c1)
    node_shape = root_shape_offset(c1)
    pres_off = struct.unpack_from("<I", c1, node_shape + SHAPE["off_presence_offset"])[0]
    c1[node_off + pres_off] |= 0x80
    add("v7_unused_presence_bit", c1)
    # 23. Absent optional field has nonzero bytes
    c2 = bytearray(c0)
    c2[node_off + field_offset(c2, node_shape, b"score")] = 0x01
    add("v7_absent_optional_nonzero", c2)

    written: list[tuple[str, Path]] = []
    for idx, (name, data) in enumerate(cases):
        p = out_dir / f"targeted_{idx:03d}_{name}.bin"
        p.write_bytes(data)
        written.append((name, p))
    return written


def make_fuzz_mutations(seeds: list[bytes], count: int, out_dir: Path, rng_seed: int = 20261124) -> list[Path]:
    rng = random.Random(rng_seed)
    paths: list[Path] = []
    for i in range(count):
        base = bytearray(rng.choice(seeds))
        # Clear canonical digest bit 70% of the time so fuzzer penetrates deep into shape/row/string/map checks
        if rng.random() < 0.70 and len(base) >= 64:
            features = HEADER["off_features"]
            mutate_u32(base, features, struct.unpack_from("<I", base, features)[0] & ~DIGEST)
            base[48:64] = bytes(16)
        mode = rng.randrange(6)
        if mode == 0 and len(base) > 0:
            # 1..4 random byte flips
            for _ in range(rng.randint(1, 4)):
                pos = rng.randrange(len(base))
                base[pos] ^= rng.randint(1, 255)
        elif mode == 1 and len(base) > 64:
            # Corrupt inside header or shape table
            pos = rng.randrange(min(len(base), 256))
            base[pos] = rng.randrange(256)
        elif mode == 2 and len(base) > 8:
            # Truncate to random length (aligned or unaligned)
            cut = rng.randrange(len(base))
            base = base[:cut]
        elif mode == 3 and len(base) > 64:
            # Overwrite a 4-byte or 8-byte aligned word with interesting boundary values
            interesting = [0, 1, 2, 7, 8, 12, 13, 64, 0x7FFFFFFF, 0x80000000, 0xFFFFFFFF]
            pos = rng.randrange(0, len(base) - 4, 4)
            mutate_u32(base, pos, rng.choice(interesting))
        elif mode == 4 and len(base) > 72:
            # Zero out or 0xFF-fill a small slice
            pos = rng.randrange(64, len(base) - 4)
            span = rng.randint(1, min(16, len(base) - pos))
            fill = 0x00 if rng.random() < 0.5 else 0xFF
            for k in range(span):
                base[pos + k] = fill
        else:
            # Append trailing garbage bytes (8-byte aligned or unaligned)
            base.extend(bytes([rng.randrange(256) for _ in range(rng.choice([1, 4, 8, 16]))]))
        p = out_dir / f"fuzz_{i:04d}.bin"
        p.write_bytes(base)
        paths.append(p)
    return paths


def parse_batch_output(text: str) -> dict[str, str]:
    out: dict[str, str] = {}
    for line in text.splitlines():
        if not line.strip():
            continue
        path, verdict = line.split("|", 1)
        out[path] = verdict
    return out


def run_generated_cpp_interop(
    ksp_cpp_dir: Path,
    cpp_include: Path,
    cpp_lib: Path,
    kmm_person_block: Path,
    work_dir: Path,
) -> None:
    driver_src = work_dir / "test_generated_interop.cpp"
    driver_bin = work_dir / "test_generated_interop"
    driver_src.write_text(
        r'''
#include "Person.rstruct.hpp"
#include <cassert>
#include <cmath>
#include <fstream>
#include <iostream>
#include <vector>

int main(int argc, char** argv) {
    if (argc != 2) return 2;
    std::ifstream ifs(argv[1], std::ios::binary | std::ios::ate);
    if (!ifs) return 3;
    auto sz = ifs.tellg();
    ifs.seekg(0);
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    ifs.read(reinterpret_cast<char*>(buf.data()), sz);

    // Verify fingerprint in KMM-encoded block matches KSP2-emitted C++ constexpr fingerprint
    std::vector<reaktor::struct_v4::ShapeDef> shapes;
    reaktor::struct_v4::Error err;
    assert(reaktor::struct_v4::parse_shapes(buf.data(), buf.size(), shapes, err));
    assert(shapes.size() == 1);
    assert(shapes[0].fingerprint == reaktor::generated::PersonSchema::FINGERPRINT);
    assert(shapes[0].row_size == reaktor::generated::PersonSchema::ROW_SIZE);

    auto arr = reaktor::generated::PersonArrayView::from_verified_block(buf.data(), buf.size());
    assert(arr.has_value());
    assert(arr->length == 256);

    // Check deterministic row 0 and sum of scores
    auto r0 = (*arr)[0];
    assert(r0.id() == 1000000000000LL);
    assert(r0.age() >= 18 && r0.age() <= 80);
    assert(!r0.name().empty());
    assert(r0.email().find("@example.com") != std::string_view::npos);

    double score_sum = 0.0;
    uint32_t active_cnt = 0;
    for (uint32_t i = 0; i < arr->length; ++i) {
        auto r = (*arr)[i];
        score_sum += r.score();
        if (r.active()) active_cnt++;
    }
    std::cout << "KSP_CPP_INTEROP_OK,rows=" << arr->length
              << ",fingerprint=0x" << std::hex << reaktor::generated::PersonSchema::FINGERPRINT
              << std::dec << ",active=" << active_cnt
              << ",score_sum=" << score_sum << "\n";
    return 0;
}
''',
        encoding="utf-8",
    )
    run([
        "clang++", "-std=c++23", "-O3", "-Wall", "-Wextra",
        f"-I{ksp_cpp_dir}",
        f"-I{cpp_include}",
        str(driver_src),
        str(cpp_lib),
        "-o", str(driver_bin),
    ])
    out = run([str(driver_bin), str(kmm_person_block)])
    print(f"  [PASS] {out}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--cpp-cli", required=True, type=Path)
    ap.add_argument("--kmm-cp", required=True, type=str)
    ap.add_argument("--java", default="java", type=str)
    ap.add_argument("--ksp-cpp-dir", required=True, type=Path)
    ap.add_argument("--cpp-include", required=True, type=Path)
    ap.add_argument("--cpp-lib", required=True, type=Path)
    ap.add_argument("--fuzz-count", default=1000, type=int)
    args = ap.parse_args()

    kmm_cmd = [args.java, "-cp", args.kmm_cp, "dev.shibasis.reaktor.struct.parity.KmmParityMain"]

    with tempfile.TemporaryDirectory(prefix="rs_parity_") as td:
        work = Path(td)
        print("=== 1. Bit-for-Bit Canonical Wire Equality (Core A C++23 vs Core B KMM) ===")
        person_cases = [
            (n, feat)
            for n in (0, 1, 256, 20000)
            for feat in (0, DIGEST, INTERNED)
        ]
        kmm_person_256_f1: Path | None = None
        seed_person_f0: bytes = b""
        seed_person_f1: bytes = b""

        for n, feat in person_cases:
            cpp_bin = work / f"cpp_person_{n}_{feat}.bin"
            kmm_bin = work / f"kmm_person_{n}_{feat}.bin"
            cpp_res = run([str(args.cpp_cli), "build-person", str(n), str(feat), str(cpp_bin)])
            kmm_res = run(kmm_cmd + ["build-person", str(n), str(feat), str(kmm_bin)])
            if cpp_res != kmm_res:
                raise AssertionError(f"MISMATCH on person(n={n}, feat={feat}):\n  C++: {cpp_res}\n  KMM: {kmm_res}")
            # Cross-verify
            v_cpp_on_kmm = run([str(args.cpp_cli), "verify", str(kmm_bin)])
            v_kmm_on_cpp = run(kmm_cmd + ["verify", str(cpp_bin)])
            if not v_cpp_on_kmm.startswith("0,OK,") or not v_kmm_on_cpp.startswith("0,OK,"):
                raise AssertionError(f"Cross-verify failed on person({n},{feat}): cpp={v_cpp_on_kmm} kmm={v_kmm_on_cpp}")
            size_str, sha_hex = cpp_res.split(",", 1)
            print(f"  [MATCH] person(n={n:5d}, feat={feat}): {size_str:>9s} bytes  sha256={sha_hex[:16]}...")
            if n == 256 and feat == 0:
                seed_person_f0 = cpp_bin.read_bytes()
            if n == 256 and feat == DIGEST:
                seed_person_f1 = cpp_bin.read_bytes()
                kmm_person_256_f1 = kmm_bin

        # Complex fixture (nested Tag + optional presence bits + Map<String, Int64>)
        cpp_cx = work / "cpp_complex.bin"
        kmm_cx = work / "kmm_complex.bin"
        cpp_cx_res = run([str(args.cpp_cli), "build-complex", str(cpp_cx)])
        kmm_cx_res = run(kmm_cmd + ["build-complex", str(kmm_cx)])
        if cpp_cx_res != kmm_cx_res:
            raise AssertionError(f"MISMATCH on complex:\n  C++: {cpp_cx_res}\n  KMM: {kmm_cx_res}")
        print(f"  [MATCH] complex(nested+opt+map): {cpp_cx_res.split(',')[0]:>9s} bytes  sha256={cpp_cx_res.split(',')[1][:16]}...")

        print("\n=== 2. Ping-Pong Compaction Parity (C++ compact(KMM) == KMM compact(C++)) ===")
        for label, c_src, k_src in [
            ("person_256_digest", work / f"cpp_person_256_{DIGEST}.bin", work / f"kmm_person_256_{DIGEST}.bin"),
            ("person_256_intern", work / f"cpp_person_256_{INTERNED}.bin", work / f"kmm_person_256_{INTERNED}.bin"),
            ("complex", cpp_cx, kmm_cx),
        ]:
            cpp_comp = work / f"cpp_comp_{label}.bin"
            kmm_comp = work / f"kmm_comp_{label}.bin"
            r1 = run([str(args.cpp_cli), "compact", str(k_src), str(cpp_comp)])
            r2 = run(kmm_cmd + ["compact", str(c_src), str(kmm_comp)])
            if r1 != r2:
                raise AssertionError(f"Compaction MISMATCH on {label}:\n  C++: {r1}\n  KMM: {r2}")
            print(f"  [MATCH] ping-pong compact({label}): {r1.split(',')[0]} bytes  sha256={r1.split(',')[1][:16]}...")

        print("\n=== 3. Targeted Adversarial V1..V14 + 1,000-Case Differential Fuzzing ===")
        mut_dir = work / "muts"
        mut_dir.mkdir()
        targeted = make_targeted_mutations(seed_person_f0, seed_person_f1, cpp_cx.read_bytes(), mut_dir)
        fuzzed = make_fuzz_mutations([seed_person_f0, seed_person_f1, cpp_cx.read_bytes()], args.fuzz_count, mut_dir)

        all_paths = [p for _, p in targeted] + fuzzed
        list_file = work / "verify_list.txt"
        list_file.write_text("\n".join(str(p) for p in all_paths) + "\n", encoding="utf-8")

        cpp_verdicts = parse_batch_output(run([str(args.cpp_cli), "verify-list", str(list_file)]))
        kmm_verdicts = parse_batch_output(run(kmm_cmd + ["verify-list", str(list_file)]))

        divergences = []
        status_hist: dict[str, int] = {}
        for p in all_paths:
            sp = str(p)
            cv = cpp_verdicts.get(sp)
            kv = kmm_verdicts.get(sp)
            if cv is None or kv is None or cv != kv:
                divergences.append((p.name, cv, kv))
            else:
                st = cv.split(",")[1]
                status_hist[st] = status_hist.get(st, 0) + 1

        if divergences:
            print(f"  [FAIL] {len(divergences)} verifier divergences found! First 10:")
            for name, cv, kv in divergences[:10]:
                print(f"    {name}: C++={cv}  vs  KMM={kv}")
            return 1

        print(f"  [PASS] {len(targeted)} targeted V1..V14 cases + {len(fuzzed)} differential fuzz cases: 0 DIVERGENCES!")
        print(f"  [STATS] Verifier status distribution across {len(all_paths)} cases:")
        for st, cnt in sorted(status_hist.items(), key=lambda kv: -kv[1]):
            print(f"    {st:26s}: {cnt}")

        print("\n=== 4. KSP2-Generated C++23 Header Live Interop (Reading KMM-Encoded Block) ===")
        assert kmm_person_256_f1 is not None
        run_generated_cpp_interop(
            ksp_cpp_dir=args.ksp_cpp_dir,
            cpp_include=args.cpp_include,
            cpp_lib=args.cpp_lib,
            kmm_person_block=kmm_person_256_f1,
            work_dir=work,
        )

    print("\nALL DUAL-CORE PARITY, DIFFERENTIAL FUZZ, AND POLYGLOT INTEROP GATES PASSED 100%!")
    return 0


if __name__ == "__main__":
    sys.exit(main())
