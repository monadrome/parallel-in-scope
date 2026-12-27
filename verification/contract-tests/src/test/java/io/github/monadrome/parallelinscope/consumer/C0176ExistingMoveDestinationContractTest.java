package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("C-0176")
class C0176ExistingMoveDestinationContractTest {
    private static final String SOURCE =
            "import org.junit.jupiter.api.Test;\nclass OldTest { @Test void retainedBehavior() {} }\n";
    private static final String OLD = "src/test/java/OldTest.java";
    private static final String NEW = "src/test/java/NewTest.java";

    @Test
    void aNewIdenticalDestinationIsAnOrdinaryMove(@TempDir Path root) throws Exception {
        check(root, false, SOURCE, 0);
    }

    @Test
    void anIdenticalDestinationThatAlreadyExistedCannotHideDeletion(@TempDir Path root) throws Exception {
        check(root, true, SOURCE, 1);
    }

    @Test
    void aLineEndingChangeCannotHideDeletion(@TempDir Path root) throws Exception {
        check(root, false, SOURCE.replace("\n", "\r\n"), 1);
    }

    private static void check(Path root, boolean existing, String moved, int expectedExit) throws Exception {
        Path checkout = Path.of(System.getProperty("basedir", "."), "..", "..")
                .toAbsolutePath()
                .normalize();
        Path base = root.resolve("base");
        Path head = root.resolve("head");
        for (Path tree : new Path[] {base, head}) {
            Files.createDirectories(tree.resolve(OLD).getParent());
            Path github = Files.createDirectories(tree.resolve(".github"));
            Files.copy(checkout.resolve(".github/CODEOWNERS"), github.resolve("CODEOWNERS"));
        }
        Files.writeString(base.resolve(OLD), SOURCE);
        if (existing) {
            Files.writeString(base.resolve(NEW), SOURCE);
        }
        Files.writeString(head.resolve(NEW), moved);

        Path checker = checkout.resolve("scripts/check-verification-integrity.py");
        Path log = root.resolve("findings");
        Process process = new ProcessBuilder(
                        "python3", checker.toString(), "--base-root", "base", "--head-root", "head")
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "integrity check timed out");
            String findings = Files.readString(log);
            assertEquals(expectedExit, process.exitValue(), findings);
            assertEquals(
                    expectedExit == 1, findings.lines().anyMatch(line -> line.startsWith(OLD + ": V1:")), findings);
        } finally {
            process.destroyForcibly();
        }
    }
}
