"""Run the actual compiler analysis on independent source trees."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest


class OrphanReportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        output = tempfile.TemporaryDirectory()
        cls.addClassCleanup(output.cleanup)
        cls.classes = Path(output.name)
        cls.cp = cls.classes / "classpath"
        cls.cp.write_text(output.name, encoding="utf-8")
        script = Path(__file__).resolve().parents[1] / "ReportOrphans.java"
        subprocess.run(["javac", "-proc:none", "-d", output.name, script], check=True)

    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.head = Path(work.name) / "head"
        self.base = Path(work.name) / "base"

    def source(self, root, name, code, kind="main"):
        path = root / f"src/{kind}/java/sample/{name}.java"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("package sample;\n" + code, encoding="utf-8")

    def report(self, *base):
        return subprocess.run(["java", "-cp", self.classes, "ReportOrphans", self.head, self.cp, *base],
                              text=True, capture_output=True)

    def test_last_caller_disappears_in_another_file(self):
        for root, call in [(self.base, "Inspector.read();"), (self.head, "/* Inspector.read(); */")]:
            self.source(root, "Api", "public class Api { public void run() {" + call + "} }")
            self.source(root, "Inspector", """
                final class Inspector {
                    public static void read() { Helper.a(); }
                }
                class Helper { static void a() { b(); } static void b() { a(); } }
                class Old {}
            """)
        self.source(self.head, "Probe", "class Probe { void test() { Inspector.read(); } }", "test")
        self.source(self.head, "Added", "class Added {}")
        delta = self.report(self.base)
        self.assertEqual(delta.returncode, 0, delta.stderr)
        self.assertIn("[lost production path, test-only] sample.Inspector\n", delta.stdout)
        self.assertIn("[declared public] [lost production path, test-only] sample.Inspector#read()", delta.stdout)
        self.assertIn("[lost production path, test-only] sample.Helper#b()", delta.stdout)
        self.assertIn("[new declaration, unreferenced] sample.Added", delta.stdout)
        self.assertNotIn("sample.Old", delta.stdout)
        inventory = self.report()
        self.assertEqual(inventory.returncode, 0, inventory.stderr)
        self.assertIn("[inventory, unreferenced] sample.Old", inventory.stdout)
        self.assertNotIn("sample.Probe", inventory.stdout)

    def test_resolved_references_and_api_boundaries(self):
        self.source(self.head, "Api", """
            import static sample.Hidden.used;
            import static sample.Hidden.unused;
            public class Api {
                protected void entry() { used(); }
                public Runnable factory() { return Hidden::action; }
                public static class Inner { public void f() {} }
            }
            final class Hidden {
                static void used() {}
                static void used(int n) {}
                static void unused() {}
                static void action() {}
            }
        """)
        self.source(self.head, "Probe", "class Probe { void test() { Hidden.used(2); } }", "test")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("[inventory, test-only] sample.Hidden#used(int)", result.stdout)
        self.assertIn("[inventory, unreferenced] sample.Hidden#unused()", result.stdout)
        self.assertEqual(result.stdout.count("[inventory,"), 2)

    def test_access_describes_the_declaration_without_claiming_external_usage(self):
        self.source(self.head, "Api", """
            public class Api {
                public void entry() {}
                protected void callback() {}
                void samePackage() {}
                private void local() {}
            }
            class Hidden {
                public void exposed() {}
                protected void hook() {}
            }
        """)
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("External usage is unknown", result.stdout)
        for access, name in [
            ("package-private", "Api#samePackage()"),
            ("private", "Api#local()"),
            ("package-private", "Hidden"),
            ("public", "Hidden#exposed()"),
            ("protected", "Hidden#hook()"),
        ]:
            self.assertIn(f"[declared {access}] [inventory, unreferenced] sample.{name}\n", result.stdout)
        self.assertEqual(result.stdout.count("[inventory,"), 5)

    def test_local_bodies_and_virtual_dispatch_without_override_annotation(self):
        self.source(self.head, "Api", """
            public class Api {
                public void run() {
                    class Local { void start() { Work.perform(); } void other() {} }
                    new Local().start();
                    new Runnable() { public void run() { Work.perform(); } }.run();
                    Base action = new Child();
                    action.invoke();
                }
            }
            class Work { static void perform() {} }
            abstract class Base { abstract void invoke(); }
            class Child extends Base { void invoke() {} }
        """)
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("[inventory,", result.stdout)

    def test_test_type_cannot_shadow_a_production_import(self):
        self.source(self.head, "Api", "import java.util.*; public class Api { List<String> items; }")
        self.source(self.head, "List", "class List {}", "test")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("[inventory,", result.stdout)

    def test_indirect_override_across_packages(self):
        self.source(self.head, "Base", "public class Base { void hook() {} public void run() { hook(); } }")
        middle = self.head / "src/main/java/other/Middle.java"
        middle.parent.mkdir()
        middle.write_text("package other; public class Middle extends sample.Base {}", encoding="utf-8")
        self.source(self.head, "Api", """
            public class Api { public void run() { new Child().run(); } }
            class Child extends other.Middle { @Override void hook() {} }
        """)
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("[inventory,", result.stdout)

    def test_source_entry_points_and_inherited_import(self):
        self.source(self.head, "App", """
            class App { public static void main(String[] args) {} }
            class Parent { static void work() {} }
            class Facade extends Parent {}
            @interface InternalTag {}
        """)
        self.source(self.head, "Api", """
            import static sample.Facade.work;
            public class Api { public void use() { work(); } }
        """)
        package = self.head / "src/main/java/sample/package-info.java"
        package.write_text("@sample.InternalTag package sample;", encoding="utf-8")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("[inventory,", result.stdout)

    def test_baseline_consumer_uses_prior_library_api(self):
        outputs = []
        for root, method in [(self.head, "current"), (self.base, "prior")]:
            self.source(root, "Client", "public class Client { public void run() { Library." + method + "(); } }")
            source = root / "Library.java"
            source.write_text("package sample; public class Library { public static void " + method + "() {} }",
                              encoding="utf-8")
            output = root / "io/github/monadrome/parallel-in-scope/1/parallel-in-scope-1.jar"
            subprocess.run(["javac", "-proc:none", "-d", output, source], check=True)
            outputs.append(output)
        self.cp = self.head / "classpath"
        self.cp.write_text(str(outputs[0]), encoding="utf-8")
        result = self.report(self.base, outputs[1])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("lost production path", result.stdout)

    def test_same_named_test_helper_is_not_a_reference_to_production(self):
        for kind in ("main", "test"):
            self.source(self.head, "Helper", "class Helper { static void work() {} }", kind)
        self.source(self.head, "Probe", "class Probe { void run() { Helper.work(); } }", "test")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("[inventory, unreferenced] sample.Helper\n", result.stdout)
        self.assertIn("[inventory, unreferenced] sample.Helper#work()", result.stdout)

    def test_new_core_class_cannot_shadow_a_prior_dependency(self):
        current = self.head / "io/github/monadrome/parallel-in-scope/1/parallel-in-scope-1.jar"
        dependency = self.base / "dependency"
        prior = self.base / "prior-core"
        prior.mkdir(parents=True)
        for root, method, classes in [(self.head, "current", current), (self.base, "prior", dependency)]:
            self.source(root, "Client", "public class Client { public void run() { Shared." + method + "(); } }")
            source = root / "Shared.java"
            source.write_text("package sample; public class Shared { public static void " + method + "() {} }",
                              encoding="utf-8")
            subprocess.run(["javac", "-proc:none", "-d", classes, source], check=True)
        self.cp = self.head / "classpath"
        self.cp.write_text(os.pathsep.join(map(str, (current, dependency))), encoding="utf-8")
        result = self.report(self.base, prior)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("lost production path", result.stdout)

    def test_generated_test_enum_method_belongs_to_its_source_owner(self):
        self.source(self.head, "Helper", "class Helper { static Helper[] values() { return null; } }")
        self.source(self.head, "Helper", "enum Helper { A }", "test")
        self.source(self.head, "Probe", "class Probe { void run() { Helper.values(); } }", "test")
        result = self.report()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("[inventory, unreferenced] sample.Helper#values()", result.stdout)

    def test_resolution_error_is_not_a_clean_report(self):
        self.source(self.head, "Broken", "class Broken { Unknown missing; }")
        result = self.report()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Unknown", result.stderr)
        self.assertNotIn("Orphan candidates", result.stdout)
