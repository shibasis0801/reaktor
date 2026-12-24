"""Run the same full replay gate in CI and in a source checkout."""

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import check
import replay
import verification
from test_check import cli

SPINE = {
    "CheckFlight", "reaktor-actor", "reaktor-gate", "reaktor-rffi", "reaktor-state",
    "reaktor-struct", "reaktor-v3", "reaktor-work",
}


class SpineTests(unittest.TestCase):
    def test_full_replay_requires_both_comparisons_for_each_spine_module(self):
        with tempfile.TemporaryDirectory() as folder:
            result = cli("--all", "--replay", "--emit-verdicts", folder)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            output = Path(folder)
            manifest = check.load_json(output / "manifest.json")
            self.assertTrue(manifest["passed"])
            observed = {name: set() for name in SPINE}
            for name in manifest["proofs"]:
                verdict = check.load_json(output / name)
                if verdict["module"] in observed:
                    observed[verdict["module"]].add(verdict["implementationVerdict"])
                    if verdict["checker"] == "lean4":
                        self.assertGreater(verdict["metrics"]["valuesCompared"], 0)
                        self.assertEqual(len(verdict["vectorDigests"]), 1)
            for name, comparisons in observed.items():
                self.assertEqual(comparisons, {"recordings-replayed", "vectors-match"}, name)

    def test_used_approval_cannot_be_used_again(self):
        events = replay.read_trace(check.FORMAL_ROOT / "traces/reaktor-gate.jsonl")
        events.append(dict(events[-1], seq=len(events)))
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "reuse.jsonl"
            path.write_text("\n".join(map(json.dumps, events)))
            result = cli("--replay", str(path))
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("TLC trace replay failed", result.stderr)

    def test_vector_comparison_rejects_missing_duplicate_divergent_and_non_integer_data(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "observed.json"
            path.write_text("[1, 0]")
            self.assertEqual(verification.compare_vector("VECTOR [1, 0]", path), 2)
            for text in ("", "VECTOR [1,0]\nVECTOR [1,0]", "VECTOR [0,1]", "VECTOR [true,0]", "VECTOR []"):
                with self.subTest(text=text), self.assertRaises(ValueError):
                    verification.compare_vector(text, path)
            path.write_text("[1.0, 0]")
            with self.assertRaises(ValueError):
                verification.compare_vector("VECTOR [1,0]", path)

    def test_coverage_includes_every_planned_and_active_obligation(self):
        registry = check.load_json(check.REGISTRY_PATH)
        entries = {name: entry for plane in registry["planes"].values()
                   for name, entry in plane["modules"].items() if entry["tier"] in ("A", "B")}
        entries.update({entry["module"]: entry for entry in registry["proofRoots"]})
        coverage = (check.FORMAL_ROOT / "COVERAGE.md").read_text()
        active, planned = coverage.split("## Planned obligations")
        for name, entry in entries.items():
            pending = entry.get("status") == "planned"
            self.assertEqual(entry["bondStatus"], "planned" if pending else "bonded", name)
            self.assertIn(f"| {name} |", planned if pending else active)
            self.assertNotIn(f"| {name} |", active if pending else planned)

    def test_native_observations_match_recordings(self):
        program = check.FORMAL_ROOT / "native/ffi.py"
        subprocess.run([sys.executable, "-B", str(program)], check=True, timeout=50)

    def test_struct_outputs_match_the_wire_spec(self):
        generator = check.REAKTOR_ROOT / "plane-origin/reaktor-struct/spec/gen_spec.py"
        subprocess.run([sys.executable, "-B", str(generator), "--check"], check=True, timeout=5)
