#!/usr/bin/env python3
"""Find Java production declarations reachable only from tests or missing a source path."""

import argparse
import io
from pathlib import Path
import subprocess
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
MODULES = ("core", "demo", "integrations", "verification/benchmarks")


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT)


def dependencies(module, work):
    cp = work / module / "classpath"
    cp.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["mvn", "-B", "-ntp", "-q", "-f", module + "/pom.xml",
                    "dependency:build-classpath", f"-Dmdep.outputFile={cp}"], cwd=ROOT, check=True)
    return cp


def extract(module, base, work):
    source = module + "/src/main/java"
    if not git("ls-tree", base, "--", source):
        return None
    with tarfile.open(fileobj=io.BytesIO(git("archive", base, source))) as archive:
        archive.extractall(work, filter="data")
    return work / module


def report(modules, base, work):
    # Rebuild the old API from sources without executing build logic from the base.
    prior_core = extract("core", base, work) if base else None
    classes = work / "prior-core"
    if prior_core and any(module != "core" for module in modules):
        cp = dependencies("core", work)
        subprocess.run(["javac", "-proc:none", "--release", "8", "-Xlint:-options",
                        "-classpath", cp.read_text(encoding="utf-8").strip(), "-d", classes,
                        *sorted((prior_core / "src/main/java").rglob("*.java"))], check=True)
    for module in modules:
        cp = work / module / "classpath"
        if not cp.exists():
            cp = dependencies(module, work)
        command = ["java", "scripts/ReportOrphans.java", module, str(cp)]
        if base:
            previous = prior_core if module == "core" else extract(module, base, work)
            if previous:
                command.append(str(previous))
                if module != "core" and classes.exists():
                    command.append(str(classes))
            else:
                print(f"{module} has no baseline sources. Showing inventory only.", flush=True)
        subprocess.run(command, cwd=ROOT, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="limit results to new candidates since this Git revision")
    parser.add_argument("--module", choices=MODULES, help="limit the report to one module")
    args = parser.parse_args()
    base = None
    if args.base:
        base = git("rev-parse", "--verify", "--end-of-options", args.base + "^{commit}").decode().strip()
    with tempfile.TemporaryDirectory() as work:
        report([args.module] if args.module else MODULES, base, Path(work))


if __name__ == "__main__":
    main()
