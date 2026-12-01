"""Exercise the review-explainer page checker against the template and broken pages."""

import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path


SKILL = Path(__file__).resolve().parents[2] / ".agents" / "skills" / "review-explainer"
SCRIPT = SKILL / "scripts" / "check_page.py"
TEMPLATE = (SKILL / "references" / "template.html").read_text(encoding="utf-8")
FILLED = re.sub(r"@@[^@]*@@", "x", TEMPLATE)


class CheckPageTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)

    def run_checker(self, page):
        path = Path(self.temporary.name) / "page.html"
        path.write_text(page, encoding="utf-8")
        return subprocess.run(
            [sys.executable, str(SCRIPT), str(path)], capture_output=True, text=True, check=False
        )

    def assert_passes(self, page):
        result = self.run_checker(page)
        self.assertEqual(result.returncode, 0, result.stdout)

    def assert_fails(self, page, expected):
        result = self.run_checker(page)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(expected, result.stdout)

    def inject_before_main_end(self, markup):
        return FILLED.replace("</main>", markup + "</main>", 1)

    def test_a_filled_template_passes(self):
        self.assert_passes(FILLED)

    def test_literal_double_braces_in_code_pass(self):
        self.assert_passes(self.inject_before_main_end("<pre><code>{{name}}</code></pre>"))

    def test_the_unfilled_template_fails(self):
        self.assert_fails(TEMPLATE, "unfilled field @@TITLE@@")

    def test_a_missing_section_fails(self):
        self.assert_fails(FILLED.replace('id="interleavings"', 'id="other"', 1), "missing section id 'interleavings'")

    def test_a_duplicate_id_fails(self):
        self.assert_fails(self.inject_before_main_end('<p id="what"></p>'), "duplicate id 'what'")

    def test_unbalanced_tags_fail(self):
        self.assert_fails(self.inject_before_main_end("<div><span>"), "closes <span>")

    def test_a_stray_void_end_tag_fails(self):
        self.assert_fails(self.inject_before_main_end("</img>"), "closes a void element")

    def test_scripts_and_self_closing_active_elements_fail(self):
        self.assert_fails(self.inject_before_main_end("<script></script>"), "<script> is not allowed")
        self.assert_fails(self.inject_before_main_end('<embed src="data:text/html,x"/>'), "<embed> is not allowed")

    def test_outside_resources_fail(self):
        self.assert_fails(self.inject_before_main_end('<img src="//evil.example/x.png">'), "may load an outside resource")
        self.assert_fails(
            self.inject_before_main_end('<img srcset="data:image/png;base64,AA 1x, https://x.example/a.png 2x">'),
            "may load an outside resource",
        )
        self.assert_fails(
            FILLED.replace("</style>", "body{background:url(https://x.example/a.png)}</style>", 1),
            "references url(https://x.example/a.png)",
        )

    def test_navigation_away_fails(self):
        self.assert_fails(self.inject_before_main_end('<a href="data:text/html,x">x</a>'), "must be a fragment link")
        self.assert_fails(
            FILLED.replace("<title>", '<meta http-equiv="refresh" content="0;url=https://x.example"><title>', 1),
            "can navigate away",
        )

    def test_a_dangling_fragment_fails(self):
        self.assert_fails(self.inject_before_main_end('<a href="#nowhere">x</a>'), "fragment '#nowhere' has no matching id")

    def test_a_csp_outside_head_fails(self):
        csp = re.search(r'<meta http-equiv="Content-Security-Policy"[^>]*>\n', FILLED).group(0)
        moved = FILLED.replace(csp, "", 1).replace("<main>", "<main>" + csp, 1)
        self.assert_fails(moved, "need exactly one <meta http-equiv=\"Content-Security-Policy\"")


if __name__ == "__main__":
    unittest.main()
