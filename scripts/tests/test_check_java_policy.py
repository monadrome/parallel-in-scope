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

    def inspect_worker(self, body, declarations=""):
        tests = self.root / "core/src/test/java"
        tests.mkdir(parents=True)
        for package, methods in (
            ("org.junit.jupiter.api", "public static void assertTrue(boolean done) {}"),
            ("org.assertj.core.api", """
                public static Assertions assertThat(boolean done) { return null; }
                public void isTrue() {}
                public void isFalse() {}
            """),
        ):
            folder = tests / package.replace(".", "/")
            folder.mkdir(parents=True)
            (folder / "Assertions.java").write_text(
                f"package {package}; public class Assertions {{ {methods} }}", encoding="utf-8")
        (tests / "org/assertj/core/api/AssertionsForClassTypes.java").write_text("""
            package org.assertj.core.api;
            public class AssertionsForClassTypes {
                public static Assertions assertThat(boolean done) { return null; }
            }
        """, encoding="utf-8")
        (tests / "WorkerTest.java").write_text("""
            import java.util.concurrent.*;
            import java.util.concurrent.atomic.AtomicReference;
            import static org.junit.jupiter.api.Assertions.assertTrue;
            import static org.assertj.core.api.Assertions.assertThat;
            class Other { static void assertTrue(boolean value) {} }
            class WorkerTest {
        """ + declarations + """
                void read(Thread worker, FutureTask<Integer> result, Future<?> other) throws Exception {
        """ + body + """
                }
                Object separate(Future<?> result) throws Exception { return result.get(); }
            }
        """, encoding="utf-8")
        return self.inspect("class Example {}")

    def test_requires_positive_completion_check_after_worker_join(self):
        result = self.inspect_worker("""
            worker.join(5000);
            assertThat(worker.isAlive()).isFalse();
            result.get();
            assertTrue(other.isDone());
            result.get();
            Other.assertTrue(result.isDone());
            result.get();
            assertThat(result.isDone()).isFalse();
            result.get();
            assertTrue(result.isDone());
            result = new FutureTask<>(() -> 2);
            result.get();
        """)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 5, result.stderr)
        self.assertNotEqual(result.returncode, 0)

    def test_join_in_finally_precedes_outer_read(self):
        result = self.inspect_worker("""
            try { worker.start(); } finally { worker.join(5000); }
            if (!worker.isAlive()) { other.get(); }
        """)
        self.assertIn("unbounded Future.get() after Thread.join()", result.stderr)
        self.assertNotEqual(result.returncode, 0)

    def test_nested_finally_join_reaches_the_outer_statement_list(self):
        result = self.inspect_worker("""
            try { worker.start(); } finally {
                try { } finally { worker.join(5000); }
            }
            result.get();
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("unbounded Future.get() after Thread.join()", result.stderr)

    def test_assertj_class_type_factory_also_checks_completion(self):
        result = self.inspect_worker("""
            worker.join(50);
            org.assertj.core.api.AssertionsForClassTypes.assertThat(result.isDone()).isTrue();
            result.get();
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_allows_checked_bounded_and_unrelated_reads(self):
        result = self.inspect_worker("""
            Callable<?> futureWork = () -> { worker.join(); return null; };
            CompletableFuture.completedFuture(1).join();
            other.get();
            worker.join();
            new AtomicReference<Integer>().get();
            other.get(1, TimeUnit.SECONDS);
            assertTrue(other.isDone());
            other.get();
            assertThat(result.isDone()).isTrue();
            int value = result.get();
            Callable<?> deferred = () -> other.get();
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_join_operands_execute_before_that_join(self):
        result = self.inspect_worker("", """
            void first(Future<Thread> worker, Future<Long> timeout) throws Exception {
                worker.get().join(timeout.get());
            }
            void next(Thread worker, Future<Long> timeout) throws Exception {
                worker.join();
                worker.join(timeout.get());
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 1, result.stderr)

    def test_inherited_waits_without_explicit_receivers(self):
        result = self.inspect_worker("", """
            class Worker extends Thread {
                Object read(Future<?> result) throws Exception {
                    join(50);
                    return result.get();
                }
            }
            abstract class Job implements Future<Integer> {
                int read(Thread worker) throws Exception {
                    worker.join(50);
                    return get();
                }
            }
            Object get() { return null; }
            Object unrelated(Thread worker) throws Exception {
                worker.join();
                return get();
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 2, result.stderr)

    def test_implicit_receiver_can_supply_a_future_bound_missing_from_the_declaring_class(self):
        result = self.inspect_worker("", """
            class Base {
                private final FutureTask<Integer> pending = new FutureTask<>(() -> 1);
                public Integer get() throws InterruptedException, ExecutionException {
                    return pending.get();
                }
            }
            abstract class Job extends Base implements Future<Integer> {
                void read(Thread worker) throws Exception {
                    worker.join();
                    get();
                    this.get();
                    super.get();
                }
                class Nested {
                    Integer read(Thread worker) throws Exception {
                        worker.join();
                        Job.super.get();
                        return get();
                    }
                }
                class Unrelated extends Base {
                    Integer read(Thread worker) throws Exception {
                        worker.join();
                        super.get();
                        return get();
                    }
                }
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 5, result.stderr)

    def test_join_and_assertions_apply_in_their_own_switch_group(self):
        result = self.inspect_worker("""
            switch (worker.getPriority()) {
                case 1: worker.join(); result.get(); break;
                case 2: other.get(); break;
                default:
                    try { worker.start(); } finally { worker.join(); }
                    result.get();
            }
            worker.join();
            switch (worker.getPriority()) {
                case 1: assertTrue(result.isDone()); result.get(); break;
                default: break;
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 2, result.stderr)

    def test_parentheses_preserve_the_checked_variable(self):
        result = self.inspect_worker("""
            worker.join();
            assertTrue(((result).isDone()));
            ((result)).get();
            (assertThat(((other).isDone()))).isTrue();
            (other).get();
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_labels_preserve_statement_order_after_finally(self):
        result = self.inspect_worker("""
            cleanup: try { if (worker.isAlive()) break cleanup; } finally { worker.join(50); }
            result.get();
            checked: assertTrue(other.isDone());
            other.get();
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 1, result.stderr)

    def test_declarators_in_one_statement_share_the_preceding_assertion(self):
        result = self.inspect_worker("""
            worker.join();
            assertTrue(result.isDone());
            int first = 1, second = 2, actual = result.get();
            assertTrue(result.isDone());
            int separate = 1;
            int unchecked = result.get();
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 1, result.stderr)

    def test_assertion_can_check_a_catch_parameter(self):
        result = self.inspect_worker("", """
            abstract class Failure extends Exception implements Future<Integer> {}
            void read(Thread worker, Failure failure) throws Exception {
                try { throw failure; } catch (Failure caught) {
                    worker.join(50);
                    assertTrue(caught.isDone());
                    caught.get();
                    assertTrue(failure.isDone());
                    caught.get();
                }
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 1, result.stderr)

    def test_secondary_future_bound_still_requires_completion(self):
        result = self.inspect_worker("", """
            <T extends Runnable & Future<Integer>> void consume(Thread worker, T task) throws Exception {
                worker.join();
                task.get();
                assertTrue(task.isDone());
                task.get();
            }
        """)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stderr.count("unbounded Future.get() after Thread.join()"), 1, result.stderr)

    def test_java_11_test_api_can_define_its_own_state(self):
        result = self.inspect_worker("", "interface Job extends Future<Integer> { String state(); }")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_allows_assertion_on_resource_variable(self):
        result = self.inspect_worker("""
            try (Job job = open()) {
                worker.join();
                assertTrue(job.isDone());
                job.get();
            }
        """, """
            interface Job extends Future<Integer>, AutoCloseable {}
            Job open() { return null; }
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_grant_lifetime_is_a_scope_setting_only(self):
        allowed = self.inspect("""
            interface ScopeStart { void binding(); void inheritOnly(); void revokeBindingsOnClose(); }
            final class TaskOptions {
                public void baseContext() {}
                public void inheritAll() {}
                public void inheritNone() {}
                public void inheritExcept() {}
            }
        """)
        self.assertEqual(allowed.returncode, 0, allowed.stderr)
        rejected = self.inspect("""
            final class TaskOptions { public void revokeBindingsOnClose() {} }
            interface ScopeStart { void selectInputs(); }
            interface GroupStep { void binding(); }
        """)
        self.assertNotEqual(rejected.returncode, 0)
        for diagnostic in ("unexpected task option", "unexpected shared scope setting selectInputs", "invalid group stage"):
            self.assertIn(diagnostic, rejected.stderr)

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

    def test_execution_dependencies_resolve_owners_and_member_references(self):
        result = self.inspect("""
            import static io.github.monadrome.parallelinscope.TaskGroup.start;
            class TaskGroup {
                static void start() {}
                class Member { SlidingWindowSubmitter window; TaskBatchResult result; }
                Runnable call(Par par) { return par::map; }
            }
            class TaskGroupPreparation { TaskBatch batch; }
            class TaskGroupFreezer { TaskBatchResult result; }
            class SlidingWindowSubmitter {}
            class GroupStep {}
            class Par { void map() {} GroupStep stage; }
            class TaskBatchResult {}
            class ParRuntime { void group() {} }
            class TaskBatch { void begin(ParRuntime runtime) { start(); runtime.group(); } }
            class GroupDraft { static class Step {} }
            class TaskSubmissions { GroupDraft.Step stage; }
            class ScopedCallable { io.github.monadrome.parallelinscope.TaskBatch batch; }
            class ExecutionPhaseHintFuture { void submit(Par par) { par.map(); } }
        """)
        self.assertEqual(result.returncode, 1, result.stderr)
        for edge in ("TaskGroup -> SlidingWindowSubmitter", "TaskGroup -> Par.map",
                     "TaskGroupPreparation -> TaskBatch", "TaskGroupFreezer -> TaskBatchResult",
                     "TaskGroup -> TaskBatchResult", "TaskBatch -> ParRuntime.group", "Par -> GroupStep",
                     "TaskBatch -> TaskGroup", "TaskSubmissions -> GroupDraft",
                     "ScopedCallable -> TaskBatch", "ExecutionPhaseHintFuture -> Par.map"):
            self.assertIn(edge, result.stderr)

    def test_group_phases_can_share_member_state(self):
        result = self.inspect("""
            class TaskGroup { static class MemberState {} }
            class TaskGroupPreparation { TaskGroup.MemberState member; }
            class TaskGroupFreezer { TaskGroup.MemberState member; }
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_adoption_and_convergence_belong_to_the_group(self):
        result = self.inspect("""
            class AdoptedSource { void connect() {} }
            class TaskSubmissions { void submit(AdoptedSource source) { source.connect(); } }
            class TaskGroupReport { int termination() { return 0; } }
            class TaskBatch { int finish(TaskGroupReport report) { return report.termination(); } }
        """)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("TaskSubmissions -> AdoptedSource", result.stderr)
        self.assertIn("TaskBatch -> TaskGroupReport", result.stderr)

    def test_preparation_may_call_frozen_result_helpers(self):
        result = self.inspect("""
            class TaskBatchResult { static int count() { return 1; } }
            class TaskGroupResult { static int count() { return 2; } }
            class TaskSubmissions { int count() { return TaskBatchResult.count(); } }
            class ScopedCallable { int count() { return TaskGroupResult.count(); } }
            class ExecutionPhaseHintFuture {
                java.util.function.IntSupplier batch = TaskBatchResult::count;
                java.util.function.IntSupplier group = TaskGroupResult::count;
            }
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_runtime_group_methods_cannot_delegate_to_batch_execution(self):
        result = self.inspect("""
            class Par { void batch() {} }
            class TaskBatch {}
            class BatchDraft {}
            interface MappedBatch {}
            class ParRuntime {
                void submitPreparedGroup(Par par) { par.batch(); }
                Runnable group(Par par) { return () -> par.batch(); }
                void groupInheriting() { class Local { TaskBatch lookup() { return null; } } }
                MappedBatch groupDraft() { return null; }
                void groupDraftInheriting() { new Object() { BatchDraft batch; }; }
            }
        """)
        self.assertEqual(result.returncode, 1, result.stderr)
        for edge in ("submitPreparedGroup -> Par.batch", "group -> Par.batch",
                     "groupInheriting -> TaskBatch", "groupDraft -> MappedBatch",
                     "groupDraftInheriting -> BatchDraft"):
            self.assertIn("ParRuntime." + edge, result.stderr)

    def test_bound_batch_references_keep_their_group_owner(self):
        reference = "Runnable call = par::batch;"
        owners = (
            ("AdoptedSource", "connect", reference),
            ("ParRuntime", "group", reference),
            ("ParRuntime", "groupInheriting", "class Local { Runnable call = par::batch; }"),
            ("ParRuntime", "groupInheriting", "class Local { Runnable lookup() { return par::batch; } }"),
            ("ParRuntime", "groupDraft", "Runnable outer = () -> { Runnable call = par::batch; };"),
            ("ParRuntime", "groupDraftInheriting", reference),
            ("ParRuntime", "submitPreparedGroup", reference),
        )
        # Separate compilations keep swapped owner diagnostics from satisfying each other.
        for owner, method, body in owners:
            with self.subTest(owner=owner, method=method, body=body):
                result = self.inspect("class Par { void batch() {} }\n"
                                      f"class {owner} {{ void {method}(Par par) {{ {body} }} }}")
                self.assertEqual(result.returncode, 1, result.stderr)
                source = f"{owner}.{method}" if owner == "ParRuntime" else owner
                self.assertIn(f"{source} -> Par.batch", result.stderr)

    def test_runtime_shared_services_and_nested_names_stay_outside_group_methods(self):
        result = self.inspect("""
            class TaskBatch {}
            class ParRuntime {
                TaskBatch shared() { return null; }
                class Other { TaskBatch submitPreparedGroup() { return null; } }
                void service() { class Local { TaskBatch group() { return null; } } }
            }
        """)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_execution_dependencies_allow_shared_kernel_and_unrelated_symbols(self):
        result = self.inspect("""
            class Par { String id() { return ""; } }
            class Unrelated { static class TaskGroup {} static class BatchDraft {} }
            class TaskSubmissions {
                Unrelated.TaskGroup shadow;
                Unrelated.BatchDraft draft;
                int size(Object[] values) { return values.length; }
            }
            class TaskGroup {
                TaskSubmissions kernel;
                String use(Par par) { return par.id(); }
                void batch() {}
                Runnable call() { return this::batch; }
            }
            class TaskBatch { TaskSubmissions kernel; }
            class CancellationToken { QuorumRace race; }
            class QuorumRace {}
            class TaskBatchResult { static int count() { return 1; } }
            class TaskGroupResult { int count() { return TaskBatchResult.count(); } }
        """)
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
