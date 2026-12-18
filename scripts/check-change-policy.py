#!/usr/bin/env python3
"""Check committed changes, classify delivery routes and print review signals."""

from __future__ import annotations

import argparse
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
                        known.update(map(int, MARKER.findall(content(parent, path))))
            yield from sequence(kind, known, new - removed)
            if (new or removed) and kind == "proposal" and "design/AGENTS.md" not in paths:
                yield "proposal intake or retirement must update design/AGENTS.md in the same commit"
            for number in removed - new:
                if kind == "proposal":
                    marker = f"proposal:P{number:04}"
                    if not any(re.fullmatch(r"design/[^/]+\.md", p) and p != "design/AGENTS.md"
                               and paths[p] != "D" and marker in content(commit, p) for p in paths):
                        yield f"missing same-commit disposition for {marker}"
                elif not any(p.startswith(("design/", "docs/")) and paths[p] != "D" for p in paths):
                    yield f"ADR {number:04}: missing retirement destination"
    for path, status in paths.items():
        if path.startswith("refactoring-review/lenses/") and status != "A":
            old = RULE.findall(content(parent, path))
            new = RULE.findall(content(commit, path)) if status != "D" else []
            if set(old) - set(new) or len(new) != len(set(new)):
                yield f"{path}: preserve unique rule ids and retire rules in place"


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
        return {**model.coordinates(".//dependency"), **model.coordinates(".//plugin")}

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
    if path.endswith(".md"):
        for error in markdown_errors(path, before, after):
            yield "ERROR", error


def markdown_errors(path, before, after):
    visible = "\n".join(line for _, line in unfenced_lines(after))
    previous = "\n".join(line for _, line in unfenced_lines(before))
    lines = list(added(previous, visible))
    for line in lines:
        if re.search(r"\.[a-z]+#L\d+\b", line):
            yield "cite a symbol or stable anchor instead of a line"
        if re.search(r"\[.?" + MARKER.pattern + r".?]\(", line):
            yield "historical proposal markers must be plain text"
        for target, anchor in re.findall(r"\]\(([^()\s#]+\.md)#([^()\s]+)\)", line):
            if ":" in target or target.startswith("/") or path == "CHANGELOG.md":
                continue
            dest = (ROOT / path).parent / target
            if not dest.resolve().is_relative_to(ROOT) or dest.resolve().is_relative_to(ROOT / HIDDEN):
                continue
            if dest.is_file() and dest.resolve() != (ROOT / path).resolve():
                heading = re.compile(r'^#{1,6}\s.+<a id="' + re.escape(anchor) + r'"(?: data-invariant)?></a>')
                if not any(heading.match(text) for _, text in unfenced_lines(dest.read_text(encoding="utf-8"))):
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
    commits = git("rev-list", "--reverse", base + "..HEAD").splitlines()
    if args.maintenance:
        return int(not commits or subprocess.call(["git", "merge-base", "--is-ancestor", base, "HEAD"], cwd=ROOT)
                   or any(not path.startswith(HIDDEN) for c in commits for path in changes(c + "^", c)))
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
