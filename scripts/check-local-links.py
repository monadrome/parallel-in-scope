#!/usr/bin/env python3
"""Check that relative Markdown links point to files or directories in the repo.

A link with a fragment into a Markdown file must also name an anchor in that file: a
heading slug (GitHub or MkDocs style), an attr_list `{#id}`, or an HTML `id`/`name`.
"""

from __future__ import annotations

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
ATTR_ID_RE = re.compile(r"\{[^}]*#([^\s}]+)[^}]*\}")
HTML_ID_RE = re.compile(r"<[a-zA-Z][^>]*\s(?:id|name)=[\"']([^\"']+)[\"']")


def plain_heading(text: str) -> str:
    text = re.sub(r"!?\[([^\]]*)\]\([^)]*\)", r"\1", text)
    return re.sub(r"[`*_~]|<[^>]+>", "", text).strip()


def github_slug(text: str) -> str:
    return re.sub(r"[^\w\- ]", "", plain_heading(text).lower()).replace(" ", "-")


def mkdocs_slug(text: str) -> str:
    value = unicodedata.normalize("NFKD", plain_heading(text)).encode("ascii", "ignore").decode()
    return re.sub(r"[-\s]+", "-", re.sub(r"[^\w\s-]", "", value).strip().lower())


@lru_cache(maxsize=None)
def anchors(path: Path) -> frozenset[str]:
    found: set[str] = set()
    seen: dict[str, int] = {}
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
        found.update(HTML_ID_RE.findall(line))
        heading = HEADING_RE.match(line)
        if heading:
            found.update(heading_ids(heading.group(1), seen))
    return frozenset(found)


def heading_ids(text: str, seen: dict[str, int]) -> set[str]:
    """Return a heading's explicit ids and slugs, numbering repeats GitHub- and MkDocs-style."""
    ids = set(ATTR_ID_RE.findall(text))
    bare = ATTR_ID_RE.sub("", text)
    for slug in {github_slug(text), github_slug(bare), mkdocs_slug(bare)}:
        count = seen.get(slug, 0)
        seen[slug] = count + 1
        ids.update({slug} if count == 0 else {f"{slug}-{count}", f"{slug}_{count}"})
    return ids


def missing_anchor(path: Path, fragment: str) -> bool:
    return bool(fragment) and path.suffix == ".md" and path.is_file() and fragment not in anchors(path)


def markdown_files(path: Path):
    if path.is_file():
        yield path
    elif path.is_dir():
        yield from path.rglob("*.md")


def target_exists(source: Path, path: Path, raw_path: str) -> bool:
    if path.exists():
        return True

    # English pages may link to a Chinese-only page by its generated site route.
    try:
        source_path = source.relative_to(ROOT / "docs" / "en").with_suffix("")
    except ValueError:
        return False

    # English is the default locale, so its generated pages live at the site root.
    page_route = source_path.parent if source.stem == "index" else source_path
    site_path = PurePosixPath(posixpath.normpath(str(page_route / raw_path)))
    if site_path.parts[:1] == ("zh",):
        site_path = PurePosixPath(*site_path.parts[1:])
    localized_path = ROOT / "docs" / "zh" / Path(*site_path.parts)
    return localized_path.with_suffix(".md").exists() or (localized_path / "index.md").exists()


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
                if not target_exists(source, path, parsed.path):
                    errors.append(f"{source.relative_to(ROOT)}: missing target: {raw_target}")
                elif missing_anchor(path, parsed.fragment):
                    errors.append(f"{source.relative_to(ROOT)}: missing anchor: {raw_target}")

    if errors:
        print("Local documentation links failed:")
        print("\n".join(f"- {error}" for error in errors))
        return 1
    print("Local documentation links: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
