"""Run the Snapshot decision step offline. No credentials, build, or deployment."""

import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/snapshot.yml"
# Extract only this literal block. Refuse a changed step shape instead of running
# any other workflow step or requiring the site dependencies for script tests.
BLOCK = re.compile(r"^        id: gate\n        run: \|\n((?:          .*\n|\n)+)", re.MULTILINE)
[GATE] = [textwrap.dedent(block) for block in BLOCK.findall(WORKFLOW.read_text(encoding="utf-8"))]
VERSION = "1.2.3-SNAPSHOT"
METADATA = """<metadata modelVersion="1.1.0">
  <groupId>io.github.monadrome</groupId>
  <artifactId>parallel-in-scope-parent</artifactId>
  <versioning><lastUpdated>{stamp}</lastUpdated></versioning>
  <version>{version}</version>
</metadata>"""


class SnapshotGateTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        (self.root / "pom.xml").write_text(
            '<project xmlns="http://maven.apache.org/POM/4.0.0">'
            '<groupId>io.github.monadrome</groupId><artifactId>parallel-in-scope-parent</artifactId>'
            f'<version>{VERSION}</version></project>', encoding="utf-8")
        self.stub("mvn", """
            case "$*" in
              *expression=project.version*) echo "$VERSION" ;;
              *expression=project.groupId*) echo "$GROUP_ID" ;;
              *expression=project.artifactId*) echo "$ARTIFACT_ID" ;;
              *) exit 98 ;;
            esac
        """)
        self.stub("git", 'test "$TZ" = UTC && echo 20261218000001')
        self.stub("curl", """
            touch requested
            out=/dev/stdout
            while [ "$#" -gt 1 ]; do
              case "$1" in
                --output|-o) out="$2"; shift ;;
                --write-out|-w) shift ;;
              esac
              shift
            done
            test "$1" = "https://central.sonatype.com/repository/maven-snapshots/${GROUP_ID//.//}/$ARTIFACT_ID/$VERSION/maven-metadata.xml" || exit 97
            printf '%s' "$BODY" > "$out"
            printf '%s' "$STATUS"
            exit "$CURL_EXIT"
        """)

    def stub(self, name, source):
        path = self.root / name
        path.write_text("#!/bin/bash\n" + textwrap.dedent(source), encoding="utf-8")
        path.chmod(0o700)

    def check_gate(self, expected, *, status=200, body="", curl_exit=0, version=VERSION,
                   group="io.github.monadrome", artifact="parallel-in-scope-parent"):
        output = self.root / "output"
        output.write_text("", encoding="utf-8")
        env = dict(os.environ, PATH=str(self.root) + os.pathsep + os.environ["PATH"],
                   GITHUB_OUTPUT=str(output), VERSION=version, BODY=body,
                   GROUP_ID=group, ARTIFACT_ID=artifact, STATUS=str(status), CURL_EXIT=str(curl_exit))
        result = subprocess.run(["bash", "-c", GATE], cwd=self.root, env=env,
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(result.returncode == 0, expected is not None, result.stdout + result.stderr)
        self.assertEqual(output.read_text(encoding="utf-8"), "" if expected is None else f"publish={expected}\n")

    def test_only_a_later_utc_day_can_republish(self):
        for stamp, decision in [("20261217235959", "yes"), ("20261218000000", "no"),
                                ("20261218235959", "no"), ("20261219000000", "no")]:
            with self.subTest(stamp=stamp):
                self.check_gate(decision, body=METADATA.format(stamp=stamp, version=VERSION))

    def test_invalid_lookup_coordinates_stop_before_requesting_a_404(self):
        for change in ({"group": "diagnostic output"}, {"group": "other.group"}, {"artifact": ""},
                       {"artifact": "wrong-parent"}, {"version": "1.2.4-SNAPSHOT"},
                       {"version": "unexpected/1.2.3-SNAPSHOT"}):
            with self.subTest(change=change):
                self.check_gate(None, status=404, **change)
                self.assertFalse((self.root / "requested").exists())

    def test_first_publication_requires_confirmed_absence(self):
        self.check_gate("yes", status=404, body="Not found")
        for status, curl_exit in [(0, 28), (200, 18), (404, 18), (301, 0), (401, 0), (403, 0), (429, 0), (503, 0)]:
            with self.subTest(status=status, curl_exit=curl_exit):
                self.check_gate(None, status=status, body=METADATA.format(stamp="20261217235959", version=VERSION),
                                curl_exit=curl_exit)

    def test_invalid_metadata_cannot_authorize_publication(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        for body in ["", "<metadata/>", valid[:-1], valid.replace("20261217", "20260230"),
                     valid.replace("monadrome", "wrong"), valid.replace("-parent", "-different"),
                     valid.replace("lastUpdated", "updated"), valid.replace("235959", "245959"),
                     valid.replace("235959", "2359590"), valid.replace(VERSION, "0.1.0-SNAPSHOT"),
                     valid.replace("</versioning>", "<lastUpdated>20261219000000</lastUpdated></versioning>")]:
            with self.subTest(body=body):
                self.check_gate(None, body=body)

    def test_only_single_scalar_values_can_authorize_publication(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        for field in ["lastUpdated", "artifactId", "groupId", "version"]:
            with self.subTest(field=field):
                self.check_gate(None, body=valid.replace(f"</{field}>", f"<extra/>junk</{field}>"))
        self.check_gate(None, body=valid.replace("</versioning>", "</versioning><versioning/>"))

    def test_metadata_containers_reject_unexpected_text(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        for marker in ['<metadata modelVersion="1.1.0">', "</groupId>", "</version>",
                       "<versioning>", "</lastUpdated>"]:
            with self.subTest(marker=marker):
                self.check_gate(None, body=valid.replace(marker, marker + "incomplete"))

    def test_nested_publication_fields_cannot_be_ignored(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        later = "<lastUpdated>20261219000000</lastUpdated>"
        for extra in (f"<versioning>{later}</versioning>", f"<snapshot>{later}</snapshot>",
                      f"<snapshotVersions><snapshotVersion>{later}</snapshotVersion></snapshotVersions>",
                      "<groupId>another.group</groupId>", "<snapshot/><snapshot/>"):
            with self.subTest(extra=extra):
                self.check_gate(None, body=valid.replace("</versioning>", extra + "</versioning>"))
        self.check_gate(None, body=valid.replace("</metadata>", later + "</metadata>"))

    def test_matching_publication_with_multiple_artifacts_is_valid(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        artifact = "<snapshotVersion><extension>{}</extension><updated>20261217235959</updated></snapshotVersion>"
        details = ("<snapshot><timestamp>20261217.235959</timestamp><buildNumber>3</buildNumber></snapshot>"
                   "<snapshotVersions>" + artifact.format("pom") + artifact.format("jar") + "</snapshotVersions>")
        self.check_gate("yes", body=valid.replace("</versioning>", details + "</versioning>"))

    def test_explicit_positive_build_number_preserves_the_utc_day_decision(self):
        for stamp, decision in [("20261217235959", "yes"), ("20261218000000", "no")]:
            valid = METADATA.format(stamp=stamp, version=VERSION)
            build = "<snapshot><buildNumber>+1</buildNumber></snapshot>"
            self.check_gate(decision, body=valid.replace("</versioning>", build + "</versioning>"))

    def test_malformed_build_fields_cannot_authorize_another_publication(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        for field in ("<buildNumber>unknown</buildNumber>", "<buildNumber>2147483648</buildNumber>",
                      "<buildNumber>+2147483648</buildNumber>", "<buildNumber>-1</buildNumber>",
                      "<timestamp>20260230.120000</timestamp>", "<timestamp>20261217.240000</timestamp>",
                      "<localCopy>unknown</localCopy>"):
            with self.subTest(field=field):
                build = f"<snapshot>{field}</snapshot>"
                self.check_gate(None, body=valid.replace("<versioning>", "<versioning>" + build))
        artifacts = ("<snapshotVersions><snapshotVersion><updated>20261217240000</updated>"
                     "</snapshotVersion></snapshotVersions>")
        self.check_gate(None, body=valid.replace("<versioning>", "<versioning>" + artifacts))

    def test_xml_formatting_whitespace_is_ignored(self):
        body = METADATA.format(stamp=" 20261217235959\n", version=f" {VERSION} ")
        self.check_gate("yes", body=body)

    def test_default_maven_namespace_applies_to_every_field(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        namespace = "http://maven.apache.org/METADATA/1.1.0"
        qualified = valid.replace("<metadata ", f'<metadata xmlns="{namespace}" ')
        self.check_gate("yes", body=qualified)
        self.check_gate(None, body=qualified.replace(namespace, "urn:other"))
        self.check_gate(None, body=qualified.replace("<lastUpdated>", '<lastUpdated xmlns="">'))

    def test_only_xml_whitespace_separates_records_and_pads_fields(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)
        records = ("<snapshotVersions>\n<snapshotVersion><extension>jar</extension>"
                   "<value>1.2.3-20261217.235959-1</value><updated>20261217235959</updated>"
                   "</snapshotVersion>\n</snapshotVersions>")
        full = valid.replace("</versioning>", records + "</versioning>")
        self.check_gate("yes", body=full)
        for marker in ("<snapshotVersions>", "<snapshotVersion>", "</updated>", "</snapshotVersion>",
                       "</groupId>", "<groupId>", "<lastUpdated>"):
            with self.subTest(marker=marker):
                self.check_gate(None, body=full.replace(marker, marker + "\u00a0"))
        self.check_gate(None, body=full.replace("<snapshotVersions>", "<snapshotVersions>partial"))

    def test_build_dates_never_override_the_publication_record(self):
        for stamp, build_day, expected in [("20261217235959", "20261219", "yes"),
                                           ("20261218000000", "20261217", "no")]:
            with self.subTest(stamp=stamp):
                metadata = METADATA.format(stamp=stamp, version=VERSION)
                build = (f"<snapshot><timestamp>{build_day}.010203</timestamp></snapshot>"
                         f"<snapshotVersions><snapshotVersion><value>1.2.3-{build_day}.010203-1</value>"
                         f"<updated>{build_day}010203</updated></snapshotVersion></snapshotVersions>")
                self.check_gate(expected, body=metadata.replace("<versioning>", "<versioning>" + build))
                self.check_gate(None, body=metadata.replace(f"<lastUpdated>{stamp}</lastUpdated>", build))

    def test_snapshot_artifacts_require_unique_extension_and_classifier_pairs(self):
        valid = METADATA.format(stamp="20261217235959", version=VERSION)

        def artifact(build, extension="jar", classifier=None):
            tag = "" if classifier is None else f"<classifier>{classifier}</classifier>"
            return (f"<snapshotVersion>{tag}<extension>{extension}</extension>"
                    f"<value>1.2.3-20261217.170000-{build}</value>"
                    f"<updated>2026121717000{build}</updated></snapshotVersion>")

        for second, decision in [(artifact(2), None), (artifact(2, classifier=""), None),
                                 (artifact(2, extension=" jar ", classifier=" "), None),
                                 (artifact(2, classifier="sources"), "yes"), (artifact(2, "pom"), "yes")]:
            with self.subTest(second=second):
                entries = f"<snapshotVersions>{artifact(1)}{second}</snapshotVersions>"
                self.check_gate(decision, body=valid.replace("</versioning>", entries + "</versioning>"))

    def test_snapshot_pom_cannot_be_skipped_on_an_invalid_evaluated_version(self):
        for version in ("", "1.2.3", "null object or invalid expression"):
            with self.subTest(version=version):
                self.check_gate(None, version=version)
                self.assertFalse((self.root / "requested").exists())

    def test_stable_version_skips_the_lookup(self):
        pom = self.root / "pom.xml"
        template = pom.read_text(encoding="utf-8")
        for version in ("1.2.3", "1.2.3-RC1"):
            with self.subTest(version=version):
                pom.write_text(template.replace(VERSION, version), encoding="utf-8")
                self.check_gate("no", version=version)
                self.assertFalse((self.root / "requested").exists())
