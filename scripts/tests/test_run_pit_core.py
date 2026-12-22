"""Tests for the core PIT audit runner."""

import os
import runpy
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
SCRIPT = SCRIPTS / "run-pit-core.sh"
CHECKER = SCRIPTS / "check-pit-inventory.py"
inventory = runpy.run_path(str(CHECKER))
PACKAGE = inventory["PACKAGE"]


class RunPitCoreTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.scripts = self.root / "scripts"
        self.scripts.mkdir()
        shutil.copy2(SCRIPT, self.scripts / SCRIPT.name)
        self.fake_bin = self.root / "fake-bin"
        self.fake_bin.mkdir()
        self.write_fake_mvn()
        self.init_repository()

    def write_fake_mvn(self):
        """Install a fake Maven that can fail or emit a report on demand."""
        mvn = self.fake_bin / "mvn"
        mvn.write_text(
            "#!/usr/bin/env bash\n"
            "set -euo pipefail\n"
            "if [[ \"${1:-}\" == \"-version\" ]]; then\n"
            "  printf 'Apache Maven fake\\n'\n"
            "  exit 0\n"
            "fi\n"
            "if [[ \"${FAKE_MVN_WRITE_REPORT:-0}\" == 1 ]]; then\n"
            "  mkdir -p core/target/pit-reports\n"
            "  printf '<mutations current=\"true\"/>\\n' > core/target/pit-reports/mutations.xml\n"
            "fi\n"
            "exit \"${FAKE_MVN_EXIT:-0}\"\n",
            encoding="utf-8",
        )
        mvn.chmod(mvn.stat().st_mode | stat.S_IXUSR)

    def init_repository(self):
        """Create a clean repository so run metadata can call Git."""
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True)
        subprocess.run(["git", "config", "user.email", "test@example.com"], cwd=self.root, check=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=self.root, check=True)
        (self.root / "tracked.txt").write_text("tracked\n", encoding="utf-8")
        subprocess.run(["git", "add", "."], cwd=self.root, check=True)
        subprocess.run(["git", "commit", "-q", "-m", "fixture"], cwd=self.root, check=True)

    def run_script(self, **maven_environment):
        """Run batch A against the fake Maven and return its completed process."""
        environment = os.environ.copy()
        environment["PATH"] = f"{self.fake_bin}{os.pathsep}{environment['PATH']}"
        environment.update({key: str(value) for key, value in maven_environment.items()})
        return subprocess.run(
            [str(self.scripts / SCRIPT.name), "--batch", "A", "--out", "out"],
            cwd=self.root,
            env=environment,
            capture_output=True,
            text=True,
        )

    def test_failed_run_does_not_archive_a_pre_existing_xml(self):
        """A compile failure must not preserve an earlier run's report as current."""
        stale = self.root / "core" / "target" / "pit-reports" / "mutations.xml"
        stale.parent.mkdir(parents=True)
        stale.write_text('<mutations stale="true"/>\n', encoding="utf-8")

        result = self.run_script(FAKE_MVN_EXIT=1, FAKE_MVN_WRITE_REPORT=0)

        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        batch = self.root / "out" / "batch-A"
        self.assertFalse((batch / "mutations.xml").exists())
        self.assertIn("mutations-xml-archived: false", (batch / "run-meta.txt").read_text(encoding="utf-8"))

    def test_successful_run_archives_its_new_xml(self):
        """A successful Maven invocation still archives the report it creates."""
        result = self.run_script(FAKE_MVN_EXIT=0, FAKE_MVN_WRITE_REPORT=1)

        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        batch = self.root / "out" / "batch-A"
        self.assertEqual(
            (batch / "mutations.xml").read_text(encoding="utf-8"),
            '<mutations current="true"/>\n',
        )
        self.assertIn("mutations-xml-archived: true", (batch / "run-meta.txt").read_text(encoding="utf-8"))


class BatchInventoryTest(unittest.TestCase):
    """Fast source checks run even in a checkout without Maven output."""

    ROOT = SCRIPTS.parent / "core/src/main/java" / PACKAGE.replace(".", "/")

    def class_names(self):
        return {f"{PACKAGE}.{p.stem}" for p in self.ROOT.glob("*.java") if p.name != "package-info.java"}

    def test_every_root_package_class_is_in_a_batch(self):
        from fnmatch import fnmatchcase

        batches = inventory["batch_patterns"]()
        classes = self.class_names()
        # An explicit nested selector can overlap an outer wildcard in another batch.
        classes.update(p.removesuffix("*") for patterns in batches.values() for p in patterns if "$" in p)
        for name in sorted(classes):
            owners = [
                batch for batch, patterns in batches.items()
                if any(fnmatchcase(name, pattern) for pattern in patterns)
            ]
            self.assertEqual(1, len(owners), f"{name} belongs to batches {owners}")

    def test_every_pattern_names_an_existing_class(self):
        from fnmatch import fnmatchcase

        classes = self.class_names()
        stale = [
            p
            for patterns in inventory["batch_patterns"]().values()
            for p in patterns
            # Only a clean compilation can establish which nested classes exist.
            if not any(fnmatchcase(c, p.partition("$")[0]) for c in classes)
        ]
        self.assertEqual([], stale)


class CompiledInventoryTest(unittest.TestCase):
    """Exercise the CI command without a Maven build or mutation run."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.scripts = self.root / "scripts"
        self.scripts.mkdir()
        shutil.copy2(CHECKER, self.scripts)
        self.classes = self.root / "core/target/classes" / PACKAGE.replace(".", "/")

    def check(self, *names, last="Task"):
        for name in names:
            file = self.classes / f"{name}.class"
            file.parent.mkdir(parents=True, exist_ok=True)
            file.touch()
        runner = self.scripts / SCRIPT.name
        rows = [f"{batch} {PACKAGE}.{pattern}" for batch, pattern in
                zip("ABCDE", ["Id*", "Token", "Group", f"Par,{PACKAGE}.Par$1", last], strict=True)]
        runner.write_text("#!/bin/sh\n[ \"$1\" = --list-batches ] || exit 1\ncat <<'END'\n"
                          + "\n".join(rows) + "\nEND\n", encoding="utf-8")
        runner.chmod(0o755)
        return subprocess.run([sys.executable, self.scripts / CHECKER.name], text=True, capture_output=True)

    COMPLETE = ("Id", "Id$Nested", "Token", "Group", "Par", "Par$1", "Task")

    def test_exact_and_prefix_selectors_ignore_metadata_and_subpackages(self):
        result = self.check(*self.COMPLETE, "package-info", "sub/Unrelated")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("7 compiled", result.stdout)

    def test_unassigned_anonymous_class(self):
        result = self.check(*self.COMPLETE, "Par$2")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Par$2 has no PIT batch", result.stderr)

    def test_overlapping_batches_and_stale_nested_selector(self):
        result = self.check(*self.COMPLETE, last=f"Task,{PACKAGE}.Id$Nested,{PACKAGE}.Par$2")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("Id$Nested belongs to multiple PIT batches A, E", result.stderr)
        self.assertIn("Par$2 matches no compiled class", result.stderr)

    def test_unsupported_pattern_cannot_pass_as_a_shell_glob(self):
        result = self.check(*self.COMPLETE, last="Tas?")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("unsupported selector", result.stderr)

    def test_two_matching_selectors_in_one_batch_have_one_owner(self):
        result = self.check(*self.COMPLETE, last=f"Task,{PACKAGE}.Task*")
        self.assertEqual(0, result.returncode, result.stderr)

    def test_empty_inventory_is_a_failure(self):
        for names in ((), ("package-info", "sub/Only")):
            with self.subTest(names=names):
                result = self.check(*names)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("clean compile", result.stderr)


if __name__ == "__main__":
    unittest.main()
