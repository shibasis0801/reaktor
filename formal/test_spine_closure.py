"""Regression tests for complete Reaktor+ core spine closure (`q-spine`)."""

from __future__ import annotations

import copy
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import check
import spine_audit
import verification


class SpineClosureAuditTests(unittest.TestCase):
    def setUp(self) -> None:
        self.registry = check.load_json(check.REGISTRY_PATH)
        self.toolchains = check.load_json(check.TOOLCHAINS_PATH)

    def test_live_framework_spine_passes_closure_audit_with_zero_drift(self) -> None:
        errors, summary = spine_audit.audit_spine_closure(self.registry, self.toolchains)
        self.assertEqual(errors, [], "\n".join(errors))
        self.assertTrue(summary["passed"])
        self.assertEqual(summary["coreSpineBonded"], len(spine_audit.CORE_SPINE_MODULES))
        self.assertEqual(summary["driftedDigests"], 0)
        self.assertGreaterEqual(summary["targetsChecked"], 23)

    def test_cli_exits_zero_and_emits_structured_json(self) -> None:
        result = subprocess.run(
            [sys.executable, "-B", str(check.FORMAL_ROOT / "spine_audit.py"), "--json"],
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        payload = json.loads(result.stdout)
        self.assertTrue(payload["summary"]["passed"])
        self.assertEqual(payload["errors"], [])

    def test_rejects_dormant_design_only_framework_module(self) -> None:
        mutated = copy.deepcopy(self.registry)
        entry = mutated["planes"]["plane-origin"]["modules"]["reaktor-state"]
        entry["bondStatus"] = "design-only"
        entry["reviewBy"] = "2027-01-01"
        entry.pop("traceReplay", None)
        entry.pop("goldenVectors", None)
        errors, summary = spine_audit.audit_spine_closure(mutated, self.toolchains)
        self.assertFalse(summary["passed"])
        self.assertTrue(any("dormant" in err.lower() or "design-only" in err.lower() for err in errors), errors)

    def test_rejects_stale_implementation_digest_drift(self) -> None:
        mutated = copy.deepcopy(self.registry)
        mutated["planes"]["plane-origin"]["modules"]["reaktor-v3"]["traceReplay"]["CommitLease"][
            "recordedImplDigest"
        ] = "sha256:" + "0" * 64
        errors, summary = spine_audit.audit_spine_closure(mutated, self.toolchains)
        self.assertFalse(summary["passed"])
        self.assertEqual(summary["driftedDigests"], 1)
        self.assertTrue(any("Stale implementation digest" in err and "reaktor-v3" in err for err in errors), errors)

    def test_rejects_missing_golden_vector_slice_on_core_spine_module(self) -> None:
        mutated = copy.deepcopy(self.registry)
        entry = mutated["planes"]["plane-work"]["modules"]["reaktor-work"]
        entry["specs"] = ["CursorExpiry.tla"]
        entry.pop("goldenVectors", None)
        errors, summary = spine_audit.audit_spine_closure(mutated, self.toolchains)
        self.assertFalse(summary["passed"])
        self.assertTrue(any("reaktor-work" in err for err in errors), errors)

    def test_rejects_corrupt_trace_and_invalid_golden_vector(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            bad_trace = root / "bad.jsonl"
            bad_trace.write_text(
                json.dumps(
                    {
                        "schemaVersion": "reaktor.formal.trace/v1",
                        "seq": 0,
                        "module": "reaktor-gate",
                        "spec": "ApprovalUse",
                        "action": "Init",
                        "actor": "runtime",
                        "state": {"value": 0},
                    }
                )
                + "\n"
                + json.dumps(
                    {
                        "schemaVersion": "reaktor.formal.trace/v1",
                        "seq": 1,
                        "module": "reaktor-gate",
                        "spec": "ApprovalUse",
                        "action": "ForgedAction",
                        "actor": "runtime",
                        "state": {"value": 1},
                    }
                )
                + "\n",
                encoding="utf-8",
            )
            trace_errors = spine_audit.validate_trace_recording(
                bad_trace,
                "reaktor-gate",
                "ApprovalUse",
                {"variables": ["value"], "actions": {"Approve": [], "Use": []}},
            )
            self.assertTrue(any("ForgedAction" in err for err in trace_errors), trace_errors)

            bad_vec = root / "bad.json"
            bad_vec.write_text("[1, true, 3]", encoding="utf-8")
            vec_errors = spine_audit.validate_golden_vector(bad_vec)
            self.assertTrue(vec_errors)

    def test_rejects_inflated_ci_budget_or_relaxed_lean_policy(self) -> None:
        relaxed_sorry = copy.deepcopy(self.toolchains)
        relaxed_sorry["policy"]["allowSorry"] = True
        self.assertTrue(any("allowSorry" in e for e in spine_audit.audit_toolchains(relaxed_sorry)))

        inflated_budget = copy.deepcopy(self.toolchains)
        inflated_budget["policy"]["ciBudgetPerSpecSeconds"] = 30
        self.assertTrue(any("ciBudgetPerSpecSeconds" in e for e in spine_audit.audit_toolchains(inflated_budget)))

    def test_bond_manifest_audit_accepts_valid_and_rejects_tampered_verdict(self) -> None:
        with tempfile.TemporaryDirectory() as folder:
            out = Path(folder)
            verdict = {
                "schemaVersion": "reaktor.formal.verdict/v1",
                "module": "reaktor-v3",
                "plane": "plane-origin",
                "tier": "A",
                "specPath": "formal/spine/CommitLease.tla",
                "configPath": "formal/spine/CommitLease.cfg",
                "specDigest": "sha256:" + "a" * 64,
                "configDigest": "sha256:" + "b" * 64,
                "implAnchors": ["Store.kt"],
                "implDigest": "sha256:" + "c" * 64,
                "registryDigest": "sha256:" + "d" * 64,
                "toolchainDigest": "sha256:" + "e" * 64,
                "runnerDigest": "sha256:" + "f" * 64,
                "traceDigests": {},
                "vectorDigests": {},
                "checker": "tlc",
                "checkerVersion": "2.19",
                "evidenceLevel": "mechanical",
                "bondStatus": "bonded",
                "bondEvidence": ["verified"],
                "metrics": {"distinctStates": 3},
                "assumptions": ["bounded"],
                "modelPassed": True,
                "implementationVerdict": "recordings-replayed",
                "passed": True,
                "failureSummary": None,
                "generatedAtUtc": "2026-01-01T00:00:00Z",
                "elapsedSeconds": 0.5,
            }
            verification.write_evidence([verdict], out)
            self.assertEqual(spine_audit.audit_bond_manifest(out), [])

            # Tamper with stored verdict after manifest generation.
            verdict_file = out / "reaktor-v3.CommitLease.tlc.verdict.json"
            tampered = check.load_json(verdict_file)
            tampered["implDigest"] = "sha256:" + "9" * 64
            verdict_file.write_text(json.dumps(tampered, indent=2), encoding="utf-8")
            tamper_errors = spine_audit.audit_bond_manifest(out)
            self.assertTrue(any("digest mismatch" in e for e in tamper_errors), tamper_errors)

    def test_private_host_path_detector_flags_usernames_and_allows_ellipsis_docs(self) -> None:
        mac_prefix = "/Us" + "ers/"
        linux_prefix = "/ho" + "me/"
        self.assertIsNone(spine_audit.PRIVATE_HOST_PATH_RE.search(f"Avoid {mac_prefix}... or {linux_prefix}..."))
        self.assertIsNotNone(spine_audit.PRIVATE_HOST_PATH_RE.search(f"path = {mac_prefix}alice/workspace"))
        self.assertIsNotNone(spine_audit.PRIVATE_HOST_PATH_RE.search(f"path = {linux_prefix}runner/work"))


if __name__ == "__main__":
    unittest.main()
