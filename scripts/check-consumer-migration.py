#!/usr/bin/env python3
"""Check migration from 0.6.0 to the installed development build.

Use the build JDK and install the current checkout first. Maven can fetch the
release, but resolves the development version offline to test the local install.
"""

import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
SOURCES = ROOT / "verification/consumer-migration"
RELEASE = "0.6.0"


def classpath(version):
    """Resolve transitive dependencies through the existing Maven consumer."""
    with tempfile.TemporaryDirectory(prefix="migration-cp-") as directory:
        path = Path(directory) / "classpath"
        command = ["mvn", "-q", "-B", "-ntp", "-f", "verification/maven-central-consumer/pom.xml",
                   f"-Dparallel-in-scope.version={version}", "dependency:build-classpath",
                   "-DincludeScope=runtime", f"-Dmdep.outputFile={path}"]
        if version != RELEASE:
            command.append("--offline")
        subprocess.run(command, cwd=ROOT, check=True, timeout=180)
        return path.read_text().strip()


def check_breaks(result):
    # Like check-adopt-compile-contract.py, use javac diagnostic keys, independent of locale.
    missing = re.findall(
        r"^Before\.java:\d+:\d+: compiler\.err\.cant\.resolve[.\w]*: kindname\.(?:class|method), (\w+),",
        result.stderr, re.MULTILINE)
    expected = {"ExecutorWaitReport", "executorWaitReport", "failure", "map",
                "SubmissionAwareBlockingQueue", "rejectEnqueue"}
    # Both the boolean setter and the getter must be gone on each option type.
    if (result.returncode != 1 or set(missing) != expected or missing.count("rejectEnqueue") != 4
            or missing.count("map") != 1 or len(missing) != result.stderr.count("compiler.err.")):
        raise SystemExit(f"Expected only unresolved migration symbols {sorted(expected)}, got:\n{result.stderr}")


def check(sample, version, jars, *, incompatible=False):
    label = f"{sample}.java against {version}"
    with tempfile.TemporaryDirectory(prefix="consumer-migration-") as out:
        command = ["javac", "--release", "8", "-Xlint:-options", "-proc:none",
                   "-XDrawDiagnostics", "-classpath", jars, "-d", out,
                   SOURCES / "Admission.java", SOURCES / f"{sample}.java"]
        result = subprocess.run(command, cwd=out, capture_output=True, text=True, timeout=30)
        if incompatible:
            check_breaks(result)
            print(f"PASS: {label} failed to compile on the removed report, failure, queue and batch APIs")
            return
        if result.returncode:
            raise SystemExit(f"Could not compile {label}:\n{result.stderr}")
        result = subprocess.run(["java", "-classpath", out + os.pathsep + jars, f"verification.{sample}"],
                                cwd=out, capture_output=True, text=True, timeout=20)
        if result.returncode:
            raise SystemExit(f"Failed {label}:\n{result.stdout}{result.stderr}")
        print(f"PASS: {label} verified nested rejection, throwable and executor report")


def main():
    argparse.ArgumentParser(description=__doc__).parse_args()
    development = ET.parse(ROOT / "core/pom.xml").findtext("{*}version")
    before = classpath(RELEASE)
    after = classpath(development)
    check("Before", RELEASE, before)
    check("Before", development, after, incompatible=True)
    check("After", development, after)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ET.ParseError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
