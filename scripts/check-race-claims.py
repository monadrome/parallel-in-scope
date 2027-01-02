#!/usr/bin/env python3
"""Verify registered race/ordering claims by reverse mutation, tests, or code proof.

The registry lives in `verification/race-claims/claims.json`. Each claim is one
of:

- `mutation`: apply one or more exact source replacements in a throwaway git
  worktree, run the cited tests, and expect a failure. A failure proves that the
  cited tests detect the reversed ordering; the raw Maven log is retained for
  audit.
- `existing-test`: run an existing deterministic interleaving test in a throwaway
  worktree at HEAD and record it as the proof. No source mutation.
- `code-proof`: a code-level interleaving or JMM argument is the proof; no test
  is run. Use this only when the argument is concrete and reviewable.
- `needs-jcstress`: no dynamic JMM harness exists. This is a statement about
  tooling, not a claim that the code reasoning is wrong.

The main worktree is never modified. Results are written incrementally to
`target/race-claims/results.json`; failure logs are written to
`target/race-claims/<claim-id>.log`.
"""

from __future__ import annotations

import argparse
import hashlib
import re
import json
import os
import signal
import shutil
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
CLAIMS = ROOT / "verification" / "race-claims" / "claims.json"
RESULTS_DIR = ROOT / "target" / "race-claims"
DEFAULT_TIMEOUT = 300
MAX_LOG_BYTES = 200_000

# Results that mean the harness itself failed, as opposed to a recorded test
# gap. `UNPROVEN` and `NEEDS_JCSTRESS` describe missing evidence and are
# reported without failing; the rest mean the run did not measure anything.
BROKEN_RESULTS = frozenset({"INVALID_MUTATION", "ERROR", "BROKEN", "TIMEOUT", "BUILD_FAILURE"})


def _group_exists(pid: int) -> bool:
    try:
        os.killpg(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def _kill_group(process: subprocess.Popen[str], grace: float = 1.0) -> None:
    def group_exists() -> bool:
        try:
            os.killpg(process.pid, 0)
        except ProcessLookupError:
            return False
        except PermissionError:
            return True
        return True

    if not group_exists():
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError):
        pass
    try:
        deadline = time.monotonic() + grace
        while time.monotonic() < deadline and group_exists():
            time.sleep(0.05)
    except subprocess.TimeoutExpired:
        pass
    if group_exists():
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except (ProcessLookupError, PermissionError):
            pass
    try:
        process.wait(timeout=grace)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


def run(command: list[str], cwd: Path, timeout: int = DEFAULT_TIMEOUT):
    process = subprocess.Popen(
        command,
        cwd=cwd,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        start_new_session=True,
    )
    deadline = time.monotonic() + timeout
    try:
        stdout, stderr = process.communicate(timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        _kill_group(process)
        try:
            stdout, stderr = process.communicate(timeout=1)
        except subprocess.TimeoutExpired as drained:
            stdout = drained.stdout or exc.output or ""
            stderr = drained.stderr or exc.stderr or ""
        raise subprocess.TimeoutExpired(command, timeout, output=stdout, stderr=stderr)
    if _group_exists(process.pid):
        _kill_group(process)
    return subprocess.CompletedProcess(command, process.returncode, stdout, stderr)


def run_tests(cwd: Path, tests: str, timeout: int, *, reuse_compiled: bool = False):
    # The library lives in the core module. Keep the dependency module in the
    # reactor, but allow it to skip a test selection that only names core tests.
    command = [
        "mvn",
        "-B",
        "-ntp",
        "-pl",
        "core",
        "-am",
        "-Dsurefire.failIfNoSpecifiedTests=false",
    ]
    if reuse_compiled:
        command.append("-Dmaven.compiler.useIncrementalCompilation=false")
    command.extend([f"-Dtest={tests}", "test"])
    try:
        return command, run(command, cwd, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        return command, exc


def run_baseline_compile(cwd: Path, timeout: int):
    command = ["mvn", "-B", "-ntp", "-pl", "core", "-am", "test-compile"]
    try:
        return command, run(command, cwd, timeout=timeout)
    except subprocess.TimeoutExpired as exc:
        return command, exc


def mutation_paths(claim: dict) -> list[Path]:
    seen: set[Path] = set()
    paths: list[Path] = []
    for mutation in claim.get("mutations", []):
        rel = Path(mutation.get("file", claim["file"]))
        if rel not in seen:
            seen.add(rel)
            paths.append(rel)
    return paths


def _remove_class_files(target_root: Path, rel_source: Path) -> None:
    package_dir = target_root / rel_source.parent
    if not package_dir.is_dir():
        return
    stem = rel_source.stem
    primary = package_dir / f"{stem}.class"
    if primary.exists():
        primary.unlink()
    for nested in package_dir.glob(f"{stem}$*.class"):
        nested.unlink()


def invalidate_compiled_outputs(worktree: Path, rel_paths: list[Path]) -> bool:
    """Remove compiled .class outputs for mutated sources so javac recompiles them.

    Returns True when test-classes were touched and must be restored afterwards.
    """
    main_prefix = Path("core/src/main/java")
    test_prefix = Path("core/src/test/java")
    classes_dir = worktree / "core" / "target" / "classes"
    test_classes_dir = worktree / "core" / "target" / "test-classes"
    touched_test_classes = False
    for rel in rel_paths:
        if rel.suffix == ".java" and rel.is_relative_to(main_prefix):
            _remove_class_files(classes_dir, rel.relative_to(main_prefix))
        elif rel.suffix == ".java" and rel.is_relative_to(test_prefix):
            _remove_class_files(test_classes_dir, rel.relative_to(test_prefix))
            touched_test_classes = True
        else:
            shutil.rmtree(classes_dir, ignore_errors=True)
            shutil.rmtree(test_classes_dir, ignore_errors=True)
            touched_test_classes = True
    return touched_test_classes


class PreparedWorktree:
    """Reusable throwaway worktree with a clean HEAD test-compile snapshot."""

    def __init__(self, worktree: Path, snapshot_dir: Path) -> None:
        self.worktree = worktree
        self.snapshot_dir = snapshot_dir
        self.classes_snapshot = snapshot_dir / "classes"
        self.test_classes_snapshot = snapshot_dir / "test-classes"

    def prepare(self, timeout: int):
        command, result = run_baseline_compile(self.worktree, timeout)
        if isinstance(result, subprocess.TimeoutExpired) or result.returncode != 0:
            return command, result
        classes_dir = self.worktree / "core" / "target" / "classes"
        test_classes_dir = self.worktree / "core" / "target" / "test-classes"
        if classes_dir.is_dir():
            shutil.copytree(classes_dir, self.classes_snapshot, copy_function=shutil.copy2)
        if test_classes_dir.is_dir():
            shutil.copytree(
                test_classes_dir, self.test_classes_snapshot, copy_function=shutil.copy2
            )
        return command, result

    def backup_files(self, rel_paths: list[Path]) -> list[tuple[Path, bytes, tuple[int, int]]]:
        backups: list[tuple[Path, bytes, tuple[int, int]]] = []
        for rel in rel_paths:
            path = self.worktree / rel
            stat = path.stat()
            backups.append((path, path.read_bytes(), (stat.st_atime_ns, stat.st_mtime_ns)))
        return backups

    def restore(
        self,
        backups: list[tuple[Path, bytes, tuple[int, int]]],
        *,
        restore_test_classes: bool = False,
    ) -> None:
        for path, content, times_ns in backups:
            path.write_bytes(content)
            os.utime(path, ns=times_ns)
        classes_dir = self.worktree / "core" / "target" / "classes"
        shutil.rmtree(classes_dir, ignore_errors=True)
        if self.classes_snapshot.is_dir():
            shutil.copytree(self.classes_snapshot, classes_dir, copy_function=shutil.copy2)
        if restore_test_classes:
            test_classes_dir = self.worktree / "core" / "target" / "test-classes"
            shutil.rmtree(test_classes_dir, ignore_errors=True)
            if self.test_classes_snapshot.is_dir():
                shutil.copytree(
                    self.test_classes_snapshot, test_classes_dir, copy_function=shutil.copy2
                )
        shutil.rmtree(self.worktree / "core" / "target" / "surefire-reports", ignore_errors=True)


def apply_mutations(worktree: Path, claim: dict) -> None:
    for mutation in claim.get("mutations", []):
        path = worktree / mutation.get("file", claim["file"])
        text = path.read_text(encoding="utf-8")
        find = mutation["find"]
        replace = mutation["replace"]
        count = text.count(find)
        if count != 1:
            raise ValueError(f"{claim['id']}: find occurs {count} times, expected exactly 1")
        path.write_text(text.replace(find, replace, 1), encoding="utf-8")


_TEST_FAILURE_SUMMARY = re.compile(r"Tests run: \d+, Failures: (\d+), Errors: (\d+)")


def tests_failed(output: str) -> bool:
    """True when a Surefire summary reports a nonzero failure or error count.

    Only an affirmative failing summary is evidence that a cited test ran and
    failed: a build-goal failure (enforcer, toolchain, dependency resolution)
    never prints one, a launcher failure prints nothing at all, and an earlier
    green summary cannot mask a later failed goal.
    """
    return any(
        int(match.group(1)) or int(match.group(2))
        for match in _TEST_FAILURE_SUMMARY.finditer(output)
    )


def classify_mutation(result) -> tuple[str, str]:
    if isinstance(result, subprocess.TimeoutExpired):
        return "PROVEN_TIMEOUT", "tests exceeded the timeout after the mutation; inspect the log"
    output = (result.stdout or "") + (result.stderr or "")
    if (
        "COMPILATION ERROR" in output
        or "Failed to execute goal org.apache.maven.plugins:maven-compiler-plugin" in output
    ):
        return "INVALID_MUTATION", "the mutation did not compile"
    if result.returncode != 0:
        if tests_failed(output):
            return "PROVEN", "the mutation caused a cited test to fail; inspect the log"
        return (
            "BUILD_FAILURE",
            "the Maven run failed without a cited test failure; environment or toolchain, not the mutation",
        )
    return "UNPROVEN", "tests passed with the mutation; no cited test detected the reordering"


def classify_existing(result) -> tuple[str, str]:
    if isinstance(result, subprocess.TimeoutExpired):
        return "TIMEOUT", "existing test timed out"
    if result.returncode == 0:
        return "PROVEN_BY_TEST", ""
    output = (result.stdout or "") + (result.stderr or "")
    if tests_failed(output):
        return "BROKEN", "existing test failed without a mutation"
    return (
        "BUILD_FAILURE",
        "the Maven run failed without a cited test failure; environment or toolchain, not the test",
    )


def save_log(claim_id: str, result) -> str:
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    path = RESULTS_DIR / f"{claim_id}.log"
    if isinstance(result, subprocess.TimeoutExpired):
        text = (result.stdout or "") + (result.stderr or "") + "\n[timeout]"
    else:
        text = (result.stdout or "") + (result.stderr or "")
    path.write_text(text[-MAX_LOG_BYTES:], encoding="utf-8")
    return str(path)


def git_head() -> str:
    try:
        return subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=ROOT, check=True, capture_output=True, text=True
        ).stdout.strip()
    except (OSError, subprocess.CalledProcessError):
        return ""


def registry_sha() -> str:
    return hashlib.sha256(CLAIMS.read_bytes()).hexdigest()[:16]


def utc_now() -> str:
    return datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def with_worktree(callback):
    worktree = Path(tempfile.mkdtemp(prefix="race-claim-"))
    try:
        added = run(["git", "worktree", "add", "--detach", str(worktree), "HEAD"], ROOT, timeout=60)
        if added.returncode != 0:
            raise RuntimeError(added.stderr.strip()[-400:])
        return callback(worktree)
    finally:
        run(["git", "worktree", "remove", "--force", str(worktree)], ROOT, timeout=60)
        shutil.rmtree(worktree, ignore_errors=True)


def run_claim(
    claim: dict, timeout: int, prepared: PreparedWorktree | None = None
) -> dict:
    method = claim["method"]
    if method == "code-proof":
        return {
            "id": claim["id"],
            "result": "PROVEN_BY_REASONING",
            "note": claim.get("proof") or claim.get("note", ""),
        }
    if method == "needs-jcstress":
        return {"id": claim["id"], "result": "NEEDS_JCSTRESS", "note": claim.get("note", "")}

    if method == "existing-test":
        try:
            def exercise(worktree: Path, *, reuse_compiled: bool) -> dict:
                command, result = run_tests(
                    worktree, claim["tests"], timeout, reuse_compiled=reuse_compiled
                )
                log = save_log(claim["id"], result)
                status, note = classify_existing(result)
                if status == "PROVEN_BY_TEST":
                    note = claim.get("note", "")
                return {
                    "id": claim["id"],
                    "result": status,
                    "note": note,
                    "test_command": " ".join(command),
                    "log": log,
                }

            if prepared is not None:
                try:
                    return exercise(prepared.worktree, reuse_compiled=True)
                finally:
                    shutil.rmtree(
                        prepared.worktree / "core" / "target" / "surefire-reports",
                        ignore_errors=True,
                    )
            return with_worktree(lambda wt: exercise(wt, reuse_compiled=False))
        except Exception as exc:  # noqa: BLE001 - reported as an error
            return {"id": claim["id"], "result": "ERROR", "note": str(exc)[-400:]}

    if method != "mutation":
        return {"id": claim["id"], "result": "ERROR", "note": f"unknown method {method}"}

    try:
        if prepared is not None:
            rel_paths = mutation_paths(claim)
            backups = prepared.backup_files(rel_paths)
            touched_test = False
            try:
                apply_mutations(prepared.worktree, claim)
                touched_test = invalidate_compiled_outputs(prepared.worktree, rel_paths)
                command, result = run_tests(
                    prepared.worktree, claim["tests"], timeout, reuse_compiled=True
                )
                log = save_log(claim["id"], result)
                status, note = classify_mutation(result)
                return {
                    "id": claim["id"],
                    "result": status,
                    "note": note,
                    "test_command": " ".join(command),
                    "log": log,
                }
            finally:
                prepared.restore(backups, restore_test_classes=touched_test)

        def exercise(worktree: Path) -> dict:
            apply_mutations(worktree, claim)
            command, result = run_tests(worktree, claim["tests"], timeout)
            log = save_log(claim["id"], result)
            status, note = classify_mutation(result)
            return {
                "id": claim["id"],
                "result": status,
                "note": note,
                "test_command": " ".join(command),
                "log": log,
            }

        return with_worktree(exercise)
    except ValueError as exc:
        return {"id": claim["id"], "result": "INVALID_MUTATION", "note": str(exc)}
    except Exception as exc:  # noqa: BLE001 - reported as an error
        return {"id": claim["id"], "result": "ERROR", "note": str(exc)[-400:]}


def record(results: list[dict], entry: dict) -> None:
    results[:] = [existing for existing in results if existing["id"] != entry["id"]]
    results.append(entry)
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    target = RESULTS_DIR / "results.json"
    temporary = target.with_suffix(".json.tmp")
    temporary.write_text(json.dumps(results, indent=2) + "\n", encoding="utf-8")
    os.replace(temporary, target)
    print(f"{entry['result']:20s} {entry['id']:45s} {entry['note']}", flush=True)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--id", action="append", help="run only the named claim; repeatable")
    parser.add_argument("--timeout", type=int, default=DEFAULT_TIMEOUT, help="per-claim Maven timeout")
    parser.add_argument("--fresh", action="store_true", help="discard previous results before running")
    args = parser.parse_args(argv)

    data = json.loads(CLAIMS.read_text(encoding="utf-8"))
    claims = [claim for claim in data["claims"] if not args.id or claim["id"] in args.id]
    if not claims:
        print("no matching claims", file=sys.stderr)
        return 1

    provenance = {
        "source_head": git_head(),
        "registry_sha": registry_sha(),
        "timestamp": utc_now(),
    }
    results_path = RESULTS_DIR / "results.json"
    results: list[dict] = []
    if not args.fresh and results_path.exists():
        try:
            results = json.loads(results_path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError):
            results = []
    ran: list[dict] = []

    def run_all(prepared: PreparedWorktree | None) -> int:
        for claim in claims:
            entry = run_claim(claim, args.timeout, prepared=prepared)
            entry.update(provenance)
            record(results, entry)
            ran.append(entry)
        return 0

    needs_worktree = any(claim["method"] in {"mutation", "existing-test"} for claim in claims)
    if needs_worktree:
        def execute_in_worktree(worktree: Path) -> int:
            with tempfile.TemporaryDirectory(prefix="race-claim-classes-") as snapshot_root:
                prepared = PreparedWorktree(worktree, Path(snapshot_root))
                _, compile_result = prepared.prepare(args.timeout)
                if (
                    isinstance(compile_result, subprocess.TimeoutExpired)
                    or compile_result.returncode != 0
                ):
                    log = save_log("_baseline-compile", compile_result)
                    print(
                        f"baseline test-compile failed; see {log}",
                        file=sys.stderr,
                    )
                    return 1
                return run_all(prepared)

        baseline_rc = with_worktree(execute_in_worktree)
        if baseline_rc != 0:
            return baseline_rc
    else:
        run_all(None)

    print("\nSummary")
    for entry in results:
        print(f"  {entry['result']:20s} {entry['id']}")
    return exit_code(ran)


def exit_code(entries: list[dict]) -> int:
    broken = [entry["id"] for entry in entries if entry["result"] in BROKEN_RESULTS]
    if broken:
        print(f"harness broken for: {', '.join(broken)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
