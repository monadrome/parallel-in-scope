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
