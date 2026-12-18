#!/usr/bin/env python3
"""Check committed changes, classify delivery routes and print review signals."""

from __future__ import annotations

import argparse
import posixpath
from collections import Counter
import tempfile
from pathlib import Path
import re
import runpy
import subprocess
import sys

from issue_agent.policy import FORBIDDEN_RE, SECRET_RE
from proposal_md import unfenced_lines

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
reference_errors = runpy.run_path(str(SCRIPTS / "check-doc-refs.py"))["line_violations"]
SPELLING = runpy.run_path(str(SCRIPTS / "check-java-conventions.py"))["SINGLE_L"]
PROTECTED = runpy.run_path(str(SCRIPTS / "check-verification-integrity.py"))["is_protected_file"]
Pom = runpy.run_path(str(SCRIPTS / "check-project-policy.py"))["Pom"]
MARKER = re.compile(r"\bproposal:P([0-9]{4})\b")
PROPOSAL = re.compile(r"design/(?:archive/(?:proposal/)?|proposal/)P([0-9]{4})-")
RECORD = re.compile(r"adr/([0-9]{4})-")
RULE = re.compile(r"^### ([A-Z][0-9]{2})\b", re.M)
HEADER = re.compile(r"^[a-z][a-z0-9-]*(?:\([^)]+\))?!?: [a-z0-9" + "\x60" + r"].*")
HIDDEN = "verification/contract-tests/"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT).decode("utf-8")


def changes(base, head):
    paths = git("diff", "--no-renames", "--name-status", "-z", base, head, "--").split("\0")
    return dict(zip(paths[1::2], paths[0::2]))


def content(revision, path):
    if path.startswith(HIDDEN):
        raise ValueError("hidden content is outside the change scan")
    data = subprocess.check_output(["git", "show", f"{revision}:{path}"], cwd=ROOT)
    return data.decode("utf-8", errors="replace")


def added(before, after):
    old = Counter(before.splitlines())
    for line in after.splitlines():
        if old[line]:
            old[line] -= 1
        else:
            yield line


def sequence(kind, current, introduced):
    highest = max(current, default=0)
    for number in sorted(introduced):
        highest += 1
        if number != highest:
            yield f"{kind} {number:04}: expected next id {highest:04}"


def visible_text(text):
    return "\n".join(line for _, line in unfenced_lines(text))


def disposition_lines(parent, commit, paths):
    for path, status in paths.items():
        if status == "D" or not path.endswith(".md") or path.endswith("/AGENTS.md"):
            continue
        if not (re.fullmatch(r"design/[^/]+\.md", path) or path == "docs/zh/design/idea-graveyard.md"):
            continue
        old = visible_text(content(parent, path)) if status != "A" else ""
        yield path, "\n".join(added(old, visible_text(content(commit, path))))


def adr_history(parent, commit, paths, path):
    before = visible_text(content(parent, path))
    if paths[path] == "D":
        if not re.search(r"(?m)^- Status: Superseded\s*$", before):
            yield f"{path}: only a Superseded record can be retired"
        title = re.search(r"(?m)^# ADR \d{4}: (.+)", before)
        date = re.search(r"(?m)^- Date: (\d{4}-\d\d-\d\d)", before)
        if not (title and date and any(title[1] in text and date[1] in text
                                      for _, text in disposition_lines(parent, commit, paths))):
            yield f"{path}: retirement destination must retain the record title and date"
        return
    fields = re.compile(r"(?m)^- (?:Status|Supersedes|Superseded by|Partially superseded by): .*(?:\n  .*)*")
    if fields.findall(before) != fields.findall(visible_text(content(commit, path))):
        if not any(p.endswith("/AGENTS.md") and paths[p] != "D" for p in paths):
            yield f"{path}: update the owning subject route in the same commit"


def history_errors(parent, commit, paths):
    # Inspect each landed step so the final diff cannot conceal an intermediate retirement.
    names = list(paths)
    if any(PROPOSAL.match(p) or RECORD.match(p) for p in names):
        previous = git("ls-tree", "-r", "--name-only", parent, "--", "design", "adr").splitlines()
        for kind, pattern in (("proposal", PROPOSAL), ("ADR", RECORD)):
            known = {int(m[1]) for path in previous if (m := pattern.match(path))}
            new = {int(m[1]) for path in names if paths[path] == "A" and (m := pattern.match(path))}
            removed = {int(m[1]) for path in names if paths[path] == "D" and (m := pattern.match(path))}
            if not new and not removed:
                continue
            if kind == "proposal":
                for path in previous:
                    if re.fullmatch(r"design/[^/]+\.md", path) and path != "design/AGENTS.md":
                        known.update(map(int, MARKER.findall(visible_text(content(parent, path)))))
            if kind == "ADR" and new - removed:
                # A retirement can remove the largest visible number from the parent.
                historical = git("log", "-z", "--format=", "--no-renames", "--name-only", parent, "--", "adr")
                known.update(int(m[1]) for p in historical.split("\0") if (m := RECORD.match(p)))
            yield from sequence(kind, known, new - removed)
            if (new or removed) and kind == "proposal" and "design/AGENTS.md" not in paths:
                yield "proposal intake or retirement must update design/AGENTS.md in the same commit"
            for number in removed - new:
                if kind == "proposal":
                    marker = f"proposal:P{number:04}"
                    if not any(p.startswith("design/") and f"{number:04}" in MARKER.findall(text)
                               for p, text in disposition_lines(parent, commit, paths)):
                        yield f"missing same-commit disposition for {marker}"
    for path, status in paths.items():
        if RECORD.match(path) and status != "A":
            yield from adr_history(parent, commit, paths, path)
        if path.startswith("refactoring-review/lenses/"):
            before = content(parent, path) if status != "A" else ""
            after = content(commit, path) if status != "D" else ""
            old, new = RULE.findall(before), RULE.findall(after)
            if set(old) - set(new) or len(new) != len(set(new)):
                yield f"{path}: preserve unique rule ids and retire rules in place"
            retired = re.compile(r"^### ([A-Z][0-9]{2})\b(?:[ \t]+Retired\b|[^\n]*\n\s*Retired\b)", re.M | re.I)
            if set(retired.findall(before)) - set(retired.findall(after)):
                yield f"{path}: do not reactivate a retired rule id"


def java_routes(files):
    if not files:
        return {}
    with tempfile.TemporaryDirectory() as tmp:
        cmd = ["java", str(SCRIPTS / "CheckJavaPolicy.java"), "--routes"]
        for index, pair in enumerate(files.values()):
            for side, source in enumerate(pair):
                target = Path(tmp, f"Version{index}_{side}.java")
                target.write_text(source, encoding="utf-8")
                cmd.append(str(target))
        results = subprocess.check_output(cmd, text=True).splitlines()
        return dict(zip(files, (set(line.split(",")) for line in results), strict=True))


def dependency_review(before, after):
    def versions(text):
        if not text:
            return {}
        model = Pom(text)
        return {(kind, name): version for kind in (".//dependency", ".//plugin", ".//annotationProcessorPaths/path")
                for name, version in model.coordinates(kind).items()}

    previous = versions(before)
    for artifact, (version, _) in versions(after).items():
        if artifact not in previous:
            return True
        old = previous[artifact][0]
        if old != version and (not version[:1].isdigit() or old.split(".")[0] != version.split(".")[0]):
            return True
    return False


def classify(path, before, after, flags=()):
    if PROTECTED(path):
        yield "PR", "protected verification infrastructure"
    if path.startswith(".github/workflows/") or path == "mkdocs/requirements.txt":
        yield "MAINTAINER", "workflow or site dependencies"
    if path.endswith(".java"):
        if "api" in flags and path.startswith("core/src/main/java/"):
            yield "PR", "public declaration change requires rationale and API review"
        if "primitive" in flags:
            yield "MAINTAINER", "review low-level concurrency primitive and alternatives"
        elif "code" in flags and path.startswith("core/"):
            yield "CORE", "executable core or test change"
    if path == "pom.xml" or path.endswith("/pom.xml"):
        if dependency_review(before, after):
            yield "MAINTAINER", "new dependency, plugin or major version change"
    if path.startswith("ledger/") or path.startswith("design/analysis/"):
        yield "REVIEW", "requires explicit authorization"
    if after and path.startswith(("design/archive/", ".agents/skills/", ".agents/workflow/", ".agents/reviews/")):
        yield "ERROR", "do not add archives or contributor workflows"
    if re.match(r"docs/(en|zh)/migration-v.*\.md$", path):
        yield "ERROR", "released migration guides are frozen"
    if FORBIDDEN_RE.search(path) or any(SECRET_RE.search(line) for line in added(before, after)):
        yield "ERROR", "sensitive file or content, values withheld"
    if path in {"README.md", "README.zh-CN.md", "mkdocs/mkdocs.yml"} and any(
            re.search(r"\badr/\d{4}-", line) for line in added(before, after)):
        yield "REVIEW", "new ADR navigation needs an explicit request"
    if path.endswith((".md", ".java")) and not path.startswith(("design/analysis/", "design/archive/")):
        if any(SPELLING.search(line) for line in added(before, after)):
            yield "REVIEW", "check doubled-l spelling and preserve third-party names and quotations"
    if path.endswith(".md"):
        for error in markdown_errors(path, before, after, "HEAD"):
            yield "ERROR", error


def markdown_errors(path, before, after, revision=None):
    visible = "\n".join(line for _, line in unfenced_lines(after))
    previous = "\n".join(line for _, line in unfenced_lines(before))
    lines = list(added(previous, visible))
    for line in lines:
        if path == "CHANGELOG.md" or path.startswith(("verification/", "refactoring-review/")):
            yield from reference_errors(line)
        if re.search(r"\.[a-z]+#L\d+\b", line):
            yield "cite a symbol or stable anchor instead of a line"
        if re.search(r"\[.?" + MARKER.pattern + r".?]\(", line):
            yield "historical proposal markers must be plain text"
        for target, anchor in re.findall(r"\]\(([^()\s#]+\.md)#([^()\s]+)\)", line):
            if ":" in target or target.startswith("/") or path == "CHANGELOG.md":
                continue
            dest = posixpath.normpath(posixpath.join(posixpath.dirname(path), target))
            if dest == path or dest.startswith(("../", HIDDEN)):
                continue
            if revision is None:
                text = (ROOT / dest).read_text(encoding="utf-8")
            else:
                if not git("ls-tree", revision, "--", dest):
                    yield f"missing committed document: {target}"
                    continue
                text = content(revision, dest)
            heading = re.compile(r'^#{1,6}\s.+<a id="' + re.escape(anchor) + r'"(?: data-invariant)?></a>')
            if not any(heading.match(line) for _, line in unfenced_lines(text)):
                yield f"cross-document link needs an explicit heading anchor: {target}#{anchor}"
    ids = re.compile(r'<a id="([^"]+)"(?: data-invariant)?></a>')
    old, new = Counter(ids.findall(previous)), Counter(ids.findall(visible))
    for anchor in new:
        if new[anchor] > max(1, old[anchor]):
            yield f"duplicate explicit anchor: {anchor}"
    if path.startswith("design/analysis/") and not before and not (
            re.search(r"\d{4}-\d\d-\d\d", visible[:1000]) and
            re.search(r"not (?:a )?(?:current )?contract", visible[:1000], re.I)):
        yield "include a dated analysis note with non-contract status"


def commit_errors(parent, commit, paths, message):
    for path, status in paths.items():
        if path.startswith(HIDDEN) or status == "D":
            continue
        if FORBIDDEN_RE.search(path):
            yield "sensitive file in commit, path withheld"
            continue
        if path.endswith((".png", ".jpg", ".gif", ".pdf", ".ico", ".woff2", ".zip")):
            continue
        old = content(parent, path) if status != "A" else ""
        if any(SECRET_RE.search(line) for line in added(old, content(commit, path))):
            yield "sensitive content in commit, values withheld"
    if not HEADER.match(message):
        yield "use a Conventional Commit and lowercase summary"
    governance = {"contributing/delivery.md", "verification/verification-integrity.md",
                  "verification/java-conventions.md", "verification/static-policy.md",
                  "design/issue-automation.md", "design/proposal-lifecycle.md"}
    if governance.intersection(paths):
        for field in ("MUST:", "MUST NOT:"):
            if not re.search(r"^" + field + r"[ \t]+\S", message, re.M):
                yield f"missing governance commit line {field}"
    if message.startswith(("refactor:", "refactor(")):
        pairs = {path: (content(parent, path) if status != "A" else "",
                        content(commit, path) if status != "D" else "")
                 for path, status in paths.items()
                 if "/src/test/" in path and path.endswith(".java") and not path.startswith(HIDDEN)}
        for path, flags in java_routes(pairs).items():
            if "assertions" in flags:
                yield f"{path}: separate test assertion edits from a refactor commit"
    yield from history_errors(parent, commit, paths)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", required=True)
    parser.add_argument("--direct", action="store_true", help="fail on a mandatory PR route")
    parser.add_argument("--ff", action="store_true", help="apply only the explicit user waiver of the core route")
    parser.add_argument("--maintenance", action="store_true", help="check hidden handoff ancestry and paths only")
    args = parser.parse_args()
    base = git("rev-parse", "--verify", "--end-of-options", args.base + "^{commit}").strip()
    if subprocess.call(["git", "merge-base", "--is-ancestor", base, "HEAD"], cwd=ROOT):
        parser.error("--base must be an ancestor of HEAD, use the merge base")
    commits = git("rev-list", "--reverse", base + "..HEAD").splitlines()
    if args.maintenance:
        return int(not commits or any(not path.startswith(HIDDEN) for c in commits for path in changes(c + "^", c)))
    failed = False
    for commit in commits:
        parents = git("show", "-s", "--format=%P", commit).split()
        if len(parents) != 1:
            continue
        msg = git("show", "-s", "--format=%B", commit)
        paths = changes(parents[0], commit)
        for error in commit_errors(parents[0], commit, paths, msg):
            print(f"ERROR {commit[:10]}: {error}")
            failed = True
    changed = changes(base, "HEAD")
    java = {path: (content(base, path) if status != "A" else "", content("HEAD", path) if status != "D" else "")
            for path, status in changed.items() if path.endswith(".java") and not path.startswith(HIDDEN)}
    flags = java_routes(java)
    for path, status in changed.items():
        if path.startswith(HIDDEN):
            continue
        if FORBIDDEN_RE.search(path):
            print("ERROR: forbidden sensitive path")
            failed = True
            continue
        if path in java:
            before, after = java[path]
        elif path.endswith((".png", ".jpg", ".gif", ".pdf", ".ico", ".woff2", ".zip")):
            before = after = ""
        else:
            before = content(base, path) if status != "A" else ""
            after = content("HEAD", path) if status != "D" else ""
        for level, reason in sorted(set(classify(path, before, after, flags.get(path, ())))):
            print(f"{level} {path}: {reason}")
            if level == "ERROR" or (args.direct and (level in {"PR", "MAINTAINER"} or level == "CORE" and not args.ff)):
                failed = True
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
