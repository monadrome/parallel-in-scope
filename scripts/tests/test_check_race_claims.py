"""Tests for scripts/check-race-claims.py.

These tests exercise the pure parts: exact mutation application, mutation
classification, and the registry shape. They never create a git worktree or run
Maven; the expensive reverse-verification is the script's own run.
"""

import contextlib
import importlib.util
import io
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
REGISTRY = SCRIPTS.parent / "verification" / "race-claims" / "claims.json"


def load_script():
    spec = importlib.util.spec_from_file_location(
        "check_race_claims", SCRIPTS / "check-race-claims.py"
    )
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


race = load_script()


class MutationTest(unittest.TestCase):
    def test_replaces_exactly_once(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "Example.java").write_text("alpha\nbeta\n", encoding="utf-8")
            claim = {
                "id": "example",
                "file": "Example.java",
                "mutations": [{"find": "alpha", "replace": "gamma"}],
            }
            race.apply_mutations(root, claim)
            self.assertEqual((root / "Example.java").read_text(encoding="utf-8"), "gamma\nbeta\n")

    def test_ambiguous_find_is_rejected(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "Example.java").write_text("alpha\nalpha\n", encoding="utf-8")
            claim = {
                "id": "example",
                "file": "Example.java",
                "mutations": [{"find": "alpha", "replace": "gamma"}],
            }
            with self.assertRaises(ValueError):
                race.apply_mutations(root, claim)

    def test_per_mutation_file_override(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / "A.java").write_text("one\n", encoding="utf-8")
            (root / "B.java").write_text("two\n", encoding="utf-8")
            claim = {
                "id": "example",
                "file": "A.java",
                "mutations": [
                    {"find": "one", "replace": "ONE"},
                    {"file": "B.java", "find": "two", "replace": "TWO"},
                ],
            }
            race.apply_mutations(root, claim)
            self.assertEqual((root / "A.java").read_text(encoding="utf-8"), "ONE\n")
            self.assertEqual((root / "B.java").read_text(encoding="utf-8"), "TWO\n")


class ClassifyTest(unittest.TestCase):
    def test_passing_tests_are_unproven(self):
        result = subprocess.CompletedProcess(args=[], returncode=0, stdout="BUILD SUCCESS", stderr="")
        self.assertEqual(race.classify_mutation(result)[0], "UNPROVEN")

    def test_failing_tests_are_proven(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout="Tests run: 3, Failures: 1, Errors: 0, Skipped: 0",
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "PROVEN")

    def test_test_error_count_is_proven(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout="Tests run: 2, Failures: 0, Errors: 1, Skipped: 0",
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "PROVEN")

    def test_launcher_failure_is_build_failure(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout="Error: JAVA_HOME is not defined correctly.",
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "BUILD_FAILURE")

    def test_later_goal_failure_is_not_masked_by_earlier_test_summary(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout=(
                "Tests run: 3, Failures: 0, Errors: 0, Skipped: 0\n"
                "Failed to execute goal "
                "org.apache.maven.plugins:maven-javadoc-plugin:3.12.0:jar"
            ),
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "BUILD_FAILURE")

    def test_compilation_error_is_invalid(self):
        result = subprocess.CompletedProcess(
            args=[], returncode=1, stdout="COMPILATION ERROR", stderr=""
        )
        self.assertEqual(race.classify_mutation(result)[0], "INVALID_MUTATION")

    def test_timeout_is_proven_timeout(self):
        result = subprocess.TimeoutExpired(cmd="mvn", timeout=1)
        self.assertEqual(race.classify_mutation(result)[0], "PROVEN_TIMEOUT")

    def test_build_goal_failure_without_test_counts_is_build_failure(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout=(
                "Failed to execute goal "
                "org.apache.maven.plugins:maven-enforcer-plugin:3.7.0:enforce"
            ),
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "BUILD_FAILURE")

    def test_surefire_failure_with_test_counts_stays_proven(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout=(
                "Tests run: 3, Failures: 1, Errors: 0, Skipped: 0\n"
                "Failed to execute goal "
                "org.apache.maven.plugins:maven-surefire-plugin:3.5.4:test"
            ),
            stderr="",
        )
        self.assertEqual(race.classify_mutation(result)[0], "PROVEN")


class ClassifyExistingTest(unittest.TestCase):
    def test_passing_existing_test_is_proven_by_test(self):
        result = subprocess.CompletedProcess(args=[], returncode=0, stdout="Tests run: 1", stderr="")
        self.assertEqual(race.classify_existing(result)[0], "PROVEN_BY_TEST")

    def test_failing_existing_test_is_broken(self):
        result = subprocess.CompletedProcess(
            args=[], returncode=1, stdout="Tests run: 1, Failures: 1, Errors: 0, Skipped: 0", stderr=""
        )
        self.assertEqual(race.classify_existing(result)[0], "BROKEN")

    def test_existing_launcher_failure_is_build_failure(self):
        result = subprocess.CompletedProcess(
            args=[], returncode=1, stdout="Error: JAVA_HOME is not defined correctly.", stderr=""
        )
        self.assertEqual(race.classify_existing(result)[0], "BUILD_FAILURE")

    def test_existing_masked_goal_failure_is_build_failure(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout=(
                "Tests run: 3, Failures: 0, Errors: 0, Skipped: 0\n"
                "Failed to execute goal "
                "org.apache.maven.plugins:maven-javadoc-plugin:3.12.0:jar"
            ),
            stderr="",
        )
        self.assertEqual(race.classify_existing(result)[0], "BUILD_FAILURE")

    def test_build_goal_failure_is_not_broken(self):
        result = subprocess.CompletedProcess(
            args=[],
            returncode=1,
            stdout=(
                "Failed to execute goal "
                "org.apache.maven.plugins:maven-enforcer-plugin:3.7.0:enforce"
            ),
            stderr="",
        )
        self.assertEqual(race.classify_existing(result)[0], "BUILD_FAILURE")

    def test_timeout_is_timeout(self):
        result = subprocess.TimeoutExpired(cmd="mvn", timeout=1)
        self.assertEqual(race.classify_existing(result)[0], "TIMEOUT")


class RecordTest(unittest.TestCase):
    def test_record_merges_by_id(self):
        with tempfile.TemporaryDirectory() as temporary:
            original = race.RESULTS_DIR
            race.RESULTS_DIR = Path(temporary)
            try:
                results = [{"id": "a", "result": "PROVEN", "note": ""}]
                with contextlib.redirect_stdout(io.StringIO()):
                    race.record(results, {"id": "b", "result": "UNPROVEN", "note": ""})
                    race.record(results, {"id": "a", "result": "UNPROVEN", "note": "updated"})
                self.assertEqual(len(results), 2)
                self.assertEqual(next(r for r in results if r["id"] == "a")["result"], "UNPROVEN")
            finally:
                race.RESULTS_DIR = original


class ExitCodeTest(unittest.TestCase):
    def test_recorded_gaps_do_not_fail_the_run(self):
        entries = [
            {"id": "a", "result": "PROVEN"},
            {"id": "b", "result": "UNPROVEN"},
            {"id": "c", "result": "NEEDS_JCSTRESS"},
            {"id": "d", "result": "PROVEN_BY_REASONING"},
        ]
        self.assertEqual(race.exit_code(entries), 0)

    def test_broken_harness_fails_the_run(self):
        for result in ("INVALID_MUTATION", "ERROR", "BROKEN", "TIMEOUT", "BUILD_FAILURE"):
            with self.subTest(result=result):
                entries = [{"id": "ok", "result": "PROVEN"}, {"id": "bad", "result": result}]
                with contextlib.redirect_stderr(io.StringIO()) as stderr:
                    self.assertEqual(race.exit_code(entries), 1)
                self.assertIn("bad", stderr.getvalue())


class ProcessCleanupTest(unittest.TestCase):
    def test_normal_command_returns_completed_process(self):
        result = race.run([sys.executable, "-c", "print('ok')"], Path.cwd(), timeout=5)
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stdout.strip(), "ok")

    def test_timeout_kills_descendants_even_after_group_leader_exits(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            script = root / "parent.py"
            script.write_text(
                "import pathlib, signal, subprocess, sys, time\n"
                "child = subprocess.Popen([sys.executable, '-c', "
                "'import signal,time; signal.signal(signal.SIGTERM, signal.SIG_IGN); time.sleep(60)'])\n"
                "pathlib.Path(sys.argv[1]).write_text(str(child.pid))\n"
                "time.sleep(60)\n",
                encoding="utf-8",
            )
            with self.assertRaises(subprocess.TimeoutExpired):
                race.run([sys.executable, str(script), str(root / "child.pid")], root, timeout=0.2)
            child_pid = int((root / "child.pid").read_text(encoding="utf-8"))
            for _ in range(20):
                try:
                    os.kill(child_pid, 0)
                except ProcessLookupError:
                    break
                time.sleep(0.05)
            with self.assertRaises(ProcessLookupError):
                os.kill(child_pid, 0)


class RegistryTest(unittest.TestCase):
    def test_registry_shape(self):
        data = json.loads(REGISTRY.read_text(encoding="utf-8"))
        claims = data["claims"]
        ids = [claim["id"] for claim in claims]
        self.assertEqual(len(ids), len(set(ids)))
        for claim in claims:
            self.assertIn(
                claim["method"],
                {"mutation", "existing-test", "code-proof", "needs-jcstress"},
            )
            if claim["method"] == "mutation":
                self.assertTrue(claim.get("mutations"), claim["id"])
                self.assertTrue(claim.get("tests"), claim["id"])
            if claim["method"] == "existing-test":
                self.assertTrue(claim.get("tests"), claim["id"])
            if claim["method"] == "code-proof":
                self.assertTrue(claim.get("proof"), claim["id"])

    def test_mutation_sources_exist(self):
        data = json.loads(REGISTRY.read_text(encoding="utf-8"))
        root = REGISTRY.parents[2]
        for claim in data["claims"]:
            if claim["method"] == "mutation":
                self.assertTrue((root / claim["file"]).is_file(), claim["id"])

    def test_code_proof_is_reasoning(self):
        entry = race.run_claim(
            {"id": "reasoning", "method": "code-proof", "proof": "a concrete interleaving"}, 1
        )
        self.assertEqual(entry["result"], "PROVEN_BY_REASONING")


class PreparedWorktreeTest(unittest.TestCase):
    def test_mutation_paths_deduplicates_and_keeps_overrides(self):
        claim = {
            "id": "multi",
            "file": "core/src/main/java/pkg/A.java",
            "mutations": [
                {"find": "a", "replace": "b"},
                {"file": "core/src/main/java/pkg/B.java", "find": "c", "replace": "d"},
                {"find": "e", "replace": "f"},
            ],
        }
        self.assertEqual(
            race.mutation_paths(claim),
            [
                Path("core/src/main/java/pkg/A.java"),
                Path("core/src/main/java/pkg/B.java"),
            ],
        )

    def test_invalidate_compiled_outputs_removes_primary_and_nested_main_classes(self):
        with tempfile.TemporaryDirectory() as temporary:
            worktree = Path(temporary)
            pkg = worktree / "core/target/classes/io/example"
            pkg.mkdir(parents=True)
            (pkg / "Foo.class").write_bytes(b"foo")
            (pkg / "Foo$Inner.class").write_bytes(b"inner")
            (pkg / "FooBar.class").write_bytes(b"sibling")
            test_pkg = worktree / "core/target/test-classes/io/example"
            test_pkg.mkdir(parents=True)
            (test_pkg / "FooTest.class").write_bytes(b"test")

            touched_test = race.invalidate_compiled_outputs(
                worktree, [Path("core/src/main/java/io/example/Foo.java")]
            )

            self.assertFalse(touched_test)
            self.assertFalse((pkg / "Foo.class").exists())
            self.assertFalse((pkg / "Foo$Inner.class").exists())
            self.assertTrue((pkg / "FooBar.class").exists())
            self.assertTrue((test_pkg / "FooTest.class").exists())

    def test_invalidate_compiled_outputs_marks_test_and_non_java_mutations(self):
        with tempfile.TemporaryDirectory() as temporary:
            worktree = Path(temporary)
            test_pkg = worktree / "core/target/test-classes/io/example"
            test_pkg.mkdir(parents=True)
            (test_pkg / "FooTest.class").write_bytes(b"test")

            touched_test = race.invalidate_compiled_outputs(
                worktree, [Path("core/src/test/java/io/example/FooTest.java")]
            )

            self.assertTrue(touched_test)
            self.assertFalse((test_pkg / "FooTest.class").exists())

    def test_restore_reverts_source_classes_and_surefire_reports(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            worktree = root / "wt"
            snapshot = root / "snap"
            src = worktree / "core/src/main/java/io/example/Foo.java"
            src.parent.mkdir(parents=True)
            src.write_text("original\n", encoding="utf-8")
            original_mtime_ns = 1_700_000_000_000_000_000
            os.utime(src, ns=(original_mtime_ns, original_mtime_ns))

            classes = worktree / "core/target/classes/io/example"
            classes.mkdir(parents=True)
            (classes / "Foo.class").write_bytes(b"clean")
            (snapshot / "classes/io/example").mkdir(parents=True)
            (snapshot / "classes/io/example/Foo.class").write_bytes(b"clean")
            reports = worktree / "core/target/surefire-reports"
            reports.mkdir(parents=True)
            (reports / "TEST-Foo.xml").write_text("<testsuite/>", encoding="utf-8")

            prepared = race.PreparedWorktree(worktree, snapshot)
            backups = prepared.backup_files([Path("core/src/main/java/io/example/Foo.java")])
            src.write_text("mutated\n", encoding="utf-8")
            (classes / "Foo.class").write_bytes(b"mutated")
            (classes / "Foo$Extra.class").write_bytes(b"extra")

            prepared.restore(backups)

            self.assertEqual(src.read_text(encoding="utf-8"), "original\n")
            self.assertEqual(src.stat().st_mtime_ns, original_mtime_ns)
            self.assertEqual((classes / "Foo.class").read_bytes(), b"clean")
            self.assertFalse((classes / "Foo$Extra.class").exists())
            self.assertFalse(reports.exists())

    def test_invalid_mutation_restores_earlier_file_edits_in_prepared_worktree(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            worktree = root / "wt"
            snapshot = root / "snap"
            src_a = worktree / "core/src/main/java/io/example/A.java"
            src_b = worktree / "core/src/main/java/io/example/B.java"
            src_a.parent.mkdir(parents=True)
            src_a.write_text("one\n", encoding="utf-8")
            src_b.write_text("two\n", encoding="utf-8")
            (snapshot / "classes").mkdir(parents=True)

            prepared = race.PreparedWorktree(worktree, snapshot)
            claim = {
                "id": "partial-invalid",
                "method": "mutation",
                "file": "core/src/main/java/io/example/A.java",
                "mutations": [
                    {"find": "one", "replace": "ONE"},
                    {
                        "file": "core/src/main/java/io/example/B.java",
                        "find": "missing",
                        "replace": "TWO",
                    },
                ],
                "tests": "ExampleTest",
            }

            entry = race.run_claim(claim, 10, prepared=prepared)

            self.assertEqual(entry["result"], "INVALID_MUTATION")
            self.assertEqual(src_a.read_text(encoding="utf-8"), "one\n")
            self.assertEqual(src_b.read_text(encoding="utf-8"), "two\n")


if __name__ == "__main__":
    unittest.main()
