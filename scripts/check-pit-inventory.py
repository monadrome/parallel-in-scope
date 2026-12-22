#!/usr/bin/env python3
"""Check the A–E PIT selectors against a clean core compilation."""

from fnmatch import fnmatchcase
from pathlib import Path
import re
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
PACKAGE = "io.github.monadrome.parallelinscope"
CLASSES = ROOT / "core/target/classes" / PACKAGE.replace(".", "/")


def batch_patterns():
    """Use the runner's actual expansion, including literal dollar signs."""
    rows = subprocess.check_output([ROOT / "scripts/run-pit-core.sh", "--list-batches"], text=True)
    batches = {}
    for line in rows.splitlines():
        batch, patterns = line.split()
        if batch in batches:
            raise ValueError(f"Duplicate PIT batch {batch}")
        batches[batch] = patterns.split(",")
    if set(batches) != set("ABCDE"):
        raise ValueError(f"Expected PIT batches A–E, got {sorted(batches)}")
    return batches


def inventory_errors(classes, batches):
    owners = {name: set() for name in classes}
    for batch, patterns in batches.items():
        for pattern in patterns:
            # PIT supports more syntax. Only exact names and trailing stars
            # have the same meaning here and in the runner's current selectors.
            if not re.fullmatch(re.escape(PACKAGE) + r"\.[\w$]+\*?", pattern):
                yield f"Batch {batch} has an unsupported selector {pattern!r}"
                continue
            matches = [name for name in classes if fnmatchcase(name, pattern)]
            if not matches:
                yield f"Batch {batch} selector {pattern} matches no compiled class"
            for name in matches:
                owners[name].add(batch)
    for name, assigned in sorted(owners.items()):
        if not assigned:
            yield f"{name} has no PIT batch"
        elif len(assigned) > 1:
            yield f"{name} belongs to multiple PIT batches {', '.join(sorted(assigned))}"


def main():
    classes = {
        f"{PACKAGE}.{p.stem}" for p in CLASSES.glob("*.class")
        if p.is_file() and p.name != "package-info.class"
    }
    if not classes:
        sys.exit("No compiled core classes found. Run mvn -pl core -am clean compile first.")
    errors = list(inventory_errors(classes, batch_patterns()))
    if errors:
        sys.exit("\n".join(errors))
    print(f"PIT inventory OK. Each of {len(classes)} compiled core classes belongs to one batch.")


if __name__ == "__main__":
    main()
