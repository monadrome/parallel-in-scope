#!/usr/bin/env python3
"""Check a review-explainer page before it is handed to a reviewer.

The page passes when it has every required section, no unfilled @@REVIEW_EXPLAINER_...@@ field,
unique ids, no repeated attribute on one element, balanced tags, exactly one
Content-Security-Policy meta in <head> before any style, no script or other active element, and
nothing that could load or navigate outside the page: links point at fragments that exist, the
only data: URLs are images, and CSS carries no escapes, @import, or non-fragment url().

The CSP is what stops outside loads in a browser; these checks make sure the CSP is the one a
browser applies and cover navigation, which a CSP does not block. Exits 0 when every check
passes, 1 otherwise, and prints one line per problem.

Usage: check_page.py <page.html>
"""

from __future__ import annotations

import re
import sys
from html.parser import HTMLParser

REQUIRED_SECTIONS = ("what", "decision", "concepts", "interleavings", "api", "limits", "workflow", "status")
CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:"
VOID_ELEMENTS = {"area", "br", "col", "hr", "img", "input", "meta", "source", "track", "wbr"}
# SVG shapes the template writes as self-closing tags.
SELF_CLOSING_OK = {"path", "rect", "line", "circle", "ellipse", "polygon", "polyline", "stop", "use"}
FORBIDDEN_TAGS = {
    "script", "iframe", "frame", "object", "embed", "base", "link", "form", "audio", "video",
    "portal", "foreignobject", "image", "animate", "set",
}
FRAGMENT_ATTRIBUTES = {"href", "xlink:href"}
URL_ATTRIBUTES = {"src", "srcset", "action", "formaction", "poster", "data", "background", "ping"}
SENTINEL = re.compile(r"@@REVIEW_EXPLAINER_[A-Z0-9_]*@@")
CSS_URL = re.compile(r"url\(\s*['\"]?([^'\")\s]*)", re.IGNORECASE)


class PageChecker(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.problems: list[str] = []
        self.stack: list[tuple[str, int]] = []
        self.ids: set[str] = set()
        self.fragments: list[tuple[str, int]] = []
        self.csp_count = 0
        self.csp_valid = False
        self.seen_style_or_body = False
        self.in_head = False
        self.in_style = False

    def _line(self) -> int:
        return self.getpos()[0]

    def _problem(self, message: str) -> None:
        self.problems.append(f"line {self._line()}: {message}")

    def _check_css(self, css: str, where: str) -> None:
        if "\\" in css:
            self._problem(f"{where} contains a CSS escape")
        if "@import" in css.lower():
            self._problem(f"{where} uses @import")
        for target in CSS_URL.findall(css):
            if target.startswith("#"):
                self.fragments.append((target[1:], self._line()))
            else:
                self._problem(f"{where} references url({target})")

    def _check_element(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag in FORBIDDEN_TAGS:
            self._problem(f"<{tag}> is not allowed")
        names = [name for name, _ in attrs]
        for name in sorted({name for name in names if names.count(name) > 1}):
            # Browsers keep the first copy and this checker would read the last one.
            self._problem(f"<{tag}> repeats attribute '{name}'")
        values = {name: value or "" for name, value in attrs}
        if tag == "meta":
            equiv = values.get("http-equiv", "").lower()
            if equiv == "refresh":
                self._problem("<meta http-equiv=refresh> can navigate away")
            if equiv == "content-security-policy":
                self.csp_count += 1
                self.csp_valid = (
                    values.get("content", "").strip() == CSP and self.in_head and not self.seen_style_or_body
                )
        if tag in {"style", "body"}:
            self.seen_style_or_body = True
        for name, value in values.items():
            if name == "id":
                if value in self.ids:
                    self._problem(f"duplicate id '{value}'")
                self.ids.add(value)
            elif name.startswith("on"):
                self._problem(f"event handler attribute '{name}' on <{tag}>")
            elif name in FRAGMENT_ATTRIBUTES:
                if value.startswith("#") and len(value) > 1:
                    self.fragments.append((value[1:], self._line()))
                else:
                    self._problem(f"<{tag} {name}=\"{value}\"> must be a fragment link")
            elif name in URL_ATTRIBUTES:
                if not (tag == "img" and name == "src" and value.startswith("data:image/")):
                    self._problem(f"<{tag} {name}=\"{value}\"> may load an outside resource")
            elif name == "style":
                self._check_css(value, f"style attribute on <{tag}>")

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        self._check_element(tag, attrs)
        if tag == "head":
            self.in_head = True
        if tag == "style":
            self.in_style = True
        if tag not in VOID_ELEMENTS:
            self.stack.append((tag, self._line()))

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        self._check_element(tag, attrs)
        if tag not in VOID_ELEMENTS and tag not in SELF_CLOSING_OK:
            self._problem(f"<{tag}/> needs a closing tag")

    def handle_endtag(self, tag: str) -> None:
        if tag == "head":
            self.in_head = False
        if tag == "style":
            self.in_style = False
        if tag in VOID_ELEMENTS:
            self._problem(f"</{tag}> closes a void element")
            return
        if not self.stack:
            self._problem(f"</{tag}> closes nothing")
            return
        open_tag, line = self.stack.pop()
        if open_tag != tag:
            self._problem(f"</{tag}> closes <{open_tag}> opened on line {line}")

    def handle_data(self, data: str) -> None:
        if self.in_style:
            self._check_css(data, "stylesheet")


def check(text: str) -> list[str]:
    checker = PageChecker()
    checker.feed(text)
    checker.close()
    problems = list(checker.problems)
    for tag, line in checker.stack:
        problems.append(f"line {line}: <{tag}> is never closed")
    if checker.csp_count != 1 or not checker.csp_valid:
        problems.append(
            f"need exactly one <meta http-equiv=\"Content-Security-Policy\" content=\"{CSP}\"> in <head> before any style"
        )
    for section in REQUIRED_SECTIONS:
        if section not in checker.ids:
            problems.append(f"missing section id '{section}'")
    for target, line in checker.fragments:
        if target not in checker.ids:
            problems.append(f"line {line}: fragment '#{target}' has no matching id")
    for number, line in enumerate(text.splitlines(), start=1):
        for match in SENTINEL.finditer(line):
            problems.append(f"line {number}: unfilled field {match.group(0)}")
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
