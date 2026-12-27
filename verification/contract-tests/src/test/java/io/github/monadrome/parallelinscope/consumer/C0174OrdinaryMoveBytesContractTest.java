package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("C-0174")
class C0174OrdinaryMoveBytesContractTest {
    private static final String SOURCE = "package p;\r\nclass SampleTest {\r\n    @Test\r\n"
            + "    void present() { assertNotNull(object); }\r\n}\r\n";

    @Test
    void ordinaryMoveRequiresByteIdentityIncludingLineEndings(@TempDir Path directory) throws Exception {
        assertFalse(reportsDeletion(directory.resolve("exact"), SOURCE));
        assertTrue(reportsDeletion(directory.resolve("converted"), SOURCE.replace("\r\n", "\n")));
    }

    private static boolean reportsDeletion(Path root, String destination) throws Exception {
        Path original = root.resolve("base/src/test/java/p/SampleTest.java");
        Path moved = root.resolve("head/src/test/java/q/RenamedTest.java");
        Files.createDirectories(original.getParent());
        Files.createDirectories(moved.getParent());
        Files.writeString(original, SOURCE);
        Files.writeString(moved, destination);

        Path checker = Path.of(
                        System.getProperty("basedir", "."), "..", "..", "scripts", "check-verification-integrity.py")
                .toAbsolutePath()
                .normalize();
        Path log = root.resolve("output");
        Process process = new ProcessBuilder(
                        "python3", checker.toString(), "--base-root", "base", "--head-root", "head")
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "verification integrity check timed out");
            String findings = Files.readString(log);
            // Each fixture omits CODEOWNERS. V6 alone cannot establish whether the move passed.
            assertEquals(1, process.exitValue(), findings);
            return findings.lines().anyMatch(line -> line.startsWith("src/test/java/p/SampleTest.java: V1:"));
        } finally {
            process.destroyForcibly();
        }
    }
}
