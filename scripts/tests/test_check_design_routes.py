"""Exercise the design gate against disposable Git working trees."""

import unittest

try:
    from gatecase import GateCase
except ImportError:  # unittest discover with -t scripts imports this as tests.*
    from tests.gatecase import GateCase


class DesignRoutesTest(GateCase):
    SCRIPT = "check-design-routes.py"

    EXIT_HEADING = '## Exit <a id="exit" data-invariant></a>\n'

    def prepare(self):
        (self.root / "design" / "proposal").mkdir(parents=True)
        self.git("init", "-q")
        self.write("design/contract.md", "# Contract\n")
        self.git("add", "design/contract.md")
        self.routes()

    def routes(self, live="| [contract](contract.md) | Contract |\n", proposals="", prose=""):
        self.write("design/AGENTS.md", f"# Routes\n{prose}\n## Live contracts\n{live}\n## In-flight proposals\n{proposals}")

    def owners(self, rows):
        self.routes(prose="### Invariant owners\n\n| Decision | Owner |\n|---|---|\n" + rows)

    def test_each_proposal_has_exactly_one_summary(self):
        self.write("design/proposal/P0001-request.md", "# Proposal\n## Abstract\nSummary\n")
        row = "| [request](proposal/P0001-request.md) | Summary |\n"
        self.routes(proposals=row * 2)
        self.assertIn("duplicate route", self.check().stderr)
        self.routes(proposals=row.replace("Summary", "<!-- stale -->"))
        self.assertIn("empty summary", self.check().stderr)

    def test_owner_survives_heading_rename_but_not_a_silent_retarget(self):
        self.write("design/contract.md", '## Renamed <a id="exit" data-invariant></a>\n'
                                         '## Different rule <a id="wait"></a>\n')
        self.owners("| When is execution over? | [Exit](contract.md#exit) |\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.owners("| When is execution over? | [Exit](contract.md#wait) |\n")
        errors = self.check().stderr
        self.assertIn("unregistered invariant: contract.md#exit", errors)
        self.assertIn("not an invariant owner: contract.md#wait", errors)

    def test_shared_invariant_cannot_have_two_definitions(self):
        heading = self.EXIT_HEADING
        self.write("design/contract.md", heading)
        self.write("design/other.md", heading)
        self.git("add", "design/other.md")
        self.routes(live="| [A](contract.md) | First |\n| [B](other.md) | Second |\n",
                    prose="### Invariant owners\n| Exit | [Exit](contract.md#exit) |\n")
        self.assertIn("duplicate invariant: exit", self.check().stderr)

    def test_indented_heading_cannot_duplicate_an_owner(self):
        self.write("design/contract.md", self.EXIT_HEADING + "   " + self.EXIT_HEADING)
        self.owners("| Exit | [Exit](contract.md#exit) |\n")
        self.assertIn("duplicate invariant: exit", self.check().stderr)

    def test_extra_empty_cells_do_not_shift_ownership(self):
        self.write("design/contract.md", self.EXIT_HEADING)
        self.owners("|| Exit | [Exit](contract.md#exit) ||\n")
        self.assertIn("expected one invariant owner", self.check().stderr)

    def test_only_visible_owner_rows_and_headings_count(self):
        heading = self.EXIT_HEADING
        row = "| Exit | [Exit](contract.md#exit) |\n"
        self.write("design/contract.md", heading)
        self.owners("<!--\n" + row + "-->\n~~~\n" + row + "~~~\n")
        self.assertIn("unregistered invariant: contract.md#exit", self.check().stderr)
        self.write("design/contract.md", "```\n" + heading + "```\n")
        self.owners(row)
        self.assertIn("not an invariant owner: contract.md#exit", self.check().stderr)

    def test_two_questions_must_not_register_the_same_target_twice(self):
        self.write("design/contract.md", self.EXIT_HEADING)
        self.owners("| Exit | [Exit](contract.md#exit) |\n| Wait | [Exit](contract.md#exit) |\n")
        self.assertIn("duplicate owner row: contract.md#exit", self.check().stderr)

    def test_decision_requires_exactly_one_owner(self):
        self.write("design/contract.md", self.EXIT_HEADING + '## Wait <a id="wait" data-invariant></a>\n')
        self.owners("| Exit | [Exit](contract.md#exit) |\n| Exit | [Wait](contract.md#wait) |\n")
        self.assertIn("duplicate decision: Exit", self.check().stderr)
        for target in ("", "`[Exit](contract.md#exit)`", "[A](contract.md#exit) [B](contract.md#wait)"):
            with self.subTest(target=target):
                self.owners(f"| Exit | {target} |\n")
                self.assertIn("expected one invariant owner", self.check().stderr)

    def proposal(self, name="P0001-request.md", summary="## 摘要\n- Purpose and constraints\n"):
        self.write(f"design/proposal/{name}", f"# Proposal\n{summary}")

    def test_routes_cover_untracked_proposals_and_tracked_contracts(self):
        self.proposal()
        missing = self.check()
        self.assertEqual(missing.returncode, 1)
        self.assertIn("proposal/P0001-request.md: document missing", missing.stderr)
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.assertEqual(self.check().returncode, 0)
        self.routes(live="", proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.assertIn("contract.md: document missing", self.check().stderr)

    def test_landed_proposal_must_disappear_but_historical_reference_is_valid(self):
        self.proposal()
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.write("design/contract.md", "# Contract\nSource: `proposal:P0001`\n")
        residual = self.check()
        self.assertEqual(residual.returncode, 1)
        self.assertIn("landed proposal P0001 still exists", residual.stderr)
        (self.root / "design/proposal/P0001-request.md").unlink()
        self.routes()
        historical = self.check()
        self.assertEqual(historical.returncode, 0, historical.stderr)
        self.assertEqual(historical.stdout.strip(), "Design route table: OK")

    def test_proposal_and_analysis_references_do_not_mark_a_landing(self):
        self.proposal(summary="## 摘要\nSee proposal:P0001\n")
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.write("design/analysis.md", "# Input\nproposal:P0001\n")
        self.assertEqual(self.check().returncode, 0)

    def test_new_routed_contracts_are_checked_before_staging(self):
        self.proposal()
        self.write("design/new.md", "# Contract\nproposal:P0001\n")
        self.routes(live="| [new](new.md) | New |\n| [contract](contract.md) | Contract |\n",
                    proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.assertIn("new.md: landed proposal P0001 still exists", self.check().stderr)

    def test_deleted_index_entries_do_not_block_migration(self):
        (self.root / "design/contract.md").unlink()
        self.routes(live="")
        self.assertEqual(self.check().returncode, 0)

    def test_missing_route_targets_still_fail(self):
        self.routes(proposals="| [gone](proposal/P0001-gone.md) | Gone |\n")
        self.assertIn("missing target: proposal/P0001-gone.md", self.check().stderr)

    def test_prose_links_do_not_replace_routes_or_allow_wrong_sections(self):
        self.proposal()
        self.routes(live="| [contract](contract.md) | Contract |\n"
                         "| [request](proposal/P0001-request.md) | Request |\n",
                    prose="[request](proposal/P0001-request.md)")
        errors = self.check().stderr
        self.assertIn("wrong route section", errors)
        self.assertIn("proposal/P0001-request.md: document missing", errors)

    def test_invalid_and_duplicate_ids_and_empty_summaries_fail(self):
        for name in ("request.md", "P0001-first.md", "P0001-second.md", "nested/P0002-child.md"):
            self.proposal(name, "## 摘要\n\n## Details\nSome details\n")
        errors = self.check().stderr
        self.assertIn("invalid proposal filename", errors)
        self.assertIn("duplicate proposal id: P0001", errors)
        self.assertIn("missing or empty abstract", errors)

    def test_beta_tag_requires_marker_and_marker_requires_tag(self):
        self.routes(live="| [contract](contract.md) | `[beta]` Contract |\n")
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("no beta stability marker", result.stderr)
        self.write("design/contract.md", "# Contract\n\n> Stability: beta — unreleased\n")
        self.assertEqual(self.check().returncode, 0)
        self.routes()
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("without a [beta] route tag", result.stderr)

    def test_duplicate_adr_ids_fail(self):
        self.write("adr/0013-first.md", "# ADR 0013: First\n")
        self.write("adr/0013-second.md", "# ADR 0013: Second\n")
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("duplicate ADR id 0013", result.stderr)

    def test_reference_ids_are_exact(self):
        self.proposal()
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.write("design/contract.md", "# Contract\nproposal:P00010 proposal:P0001extra\n")
        self.assertEqual(self.check().returncode, 0)

    def test_fenced_example_rows_do_not_replace_routes(self):
        self.proposal()
        for fence in ("~~~", "   ```", "````"):
            with self.subTest(fence=fence):
                self.routes(proposals=f"{fence}markdown\n"
                                      "| [request](proposal/P0001-request.md) | Example |\n"
                                      f"{fence}\n")
                result = self.check()
                self.assertEqual(result.returncode, 1)
                self.assertIn("proposal/P0001-request.md: document missing", result.stderr)

    def test_summary_links_do_not_replace_a_proposals_own_row(self):
        self.proposal()
        self.proposal("P0002-other.md")
        self.routes(proposals="| [other](proposal/P0002-other.md) | "
                              "See [request](proposal/P0001-request.md) |\n")
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("proposal/P0001-request.md: document missing", result.stderr)

    def test_fenced_summary_template_is_not_an_abstract(self):
        self.proposal(summary="```markdown\n## 摘要\nCopy this template\n```\n")
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("missing or empty abstract", result.stderr)

    def test_commented_routes_and_inline_code_are_not_links(self):
        self.proposal()
        for row in ("<!--\n| [request](proposal/P0001-request.md) | Example |\n-->\n",
                    "| `[request](proposal/P0001-request.md)` | Example |\n",
                    "| ``[request](proposal/P0001-request.md)`` | Example |\n"):
            with self.subTest(row=row):
                self.routes(proposals=row)
                result = self.check()
                self.assertEqual(result.returncode, 1)
                self.assertIn("proposal/P0001-request.md: document missing", result.stderr)

    def test_commented_summary_template_is_not_a_summary(self):
        self.proposal(summary="<!--\n## 摘要\nCopy this template\n-->\n")
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        self.assertIn("missing or empty abstract", self.check().stderr)

    def test_english_abstract_heading_counts(self):
        self.proposal(summary="## Abstract\n- Purpose and constraints\n")
        self.routes(proposals="| [request](proposal/P0001-request.md) | Request |\n")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_archived_proposals_enter_neither_route_table(self):
        self.write("design/archive/proposal/P0009-dormant.md", "# Dormant\nNo summary.\n")
        self.git("add", "design/archive/proposal/P0009-dormant.md")
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_unicode_digits_are_not_ascii_ids(self):
        self.proposal("P١٢٣٤-request.md")
        self.routes(proposals="| [request](proposal/P١٢٣٤-request.md) | Request |\n")
        self.assertIn("invalid proposal filename", self.check().stderr)


if __name__ == "__main__":
    unittest.main()
