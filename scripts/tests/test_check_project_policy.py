"""Positive and negative cases for project policy and delivery classification."""

from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
project = runpy.run_path(str(SCRIPTS / "check-project-policy.py"))
change = runpy.run_path(str(SCRIPTS / "check-change-policy.py"))


class ProjectPolicyTest(unittest.TestCase):
    def test_coordinates_include_property_versions_and_scopes(self):
        pom = project["Pom"]("""<project xmlns="urn:pom"><properties><v>1.2</v></properties>
            <dependencies><dependency><groupId>g</groupId><artifactId>a</artifactId>
            <version>${v}</version></dependency></dependencies></project>""")
        self.assertEqual(pom.dependencies, {"g:a": ("1.2", "compile")})

    def test_real_configuration_detects_mutations(self):
        read = project["read"]
        cases = [
            ("core/pom.xml", "OnlyNullMarked=true", "OnlyNullMarked=false", "compiler option"),
            ("core/pom.xml", "slf4j-jdk14", "slf4j-simple", "JDK bridge"),
            ("pom.xml", "<module>core", "<module>demo", "reactor"),
            ("demo/pom.xml", "<junit-jupiter.version>5.", "<junit-jupiter.version>6.", "JUnit 5"),
            ("integrations/pom.xml", "<spring.version>5.", "<spring.version>6.", "integration boundary"),
            (".github/dependabot.yml", "target-branch:", "old-target:", "Dependabot"),
            (".github/workflows/ci.yml", "8, 11, 17", "8, 17", "JDK matrix"),
            (".github/workflows/snapshot.yml", "steps.deploy.outcome", "steps.gate.outcome", "snapshot"),
            ("mkdocs/mkdocs.yml", "locale: zh", "locale: lost", "Chinese builds"),
            ("scripts/run-pit-core.sh", "VOID_METHOD_CALLS", "REMOVED", "PIT"),
            ("verification/spotbugs-exclude.xml", "<Class name=", "<Type name=", "SpotBugs"),
        ]
        branch = project["json"].loads(read(".agents/project-baseline.json"))["developmentLine"]
        for name, original, replacement, message in cases:
            with self.subTest(name=name, field=original):
                original_text = read(name)
                self.assertIn(original, original_text)

                def altered(path):
                    if (project["ROOT"] / path) == project["ROOT"] / name:
                        return original_text.replace(original, replacement)
                    return read(path)

                with patch.dict(project["main"].__globals__, read=altered):
                    errors = [*project["build_errors"](branch), *project["ci_errors"](branch),
                              *project["site_errors"](), *project["verification_errors"]()]
                self.assertIn(message, "\n".join(errors))

    def test_mutations_apply_in_sequence_and_do_not_modify_the_checkout(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            target = root / "core/src/main/java/Example.java"
            target.parent.mkdir(parents=True)
            target.write_text("old", encoding="utf-8")
            test = root / "core/src/test/java/ExampleTest.java"
            test.parent.mkdir(parents=True)
            test.write_text("void first() {} void second() {}", encoding="utf-8")
            claim = dict(id="claim", protocol="example", claim="order", method="mutation",
                         tests="ExampleTest#first+second", file=str(target.relative_to(root)),
                         mutations=[dict(find="old", replace="middle"), dict(find="middle", replace="new")])
            check = project["race_errors"]
            with patch.dict(check.__globals__, ROOT=root):
                self.assertEqual(list(check([claim])), [])
                self.assertEqual(target.read_text(encoding="utf-8"), "old")
                claim["mutations"].reverse()
                claim["tests"] += "+unknown"
                errors = "\n".join(check([claim, claim]))
                self.assertIn("unknown test method", errors)
                self.assertIn("exactly one match", errors)
                self.assertIn("duplicate", errors)


class ChangePolicyTest(unittest.TestCase):
    def test_primitive_lifecycle_and_ordinary_comments(self):
        def wrap(statement):
            return "class X { void body(Thread t) { " + statement + " } }"

        empty = wrap("")
        block = wrap("synchronized(t) { t.yield(); }")
        cases = {"block": (empty, block), "body": (block, block.replace("yield", "run")),
                 "call": (wrap("t.interrupt();"), empty), "reference": (empty, wrap("Runnable r=t::interrupt;")),
                 "comment": (empty, wrap("// t.interrupt();\n")), "literal": (empty, wrap('String s="synchronized";')),
                 "added": ("", empty)}
        results = change["java_routes"](cases)
        for name in ("block", "body", "call", "reference"):
            self.assertIn("primitive", results[name])
        self.assertNotIn("code", results["comment"])
        self.assertNotIn("primitive", results["literal"])
        self.assertIn("code", results["added"])

    def test_paths_and_waiver_boundaries(self):
        def levels(path, *flags):
            return {level for level, _ in change["classify"](path, "", "new", flags)}
        self.assertEqual(levels(".github/workflows/ci.yml"), {"PR", "MAINTAINER"})
        self.assertEqual(levels("core/src/main/java/F.java", "code"), {"CORE"})
        self.assertIn("MAINTAINER", levels("core/src/main/java/F.java", "primitive"))
        self.assertIn("PR", levels("scripts/CheckJavaPolicy.java"))
        self.assertIn("ERROR", levels("docs/en/migration-v0.4.md"))
        self.assertIn("ERROR", levels(".env"))
        self.assertEqual(levels("README.md"), set())

    def test_governance_requires_both_commit_fields(self):
        policy = change["commit_errors"]
        files = {"verification/static-policy.md": "M"}
        text = "docs: describe policy\n\nMUST: check visible text"
        self.assertIn("MUST NOT:", " ".join(policy("", "", files, text)))
        self.assertEqual(list(policy("", "", files, text + "\nMUST NOT: count fenced examples")), [])

    def test_cross_document_link_needs_stable_heading_id(self):
        check = change["markdown_errors"]
        with tempfile.TemporaryDirectory() as directory, patch.dict(check.__globals__, ROOT=Path(directory).resolve()):
            doc = Path(directory) / "target.md"
            doc.write_text("## Topic\n", encoding="utf-8")
            link = "[subject](target.md#topic)"
            self.assertIn("explicit heading", " ".join(check("source.md", "", link)))
            doc.write_text('## Topic <a id="topic"></a>\n', encoding="utf-8")
            self.assertEqual(list(check("source.md", "", link)), [])

    def test_dependency_upgrade_classification(self):
        def model(version):
            return f"""<project><dependencies><dependency><groupId>g</groupId>
            <artifactId>lib</artifactId><version>{version}</version></dependency></dependencies></project>"""
        review = change["dependency_review"]
        self.assertFalse(review(model("1.0"), model("1.2")))
        self.assertTrue(review(model("1.0"), model("2.0")))
        self.assertTrue(review("<project/>", model("1.0")))

    def test_retirement_and_renumbering_use_parent_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory).resolve()
            def git(*args):
                subprocess.run(["git", *args], cwd=root, capture_output=True, check=True)
            git("init", "-q")
            def commit():
                git("add", ".")
                git("-c", "user.name=Fixture", "-c", "user.email=t@example.org",
                    "-c", "commit.gpgsign=false", "commit", "-qm", "test: record")
            (root / "design/proposal").mkdir(parents=True)
            (root / "design/decision-log.md").write_text("proposal:P0008", encoding="utf-8")
            file = root / "design/proposal/P0007-case.md"
            file.touch()
            commit()
            file.rename(root / "design/proposal/P0006-reuse.md")
            commit()
            with patch.dict(change["git"].__globals__, ROOT=root):
                paths = change["changes"]("HEAD^", "HEAD")
                errors = "\n".join(change["history_errors"]("HEAD^", "HEAD", paths))
            self.assertIn("expected next id 0009", errors)
            self.assertIn("same-commit disposition", errors)
            self.assertIn("design/AGENTS.md", errors)
