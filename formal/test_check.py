"""Proof runner regressions. Integration checks use the pinned TLC jar and recorded projections."""

import copy
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

import check
import edges
import replay
import verification as runner

REGISTRY = check.load_json(check.REGISTRY_PATH)
PINS = check.load_json(check.TOOLCHAINS_PATH)
RECORDING = check.FORMAL_ROOT / "traces" / "timer-expiry.jsonl"


def cli(*args, **env):
    return subprocess.run([sys.executable, "-B", str(check.FORMAL_ROOT / "check.py"), *args],
                          capture_output=True, text=True, timeout=25, env={**os.environ, **env})


class InventoryTests(unittest.TestCase):
    def test_lint_without_tools_never_claims_verification(self):
        result = cli("--lint", LEAN_BIN="", TLA2TOOLS_JAR="")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("No proofs executed", result.stdout)

    def test_no_empty_success(self):
        result = cli("--verify", "--module", "unregistered")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("No active proof selected", result.stderr)

    def test_inventory_catches_unregistered_proof_and_duplicate(self):
        targets = check.discover_targets(REGISTRY, None)
        check.check_inventory(targets, None, PINS["policy"])
        with self.assertRaisesRegex(ValueError, "Unregistered proof"):
            check.check_inventory(targets[:-1], None, PINS["policy"])
        with self.assertRaisesRegex(ValueError, "Duplicate proof"):
            check.check_inventory(targets + [targets[-1]], None, PINS["policy"])

    def test_cannot_downgrade_a_bond_or_increase_budget(self):
        for field, value, reason in [
            ("traceReplay", {}, "implementation comparison"), ("ciBudgetSeconds", 6, "time budget"),
            ("ciBudgetSeconds", 0, "time budget"), ("implAnchors", ["missing.kt"], "implementation anchor"),
        ]:
            with self.subTest(field=field, value=value):
                targets = check.discover_targets(copy.deepcopy(REGISTRY), None)
                hitl = next(t for t in targets if t["module"] == "reaktor-hitl")
                hitl["entry"][field] = value
                with self.assertRaisesRegex(ValueError, reason):
                    check.check_inventory(targets, None, PINS["policy"])


class CheckerTests(unittest.TestCase):
    def test_missing_tools_emit_only_failed_verdicts_by_default(self):
        with tempfile.TemporaryDirectory() as folder:
            result = cli("--verify", "--module", "reaktor-struct", "--emit-verdicts", folder,
                         LEAN_BIN="", TLA2TOOLS_JAR="")
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("Set LEAN_BIN", result.stderr)
            self.assertIn("Set TLA2TOOLS_JAR", result.stderr)
            manifest = check.load_json(Path(folder) / "manifest.json")
            self.assertFalse(manifest["passed"])
            self.assertEqual(len(manifest["proofs"]), 2)
            for name in manifest["proofs"]:
                verdict = check.load_json(Path(folder) / name)
                self.assertFalse(verdict["passed"])
                self.assertFalse(verdict["modelPassed"])
                self.assertEqual(verdict["implementationVerdict"], "not-checked")
                self.assertTrue(verdict["failureSummary"])

    def test_failed_selection_invalidates_older_green_evidence(self):
        with tempfile.TemporaryDirectory() as folder:
            manifest = Path(folder) / "manifest.json"
            manifest.write_text('{"passed": true}')
            result = cli("--require-tools", "--module", "unregistered", "--emit-verdicts", folder)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse(check.load_json(manifest)["passed"])

    def test_wrong_binary_and_wrong_jar_fail_before_execution(self):
        result = cli("--verify", "--module", "reaktor-struct", "--require-tools",
                     LEAN_BIN=sys.executable, TLA2TOOLS_JAR=str(check.REGISTRY_PATH))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("SHA-256 mismatch", result.stderr)
        self.assertIn("Cannot verify lean4 tool version", result.stderr)

    def test_version_pin_and_java_minimum_apply_to_real_tlc(self):
        pins = copy.deepcopy(PINS)
        pins["toolchains"]["tlaPlus"]["version"] = "0.0"
        with self.assertRaisesRegex(ValueError, "version mismatch"):
            runner.probe_tool("tlc", pins, time.monotonic() + 5)
        pins["toolchains"]["tlaPlus"]["javaMinimum"] = 999
        with self.assertRaisesRegex(ValueError, "Java 999"):
            runner.probe_tool("tlc", pins, time.monotonic() + 5)

    def test_parallel_tlc_runs_extract_modules_in_private_directories(self):
        command, _ = runner.probe_tool("tlc", PINS, time.monotonic() + 5)
        with tempfile.TemporaryDirectory() as left, tempfile.TemporaryDirectory() as right:
            for folder in (Path(left), Path(right)):
                java, option, *args = replay.isolated_tlc(command, folder)
                self.assertEqual([java, *args], command)
                result = runner.run_bounded([java, option, "-XshowSettings:properties", "-version"], 5)
                self.assertEqual(result.returncode, 0)
                self.assertIn(f"java.io.tmpdir = {folder.resolve()}", result.stderr)

    def test_real_process_timeout_and_exhausted_suite(self):
        result = runner.run_bounded([sys.executable, "-B", "-c", "import time; time.sleep(5)"], 0.05)
        self.assertEqual(result.returncode, 124)
        self.assertIn("timed out", result.stderr)
        targets = check.discover_targets(REGISTRY, "reaktor-hitl")
        pins = copy.deepcopy(PINS)
        pins["policy"]["ciBudgetTotalSeconds"] = 0.000001
        errors, verdicts = runner.verify_targets(targets, pins)
        self.assertIn("Total verification budget exceeded", errors)
        self.assertFalse(verdicts[0]["passed"])

    def test_per_proof_deadline_cannot_be_extended_by_solver_or_replay(self):
        targets = check.discover_targets(REGISTRY, "reaktor-hitl")
        command, version = runner.probe_tool("tlc", PINS, time.monotonic() + 5)
        target = targets[0]
        target["entry"]["ciBudgetSeconds"] = 0.000001
        verdict = runner.check_target(target, PINS, (command, version), time.monotonic() + 5)
        self.assertFalse(verdict["passed"])
        self.assertFalse(verdict["modelPassed"])
        errors = replay.replay_trace(RECORDING, targets, command, runner.run_bounded, 0)
        self.assertIn("Replay exceeded", errors[0])

    def test_model_and_implementation_are_separate_verdicts(self):
        targets = check.discover_targets(copy.deepcopy(REGISTRY), "reaktor-hitl")
        hook = targets[0]["entry"]["traceReplay"]["ChallengeLifecycle"]
        hook["recordedImplDigest"] = "sha256:" + "0" * 64
        errors, verdicts = runner.verify_targets(targets, PINS)
        self.assertIn("Implementation changed", errors[0])
        self.assertTrue(verdicts[0]["modelPassed"])
        self.assertEqual(verdicts[0]["implementationVerdict"], "failed")
        self.assertFalse(verdicts[0]["passed"])

    def test_real_replays_and_stable_manifest(self):
        with tempfile.TemporaryDirectory() as folder:
            output = Path(folder)
            result = cli("--verify", "--module", "reaktor-hitl", "--emit-verdicts", folder, SOURCE_DATE_EPOCH="0")
            self.assertEqual(result.returncode, 0, result.stderr)
            manifest = check.load_json(output / "manifest.json")
            self.assertTrue(manifest["passed"])
            name = next(iter(manifest["proofs"]))
            verdict = check.load_json(output / name)
            schema = check.load_json(check.FORMAL_ROOT / "verdict.schema.json")
            self.assertLessEqual(set(schema["required"]), set(verdict))
            self.assertLessEqual(set(verdict), set(schema["properties"]))
            self.assertEqual(verdict["generatedAtUtc"], "1970-01-01T00:00:00Z")
            self.assertEqual(verdict["implementationVerdict"], "recordings-replayed")
            self.assertEqual(len(verdict["traceDigests"]), 3)
            self.assertGreater(verdict["metrics"]["distinctStates"], 0)
            verdict["elapsedSeconds"] += 1
            runner.write_evidence([verdict], output)
            self.assertEqual(manifest, check.load_json(output / "manifest.json"))
            verdict["configDigest"] = runner.digest(b"modified")
            runner.write_evidence([verdict], output)
            self.assertNotEqual(manifest, check.load_json(output / "manifest.json"))


class ComparisonTests(unittest.TestCase):
    def test_nontrivial_trace_and_contiguous_sequences(self):
        lines = RECORDING.read_text().splitlines()
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "events.jsonl"
            for selection, reason in [([0], "transition"), ([0, 2], "contiguous"), ([0, 1, 1], "contiguous")]:
                path.write_text("\n".join(lines[i] for i in selection))
                with self.assertRaisesRegex(ValueError, reason):
                    replay.read_trace(path)

    def test_unreachable_post_state_fails_real_tlc_replay(self):
        events = replay.read_trace(RECORDING)
        events[-1]["state"]["settlements"] += 1
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "invalid.jsonl"
            path.write_text("\n".join(map(json.dumps, events)))
            result = cli("--replay", str(path))
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("TLC trace replay failed", result.stderr)

    def test_replay_rejects_actor_disagreement(self):
        event = {"action": "Resolve", "actor": "agent", "args": {"actor": "reviewer"}}
        with self.assertRaisesRegex(ValueError, "actor contradicts"):
            replay.action_expression(event, {"Resolve": ["actor"]})

    def test_relation_checks_every_choice_and_both_directions(self):
        model = 'Edges == {<<"A","B">>, <<"B","B">>, <<"B","C">>, <<"C","B">>}'
        source = """
            val move1 by move(setOf(S.A, S.C), into = S.B)
            val move2 by choice(S.B to setOf(S.B, S.C))
        """
        hook = {"enum": "S", "operator": "Edges"}
        self.assertEqual(edges.compare_edges(model, source, hook), 4)
        with self.assertRaisesRegex(ValueError, "Edge mismatch"):
            edges.compare_edges(model, source.replace("S.B, S.C", "S.A, S.C"), hook)
        with self.assertRaisesRegex(ValueError, "Unsupported move"):
            edges.compare_edges(model, source.replace("into = S.B", "into = computed()"), hook)


if __name__ == "__main__":
    unittest.main()
