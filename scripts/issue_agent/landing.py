from __future__ import annotations

import subprocess
import time
from typing import List, Optional

from . import agents, render, schemas, workspace
from .gates import TERMINAL_GATES, pit_tally
from .github import failed_checks
from .outcomes import machine_id, post_run
from .pipeline import Outcome, Run, check_gates, fix, head, implement, local_gates, overdue, values
from .policy import BRANCH_PREFIX
from .proc import CommandError, git, log

POLL_SECONDS = 30


def execute(run: Run) -> Outcome:
    run.logs.mkdir(parents=True, exist_ok=True)
    run.base_sha = workspace.prepare_clone(run.config, run.clone, run.branch)
    log(f"#{run.issue.number}: run {run.run_id} on {run.branch} from {run.base_sha[:12]}")
    for step in (implement, local_gates, open_pr, review_loop, ci_loop, land):
        outcome = overdue(run) or step(run)
        if outcome is not None:
            return outcome
    return Outcome("blocked", "the pipeline ended without an outcome")


def open_pr(run: Run) -> Optional[Outcome]:
    for number, branch in run.gh.open_prs_with_prefix(f"{BRANCH_PREFIX}{run.issue.number}-"):
        run.gh.close_pr(number, f"Superseded by agent run `{run.run_id}`.")
    run.pushed_sha = workspace.push(run.config, run.clone, run.branch, "")
    run.pr = run.gh.create_pr(run.branch, run.report["title"], render.pr_body(run.issue.number, run.report, run.gates, run.pit))
    log(f"#{run.issue.number}: opened PR #{run.pr}")
    post_run(run.gh, run.issue.number, run.run_id, "pr-open", [f"PR #{run.pr} on `{run.branch}`."],
             {"machine": machine_id(run.config), "branch": run.branch, "pr": run.pr})
    return None


def fix_and_republish(run: Run, kind: str, details: str) -> Optional[Outcome]:
    previous = render.pr_body(run.issue.number, run.report, run.gates, run.pit)
    stop = fix(run, kind, details) or local_gates(run)
    if stop:
        return stop
    if not published_review_matches(run, check_base=False, previous=previous):
        return Outcome("needs-decision", "the published assurance record or PR head changed during the fix")
    if not run.gh.holds_claim(run.issue.number, run.claim_sha):
        return Outcome("blocked", "this run lost its claim during the fix")
    run.pushed_sha = workspace.push(run.config, run.clone, run.branch, run.pushed_sha)
    if not published_review_matches(run, check_base=False, previous=previous):
        return Outcome("needs-decision", "the published assurance record or PR head changed during the push")
    if not run.gh.holds_claim(run.issue.number, run.claim_sha):
        return Outcome("blocked", "this run lost its claim during the push")
    run.gh.pr_edit_body(run.pr, render.pr_body(run.issue.number, run.report, run.gates, run.pit))
    return None


def published_review_matches(run: Run, *, check_base: bool, previous: Optional[str] = None) -> bool:
    state = run.gh.pr_review_state(run.pr)
    # Before replacing the body, protect edits anywhere in the prior publication.
    body = (state.get("body") or "").replace("\r\n", "\n")
    if previous is not None:
        matches = body == previous.replace("\r\n", "\n")
    else:
        summary = render.pr_summary(run.report)
        matches = summary.startswith("assurance: SKIPPED") and body.startswith(
            f"## Summary\n\n{summary}\n\nContract items added or changed:")
    return (
        matches
        and state.get("baseRefName") == run.config.base_branch
        and state.get("headRefOid") == run.pushed_sha
        and (not check_base or state.get("baseRefOid") == run.base_sha)
    )


def review_loop(run: Run, *, after_rebase: bool = False) -> Optional[Outcome]:
    while True:
        if not published_review_matches(run, check_base=after_rebase):
            return Outcome("needs-decision", "the published assurance record or PR head no longer matches the request")
        run.review_count += 1
        review = independent_review(run)
        if review is None:
            return Outcome("blocked", "independent review or assurance assessment missing after retry")
        if review["assurance"]["decision"] == "confirmed" and not published_review_matches(
                run, check_base=after_rebase):
            review = {**review, "verdict": "incomplete", "assurance": {
                "decision": "unconfirmed", "reason": "The published record changed during review."}}
        comment = render.review_comment(run.review_count, run.base_sha, run.pushed_sha, run.config.codex_model, review)
        run.gh.pr_comment(run.pr, comment)
        run.history.append(review)
        if review["assurance"]["decision"] == "run-required":
            return Outcome("needs-decision", "the independent reviewer requires contract-derived verification")
        if after_rebase and review["findings"]:
            return Outcome("blocked", "independent review found issues after rebase")
        if review["assurance"]["decision"] != "confirmed":
            return Outcome("blocked", "the independent reviewer did not confirm the assurance skip")
        blocking = schemas.blocking_findings(review)
        if not blocking:
            if review["verdict"] != "clean":
                return Outcome("blocked", "the reviewer requested changes without a blocking finding")
            return None
        if run.review_count >= run.config.review_rounds:
            return Outcome("blocked", f"{len(blocking)} blocking review findings remain after {run.review_count} rounds")
        stop = fix_and_republish(run, "independent review", render.findings_text(blocking))
        if stop:
            return stop


STRICT_JSON = ("\n\nYour previous answer could not be parsed. Reply with only the JSON object that the output schema "
               "describes: no prose, no markdown fences.")


def independent_review(run: Run) -> Optional[dict]:
    diffstat = git(run.clone, "diff", "--stat", f"{run.base_sha}..{run.pushed_sha}")
    prompt = agents.render("review", values(
        run,
        summary=render.pr_summary(run.report),
        contract_items=agents.joined(run.report.get("contract_items") or []),
        pit=pit_text(run),
        head_sha=run.pushed_sha,
        diffstat=diffstat,
        previous=previous_rounds(run),
    ))
    for attempt in range(2):
        result = agents.codex_review(run.config, prompt + (STRICT_JSON if attempt else ""), schemas.REVIEW, run.clone,
                                     run.logs / f"review-{run.review_count}-{attempt}.log", run.config.review_timeout_min)
        review = schemas.normalize_review(result.output)
        if review and review["assurance"]["decision"] == "run-required":
            if result.objection:
                review["notes"] = "\n".join(filter(None, (review["notes"], result.objection)))
            return review
        incomplete = not result.ok or review is None
        notes = result.output.get("notes")
        objection = result.objection or (notes.strip() if incomplete and isinstance(notes, str) else "")
        if objection or (incomplete and result.output.get("verdict") == "changes-requested"):
            return {"verdict": "incomplete", "findings": (review or {}).get("findings", []),
                    "notes": objection or "Changes requested in an incomplete review.",
                    "assurance": {"decision": "unconfirmed", "reason": "An objection needs maintainer review."}}
        if review is None:
            continue
        if result.ok:
            return review
        if review["findings"]:
            review["assurance"] = {"decision": "unconfirmed", "reason": "The reviewer did not finish successfully."}
            review["verdict"] = "incomplete"
            return review
    return None


def pit_text(run: Run) -> str:
    counted = pit_tally(run.pit) if run.pit else "not run"
    listing = "\n".join(f"- {s}" for s in (run.pit.get("survivors") or [])[:40])
    return f"Runner count: {counted}\n{listing}\n\nAgent classification: {run.report.get('pit') or '(none)'}"


def previous_rounds(run: Run) -> str:
    if not run.history:
        return ""
    lines = ["## Previous rounds", "", "Check that each earlier finding is actually resolved, then look beyond them.", ""]
    for index, review in enumerate(run.history, 1):
        lines.append(f"Round {index}:\n{render.findings_text(review.get('findings') or [])}")
    dispositions = run.report.get("dispositions") or []
    if dispositions:
        lines.append("Implementer dispositions:\n" + "\n".join(f"- {d.get('disposition')}: {d.get('finding')} -> {d.get('action')}" for d in dispositions))
    return "\n\n".join(lines)


def wait_ci(run: Run, sha: str) -> tuple:
    deadline = time.monotonic() + run.config.ci_timeout_min * 60
    previous = None
    while time.monotonic() < deadline:
        time.sleep(POLL_SECONDS)
        checks = run.gh.commit_checks(sha, run.pr, run.base_sha)
        identities = frozenset((c["id"], c["name"], c["verified"]) for c in checks)
        settled = checks and all(c["bucket"] != "pending" for c in checks) and identities == previous
        previous = identities
        if settled:
            if not all(c["verified"] for c in checks):
                return "unverified", []
            failed = failed_checks(checks)
            return ("red", failed) if failed else ("green", [])
    return "timeout", []


def ci_loop(run: Run) -> Optional[Outcome]:
    for attempt in range(run.config.ci_rounds + 1):
        state, failed = wait_ci(run, run.pushed_sha)
        if state == "green":
            return None
        if state == "timeout":
            return Outcome("blocked", f"CI did not settle within {run.config.ci_timeout_min} minutes")
        if state == "unverified":
            return Outcome("needs-decision", "CI cannot establish the reviewed PR, target branch and commit range")
        if attempt == run.config.ci_rounds:
            break
        details = "\n\n".join(f"Check `{c['name']}` failed. Log tail:\n{run.gh.failed_log(c['link'])}" for c in failed)
        stop = fix_and_republish(run, "CI", details)
        if stop:
            return stop
        stop = review_loop(run)
        if stop:
            return stop
    return Outcome("blocked", f"CI still fails after {run.config.ci_rounds} fix rounds")


def human_reasons(run: Run) -> List[str]:
    reasons = []
    if run.human_paths:
        reasons.append("touches maintainer-merge paths: " + ", ".join(run.human_paths))
    reasons += run.unresolved
    reasons += [f"gate {g.name} is inconclusive: {g.detail}" for g in run.gates if g.status == "inconclusive"]
    return reasons


def hold_rebase(run: Run, current: str, state: str, reason: str, *, prohibited: bool = False) -> Outcome:
    location = f"Last pushed by this run at {run.pushed_sha}. Unpublished {run.base_sha}..{current} in run {run.run_id}."
    if prohibited:
        return Outcome("blocked", f"{location} No patch exported. {reason}")
    try:
        workspace.export_patch(run.clone, run.base_sha, run.directory / "held.patch")
    except (CommandError, OSError, UnicodeError) as error:
        return Outcome("blocked", f"{location} Patch export failed ({type(error).__name__}). "
                       f"Do not use held.patch. {reason}")
    return Outcome(state, f"{location} Saved as held.patch. Recheck local gates, PIT when applicable, "
                   f"review and CI before merging. {reason}")


def land(run: Run) -> Outcome:
    reasons = human_reasons(run)
    if reasons:
        if any(g.name == "pit" and g.status == "pass" for g in run.gates):
            reasons.append("a maintainer must verify PIT evidence against the final inputs")
        return Outcome("review", "; ".join(reasons))
    fresh_base = workspace.rebase_onto_base(run.config, run.clone, run.base_sha)
    if fresh_base is None:
        return Outcome("review", f"rebasing onto {run.config.base_branch} conflicts; resolve and merge by hand")
    current = head(run)
    if fresh_base != run.base_sha and current == run.pushed_sha:
        return Outcome("needs-decision", "the base changed without a new head for fresh CI")
    if current != run.pushed_sha:
        run.base_sha = fresh_base
        failed = check_gates(run, check_pit=True)
        reasons = human_reasons(run)
        if failed or reasons:
            detail = "; ".join([f"{g.name}: {g.detail[:200]}" for g in failed] + reasons)
            return hold_rebase(run, current, "blocked" if failed else "review", detail,
                               prohibited=any(g.name in TERMINAL_GATES for g in failed))
    if any(g.name == "pit" and g.status == "pass" for g in run.gates):
        # The raw mutation XML has no commit ID. Timestamps catch stale results but cannot prove freshness.
        if current != run.pushed_sha:
            return hold_rebase(run, current, "needs-decision", "PIT evidence needs maintainer verification.")
        return Outcome("needs-decision", f"a maintainer must verify PIT evidence against {current}")
    if current != run.pushed_sha:
        try:
            matches = published_review_matches(run, check_base=True)
            owned = matches and run.gh.holds_claim(run.issue.number, run.claim_sha)
        except (CommandError, OSError, ValueError, subprocess.TimeoutExpired) as error:
            return hold_rebase(run, current, "blocked", f"Cannot verify the published range ({type(error).__name__}).")
        if not matches:
            return hold_rebase(run, current, "needs-decision", "The published record changed during rebase.")
        if not owned:
            return hold_rebase(run, current, "blocked", "This run lost its claim during rebase.")
        run.pushed_sha = workspace.push(run.config, run.clone, run.branch, run.pushed_sha)
        stop = overdue(run) or review_loop(run, after_rebase=True)
        if stop:
            return stop
        state, _ = wait_ci(run, run.pushed_sha)
        if state != "green":
            return Outcome("blocked", f"CI is {state} after rebasing onto {run.config.base_branch}")
    stop = overdue(run)
    if stop:
        return stop
    if not run.gh.holds_claim(run.issue.number, run.claim_sha):
        return Outcome("blocked", "this run no longer holds its claim tag; another runner may own the issue now")
    if not published_review_matches(run, check_base=True):
        return Outcome("blocked", "the PR range or assurance record changed after independent review")
    merged = merge(run)
    if isinstance(merged, Outcome):
        return merged
    run.gh.delete_branch(run.branch)
    log(f"#{run.issue.number}: merged PR #{run.pr} as {merged[:12]}")
    return Outcome("merged", f"PR #{run.pr}", merged)


def merge(run: Run):
    subject = f"{run.report['title']} (#{run.pr})"
    try:
        return run.gh.merge_pr(run.pr, run.pushed_sha, subject, render.squash_body(run.issue.number, run.report))
    except CommandError:
        state, sha = run.gh.pr_state(run.pr)
        if state != "MERGED":
            raise
        try:
            base = run.gh.pr_base(run.pr)
        except CommandError:
            base = ""
        if base == run.config.base_branch:
            return sha
        return Outcome("needs-decision", f"PR #{run.pr} merged as {sha[:12]} but its base could not be confirmed as {run.config.base_branch}")
