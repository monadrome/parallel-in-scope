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


def report(module, base, work):
    cp = work / "classpath"
    subprocess.run(["mvn", "-B", "-ntp", "-q", "-f", module + "/pom.xml",
                    "dependency:build-classpath", f"-Dmdep.outputFile={cp}"], cwd=ROOT, check=True)
    command = ["java", "scripts/ReportOrphans.java", module, str(cp)]
    if base:
        source = module + "/src/main/java"
        if git("ls-tree", base, "--", source):
            with tarfile.open(fileobj=io.BytesIO(git("archive", base, source))) as archive:
                archive.extractall(work, filter="data")
            command.append(str(work / module))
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
    for module in [args.module] if args.module else MODULES:
        with tempfile.TemporaryDirectory() as work:
            report(module, base, Path(work))


if __name__ == "__main__":
    main()
