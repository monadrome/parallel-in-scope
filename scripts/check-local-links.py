#!/usr/bin/env python3
"""Check that relative Markdown links point to files or directories in the repo.

A link with a fragment into a Markdown file must also name an anchor in that file, as
GitHub or MkDocs resolves it: a heading slug, an HTML `id`/`name`, or (MkDocs only) an
attr_list `{#id}`, which replaces that heading's MkDocs slug. Anchors are the union of
both renderers, so a fragment that only one of them resolves still passes.
Emphasis is approximated: rare forms such as a delimiter beside a code span may slug
differently than GitHub.
An attr_list `{#id}` counts only at the end of a heading; MkDocs also accepts one before
trailing inline markup, which this gate reports as missing (it fails closed).
"""

from __future__ import annotations

import html
import re
import posixpath
import unicodedata
from functools import lru_cache
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import unquote, urlparse

ROOT = Path(__file__).resolve().parents[1]
SCAN_ROOTS = (
    ROOT / "AGENTS.md",
    ROOT / "core" / "AGENTS.md",
    ROOT / ".agents" / "skills" / "project-delivery",
    ROOT / "README.md",
    ROOT / "README.zh-CN.md",
    ROOT / "CHANGELOG.md",
    ROOT / "docs",
    ROOT / "demo",
    ROOT / "integrations",
    ROOT / "design",
    ROOT / "adr",
    ROOT / "refactoring-review",
)
LINK_RE = re.compile(r"!?\[[^\]]*\]\(([^)\s]+)(?:\s+['\"][^)]*['\"])?\)")


FENCE_RE = re.compile(r"^ {0,3}(`{3,}|~{3,})")
HEADING_RE = re.compile(r"^ {0,3}#{1,6}[ \t]+(.*?)[ \t#]*$")
ATTR_ID_RE = re.compile(r"\s*\{[^{}]*#([^\s{}]+)[^{}]*\}\s*$")
HTML_ID_RE = re.compile(r"<[a-zA-Z][^>]*\s(?:id|name)=[\"']([^\"']+)[\"']")


CODE_SPAN_RE = re.compile(r"(`+)(.+?)\1")
UNTERMINATED_NUMERIC_RE = re.compile(r"&(#[0-9]+|#[xX][0-9a-fA-F]+)(?![0-9a-fA-F;])")
ENTITY_RE = re.compile(r"&(?:#[0-9]+|#[xX][0-9a-fA-F]+|[A-Za-z][A-Za-z0-9]*);")


def without_code_spans(text: str) -> str:
    return CODE_SPAN_RE.sub("", text)


def plain_heading(text: str, lenient_entities: bool = False) -> str:
    """Return a heading's rendered text: code spans verbatim, markup and tags dropped.

    GitHub decodes only terminated entities; MkDocs (Python-Markdown) also terminates a
    numeric reference such as `&#169`, so the MkDocs slug passes `lenient_entities`.
    """
    spans: list[str] = []

    def hold(match: re.Match[str]) -> str:
        spans.append(match.group(2))
        return f"\0{len(spans) - 1}\0"

    text = CODE_SPAN_RE.sub(hold, text)
    text = re.sub(r"!?\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"</?[A-Za-z][^<>\0]*>", "", text)
    previous = None
    while previous != text:
        previous = text
        text = re.sub(r"(?<!\w)([*_~]+)(\S(?:.*?\S)?)\1(?!\w)", r"\2", text)
    if lenient_entities:
        text = UNTERMINATED_NUMERIC_RE.sub(r"&\1;", text)
    text = ENTITY_RE.sub(lambda match: html.unescape(match.group(0)), text)
    return re.sub(r"\0(\d+)\0", lambda match: spans[int(match.group(1))], text).strip()


def github_slug(text: str) -> str:
    return re.sub(r"[^\w\- ]", "", plain_heading(text).lower()).replace(" ", "-")


def mkdocs_slug(text: str) -> str:
    value = unicodedata.normalize("NFKD", plain_heading(text, True)).encode("ascii", "ignore").decode()
    return re.sub(r"[-\s]+", "-", re.sub(r"[^\w\s-]", "", value).strip().lower())


def mkdocs_unique(slug: str, used: set[str]) -> str:
    """Number a slug as Python-Markdown's toc does: `x`, `x_1`, `x_2`; an empty slug starts at `_1`."""
    while slug in used or not slug:
        numbered = re.match(r"^(.*)_([0-9]+)$", slug)
        slug = f"{numbered.group(1)}_{int(numbered.group(2)) + 1}" if numbered else f"{slug}_1"
    used.add(slug)
    return slug


@lru_cache(maxsize=None)
def anchors(path: Path) -> frozenset[str]:
    """Return the fragments GitHub or MkDocs resolve in a Markdown file."""
    found: set[str] = set()
    github_seen: dict[str, int] = {}
    mkdocs_used: set[str] = set()
    fence = None
    for line in path.read_text(encoding="utf-8").splitlines():
        marker = FENCE_RE.match(line)
        if marker:
            token = marker.group(1)
            if fence is None:
                fence = token[0] * len(token)
            elif token.startswith(fence):
                fence = None
            continue
        if fence is not None:
            continue
        found.update(HTML_ID_RE.findall(without_code_spans(line)))
        heading = HEADING_RE.match(line)
        if heading:
            found.update(heading_ids(heading.group(1), github_seen, mkdocs_used))
    return frozenset(found)


def heading_ids(text: str, github_seen: dict[str, int], mkdocs_used: set[str]) -> set[str]:
    """Return the ids GitHub and MkDocs give one heading, numbering repeats per renderer."""
    slug = github_slug(text)
    count = github_seen.get(slug, 0)
    github_seen[slug] = count + 1
    ids = {slug if count == 0 else f"{slug}-{count}"}
    explicit = ATTR_ID_RE.findall(without_code_spans(text))
    if explicit:
        mkdocs_used.update(explicit)
        return ids | set(explicit)
    return ids | {mkdocs_unique(mkdocs_slug(text), mkdocs_used)}


def missing_anchor(path: Path, fragment: str) -> bool:
    """Return whether `fragment` names no anchor in the Markdown page(s) `path` reaches.

    A directory route reaches both its `index.md` (MkDocs) and `README.md` (GitHub).
    """
    if not fragment:
        return False
    pages = [path / name for name in ("index.md", "README.md")] if path.is_dir() else [path]
    pages = [page for page in pages if page.suffix == ".md" and page.is_file()]
    return bool(pages) and all(fragment not in anchors(page) for page in pages)


def markdown_files(path: Path):
    if path.is_file():
        yield path
    elif path.is_dir():
        yield from path.rglob("*.md")


def resolve_target(source: Path, path: Path, raw_path: str) -> Path | None:
    """Return the file a link reaches, or None; English pages may reach Chinese-only pages."""
    if path.exists():
        return path

    # English pages may link to a Chinese-only page by its generated site route.
    try:
        source_path = source.relative_to(ROOT / "docs" / "en").with_suffix("")
    except ValueError:
        return None

    # English is the default locale, so its generated pages live at the site root.
    page_route = source_path.parent if source.stem == "index" else source_path
    site_path = PurePosixPath(posixpath.normpath(str(page_route / raw_path)))
    if site_path.parts[:1] == ("zh",):
        site_path = PurePosixPath(*site_path.parts[1:])
    localized_path = ROOT / "docs" / "zh" / Path(*site_path.parts)
    for candidate in (localized_path.with_suffix(".md"), localized_path / "index.md"):
        if candidate.exists():
            return candidate
    return None


ARCHIVE_ROOT = ROOT / "design" / "archive"


def main() -> int:
    errors: list[str] = []
    for scan_root in SCAN_ROOTS:
        for source in markdown_files(scan_root):
            if source.is_relative_to(ARCHIVE_ROOT):
                continue
            for raw_target in LINK_RE.findall(source.read_text(encoding="utf-8")):
                target = unquote(raw_target)
                parsed = urlparse(target)
                if parsed.scheme or parsed.netloc:
                    continue
                if target.startswith("#"):
                    if missing_anchor(source, parsed.fragment):
                        errors.append(f"{source.relative_to(ROOT)}: missing anchor: {raw_target}")
                    continue
                path = (source.parent / parsed.path).resolve()
                try:
                    path.relative_to(ROOT)
                except ValueError:
                    errors.append(f"{source.relative_to(ROOT)}: link escapes repository: {raw_target}")
                    continue
                if path.is_relative_to(ARCHIVE_ROOT):
                    errors.append(
                        f"{source.relative_to(ROOT)}: live document links into the design"
                        f" archive: {raw_target}")
                    continue
                resolved = resolve_target(source, path, parsed.path)
                if resolved is None:
                    errors.append(f"{source.relative_to(ROOT)}: missing target: {raw_target}")
                elif missing_anchor(resolved, parsed.fragment):
                    errors.append(f"{source.relative_to(ROOT)}: missing anchor: {raw_target}")

    if errors:
        print("Local documentation links failed:")
        print("\n".join(f"- {error}" for error in errors))
        return 1
    print("Local documentation links: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
