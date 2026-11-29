"""Shared Markdown visibility, design-document discovery, and proposal-identity primitives for the design gates.

Both ``check-design-routes.py`` and ``check-proposal.py`` read proposal files through the
same rules: HTML comments and code fences hide content, the abstract section heading is
``## 摘要`` or ``## Abstract``, and proposal filenames are ``P<NNNN>-<kebab-slug>.md``.
Keeping the primitives here means one edit changes both gates; the gates' messages still
diverge where their granularity differs by design.
"""

import re
import subprocess
from pathlib import Path

NAME_RE = re.compile(r"^P([0-9]{4})-[a-z0-9]+(?:-[a-z0-9]+)*\.md$")
SUMMARY_RE = re.compile(
    r"^## (?:摘要|Abstract)\s*\n(.*?)(?=^#{1,2} |\Z)",
    re.MULTILINE | re.DOTALL,
)
FENCE_RE = re.compile(r"^ {0,3}(`{3,}|~{3,})(.*)$")
COMMENT_RE = re.compile(r"<!--.*?(?:-->|\Z)", re.DOTALL)


def unfenced_lines(text: str):
    """Visible lines with HTML comments and code fences removed, 1-indexed."""
    fence = None
    # Blank each comment but keep its line breaks, so reported line numbers match the source.
    visible = COMMENT_RE.sub(lambda match: "\n" * match.group(0).count("\n"), text)
    for number, line in enumerate(visible.splitlines(), 1):
        match = FENCE_RE.match(line)
        if fence is not None:
            if (match and match[1][0] == fence[0] and len(match[1]) >= len(fence)
                    and not match[2].strip()):
                fence = None
            continue
        if match:
            fence = match[1]
            continue
        yield number, line


def tracked_top_level_design_documents(root: Path) -> list[str]:
    """File names of the tracked, existing top-level ``design/*.md`` documents, sorted."""
    result = subprocess.run(
        ["git", "ls-files", "design/*.md"],
        cwd=root,
        check=True,
        capture_output=True,
        text=True,
    )
    names = []
    for relative in result.stdout.splitlines():
        parts = relative.split("/")
        if len(parts) == 2 and (root / relative).is_file():
            names.append(parts[1])
    return sorted(names)
