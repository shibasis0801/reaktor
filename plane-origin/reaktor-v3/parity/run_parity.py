#!/usr/bin/env python3
"""Differential parity verifier for reaktor-v3 (C++23 zero-UAF C11 ABI vs PureKotlin vs JVM FFM)."""

import argparse
import json
import os
import random
import shlex
import subprocess
import sys
import tempfile
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
REAKTOR = MODULE.parents[1]
SPEC_PATH = MODULE / "spec" / "v3.spec.json"


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def fnv1a64(text: str) -> int:
    h = 0xCBF29CE484222325
    for byte in text.encode("utf-8"):
        h ^= byte
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


def verify_spec():
    spec = json.loads(SPEC_PATH.read_text())
    computed = fnv1a64(spec["canonicalSignature"])
    assert computed == spec["specFingerprintDecimal"], (
        f"v3.spec.json fingerprint mismatch: {computed} != {spec['specFingerprintDecimal']}"
    )
    assert f"{computed:016x}" == spec["specFingerprint"]
    return spec


def interval_vectors():
    for amount in (-5, 0, 1, 10, 2**63 - 1):
        for start, end in ((0, 0), (10, 5), (10, 20), (-(2**63), 2**63 - 1)):
            yield f"hold\t{amount}\t{start}\t{end}", str(int(amount > 0 and start < end))
    maximum = 2**63 - 1
    cases = [
        ([], 0, 10, 5),
        ([(5, 10, 20), (5, 20, 30)], 0, 40, 5),
        ([(5, 10, 25), (4, 20, 30)], 0, 40, 8),
        ([(maximum, -10, 10), (1, 0, 10)], -10, 10, maximum),
        ([(maximum, 0, 10), (maximum, 10, 20)], 0, 20, maximum),
    ]
    rng = random.Random(401023)
    for _ in range(240):
        holds = [(rng.randrange(-1, 7), rng.randrange(-6, 9), rng.randrange(-6, 9))
                 for _ in range(rng.randrange(10))]
        cases.append((holds, rng.randrange(-6, 5), rng.randrange(-4, 9), rng.randrange(20)))
    for holds, start, end, capacity in cases:
        items = ";".join(f"{a},{b},{c}" for a, b, c in holds) or "-"
        peak = max((sum(a for a, b, c in holds if a > 0 and b <= t < c) for t in range(start, end)), default=0)
        yield f"sweep\t{items}\t{start}\t{end}\t{capacity}", f"{int(peak > capacity)}:{min(peak, capacity)}"


def authority_vectors():
    for candidates in ("-", "1,3,1,0,0,0,1,10;2,2,3,0,0,0,1,5",
                       "1,3,3,0,1,0,1,100;2,2,2,0,0,1,1,90;3,1,2,0,0,0,1,80",
                       "1,2,2,0,0,0,1,50;2,2,2,1,0,0,1,50"):
        for level in range(4):
            for fresh in (0, 1):
                yield f"rank\t{candidates}\t{level}\t{fresh}", None
    for live in (0, 1):
        for rights in (1, 2, 17, 63):
            for within in (0, 1):
                for expiry in (900, 1001):
                    for budget in (-1, 0, 40, 41):
                        yield f"grant\t9\t{rights}\t{live}\t{within}\t1\t1\t1000\t{expiry}\t100\t20\t30\t10\t{budget}", None
    yield "grant\t63\t1\t1\t1\t0\t0\t1000\t900\t100\t0\t0\t0\t10", "0:4:0"
    yield "grant\t63\t1\t1\t1\t0\t1\t1000\t900\t100\t0\t0\t0\t10", "1:0:90"
    for graph in ("-", "0,_;1,0;2,1;3,0", "0,_;1,2;2,1", "0,0", "-1,_;1,-1;2,1", "1,2;2,3"):
        for a, b in ((0, 0), (2, 0), (0, 2), (2, -1), (3, 1), (9, 9)):
            yield f"scope\t{graph}\t{a}\t{b}", None
    for flags in range(4):
        for now in (9, 10, 11):
            yield f"chain\t-1,_,10,{flags};2,-1,20,0\t2\t{now}", str(int(flags == 0 and now < 10))
    yield "chain\t2,-1,20,0\t2\t9", "0"
    yield "chain\t-1,2,10,0;2,-1,20,0\t2\t9", "0"
    yield "chain\t-\t2\t9", "0"


def admission_vectors():
    cases = ((4, 15, 25), (5, 15, 25), (10, 20, 30), (0, 15, 25), (4, 25, 15))
    for amount, start, end in cases:
        for mask in range(0, 32, 2):
            vector = f"admit\t10\t6\t{amount}\t{start}\t{end}\t{mask}\t1"
            if amount <= 0 or start >= end:
                expected = "4:0:0"
            elif mask & 16:
                expected = "6:4:0"
            elif mask & 2:
                expected = "6:1:0"
            elif mask & 4:
                expected = "5:2:0"
            elif start < 20 and amount + 6 > 10:
                expected = "2:2:0"
            elif mask & 8:
                expected = "6:3:0"
            else:
                expected = "0:0:2"
            yield vector, expected
    yield f"admit\t10\t6\t4\t15\t25\t0\t{2**63 - 1}", f"0:0:{-(2**63)}"
    yield "admit\t10\t6\t4\t15\t25\t0\t-1", "0:0:0"
    yield "admit\t-1\t6\t4\t15\t25\t0\t1", "1:0:0"


def build_native(build_dir: Path, sanitize: bool = False):
    run(
        "cmake",
        "-S", str(MODULE / "src/commonMain/cpp"),
        "-B", str(build_dir),
        "-DCMAKE_C_COMPILER=clang",
        "-DCMAKE_CXX_COMPILER=clang++",
        "-DCMAKE_BUILD_TYPE=Release",
        f"-DRV3_SANITIZE={'ON' if sanitize else 'OFF'}",
    )
    run("cmake", "--build", str(build_dir), "--parallel", "2")
    run("ctest", "--test-dir", str(build_dir), "--output-on-failure")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle", default="./gradlew", help="Gradle launcher")
    parser.add_argument("--kotlin-classpath", help="Run compiled JVM parity main directly")
    parser.add_argument("--sanitize", action="store_true", help="Also run C++ tests & vectors under ASan/UBSan")
    parser.add_argument("--skip-jvm", action="store_true", help="Only run C++ build, tests, and sanitizer checks")
    args = parser.parse_args()

    verify_spec()
    vectors, expected = zip(*interval_vectors(), *authority_vectors(), *admission_vectors())
    payload = ("\n".join(vectors) + "\n").encode("utf-8")

    with tempfile.TemporaryDirectory(prefix="rv3-") as tmp:
        root = Path(tmp)
        native = root / "native"
        build_native(native, sanitize=False)
        cpp_out = run(str(native / "rv3_parity"), input=payload, stdout=subprocess.PIPE).stdout

        lines = cpp_out.splitlines()
        assert len(lines) == len(vectors)
        for vector, actual, golden in zip(vectors, lines, expected):
            assert golden is None or actual == golden.encode(), (vector, actual, golden)

        if args.sanitize:
            sanitized = root / "sanitized"
            build_native(sanitized, sanitize=True)
            san_out = run(str(sanitized / "rv3_parity"), input=payload, stdout=subprocess.PIPE).stdout
            assert san_out == cpp_out, "ASan/UBSan output diverged from release native output"

        if not args.skip_jvm:
            suffix = ".dylib" if sys.platform == "darwin" else ".so"
            library = str(native / f"libreaktor_v3{suffix}")
            src_file = root / "vectors.tsv"
            dst_file = root / "kotlin.out"
            src_file.write_bytes(payload)
            if args.kotlin_classpath:
                run(
                    os.environ.get("JAVA", "java"),
                    "--enable-native-access=ALL-UNNAMED",
                    f"-Dreaktor.v3.library={library}",
                    "-cp", args.kotlin_classpath,
                    "dev.shibasis.reaktor.work.graph.spine.V3ParityKt",
                    str(src_file), str(dst_file),
                )
            else:
                run(
                    *shlex.split(args.gradle),
                    ":reaktor-v3:v3Parity",
                    f"-Pv3NativeLibrary={library}",
                    f"-Pv3ParityInput={src_file}",
                    f"-Pv3ParityOutput={dst_file}",
                    cwd=REAKTOR,
                )
            kt_out = dst_file.read_bytes()
            if kt_out != cpp_out:
                for idx, (c_line, k_line) in enumerate(zip(cpp_out.splitlines(), kt_out.splitlines())):
                    if c_line != k_line:
                        raise AssertionError(
                            f"Parity mismatch at vector {idx} ({vectors[idx]}): cpp={c_line!r} kotlin={k_line!r}"
                        )
                raise AssertionError(f"Line count mismatch: cpp={len(cpp_out.splitlines())} kotlin={len(kt_out.splitlines())}")

    result = "native checks" if args.skip_jvm else "C++/Kotlin/Panama bit-exact parity"
    print(f"reaktor-v3 {result}: {len(vectors)} vectors passed (sanitize={args.sanitize}).")


if __name__ == "__main__":
    main()
