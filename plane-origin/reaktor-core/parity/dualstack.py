#!/usr/bin/env python3
"""Shared parity lock for the dual-stack kernels: spec, C++23 behind the C11 ABI, and Kotlin.

Each kernel's run_parity.py supplies a spec oracle that answers golden vectors. This harness pins
the vectors in parity/vectors.txt, checks the public header against the spec, builds the C++ core
with CMake and runs its CTest suite, replays every vector through the C11 ABI, and optionally runs
the module's JVM tests, which replay the same file through the pure Kotlin and Panama FFM cores.
"""

import argparse
import collections
import hashlib
import json
import os
import re
import shlex
import shutil
import subprocess
import tempfile
from pathlib import Path

REAKTOR = Path(__file__).resolve().parents[3]
DEFINE = re.compile(r"^#define\s+([A-Z0-9_]+)\s+(.+?)\s*$")


def constant(name):
    """ABI constant spelling of a spec name: InvalidArgument becomes INVALID_ARGUMENT."""
    return re.sub(r"(?<=[a-z0-9])(?=[A-Z])", "_", name).upper()


def load_spec(path):
    return json.loads(Path(path).read_text())


def fingerprint(spec):
    """The first 64 bits of SHA-256 over the spec in its authored key order, which carries ABI codes."""
    canonical = json.dumps(spec, separators=(",", ":"))
    return int(hashlib.sha256(canonical.encode()).hexdigest()[:16], 16)


def render(spec, rows):
    lines = [
        f"# kernel {spec['kernel']}",
        f"# abi {spec['abiVersion']}",
        f"# fingerprint 0x{fingerprint(spec):016x}",
    ]
    lines += [f"{query} | {answer}" for query, answer in rows]
    return "\n".join(lines) + "\n"


def defines(header):
    found = {}
    for line in Path(header).read_text().splitlines():
        match = DEFINE.match(line.strip())
        if match:
            found[match.group(1)] = match.group(2)
    return found


def literal(text):
    text = text.strip()
    while text.startswith("(") and text.endswith(")"):
        text = text[1:-1].strip()
    text = re.sub(r"^(?:UINT64_C|INT64_C|UINT32_C|INT32_C)\((.*)\)$", r"\1", text)
    return int(text.rstrip("uUlL"), 0)


def check_header(header, expected):
    declared = defines(header)
    problems = []
    for name, value in expected.items():
        if name not in declared:
            problems.append(f"{name} is missing")
        elif literal(declared[name]) != value:
            problems.append(f"{name} is {declared[name]}, the spec says {value}")
    if problems:
        raise AssertionError(f"{Path(header).name} drifted from the spec: " + "; ".join(problems))


def run(*command, **options):
    return subprocess.run([str(part) for part in command], check=True, **options)


def tool(name):
    return os.environ.get(name.upper()) or shutil.which(name) or name


def build_native(source, build, sanitize):
    run(tool("cmake"), "-S", source, "-B", build, "-DBUILD_TESTING=ON",
        f"-DCMAKE_BUILD_TYPE={'Debug' if sanitize else 'RelWithDebInfo'}",
        f"-DREAKTOR_SANITIZE={'ON' if sanitize else 'OFF'}")
    run(tool("cmake"), "--build", build, "--parallel", "4")
    run(tool("ctest"), "--test-dir", build, "--output-on-failure")


def replay(executable, rows):
    payload = "".join(f"{query}\n" for query, _ in rows)
    result = run(executable, input=payload, text=True, stdout=subprocess.PIPE)
    return result.stdout.splitlines()


def compare(label, rows, answers):
    if len(answers) != len(rows):
        raise AssertionError(f"{label}: {len(answers)} answers for {len(rows)} vectors")
    for (query, expected), actual in zip(rows, answers):
        if actual != expected:
            raise AssertionError(f"{label}: '{query}' answered '{actual}', the spec says '{expected}'")


def arguments(description):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--write", action="store_true", help="Rewrite parity/vectors.txt from the spec oracle")
    parser.add_argument("--sanitize", action="store_true", help="Also replay under ASan and UBSan")
    parser.add_argument("--gradle", help="Gradle launcher for the Kotlin leg, run from the reaktor root")
    return parser.parse_args()


def drive(module, kernel, oracle, header_constants, description):
    """Runs one kernel's parity lock end to end; [oracle] yields (query, answer) rows from the spec."""
    args = arguments(description)
    spec = load_spec(module / "spec" / f"{kernel}.spec.json")
    rows = list(oracle(spec))
    pinned = module / "parity" / "vectors.txt"
    text = render(spec, rows)
    if args.write:
        pinned.write_text(text)
    elif not pinned.is_file() or pinned.read_text() != text:
        raise AssertionError(f"{pinned} is stale against the spec oracle; rerun with --write")
    source = module / "src" / "commonMain" / "cpp"
    check_header(source / "include" / "reaktor" / kernel / f"r{kernel}.h", header_constants(spec))
    with tempfile.TemporaryDirectory(prefix=f"r{kernel}-") as scratch:
        for sanitize in ([False, True] if args.sanitize else [False]):
            build = Path(scratch) / ("sanitized" if sanitize else "native")
            build_native(source, build, sanitize)
            label = "C++ (ASan/UBSan)" if sanitize else "C++"
            compare(label, rows, replay(build / f"r{kernel}_parity", rows))
    if args.gradle:
        run(*shlex.split(args.gradle), f":{module.name}:jvmTest", "--tests", "*Parity*", cwd=REAKTOR)
    counts = collections.Counter(query.split(" ", 1)[0] for query, _ in rows)
    legs = "spec, C++" + (" and Kotlin (pure + Panama FFM)" if args.gradle else "")
    print(f"{module.name}: {len(rows)} vectors bit-exact across {legs}: {dict(sorted(counts.items()))}")
