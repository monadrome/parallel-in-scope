#!/usr/bin/env python3
"""Check design routes, proposal identity, and landed-proposal removal."""

from pathlib import Path, PurePosixPath
import re
import sys
from urllib.parse import unquote, urlparse

ROOT = Path(__file__).resolve().parents[1]
ROUTE_DOC = ROOT / "design" / "AGENTS.md"
LINK_RE = re.compile(r"\[([^\]]*)\]\(([^)\s]+)(?:\s+['\"][^)]*['\"])?\)")
BACK_REFERENCE_RE = re.compile(r"\bproposal:(P[0-9]{4})(?![a-zA-Z0-9])")
INLINE_CODE_RE = re.compile(r"(`+)(?!`).*?(?<!`)\1(?!`)")

sys.path.insert(0, str(Path(__file__).resolve().parent))
from proposal_md import NAME_RE, SUMMARY_RE, tracked_top_level_design_documents, unfenced_lines  # noqa: E402
INVARIANT_RE = re.compile(r' {0,3}#{1,6}[ \t]+.+<a id="([a-z0-9-]+)" data-invariant></a> *')
BETA_TAG = "[beta]"
BETA_MARKER_RE = re.compile(r"^>\s*Stability:\s*beta\b", re.MULTILINE)


def route_targets(text: str) -> dict[PurePosixPath, str]:
    """Map of link targets (relative to design/) to their raw form."""
    targets = {}
    for raw_target in LINK_RE.findall(text):
        raw = unquote(raw_target[1])
        parsed = urlparse(raw)
        if parsed.scheme or parsed.netloc or raw.startswith("#"):
            continue
        targets[PurePosixPath(parsed.path)] = raw
    return targets


def route_tables(text: str, errors: list[str]) -> dict[str, dict[PurePosixPath, str]]:
    tables = {"Live contracts": {}, "In-flight proposals": {}}
    section = None
    for _, line in unfenced_lines(text):
        if line.startswith("## "):
            section = line[3:].strip()
        elif section in tables and line.startswith("|"):
            document_column = INLINE_CODE_RE.sub("", line.split("|", 2)[1])
            targets = route_targets(document_column)
            if section == "In-flight proposals" and targets:
                if len(LINK_RE.findall(document_column)) != 1:
                    errors.append("design/AGENTS.md: expected one proposal link per row")
                if not line.split("|", 2)[-1].strip(" |\t"):
                    errors.append("design/AGENTS.md: empty summary for proposal")
                for target in targets.keys() & tables[section].keys():
                    errors.append(f"design/AGENTS.md: duplicate route for {target}")
            tables[section].update(targets)
    return tables


def tracked_live_documents() -> list[str]:
    return [name for name in tracked_top_level_design_documents(ROOT) if name != "AGENTS.md"]


def check_routes(documents: set[PurePosixPath], targets: dict[PurePosixPath, str],
                 proposal_section: bool) -> list[str]:
    errors = []
    for document in sorted(documents - targets.keys()):
        errors.append(f"design/{document}: document missing from the route table")
    for target, raw in sorted(targets.items()):
        targets_proposal = target.parts[:1] == ("proposal",)
        if targets_proposal != proposal_section:
            errors.append(f"design/AGENTS.md: target in the wrong route section: {raw}")
    return errors


def beta_routed_documents(text: str) -> set[PurePosixPath]:
    """Live-contract documents whose route-table row is tagged [beta]."""
    documents = set()
    section = None
    for _, line in unfenced_lines(text):
        if line.startswith("## "):
            section = line[3:].strip()
        elif section == "Live contracts" and line.startswith("|") and BETA_TAG in line:
            document_column = INLINE_CODE_RE.sub("", line.split("|", 2)[1])
            documents.update(route_targets(document_column))
    return documents


def check_beta_markers(text: str, documents: set[PurePosixPath]) -> list[str]:
    errors = []
    tagged = beta_routed_documents(text)
    for document in sorted(documents):
        path = ROUTE_DOC.parent / document
        if not path.is_file():
            continue
        has_marker = BETA_MARKER_RE.search(path.read_text(encoding="utf-8")) is not None
        if document in tagged and not has_marker:
            errors.append(
                f"design/{document}: route row is tagged {BETA_TAG} "
                "but the document has no beta stability marker"
            )
        if has_marker and document not in tagged:
            errors.append(
                f"design/{document}: beta stability marker without a {BETA_TAG} route tag"
            )
    return errors


def invariant_definitions(documents: set[PurePosixPath], errors: list[str]) -> set[str]:
    definitions = {}
    for document in sorted(documents):
        path = ROUTE_DOC.parent / document
        if not path.is_file():
            continue
        for number, line in unfenced_lines(path.read_text(encoding="utf-8")):
            match = INVARIANT_RE.fullmatch(INLINE_CODE_RE.sub("", line))
            if not match:
                continue
            key = match[1]
            if key in definitions:
                errors.append(f"design/{document}:{number}: duplicate invariant: {key} (also in {definitions[key]})")
            definitions[key] = f"{document}#{key}"
    return set(definitions.values())


def invariant_routes(text: str, errors: list[str]) -> set[str]:
    decisions = set()
    registered = set()
    in_owners = False
    for number, line in unfenced_lines(text):
        line = re.sub(r"^ {1,3}", "", line).rstrip()
        if line.startswith("#"):
            in_owners = line.partition(" <a ")[0].strip() == "### Invariant owners"
        if not in_owners or not line.startswith("|") or line in ("| Decision | Owner |", "|---|---|"):
            continue
        source = f"design/AGENTS.md:{number}"
        cells = [cell.strip() for cell in line.removeprefix("|").removesuffix("|").split("|")]
        link = LINK_RE.fullmatch(cells[1]) if len(cells) == 2 else None
        if not cells[0] or not link:
            errors.append(f"{source}: expected one invariant owner for a named decision")
            continue
        decision, target = cells[0], link[2]
        if decision in decisions:
            errors.append(f"{source}: duplicate decision: {decision}")
        decisions.add(decision)
        if target in registered:
            errors.append(f"{source}: duplicate owner row: {target}")
        registered.add(target)
    return registered


def check_invariant_owners(text: str, documents: set[PurePosixPath]) -> list[str]:
    """Match the decision index to the sections declaring shared invariants."""
    errors = []
    declared = invariant_definitions(documents, errors)
    registered = invariant_routes(text, errors)
    errors.extend(f"design/AGENTS.md: unregistered invariant: {key}" for key in sorted(declared - registered))
    errors.extend(f"design/AGENTS.md: not an invariant owner: {key}" for key in sorted(registered - declared))
    return errors


def check_adr_ids() -> list[str]:
    adr_root = ROOT / "adr"
    if not adr_root.is_dir():
        return []
    seen: dict[str, Path] = {}
    errors = []
    for document in sorted(adr_root.glob("[0-9][0-9][0-9][0-9]-*.md")):
        adr_id = document.name[:4]
        previous = seen.get(adr_id)
        if previous is not None:
            errors.append(
                f"adr/{document.name}: duplicate ADR id {adr_id}; "
                f"already used by adr/{previous.name}"
            )
        else:
            seen[adr_id] = document
    return errors


def main() -> int:
    text = ROUTE_DOC.read_text(encoding="utf-8")
    targets = route_targets(text)
    errors = []
    tables = route_tables(text, errors)
    live_documents = {PurePosixPath(name) for name in tracked_live_documents()}
    proposal_documents = {
        PurePosixPath("proposal") / path.relative_to(ROOT / "design" / "proposal").as_posix()
        for path in (ROOT / "design" / "proposal").rglob("*.md")
    }
    errors.extend(check_adr_ids())
    for target, raw in sorted(targets.items()):
        if not (ROUTE_DOC.parent / Path(*target.parts)).exists():
            errors.append(f"design/AGENTS.md: missing target: {raw}")
    for section, documents in (("Live contracts", live_documents), ("In-flight proposals", proposal_documents)):
        errors.extend(check_routes(documents, tables[section], section == "In-flight proposals"))
    proposals_by_id = {}
    for document in sorted(proposal_documents):
        match = NAME_RE.match(document.name) if len(document.parts) == 2 else None
        if not match:
            errors.append(f"design/{document}: invalid proposal filename")
        else:
            proposal_id = f"P{match[1]}"
            if proposal_id in proposals_by_id:
                errors.append(f"design/{document}: duplicate proposal id: {proposal_id}")
            proposals_by_id[proposal_id] = document
        content = (ROUTE_DOC.parent / document).read_text(encoding="utf-8")
        summary = SUMMARY_RE.search("\n".join(line for _, line in unfenced_lines(content)))
        if not summary or not summary[1].strip():
            errors.append(f"design/{document}: missing or empty abstract")
    live_documents.update(
        target for target in tables["Live contracts"]
        if len(target.parts) == 1 and target.suffix == ".md" and target.name != "AGENTS.md"
    )
    errors.extend(check_beta_markers(text, live_documents))
    errors.extend(check_invariant_owners(text, live_documents))
    for document in sorted(live_documents):
        path = ROUTE_DOC.parent / document
        if not path.is_file():
            continue
        for proposal_id in sorted(set(BACK_REFERENCE_RE.findall(path.read_text(encoding="utf-8")))):
            if proposal_id in proposals_by_id:
                errors.append(
                    f"design/{document}: landed proposal {proposal_id} still exists: "
                    f"design/{proposals_by_id[proposal_id]}"
                )
    if errors:
        print("Design route table drift detected:", file=sys.stderr)
        print("\n".join(f"- {error}" for error in errors), file=sys.stderr)
        return 1
    print("Design route table: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
