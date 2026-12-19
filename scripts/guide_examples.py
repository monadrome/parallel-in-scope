"""Extract the examples shared by the site and Java compiler checks."""

import re

from proposal_md import COMMENT_RE, unfenced_lines

JAVA_BLOCK = re.compile(r"(?ms)^```java\s*\n(.*?)^```[ \t]*$")


def quickstart_example(guide: str):
    """Read the single Java example under the visible quickstart heading."""
    headings = ((number, line) for number, line in unfenced_lines(guide) if line.startswith("## "))
    start = next((n for n, line in headings if '<a id="quickstart"></a>' in line), None)
    if start is None:
        return None
    lines = guide.splitlines(keepends=True)
    end = next((n - 1 for n, _ in headings), len(lines))
    section = COMMENT_RE.sub("", "".join(lines[start:end]))
    examples = JAVA_BLOCK.findall(section)
    return examples[0] if len(examples) == 1 and examples[0].strip() else None
