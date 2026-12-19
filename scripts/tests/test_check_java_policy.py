"""Drive the compiler checker with disposable sources and real annotation type positions."""

from pathlib import Path
import subprocess
import tempfile
import unittest


class JavaPolicyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        output = tempfile.TemporaryDirectory()
        cls.addClassCleanup(output.cleanup)
        cls.classes = Path(output.name)
        cls.empty = cls.classes / "classpath"
        cls.empty.touch()
        script = Path(__file__).resolve().parents[1] / "CheckJavaPolicy.java"
        subprocess.run(["javac", "-proc:none", "-d", output.name, str(script)], check=True)
        for name, target in (("NullMarked", "PACKAGE"), ("Nullable", "TYPE_USE")):
            (cls.classes / f"{name}.java").write_text(f"""package org.jspecify.annotations;
                import java.lang.annotation.*;
                @Target(ElementType.{target}) public @interface {name} {{}}""", encoding="utf-8")
        (cls.classes / "LoggerFactory.java").write_text("""package org.slf4j;
            public class LoggerFactory {
                public static Logger getLogger(Class<?> owner) { return null; }
                public static Logger getLogger(String name) { return null; }
            }""", encoding="utf-8")
        (cls.classes / "Logger.java").write_text("""package org.slf4j;
            public interface Logger { void atInfo(); void info(String message); }""", encoding="utf-8")
        subprocess.run(["javac", "-proc:none", "-d", output.name, *cls.classes.glob("*.java")], check=True)
        cls.empty.write_text(output.name, encoding="utf-8")

    def setUp(self):
        base = tempfile.TemporaryDirectory()
        self.addCleanup(base.cleanup)
        self.root = Path(base.name)
        self.package = "io.github.monadrome.parallelinscope"
        self.src = self.root / "core/src/main/java" / self.package.replace(".", "/")
        self.src.mkdir(parents=True)
        self.info = self.src / "package-info.java"
        self.info.write_text(f"@org.jspecify.annotations.NullMarked package {self.package};", encoding="utf-8")

    def inspect(self, body, version="0.7.0"):
        file = self.src / "Example.java"
        file.write_text(f"package {self.package};\nimport org.jspecify.annotations.Nullable;\n"
                        "import org.slf4j.*;\n" + body, encoding="utf-8")
        return subprocess.run(["java", "-cp", self.classes, "CheckJavaPolicy", self.root, self.empty, version, "-"],
                              text=True, capture_output=True)

    def test_allowed_overrides_nested_types_and_logging(self):
        result = self.inspect("""class Example implements java.util.function.BooleanSupplier {
            static final Logger LOG = LoggerFactory.getLogger(Example.class);
            public boolean getAsBoolean() { return false; }
            @Nullable String field;
            void use() { java.util.List<@Nullable String> values = null; LOG.info("hi"); }
        }""")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_dependency_recorder_keeps_one_historical_logger(self):
        legacy = f'"{self.package}.ExecutorWaitGraph"'
        for owner, arguments, allowed in (
            ("ExecutorDependencyGraph", [legacy], True),
            ("ExecutorDependencyGraph", ["ExecutorDependencyGraph.class"], False),
            ("ExecutorDependencyGraph", ['"ExecutorWaitGraph"'], False),
            ("ExecutorDependencyGraph", [legacy, legacy], False),
            ("Example", [legacy], False),
        ):
            with self.subTest(owner=owner, arguments=arguments):
                fields = "".join(f"static final Logger LOG{i} = LoggerFactory.getLogger({arg});"
                                 for i, arg in enumerate(arguments))
                result = self.inspect(f"class {owner} {{ {fields} }}")
                if allowed:
                    self.assertEqual(result.returncode, 0, result.stderr)
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("getLogger", result.stderr)

    def test_rejected_annotations_accessor_and_logging(self):
        self.info.write_text(f"package {self.package};", encoding="utf-8")
        result = self.inspect("""/** @author example */
        class Example {
            static final Logger LOG = LoggerFactory.getLogger(String.class);
            /** @since 0.7 */
            private int getExample() { return 1; }
            void use() { @Nullable String local = null; LOG.atInfo(); }
        }""")
        self.assertEqual(result.returncode, 1)
        for message in ("@NullMarked", "AUTHOR", "SINCE", "bare accessor", "local variable",
                        "getLogger(Owner.class)", "classic SLF4J"):
            self.assertIn(message, result.stderr)

    def test_since_after_release_and_literal_tags(self):
        result = self.inspect('/** @since 1.0 */ class Example { String value = "@author"; }', "1.0.0")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_misplaced_source_and_missing_package_mark(self):
        sibling = self.src.parent / "Other.java"
        sibling.write_text("package outside; class Other {}", encoding="utf-8")
        result = self.inspect("class Example {}")
        self.assertIn("root package", result.stderr)
        self.info.unlink()
        self.assertIn("missing package-info.java", self.inspect("class Example {}").stderr)

    def test_constant_messages_and_unrelated_methods(self):
        body = """class Example {
            static final String REASON = "Bad reason.";
            void requireNonNull(String arg) {}
            void use() { requireNonNull(REASON); throw new IllegalArgumentException(REASON); }
        }"""
        self.assertIn("exception message", self.inspect(body).stderr)
        result = self.inspect(body.replace("Bad reason.", "bad reason"))
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_reject_snapshot_work_borrowed_shutdown_and_phase_wait(self):
        result = self.inspect("""
            class ExampleSnapshot { Runnable callback; }
            class ExecutorRuntime {
                java.util.concurrent.ExecutorService suppliedExecutor;
                void use() { suppliedExecutor.shutdown(); }
            }
            class ExecutionPhaseHintFuture {
                void phase(java.util.concurrent.CountDownLatch latch) throws Exception { latch.await(); }
            }""")
        for message in ("snapshot", "borrowed", "phase"):
            self.assertIn(message, result.stderr)
        result = self.inspect("""
            class ExampleSnapshot { Object value; }
            class Owned {
                java.util.concurrent.ExecutorService worker;
                void close() { worker.shutdown(); }
            }""")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_sibling_null_helper_does_not_hide_a_wildcard_import(self):
        result = self.inspect("""import static java.util.Objects.*;
            class Helper { void requireNonNull(Object input, String message) {} }
            class Example { String use(String arg) { return requireNonNull(arg); } }""")
        self.assertIn("Objects.requireNonNull", result.stderr)

    def test_numeric_constant_in_exception_message(self):
        result = self.inspect("""class Example {
            static final int LIMIT = 20;
            void use() { throw new IllegalArgumentException("Bad limit " + LIMIT + "."); }
        }""")
        self.assertIn("exception message", result.stderr)

    def test_resolve_public_documentation_and_nullable_api(self):
        result = self.inspect("""class Internal {}
            /** See {@link Internal} and {@link Missing}. */
            public class Example {}
            class GroupValues { public String valueAt(int index) { return ""; } }
            class TaskBatchResult { public java.util.concurrent.Future<?> result() { return null; } }
        """)
        for message in ("non-public", "unresolved", "nullable result", "live future"):
            self.assertIn(message, result.stderr)

    def test_demo_main_and_run_script_match_both_ways(self):
        demo = self.root / "demo/src/main/java/demo"
        demo.mkdir(parents=True)
        (demo / "Sample.java").write_text("package demo; public class Sample {"
                "public static void main(String... args) {} }", encoding="utf-8")
        script = self.root / "demo/scripts/run-demos.sh"
        script.parent.mkdir()
        script.write_text("# -Dexec.mainClass=demo.Sample\nmvn -Dexec.mainClass=demo.SampleOld\n", encoding="utf-8")
        result = self.inspect("class Example {}")
        self.assertIn("missing demo.Sample", result.stderr)
        self.assertIn("unknown demo.SampleOld", result.stderr)
        script.write_text('mvn "-Dexec.mainClass=demo.Sample"; mvn -Dexec.mainClass=demo.Other\n', encoding="utf-8")
        result = self.inspect("class Example {}")
        self.assertIn("unknown demo.Other", result.stderr)
        self.assertNotIn("missing demo.Sample", result.stderr)
        script.write_text("mvn -Dexec.mainClass=demo.Sample\n", encoding="utf-8")
        self.assertEqual(self.inspect("class Example {}").returncode, 0)
