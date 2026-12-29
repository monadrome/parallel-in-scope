#!/usr/bin/env python3
"""Run static preflight on a clean commit or preview tree checks while editing."""

import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[1]
TREE = ("project-baseline", "project-policy", "demo-articles", "design-content",
        "english-docs", "local-links", "design-routes", "adr", "proposal", "doc-refs")
RANGE = ("change-policy", "java-conventions", "verification-integrity")
# These need build outputs, a separate execution environment or a dedicated job.
SEPARATE = ("adopt-compile-contract", "api-surface", "consumer-migration", "contract-tests",
            "dependency-updates", "java-bytecode", "pit-inventory", "race-claims", "rendered-ids")
QUIET = {"verification-integrity", "english-docs"}


def read_baseline():
    return json.loads((ROOT / ".agents/project-baseline.json").read_text(encoding="utf-8"))


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT).decode().strip()


def install_hook():
    if subprocess.run(["git", "config", "--get", "core.hooksPath"], cwd=ROOT,
                      stdout=subprocess.DEVNULL).returncode != 1:
        raise ValueError("custom hooks path in use, chain --pre-push from your existing hook")
    hook = ROOT / git("rev-parse", "--git-path", "hooks/pre-push")
    hook.parent.mkdir(parents=True, exist_ok=True)
    with hook.open("x", encoding="utf-8") as out:
        out.write("#!/bin/sh\nexec python3 scripts/check-all.py --pre-push\n")
    hook.chmod(0o755)
    print(f"Installed {hook}")


def push_target(lines, head, baseline):
    """Return the prior development tip and whether a topic also needs checking."""
    target = None
    topic = False
    for line in lines:
        _, local, ref, remote = line.rsplit(maxsplit=3)
        if not ref.startswith("refs/heads/") or not local.strip("0"):
            continue
        if local != head:
            raise ValueError("push each branch from its checked-out tip")
        if ref == "refs/heads/" + baseline["developmentLine"]:
            if not remote.strip("0"):
                raise ValueError("cannot verify creation of the development branch")
            target = remote
        else:
            topic = True
    return target, topic


def run(tree, label, args, quiet=False):
    print(f"Checking {label}", flush=True)
    stream = subprocess.DEVNULL if quiet else None
    subprocess.run([sys.executable, *args], cwd=tree, check=True,
                   stdin=subprocess.DEVNULL, stdout=stream, stderr=stream)


def check_range(tree, base, direct, ff):
    for name in RANGE:
        args = [f"scripts/check-{name}.py", "--base", base]
        if name == "change-policy" and direct:
            args.append("--direct")
            if ff:
                args.append("--ff")
        run(tree, name, args, name in QUIET)


def check_tree(tree, bases):
    """Run file checks and add script tests for affected committed ranges."""
    # A working copy can contain private edits that have not passed change policy.
    for name in TREE:
        run(tree, name, [f"scripts/check-{name}.py"], not bases or name in QUIET)
    if any(git("diff", "--no-renames", "--name-only", "-z", base, "HEAD", "--",
               "scripts", ".github/workflows", "mkdocs/requirements.txt") for base in bases):
        run(tree, "script tests", ["-m", "unittest", "discover", "-s", "scripts", "-t", "scripts"])


def comparison_base(head, base, ci_range, baseline):
    if ci_range and os.environ.get("GITHUB_EVENT_NAME") == "push":
        base = os.environ.get("PREVIOUS_HEAD", "")
        if base == "0" * len(head):
            if git("rev-list", "--parents", "-1", head) != head:
                raise ValueError("new branch has history, run check-all.py --base <verified ancestor>")
            return head
        if not base.strip("0"):
            raise ValueError("missing previous push tip")
    if base:
        base = git("rev-parse", "--verify", "--end-of-options", base + "^{commit}")
    else:
        base = git("merge-base", head, baseline["upstreamRef"])
        if ci_range and base == head:
            base = git("rev-parse", "HEAD^")
    return base


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--working-tree", action="store_true",
                       help="preview current files without range checks or script tests")
    modes.add_argument("--install-hook", action="store_true", help="create the local Git pre-push hook")
    modes.add_argument("--base", help="ancestor revision (default: development merge base)")
    modes.add_argument("--pre-push", action="store_true", help="read Git pre-push updates on stdin")
    modes.add_argument("--ci-range", action="store_true", help="CI range step only, for dispatch and push")
    parser.add_argument("--direct", action="store_true", help="reject mandatory PR routes")
    parser.add_argument("--ff", action="store_true", help="explicit waiver for ordinary core edits")
    args = parser.parse_args()
    if args.working_tree and args.direct:
        parser.error("--direct needs a committed range")
    if args.ff and not (args.direct or args.pre_push):
        parser.error("--ff needs --direct or --pre-push")
    try:
        # Preview lets the first tree checker report an invalid or missing manifest.
        baseline = None if args.working_tree else read_baseline()
        if args.install_hook:
            install_hook()
            return 0
        # Neither the temporary clone nor its tests may inherit the caller's index.
        for key in git("rev-parse", "--local-env-vars").splitlines():
            os.environ.pop(key, None)
        if args.working_tree:
            print("Working tree only (no range checks or script tests)", flush=True)
            check_tree(ROOT, ())
            return 0
        head = git("rev-parse", "HEAD")
        topic = False
        base = args.base
        if args.pre_push:
            base, topic = push_target(sys.stdin, head, baseline)
            if not base and not topic:
                return 0
            args.direct = args.direct or bool(base)
            if base and (args.ff or os.environ.get("PIS_FF_FOR") == head):
                args.ff = git("rev-list", "--parents", "-1", head).split() == [head, base]
        if git("status", "--porcelain", "--untracked-files=normal"):
            raise ValueError("commit or set aside local changes before running preflight")
        base = comparison_base(head, base, args.ci_range, baseline)
        bases = {base: args.direct}
        if topic and args.direct:
            bases.setdefault(comparison_base(head, None, False, baseline), False)
        # Tree checkers traverse directories, including ignored scratch files.
        # Check out only the outgoing commit without changing the caller's Git state.
        with tempfile.TemporaryDirectory() as tree:
            git("clone", "--quiet", "--shared", "--no-checkout", str(ROOT), tree)
            git("-C", tree, "-c", "core.hooksPath=" + os.devnull, "checkout", "-q", "--detach", head)
            for revision, direct in bases.items():
                print(f"Static preflight {revision}..{head}", flush=True)
                check_range(tree, revision, direct, args.ff)
            if not args.ci_range:
                check_tree(tree, bases)
        if git("rev-parse", "HEAD") != head or git("status", "--porcelain", "--untracked-files=normal"):
            raise ValueError("checkout changed during preflight")
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f"Preflight failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
