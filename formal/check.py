#!/usr/bin/env python3
"""
Reaktor Formal Verification Sandwich Checker (TLA+ & Lean 4).

Modes:
  --lint           Fast (<1s) structural, registry, Tier C exclusion, anchor,
                   proof-boundary README, and Lean/TLA+ hygiene checks.
  --verify         Runs Lean 4 and TLA+ TLC on all active specs in scope and
                   checks per-spec/total CI budgets.
  --replay        Replay a schema-compatible JSONL action trace against its TLC spec.
  --emit-verdicts  Directory to write V3 Evidence Spine verdict JSON files.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from replay import replay_trace
from verification import digest, probe_tool, run_bounded, verify_targets, write_evidence

REAKTOR_ROOT = Path(__file__).resolve().parent.parent
FORMAL_ROOT = REAKTOR_ROOT / "formal"
REGISTRY_PATH = FORMAL_ROOT / "registry.json"
TOOLCHAINS_PATH = FORMAL_ROOT / "toolchains.json"

REQUIRED_README_TERMS = ("scope", "bond", "assumed", "gap")
HOST_PATH_RE = re.compile(r"(?:/Users/[A-Za-z0-9_.-]+|/home/[A-Za-z0-9_.-]+)")
LEAN_SORRY_RE = re.compile(r"\bsorry\b")
LEAN_AXIOM_RE = re.compile(r"^\s*axiom\b", re.MULTILINE)
LEAN_MATHLIB_RE = re.compile(r"^\s*import\s+Mathlib\b", re.MULTILINE)
LEAN_THEOREM_RE = re.compile(r"^\s*(?:theorem|lemma)\s+[A-Za-z0-9_']+", re.MULTILINE)


def strip_lean_comments(src: str) -> str:
    src = re.sub(r"/-.*?-/", "", src, flags=re.DOTALL)
    src = re.sub(r"--[^\n]*", "", src)
    return src


def load_json(path: Path) -> dict[str, Any]:
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


def discover_disk_modules() -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for plane_dir in sorted(REAKTOR_ROOT.glob("plane-*")):
        if not plane_dir.is_dir():
            continue
        mods: set[str] = set()
        for child in sorted(plane_dir.iterdir()):
            if child.is_dir() and not child.name.startswith(".") and (child / "build.gradle.kts").exists():
                mods.add(child.name)
        found[plane_dir.name] = mods
    return found


def lint(registry: dict[str, Any], toolchains: dict[str, Any], module_filter: str | None) -> tuple[list[str], list[str], int]:
    errors: list[str] = []
    warnings: list[str] = []
    active_specs = 0

    disk_planes = discover_disk_modules()
    reg_planes: dict[str, Any] = registry.get("planes", {})

    # 1. Every plane and Gradle module on disk must be classified in registry.json.
    for plane_name, disk_mods in disk_planes.items():
        if plane_name not in reg_planes:
            errors.append(f"Unregistered plane on disk: {plane_name}")
            continue
        reg_mods = set(reg_planes[plane_name].get("modules", {}).keys())
        for m in sorted(disk_mods - reg_mods):
            errors.append(f"Unregistered module on disk: {plane_name}/{m} (add to formal/registry.json)")

    # 2. Validate every registered module.
    for plane_name, plane_info in sorted(reg_planes.items()):
        plane_dir = REAKTOR_ROOT / plane_name
        plane_readme = plane_dir / "README.md"
        if plane_dir.is_dir() and not plane_readme.exists():
            errors.append(f"Missing plane README: {plane_name}/README.md")
        elif plane_readme.exists() and "formal verification" not in plane_readme.read_text(encoding="utf-8").lower():
            errors.append(f"Plane README missing '## Formal verification' section: {plane_name}/README.md")

        for mod_name, entry in sorted(plane_info.get("modules", {}).items()):
            if module_filter and mod_name != module_filter:
                continue

            mod_dir = plane_dir / mod_name
            optional = bool(entry.get("optionalOnDisk", False))
            if not mod_dir.is_dir():
                if not optional:
                    errors.append(f"Registered module missing on disk: {plane_name}/{mod_name}")
                continue

            tier = entry.get("tier")
            status = entry.get("status")
            bond_status = entry.get("bondStatus")
            languages = set(entry.get("languages", []))
            formal_dir = mod_dir / "formal"

            # Tier C & deprecated modules must NOT grow formal/ directories.
            if tier in ("C", "deprecated"):
                if formal_dir.exists():
                    errors.append(
                        f"Tier {tier} module {plane_name}/{mod_name} has forbidden formal/ directory "
                        f"(reclassify in formal/registry.json with a concrete rule:consumer justification)."
                    )
                continue

            # Tier A & B checks.
            if not optional:
                if not formal_dir.is_dir():
                    errors.append(f"Tier {tier} module missing formal/ directory: {plane_name}/{mod_name}/formal/")
                    continue
                readme = formal_dir / "README.md"
                if not readme.is_file():
                    errors.append(f"Tier {tier} module missing proof-boundary guide: {plane_name}/{mod_name}/formal/README.md")
                else:
                    text = readme.read_text(encoding="utf-8")
                    lower = text.lower()
                    for term in REQUIRED_README_TERMS:
                        if term not in lower:
                            errors.append(
                                f"Proof-boundary README missing '{term}' section/keyword: "
                                f"{plane_name}/{mod_name}/formal/README.md"
                            )
                    if HOST_PATH_RE.search(text):
                        errors.append(f"Private host path found in {plane_name}/{mod_name}/formal/README.md")

            # Verify implementation anchors exist.
            anchors = entry.get("implAnchors", [])
            for anchor in anchors:
                if not (mod_dir / anchor).exists():
                    errors.append(f"Broken implAnchor in {plane_name}/{mod_name}: {anchor}")

            # Verify design-only specs carry reviewBy date.
            if bond_status == "design-only" and not entry.get("reviewBy"):
                errors.append(f"design-only module {plane_name}/{mod_name} must declare a reviewBy date in registry.json")

            if not formal_dir.is_dir():
                continue

            # Inspect every spec file in formal/.
            lean_files = sorted(formal_dir.glob("*.lean"))
            tla_files = sorted(formal_dir.glob("*.tla"))
            bend_files = sorted(formal_dir.glob("*.bend"))
            if entry.get("sharedSpecs"):
                for name in entry["specs"]:
                    spec = relative(FORMAL_ROOT / "spine", name)
                    (lean_files if spec.suffix == ".lean" else tla_files).append(spec)
                if tier == "A" and not (lean_files and tla_files):
                    errors.append(f"Incomplete Tier A comparison for {mod_name}")

            if bend_files:
                errors.append(f"Retired Bend 2 files found in {plane_name}/{mod_name}/formal/: {[f.name for f in bend_files]}")

            if lean_files and "lean4" not in languages:
                errors.append(f"Unexpected .lean files in {plane_name}/{mod_name}/formal/ (not declared in registry languages)")
            if tla_files and "tla+" not in languages:
                errors.append(f"Unexpected .tla files in {plane_name}/{mod_name}/formal/ (not declared in registry languages)")

            if status == "active" and not (lean_files or tla_files):
                errors.append(f"Module {plane_name}/{mod_name} marked status='active' but has no .lean or .tla specs")
            if status == "planned" and (lean_files or tla_files):
                errors.append(f"Module {plane_name}/{mod_name} has specs on disk; update status from 'planned' to 'active'")
            if status == "active":
                active_specs += len(lean_files) + len(tla_files)

            for lf in lean_files:
                raw = lf.read_text(encoding="utf-8")
                if HOST_PATH_RE.search(raw):
                    errors.append(f"Private host path found in {lf.relative_to(REAKTOR_ROOT)}")
                code = strip_lean_comments(raw)
                if LEAN_SORRY_RE.search(code):
                    errors.append(f"Forbidden 'sorry' in {lf.relative_to(REAKTOR_ROOT)}")
                if LEAN_AXIOM_RE.search(code):
                    errors.append(f"Forbidden custom 'axiom' in {lf.relative_to(REAKTOR_ROOT)}")
                if toolchains["policy"].get("noMathlib", True) and LEAN_MATHLIB_RE.search(code):
                    errors.append(f"Forbidden Mathlib import in {lf.relative_to(REAKTOR_ROOT)}")

            for tf in tla_files:
                raw = tf.read_text(encoding="utf-8")
                if HOST_PATH_RE.search(raw):
                    errors.append(f"Private host path found in {tf.relative_to(REAKTOR_ROOT)}")
                default_cfg = tf.with_suffix(".cfg")
                if not default_cfg.is_file():
                    errors.append(f"Missing matching TLC config for {tf.relative_to(REAKTOR_ROOT)} (expected {default_cfg.name})")

    return errors, warnings, active_specs


def relative(root: Path, value: str) -> Path:
    path = (root / value).resolve()
    if not path.is_relative_to(root) or Path(value).is_absolute():
        raise ValueError(f"Path outside registry root: {value}")
    return path


def proof_files(root: Path) -> set[Path]:
    # Include new, untracked proofs in local checks. A source export may have no Git metadata.
    try:
        result = subprocess.run(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", "*.lean", "*.tla"],
            cwd=root, check=True, capture_output=True, text=True, timeout=5,
        )
        return {(root / name).resolve() for name in result.stdout.split("\0") if name}
    except (FileNotFoundError, subprocess.CalledProcessError):
        found = set()
        for folder, dirs, files in os.walk(root):
            dirs[:] = [d for d in dirs if d not in {".git", ".gradle", "build", "node_modules", ".lake"}]
            found.update((Path(folder) / f).resolve() for f in files if f.endswith((".lean", ".tla")))
        return found


def discover_targets(
    registry: dict[str, Any], module_filter: str | None, workspace: dict[str, Any] | None = None,
) -> list[dict[str, Any]]:
    entries = []
    for plane, plane_info in registry["planes"].items():
        for module, entry in plane_info["modules"].items():
            if entry["tier"] in ("A", "B") and entry["status"] == "active":
                entries.append((REAKTOR_ROOT, dict(entry, plane=plane, module=module, directory=f"{plane}/{module}")))
    entries.extend((REAKTOR_ROOT, entry) for entry in registry["proofRoots"])
    if workspace is not None:
        entries.extend((REAKTOR_ROOT.parent, entry) for entry in workspace["proofRoots"])

    targets = []
    for root, entry in entries:
        if module_filter and entry["module"] != module_filter:
            continue
        mod_dir = relative(root, entry["directory"])
        if not entry["specs"] or not entry["implAnchors"]:
            raise ValueError(f"Empty proof or implementation list in {entry['module']}")
        for name in entry["specs"]:
            directory = FORMAL_ROOT / "spine" if entry.get("sharedSpecs") else mod_dir
            spec = relative(directory, name)
            kind = {".lean": "lean4", ".tla": "tlc"}[spec.suffix]
            targets.append({
                "plane": entry["plane"], "module": entry["module"], "entry": entry, "mod_dir": mod_dir,
                "root": root, "kind": kind, "spec": spec, "cfg": spec.with_suffix(".cfg") if kind == "tlc" else None,
                "formal": FORMAL_ROOT, "registry": workspace if root != REAKTOR_ROOT else registry,
            })
    return targets


def check_inventory(
    targets: list[dict[str, Any]], workspace: dict[str, Any] | None, policy: dict[str, Any],
) -> None:
    root = REAKTOR_ROOT if workspace is None else REAKTOR_ROOT.parent
    paths = set()
    outputs = set()
    for key in ("ciBudgetPerSpecSeconds", "ciBudgetTotalSeconds"):
        if not math.isfinite(policy[key]) or policy[key] <= 0:
            raise ValueError(f"Invalid time budget: {key}")
    for t in targets:
        spec, entry = t["spec"], t["entry"]
        label = spec.relative_to(root)
        output = (entry["module"], spec.stem, t["kind"])
        if spec in paths or output in outputs:
            raise ValueError(f"Duplicate proof or verdict: {label}")
        paths.add(spec)
        outputs.add(output)
        if entry["tier"] not in ("A", "B") or not 0 < entry["ciBudgetSeconds"] <= policy["ciBudgetPerSpecSeconds"]:
            raise ValueError(f"Invalid tier or time budget for {label}")
        if not spec.is_file() or (t["cfg"] and not t["cfg"].is_file()):
            raise ValueError(f"Missing registered proof or config: {label}")
        if HOST_PATH_RE.search(spec.read_text(encoding="utf-8")):
            raise ValueError(f"Private host path in {label}")
        if t["kind"] == "lean4":
            code = strip_lean_comments(spec.read_text(encoding="utf-8"))
            t["theorems_hint"] = len(LEAN_THEOREM_RE.findall(code))
            if not t["theorems_hint"] or any(p.search(code) for p in (LEAN_SORRY_RE, LEAN_AXIOM_RE, LEAN_MATHLIB_RE)):
                raise ValueError(f"Invalid standalone proof: {label}")
        for anchor in entry["implAnchors"]:
            if not relative(t["mod_dir"], anchor).is_file():
                raise ValueError(f"Missing implementation anchor for {label}: {anchor}")
        if workspace is not None and entry.get("workspaceSources"):
            for name, expected in entry["workspaceSources"].items():
                sources = list(root.glob(f"*/*/src/*/kotlin/**/{name}"))
                if len(sources) != 1 or digest(sources[0].read_bytes()) != expected:
                    raise ValueError(f"Missing, ambiguous or stale workspace consumer: {name}")
        hook = entry.get("traceReplay", {}).get(spec.stem) if t["kind"] == "tlc" else None
        vector = entry.get("goldenVectors", {}).get(spec.stem) if t["kind"] == "lean4" else None
        edges = entry.get("edgeComparison")
        if entry["bondStatus"] == "bonded":
            if t["kind"] == "lean4":
                if not vector or edges or not vector["recordedImplDigest"]:
                    raise ValueError(f"Expected a golden vector comparison for {label}")
                if not relative(FORMAL_ROOT, vector["recording"]).is_file():
                    raise ValueError(f"Missing golden vector recording for {label}")
                continue
            if bool(hook) == bool(edges):
                raise ValueError(f"Expected exactly one implementation comparison for {label}")
            if edges and edges["source"] not in entry["implAnchors"]:
                raise ValueError(f"Edge comparison must use a registered implementation anchor: {label}")
            if hook and (not hook["recordings"] or not hook["recordedImplDigest"] or
                         any(not relative(FORMAL_ROOT, f).is_file() for f in hook["recordings"])):
                raise ValueError(f"Missing runtime projections for {label}")
        elif entry["bondStatus"] != "design-only" or not entry.get("reviewBy") or hook or edges or vector:
            raise ValueError(f"Invalid bond classification: {label}")
    for archive in (workspace or {}).get("archives", []):
        directory = relative(root, archive["directory"])
        for name in archive["specs"]:
            path = relative(directory, name)
            if not archive["reason"] or path in paths or not path.is_file():
                raise ValueError(f"Invalid archive entry: {name}")
            paths.add(path)
    missing = proof_files(root) - paths
    if missing:
        raise ValueError("Unregistered proof files: " + ", ".join(sorted(str(p.relative_to(root)) for p in missing)))


def main() -> int:
    parser = argparse.ArgumentParser(description="Reaktor formal checker")
    parser.add_argument("--lint", action="store_true", help="Check structure and proof coverage without running solvers")
    parser.add_argument("--verify", action="store_true", help="Run every selected proof and its implementation checks")
    parser.add_argument("--require-tools", action="store_true", help="Compatibility flag. Verification always requires tools")
    parser.add_argument("--module", help="Filter execution to one registered module")
    parser.add_argument("--workspace-registry", type=Path, help="Include workspace proof roots and audit the entire checkout")
    parser.add_argument("--emit-verdicts", type=Path, help="Write per-proof verdicts and a deterministic manifest")
    parser.add_argument("--all", action="store_true", help="Verify all models and registered implementation bonds")
    parser.add_argument("--replay", nargs="?", const=True, type=Path,
                        help="Replay registered traces, or check a supplied JSONL path against its TLC hook")
    args = parser.parse_args()
    if args.all and args.module:
        parser.error("--all cannot be combined with --module")
    if args.all or args.replay is True or (args.require_tools and not args.replay):
        args.verify = True
    if args.emit_verdicts and not args.verify:
        parser.error("--emit-verdicts requires --verify")
    try:
        if args.emit_verdicts:
            # Invalidate an older manifest before linting or launching any tool.
            write_evidence([], args.emit_verdicts)
        registry = load_json(REGISTRY_PATH)
        toolchains = load_json(TOOLCHAINS_PATH)
        workspace = load_json(args.workspace_registry) if args.workspace_registry else None
        errors, warnings, _ = lint(registry, toolchains, None)
        for warning in warnings:
            print(f"[WARN] {warning}")
        all_targets = discover_targets(registry, None, workspace)
        check_inventory(all_targets, workspace, toolchains["policy"])
        targets = [t for t in all_targets if not args.module or t["module"] == args.module]
        print(f"[LINT] {len(all_targets)} registered proofs, {len(targets)} selected.", flush=True)
        if not targets and (args.verify or args.replay):
            errors.append("No active proof selected")
        if not errors and isinstance(args.replay, Path):
            budget = toolchains["policy"]["ciBudgetPerSpecSeconds"]
            deadline = time.monotonic() + budget
            command, _ = probe_tool("tlc", toolchains, deadline)
            errors.extend(replay_trace(args.replay, targets, command, run_bounded, deadline - time.monotonic()))
            if time.monotonic() > deadline:
                errors.append("Replay exceeded its CI budget")
        if not errors and args.verify:
            errors, _ = verify_targets(targets, toolchains, args.emit_verdicts)
    except (KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        errors = [str(error)]
    for error in errors:
        print(f"[ERROR] {error}", file=sys.stderr, flush=True)
    if not errors:
        print("[OK] Verification passed." if args.verify or args.replay else "[LINT] Structure valid. No proofs executed.")
    return int(bool(errors))


if __name__ == "__main__":
    raise SystemExit(main())
