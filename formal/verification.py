"""Pinned, deadline-bounded mechanical checks and content-addressed evidence."""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

from edges import compare_edges
from replay import isolated_tlc, replay_trace


def digest(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


def canonical(value: Any) -> bytes:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def sha256_paths(base: Path, names: list[str]) -> str:
    h = hashlib.sha256()
    for name in sorted(names):
        h.update(name.encode() + b"\0")
        h.update((base / name).read_bytes())
        h.update(b"\0")
    return "sha256:" + h.hexdigest()


def run_bounded(cmd: list[str], timeout: float, cwd: str | None = None) -> subprocess.CompletedProcess[str]:
    if timeout <= 0:
        return subprocess.CompletedProcess(cmd, 124, "", "Checker budget exhausted")
    try:
        return subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(cmd, 124, "", "Checker timed out")
    except OSError as error:
        return subprocess.CompletedProcess(cmd, 127, "", str(error))


def probe_tool(kind: str, pins: dict[str, Any], deadline: float) -> tuple[list[str], str]:
    def version(cmd: list[str], pattern: str) -> str:
        result = run_bounded(cmd, deadline - time.monotonic())
        match = re.search(pattern, result.stdout + "\n" + result.stderr)
        # TLC 2.19's help command returns 1 after printing its version and usage.
        valid = (0, 1) if cmd[-1] == "-help" else (0,)
        if result.returncode not in valid or not match:
            raise ValueError(f"Cannot verify {kind} tool version: {result.stderr.strip()[:200]}")
        return match[1]

    pin = pins["toolchains"]["lean4" if kind == "lean4" else "tlaPlus"]
    selected = os.environ.get(pin["envVar"])
    expected = pin["version"]
    if kind == "lean4":
        executable = selected if selected is not None else shutil.which(pin["binary"])
        if not executable or not os.access(executable, os.X_OK):
            raise ValueError(f"Lean {expected} is required. Set LEAN_BIN")
        command = [str(Path(executable).absolute())]
        observed = version([*command, "--version"], r"Lean \(version ([^,\s)]+)")
    else:
        if not selected or not Path(selected).is_file():
            raise ValueError("Pinned TLC is required. Set TLA2TOOLS_JAR")
        jar = Path(selected).resolve()
        if digest(jar.read_bytes()) != "sha256:" + pin["sha256"]:
            raise ValueError("TLC artifact SHA-256 mismatch")
        java = shutil.which("java")
        if not java:
            raise ValueError("TLC requires Java")
        jdk = version([java, "-version"], r'\bversion "(\d+)[."]')
        if int(jdk) < pin["javaMinimum"]:
            raise ValueError(f"Java {pin['javaMinimum']} or later required")
        command = [java, "-Xmx512m", "-XX:ActiveProcessorCount=2", "-XX:+UseParallelGC", "-cp", str(jar), "tlc2.TLC"]
        observed = version([*command, "-help"], r"\bVersion ([\d.]+)\b")
    if observed != expected:
        raise ValueError(f"{kind} version mismatch, expected {expected}, observed {observed}")
    return command, observed


def compare_vector(output: str, recording: Path) -> int:
    rows = [line[7:] for line in output.splitlines() if line.startswith("VECTOR ")]
    if len(rows) != 1:
        raise ValueError("Lean must emit exactly one VECTOR line")
    oracle = json.loads(rows[0])
    observed = json.loads(recording.read_text(encoding="utf-8"))
    for row in (oracle, observed):
        if not isinstance(row, list) or not row or any(type(v) is not int for v in row):
            raise ValueError("Expected a nonempty integer vector")
    if oracle != observed:
        raise ValueError(f"Lean vector mismatch in {recording.name}")
    return len(oracle)


def model_check(t: dict[str, Any], command: list[str], deadline: float) -> dict[str, int]:
    spec, cfg = t["spec"], t["cfg"]
    if t["kind"] == "lean4":
        if t["module"] == "reaktor-ffi" and spec.stem == "ReaktorFfi":
            # Keep the consumer's proof intact. Evaluate its packer in the same Lean invocation.
            with tempfile.TemporaryDirectory() as tmp:
                source = Path(tmp) / spec.name
                source.write_bytes(spec.read_bytes() + b"\n" + (t["formal"] / "native/FrameWord.eval").read_bytes())
                result = run_bounded([*command, str(source)], deadline - time.monotonic())
        else:
            result = run_bounded([*command, str(spec)], deadline - time.monotonic())
        if result.returncode or "declaration uses 'sorry'" in result.stdout + result.stderr:
            raise ValueError("Lean failed: " + (result.stderr or result.stdout).strip()[-800:])
        t["leanOutput"] = result.stdout
        return {"theoremsCount": t["theorems_hint"], "sorryCount": 0, "customAxiomCount": 0}
    with tempfile.TemporaryDirectory(prefix="formal-model-") as tmp:
        for path in (spec, cfg):
            shutil.copyfile(path, Path(tmp) / path.name)
        result = run_bounded([*isolated_tlc(command, Path(tmp)), "-cleanup", "-workers", "1", "-fp", "0",
                              "-seed", "1", "-config", cfg.name, spec.name], deadline - time.monotonic(), cwd=tmp)
    output = result.stdout + "\n" + result.stderr
    states = re.search(r"(\d+) states generated, (\d+) distinct states found", output)
    depth = re.search(r"depth of the complete state graph search is (\d+)", output)
    if result.returncode or "No error has been found." not in output or not states or int(states[2]) == 0 or not depth:
        raise ValueError("TLC failed or incomplete: " + output.strip()[-800:])
    return {"statesGenerated": int(states[1]), "distinctStates": int(states[2]), "searchDepth": int(depth[1])}


def check_target(
    t: dict[str, Any], pins: dict[str, Any], tool: tuple[list[str], str] | str, suite_deadline: float,
) -> dict[str, Any]:
    start = time.monotonic()
    entry, spec, cfg = t["entry"], t["spec"], t["cfg"]
    budget = min(entry["ciBudgetSeconds"], pins["policy"]["ciBudgetPerSpecSeconds"])
    deadline = min(suite_deadline, start + budget)
    hook = entry.get("traceReplay", {}).get(spec.stem) if cfg else None
    vector = entry.get("goldenVectors", {}).get(spec.stem) if not cfg else None
    edges = entry.get("edgeComparison")
    recordings = hook["recordings"] if hook else []
    vectors = [vector["recording"]] if vector else []
    runner = ["check.py", "edges.py", "replay.py", "verification.py"]
    if t["module"] == "reaktor-ffi":
        runner.extend(["native/FrameWord.eval", "native/ffi.cpp", "native/ffi.py"])
    elif vector or (hook and hook.get("modelTuple")):
        runner.append("jvm/dev/shibasis/reaktor/formal/Projection.kt")
    stamp = int(os.environ.get("SOURCE_DATE_EPOCH", time.time()))
    verdict = {
        "schemaVersion": "reaktor.formal.verdict/v1",
        "module": t["module"], "plane": t["plane"], "tier": entry["tier"],
        "specPath": str(spec.relative_to(t["root"])), "configPath": str(cfg.relative_to(t["root"])) if cfg else None,
        "specDigest": digest(spec.read_bytes()), "configDigest": digest(cfg.read_bytes()) if cfg else None,
        "implAnchors": entry["implAnchors"], "implDigest": sha256_paths(t["mod_dir"], entry["implAnchors"]),
        "registryDigest": digest(canonical(t["registry"])), "toolchainDigest": digest(canonical(pins)),
        "runnerDigest": sha256_paths(t["formal"], runner),
        "traceDigests": {f: digest((t["formal"] / f).read_bytes()) for f in recordings},
        "vectorDigests": {f: digest((t["formal"] / f).read_bytes()) for f in vectors},
        "checker": t["kind"], "checkerVersion": tool[1] if isinstance(tool, tuple) else "unavailable",
        "evidenceLevel": "mechanical", "bondStatus": entry["bondStatus"],
        "bondEvidence": entry.get("bondEvidence", []), "metrics": {},
        "assumptions": [
            f"Bounded safety check under {cfg.name}." if cfg else "Standalone Lean 4 kernel and standard library.",
            "The implementation verdict covers only the declared comparison. Design-only models have no implementation proof.",
        ],
        "modelPassed": False, "implementationVerdict": "not-checked",
        "passed": False, "failureSummary": None,
        "generatedAtUtc": datetime.datetime.fromtimestamp(stamp, datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
    try:
        if isinstance(tool, str):
            raise ValueError(tool)
        command, _ = tool
        verdict["metrics"] = model_check(t, command, deadline)
        verdict["modelPassed"] = True
        if vector:
            if verdict["implDigest"] != vector["recordedImplDigest"]:
                raise ValueError("Implementation changed. Regenerate JVM vectors and update recordedImplDigest")
            verdict["metrics"]["valuesCompared"] = compare_vector(t["leanOutput"], t["formal"] / vectors[0])
            verdict["implementationVerdict"] = "vectors-match"
        elif hook:
            if verdict["implDigest"] != hook["recordedImplDigest"]:
                raise ValueError("Implementation changed. Regenerate runtime recordings and update recordedImplDigest")
            for recording in recordings:
                errors = replay_trace(t["formal"] / recording, [t], command, run_bounded, deadline - time.monotonic())
                if errors:
                    raise ValueError(f"{recording}: {errors[0]}")
            verdict["implementationVerdict"] = "recordings-replayed"
        elif edges:
            source = t["mod_dir"] / edges["source"]
            verdict["metrics"]["edgesCompared"] = compare_edges(spec.read_text(), source.read_text(), edges)
            verdict["implementationVerdict"] = "declared-edges-match"
        elif entry["bondStatus"] != "design-only":
            raise ValueError("Missing implementation comparison")
        if time.monotonic() > deadline:
            raise ValueError("Verification exceeded its CI budget")
        verdict["passed"] = True
    except (OSError, ValueError, KeyError) as error:
        verdict["failureSummary"] = str(error)
        if verdict["modelPassed"] and (hook or edges or vector):
            verdict["implementationVerdict"] = "failed"
    verdict["elapsedSeconds"] = round(time.monotonic() - start, 3)
    return verdict


def write_evidence(verdicts: list[dict[str, Any]], directory: Path) -> None:
    directory.mkdir(parents=True, exist_ok=True)
    manifest = {}
    for v in verdicts:
        name = f"{v['module']}.{Path(v['specPath']).stem}.{v['checker']}.verdict.json"
        stable = {k: value for k, value in v.items() if k not in {"elapsedSeconds", "generatedAtUtc", "failureSummary", "evidenceDigest"}}
        manifest[name] = digest(canonical(stable))
        v["evidenceDigest"] = manifest[name]
        (directory / name).write_text(json.dumps(v, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    (directory / "manifest.json").write_bytes(canonical({"passed": bool(verdicts) and all(
        v["passed"] for v in verdicts), "proofs": manifest}) + b"\n")


def verify_targets(
    targets: list[dict[str, Any]], pins: dict[str, Any], emit_dir: Path | None = None,
) -> tuple[list[str], list[dict[str, Any]]]:
    if not targets:
        return ["No active proof selected"], []
    policy = pins["policy"]
    deadline = time.monotonic() + policy["ciBudgetTotalSeconds"]
    tools = {}
    for kind in sorted({t["kind"] for t in targets}):
        try:
            tools[kind] = probe_tool(kind, pins, min(deadline, time.monotonic() + policy["ciBudgetPerSpecSeconds"]))
        except (OSError, ValueError) as error:
            tools[kind] = str(error)
    with ThreadPoolExecutor(max_workers=2) as executor:
        verdicts = list(executor.map(lambda t: check_target(t, pins, tools[t["kind"]], deadline), targets))
    errors = []
    if time.monotonic() > deadline:
        errors.append("Total verification budget exceeded")
        for v in verdicts:
            v["passed"] = False
            v["failureSummary"] = v["failureSummary"] or errors[0]
    for v in verdicts:
        print(f"[{'PASS' if v['passed'] else 'FAIL'}] {v['specPath']} ({v['elapsedSeconds']}s) "
              f"model={v['modelPassed']} implementation={v['implementationVerdict']}", flush=True)
        if not v["passed"]:
            errors.append(f"{v['specPath']}: {v['failureSummary']}")
    if emit_dir is not None:
        write_evidence(verdicts, emit_dir)
    return errors, verdicts
