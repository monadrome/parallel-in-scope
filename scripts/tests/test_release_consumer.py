"""Exercise Java 8 consumer checks for release tags and the public repository offline."""

import hashlib
import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/release.yml"
BLOCK = re.compile(r"^      - name: Verify Java 8 consumers\n        run: \|\n((?:          .*\n|\n)+)", re.MULTILINE)
[VERIFY] = [textwrap.dedent(block) for block in BLOCK.findall(WORKFLOW.read_text(encoding="utf-8"))]


class ReleaseConsumerTest(unittest.TestCase):
    def test_published_consumer_probe(self):
        probe = Path(__file__).resolve().parents[1] / "test-verify-maven-central.sh"
        result = subprocess.run(["bash", str(probe)], capture_output=True, text=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_original_checksum_cannot_approve_a_different_or_missing_loaded_jar(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            artifact = root / "core/target/parallel-in-scope-1.2.3.jar"
            artifact.parent.mkdir(parents=True)
            artifact.write_bytes(b"checkout")
            installed = root / "installed.jar"
            installed.write_bytes(artifact.read_bytes())
            digest = hashlib.sha256(installed.read_bytes()).hexdigest()
            (root / "installed.sha256").write_text(f"{digest}  {installed}\n", encoding="utf-8")
            # The Linux runner has sha256sum. Keep the fixture portable to macOS.
            checksum = root / "sha256sum"
            checksum.write_text(textwrap.dedent("""\
                #!/usr/bin/env python3
                import hashlib
                import sys
                from pathlib import Path

                flag, manifest = sys.argv[1:]
                expected, file = Path(manifest).read_text().rstrip().split("  ", 1)
                actual = hashlib.sha256(Path(file).read_bytes()).hexdigest()
                sys.exit(0 if flag == "--check" and actual == expected else 1)
            """), encoding="utf-8")
            checksum.chmod(0o700)
            consumer = root / "verification/maven-central-consumer"
            (consumer / "src/test/java").mkdir(parents=True)
            (consumer / "pom.xml").touch()
            mvn = root / "mvn"
            mvn.write_text(textwrap.dedent("""\
                #!/bin/bash
                for arg in "$@"; do
                  case "$arg" in
                    -Dloaded.jar=*)
                      if [ "$LOADED" != missing ]; then printf '%s' "$LOADED" > "${arg#*=}"; fi ;;
                    demo) touch demo-ran ;;
                  esac
                done
                exit 0
            """), encoding="utf-8")
            mvn.chmod(0o700)
            marker = root / "demo-ran"
            for loaded, intact in [("other", True), ("missing", True), ("checkout", True), ("checkout", False)]:
                with self.subTest(loaded=loaded, intact=intact):
                    installed.write_bytes(artifact.read_bytes() if intact else b"changed")
                    marker.unlink(missing_ok=True)
                    env = dict(os.environ, PATH=str(root) + os.pathsep + os.environ["PATH"], LOADED=loaded,
                               GITHUB_WORKSPACE=tmp, RUNNER_TEMP=tmp, TMPDIR=tmp, LIBRARY_VERSION="1.2.3")
                    result = subprocess.run(["bash", "-eo", "pipefail", "-c", VERIFY], cwd=root, env=env,
                                            text=True, capture_output=True, timeout=10)
                    expected = intact and loaded == "checkout"
                    self.assertEqual(result.returncode == 0, expected, result.stdout + result.stderr)
                    self.assertEqual(marker.exists(), expected)
            self.assertEqual(list((consumer / "src/test/java").iterdir()), [])
