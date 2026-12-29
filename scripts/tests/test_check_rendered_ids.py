"""Check the rendered site independently of Markdown link resolution."""

try:
    from gatecase import GateCase
except ImportError:
    from tests.gatecase import GateCase


class RenderedIdsTest(GateCase):
    SCRIPT = "check-rendered-ids.py"

    def test_heading_colliding_with_a_preserved_bookmark(self):
        self.write("mkdocs/site/zh/guide/index.html",
                   '<h2 id="log">日志</h2><a id="log"></a>')
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("mkdocs/site/zh/guide/index.html has duplicate id 'log'", result.stdout)

    def test_copied_html_pages_are_checked_alongside_the_index(self):
        self.write("mkdocs/site/index.html", '<h1 id="intro">Intro</h1>')
        pages = ("example.htm", "guide.HTML", "en/index.HtMl", "zh/index.hTm")
        for page in pages:
            self.write(f"mkdocs/site/{page}", '<p id="log"></p><a id="log"></a>')
        result = self.check()
        self.assertEqual(result.returncode, 1)
        for page in pages:
            self.assertIn(f"{page} has duplicate id 'log'", result.stdout)

    def test_attribute_values_follow_html_parsing_rules(self):
        self.write("mkdocs/site/index.html",
                   '<h2 id="log" id="ignored"></h2><a id="log"></a>'
                   '<h2 id="map&copyMode"></h2><a id="map&amp;copyMode"></a>')
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("duplicate id 'log'", result.stdout)
        self.assertIn("duplicate id 'map&copyMode'", result.stdout)

    def test_template_contents_do_not_create_page_bookmarks(self):
        self.write("mkdocs/site/index.html",
                   '<template id="row"><p id="item"></p></template><p id="item"></p>')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_bookmarks_after_a_template_and_in_a_utf8_head(self):
        self.write("mkdocs/site/index.html",
                   '<body><template><p>Example</template><h2 id="log"></h2><a id="log"></a>')
        self.write("mkdocs/site/guide.html",
                   '\ufeff<!doctype html><html><head id="intro"><title>Guide</title></head>'
                   '<body><h2 id="intro"></h2></body></html>')
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("index.html has duplicate id 'log'", result.stdout)
        self.assertIn("guide.html has duplicate id 'intro'", result.stdout)

    def test_ids_are_local_to_each_page(self):
        self.write("mkdocs/site/index.html", '<h2 id="log">Logging</h2>')
        self.write("mkdocs/site/zh/index.html", '<h2 id="log">日志</h2>')
        result = self.check()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_empty_directory_is_not_a_build(self):
        (self.root / "mkdocs/site").mkdir(parents=True)
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("Build the site first", result.stderr)

    def test_missing_build_is_not_a_pass(self):
        result = self.check()
        self.assertEqual(result.returncode, 1)
        self.assertIn("Build the site first", result.stderr)
