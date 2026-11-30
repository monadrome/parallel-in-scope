"""Tests for scripts/check-design-content.py."""

import contextlib
import importlib.util
import io
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRIPTS = Path(__file__).resolve().parents[1]


def load_script():
    spec = importlib.util.spec_from_file_location("check_design_content", SCRIPTS / "check-design-content.py")
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


content = load_script()


class CheckDesignContentTest(unittest.TestCase):

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        subprocess.run(["git", "init", "-q"], cwd=self.root, check=True, capture_output=True)

    def write(self, relative, text, track=True):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")
        if track:
            subprocess.run(["git", "add", relative], cwd=self.root, check=True, capture_output=True)
        return path

    def kinds(self):
        return [finding.split(": ")[1] for finding in content.findings(self.root)]

    def test_clean_contract_has_no_findings(self):
        self.write("design/contract.md", "# Contract\n\n## Invariants\n\nA settled task keeps its attribution.\n")
        self.assertEqual(content.findings(self.root), [])

    def test_dated_evidence_lines_are_flagged(self):
        self.write(
            "design/contract.md",
            "# Contract\n"
            "Final `mvn test`: 775 tests, zero failures.\n"
            "56 mutations, 41 killed.\n"
            "Final PIT completed with 27/27 killed.\n"
            "Line coverage 133/133.\n"
            "The audit tree is kept at `/tmp/review.53RBoO/`.\n"
            "A GPT-6 Astra reviewer checked it; codex `deepseek-v4-pro` agreed.\n",
        )
        self.assertEqual(
            content.findings(self.root),
            [
                "design/contract.md:2: test count: Final `mvn test`: 775 tests, zero failures.",
                "design/contract.md:3: mutation tally: 56 mutations, 41 killed.",
                "design/contract.md:4: mutation tally: Final PIT completed with 27/27 killed.",
                "design/contract.md:5: coverage ratio: Line coverage 133/133.",
                "design/contract.md:6: /tmp/ path: The audit tree is kept at `/tmp/review.53RBoO/`.",
                "design/contract.md:7: reviewer or model identity: "
                "A GPT-6 Astra reviewer checked it; codex `deepseek-v4-pro` agreed.",
            ],
        )

    def test_record_headings_are_flagged_with_or_without_numbers(self):
        headings = [
            "## 10. Independent review record",
            "### Adversarial review",
            "## Verification and review",
            "## Verification and adversarial review",
            "## 14. Required test matrix",
            "## 4. Verification matrix",
            "## 7. Verification baseline",
            "## 15. Acceptance criteria",
            "## 8. Review-fix record",
            "## 6. Regression locks",
            "## 9. Review and verification lessons",
        ]
        self.write("design/contract.md", "# Contract\n" + "\n".join(headings) + "\n")
        self.assertEqual(self.kinds(), ["record section heading"] * len(headings))

    def test_test_class_names_are_flagged(self):
        self.write(
            "design/contract.md",
            "# Contract\n`TaskGroupTest` locks it.\nSee `CancellationTokenTest#losingTransition`.\n"
            "Run mvn test -Dtest=BatchSettleAttributionTest.\n"
            "XTest is a test class too.\n"
            "`ManualClock`, `TaskTermination`, Tests, and Test are not test classes.\n",
        )
        self.assertEqual(self.kinds(), ["test class name"] * 4)

    def test_similar_prose_and_headings_are_not_flagged(self):
        self.write(
            "design/contract.md",
            "# Contract\n"
            "## 9. Rejected alternatives\n"
            "Independent review is required by the review procedure.\n"
            "A ratio such as 3/4 of the window says nothing about tests.\n"
            "Reviewers run through the codex and claude adapters.\n"
            "The temp path lives under target/tmp/ in the build.\n",
        )
        self.assertEqual(content.findings(self.root), [])

    def test_fenced_code_and_comments_are_skipped(self):
        self.write(
            "design/contract.md",
            "# Contract\n```text\n775 tests\n/tmp/x\n```\n<!-- 12 tests -->\n",
        )
        self.assertEqual(content.findings(self.root), [])

    def test_split_and_tabular_mutation_tallies_are_flagged(self):
        self.write("design/contract.md", "# Contract\n| Terminal phase OR condition | 4 survived, 2 uncovered |\n41 killed.\n")
        self.assertEqual(self.kinds(), ["mutation tally", "mutation tally"])

    def test_line_numbers_survive_multi_line_comments(self):
        self.write("design/contract.md", "# Contract\n<!--\nnote\n-->\n775 tests\n")
        self.assertEqual(content.findings(self.root), ["design/contract.md:5: test count: 775 tests"])

    def test_scope_is_tracked_top_level_contracts_only(self):
        evidence = "# Doc\n775 tests\n"
        for relative in (
            "design/AGENTS.md",
            "design/decision-log.md",
            "design/proposal-lifecycle.md",
            "design/proposal/P0001-x.md",
            "design/analysis/draft.md",
            "verification/report.md",
        ):
            self.write(relative, evidence)
        self.write("design/untracked.md", evidence, track=False)
        self.assertEqual(content.findings(self.root), [])

    def test_warnings_exit_zero_and_strict_exits_one(self):
        self.write("design/contract.md", "# Contract\n775 tests\n")
        with mock.patch.object(content, "ROOT", self.root):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(content.main([]), 0)
            self.assertIn("Design content warnings:", out.getvalue())
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                self.assertEqual(content.main(["--strict"]), 1)
            self.assertIn("Design content failed:", err.getvalue())

    def test_clean_tree_reports_ok_in_strict_mode(self):
        self.write("design/contract.md", "# Contract\n")
        with mock.patch.object(content, "ROOT", self.root):
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(content.main(["--strict"]), 0)
            self.assertEqual(out.getvalue(), "Design content: OK\n")


if __name__ == "__main__":
    unittest.main()
