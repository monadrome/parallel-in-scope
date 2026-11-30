#!/usr/bin/env python3
"""Flag dated verification and review evidence inside live design contracts.

Live contracts state principles, invariants, trade-offs, and rejected alternatives; the code is
the source of truth for what the library does. Tests check the contracts' rules and may repeat
them; they do not replace a rule's statement. Test counts, mutation tallies,
throwaway paths, reviewer or model identities, and review or verification record sections are
dated evidence that belongs in commit messages or ``verification/delivery-ledger.md``. Test class
names are volatile too: they change with test refactors, so a contract does not map its rules to
tests (the tests and ``verification/race-claims/claims.json`` hold that mapping). See
the "Document maintenance principles" in
.agents/skills/project-delivery/references/documentation.md (principles 1, 5, and 7).

Scope: tracked top-level ``design/*.md`` files except ``AGENTS.md``, ``decision-log.md``, and
``proposal-lifecycle.md``. Fenced code and HTML comments are skipped.

Findings are warnings by default (exit 0); ``--strict`` makes any finding fail (exit 1).
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from proposal_md import tracked_top_level_design_documents, unfenced_lines  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]

EXCLUDED = {"AGENTS.md", "decision-log.md", "proposal-lifecycle.md"}

TEST_COUNT = re.compile(r"\b\d+ tests\b")
MUTATION_TALLY = re.compile(
    r"\bmutations?\b.*\bkilled\b|\b\d+/\d+ killed\b|\b\d+ (?:killed|survived|uncovered)\b",
    re.IGNORECASE,
)
RATIO = re.compile(r"\b\d+/\d+\b")
COVERAGE = re.compile(r"\bcoverage\b", re.IGNORECASE)
TEST_CLASS = re.compile(r"\b[A-Z][A-Za-z0-9]*Tests?\b(?:#\w+)?")
TMP_PATH = re.compile(r"(?<![\w.-])/tmp/")
RECORD_HEADING = re.compile(
    r"^#{1,6}\s+(?:\d+(?:\.\d+)*\.?\s+)?(?:"
    r"(?:Independent|Adversarial) review(?: record)?"
    r"|Verification and (?:adversarial )?review"
    r"|Review and verification(?: lessons)?"
    r"|Required test matrix"
    r"|Verification matrix"
    r"|Verification baseline"
    r"|Acceptance criteria"
    r"|Review-fix record"
    r"|Regression locks?"
    r")\b",
    re.IGNORECASE,
)
# Reviewer and model identities, seeded from the records the 2026-11-29 condensation removed.
# Tool names such as codex or claude are adapter names in live contracts and are not listed.
MODEL_IDS = re.compile(
    r"\bGPT-\d+(?:\.\d+)?(?: [A-Z][a-z]+)?"
    r"|\bdeepseek-v\d[\w.-]*"
    r"|\bglm-\d[\w.-]*"
    r"|\bkimi-k\d[\w.-]*"
    r"|\bclaude-(?:opus|sonnet|haiku)-[\w.-]+",
    re.IGNORECASE,
)


def live_contracts(root: Path) -> list[str]:
    return [
        f"design/{name}"
        for name in tracked_top_level_design_documents(root)
        if name not in EXCLUDED
    ]


def line_findings(line: str) -> list[str]:
    kinds = []
    if RECORD_HEADING.match(line):
        kinds.append("record section heading")
    if TEST_COUNT.search(line):
        kinds.append("test count")
    if MUTATION_TALLY.search(line):
        kinds.append("mutation tally")
    if RATIO.search(line) and COVERAGE.search(line):
        kinds.append("coverage ratio")
    if TEST_CLASS.search(line):
        kinds.append("test class name")
    if TMP_PATH.search(line):
        kinds.append("/tmp/ path")
    if MODEL_IDS.search(line):
        kinds.append("reviewer or model identity")
    return kinds


def findings(root: Path) -> list[str]:
    found = []
    for relative in live_contracts(root):
        text = (root / relative).read_text(encoding="utf-8")
        for number, line in unfenced_lines(text):
            for kind in line_findings(line):
                found.append(f"{relative}:{number}: {kind}: {line.strip()}")
    return found


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--strict", action="store_true", help="fail when any finding is reported")
    args = parser.parse_args(argv)
    found = findings(ROOT)
    if not found:
        print("Design content: OK")
        return 0
    stream = sys.stderr if args.strict else sys.stdout
    label = "failed" if args.strict else "warnings"
    print(f"Design content {label}:", file=stream)
    print("\n".join(f"- {finding}" for finding in found), file=stream)
    return 1 if args.strict else 0


if __name__ == "__main__":
    sys.exit(main())
