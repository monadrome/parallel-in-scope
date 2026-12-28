package io.github.monadrome.parallelinscope.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("C-0180")
class C0180SnapshotArtifactContractTest {
    private static final String COORDINATES =
            "<groupId>io.example</groupId><artifactId>artifact</artifactId>" + "<version>1.2.3-SNAPSHOT</version>";

    @Test
    void aDifferentArtifactBetweenTwoVersionsCannotHideADuplicate(@TempDir Path root) throws Exception {
        Path workflow = Path.of(System.getProperty("basedir", "."), "../../.github/workflows/snapshot.yml");
        Matcher block = Pattern.compile("(?m)^        id: gate\\n        run: \\|\\n((?:          .*\\n|\\n)+)")
                .matcher(Files.readString(workflow));
        assertTrue(block.find(), "expected an isolated snapshot decision");
        String gate = block.group(1).replaceAll("(?m)^          ", "");
        Files.writeString(
                root.resolve("pom.xml"),
                "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">" + COORDINATES + "</project>");
        stub(
                root,
                "mvn",
                "case \"$*\" in\n"
                        + "*project.version*) echo 1.2.3-SNAPSHOT ;;\n"
                        + "*project.groupId*) echo io.example ;;\n"
                        + "*project.artifactId*) echo artifact ;;\n"
                        + "*) exit 91 ;;\nesac");
        stub(root, "git", "echo 20261013000102");
        stub(
                root,
                "curl",
                "echo requested >> requests\n"
                        + "while [ \"$1\" != --output ]; do shift; done\ncp metadata \"$2\"\necho 200");

        String empty = "<classifier/>";
        String sources = "<classifier>sources</classifier>";
        check(root, gate, "", sources, true);
        check(root, gate, empty, sources, true);
        check(root, gate, "", "", false);
        check(root, gate, empty, empty, false);
        check(root, gate, "", empty, false);
        check(root, gate, empty, "", false);
        check(root, gate, sources, sources, false);
    }

    private static void stub(Path root, String command, String body) throws Exception {
        Files.writeString(root.resolve(command), "#!/bin/bash\nset -eu\n" + body + "\n");
    }

    private static String entry(String classifier, String extension, int build) {
        return "<snapshotVersion>" + classifier + "<extension>" + extension + "</extension>"
                + "<value>1.2.3-20261012.170000-" + build + "</value>"
                + "<updated>20261012170000</updated></snapshotVersion>";
    }

    private static void check(Path root, String gate, String first, String last, boolean eligible) throws Exception {
        Files.writeString(
                root.resolve("metadata"),
                "<metadata>" + COORDINATES
                        + "<versioning><lastUpdated>20261012173505</lastUpdated><snapshotVersions>"
                        + entry(first, "jar", 1) + entry("", "pom", 2) + entry(last, "jar", 3)
                        + "</snapshotVersions></versioning></metadata>");
        Path requests = Files.writeString(root.resolve("requests"), "");
        Path output = Files.writeString(root.resolve("output"), "");
        Path log = root.resolve("log");
        ProcessBuilder builder = new ProcessBuilder(
                        "/bin/bash",
                        "-c",
                        "mvn() { /bin/bash \"$DOUBLES/mvn\" \"$@\"; }\n"
                                + "git() { /bin/bash \"$DOUBLES/git\" \"$@\"; }\n"
                                + "curl() { /bin/bash \"$DOUBLES/curl\" \"$@\"; }\n" + gate)
                .directory(root.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        // A temporary directory may be mounted noexec or contain a PATH separator.
        builder.environment().remove("BASH_ENV");
        builder.environment().put("DOUBLES", root.toString());
        builder.environment().put("GITHUB_OUTPUT", output.toString());
        builder.environment().put("TMPDIR", root.toString());
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "snapshot decision timed out");
            String detail = first + " / " + last + "\n" + Files.readString(log);
            assertEquals(List.of("requested"), Files.readAllLines(requests), detail);
            if (eligible) {
                assertEquals(0, process.exitValue(), detail);
                assertEquals("publish=yes\n", Files.readString(output), detail);
            } else {
                assertNotEquals(0, process.exitValue(), detail);
                assertEquals("", Files.readString(output), detail);
            }
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "shell cleanup timed out");
            }
        }
    }
}
