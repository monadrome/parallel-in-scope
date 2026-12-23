"""Positive and negative cases for project policy and delivery classification."""

from contextlib import redirect_stderr, redirect_stdout
import io
from pathlib import Path
import re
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
    def test_ci_bounds_maven_retries_and_runtime_parallelism(self):
        ci = project["config"](".github/workflows/ci.yml")
        options = ci["env"]["MAVEN_OPTS"].split()
        self.assertIn("-Daether.connector.http.retryHandler.count=4", options)
        self.assertIn("-Daether.connector.http.retryHandler.interval=10000", options)
        self.assertEqual(ci["jobs"]["runtime-consumer"]["strategy"]["max-parallel"], "2")

    def test_orphan_report_installs_local_dependencies_before_resolving_integrations(self):
        workflow = project["config"](".github/workflows/orphan-report.yml")
        job = workflow["jobs"]["report"]
        self.assertIsNone(project["condition"](job))
        blocks = (project["command_block"](step) for step in job["steps"]
                  if project["condition"](step) is None)
        # Consume the setup block so only later steps can satisfy the report check.
        self.assertIn((
            "mvn -B -ntp -pl core -am -Dmaven.test.skip=true -Dmaven.javadoc.skip=true install",
            "mvn -B -ntp -f micrometer/pom.xml -Dmaven.test.skip=true install",
        ), blocks)
        self.assertTrue(any(line.startswith("python3 scripts/report-orphans.py")
                            for block in blocks for line in block))

    def test_maven_cache_is_scoped_to_the_job_and_precedes_first_maven_command(self):
        ci = project["config"](".github/workflows/ci.yml")
        self.assertNotIn("cache-mode", ci)
        for job in ("build", "metrics-e2e", "hidden-contract-regression", "runtime-consumer", "javadoc"):
            with self.subTest(job=job):
                self.assertNotIn("cache-mode", ci["jobs"][job])
                steps = ci["jobs"][job]["steps"]
                caches = [
                    step for step in steps
                    if step.get("uses", "").lower().startswith(("actions/cache@", "actions/cache/restore@"))
                ]
                self.assertEqual(len(caches), 1)
                cache = caches[0]
                self.assertTrue(cache["uses"].startswith("actions/cache@"))
                self.assertNotIn("if", cache)
                inputs = cache["with"]
                # Always download hits and let cold builds populate misses when authorized.
                self.assertEqual(set(inputs), {"path", "key", "restore-keys"})
                self.assertEqual(inputs["path"], "~/.m2/repository")
                self.assertIn("${{ github.job }}", inputs["key"])
                self.assertIn("**/pom.xml", inputs["key"])
                for prefix in inputs["restore-keys"].splitlines():
                    self.assertIn("${{ github.job }}", prefix)
                    self.assertTrue(inputs["key"].startswith(prefix))
                self.assertFalse(any(step.get("with", {}).get("cache") == "maven" for step in steps))
                first_maven = next(i for i, step in enumerate(steps) if "mvn " in step.get("run", ""))
                self.assertLess(steps.index(cache), first_maven)

    def test_coordinates_include_property_versions_and_scopes(self):
        pom = project["Pom"]("""<project xmlns="urn:pom"><properties><v>1.2</v></properties>
            <dependencies><dependency><groupId>g</groupId><artifactId>a</artifactId>
            <version>${v}</version></dependency></dependencies></project>""")
        self.assertEqual(pom.dependencies, {"g:a": ("1.2", "compile")})

    def test_real_configuration_detects_mutations(self):
        read = project["read"]
        cases = [
            ("core/pom.xml", "<artifactId>slf4j-api</artifactId>",
             "<artifactId>slf4j-api</artifactId><optional>true</optional>", "compile visible"),
            (".github/workflows/ci.yml", "python3 scripts/check-change-policy", "# python3 scripts/check-change-policy", "missing"),
            ("core/pom.xml", "OnlyNullMarked=true", "OnlyNullMarked=false", "compiler option"),
            ("core/pom.xml", "slf4j-jdk14", "slf4j-simple", "JDK bridge"),
            ("pom.xml", "<module>core", "<module>demo", "reactor"),
            ("demo/pom.xml", "<junit-jupiter.version>5.", "<junit-jupiter.version>6.", "JUnit 5"),
            ("integrations/pom.xml", "<spring.version>5.", "<spring.version>6.", "integration boundary"),
            (".github/dependabot.yml", "target-branch:", "old-target:", "Dependabot"),
            (".github/workflows/ci.yml", "  verification-integrity:", "  verification-integrity:\n    continue-on-error: true", "integrity"),
            (".github/workflows/release.yml", 'test "v$version"', '# test "v$version"', "release"),
            (".github/workflows/snapshot.yml", 'mvn -B -ntp clean install', '# mvn -B -ntp clean install', "snapshot"),
            (".github/workflows/ci.yml", 'name: Verify Java declarations, public examples and compiler diagnostics',
             "name: Compiler\n        if: github.event_name == 'pull_request'", "push"),
            (".github/workflows/ci.yml", "  build:\n", "  build:\n    if: github.event_name == 'pull_request'\n", "push"),
            (".github/workflows/snapshot.yml", "Verify the library and the demo\n        if: steps.gate.outputs.publish == 'yes'",
             "Verify the library and the demo\n        if: steps.gate.outputs.publish == 'no'", "snapshot"),
            (".github/workflows/ci.yml", "8, 11, 17", "8, 17", "JDK matrix"),
            (".github/workflows/snapshot.yml", "steps.deploy.outcome", "steps.gate.outcome", "snapshot"),
            ("docs/en/user-guide.md", 'id="quickstart"', 'id="lost"', "missing quickstart"),
            ("docs/zh/user-guide.md", 'id="quickstart"', 'id="lost"', "missing quickstart"),
            ("docs/en/quickstart/index.html", "#quickstart", "#lost", "missing quickstart redirect"),
            ("docs/zh/quickstart/index.html", "#quickstart", "#lost", "missing quickstart redirect"),
            ("docs/en/quickstart/index.html", 'http-equiv="refresh"', 'name="refresh"', "missing quickstart redirect"),
            ("docs/zh/quickstart/index.html", '<meta http-equiv=', '<!-- <meta http-equiv=', "missing quickstart redirect"),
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

    def test_hidden_quickstart(self):
        read = project["read"]
        for lang in ("en", "zh"):
            guide = f"docs/{lang}/user-guide.md"
            text = read(guide)
            start = text.index("## ")
            end = text.index("\n## ", start)
            section = text[start:end]
            for hidden in ("<!--\n" + section + "-->", "~~~~\n" + section + "~~~~",
                           section.replace("```java", "<!--\n```java") + "-->",
                           section.replace('<a id="quickstart"></a>', '`<a id="quickstart"></a>`'),
                           section.replace("```java", "~~~~text\n```java") + "~~~~"):
                with self.subTest(guide=guide, hidden=hidden[:12]):
                    def altered(path):
                        return text[:start] + hidden + text[end:] if path == guide else read(path)

                    with patch.dict(project["main"].__globals__, read=altered):
                        self.assertIn(f"{guide}: missing quickstart section", list(project["site_errors"]()))

    def test_checkout_and_audit_inputs(self):
        root = project["ROOT"] / ".github/workflows"
        ci = root / "ci.yml"
        audit = root / "dependency-audit.yml"
        original = ci.read_text(encoding="utf-8")
        prefix, job = original.split("  verification-integrity:\n")
        base = job.replace("fetch-depth: 0", "fetch-depth: 0\n          ref: ${{ github.event.pull_request.base.sha }}", 1)
        source = audit.read_text(encoding="utf-8")
        cases = [
            (ci, prefix + "  verification-integrity:\n" + base),
            (audit, source.replace("TEMP/dependency-audit.md", "TEMP/\\\n            dependency-audit.md", 1)),
            (audit, re.sub(r"\non:\n.*?\npermissions:", "\non: workflow_dispatch\npermissions:", source, flags=re.S)),
        ]
        for path, edited in cases:
            with self.subTest(path=path, change=edited[:25]):
                self.assert_policy_exit(path, edited, 1)

    @staticmethod
    def checker_calls(script):
        return re.findall(r"(?m)^\s*(python3 (?:\\\n[ \t]*)?scripts/(check-[\w-]+\.py))\b", script)

    def test_wrapped_invocation_is_still_discovered(self):
        invocation = "python3 \\\n  scripts/check-local-links.py"
        self.assertEqual(self.checker_calls(invocation), [(invocation, "check-local-links.py")])
        ci = project["ROOT"] / ".github/workflows/ci.yml"
        edited = ci.read_text(encoding="utf-8").replace("run: python3 scripts/check-local-links.py",
                                                       "run: |\n          " + invocation.replace("\n", "\n          "))
        self.assert_policy_exit(ci, edited, 0)
        command = 'python3 scripts/check-verification-integrity.py --base "$BASE"'
        self.assertIn(command, edited)
        wrapped = command.replace('--base ', '--base \\\n            ')
        self.assert_policy_exit(ci, edited.replace(command, wrapped), 0)

    def test_each_workflow_checker_is_mandatory(self):
        # Discover invocations independently of the checker's expected command list.
        config = project["config"]
        workflows = {path: config(path) for path in (project["ROOT"] / ".github/workflows").glob("*.yml")}
        branch = project["json"].loads(project["read"](".agents/project-baseline.json"))["developmentLine"]

        def cached(path):
            return workflows[path] if path in workflows else config(path)

        def errors():
            with patch.dict(project["ci_errors"].__globals__, config=cached):
                return list(project["ci_errors"](branch))

        self.assertEqual(errors(), [])
        seen = set()
        for path, workflow in workflows.items():
            if path.stem not in ("ci", "dependency-audit"):
                continue
            for step in project["steps"](workflow):
                script = step.get("run", "")
                for invocation, name in self.checker_calls(script):
                    seen.add(name)
                    faults = [
                        {"run": script.replace(invocation, "echo " + invocation)},
                        {"run": script.replace(invocation, "# " + invocation)},
                        {"if": "false"},
                        {"continue-on-error": "true"},
                    ]
                    for fault in faults:
                        with self.subTest(name=name, step=step.get("name"), fault=fault), patch.dict(step, fault):
                            self.assertTrue(errors(), f"accepted disabled {name}")
        self.assertSetEqual(seen, {path.name for path in SCRIPTS.glob("check-*.py")})

    def test_success_exit_mutant_is_caught_by_the_cli_assertion(self):
        workflow = project["ROOT"] / ".github/workflows/ci.yml"
        edited = workflow.read_text(encoding="utf-8").replace("python3 scripts/check-adr.py", "true")
        self.assert_policy_exit(workflow, edited, 1)
        script = SCRIPTS / "check-project-policy.py"
        source = script.read_text(encoding="utf-8")
        self.assertEqual(source.count("return 1\n"), 1, "update the exit mutation site")
        mutant = compile(source.replace("return 1\n", "return 0\n"), str(script), "exec")

        run_path = runpy.run_path

        def run_mutant(path, run_name=None):
            if path == str(SCRIPTS / "check-adopt-compile-contract.py"):
                return run_path(path, run_name=run_name)
            self.assertEqual(path, str(script))
            exec(mutant, {"__name__": run_name, "__file__": path})

        with patch.object(runpy, "run_path", run_mutant), self.assertRaisesRegex(AssertionError, "0 != 1"):
            self.assert_policy_exit(workflow, edited, 1)

    def test_ci_guards_at_command_boundary(self):
        workflow = project["ROOT"] / ".github/workflows/ci.yml"
        original = workflow.read_text(encoding="utf-8")
        # Mutate the command, even if a preceding comment quotes it.
        text = "".join(line for line in original.splitlines(keepends=True)
                       if not line.lstrip().startswith("#"))
        change_cmd = 'python3 scripts/check-change-policy.py --base "$BASE"'
        run_tests = "python3 -m unittest discover -s scripts -t scripts"
        cases = [
            ("  pull_request:\n", "  pull_request:\n    paths: ['demo/**']\n"),
            ("  push:\n", "  push:\n    paths-ignore: ['scripts/**']\n"),
            ("  docs:\n", "  docs:\n    if: ${{ false }}\n"),
            ("  docs:\n", "  docs:\n    continue-on-error: true\n"),
            ("if: github.event_name == 'pull_request'", "if: github.event_name == 'push'"),
            ("  docs:\n", "  docs:\n    defaults:\n      run:\n        shell: bash {0}\n"),
            ("  workflow_dispatch:\n", ""),
            ("python3 scripts/check-all.py --ci-range", "true"),
            ("github.run_id", "github.ref"),
            ("${{ github.event_name == 'push' && github.run_id || github.ref }}",
             "github.event_name == 'push' && github.run_id || github.ref"),
            ("PREVIOUS_HEAD:", "WRONG_HEAD:"),
            (change_cmd, "echo " + change_cmd),
            (change_cmd, change_cmd + " || true"),
            (change_cmd, change_cmd.replace('"$BASE"', "HEAD")),
            ('BASE="$(git merge-base HEAD "origin/$GITHUB_BASE_REF")"', "BASE=HEAD"),
            ('python3 scripts/check-java-conventions.py --base "$BASE"', "true"),
            (run_tests, "true"),
            ("run: " + run_tests, "continue-on-error: true\n        run: " + run_tests),
            ("python3 scripts/check-project-policy.py", "true"),
        ]
        for old, new in cases:
            with self.subTest(new=new, old=old):
                self.assertIn(old, text)
                self.assert_policy_exit(workflow, text.replace(old, new, 1), 1)
        commented = text.replace(change_cmd, "# " + change_cmd + "\n          " + change_cmd + "  # PR")
        self.assert_policy_exit(workflow, commented, 0)

    def assert_policy_exit(self, workflow, edited, status):
        read_text = Path.read_text

        def read(path, *args, **kwargs):
            return edited if path == workflow else read_text(path, *args, **kwargs)

        with patch.object(Path, "read_text", read), redirect_stdout(io.StringIO()), \
                redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit) as result:
            runpy.run_path(str(SCRIPTS / "check-project-policy.py"), run_name="__main__")
        self.assertEqual(result.exception.code, status, err.getvalue())
        if status:
            self.assertIn("CI", err.getvalue())

    def test_range_check_requires_setup_first(self):
        ci = project["config"](".github/workflows/ci.yml")
        steps = ci["jobs"]["docs"]["steps"]
        for needle in ("--ci-range", "pip install"):
            with self.subTest(needle=needle):
                index = next(i for i, step in enumerate(steps) if needle in step.get("run", ""))
                steps.insert(0, steps.pop(index))
                self.assertIn("range", " ".join(project["docs_ci_errors"](ci, "dev/v0.7.0")))
                steps.insert(index, steps.pop(0))

    def test_invalid_snapshot_conditions_are_diagnostic_failures(self):
        for invalid in ("${{ }}", ["false"]):
            workflow = project["config"](".github/workflows/snapshot.yml")
            branch = workflow["on"]["push"]["branches"][0]
            step = next(step for step in project["steps"](workflow) if "clean install" in step.get("run", ""))
            step["if"] = invalid
            with self.subTest(invalid=invalid):
                self.assertIn("snapshot", " ".join(project["snapshot_errors"](workflow, branch)))

    def test_snapshot_accepts_optional_expression_delimiters(self):
        workflow = project["config"](".github/workflows/snapshot.yml")
        branch = workflow["on"]["push"]["branches"][0]
        for step in project["steps"](workflow):
            if "steps.gate.outputs.publish" in step.get("if", ""):
                step["if"] = "${{ " + step["if"] + " }}"
        self.assertEqual(list(project["snapshot_errors"](workflow, branch)), [])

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

    def test_distinguish_javadoc_implementation_and_public_surface(self):
        source = "public class Example { /** Old */ public int count() { return 0; } }"
        cases = {"doc": (source, source.replace("Old", "New")),
                 "body": (source, source.replace("return 0", "return 1")),
                 "return": (source, source.replace("int", "long")),
                 "implicit": ("public interface Step { void run(); }", "public interface Step {}"),
                 "hidden": ("class Helper { public void old() {} }", "class Helper {}"),
                 "literal": (source.replace("0", '"Old"'), source.replace("0", '"New"'))}
        routes = change["java_routes"](cases)
        self.assertNotIn("code", routes["doc"])
        self.assertIn("code", routes["literal"])
        self.assertIn("code", routes["body"])
        self.assertNotIn("api", routes["body"])
        self.assertNotIn("api", routes["hidden"])
        for kind in ("return", "implicit"):
            self.assertIn("api", routes[kind])
            levels = {level for level, _ in change["classify"]("core/src/main/java/Example.java", "", "", routes[kind])}
            self.assertIn("PR", levels)

    def test_primitive_scope_and_full_assertions(self):
        source = "class C { void a(){ %s } void b(){ %s } }"
        sync = "synchronized(this) {}"
        chain = "assertThat(x).isEqualTo(2);"
        routes = change["java_routes"]({
            "moved": (source % (sync, ""), source % ("", sync)),
            "fluent": (source % (chain, ""), source % (chain.replace("2", "3"), "")),
            "other_test": (source % (chain, ""), source % ("", chain)),
            "assert": (source % ("assert x;", ""), source % ("assert !x;", ""))})
        self.assertIn("primitive", routes["moved"])
        self.assertIn("assertions", routes["fluent"])
        self.assertIn("assertions", routes["other_test"])
        self.assertIn("assertions", routes["assert"])

    def test_sensitive_paths_are_checked_in_intermediate_commits(self):
        errors = change["commit_errors"]
        with patch.dict(errors.__globals__, content=lambda *args: ""):
            self.assertIn("sensitive", " ".join(errors("", "", {".env": "A"}, "test: intermediate")))

    def test_only_visible_new_proposal_dispositions_count(self):
        errors = change["history_errors"]
        path = "design/proposal/P0001-case.md"
        changes = {path: "D", "design/decision-log.md": "M", "design/AGENTS.md": "M"}
        def check_record(record):
            def contents(rev, p):
                return record if rev == "b" else ""
            with patch.dict(errors.__globals__, content=contents, git=lambda *args: path):
                return " ".join(errors("a", "b", changes))

        self.assertEqual(check_record("proposal:P0001"), "")
        for record in ("<!-- proposal:P0001 -->", "~~~\nproposal:P0001\n~~~", "proposal:P00010"):
            self.assertIn("disposition", check_record(record))

    def test_runner_rename_coverage_and_nested_build_review(self):
        from issue_agent import gates, policy
        listing = "R100\tadr/0001-old.md\tcore/pom.xml\nM\tintegrations/pom.xml"
        with patch.object(gates, "git", return_value=listing):
            entries = gates.changes(Path("."), "base")
        self.assertEqual(entries, [("R100", "adr/0001-old.md"), ("R100", "core/pom.xml"),
                                   ("M", "integrations/pom.xml")])
        forbidden, human = policy.classify_paths(entries)
        self.assertIn("adr/0001-old.md", forbidden)
        self.assertIn("R100 core/pom.xml", human)
        self.assertIn("M integrations/pom.xml", human)

    def test_optional_coordinate_properties(self):
        model = project["read"]("core/pom.xml").replace(
            "<properties>", "<properties><artifact>slf4j-api</artifact>", 1).replace(
            "<artifactId>slf4j-api</artifactId>", "<artifactId>\x24{artifact}</artifactId><optional>true</optional>")
        pom = project["Pom"](model)
        errors = project["library_errors"]("core", pom, pom.get("version"), pom.dependencies["org.slf4j:slf4j-api"][0])
        self.assertIn("compile visible", " ".join(errors))

    def test_interrupt_branches_varargs_and_parameter_annotations(self):
        branch = "class C { void m() { if (flag) { %s } else { %s } } }"
        switch = "class C { void m(int i) { switch(i) { case 1: %s break; case 2: %s break; } } }"
        action = "thread.interrupt();"
        method = "public class C { public void m(%s names) {} }"
        routes = change["java_routes"]({
            "branch": (branch % (action, ""), branch % ("", action)),
            "switch": (switch % (action, ""), switch % ("", action)),
            "nullable": (method % "@Nullable String", method % "String"),
            "varargs": (method % "String...", method % "String[]")})
        self.assertIn("primitive", routes["branch"])
        self.assertIn("primitive", routes["switch"])
        self.assertIn("api", routes["nullable"])
        self.assertIn("api", routes["varargs"])


        def levels(path, *flags):
            return {level for level, _ in change["classify"](path, "", "new", flags)}
        self.assertEqual(levels(".github/workflows/ci.yml"), {"PR", "MAINTAINER"})
        self.assertEqual(levels("core/src/main/java/F.java", "code"), {"CORE"})
        self.assertIn("MAINTAINER", levels("core/src/main/java/F.java", "primitive"))
        self.assertIn("PR", levels("scripts/CheckJavaPolicy.java"))
        self.assertIn("ERROR", levels("docs/en/migration-v0.4.md"))
        self.assertIn("ERROR", levels(".env"))
        self.assertEqual(levels("README.md"), set())

    def test_added_references_and_prose_diagnostics(self):
        check = change["classify"]
        old = "Previous line in README.md:42"
        self.assertEqual(list(check("CHANGELOG.md", old, old + "\n- New release")), [])
        for path, text in (("CHANGELOG.md", "See source.py:7"), ("verification/guide.md", "commit abc1223")):
            self.assertIn("ERROR", {level for level, _ in check(path, "", text)})
        self.assertIn("REVIEW", {level for level, _ in check("README.md", "", "Example canceled tasks.")})
        self.assertEqual(list(check("README.md", "", "Example cancelled tasks.")), [])

    def test_retired_highest_number_is_reserved(self):
        errors = change["history_errors"]
        def history(command, *args):
            if command == "log":
                return "adr/0001-first.md\0adr/0002-retired.md\0"
            self.assertEqual(command, "ls-tree")
            return "adr/0001-first.md"
        with patch.dict(errors.__globals__, git=history):
            self.assertIn("expected next id 0003", " ".join(errors("old", "new", {"adr/0002-reused.md": "A"})))
            self.assertEqual(list(errors("old", "new", {"adr/0003-fresh.md": "A"})), [])

    def test_accepted_adr_cannot_be_retired_or_change_status_in_isolation(self):
        errors = change["history_errors"]
        path = "adr/0001-example.md"
        def contents(rev, p):
            return "- Status: Accepted" if rev == "old" else "- Status: Superseded"
        with patch.dict(errors.__globals__, content=contents, git=lambda *args: path):
            deleted = list(errors("old", "new", {path: "D", "design/decision-log.md": "M"}))
            self.assertIn("Superseded", " ".join(deleted))
            changed = list(errors("old", "new", {path: "M"}))
            self.assertIn("route", " ".join(changed))
            self.assertEqual(list(errors("old", "new", {path: "M", "design/AGENTS.md": "M"})), [])

    def test_classification_of_new_adr_navigation_needs_explicit_review(self):
        levels = {level for level, _ in change["classify"]("README.md", "", "[Decision](adr/0010-why.md)")}
        self.assertIn("REVIEW", levels)

    def test_rule_ids_cannot_be_reactivated(self):
        errors = change["history_errors"]
        old = "### S01 Retired\n"
        with patch.dict(errors.__globals__, content=lambda rev, p: old if rev == "old" else "### S01 Reused\n"):
            self.assertIn("retired", " ".join(errors("old", "new", {"refactoring-review/lenses/structure.md": "M"})))

    def test_governance_requires_both_commit_fields(self):
        policy = change["commit_errors"]
        files = {"verification/static-policy.md": "M"}
        text = "docs: describe policy\n\nMUST: check visible text"
        with patch.dict(policy.__globals__, content=lambda *args: ""):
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

    def test_major_annotation_processor_version_requires_review(self):
        current = project["read"]("core/pom.xml")
        major = current.replace("<errorprone.version>2.", "<errorprone.version>3.")
        self.assertNotEqual(current, major)
        self.assertTrue(change["dependency_review"](current, major))

    def test_compiler_policy_is_enabled_for_pushes(self):
        workflow = project["config"](".github/workflows/ci.yml")
        commands = project["commands"](workflow["jobs"]["build"])
        invocations = [line for line in commands.splitlines() if "check-adopt-compile-contract.py" in line]
        self.assertTrue(invocations)
        self.assertTrue(all("--base" in line for line in invocations))

    def test_dependency_upgrade_classification(self):
        def model(version):
            return f"""<project><dependencies><dependency><groupId>g</groupId>
            <artifactId>lib</artifactId><version>{version}</version></dependency></dependencies></project>"""
        review = change["dependency_review"]
        self.assertFalse(review(model("1.0"), model("1.2")))
        self.assertTrue(review(model("1.0"), model("2.0")))
        self.assertTrue(review("<project/>", model("1.0")))

    def test_git_preflight_uses_committed_targets_and_an_ancestor(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder).resolve()
            def git(*args):
                return subprocess.run(["git", "-c", "user.name=Fixture", "-c", "user.email=test@example.org",
                                       "-c", "commit.gpgsign=false", *args], cwd=root, capture_output=True,
                                      text=True, check=True).stdout.strip()
            git("init", "-q")
            doc = root / "target.md"
            doc.write_text("## Title", encoding="utf-8")
            git("add", ".")
            git("commit", "-qm", "test: example")
            git("commit", "--allow-empty", "-qm", "test: other")
            other = git("rev-parse", "HEAD")
            git("checkout", "--detach", "HEAD^")
            doc.write_text('## Title <a id="title"></a>', encoding="utf-8")
            with patch.dict(change["git"].__globals__, ROOT=root):
                errors = change["markdown_errors"]("source.md", "", "[Heading](target.md#title)", "HEAD")
                self.assertIn("explicit heading", " ".join(errors))
                with patch.object(sys, "argv", ["check-change-policy", "--base", other]), \
                        redirect_stderr(io.StringIO()) as err, self.assertRaises(SystemExit):
                    change["main"]()
                self.assertIn("ancestor", err.getvalue())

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
