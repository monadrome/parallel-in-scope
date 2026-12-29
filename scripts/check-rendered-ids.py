#!/usr/bin/env python3
"""Check bookmarks in the HTML emitted by the strict MkDocs build."""

from collections import Counter
from pathlib import Path

from selectolax.lexbor import LexborHTMLParser


def page_id_counts(path):
    document = LexborHTMLParser(path.read_text(encoding="utf-8-sig"), scripting=True)
    return Counter(node.id for node in document.css("[id]"))


def main():
    pages = sorted(
        path for path in Path("mkdocs/site").rglob("*")
        if path.suffix.lower() in {".htm", ".html"} and path.is_file()
    )
    if not pages:
        raise SystemExit("No HTML in mkdocs/site. Build the site first.")

    failed = False
    for path in pages:
        for anchor, count in page_id_counts(path).items():
            if count > 1:
                print(f"{path} has duplicate id {anchor!r}")
                failed = True
    if failed:
        return 1
    print(f"Checked IDs in {len(pages)} pages")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
