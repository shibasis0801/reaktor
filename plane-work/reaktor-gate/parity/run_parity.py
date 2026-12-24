#!/usr/bin/env python3
"""Compare the C11 ABI, pure Kotlin and JVM FFM against exhaustive gate vectors."""

import argparse
import itertools
import os
import shlex
import subprocess
import sys
import tempfile
from pathlib import Path

GATE = Path(__file__).resolve().parents[1]
REAKTOR = GATE.parents[1]
sys.path.insert(0, str(GATE / "spec"))
sys.dont_write_bytecode = True
from gen_spec import load_spec


def run(*args, **kwargs):
    return subprocess.run(args, check=True, **kwargs)


def make_vectors(spec):
    effects = spec["safetyClasses"]
    classes = list(effects)
    order = [tuple(map(int, item["covers"])) for item in effects.values()]
    for higher, lower in itertools.product(range(len(classes)), repeat=2):
        yield "covers", f"c {higher} {lower}", order[higher][lower]
    yield from decision_vectors(spec, classes, order)
    life = spec["approvalLifecycle"]
    for state, move in itertools.product(life["states"], life["transitions"]):
        event = life["transitions"][move]
        next_state = life["states"].index(event["to"]) if state in event["from"] else 255
        yield "approval", f"a {life['states'].index(state)} {list(life['transitions']).index(move)}", next_state


def decision_vectors(spec, classes, order):
    seats = list(spec["seatModes"].values())
    actions = list(spec["productionActions"].values())
    proofs = list(spec["callerProofKinds"].values())
    evidence = spec["evidenceLevels"]
    decisions = spec["decisions"]
    matrix = itertools.product(range(len(seats)), range(len(classes)), range(len(actions)), range(len(proofs)), range(2))
    for seat, effect, action, proof, verified in matrix:
        rule = seats[seat]["rule"]
        allow, ask = (classes.index(seats[seat][ceiling]) for ceiling in ("allow", "ask"))
        required = actions[action]["requiredEvidence"]
        supplied = proofs[proof]["evidence"] if verified else "None"
        if rule == "ReadOnly":
            access = "Allowed" if effect == classes.index("ReadOnly") else "Refused"
        elif rule == "All" or order[allow][effect]:
            access = "Allowed"
        else:
            access = "Ask" if order[ask][effect] else "Refused"
        if access != "Refused" and (access == "Ask" or required != "None"):
            access = "Allowed" if evidence.index(supplied) >= max(1, evidence.index(required)) else "Ask"
        yield "decision", f"d {seat} {effect} {action} {proof} {verified} {allow} {ask} 0", decisions.index(access)


def build_native(path, sanitize=False):
    run("cmake", "-S", str(GATE / "src/commonMain/cpp"), "-B", str(path),
        "-DCMAKE_C_COMPILER=clang", "-DCMAKE_CXX_COMPILER=clang++",
        f"-DRGATE_SANITIZE={'ON' if sanitize else 'OFF'}")
    run("cmake", "--build", str(path), "--parallel", "2")
    run("ctest", "--test-dir", str(path), "--output-on-failure")


def check(label, actual, expected, vectors):
    if actual == expected:
        return
    for index, (received, wanted) in enumerate(zip(actual, expected)):
        if received != wanted:
            raise AssertionError(f"{label}: {vectors[index][1]} returned {received}, expected {wanted}")
    raise AssertionError(f"{label}: {len(actual)} bytes, expected {len(expected)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle", default="./gradlew", help="Gradle launcher, including any project argument")
    parser.add_argument("--kotlin-classpath", help="Run the compiled JVM parity main directly")
    parser.add_argument("--sanitize", action="store_true", help="Also run the native suite and vectors under ASan/UBSan")
    args = parser.parse_args()
    run(sys.executable, str(GATE / "spec/gen_spec.py"), "--check")
    vectors = list(make_vectors(load_spec()))
    inputs = ("\n".join(row for _, row, _ in vectors) + "\n").encode()
    expected = bytes(result for _, _, result in vectors)
    with tempfile.TemporaryDirectory(prefix="rgate-") as temporary:
        root = Path(temporary)
        native = root / "native"
        build_native(native)
        actual = run(str(native / "rgate_parity"), input=inputs, stdout=subprocess.PIPE).stdout
        check("C++", actual, expected, vectors)
        if args.sanitize:
            sanitized = root / "sanitized"
            build_native(sanitized, sanitize=True)
            actual = run(str(sanitized / "rgate_parity"), input=inputs, stdout=subprocess.PIPE).stdout
            check("C++ ASan/UBSan", actual, expected, vectors)
        suffix = ".dylib" if sys.platform == "darwin" else ".so"
        library = str(native / f"librgate{suffix}")
        source, target = root / "vectors.txt", root / "kotlin.bin"
        source.write_bytes(inputs)
        if args.kotlin_classpath:
            run(os.environ.get("JAVA", "java"), "--enable-native-access=ALL-UNNAMED",
                f"-Dreaktor.gate.library={library}", "-cp", args.kotlin_classpath,
                "dev.shibasis.reaktor.tooling.gate.GateParityKt", str(source), str(target))
        else:
            run(*shlex.split(args.gradle), ":reaktor-gate:gateParity", f"-PgateNativeLibrary={library}",
                f"-PgateParityInput={source}", f"-PgateParityOutput={target}", cwd=REAKTOR)
        check("Kotlin and JVM FFM", target.read_bytes(), expected, vectors)
    counts = {kind: sum(key == kind for key, _, _ in vectors) for kind in ("covers", "decision", "approval")}
    print(f"Bit-exact C++ / Kotlin / FFM parity: {counts}; {len(vectors)} vectors matched the spec.")


if __name__ == "__main__":
    main()
