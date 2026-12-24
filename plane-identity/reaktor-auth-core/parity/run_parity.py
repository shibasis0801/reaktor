#!/usr/bin/env python3
"""Differential parity verifier for reaktor-auth-core (C++23 C11 ABI vs PureKotlin vs JVM FFM)."""

import argparse
import hashlib
import itertools
import json
import os
import shlex
import subprocess
import sys
import tempfile
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1]
REAKTOR = MODULE.parents[1]
SPEC_PATH = MODULE / "spec" / "auth.spec.json"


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
        f"auth.spec.json fingerprint mismatch: {computed} != {spec['specFingerprintDecimal']}"
    )
    assert f"{computed:016x}" == spec["specFingerprint"]
    return spec


def make_vectors():
    vectors = []
    caps = [
        "*", "*:*", "*:read", "*:write", "*:admin", "*@env:dev",
        "billing:read", "billing:write", "billing:admin",
        "data:read@env:dev", "data:write@env:dev", "data:admin@env:dev/store:s1",
        "data:read@env:dev/store:s1", "data:write@env:prod", "bad-cap",
        "\u2003data:read\u00a0", "\u3000*\u2009", "\u2003:read", "données:read@\u2009env:dev\u202f",
    ]
    for a, b in itertools.product(caps, repeat=2):
        vectors.append(f"cap_cov\t{a}\t{b}")
        vectors.append(f"cap_meet\t{a}\t{b}")

    ceilings = [
        "", "*", "*:read", "*@env:dev", "billing:write,data:read@env:dev",
        "data:admin@env:dev/store:s1,billing:read", "data:write@env:prod",
    ]
    for c in ceilings:
        for perm in ["billing:read", "billing:write", "billing:admin", "*", "data:read@env:dev/store:s1", "data:write@env:prod"]:
            vectors.append(f"ceil_cov\t{c}\t{perm}")
    for c1, c2 in itertools.product(ceilings, repeat=2):
        vectors.append(f"ceil_narrow\t{c1}\t{c2}")

    # Trap 2: ResourceMatcher vectors
    res_cases = [
        ("doc", "d1", "appA", "t1", "-", "appA", "t1", "doc", "d1", "t1"),
        ("doc", "d1", "appA", "t1", "-", "appA", "t1", "doc", "d2", "t1"),
        ("doc", "d1", "appA", "t1", "-", "appA", "t1", "secret", "d1", "t1"),
        ("doc", "d1", "appA", "t1", "-", "appA", "t1", "doc", "d1", "t2"),
        ("doc", "*", "appA", "t1", "-", "appA", "t1", "doc", "d9", "t1"),
        ("-", "-", "-", "-", "-", "appA", "t1", "doc", "d1", "t1"),
        ("-", "-", "-", "-", "files:read@env:prod/doc:d1", "appA", "t1", "doc", "d1", "t1"),
        ("-", "-", "-", "-", "files:read@env:prod/doc:d1", "appA", "t1", "doc", "d2", "t1"),
        ("-", "-", "-", "-", "files:read@env:prod/doc:*", "appA", "t1", "doc", "d9", "t1"),
    ]
    for row in res_cases:
        vectors.append("res\t" + "\t".join(row))

    # Trap 3 & 4: Delegation checks
    for depth in (0, 1, 3, 4, 5):
        for subj_kind in (0, 2, 3, 99):
            for has_may, may_ok, may_max in ((0, 0, 0), (1, 1, 4), (1, 0, 4), (1, 1, 2)):
                for aud_ok in (0, 1):
                    vectors.append(f"deleg\t{depth}\t{subj_kind}\t1\t{has_may}\t{may_ok}\t{may_max}\t{aud_ok}\t5000\t1000\t9000")
    vectors.append("deleg\t0\t0\t1\t0\t0\t0\t1\t1000\t1000\t500")
    vectors.append("deleg\t0\t0\t1\t0\t0\t0\t1\t5000\t1000\t0")
    vectors.append("deleg\t0\t0\t1\t1\t1\t-1\t1\t5000\t1000\t300")
    for now, parent, ttl in [
        (-(1 << 63), (1 << 63) - 1, (1 << 63) - 1),
        (-100, 100, 1),
        ((1 << 63) - 2, (1 << 63) - 1, 9),
    ]:
        vectors.append(f"deleg\t0\t0\t1\t0\t0\t0\t1\t{parent}\t{now}\t{ttl}")

    # FGA cycle-safe evaluation vectors
    fga_cases = [
        (0, 100, 1, 42, 1, 25),
        (0, 100, 2, 42, 1, 25),
        (0, 100, 3, 42, 1, 25),
        (0, 100, 5, 42, 1, 25),
        (0, 100, 5, 99, 1, 25),
        (0, 200, 7, 42, 1, 25),
        (0, 300, 1, 777, 7, 25),
        (0, 100, 99, 42, 1, 25),
        (1, 100, 1, 42, 1, 25),
        (1, 100, 1, 42, 1, 1),
        (0, 100, 1, 42, 2, -3),
        (0, 100, 9, 42, 1, 25),
        (0, 100, 10, 99, 1, 25),
        (0, 100, 11, 42, 1, 25),
        (0, 100, 12, 42, 1, 3),
        (0, 100, 12, 42, 1, 4),
    ]
    for row in fga_cases:
        vectors.append("fga\t" + "\t".join(str(x) for x in row))

    for size in (0, 1, 55, 56, 57, 63, 64, 65, 120, 200, 257, 1024):
        data = bytes(index & 0xff for index in range(size))
        vectors.append(f"digest\t{data.hex()}")
    return vectors


def check_output(vectors, output):
    lines = output.split(b"\n")
    if not lines or lines[-1] or len(lines) != len(vectors) + 1:
        raise AssertionError(f"Expected {len(vectors)} terminated output records")
    for vector, line in zip(vectors, lines):
        if line == b"ERR":
            raise AssertionError(f"Native parity rejected {vector!r}")
        if vector == "fga\t0\t100\t12\t42\t1\t3" and line != b"3":
            raise AssertionError("A cached FGA verdict bypassed the depth limit")
        if vector == "fga\t0\t100\t12\t42\t1\t4" and line != b"1":
            raise AssertionError("FGA denied a complete proof within the depth limit")
        if vector.startswith("digest\t"):
            digest = hashlib.sha256(bytes.fromhex(vector.split("\t")[1])).hexdigest().encode("ascii")
            if line != digest:
                raise AssertionError(f"SHA-256 vector mismatch for {vector!r}")


def build_native(build_dir: Path, sanitize: bool = False):
    run(
        "cmake",
        "-S", str(MODULE / "src/commonMain/cpp"),
        "-B", str(build_dir),
        "-DCMAKE_C_COMPILER=clang",
        "-DCMAKE_CXX_COMPILER=clang++",
        f"-DRAUTH_SANITIZE={'ON' if sanitize else 'OFF'}",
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
    vectors = make_vectors()
    payload = ("\n".join(vectors) + "\n").encode("utf-8")

    with tempfile.TemporaryDirectory(prefix="rauth-") as tmp:
        root = Path(tmp)
        native = root / "native"
        build_native(native, sanitize=False)
        cpp_out = run(str(native / "rauth_parity"), input=payload, stdout=subprocess.PIPE).stdout
        check_output(vectors, cpp_out)

        if args.sanitize:
            sanitized = root / "sanitized"
            build_native(sanitized, sanitize=True)
            san_out = run(str(sanitized / "rauth_parity"), input=payload, stdout=subprocess.PIPE).stdout
            assert san_out == cpp_out, "ASan/UBSan output diverged from release native output"

        if not args.skip_jvm:
            suffix = ".dylib" if sys.platform == "darwin" else ".so"
            library = str(native / f"libreaktor_auth{suffix}")
            src_file = root / "vectors.tsv"
            dst_file = root / "kotlin.out"
            src_file.write_bytes(payload)
            if args.kotlin_classpath:
                run(
                    os.environ.get("JAVA", "java"),
                    "--enable-native-access=ALL-UNNAMED",
                    f"-Dreaktor.auth.library={library}",
                    "-cp", args.kotlin_classpath,
                    "dev.shibasis.reaktor.auth.AuthParityKt",
                    str(src_file), str(dst_file),
                )
            else:
                run(
                    *shlex.split(args.gradle),
                    ":reaktor-auth-core:authParity",
                    f"-PauthNativeLibrary={library}",
                    f"-PauthParityInput={src_file}",
                    f"-PauthParityOutput={dst_file}",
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

    mode = "native" if args.skip_jvm else "C++/Kotlin/Panama parity"
    print(f"reaktor-auth-core {mode}: {len(vectors)} vectors passed (sanitize={args.sanitize}).")


if __name__ == "__main__":
    main()
