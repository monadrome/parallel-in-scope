package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("C-0181")
class C0181ConsumerRetryContractTest {
    @Test
    void successfulAttemptConfirmsJavaEightEvenAfterAFailedBuild(@TempDir Path root) throws Exception {
        Path probe = Path.of(System.getProperty("basedir", "."), "../../scripts/verify-maven-central.sh")
                .toAbsolutePath()
                .normalize();
        Files.writeString(
                root.resolve("mvn"),
                "#!/bin/bash\nset -eu\n"
                        + "echo mvn >> calls\n"
                        + "runtime=$LAST\nstatus=0\n"
                        + "if [ \"$FIRST\" != success ] && [ \"$(wc -l < calls)\" -eq 1 ]; then\n"
                        + "  runtime=$FIRST\n  status=1\nfi\n"
                        + "for arg in \"$@\"; do\n"
                        + "  case \"$arg\" in\n"
                        + "    -Dparallel-in-scope.runtimeReport=*)\n"
                        + "      if [ \"$runtime\" != missing ]; then printf %s \"$runtime\" > \"${arg#*=}\"; fi ;;\n"
                        + "  esac\ndone\nexit \"$status\"\n");
        for (String first : List.of("success", "missing", "17", "1.8")) {
            check(root, probe, first, "1.8", 0);
        }
        check(root, probe, "1.8", "17", 1);
        check(root, probe, "1.8", "missing", 1);
    }

    private static void check(Path root, Path probe, String first, String last, int expected) throws Exception {
        Path calls = Files.writeString(root.resolve("calls"), "");
        Path log = root.resolve("log");
        ProcessBuilder builder = new ProcessBuilder(
                        "/bin/bash",
                        "-c",
                        "mvn() { /bin/bash \"$DOUBLES/mvn\" \"$@\"; }\n"
                                + "sleep() { :; }\n"
                                + "source \"$1\" 1.2.3-SNAPSHOT",
                        "consumer-probe",
                        probe.toString())
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        // A temporary directory may be mounted noexec or contain a PATH separator.
        builder.environment().remove("BASH_ENV");
        builder.environment().put("DOUBLES", root.toString());
        builder.environment().put("TMPDIR", root.toString());
        builder.environment().put("FIRST", first);
        builder.environment().put("LAST", last);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "consumer probe timed out");
            String detail = first + " / " + last + "\n" + Files.readString(log);
            assertEquals(expected, process.exitValue(), detail);
            if (expected != 0) {
                assertTrue(detail.contains("Java 8"), detail);
            }
            assertEquals(
                    first.equals("success") ? 1 : 2, Files.readAllLines(calls).size(), detail);
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "shell cleanup timed out");
            }
        }
    }
}
