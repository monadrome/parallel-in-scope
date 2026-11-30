"""Exercise the local-link gate against disposable working trees."""

import unittest

try:
    from gatecase import GateCase
except ImportError:  # unittest discover with -t scripts imports this as tests.*
    from tests.gatecase import GateCase


class LocalLinksTest(GateCase):
    SCRIPT = "check-local-links.py"

    def prepare(self):
        (self.root / "design" / "archive" / "proposal").mkdir(parents=True)

    def test_live_document_linking_into_the_archive_fails(self):
        self.write("design/archive/proposal/P0001-dormant.md", "# Dormant\n")
        self.write("design/contract.md",
                   "# Contract\nSee [the old proposal](archive/proposal/P0001-dormant.md).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("live document links into the design archive", result.stdout)

    def test_valid_relative_links_pass(self):
        self.write("design/contract.md", "# Contract\nSee [other](other.md).\n")
        self.write("design/other.md", "# Other\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(result.stdout.strip(), "Local documentation links: OK")

    def test_relocated_instruction_links_are_checked(self):
        paths = ("core/AGENTS.md", ".agents/skills/project-delivery/SKILL.md",
                 ".agents/skills/project-delivery/references/workflow.md")
        for path in paths:
            with self.subTest(path=path):
                self.write(path, "# Instructions\nSee [missing](missing.md).\n")
                result = self.check()
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"{path}: missing target: missing.md", result.stdout)

    def test_archive_sources_and_their_links_are_not_scanned(self):
        self.write("design/archive/proposal/P0001-dormant.md",
                   "# Dormant\nA [stale link](../gone.md) and [live](../P0002-x.md) stay frozen.\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_fragment_must_name_an_anchor_in_the_target(self):
        self.write("design/other.md", "# Other\n## Freeze and Submit\n")
        self.write("design/contract.md", "# Contract\nSee [gone](other.md#renamed-section).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("design/contract.md: missing anchor: other.md#renamed-section", result.stdout)

    def test_same_file_fragment_must_name_an_anchor(self):
        self.write("design/contract.md", "# Contract\n## Rules\nSee [rules](#rules) and [gone](#gone).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("design/contract.md: missing anchor: #gone", result.stdout)
        self.assertNotIn("missing anchor: #rules", result.stdout)

    def test_heading_slugs_explicit_ids_and_html_ids_are_anchors(self):
        self.write("design/other.md", "\n".join([
            "# Other",
            "## 7.3 `bind` before *handoff*",
            "## Freeze {#submission-freeze}",
            '<a id="legacy-anchor"></a>',
            "## Repeat",
            "## Repeat",
            "## 取消语义",
        ]) + "\n")
        self.write("design/contract.md", "# Contract\n" + " ".join(
            f"[x](other.md#{anchor})" for anchor in (
                "73-bind-before-handoff", "submission-freeze", "freeze", "legacy-anchor",
                "repeat", "repeat-1", "取消语义")) + "\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_headings_inside_code_fences_are_not_anchors(self):
        self.write("design/other.md", "# Other\n```text\n## Fenced\n```\n")
        self.write("design/contract.md", "# Contract\nSee [fenced](other.md#fenced).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#fenced", result.stdout)


if __name__ == "__main__":
    unittest.main()
