"""Exercise the preflight entry point in disposable Git repositories."""

import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
CHECK = SCRIPTS / "check-all.py"
policy = runpy.run_path(str(CHECK))
BASELINE = policy["read_baseline"]()


class PreflightTest(unittest.TestCase):
    def test_every_checker_has_one_route(self):
        names = policy["TREE"] + policy["RANGE"] + policy["SEPARATE"]
        self.assertCountEqual(names, [p.stem[6:] for p in SCRIPTS.glob("check-*.py") if p != CHECK])

    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.log = self.root / ".git/log.txt"
        self.git("init", "-q")
        self.git("config", "user.email", "test@example.org")
        self.git("config", "user.name", "Test")
        self.git("config", "commit.gpgsign", "false")
        (self.root / ".agents").mkdir()
        shutil.copy(SCRIPTS.parent / ".agents/project-baseline.json", self.root / ".agents")
        scripts = self.root / "scripts"
        scripts.mkdir()
        shutil.copy(CHECK, scripts)
        for name in policy["TREE"] + policy["RANGE"]:
            (scripts / f"check-{name}.py").write_text(
                "import os, shlex, sys\n"
                f"with open({str(self.log)!r}, 'a') as log: print(shlex.join(sys.argv), file=log)\n"
                "if os.getenv('FAIL') == sys.argv[0]: print('private diagnostic'); sys.exit(1)\n")
        self.base = self.commit()
        self.git("update-ref", "refs/remotes/" + BASELINE["upstreamRef"], self.base)
        (self.root / "note").touch()
        self.head = self.commit()

    def git(self, *args):
        return subprocess.check_output(["git", *args], cwd=self.root, text=True).strip()

    def commit(self):
        self.git("add", ".")
        self.git("commit", "-qm", "test: fixture")
        return self.git("rev-parse", "HEAD")

    def invoke(self, *args, status=0, lines="", **env):
        result = subprocess.run([sys.executable, "scripts/check-all.py", *args], cwd=self.root,
                                input=lines, text=True, capture_output=True, env={**os.environ, **env})
        self.assertEqual(result.returncode, status, "checker exit: " + result.stdout + result.stderr)
        return result.stdout + result.stderr

    def update(self, target, local=None):
        return f"HEAD {local or self.head} refs/heads/{target} {self.base}\n"

    def test_checkers_run_in_their_registered_modes(self):
        ranges = [f"scripts/check-{name}.py --base {self.base}" for name in policy["RANGE"]]
        tree = [f"scripts/check-{name}.py" for name in policy["TREE"]]
        for event in ("local", "push", "workflow_dispatch"):
            with self.subTest(event=event):
                if event == "local":
                    self.invoke()
                else:
                    self.invoke("--ci-range", GITHUB_EVENT_NAME=event, PREVIOUS_HEAD=self.base)
                self.assertEqual(self.log.read_text().splitlines(), ranges + (tree if event == "local" else []),
                                 "checker trace: " + event)
                self.log.unlink()

    def test_working_tree_runs_only_tree_checks_on_current_files(self):
        (self.root / "note").write_text("staged text")
        self.git("add", "note")
        (self.root / "note").write_text("latest edit")
        checker = self.root / f"scripts/check-{policy['TREE'][0]}.py"
        with checker.open("a") as script:
            script.write("from pathlib import Path\nPath('.git/observed').write_text(str(Path.cwd().resolve()) + ' ' + Path('note').read_text())\n")
        output = self.invoke("--working-tree")
        self.assertEqual((self.root / ".git/observed").read_text(), f"{self.root} latest edit")
        self.assertNotIn("Checking script tests", output)
        self.assertEqual(self.log.read_text().splitlines(), [f"scripts/check-{name}.py" for name in policy["TREE"]])
        self.log.unlink()
        self.invoke(status=1)
        self.assertFalse(self.log.exists())

    def test_preview_hides_both_streams_of_an_ordinary_checker(self):
        name = next(name for name in policy["TREE"][:-1] if name not in policy["QUIET"])
        checker = f"scripts/check-{name}.py"
        with (self.root / checker).open("a") as script:
            script.write("print('private stdout')\nprint('private stderr', file=sys.stderr)\n"
                         "sys.exit(int(os.environ['CHECK_STATUS']))\n")
        for child_status, status in ((0, 0), (7, 1)):
            with self.subTest(child_status=child_status):
                output = self.invoke("--working-tree", status=status, CHECK_STATUS=str(child_status))
                self.assertIn("Checking " + name, output)
                self.assertNotIn("private stdout", output)
                self.assertNotIn("private stderr", output)
                calls = self.log.read_text().splitlines()
                self.assertIn(checker, calls)
                self.assertEqual(calls[-1], checker if status else f"scripts/check-{policy['TREE'][-1]}.py")
                self.log.unlink()

    def test_working_tree_stops_at_quiet_failure_without_disclosing_output(self):
        failure = "english-docs"
        output = self.invoke("--working-tree", status=1, FAIL=f"scripts/check-{failure}.py")
        self.assertNotIn("private diagnostic", output)
        self.assertIn("Checking " + failure, output)
        self.assertEqual(self.log.read_text().splitlines()[-1], f"scripts/check-{failure}.py")

    def test_preview_does_not_print_uncommitted_document_lines(self):
        shutil.copy(SCRIPTS / "check-doc-refs.py", self.root / "scripts")
        marker = "private-preview-value"
        (self.root / "README.md").write_text(f"commit abc1234 {marker}\n")
        output = self.invoke("--working-tree", status=1)
        self.assertIn("Checking doc-refs", output)
        self.assertNotIn(marker, output)

    def test_preview_reports_invalid_manifest_through_first_checker(self):
        shutil.copy(SCRIPTS / "check-project-baseline.py", self.root / "scripts")
        (self.root / ".agents/project-baseline.json").write_text('{"developmentLine":')
        output = self.invoke("--working-tree", status=1)
        self.assertIn("Checking project-baseline", output)
        self.assertNotIn("Traceback", output)
        self.assertFalse(self.log.exists())

    def test_working_tree_rejects_preflight_options(self):
        for flags in (("--base", self.base), ("--pre-push",), ("--install-hook",),
                      ("--ci-range",), ("--direct",), ("--ff",), ("--direct", "--ff")):
            with self.subTest(flags=flags):
                self.invoke("--working-tree", *flags, status=2)
                self.assertFalse(self.log.exists())

    def test_every_failure_stops_the_next_checker(self):
        names = policy["RANGE"] + policy["TREE"]
        for index, name in enumerate(names):
            with self.subTest(checker=name):
                output = self.invoke(status=1, FAIL=f"scripts/check-{name}.py")
                if name in policy["QUIET"]:
                    self.assertNotIn("private diagnostic", output)
                calls = self.log.read_text().splitlines()
                self.assertEqual([line.split()[0] for line in calls],
                                 [f"scripts/check-{n}.py" for n in names[:index + 1]])
                self.log.unlink()

    def test_routes_and_wrong_tip(self):
        dev = self.update(BASELINE["developmentLine"])
        self.invoke("--pre-push", lines=self.update("topic") + dev, status=0)
        self.assertIn(f"--base {self.base} --direct", self.log.read_text())
        self.log.unlink()
        self.invoke("--pre-push", lines=dev + self.update("topic", self.base), status=1)
        self.invoke("--pre-push", lines=dev.replace(self.base, "0" * 40), status=1)
        self.invoke("--pre-push", lines=self.update("topic", "0" * 40))
        self.invoke("--pre-push", lines=dev.replace("HEAD", "(delete)").replace(self.head, "0" * 40))
        self.assertFalse(self.log.exists())
        self.invoke("--pre-push", lines=self.update("topic"))
        self.assertNotIn("--direct", self.log.read_text())

    def test_installed_hook_and_no_overwrite(self):
        self.invoke("--install-hook")
        hook = self.root / ".git/hooks/pre-push"
        body = hook.read_bytes()
        hook.write_bytes(body + b"# local edit\n")
        self.invoke("--install-hook", status=1)
        self.assertEqual(hook.read_bytes(), body + b"# local edit\n")
        run = subprocess.run(["git", "hook", "run", "pre-push"], cwd=self.root,
                             capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stderr)
        hook = self.root / ".git/hooks/pre-push"
        failure = subprocess.run([hook], cwd=self.root, input=self.update("dev", self.base),
                                 text=True, capture_output=True)
        self.assertEqual(failure.returncode, 1)
        self.assertIn("checked-out tip", failure.stderr)

    def test_mixed_push_compares_both_bases(self):
        dev = self.update(BASELINE["developmentLine"]).replace(self.base, self.head)
        self.invoke("--pre-push", lines=dev + self.update("topic"))
        self.assertIn(f"--base {self.base}", self.log.read_text())
        self.assertIn(f"--base {self.head} --direct", self.log.read_text())

    def test_reflog_expression_can_contain_spaces(self):
        self.invoke("--pre-push", lines=self.update("topic").replace("HEAD", "HEAD@{just now}"))
        self.assertIn("--base " + self.base, self.log.read_text())

    def test_ignored_files_are_not_input_to_checks(self):
        (self.root / ".gitignore").write_text("scratch\n")
        checker = self.root / "scripts/check-english-docs.py"
        checker.write_text("from pathlib import Path\nassert not Path('scratch').exists()\n")
        self.commit()
        (self.root / "scratch").touch()
        self.invoke("--base", "HEAD")
        self.invoke("--base", "HEAD", GIT_DIR=str(self.root / ".git"), GIT_WORK_TREE=str(self.root))
        self.assertTrue((self.root / "scratch").is_file())

    def test_hook_waiver_is_bound_to_one_commit(self):
        dev = self.update(BASELINE["developmentLine"])
        self.invoke("--pre-push", lines=dev, PIS_FF_FOR=self.head)
        self.assertIn("--direct --ff", self.log.read_text())
        self.log.unlink()
        self.invoke("--pre-push", lines=dev, PIS_FF_FOR=self.base)
        self.assertNotIn("--ff", self.log.read_text())

    def test_waiver_does_not_cover_previous_outgoing_commit(self):
        (self.root / "second").touch()
        self.head = self.commit()
        dev = self.update(BASELINE["developmentLine"])
        self.invoke("--pre-push", lines=dev, PIS_FF_FOR=self.head)
        self.assertNotIn("--ff", self.log.read_text())

    def test_sensitive_failure_stops_without_output(self):
        output = self.invoke(status=1, FAIL="scripts/check-verification-integrity.py")
        self.assertNotIn("private diagnostic", output)
        self.assertNotIn("check-project-policy", self.log.read_text())

    def test_manual_and_push_base(self):
        self.git("update-ref", "refs/remotes/" + BASELINE["upstreamRef"], self.head)
        self.invoke("--ci-range", GITHUB_EVENT_NAME="workflow_dispatch")
        self.assertIn("--base " + self.base, self.log.read_text())
        self.assertNotIn("check-project-policy", self.log.read_text())
        self.log.unlink()
        self.invoke("--ci-range", GITHUB_EVENT_NAME="push", PREVIOUS_HEAD=self.base)
        self.assertIn("--base " + self.base, self.log.read_text())
        self.invoke("--ci-range", GITHUB_EVENT_NAME="push", PREVIOUS_HEAD="", status=1)
        self.log.unlink()
        self.invoke("--ci-range", GITHUB_EVENT_NAME="push", PREVIOUS_HEAD="0" * len(self.head), status=1)
        self.assertFalse(self.log.exists())
        self.git("checkout", "--detach", "-q", self.base)
        self.invoke("--ci-range", GITHUB_EVENT_NAME="push", PREVIOUS_HEAD="0" * len(self.head))
        self.assertIn("--base " + self.base, self.log.read_text())

    def test_dirty_tree_stops_checks_and_script_changes_run_tests(self):
        (self.root / ".gitignore").write_text("__pycache__/\n")
        (self.root / "scripts/test_example.py").write_text(
            "import unittest\nclass Test(unittest.TestCase):\n    def test_example(self): pass\n")
        self.invoke(status=1)
        self.assertFalse(self.log.exists())
        self.git("add", ".")
        self.invoke(status=1)
        self.assertFalse(self.log.exists())
        self.commit()
        output = self.invoke("--pre-push", lines=self.update("topic", self.git("rev-parse", "HEAD")),
                             GIT_DIR=str(self.root / ".git"))
        self.assertIn("Checking script tests", output)
        self.assertIn("Ran 1 test", output)


class PreflightMutationTest(unittest.TestCase):
    """Run ordinary tests against altered launchers in disposable fixtures."""

    def test_preflight_faults_are_detected_by_the_expected_assertion(self):
        coverage = "test_checkers_run_in_their_registered_modes"
        mutations = (
            ('"--base", base]', 'f"--base {base}"]', coverage, "checker trace"),
            ("for name in TREE:", "for name in TREE[:-1]:", coverage, "checker trace"),
            ("for name in RANGE:", "for name in RANGE[1:]:", coverage, "checker trace"),
            ("cwd=tree, check=True", "cwd=tree, check=False",
             "test_sensitive_failure_stops_without_output", "checker exit"),
        )
        source = CHECK.read_text(encoding="utf-8")
        for old, new, method, diagnostic in mutations:
            with self.subTest(fault=new), tempfile.TemporaryDirectory() as directory:
                self.assertEqual(source.count(old), 1, "update the mutation site")
                mutant = Path(directory) / CHECK.name
                mutant.write_text(source.replace(old, new), encoding="utf-8")
                result = unittest.TestResult()
                with patch.dict(globals(), CHECK=mutant):
                    PreflightTest(method).run(result)
                self.assertFalse(result.errors or result.skipped, result.errors or result.skipped)
                self.assertTrue(result.failures, f"survived: {new}")
                for _, failure in result.failures:
                    self.assertIn(diagnostic + ":", failure.split("AssertionError: ")[-1])
