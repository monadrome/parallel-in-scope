"""Exercise the ADR gate against disposable working trees."""

import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SCRIPT = Path(__file__).resolve().parents[1] / "check-adr.py"

VALID = """# ADR 0001: Title

- Status: Accepted
- Date: 2026-01-01
- Decision scope: scope
- Stability: stable
- Category: core
- Supersedes: None

## Context

Example content.

## Decision

Example content.

## Alternatives Considered

Example content.

## Consequences

Example content.
"""


class AdrConformanceTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        (self.root / "scripts").mkdir()
        (self.root / "adr").mkdir()
        shutil.copyfile(SCRIPT.with_name("proposal_md.py"), self.root / "scripts/proposal_md.py")
        shutil.copyfile(SCRIPT, self.root / "scripts" / SCRIPT.name)

    def write(self, name, text):
        (self.root / "adr" / name).write_text(text, encoding="utf-8")

    def check(self):
        return subprocess.run([sys.executable, "scripts/check-adr.py"], cwd=self.root,
                              capture_output=True, text=True)

    def test_real_calendar_unique_headers_and_filename(self):
        self.write("0002-Bad_name.md", VALID)
        self.write("0003-bad.md", VALID.replace("2026-01-01", "2026-02-30")
                   .replace("- Status:", "- Status: Accepted\n- Status:"))
        errors = self.check().stderr
        for issue in ("filename", "invalid date", "duplicate Status"):
            self.assertIn(issue, errors)

    def test_older_record_links_to_successor(self):
        earlier = "0001-older.md"
        self.write(earlier, VALID)
        self.write("0002-new.md", VALID.replace("Supersedes: None", f"Supersedes: [earlier]({earlier})"))
        self.assertIn("missing reverse", self.check().stderr)
        self.write(earlier, VALID.replace("## Context", "- Partially superseded by: [new](0002-new.md)\n## Context"))
        self.assertEqual(self.check().returncode, 0)

    def test_hidden_and_plain_text_backlinks_are_not_links(self):
        for target in ("<!-- [new](0002-new.md) -->", "0002-new.md", "`[new](0002-new.md)`",
                       "[new]`example`(0002-new.md)"):
            with self.subTest(target=target):
                self.write("0001-old.md", VALID.replace("## Context", f"- Partially superseded by: {target}\n## Context"))
                self.write("0002-new.md", VALID.replace("Supersedes: None", "Supersedes: [old](0001-old.md)"))
                self.assertIn("missing reverse", self.check().stderr)

    def test_both_link_directions_are_required_with_dot_slash(self):
        earlier = "0001-old.md"
        self.write(earlier, VALID)
        following = "0002-next.md"
        self.write(following, VALID.replace("Supersedes: None", "Supersedes: [old](./0001-old.md)"))
        self.assertIn("missing reverse", self.check().stderr)
        self.write(earlier, VALID.replace("## Context", "- Partially superseded by: [new](./0002-next.md)\n## Context"))
        self.assertEqual(self.check().returncode, 0)
        self.write(following, VALID)
        self.assertIn("missing forward", self.check().stderr)

    def test_valid_record_passes(self):
        self.write("0001-title.md", VALID)
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), "ADR conformance: OK")

    def test_missing_fields_and_sections_fail(self):
        self.write("0001-title.md", "# ADR 0001: Title\n\n## Context\n")
        errors = self.check().stderr
        for expected in ("missing metadata field: Status", "missing metadata field: Stability",
                         "missing metadata field: Category",
                         "missing required section: Decision",
                         "missing required section: Alternatives Considered"):
            self.assertIn(expected, errors)

    def test_invalid_values_fail(self):
        self.write("0001-title.md", VALID.replace("Accepted", "Done")
                   .replace("Stability: stable", "Stability: released")
                   .replace("Category: core", "Category: kernel")
                   .replace("2026-01-01", "January 2026"))
        errors = self.check().stderr
        self.assertIn("invalid Status: Done", errors)
        self.assertIn("invalid Stability: released", errors)
        self.assertIn("invalid Category: kernel", errors)
        self.assertIn("Date is not YYYY-MM-DD", errors)

    def test_non_record_files_are_ignored(self):
        self.write("AGENTS.md", "# Rules\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_fields_after_a_note_blockquote_are_not_read(self):
        self.write("0001-title.md", VALID.replace(
            "## Context", "> Dated note.\n\n## Context"))
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_field_looking_lines_inside_sections_do_not_count(self):
        self.write("0001-title.md", VALID.replace(
            "- Status: Accepted\n", "").replace(
            "## Decision", "## Decision\n\n- Status: Accepted\n"))
        errors = self.check().stderr
        self.assertIn("missing metadata field: Status", errors)

    def test_fields_beyond_the_header_window_are_not_read(self):
        preamble = "\n".join(f"line {number}" for number in range(45))
        self.write("0001-title.md", VALID.replace(
            "- Status: Accepted", f"{preamble}\n- Status: Accepted"))
        errors = self.check().stderr
        self.assertIn("missing metadata field: Status", errors)


if __name__ == "__main__":
    unittest.main()
