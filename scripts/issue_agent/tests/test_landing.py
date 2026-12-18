import json
import subprocess
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

from issue_agent import agents, gates, landing, pipeline, render, schemas, triage
from issue_agent.github import GitHub
from issue_agent.issues import Issue
from issue_agent.proc import CommandError


class MergeTest(unittest.TestCase):
    def run_with(self, pr_state):
        failure = CommandError(["gh", "pr", "merge"], subprocess.CompletedProcess([], 1, "", "already merged"))
        gh = types.SimpleNamespace(merge_pr=mock.Mock(side_effect=failure), pr_state=mock.Mock(return_value=pr_state),
                                   pr_base=mock.Mock(return_value="dev/v0.3.0"))
        return types.SimpleNamespace(gh=gh, pr=12, pushed_sha="abc", issue=types.SimpleNamespace(number=7),
                                     config=types.SimpleNamespace(base_branch="dev/v0.3.0"),
                                     report={"title": "fix: x y z", "summary": "s", "completes_issue": True})

    def test_a_concurrent_maintainer_merge_counts_as_merged(self):
        self.assertEqual(landing.merge(self.run_with(("MERGED", "feedbeef"))), "feedbeef")

    def test_other_merge_failures_propagate(self):
        with self.assertRaises(CommandError):
            landing.merge(self.run_with(("OPEN", "")))

    def test_a_retargeted_pr_is_never_merged(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = types.SimpleNamespace(repo="o/r", base_branch="dev/v0.3.0", state_dir=Path(tmp), gh_bin="gh")
            gh = GitHub(config)
            gh._gh = mock.Mock(return_value=subprocess.CompletedProcess([], 0, "main\n", ""))
            with self.assertRaises(RuntimeError):
                gh.merge_pr(12, "abc", "fix: x (#12)", "body")
            self.assertEqual(gh._gh.call_count, 1)

    def test_a_retarget_during_the_merge_is_reported(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = types.SimpleNamespace(repo="o/r", base_branch="dev/v0.3.0", state_dir=Path(tmp), gh_bin="gh")
            gh = GitHub(config)
            replies = ["dev/v0.3.0\n", "", "main\n"]
            gh._gh = mock.Mock(side_effect=[subprocess.CompletedProcess([], 0, out, "") for out in replies])
            with self.assertRaises(RuntimeError):
                gh.merge_pr(12, "abc", "fix: x (#12)", "body")


class HoldTest(unittest.TestCase):
    def test_a_held_change_becomes_a_local_patch_and_a_decision(self):
        from issue_agent import gates

        run = types.SimpleNamespace(config=types.SimpleNamespace(gate_rounds=2), directory=Path("/tmp/none"), clone=Path("/x"),
                                    base_sha="b", run_id="r1", gates=[gates.Gate("hold", "hold", "workflow changes: .github/workflows/ci.yml")])
        with mock.patch.object(pipeline, "check_gates", return_value=[]), \
                mock.patch.object(pipeline.workspace, "export_patch", return_value=Path("/tmp/none/held.patch")) as export:
            outcome = pipeline.local_gates(run)
        self.assertEqual(outcome.state, "needs-decision")
        export.assert_called_once()
        self.assertIn("held.patch", outcome.reason)

    def test_without_a_hold_the_gates_pass_through(self):
        run = types.SimpleNamespace(config=types.SimpleNamespace(gate_rounds=2), gates=[])
        with mock.patch.object(pipeline, "check_gates", return_value=[]):
            self.assertIsNone(pipeline.local_gates(run))


class RebaseRecheckTest(unittest.TestCase):
    def test_an_inconclusive_gate_after_rebasing_stops_for_a_maintainer(self):
        gh = types.SimpleNamespace(holds_claim=mock.Mock(return_value=True), merge_pr=mock.Mock(return_value="f" * 40),
                                   delete_branch=mock.Mock())
        run = types.SimpleNamespace(gh=gh, human_paths=[], unresolved=[], gates=[], config=types.SimpleNamespace(base_branch="dev/v0.3.0"),
                                    clone=Path("/x"), base_sha="b", pushed_sha="p", deadline=0.0, pr=12, branch="auto/issue-7-x",
                                    directory=Path("/tmp/none"), run_id="r1",
                                    issue=types.SimpleNamespace(number=7), claim_sha="c",
                                    report={"title": "fix: x y z", "summary": "s", "completes_issue": True})

        def recheck(target, check_pit=True):
            target.gates = [gates.Gate("reverse-verify", "inconclusive", "the build failed without reaching the new tests")]
            return []

        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(landing, "check_gates", side_effect=recheck), \
                mock.patch.object(landing.workspace, "export_patch") as export, \
                mock.patch.object(landing.workspace, "push", return_value="rebased") as push, \
                mock.patch.object(landing, "wait_ci", return_value=("green", [])):
            outcome = landing.land(run)
        self.assertEqual(outcome.state, "review")
        self.assertIn("reverse-verify is inconclusive", outcome.reason)
        export.assert_called_once_with(run.clone, "fresh", run.directory / "held.patch")
        push.assert_not_called()
        gh.merge_pr.assert_not_called()


class ClaimGuardTest(unittest.TestCase):
    def test_merge_is_skipped_when_the_claim_was_lost(self):
        gh = types.SimpleNamespace(holds_claim=mock.Mock(return_value=False), merge_pr=mock.Mock())
        run = types.SimpleNamespace(gh=gh, human_paths=[], unresolved=[], gates=[], config=types.SimpleNamespace(base_branch="dev/v0.3.0"),
                                    clone=Path("/x"), base_sha="b", pushed_sha="p", deadline=0.0,
                                    issue=types.SimpleNamespace(number=7), claim_sha="c")
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="b"), mock.patch.object(landing, "head", return_value="p"):
            outcome = landing.land(run)
        self.assertEqual(outcome.state, "blocked")
        gh.merge_pr.assert_not_called()

    def test_merge_with_an_unconfirmable_base_needs_a_decision(self):
        failure = CommandError(["gh"], subprocess.CompletedProcess([], 1, "", "x"))
        gh = types.SimpleNamespace(merge_pr=mock.Mock(side_effect=failure), pr_state=mock.Mock(return_value=("MERGED", "feedbeef")),
                                   pr_base=mock.Mock(side_effect=failure))
        run = types.SimpleNamespace(gh=gh, pr=12, pushed_sha="abc", issue=types.SimpleNamespace(number=7),
                                    config=types.SimpleNamespace(base_branch="dev/v0.3.0"),
                                    report={"title": "fix: x y z", "summary": "s", "completes_issue": True})
        self.assertEqual(landing.merge(run).state, "needs-decision")

    def test_release_only_deletes_a_claim_that_is_still_ours(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = types.SimpleNamespace(repo="o/r", base_branch="dev/v0.3.0", state_dir=Path(tmp), gh_bin="gh")
            gh = GitHub(config)
            gh._gh = mock.Mock(return_value=subprocess.CompletedProcess([], 0, "someone-elses-commit\n", ""))
            self.assertFalse(gh.release_claim(7, "our-commit"))
            self.assertEqual(gh._gh.call_count, 1)
            gh._gh = mock.Mock(return_value=subprocess.CompletedProcess([], 0, "our-commit\n", ""))
            self.assertTrue(gh.release_claim(7, "our-commit"))
            self.assertEqual(gh._gh.call_count, 2)

    def test_claim_reads_tell_an_absent_claim_from_an_unreadable_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = types.SimpleNamespace(repo="o/r", base_branch="dev/v0.3.0", state_dir=Path(tmp), gh_bin="gh")
            gh = GitHub(config)
            gh._gh = mock.Mock(return_value=subprocess.CompletedProcess([], 1, "", "gh: Not Found (HTTP 404)"))
            self.assertEqual(gh.claim_sha(7), "")
            self.assertFalse(gh.holds_claim(7, "x"))
            gh._gh = mock.Mock(return_value=subprocess.CompletedProcess([], 1, "", "HTTP 502: Bad Gateway"))
            with self.assertRaises(CommandError):
                gh.holds_claim(7, "x")

    def test_an_overdue_run_stops(self):
        self.assertIsNone(pipeline.overdue(types.SimpleNamespace(deadline=0.0)))
        self.assertEqual(pipeline.overdue(types.SimpleNamespace(deadline=1.0)).state, "blocked")


class BudgetTest(unittest.TestCase):
    def run_with(self, spent, total=10.0):
        return types.SimpleNamespace(spent=spent, config=types.SimpleNamespace(run_budget_usd=total))

    def test_calls_are_clamped_to_the_remaining_run_budget(self):
        self.assertEqual(pipeline.call_budget(self.run_with(4.0), 100.0), 6.0)
        self.assertEqual(pipeline.call_budget(self.run_with(0.0), 3.0), 3.0)
        self.assertIsNone(pipeline.over_budget(self.run_with(8.5), 100.0))
        self.assertIsNotNone(pipeline.over_budget(self.run_with(9.5), 100.0))
        self.assertIsNotNone(pipeline.over_budget(self.run_with(12.0), 100.0))


class BudgetCallSiteTest(unittest.TestCase):
    def run_for(self, spent):
        config = types.SimpleNamespace(run_budget_usd=10.0, implement_budget_usd=100.0, fix_budget_usd=40.0,
                                       implement_timeout_min=1, fix_timeout_min=1, review_timeout_min=1,
                                       java_version="25", base_branch="dev/v0.3.0")
        issue = Issue(7, "t", "b", "m", "OWNER", False, [], [])
        gh = types.SimpleNamespace(login="m")
        return pipeline.Run(config, gh, issue, "r1", Path("/tmp/none"), "auto/issue-7-t-r1", "/jdk", "other", spent=spent)

    def budget_passed(self, step, spent):
        result = agents.AgentResult(True, {"status": "done", "title": "fix: a b c"}, 0.0, "s")
        with mock.patch.object(pipeline.agents, "claude", return_value=result) as claude:
            stop = step(self.run_for(spent))
        return (claude.call_args[0][5] if claude.called else None), stop

    def test_implement_and_fix_are_capped_by_the_remaining_run_budget(self):
        self.assertEqual(self.budget_passed(pipeline.implement, 4.0)[0], 6.0)
        self.assertEqual(self.budget_passed(lambda run: pipeline.fix(run, "CI", "d"), 7.5)[0], 2.5)

    def test_no_call_starts_with_less_than_a_dollar_left(self):
        budget, stop = self.budget_passed(pipeline.implement, 9.5)
        self.assertIsNone(budget)
        self.assertEqual(stop.state, "blocked")


CONFIRMED = {"decision": "confirmed", "reason": "Only contributor guidance changed."}


class ReviewRetryTest(unittest.TestCase):
    def test_an_unparseable_review_is_retried_once_with_a_strict_instruction(self):
        run = BudgetCallSiteTest().run_for(0.0)
        run.report = {"summary": "s", "contract_items": []}
        replies = [agents.AgentResult(False, {}, error="prose"),
                   agents.AgentResult(True, {"verdict": "clean", "findings": [], "notes": "", "assurance": CONFIRMED})]
        with mock.patch.object(landing, "git", return_value="1 file changed"), \
                mock.patch.object(landing.agents, "codex_review", side_effect=replies) as review:
            verdict = landing.independent_review(run)
        self.assertEqual(verdict["verdict"], "clean")
        self.assertEqual(review.call_count, 2)
        self.assertIn("could not be parsed", review.call_args_list[1][0][1])

    def test_two_unparseable_reviews_are_no_verdict(self):
        run = BudgetCallSiteTest().run_for(0.0)
        run.report = {"summary": "s", "contract_items": []}
        with mock.patch.object(landing, "git", return_value="x"), \
                mock.patch.object(landing.agents, "codex_review", return_value=agents.AgentResult(False, {}, error="prose")):
            self.assertIsNone(landing.independent_review(run))


class AssuranceReviewTest(unittest.TestCase):
    def setUp(self):
        self.run = BudgetCallSiteTest().run_for(0.0)
        self.run.config.review_rounds = 3
        self.run.config.codex_model = "review-model"
        self.run.gh.pr_comment = mock.Mock()
        self.run.base_sha = "a" * 40
        self.run.pushed_sha = "b" * 40
        self.run.report = {"summary": "assurance: SKIPPED for docs only, no runtime or evidence change."}
        self.state = {"baseRefOid": self.run.base_sha, "headRefOid": self.run.pushed_sha,
                      "baseRefName": self.run.config.base_branch,
                      "body": "## Summary\n\n" + self.run.report["summary"] + "\n\nContract items added or changed:"}
        self.run.gh.pr_review_state = mock.Mock(return_value=self.state.copy())
        self.review = {"verdict": "clean", "findings": [], "notes": ""}
        self.assessment = {"decision": "confirmed", "reason": "Only prose changed. The API and tests are unchanged."}

    def execute_review(self, assessment=None):
        if assessment is not None:
            self.review["assurance"] = assessment
        with mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(landing.agents, "codex_review",
                                  return_value=agents.AgentResult(True, self.review)) as self.reviewer:
            return landing.review_loop(self.run)

    def test_an_objection_in_a_malformed_envelope_is_final(self):
        for broken in ({"findings": None}, {"verdict": "unknown"}):
            with self.subTest(broken=broken):
                self.review = {"verdict": "clean", "findings": []} | broken
                outcome = self.execute_review({"decision": "run-required", "reason": "Behavior changed."})
                self.assertEqual(outcome.state, "needs-decision")
                self.assertEqual(self.reviewer.call_count, 1)
                self.assertIn("Behavior changed.", self.run.gh.pr_comment.call_args.args[1])

    def test_a_failed_process_cannot_retry_an_explicit_veto_into_approval(self):
        self.run.config.codex_bin = "codex"
        objection = {"decision": "run-required", "reason": "Evidence weakened."}

        def finish(args, *unused, **kwargs):
            veto = invoke.call_count == 1
            reply = self.review | {"assurance": objection if veto else self.assessment}
            Path(args[args.index("-o") + 1]).write_text(json.dumps(reply))
            return 1 if veto else 0

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(agents, "agent_env", return_value={}), \
                mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(agents, "run_logged", side_effect=finish) as invoke:
            self.run.directory = Path(tmp)
            outcome = landing.review_loop(self.run)
        self.assertEqual(invoke.call_count, 1)
        self.assertEqual(outcome.state, "needs-decision")
        self.assertIn("Evidence weakened.", self.run.gh.pr_comment.call_args.args[1])

    def test_a_failed_confirmation_is_never_counted(self):
        approval = agents.AgentResult(False, self.review | {"assurance": self.assessment}, error="exit 1")
        with mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(agents, "codex_review", return_value=approval):
            self.assertEqual(landing.review_loop(self.run).state, "blocked")
        self.run.gh.pr_comment.assert_not_called()

    def test_objection_before_truncated_findings_does_not_allow_a_clean_retry(self):
        self.run.config.codex_bin = "codex"
        partial = '{"assurance":{"decision":"run-required","reason":"Missing proof."},"findings":['

        def finish(args, *unused, **kwargs):
            reply = partial if invoke.call_count == 1 else json.dumps(self.review | {"assurance": CONFIRMED})
            Path(args[args.index("-o") + 1]).write_text(reply)
            return 0

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(agents, "agent_env", return_value={}), \
                mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(agents, "run_logged", side_effect=finish) as invoke:
            self.run.directory = Path(tmp)
            outcome = landing.review_loop(self.run)
        self.assertEqual(invoke.call_count, 1)
        self.assertEqual(outcome.state, "needs-decision")
        self.assertIn("Missing proof.", self.run.gh.pr_comment.call_args.args[1])

    def test_incomplete_objections_cannot_be_retried_into_approval(self):
        self.run.config.codex_bin = "codex"
        approved = self.review | {"assurance": CONFIRMED}
        fence = "```json\n" + json.dumps(approved) + "\n```"

        def finish(args, *unused, **kwargs):
            reply = text if invoke.call_count == 1 else json.dumps(approved)
            Path(args[args.index("-o") + 1]).write_text(reply)
            return 0

        missing = {k: v for k, v in approved.items() if k != "notes"}
        objection = approved | {"notes": "Wait for maintainer review."}
        for text in (fence + "\nDo not approve.", "Run required.\n" + fence,
                     "Do not merge until {failure order} is verified.\n" + fence,
                     json.dumps(approved | {"verdict": "changes-requested",
                                            "assurance": {"decision": "confirmed", "reason": ""}}),
                     json.dumps(objection | {"extra": True}), json.dumps(objection)[:-1],
                     json.dumps(objection | {"assurance": {"decision": "confirmed", "reason": ""}}),
                     '{"findings":[{"details":[1,2},{"severity":"major","summary":"Dropped issue"}]}',
                     '{"findings":[{"details":[],"summary" "bad"},{"severity":"major","summary":"Dropped issue"}]}',
                     '{"findings":[{"bad": ]},{"severity":"major","summary":"Dropped issue"}]}',
                     "Do not approve.\n" + json.dumps(missing),
                     '{"findings":[{"bad" 0,"text":"[x]"},{"severity":"major","summary":"Dropped issue"}]}',
                     '{"verdict":"changes-requested",',
                     '{"findings":[{"broken" 0},{"severity":"major","summary":"Dropped issue"}]}',
                     json.dumps(approved | {"findings": [{"severity": "minor"}]})):
            with self.subTest(text=text), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(agents, "agent_env", return_value={}), \
                    mock.patch.object(landing, "git", return_value="docs.md"), \
                    mock.patch.object(agents, "run_logged", side_effect=finish) as invoke:
                self.run.directory = Path(tmp)
                outcome = landing.review_loop(self.run)
                self.assertIsNotNone(outcome)
                self.assertEqual(outcome.state, "blocked")
                self.assertEqual(invoke.call_count, 1)
                if "Wait for maintainer" in text:
                    self.assertIn("Wait for maintainer review.", self.run.gh.pr_comment.call_args.args[1])
                if "Dropped issue" in text:
                    self.assertIn("Dropped issue", self.run.gh.pr_comment.call_args.args[1])

        text = "Check cancellation.\n" + json.dumps(approved | {
            "assurance": {"decision": "run-required", "reason": "Need evidence."}})
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(agents, "agent_env", return_value={}), \
                mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(agents, "run_logged", side_effect=finish) as invoke:
            self.run.directory = Path(tmp)
            self.assertEqual(landing.review_loop(self.run).state, "needs-decision")
        self.assertIn("Check cancellation.", self.run.gh.pr_comment.call_args.args[1])

    def test_duplicate_decisions_cannot_replace_an_objection(self):
        raw = ('{"verdict":"clean","findings":[],"assurance":{"decision":"run-required",'
               '"decision":"confirmed","reason":"overwritten"}}')
        self.assertIsNone(agents.parse_json_object(raw))
        self.assertEqual(agents.incomplete_review(raw)["assurance"]["decision"], "run-required")

    def test_truncated_list_preserves_each_complete_finding(self):
        first = {"severity": "minor", "summary": "A, B and [C]"}
        second = {"severity": "major", "summary": "Dropped result"}
        prefix = '{"findings":' + json.dumps([first, second])[:-1]
        for suffix in ("", ', {"severity":"major", "summary":'):
            with self.subTest(suffix=suffix):
                partial = agents.incomplete_review(prefix + suffix)
                self.assertEqual(partial.get("findings"), [first, second])

    def test_json_escapes_do_not_hide_an_earlier_veto(self):
        raw = r'{"assurance":{"decision":"run\u002drequired","decision":"confirmed","reason":"overwritten"}}'
        self.assertIsNone(agents.parse_json_object(raw))
        self.assertEqual(agents.incomplete_review(raw).get("assurance", {}).get("decision"), "run-required")

    def test_wrappers_cannot_supply_approval_or_conceal_evidence(self):
        self.run.config.codex_bin = "codex"
        confirmed = json.dumps(self.review | {"assurance": CONFIRMED})
        fence = "```json\n" + confirmed + "\n```"
        veto = self.review | {"assurance": {"decision": "run-required", "reason": "Not verified"}}
        nested = json.dumps(self.review | {"assurance": CONFIRMED, "findings": [
            {"severity": "minor", "summary": "typo", "review": veto}]})
        duplicate = '{"findings":[{"severity":"major","summary":"Lost cancellation","summary":"other"}]}'

        def finish(args, *unused, **kwargs):
            Path(args[args.index("-o") + 1]).write_text(text)
            return 0

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(agents, "agent_env", return_value={}), \
                mock.patch.object(agents, "run_logged", side_effect=finish):
            root = Path(tmp)
            for text in ("[" + confirmed + ",", "[" + confirmed + "]", "\ufeff[" + confirmed,
                         json.dumps({"review": veto}), nested, duplicate,
                         json.dumps(veto) + "\n" + fence, fence + "\n" + json.dumps(veto),
                         json.dumps(veto)[1:-1] + "\n" + fence,
                         json.dumps({"verdict": "clean", "findings": [], "assurance": CONFIRMED})):
                with self.subTest(text=text):
                    result = agents.codex_review(self.run.config, "prompt", schemas.REVIEW, root, root / "review.log", 1)
                    self.assertFalse(result.ok)
                    if "run-required" in text:
                        self.assertEqual(result.output["assurance"], veto["assurance"])
                    if text == duplicate:
                        finding = schemas.normalize_review(result.output)["findings"][0]
                        self.assertIn("Lost cancellation", finding["summary"])
                        self.assertIn("other", finding["summary"])

    def test_duplicate_reasons_keep_the_veto_and_both_explanations(self):
        text = '{"assurance":{"decision":"run-required","reason":"lost order","reason":"flaky test"}}'
        review = schemas.normalize_review(agents.incomplete_review(text))
        self.assertEqual(review["assurance"]["decision"], "run-required")
        self.assertIn("lost order", review["assurance"]["reason"])
        self.assertIn("flaky test", review["assurance"]["reason"])
        repeated = text.replace('"decision":"run-required"', '"decision":"run-required","decision":"confirmed"')
        recovered = schemas.normalize_review(agents.incomplete_review(repeated))
        self.assertEqual(recovered["assurance"], review["assurance"])

        separate = '\n'.join(json.dumps({"assurance": {"decision": "run-required", "reason": reason}})
                             for reason in ("lost order", "flaky test"))
        self.assertEqual(agents.incomplete_review(separate)["assurance"], review["assurance"])
        self.assertEqual(agents.incomplete_review(separate[:-2])["assurance"], review["assurance"])

    def test_timeout_recovers_written_objections_but_cannot_approve(self):
        self.run.config.codex_bin = "codex"

        def finish(args, *unused, **kwargs):
            Path(args[args.index("-o") + 1]).write_text(json.dumps(reply))
            raise subprocess.TimeoutExpired("codex", 60)

        for decision in ("confirmed", "run-required"):
            reply = self.review | {"assurance": {"decision": decision, "reason": "Already written"}}
            with self.subTest(decision=decision), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(agents, "agent_env", return_value={}), \
                    mock.patch.object(agents, "run_logged", side_effect=finish):
                root = Path(tmp)
                result = agents.codex_review(self.run.config, "prompt", schemas.REVIEW, root, root / "review.log", 1)
                self.assertFalse(result.ok)
                if decision == "run-required":
                    self.assertEqual(result.output["assurance"], reply["assurance"])

    def test_failed_review_with_findings_is_never_a_confirmation(self):
        for rebased in (False, True):
            finding = {"severity": "minor", "summary": "Unresolved detail"}
            incomplete = self.review | {"assurance": CONFIRMED, "findings": [finding]}
            replies = [agents.AgentResult(False, incomplete), agents.AgentResult(True, self.review | {"assurance": CONFIRMED})]
            with self.subTest(rebased=rebased), mock.patch.object(landing, "git", return_value="docs.md"), \
                    mock.patch.object(agents, "codex_review", side_effect=replies) as invoke:
                outcome = landing.review_loop(self.run, after_rebase=rebased)
                self.assertEqual(invoke.call_count, 1)
                self.assertEqual(outcome.state, "blocked")
                comment = self.run.gh.pr_comment.call_args.args[1]
                self.assertIn("Unresolved detail", comment)
                self.assertNotIn("**confirmed**", comment)

    def test_post_rebase_finding_survives_a_missing_assessment(self):
        finding = {"severity": "minor", "summary": "Conflicting example"}
        replies = [agents.AgentResult(True, self.review | {"findings": [finding]}),
                   agents.AgentResult(True, self.review | {"assurance": self.assessment})]
        with mock.patch.object(landing, "git", return_value="docs.md"), \
                mock.patch.object(agents, "codex_review", side_effect=replies) as invoke:
            outcome = landing.review_loop(self.run, after_rebase=True)
        self.assertEqual(invoke.call_count, 1)
        self.assertEqual(outcome.state, "blocked")
        self.assertIn("Conflicting example", self.run.gh.pr_comment.call_args.args[1])

    def test_initial_findings_survive_incomplete_verdicts(self):
        for severity in ("minor", "major", "blocker"):
            finding = {"severity": severity, "summary": "Contradictory requirement"}
            incomplete = self.review | {"findings": [finding], "verdict": "changes-requested"}
            replies = [agents.AgentResult(True, incomplete), agents.AgentResult(True, self.review | {"assurance": CONFIRMED})]
            with self.subTest(severity=severity), mock.patch.object(landing, "git", return_value="docs.md"), \
                    mock.patch.object(agents, "codex_review", side_effect=replies) as invoke:
                outcome = landing.review_loop(self.run)
                self.assertEqual(invoke.call_count, 1)
                self.assertEqual(outcome.state, "blocked")
                self.assertIn("Contradictory requirement", self.run.gh.pr_comment.call_args.args[1])

    def test_unchanged_crlf_summary_can_be_reviewed(self):
        extra = "\r\nThe public API is unchanged."
        self.run.report["summary"] += extra
        self.run.gh.pr_review_state.return_value["body"] = self.state["body"].replace(
            "\n\nContract items", extra + "\n\nContract items")
        self.assertIsNone(self.execute_review(self.assessment))
        self.reviewer.assert_called_once()

    def test_minor_findings_after_rebase_require_a_human(self):
        self.review["findings"] = [{"severity": "minor", "summary": "New ambiguity"}]
        self.review["assurance"] = self.assessment
        with mock.patch.object(landing, "independent_review", return_value=self.review):
            outcome = landing.review_loop(self.run, after_rebase=True)
        self.assertIsNotNone(outcome)
        self.assertEqual(outcome.state, "blocked")

    def test_missing_published_skip_stops_before_review(self):
        self.run.gh.pr_review_state.return_value["body"] = "outdated"
        outcome = self.execute_review(self.assessment)
        self.assertIsNotNone(outcome)
        self.assertEqual(outcome.state, "needs-decision")
        self.reviewer.assert_not_called()

    def test_new_base_or_changed_published_summary_prevents_merge(self):
        self.run.gh.holds_claim = mock.Mock(return_value=True)
        self.run.gh.merge_pr = mock.Mock(return_value="c" * 40)
        self.run.gh.pr_base = mock.Mock(return_value=self.run.config.base_branch)
        self.run.gh.delete_branch = mock.Mock()
        self.run.report["title"] = "docs: clarify usage"
        for changed in ({"baseRefOid": "new-base"}, {"baseRefName": "main"}, {"body": "removed"},
                        {"headRefOid": "unreviewed"}):
            with self.subTest(changed=changed), mock.patch.object(
                landing.workspace, "rebase_onto_base", return_value=self.run.base_sha
            ), mock.patch.object(landing, "head", return_value=self.run.pushed_sha):
                self.run.gh.pr_review_state.return_value = self.state | changed
                self.assertEqual(landing.land(self.run).state, "blocked")
                self.run.gh.merge_pr.assert_not_called()

    def test_an_edited_assurance_record_stops_republication(self):
        self.run.config.review_rounds = 3
        self.run.gh.pr_edit_body = mock.Mock()
        original = self.state | {"body": render.pr_body(7, self.run.report, self.run.gates, self.run.pit)}
        self.run.gh.pr_review_state.return_value = original

        def withdraw(*args):
            self.run.gh.pr_review_state.return_value = original | {"body": "Skip withdrawn."}

        review = self.review | {"verdict": "changes-requested", "assurance": CONFIRMED,
                                "findings": [{"severity": "major", "summary": "Missing evidence"}]}
        with mock.patch.object(landing, "independent_review", return_value=review), \
                mock.patch.object(landing, "fix", side_effect=withdraw), \
                mock.patch.object(landing, "local_gates", return_value=None), \
                mock.patch.object(landing.workspace, "push", return_value="fixed") as push:
            outcome = landing.review_loop(self.run)
        self.assertEqual(outcome.state, "needs-decision")
        self.run.gh.pr_edit_body.assert_not_called()
        push.assert_not_called()

        for owned in (False, True):
            self.run.pushed_sha = self.state["headRefOid"]
            self.run.gh.holds_claim = mock.Mock(return_value=owned)
            self.run.gh.pr_review_state.side_effect = [original, original | {
                "headRefOid": "fixed", "body": original["body"] + "\nMaintainer comment inside the PR."}]
            with self.subTest(owned=owned), mock.patch.object(landing, "fix", return_value=None), \
                    mock.patch.object(landing, "local_gates", return_value=None), \
                    mock.patch.object(landing.workspace, "push", return_value="fixed") as push:
                self.assertIsNotNone(landing.fix_and_republish(self.run, "CI", "failed"))
                self.assertEqual(push.called, owned)
                self.run.gh.pr_edit_body.assert_not_called()

        self.run.pushed_sha = original["headRefOid"]
        self.run.gh.pr_review_state.side_effect = [original, original | {"body": "Withdrawn during review."}]
        self.run.gh.pr_comment.reset_mock()
        with mock.patch.object(landing, "independent_review", return_value=self.review | {"assurance": CONFIRMED}):
            self.assertIsNotNone(landing.review_loop(self.run))
        for call in self.run.gh.pr_comment.call_args_list:
            self.assertNotIn("skip **confirmed**", call.args[1])

    def test_failed_draft_transition_is_not_silently_accepted(self):
        gh = GitHub(types.SimpleNamespace(repo="o/r", gh_bin="gh"))
        failure = CommandError(["gh"], subprocess.CompletedProcess([], 1, "", "unavailable"))
        gh._gh = mock.Mock(side_effect=[failure, subprocess.CompletedProcess([], 0, '{"state":"OPEN","isDraft":false}', "")])
        with self.assertRaises(CommandError):
            gh.pr_to_draft(12)
        for state in ('{"state":"OPEN","isDraft":true}', '{"state":"CLOSED"}', '{"state":"MERGED"}'):
            gh._gh = mock.Mock(side_effect=[failure, subprocess.CompletedProcess([], 0, state, "")])
            gh.pr_to_draft(12)

    def test_a_clean_verdict_alone_cannot_confirm_a_skip(self):
        for assessment in (None, {}, self.assessment | {"reason": "  "}, self.assessment | {"reason": 1},
                           self.assessment | {"decision": "maybe"}):
            with self.subTest(assessment=assessment):
                self.review.pop("assurance", None)
                outcome = self.execute_review(assessment)
                self.assertIsNotNone(outcome)
                self.assertEqual(outcome.state, "blocked")
                self.assertEqual(self.reviewer.call_count, 2)
        self.run.gh.pr_comment.assert_not_called()

    def test_objection_requires_a_human_even_with_no_findings(self):
        outcome = self.execute_review({"decision": "run-required", "reason": "The change weakens evidence."})
        self.assertIsNotNone(outcome)
        self.assertEqual(outcome.state, "needs-decision")
        self.assertEqual(self.reviewer.call_count, 1)
        self.assertIn("run-required", self.run.gh.pr_comment.call_args.args[1])

    def test_a_missing_rationale_does_not_erase_an_objection(self):
        outcome = self.execute_review({"decision": "run-required"})
        self.assertEqual(outcome.state, "needs-decision")
        self.assertEqual(self.reviewer.call_count, 1)

    def test_positive_assurance_does_not_override_changes_requested(self):
        self.review["verdict"] = "changes-requested"
        self.assertEqual(self.execute_review(self.assessment).state, "blocked")

    def test_the_review_comment_records_the_exact_range_and_rationale(self):
        self.assertIsNone(self.execute_review(self.assessment))
        comment = self.run.gh.pr_comment.call_args.args[1]
        self.assertIn(self.run.base_sha + ".." + self.run.pushed_sha, comment)
        self.assertIn(self.run.config.codex_model, comment)
        self.assertIn(self.assessment["reason"], comment)
        self.assertIn("confirmed", comment)
        self.assertIn(self.run.pushed_sha, self.reviewer.call_args.args[1])

    def test_a_changed_range_loses_its_previous_review(self):
        self.run.gh.holds_claim = mock.Mock(return_value=True)
        self.run.gh.merge_pr = mock.Mock(return_value="c" * 40)
        self.run.gh.pr_base = mock.Mock(return_value=self.run.config.base_branch)
        self.run.gh.delete_branch = mock.Mock()
        self.run.report["title"] = "docs: clarify usage"
        original = self.state | {"baseRefOid": "fresh"}
        self.run.gh.pr_review_state.side_effect = [original, original | {"headRefOid": "rebased"}]
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(landing, "check_gates", return_value=[]), \
                mock.patch.object(landing.workspace, "push", return_value="rebased"), \
                mock.patch.object(landing, "independent_review", return_value=None) as review, \
                mock.patch.object(landing, "wait_ci", return_value=("green", [])):
            outcome = landing.land(self.run)
        review.assert_called_once_with(self.run)
        self.assertEqual(outcome.state, "blocked")
        self.run.gh.merge_pr.assert_not_called()

        self.run.pushed_sha = self.state["headRefOid"]
        self.run.gh.pr_review_state.side_effect = [original | {"body": "Skip withdrawn."}]
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(landing, "check_gates", return_value=[]), \
                mock.patch.object(landing.workspace, "push") as push, \
                mock.patch.object(landing.workspace, "export_patch") as export:
            outcome = landing.land(self.run)
            push.assert_not_called()
            export.assert_called_once()
            self.assertIn("fresh..rebased", outcome.reason)

        self.run.gh.pr_review_state.side_effect = CommandError(["gh"], subprocess.CompletedProcess([], 1, "", "offline"))
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(landing, "check_gates", return_value=[]), \
                mock.patch.object(landing.workspace, "push") as push, \
                mock.patch.object(landing.workspace, "export_patch") as export:
            outcome = landing.land(self.run)
            self.assertEqual(outcome.state, "blocked")
            self.assertIn("fresh..rebased", outcome.reason)
            push.assert_not_called()
            export.assert_called_once()

    def test_base_only_advance_cannot_reuse_head_ci(self):
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value=self.run.pushed_sha), \
                mock.patch.object(landing, "wait_ci") as wait:
            outcome = landing.land(self.run)
        self.assertEqual(outcome.state, "needs-decision")
        wait.assert_not_called()

    def test_rebased_core_source_needs_fresh_module_pit_evidence_before_push(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.run.directory = Path(tmp)
            source = "core/src/main/java/a/B.java"
            main = self.run.clone / source
            main.parent.mkdir(parents=True)
            main.touch()
            self.run.config.verify_timeout_min = 1
            self.run.report["title"] = "fix: clarify usage"
            entries = [("M", source)]
            with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                    mock.patch.object(landing, "head", return_value="rebased"), \
                    mock.patch.object(gates, "git", return_value=""), \
                    mock.patch.object(gates, "changes", return_value=entries), \
                    mock.patch.object(gates, "secret_scan", return_value=gates.Gate("scan", "pass")), \
                    mock.patch.object(gates, "fresh_verify", return_value=[]) as verify, \
                    mock.patch.object(gates, "repo_checks", return_value=gates.Gate("docs", "pass")), \
                    mock.patch.object(landing.workspace, "export_patch") as export, \
                    mock.patch.object(landing.workspace, "push") as push:
                outcome = landing.land(self.run)
            push.assert_not_called()
            verify.assert_called_once()
            self.assertIn("core/target/pit-reports/mutations.xml", outcome.reason)
            self.assertEqual(outcome.state, "blocked")
            self.assertIn("held.patch", outcome.reason)
            self.assertIn(self.run.pushed_sha, outcome.reason)
            self.assertIn("fresh..rebased", outcome.reason)
            export.assert_called_once_with(self.run.clone, "fresh", self.run.directory / "held.patch")

    def test_timed_out_verification_holds_the_unpublished_rebase(self):
        self.run.config.verify_timeout_min = 1
        self.run.report["title"] = "fix: clarify usage"
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(gates, "git", return_value=""), \
                mock.patch.object(gates, "changes", return_value=[("M", "core/src/main/java/a/B.java")]), \
                mock.patch.object(gates, "secret_scan", return_value=gates.Gate("scan", "pass")), \
                mock.patch.object(gates, "fresh_verify", side_effect=subprocess.TimeoutExpired("mvn", 60)), \
                mock.patch.object(landing.workspace, "export_patch") as export, \
                mock.patch.object(landing.workspace, "push") as push:
            outcome = landing.land(self.run)
        self.assertEqual(outcome.state, "blocked")
        for text in (self.run.pushed_sha, "fresh..rebased", "timed out", "held.patch"):
            self.assertIn(text, outcome.reason)
        export.assert_called_once()
        push.assert_not_called()

    def test_terminal_gate_never_exports_a_prohibited_change(self):
        for gate in gates.TERMINAL_GATES:
            failure = gates.Gate(gate, "fail", "cannot proceed")
            with self.subTest(gate=gate), mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                    mock.patch.object(landing, "head", return_value="rebased"), \
                    mock.patch.object(landing, "check_gates", return_value=[failure]), \
                    mock.patch.object(landing.workspace, "export_patch") as export, \
                    mock.patch.object(landing.workspace, "push") as push:
                outcome = landing.land(self.run)
                export.assert_not_called()
                push.assert_not_called()
                self.assertEqual(outcome.state, "blocked")
                self.assertIn("fresh..rebased", outcome.reason)

    def test_export_failure_retains_the_range_and_diagnosis(self):
        with mock.patch.object(landing.workspace, "export_patch", side_effect=IsADirectoryError()):
            outcome = landing.hold_rebase(self.run, "local", "blocked", "PIT result predates test edit")
        self.assertEqual(outcome.state, "blocked")
        for part in ("Last pushed", self.run.pushed_sha, self.run.base_sha + "..local",
                     "PIT result predates test edit", "export failed", "IsADirectoryError"):
            self.assertIn(part, outcome.reason)

    def test_rebase_cannot_carry_forward_an_existing_pit_report(self):
        def recheck(run, check_pit):
            self.assertTrue(check_pit)
            run.gates = [gates.Gate("pit", "pass", "3 KILLED")]
            return []

        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value="fresh"), \
                mock.patch.object(landing, "head", return_value="rebased"), \
                mock.patch.object(landing, "check_gates", side_effect=recheck), \
                mock.patch.object(landing.workspace, "export_patch") as export, \
                mock.patch.object(landing.workspace, "push") as push:
            outcome = landing.land(self.run)
        push.assert_not_called()
        export.assert_called_once_with(self.run.clone, "fresh", self.run.directory / "held.patch")
        self.assertIn(self.run.pushed_sha, outcome.reason)
        self.assertIn("rebased", outcome.reason)
        self.assertIn("held.patch", outcome.reason)
        self.assertIn("Last pushed", outcome.reason)
        self.assertEqual(outcome.state, "needs-decision")
        self.assertIn("PIT", outcome.reason)

    def test_module_xml_without_evidence_of_the_tested_head_requires_a_human(self):
        self.run.gates = [gates.Gate("pit", "pass", "3 KILLED")]
        self.run.gh.holds_claim = mock.Mock(return_value=True)
        self.run.report["title"] = "fix: clarify usage"
        with mock.patch.object(landing.workspace, "rebase_onto_base", return_value=self.run.base_sha), \
                mock.patch.object(landing, "head", return_value=self.run.pushed_sha), \
                mock.patch.object(landing, "merge", return_value=pipeline.Outcome("merged", "unexpected")) as merge:
            outcome = landing.land(self.run)
        merge.assert_not_called()
        self.assertEqual(outcome.state, "needs-decision")

        self.run.human_paths = ["scripts/change.py"]
        held = landing.land(self.run)
        self.assertIn("PIT", held.reason)
        self.assertIn("scripts/change.py", held.reason)

    def test_failed_reviewer_exit_cannot_reuse_an_old_verdict_file(self):
        self.run.config.codex_bin = "codex"
        self.run.config.state_dir = self.run.directory
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(agents, "agent_env", return_value={}), \
                mock.patch.object(agents, "run_logged", return_value=1):
            root = Path(tmp)
            (root / "review.json").write_text('{"verdict":"clean","findings":[]}', encoding="utf-8")
            result = agents.codex_review(self.run.config, "prompt", schemas.REVIEW, root, root / "review.log", 1)
            self.assertFalse(result.ok)
            self.assertEqual(result.output, {})


class TriageTickTest(unittest.TestCase):
    def test_tick_budget_stops_triage_and_maintainer_issues_go_first(self):
        external = Issue(3, "t", "b", "x", "NONE", False, [], [])
        trusted = Issue(9, "t", "b", "m", "OWNER", False, [], [])
        later = Issue(10, "t", "b", "m", "OWNER", False, [], [])
        gh = types.SimpleNamespace(open_issues=lambda: [external, trusted, later])
        config = types.SimpleNamespace(triage_tick_budget_usd=5.0, triage_budget_usd=4.0)
        seen = []

        def fake(config, gh, issue, base, dry_run, force, budget):
            seen.append((issue.number, budget))
            return "ok", 4.5

        with mock.patch.object(triage, "triage_issue", side_effect=fake):
            spent = triage.triage_all(config, gh, Path("."), dry_run=True)
        self.assertEqual((seen, spent), ([(9, 4.0)], 4.5))


class ReviewParsingTest(unittest.TestCase):
    def test_quoted_intro_to_a_complete_markdown_fence_is_prose(self):
        for heading in ('Here is my "review".', 'Here is my "review [draft]".'):
            reply = heading + '\n```json\n{"verdict": "clean"}\n```'
            with self.subTest(heading=heading):
                self.assertEqual(agents.parse_json_object(reply), {"verdict": "clean"})
        notes = {"notes": "Check the ``` example."}
        self.assertEqual(agents.parse_json_object("```json\n" + json.dumps(notes) + "\n```"), notes)

    def test_quoted_or_embedded_fences_are_not_review_objects(self):
        fence = '```json\n{"verdict": "clean"}\n```'
        for reply in ('Example: "' + fence + '"', 'Example: ' + fence, fence + ' end',
                      '"\n' + fence + '\n"', '[\n' + fence + '\n]', fence + '\n' + fence,
                      'Example output:\n````\n' + fence + '\n````', '~~~\n' + fence + '\n~~~',
                      '][\n{"verdict": "clean"}', '[{]}\n' + fence):
            with self.subTest(reply=reply):
                self.assertIsNone(agents.parse_json_object(reply))

    def test_markdown_line_endings_do_not_split_unicode_in_a_json_string(self):
        note = {"notes": "first\u2028second\u2029third"}
        for newline in ("\n", "\r\n", "\r"):
            with self.subTest(newline=newline):
                text = newline.join(("```json", json.dumps(note, ensure_ascii=False), "```"))
                self.assertEqual(agents.parse_json_object(text), note)

    def test_fenced_or_prefixed_json_is_recovered(self):
        self.assertEqual(agents.parse_json_object('```json\n{"verdict": "clean"}\n```'), {"verdict": "clean"})
        self.assertEqual(agents.parse_json_object('note: {"a": {"b": 1}} end'), {"a": {"b": 1}})
        self.assertIsNone(agents.parse_json_object("no json here"))
        self.assertIsNone(agents.parse_json_object("[1, 2]"))

    def test_unknown_severities_and_malformed_findings_block(self):
        review = schemas.normalize_review({"verdict": "clean", "assurance": CONFIRMED, "findings": [{"severity": "critical", "summary": "x"}, "loose"]})
        self.assertEqual([f["severity"] for f in review["findings"]], ["major", "major"])
        self.assertEqual(len(schemas.blocking_findings(review)), 2)
        self.assertIsNone(schemas.normalize_review({"verdict": "lgtm"}))
        self.assertIsNone(schemas.normalize_review(["not", "a", "dict"]))

    def test_a_verdict_without_a_findings_list_is_no_verdict(self):
        self.assertIsNone(schemas.normalize_review({"verdict": "clean", "assurance": CONFIRMED}))
        self.assertIsNone(schemas.normalize_review({"verdict": "clean", "assurance": CONFIRMED, "findings": None}))
        self.assertEqual(schemas.normalize_review({"verdict": "clean", "assurance": CONFIRMED, "findings": []})["findings"], [])


if __name__ == "__main__":
    unittest.main()
