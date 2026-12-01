#!/usr/bin/env python3
"""Check a review-explainer page before it is handed to a reviewer.

The page must contain every required section, no unfilled template placeholder, no duplicate
id, balanced tags, no script, the template's Content-Security-Policy, and no reference that
could load anything from outside the page. Exits 0 when every check passes, 1 otherwise, and
prints one line per problem.

Usage: check_page.py <page.html>
"""

from __future__ import annotations

import re
import sys
from html.parser import HTMLParser

REQUIRED_SECTIONS = ("what", "decision", "concepts", "interleavings", "api", "limits", "workflow", "status")
VOID_ELEMENTS = {
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr",
}
# SVG shapes the template writes as self-closing tags.
SELF_CLOSING_OK = {"path", "rect", "line", "circle", "ellipse", "polygon", "polyline", "stop", "use"}
CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:"
RESOURCE_ATTRIBUTES = {"src", "srcset", "href", "xlink:href", "action", "formaction", "poster", "data", "background"}
PLACEHOLDER = re.compile(r"\{\{[^}]*\}\}")
CSS_EXTERNAL = re.compile(r"@import|url\(\s*(?!['\"]?(?:#|data:))", re.IGNORECASE)


class PageChecker(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.problems: list[str] = []
        self.stack: list[tuple[str, int]] = []
        self.ids: dict[str, int] = {}
        self.csp_found = False
        self.in_style = False

    def _where(self) -> int:
        return self.getpos()[0]

    def _attributes(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        for name, value in attrs:
            value = value or ""
            if name == "id":
                if value in self.ids:
                    self.problems.append(f"line {self._where()}: duplicate id '{value}'")
                self.ids[value] = self._where()
            if name.startswith("on"):
                self.problems.append(f"line {self._where()}: event handler attribute '{name}' on <{tag}>")
            if name in RESOURCE_ATTRIBUTES and value and not value.startswith("#") and not value.startswith("data:"):
                self.problems.append(f"line {self._where()}: <{tag} {name}=\"{value}\"> may load an outside resource")
            if name == "style" and CSS_EXTERNAL.search(value):
                self.problems.append(f"line {self._where()}: inline style on <{tag}> references an outside resource")
        if tag == "meta":
            values = dict(attrs)
            if (values.get("http-equiv") or "").lower() == "content-security-policy":
                self.csp_found = (values.get("content") or "").strip() == CSP

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag in {"script", "iframe", "object", "embed", "base", "link"}:
            self.problems.append(f"line {self._where()}: <{tag}> is not allowed")
        self._attributes(tag, attrs)
        if tag == "style":
            self.in_style = True
        if tag not in VOID_ELEMENTS:
            self.stack.append((tag, self._where()))

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag not in VOID_ELEMENTS and tag not in SELF_CLOSING_OK:
            self.problems.append(f"line {self._where()}: <{tag}/> should have a closing tag")
        self._attributes(tag, attrs)

    def handle_endtag(self, tag: str) -> None:
        if tag == "style":
            self.in_style = False
        if tag in VOID_ELEMENTS:
            return
        if not self.stack:
            self.problems.append(f"line {self._where()}: </{tag}> closes nothing")
            return
        open_tag, line = self.stack.pop()
        if open_tag != tag:
            self.problems.append(f"line {self._where()}: </{tag}> closes <{open_tag}> opened on line {line}")

    def handle_data(self, data: str) -> None:
        if self.in_style and CSS_EXTERNAL.search(data):
            self.problems.append(f"line {self._where()}: stylesheet references an outside resource")


def check(text: str) -> list[str]:
    checker = PageChecker()
    checker.feed(text)
    checker.close()
    problems = checker.problems
    for tag, line in checker.stack:
        problems.append(f"line {line}: <{tag}> is never closed")
    if not checker.csp_found:
        problems.append(f"missing <meta http-equiv=\"Content-Security-Policy\" content=\"{CSP}\">")
    for section in REQUIRED_SECTIONS:
        if section not in checker.ids:
            problems.append(f"missing section id '{section}'")
    for number, line in enumerate(text.splitlines(), start=1):
        for match in PLACEHOLDER.finditer(line):
            problems.append(f"line {number}: unfilled placeholder {match.group(0)}")
    return problems


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print(__doc__.strip().splitlines()[-1], file=sys.stderr)
        return 2
    with open(argv[1], encoding="utf-8") as page:
        problems = check(page.read())
    for problem in problems:
        print(problem)
    if problems:
        print(f"FAIL: {len(problems)} problem(s)")
        return 1
    print("OK: page passes every check")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
