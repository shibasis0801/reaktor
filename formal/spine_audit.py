#!/usr/bin/env python3
"""
Reaktor+ Core Spine Closure Auditor (`q-spine`).

Audits attributable evidence across the complete Reaktor framework formal spine without
requiring external solver binaries at lint time, while verifying:
  - 100% 12-plane disk module classification and Tier C exclusion;
  - zero dormant-only (`design-only` / unbonded) claims in active framework modules;
  - live SHA-256 `recordedImplDigest` parity against every implementation anchor on disk;
  - dual-slice (TLA+ trace replay + Lean 4 golden vector) bond closure for all 8 core spine targets;
  - JSONL trace & integer golden-vector structural validity (non-trivial, contiguous, typed);
  - production consumer & spine crossover record presence;
  - COVERAGE.md active vs. planned honesty;
  - pinned toolchain & CI latency budget conformance;
  - public export hygiene (no private host paths in specs, READMEs, or settings.gradle.kts);
  - optional manifest integrity check when emitted bond verdicts are supplied.
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path
from typing import Any

import check
import replay
import verification

PRIVATE_HOST_PATH_RE = re.compile(r"(?:/Users/|/home/)(?!\.\.\.)[A-Za-z0-9][A-Za-z0-9_.-]*")

CORE_SPINE_MODULES = frozenset({
    "CheckFlight",
    "reaktor-actor",
    "reaktor-gate",
    "reaktor-rffi",
    "reaktor-state",
    "reaktor-struct",
    "reaktor-v3",
    "reaktor-work",
})

REQUIRED_TRACE_KEYS = frozenset({"schemaVersion", "seq", "module", "spec", "action", "state"})
EXPECTED_TRACE_SCHEMA = "reaktor.formal.trace/v1"
EXPECTED_VERDICT_SCHEMA = "reaktor.formal.verdict/v1"

PRODUCTION_CONSUMER_ANCHORS = {
    "reaktor-v3": (
        "plane-origin/reaktor-v3/src/commonMain/kotlin/dev/shibasis/reaktor/work/graph/Store.kt",
        "plane-origin/reaktor-v3/src/commonMain/kotlin/dev/shibasis/reaktor/work/graph/spine/V3Spine.kt",
        "plane-origin/reaktor-v3/src/commonMain/kotlin/dev/shibasis/reaktor/work/graph/federation/ForeignCommitment.kt",
        "plane-origin/reaktor-v3/src/commonMain/kotlin/dev/shibasis/reaktor/work/graph/privacy/ScopedReadView.kt",
    ),
    "reaktor-work": (
        "plane-work/reaktor-work/src/commonMain/kotlin/dev/shibasis/reaktor/work/Work.kt",
        "plane-work/reaktor-work/src/commonMain/kotlin/dev/shibasis/reaktor/work/spine/WorkSpine.kt",
        "plane-work/reaktor-work/src/jvmTest/kotlin/dev/shibasis/reaktor/work/spine/Crossover.md",
    ),
    "reaktor-state": (
        "plane-origin/reaktor-state/src/commonMain/kotlin/dev/shibasis/reaktor/state/StateMachine.kt",
        "plane-origin/reaktor-state/src/commonMain/kotlin/dev/shibasis/reaktor/state/MachineInstance.kt",
    ),
    "reaktor-actor": (
        "plane-origin/reaktor-actor/src/commonMain/kotlin/dev/shibasis/reaktor/actor/ActorNode.kt",
        "plane-origin/reaktor-actor/src/commonMain/kotlin/dev/shibasis/reaktor/actor/MachineActor.kt",
    ),
    "reaktor-struct": (
        "plane-origin/reaktor-struct/src/commonMain/kotlin/dev/shibasis/reaktor/struct/Admission.kt",
        "plane-origin/reaktor-struct/src/commonMain/kotlin/dev/shibasis/reaktor/struct/wire/BlockVerifier.kt",
        "plane-origin/reaktor-struct/src/commonMain/kotlin/dev/shibasis/reaktor/struct/delta/RsDelta.kt",
    ),
    "reaktor-gate": (
        "plane-work/reaktor-gate/src/commonMain/kotlin/dev/shibasis/reaktor/tooling/EffectSafety.kt",
        "plane-work/reaktor-gate/src/commonMain/kotlin/dev/shibasis/reaktor/tooling/mcp/door/ApprovalLifecycle.kt",
    ),
    "reaktor-core": (
        "plane-origin/reaktor-core/src/commonMain/kotlin/dev/shibasis/reaktor/core/identity/StableIds.kt",
        "plane-origin/reaktor-core/src/commonMain/kotlin/dev/shibasis/reaktor/core/time/Clock.kt",
    ),
    "reaktor-io": (
        "plane-origin/reaktor-io/src/jvmMain/kotlin/dev/shibasis/reaktor/io/process/ChildProcess.kt",
    ),
}


def validate_trace_recording(path: Path, expected_module: str, expected_spec: str, hook: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    try:
        events = replay.read_trace(path)
    except (OSError, ValueError, json.JSONDecodeError) as error:
        return [f"Invalid trace {path.name}: {error}"]
    declared_vars = set(hook.get("variables", []))
    declared_actions = set(hook.get("actions", {}).keys()) | {"Init"}
    for event in events:
        missing = REQUIRED_TRACE_KEYS - set(event.keys())
        if missing:
            errors.append(f"Trace {path.name} seq={event.get('seq')} missing keys: {sorted(missing)}")
            continue
        if event["schemaVersion"] != EXPECTED_TRACE_SCHEMA:
            errors.append(f"Trace {path.name} unexpected schemaVersion: {event['schemaVersion']}")
        if event["module"] != expected_module or event["spec"] != expected_spec:
            errors.append(
                f"Trace {path.name} target mismatch: got {event['module']}/{event['spec']}, "
                f"expected {expected_module}/{expected_spec}"
            )
        if event["action"] not in declared_actions:
            errors.append(f"Trace {path.name} undeclared action '{event['action']}'")
        state = event.get("state")
        if not isinstance(state, dict) or not declared_vars.issubset(state.keys()):
            errors.append(
                f"Trace {path.name} seq={event['seq']} state missing variables {sorted(declared_vars)}"
            )
    return errors


def validate_golden_vector(path: Path) -> list[str]:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        return [f"Invalid golden vector {path.name}: {error}"]
    if not isinstance(data, list) or not data or any(type(v) is not int for v in data):
        return [f"Golden vector {path.name} must be a non-empty list of integers"]
    return []


def audit_toolchains(toolchains: dict[str, Any]) -> list[str]:
    errors: list[str] = []
    policy = toolchains.get("policy", {})
    if not policy.get("noMathlib", False):
        errors.append("Toolchain policy must enforce noMathlib=true")
    if policy.get("allowSorry", True):
        errors.append("Toolchain policy must enforce allowSorry=false")
    if policy.get("allowCustomAxioms", True):
        errors.append("Toolchain policy must enforce allowCustomAxioms=false")
    if "bend2" not in policy.get("retiredLanguages", []):
        errors.append("Toolchain policy must keep bend2 retired")
    per_spec = policy.get("ciBudgetPerSpecSeconds", 0)
    total = policy.get("ciBudgetTotalSeconds", 0)
    if not (0 < per_spec <= 5):
        errors.append(f"ciBudgetPerSpecSeconds must be in (0, 5], got {per_spec}")
    if not (0 < total <= 15):
        errors.append(f"ciBudgetTotalSeconds must be in (0, 15], got {total}")

    tools = toolchains.get("toolchains", {})
    lean = tools.get("lean4", {})
    tla = tools.get("tlaPlus", {})
    if not lean.get("version") or not lean.get("envVar"):
        errors.append("Lean 4 toolchain pin missing version or envVar")
    sha = tla.get("sha256", "")
    if not tla.get("version") or len(sha) != 64 or any(c not in "0123456789abcdef" for c in sha):
        errors.append("TLA+ toolchain pin missing version or 64-hex sha256")
    if tla.get("javaMinimum", 0) < 21:
        errors.append(f"TLA+ javaMinimum must be >= 21, got {tla.get('javaMinimum')}")
    return errors


def audit_coverage_ledger(registry: dict[str, Any], coverage_path: Path) -> list[str]:
    if not coverage_path.is_file():
        return [f"Missing coverage ledger: {coverage_path}"]
    text = coverage_path.read_text(encoding="utf-8")
    if "## Planned obligations" not in text:
        return ["COVERAGE.md missing '## Planned obligations' section"]
    active_section, planned_section = text.split("## Planned obligations", 1)
    entries = {
        name: entry
        for plane in registry.get("planes", {}).values()
        for name, entry in plane.get("modules", {}).items()
        if entry.get("tier") in ("A", "B")
    }
    for root in registry.get("proofRoots", []):
        entries[root["module"]] = root

    errors: list[str] = []
    for name, entry in sorted(entries.items()):
        marker = f"| {name} |"
        is_planned = entry.get("status") == "planned"
        if is_planned:
            if entry.get("bondStatus") != "planned":
                errors.append(f"Planned module {name} must have bondStatus='planned', got '{entry.get('bondStatus')}'")
            if marker not in planned_section or marker in active_section:
                errors.append(f"Planned module {name} misclassified in COVERAGE.md")
        else:
            if entry.get("bondStatus") != "bonded":
                errors.append(
                    f"Active framework target {name} cannot be dormant/design-only "
                    f"(expected bondStatus='bonded', got '{entry.get('bondStatus')}')"
                )
            if marker not in active_section or marker in planned_section:
                errors.append(f"Active target {name} misclassified in COVERAGE.md")
    return errors


def audit_bond_manifest(manifest_dir: Path) -> list[str]:
    manifest_path = manifest_dir / "manifest.json"
    if not manifest_path.is_file():
        return [f"Missing formal bond manifest: {manifest_path}"]
    manifest = check.load_json(manifest_path)
    errors: list[str] = []
    if manifest.get("passed") is not True:
        errors.append(f"Bond manifest {manifest_path} is not passed")
    proofs = manifest.get("proofs", {})
    if not proofs:
        return errors + [f"Bond manifest {manifest_path} lists zero proofs"]
    for filename, expected_digest in sorted(proofs.items()):
        verdict_path = manifest_dir / filename
        if not verdict_path.is_file():
            errors.append(f"Missing verdict referenced by manifest: {filename}")
            continue
        verdict = check.load_json(verdict_path)
        if verdict.get("schemaVersion") != EXPECTED_VERDICT_SCHEMA:
            errors.append(f"Verdict {filename} has unexpected schemaVersion: {verdict.get('schemaVersion')}")
        if verdict.get("passed") is not True or verdict.get("modelPassed") is not True:
            errors.append(f"Verdict {filename} did not pass (passed={verdict.get('passed')})")
        stable = {
            k: v
            for k, v in verdict.items()
            if k not in {"elapsedSeconds", "generatedAtUtc", "failureSummary", "evidenceDigest"}
        }
        actual_digest = verification.digest(verification.canonical(stable))
        if actual_digest != expected_digest or verdict.get("evidenceDigest") != expected_digest:
            errors.append(f"Verdict {filename} digest mismatch against manifest")
    return errors


def audit_spine_closure(
    registry: dict[str, Any],
    toolchains: dict[str, Any],
    workspace: dict[str, Any] | None = None,
    reaktor_root: Path = check.REAKTOR_ROOT,
    formal_root: Path = check.FORMAL_ROOT,
    manifest_dir: Path | None = None,
) -> tuple[list[str], dict[str, Any]]:
    errors: list[str] = []

    lint_errors, _, active_specs = check.lint(registry, toolchains, None)
    errors.extend(lint_errors)
    errors.extend(audit_toolchains(toolchains))
    errors.extend(audit_coverage_ledger(registry, formal_root / "COVERAGE.md"))

    try:
        targets = check.discover_targets(registry, None, workspace)
        check.check_inventory(targets, workspace, toolchains["policy"])
    except (KeyError, TypeError, ValueError, OSError) as error:
        return errors + [str(error)], {
            "activeSpecs": active_specs,
            "targetsChecked": 0,
            "coreSpineBonded": 0,
            "coreSpineRequired": len(CORE_SPINE_MODULES),
            "driftedDigests": 0,
            "passed": False,
        }

    spine_slices: dict[str, set[str]] = {name: set() for name in CORE_SPINE_MODULES}
    drifted = 0
    for target in targets:
        entry = target["entry"]
        spec = target["spec"]
        module = target["module"]
        is_framework = target["root"] == reaktor_root
        if is_framework and entry.get("bondStatus") != "bonded":
            errors.append(f"Dormant/unbonded active framework target rejected: {module}/{spec.name}")
            continue
        if is_framework and not entry.get("bondEvidence"):
            errors.append(f"Active framework target missing bondEvidence: {module}/{spec.name}")

        actual_digest = verification.sha256_paths(target["mod_dir"], entry["implAnchors"])
        if target["kind"] == "tlc":
            hook = entry.get("traceReplay", {}).get(spec.stem)
            if hook:
                if hook["recordedImplDigest"] != actual_digest:
                    drifted += 1
                    errors.append(
                        f"Stale implementation digest for {module}/{spec.name} traceReplay: "
                        f"recorded={hook['recordedImplDigest']} actual={actual_digest}"
                    )
                for rec in hook["recordings"]:
                    errors.extend(validate_trace_recording(formal_root / rec, module, spec.stem, hook))
                if module in spine_slices:
                    spine_slices[module].add("tlc")
        elif target["kind"] == "lean4":
            vector = entry.get("goldenVectors", {}).get(spec.stem)
            if vector:
                if vector["recordedImplDigest"] != actual_digest:
                    drifted += 1
                    errors.append(
                        f"Stale implementation digest for {module}/{spec.name} goldenVectors: "
                        f"recorded={vector['recordedImplDigest']} actual={actual_digest}"
                    )
                errors.extend(validate_golden_vector(formal_root / vector["recording"]))
                if module in spine_slices:
                    spine_slices[module].add("lean4")

    for module, slices in sorted(spine_slices.items()):
        if slices != {"tlc", "lean4"}:
            errors.append(f"Core spine module {module} missing dual-slice bond closure (found={sorted(slices)})")

    for module, rel_paths in sorted(PRODUCTION_CONSUMER_ANCHORS.items()):
        for rel in rel_paths:
            anchor = reaktor_root / rel
            if not anchor.is_file() or anchor.stat().st_size == 0:
                errors.append(f"Missing or empty production consumer anchor for {module}: {rel}")

    settings = reaktor_root / "settings.gradle.kts"
    if not settings.is_file():
        errors.append("Missing reaktor/settings.gradle.kts")
    else:
        settings_text = settings.read_text(encoding="utf-8")
        if "ModuleProfile.parse" not in settings_text or "includeReaktorModules" not in settings_text:
            errors.append(
                "reaktor/settings.gradle.kts must drive selection via ModuleProfile + includeReaktorModules"
            )
        if PRIVATE_HOST_PATH_RE.search(settings_text):
            errors.append("Private host path leaked into reaktor/settings.gradle.kts")

    audited_suffixes = {".md", ".json", ".py", ".tla", ".cfg", ".lean", ".kt", ".cpp"}
    for tracked in sorted(formal_root.rglob("*")):
        if not tracked.is_file() or tracked.suffix not in audited_suffixes:
            continue
        if "build" in tracked.relative_to(formal_root).parts:
            continue
        if PRIVATE_HOST_PATH_RE.search(tracked.read_text(encoding="utf-8", errors="ignore")):
            errors.append(f"Private host path leaked into formal/{tracked.relative_to(formal_root)}")

    if manifest_dir is not None:
        errors.extend(audit_bond_manifest(manifest_dir))

    summary = {
        "activeSpecs": active_specs,
        "targetsChecked": len(targets),
        "coreSpineBonded": sum(1 for slices in spine_slices.values() if slices == {"tlc", "lean4"}),
        "coreSpineRequired": len(CORE_SPINE_MODULES),
        "driftedDigests": drifted,
        "passed": not errors,
    }
    return errors, summary


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit complete Reaktor+ core spine closure")
    parser.add_argument("--workspace-registry", type=Path, help="Optional workspace formal registry JSON")
    parser.add_argument("--check-manifest", type=Path, help="Optional directory containing manifest.json + verdicts")
    parser.add_argument("--json", action="store_true", help="Emit JSON summary to stdout")
    args = parser.parse_args()

    registry = check.load_json(check.REGISTRY_PATH)
    toolchains = check.load_json(check.TOOLCHAINS_PATH)
    workspace = check.load_json(args.workspace_registry) if args.workspace_registry else None
    errors, summary = audit_spine_closure(
        registry=registry,
        toolchains=toolchains,
        workspace=workspace,
        manifest_dir=args.check_manifest,
    )
    if args.json:
        print(json.dumps({"summary": summary, "errors": errors}, sort_keys=True, indent=2))
    else:
        print(
            f"[SPINE-AUDIT] targets={summary['targetsChecked']} "
            f"coreSpine={summary['coreSpineBonded']}/{summary['coreSpineRequired']} "
            f"drifted={summary['driftedDigests']}"
        )
        for error in errors:
            print(f"[ERROR] {error}", file=sys.stderr)
        if not errors:
            print("[OK] Reaktor core spine closure audit passed.")
    return int(bool(errors))


if __name__ == "__main__":
    raise SystemExit(main())
