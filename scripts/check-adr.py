#!/usr/bin/env python3
"""Check ADR metadata fields and required sections."""

from datetime import date as calendar_date
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from proposal_md import unfenced_lines  # noqa: E402

ADR_ROOT = ROOT / "adr"

STATUSES = {"Proposed", "Accepted", "Deprecated", "Superseded"}
STABILITIES = {"stable", "beta"}
CATEGORIES = {"core", "non-core"}
REQUIRED_FIELDS = ("Status", "Date", "Decision scope", "Stability", "Category", "Supersedes")
REQUIRED_SECTIONS = ("Context", "Decision", "Alternatives Considered", "Consequences")
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
FIELD_RE = re.compile(r"^- ([A-Za-z][A-Za-z ]*?):\s*(\S.*)$")
SECTION_RE = re.compile(r"^## (.+?)\s*$")
HEADER_LINES = 40


def check_document(path: Path) -> list[str]:
    errors = []
    if not re.fullmatch(r"[0-9]{4}-[a-z0-9]+(?:-[a-z0-9]+)*\.md", path.name):
        errors.append(f"adr/{path.name}: invalid ADR filename")
    lines = list(unfenced_lines(path.read_text(encoding="utf-8")))
    fields = {}
    for number, line in lines:
        if number > HEADER_LINES:
            break
        if line.startswith(">") or line.startswith("## "):
            break
        match = FIELD_RE.match(line)
        if match:
            if match.group(1) in fields:
                errors.append(f"adr/{path.name}: duplicate {match.group(1)}")
            fields.setdefault(match.group(1), match.group(2).strip())
    for field in REQUIRED_FIELDS:
        if field not in fields:
            errors.append(f"adr/{path.name}: missing metadata field: {field}")
    status = fields.get("Status")
    if status is not None and status not in STATUSES:
        errors.append(f"adr/{path.name}: invalid Status: {status}")
    date = fields.get("Date")
    if date is not None and not DATE_RE.match(date):
        errors.append(f"adr/{path.name}: Date is not YYYY-MM-DD: {date}")
    elif date:
        try:
            calendar_date.fromisoformat(date)
        except ValueError:
            errors.append(f"adr/{path.name}: invalid date: {date}")
    if "Partially superseded by" in fields and status != "Accepted":
        errors.append(f"adr/{path.name}: a partially superseded ADR must be Accepted")
    stability = fields.get("Stability")
    if stability is not None and stability not in STABILITIES:
        errors.append(f"adr/{path.name}: invalid Stability: {stability}")
    category = fields.get("Category")
    if category is not None and category not in CATEGORIES:
        errors.append(f"adr/{path.name}: invalid Category: {category}")
    sections = {}
    current = None
    for _, line in lines:
        if match := SECTION_RE.match(line):
            current = match.group(1)
            if current in REQUIRED_SECTIONS and current in sections:
                errors.append(f"adr/{path.name}: duplicate section: {current}")
            sections[current] = False
        elif current and line.strip() and not line.lstrip().startswith("#"):
            sections[current] = True
    for section in REQUIRED_SECTIONS:
        if section not in sections:
            errors.append(f"adr/{path.name}: missing required section: {section}")
        elif not sections[section]:
            errors.append(f"adr/{path.name}: empty section: {section}")
    return errors


def successor_errors(records):
    """Every relationship between active ADRs has two visible header links."""
    headers = {name: "\n".join(line for _, line in unfenced_lines(text)).split("\n## ", 1)[0]
               for name, text in records.items()}

    def links(field):
        entries = set()
        for name, header in headers.items():
            for line in re.findall(r"(?m)^- " + field + r": (.*(?:\n  .*)*)", header):
                line = re.sub(r"(?<!`)(`+)(?!`).*?\1(?!`)", " ", line, flags=re.S)
                for target in re.findall(r"\]\((?:\./)?([0-9]{4}-[^)#]+\.md)(?:#[^)]*)?\)", line):
                    entries.add((name, target))
        return entries

    forward = links("Supersedes")
    backward = links("(?:Partially superseded by|Superseded by)")
    for name, target in sorted(forward):
        if target >= name or target not in records:
            yield f"adr/{name}: invalid superseded record {target}"
        elif (target, name) not in backward:
            yield f"adr/{target}: missing reverse successor link to {name}"
    for target, name in sorted(backward):
        if (name, target) not in forward:
            yield f"adr/{name}: missing forward Supersedes link to {target}"


def main() -> int:
    errors = []
    records = {}
    if ADR_ROOT.is_dir():
        for document in sorted(ADR_ROOT.glob("*.md")):
            if document.name != "AGENTS.md":
                errors.extend(check_document(document))
                records[document.name] = document.read_text(encoding="utf-8")
        errors.extend(successor_errors(records))
    if errors:
        print("ADR conformance failed:", file=sys.stderr)
        print("\n".join(f"- {error}" for error in errors), file=sys.stderr)
        return 1
    print("ADR conformance: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
