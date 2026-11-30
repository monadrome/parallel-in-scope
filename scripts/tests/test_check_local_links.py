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
            '## 4.1 Typed keys <a id="typed-keys"></a>',
            "## Freeze {#submission-freeze}",
            '<a id="legacy-anchor"></a>',
            "## `TaskKey<T>` and task_id",
            "## [`ParRuntime`](contract.md) and **`close()`**",
            "## ***Bold*** and **_mixed_** marks",
            "## a < b `x` c > d",
            "## Repeat",
            "## Repeat",
            "## 取消语义",
            "## 取消语义",
        ]) + "\n")
        self.write("design/contract.md", "# Contract\n" + " ".join(
            f"[x](other.md#{anchor})" for anchor in (
                "73-bind-before-handoff", "typed-keys", "41-typed-keys", "submission-freeze",
                "freeze-submission-freeze", "legacy-anchor", "taskkeyt-and-task_id", "repeat",
                "repeat-1", "repeat_1", "parruntime-and-close", "bold-and-mixed-marks", "a--b-x-c--d", "取消语义", "取消语义-1", "_1", "_2")) + "\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_explicit_id_replaces_the_bare_slug(self):
        self.write("design/other.md", "# Other\n## Freeze {#submission-freeze}\n")
        self.write("design/contract.md", "# Contract\nSee [bare](other.md#freeze).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#freeze", result.stdout)

    def test_html_ids_inside_code_spans_are_not_anchors(self):
        self.write("design/other.md", '# Other\nWrite `<a id="example"></a>` before a heading.\n')
        self.write("design/contract.md", "# Contract\nSee [example](other.md#example).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#example", result.stdout)

    def test_fragment_into_a_chinese_only_page_is_checked(self):
        self.write("docs/zh/guide.md", "# 指南\n## 取消\n")
        self.write("docs/en/index.md",
                   "# Home\n[ok](guide/#取消) [gone](guide/#missing)\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: guide/#missing", result.stdout)
        self.assertNotIn("guide/#取消", result.stdout)

    def test_headings_inside_code_fences_are_not_anchors(self):
        self.write("design/other.md", "# Other\n```text\n## Fenced\n```\n")
        self.write("design/contract.md", "# Contract\nSee [fenced](other.md#fenced).\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#fenced", result.stdout)

    def test_directory_route_fragment_is_checked_against_its_index(self):
        self.write("design/guide/index.md", "# Guide\n## Real\n")
        self.write("design/contract.md",
                   "# Contract\n[ok](guide/#real) [gone](guide/#missing)\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: guide/#missing", result.stdout)
        self.assertNotIn("guide/#real", result.stdout)

    def test_attr_list_id_counts_only_at_the_end_of_the_heading(self):
        self.write("design/other.md", "# Other\n## Before {#fake} after\n## Real {#real-id}\n")
        self.write("design/contract.md",
                   "# Contract\n[ok](other.md#real-id) [fake](other.md#fake)\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#fake", result.stdout)
        self.assertNotIn("other.md#real-id", result.stdout)

    def test_html_entities_in_headings_are_decoded_before_slugging(self):
        self.write("design/other.md", "# Other\n## Fish &amp; Chips\n")
        self.write("design/contract.md", "# Contract\n[x](other.md#fish-chips)\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout)

    def test_directory_route_accepts_an_anchor_from_either_index_or_readme(self):
        self.write("design/guide/index.md", "# Guide\n## From Index\n")
        self.write("design/guide/README.md", "# Guide\n## From Readme\n")
        self.write("design/contract.md",
                   "# Contract\n[a](guide/#from-index) [b](guide/#from-readme) [c](guide/#nope)\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: guide/#nope", result.stdout)
        self.assertNotIn("guide/#from-", result.stdout)

    def test_unterminated_entities_follow_each_renderer(self):
        self.write("design/other.md", "# Other\n## Fish &copy Chips &#169 Done\n")
        self.write("design/contract.md", "# Contract\n[mk](other.md#fish-copy-chips-done)"
                   " [none](other.md#fish-chips-done)\n")
        result = self.check()
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("missing anchor: other.md#fish-chips-done", result.stdout)
        self.assertNotIn("other.md#fish-copy-chips-done", result.stdout)


if __name__ == "__main__":
    unittest.main()
