#!/usr/bin/env python3
"""Differential parity verifier for reaktor-work (C++23 C11 ABI vs PureKotlin vs JVM FFM)."""

import argparse
import hashlib
import itertools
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
SPEC_PATH = MODULE / "spec" / "work.spec.json"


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
        f"work.spec.json fingerprint mismatch: {computed} != {spec['specFingerprintDecimal']}"
    )
    assert f"{computed:016x}" == spec["specFingerprint"]
    return spec


def primitive_vectors():
    for attempt in [-(2**31), *range(-2, 12), 2**31 - 1]:
        yield f"backoff\t{attempt}", str(min(60_000, 1_000 * 2 ** min(6, max(0, attempt - 1))))
    maximum = 2**63 - 1
    minimum = -(2**63)
    for seen, lease, now in [(10, 20, 29), (10, 20, 30), (10, 20, 31), (0, 1, -1),
                             (maximum - 3, 4, maximum), (maximum - 3, 3, maximum),
                             (minimum, 1, minimum), (minimum, 1, minimum + 1), (-1, maximum, maximum)]:
        yield f"cursor\t{seen}\t{lease}\t{now}", str(int(now >= seen + lease))
    for facts in itertools.product((0, 1), repeat=6):
        installed, same, pinned, inflight, migration, compatible = facts
        if not installed:
            result = 4
        elif same:
            result = 0
        elif pinned:
            result = 1
        elif inflight:
            result = 4
        elif migration:
            result = 3
        else:
            result = 2 if compatible else 4
        yield "adopt\t" + "\t".join(map(str, facts)), str(result)


def effect_vector(scope, run, path, origin, epoch, action):
    fields = [scope, run, path if origin is None else origin, ("Forward", "Undo")[action], str(epoch)]
    if epoch == 0 and action == 0:
        identity = "reaktor-effect-v1\x00" + "\x00".join(fields[:3])
    else:
        parts = [str(len(field.encode("utf-16-le")) // 2) + ":" + field for field in fields]
        identity = "reaktor-effect-v2\x00" + "".join(parts)
    params = [scope.encode().hex(), run.encode().hex(), path.encode().hex(),
              "-" if origin is None else origin.encode().hex(), str(epoch), str(action)]
    return "ekey\t" + "\t".join(params), hashlib.sha256(identity.encode()).hexdigest()


def effect_vectors():
    key_fields = [("scope", "run", "charge", None), ("scope", "run", "renamed", "charge"),
                  ("scope", "run", "charge", ""), ("é", "☀", "🌱\x00", None),
                  ("s\tt", "å\nx", "path", "\x00雪🏔"),
                  ("", "", "", None), ("-", "a:b", "-", "-")]
    for fields, epoch, action in itertools.product(key_fields, (0, 1, 2, -1, -(2**63), 2**63 - 1), (0, 1)):
        yield effect_vector(*fields, epoch, action)
    for length in range(130):
        yield effect_vector("a" * length, "", "abc", None, 0, 0)


def step(state, attempt=0, undo=0, flags=0, fence=0, lease="-", due="-", ended="-", duration=10):
    return ",".join(map(str, (state, attempt, undo, flags, fence, lease, due, ended, duration)))


def reduction_vector(run, event, target, flags, capacity, now, fence, entries):
    return "reduce\t" + "\t".join(map(str, (run, event, target, flags, capacity, now, fence, ";".join(entries) or "-")))


def reducer_vectors():
    minimum, maximum = -(2**63), (2**63 - 1)
    ready = step(0, flags=64)
    running = step(1, attempt=1, flags=65, fence=7, lease=20)
    claimed = step(1, attempt=1, flags=64, fence=1, lease=10) + ",1"
    yield reduction_vector(0, 0, -1, 0, 2, 0, "-", [ready, ready, ready]), f"0:5:0:-1:0:1:1:0|{claimed};{claimed};{ready},0"
    yield reduction_vector(4, 10, -1, 2, 1, 0, "-", []), "4:0:-1:-1:-:0:0:6|"
    yield reduction_vector(4, 0, -1, 2, 1, minimum, "-", []), f"4:12:-1:-1:{minimum}:0:0:2|"
    yield reduction_vector(0, 1, 0, 0, 1, 10, 6, [running]), f"0:4:-1:-1:20:1:1:0|{running},0"
    yield reduction_vector(0, 1, 0, 0, 1, 10, 7, [running]), "4:0:-1:-1:-:3:1:0|3,1,0,65,7,-,-,10,10,0"
    for state, event, fence in itertools.product(range(11), range(11), ("-", 1, 2)):
        item = step(state, attempt=2, undo=1, flags=71, fence=2, lease=30, due=15, ended=1)
        yield reduction_vector(3 if state == 9 else 0, event, 0, 0, 2, 20, fence, [item]), None
    for now in (minimum, 0, maximum - 1, maximum):
        for fence in (0, maximum - 1, maximum):
            yield reduction_vector(0, 0, -1, 0, 1, now, "-", [step(0, flags=64, fence=fence)]), None
            yield reduction_vector(0, 0, -1, 0, 1, now, "-", [step(1, 2, flags=65, fence=fence, lease=now)]), None
    one, two, three = step(3, flags=4, ended=1), step(3, flags=4, ended=2), step(3, flags=4, ended=2, due=10)
    for entries, result in (([], -1), ([one, two, three], 2), ([two, three, one], 1), ([one, running], 0)):
        yield "undo\t" + (";".join(entries) or "-"), str(result)
    yield reduction_vector(3, 0, -1, 8, 1, 5, "-", [one, two, three]), (
        f"3:4:-1:-1:10:0:0:8|{one},0;{two},0;{three},0"
    )
    yield from random_reductions()


def random_reductions():
    rng = random.Random(739814)
    for _ in range(300):
        entries = [step(rng.randrange(11), rng.randrange(6), rng.randrange(5), rng.randrange(128),
                        rng.randrange(6), rng.choice(["-", 10, 20, 50]), rng.choice(["-", 1, 40]),
                        rng.choice(["-", -10, 0, 12]), rng.choice([1, 10, 100])) for _ in range(rng.randrange(7))]
        yield reduction_vector(rng.randrange(8), rng.randrange(11), rng.randrange(-1, len(entries) + 1),
                               rng.randrange(16), rng.randrange(-1, 4), rng.randrange(35),
                               rng.choice(["-", 1, 2, 3]), entries), None


def build_native(build_dir: Path, sanitize: bool = False):
    run(
        "cmake",
        "-S", str(MODULE / "src/commonMain/cpp"),
        "-B", str(build_dir),
        "-DCMAKE_C_COMPILER=clang",
        "-DCMAKE_CXX_COMPILER=clang++",
        "-DCMAKE_BUILD_TYPE=Release",
        f"-DRWORK_SANITIZE={'ON' if sanitize else 'OFF'}",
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
    vectors, expected = zip(*primitive_vectors(), *effect_vectors(), *reducer_vectors())
    payload = ("\n".join(vectors) + "\n").encode("utf-8")

    with tempfile.TemporaryDirectory(prefix="rwork-") as tmp:
        root = Path(tmp)
        native = root / "native"
        build_native(native, sanitize=False)
        cpp_out = run(str(native / "rwork_parity"), input=payload, stdout=subprocess.PIPE).stdout

        lines = cpp_out.splitlines()
        assert len(lines) == len(vectors)
        for vector, actual, golden in zip(vectors, lines, expected):
            assert golden is None or actual == golden.encode(), (vector, actual, golden)

        if args.sanitize:
            sanitized = root / "sanitized"
            build_native(sanitized, sanitize=True)
            san_out = run(str(sanitized / "rwork_parity"), input=payload, stdout=subprocess.PIPE).stdout
            assert san_out == cpp_out, "ASan/UBSan output diverged from release native output"

        if not args.skip_jvm:
            suffix = ".dylib" if sys.platform == "darwin" else ".so"
            library = str(native / f"libreaktor_work{suffix}")
            src_file = root / "vectors.tsv"
            dst_file = root / "kotlin.out"
            src_file.write_bytes(payload)
            if args.kotlin_classpath:
                run(
                    os.environ.get("JAVA", "java"),
                    "--enable-native-access=ALL-UNNAMED",
                    f"-Dreaktor.work.library={library}",
                    "-cp", args.kotlin_classpath,
                    "dev.shibasis.reaktor.work.spine.WorkParityKt",
                    str(src_file), str(dst_file),
                )
            else:
                run(
                    *shlex.split(args.gradle),
                    ":reaktor-work:workParity",
                    f"-PworkNativeLibrary={library}",
                    f"-PworkParityInput={src_file}",
                    f"-PworkParityOutput={dst_file}",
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
    print(f"reaktor-work {result}: {len(vectors)} vectors passed (sanitize={args.sanitize}).")


if __name__ == "__main__":
    main()
