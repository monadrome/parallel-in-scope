#!/usr/bin/env python3
"""Compile Java 8 examples and API contracts. Pass --base for the compiler policy scan."""

from pathlib import Path
import argparse
import io
import json
import os
import re
import shutil
import subprocess
import tarfile
import tempfile
import xml.etree.ElementTree as ET

from proposal_md import FENCE_RE, unfenced_lines

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "verification/adopt-compile-contract"
NS = "{http://maven.apache.org/POM/4.0.0}"


def probe_pom(directory: Path, error_prone: bool) -> None:
    """Reuse resolved core dependencies and compiler settings without touching its outputs."""
    ET.register_namespace("", NS[1:-1])
    tree = ET.parse(ROOT / "core/pom.xml")
    project = tree.getroot()
    shutil.copyfile(ROOT / "pom.xml", directory.parent / "pom.xml")
    build = project.find(f"{NS}build")
    for name, value in {
        "directory": directory / "target",
        "outputDirectory": ROOT / "core/target/classes",
        "testSourceDirectory": directory / "src",
    }.items():
        ET.SubElement(build, NS + name).text = str(value)
    for plugin in build.findall(f"{NS}plugins/{NS}plugin"):
        if plugin.findtext(NS + "artifactId") != "maven-compiler-plugin":
            continue
        configuration = plugin.find(NS + "configuration")
        args = configuration.find(NS + "compilerArgs")
        if not error_prone:
            for arg in list(args):
                if arg.text.startswith("-Xplugin:ErrorProne"):
                    args.remove(arg)
            configuration.remove(configuration.find(NS + "annotationProcessorPaths"))
            ET.SubElement(args, NS + "arg").text = "-proc:none"
        ET.SubElement(args, NS + "arg").text = "-Xlint:deprecation"
    tree.write(directory / "pom.xml", encoding="utf-8", xml_declaration=True)


def verify_probe(directory: Path, error_prone: bool, forbidden: bool, logs: Path) -> None:
    """Require each forbidden call's own diagnostic; unrelated compiler failures cannot pass."""
    source = FIXTURES / ("ScheduledCalls.java" if forbidden else "FiniteCalls.java")
    directory.mkdir()
    (directory / "src").mkdir()
    shutil.copyfile(source, directory / "src" / source.name)
    probe_pom(directory, error_prone)
    command = ["mvn", "-B", "-ntp", "-f", str(directory / "pom.xml"),
               "-Dmaven.compiler.testRelease=8", "compiler:testCompile"]
    result = subprocess.run(command, cwd=ROOT, env={**os.environ, "MAVEN_BASEDIR": str(ROOT),
                                 "MAVEN_OPTS": os.environ.get("MAVEN_OPTS", "") + " -Duser.language=en -Duser.country=US"},
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=180)
    (logs / f"{directory.name}.log").write_text("Command: " + repr(command) + "\n" + result.stdout)
    expected_failure = error_prone and forbidden
    if (result.returncode != 0) != expected_failure:
        raise RuntimeError(f"{directory.name}: unexpected compiler exit {result.returncode}")
    if forbidden:
        check = r"\[DoNotCall\]" if error_prone else "has been deprecated"
        lines = {int(n) for n in re.findall(
            rf"ScheduledCalls\.java:\[(\d+),\d+\].*{check}", result.stdout)}
        expected = {i for i, line in enumerate(source.read_text().splitlines(), 1)
                    if "return " in line and ".adopt(" in line}
        if len(expected) != 4 or lines != expected:
            raise RuntimeError(f"{directory.name}: expected diagnostics at {expected}, got {lines}")
        if error_prone:
            diagnostics = re.findall(r"ScheduledCalls\.java:\[\d+,\d+\].*\[DoNotCall\]([^\n]*)", result.stdout)
            for diagnostic in diagnostics:
                for hint in ("one-shot", "ListenableFuture", "periodic"):
                    if hint not in diagnostic:
                        raise RuntimeError(f"{directory.name}: missing migration guidance: {hint}")
    print(f"PASS: {directory.name}")


def verify_stages(directory: Path, classpath: str) -> None:
    """Positive calls must compile. Each negative call must produce its own type error."""
    allowed = [
        'GroupStart initial = runtime.group("g", duration).closeGrace(duration);',
        'GroupStart nested = runtime.groupInheriting("g");',
        'TaskGroupResult<Void> empty = initial.runAll();',
        'GroupStep members = initial.par(key, par, TaskOptions.inheritTimeout(), () -> "v");',
        'CombinedGroupStep<String> end = members.combine(key, par, view -> view.valueOf(key));',
        'TaskGroupResult<String> result = end.runAll();',
        'ImmediateResult<String> item = result.resultOf(key);',
        'String value = values.valueOf(key);',
        'TaskOptions member = TaskOptions.timeout(duration);',
        'BatchOptions batch = BatchOptions.timeout("a", duration);',
        'BatchOptions inherited = BatchOptions.inheritTimeout("a");',
        'ScopeLocal<String> tenant = ScopeLocal.named("tenant");',
        'ScopeContext inputs = ScopeContext.empty().with(tenant, "A");',
        'ScopeStart<GroupStart> groupSettings = nested;',
        'GroupStart bound = groupSettings.baseContext(inputs).binding(tenant, "B");',
        'ScopeStart<BatchStart> batchSettings = par.batch(batch);',
        'BatchStart typed = batchSettings.baseContext(inputs).parallelism(2);',
        'TaskOptions override = member.binding(tenant, "C").baseContext(inputs);',
        'BatchOptions scoped = inherited.baseContext(inputs).binding(tenant, "D");',
        'String shop = inputs.get(tenant);',
        'String activeShop = tenant.get();',
        'java.util.Optional<String> foundShop = tenant.find();',
        'ScopeLocal<Integer> count = ScopeLocal.named("count");',
        'Integer number = inputs.orElse(count, 1);',
        'GroupStart requestGroup = forRequest(nested, inputs.without(tenant));',
        'BatchStart requestBatch = forRequest(par.batch(batch), inputs.without(tenant)).parallelism(2);',
        'GroupStart noTenantGroup = initial.inheritExcept(tenant);',
        'BatchStart noTenantStart = par.batch(batch).inheritExcept(tenant);',
        'TaskOptions noTenant = member.inheritExcept(tenant);',
        'BatchOptions noTenantBatch = batch.inheritExcept(tenant);',
        'GroupStart projectedGroup = initial.inheritOnly(tenant);',
        'GroupStart noKeysGroup = initial.inheritOnly();',
        'BatchStart projectedStart = par.batch(batch).inheritOnly(tenant);',
        'TaskOptions projectedTask = member.inheritOnly(tenant);',
        'BatchOptions projectedBatch = batch.inheritOnly(tenant);',
        'GroupStart resetGroup = initial.inheritNone().inheritAll();',
        'BatchStart isolated = par.batch(batch).inheritAll().inheritNone();',
        'TaskOptions resetTask = member.inheritNone().inheritAll();',
        'BatchOptions resetBatch = batch.inheritNone().inheritAll();',
        'GroupStart revokingGroup = groupSettings.revokeBindingsOnClose();',
        'BatchStart revokingStart = batchSettings.revokeBindingsOnClose();',
        'BatchOptions revokingBatch = batch.revokeBindingsOnClose();',
        'BatchStart start = par.batch("a", duration).parallelism(2).binding(tenant, "X");',
        'BatchStart inherit = par.batchInheriting("nested").baseContext(inputs);',
        'MappedBatch<String> mapped = start.map(java.util.Collections.singleton(1), Object::toString);',
        'TaskBatchResult<String> mappedResult = mapped.runAll();',
        'BatchRaceResult<String> race = par.batch(batch).map(java.util.Collections.singleton("x"), x -> x).raceK(1);',
        'CombinedBatch<String, Integer> combined = mapped.combine(par, list -> list.size());',
        'BatchCombinedResult<String, Integer> combinedResult = combined.runAll();',
        'GroupStep adopted = initial.adopt(key, source);',
        'ParRuntime.builder().register(ParId.of("pool"), (java.util.concurrent.ExecutorService) null);',
    ]
    forbidden = [
        'runtime.group("g");',
        'par.batch("missing-timeout");',
        'ScopeStart<?> wrongStage = members;',
        'ScopeStart<?> wrongOptions = batch;',
        'groupSettings.parallelism(2);',
        'batchSettings.runAll();',
        'par.batch(member);',
        'start.binding(tenant, 42);',
        'start.runAll();',
        'start.raceK(1);',
        'start.combine(par, list -> list.size());',
        'mapped.parallelism(2);',
        'mapped.binding(tenant, "late");',
        'mapped.map(java.util.Collections.singleton(1), Object::toString);',
        'combined.combine(par, list -> list.size());',
        'combined.raceK(1);',
        'TaskBatchResult<String> early = mapped;',
        'BatchOptions.timeout("a");',
        'TaskOptions.timeout();',
        'member.parallelism(2);',
        'member.cancelOn(source);',
        'initial.parallelism(2);',
        'initial.combine(key, par, view -> "value");',
        'members.binding(tenant, "late");',
        'members.baseContext(inputs);',
        'members.inheritExcept(tenant);',
        'end.inheritExcept(tenant);',
        'mapped.inheritExcept(tenant);',
        'combined.inheritExcept(tenant);',
        'initial.inheritExcept("tenant");',
        'members.inheritOnly(tenant);',
        'mapped.inheritOnly(tenant);',
        'combined.inheritOnly(tenant);',
        'initial.inheritOnly("tenant");',
        'end.baseContext(inputs);',
        'initial.binding(tenant, 1);',
        'batch.binding(tenant, 1);',
        'member.binding(tenant, 1);',
        'initial.where(tenant, "old");',
        'batch.where(tenant, "old");',
        'member.where(tenant, "old");',
        'initial.context(inputs);',
        'batch.context(inputs);',
        'member.context(inputs);',
        'initial.without(tenant);',
        'batch.without(tenant);',
        'member.without(tenant);',
        'initial.selectInputs(tenant);',
        'batch.selectInputs(tenant);',
        'member.selectInputs(tenant);',
        'ScopeLocal.create();',
        'tenant.bound();',
        'tenant.orElse("fallback");',
        'java.util.Optional<Integer> badFind = tenant.find();',
        'member.revokeBindingsOnClose();',
        'members.revokeBindingsOnClose();',
        'end.revokeBindingsOnClose();',
        'mapped.revokeBindingsOnClose();',
        'combined.revokeBindingsOnClose();',
        'inputs.with(tenant, 1);',
        'Integer badInput = inputs.get(tenant);',
        'inputs.orElse(count, "bad");',
        'members.closeGrace(duration);',
        'members.cancelOn(source);',
        'end.par(key, par, () -> "v");',
        'end.combine(key, par, view -> "v");',
        'initial.par(key, par, batch, () -> "v");',
        'members.adopt(key, member, source);',
        'initial.adopt(key, source, member);',
        'par.map(java.util.Collections.singleton("v"), v -> v, batch);',
        'par.mapAndCombine(java.util.Collections.singleton("v"), v -> v, batch, par, list -> list.size());',
        'par.raceK(1, java.util.Collections.singleton("v"), v -> v, batch);',
        'Integer badValue = values.valueOf(key);',
        'ImmediateResult<Integer> badResult = result.resultOf(key);',
        'initial.par(key, par, () -> 1);',
        'TaskId.Unit unit = result.groupId();',
        'batch.rejectEnqueue(true);',
        'member.rejectEnqueue(true);',
        'ParRuntime.builder().register(ParId.of("pool"), (java.util.concurrent.Executor) null);',
    ]
    header = """import io.github.monadrome.parallelinscope.*;
import com.google.common.util.concurrent.ListenableFuture;
class StageProbe {
  static <S extends ScopeStart<S>> S forRequest(S start, ScopeContext request) {
    return start.baseContext(request).closeGrace(java.time.Duration.ofMillis(50));
  }
  void use(ParRuntime runtime, Par par, TaskKey<String> key, ListenableFuture<String> source,
           java.time.Duration duration, GroupValues values) {"""
    source = directory / "StageProbe.java"
    for bad in ([], forbidden):
        lines = [header, *allowed, *bad, "}}"]
        source.write_text("\n".join(lines), encoding="utf-8")
        command = ["javac", "--release", "8", "-proc:none", "-Xlint:-options", "-XDrawDiagnostics",
                   "-classpath", os.pathsep.join([str(ROOT / "core/target/classes"), classpath]), str(source)]
        run = subprocess.run(command, cwd=directory, text=True, capture_output=True)
        start = len(header.splitlines()) + len(allowed) + 1
        expected = set(range(start, start + len(bad)))
        actual = {int(n) for n in re.findall(r"StageProbe.java:(\d+):\d+: compiler.err.", run.stderr)}
        if run.returncode != int(bool(bad)) or actual != expected:
            raise RuntimeError(f"unexpected stage diagnostics: {run.stderr}")
    print(f"PASS: {len(allowed)} allowed and {len(forbidden)} forbidden Java 8 stage calls")


JAVA_BLOCK = re.compile(r"(?ms)^```java[ \t]*\n(.*?)^```[ \t]*$")


def quickstart_example(guide: str):
    """Use the guide's simple, top-level fences and compile the literal Java source."""
    headings = ((number, line) for number, line in unfenced_lines(guide) if line.startswith("## "))
    start = next((n for n, line in headings if line.rstrip().endswith(' <a id="quickstart"></a>')), None)
    if start is None:
        return None
    lines = guide.splitlines(keepends=True)
    end = next((n - 1 for n, _ in headings), len(lines))
    section = lines[start:end]
    # Reject ambiguous markup instead of stripping text out of a Java example.
    if any("<!--" in line for line in section):
        return None
    fences = [line.rstrip() for line in section if FENCE_RE.match(line)]
    if any(line != "```" for line in fences[1::2]) or len(fences) % 2:
        return None
    examples = JAVA_BLOCK.findall("".join(section))
    return examples[0] if len(examples) == 1 and examples[0].strip() else None


def verify_recipes(directory: Path, classpath: str) -> None:
    for lang in ("en", "zh"):
        guide = (ROOT / "docs" / lang / "user-guide.md").read_text(encoding="utf-8")
        quickstart = quickstart_example(guide)
        if not quickstart:
            raise ValueError(f"{lang}/user-guide.md needs one visible Java quickstart example")
        bridge, = [body for body in JAVA_BLOCK.findall(guide) if "public final class MdcBridge" in body]
        source = directory / "Quickstart.java"
        source.write_text("""import io.github.monadrome.parallelinscope.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
class Quickstart { public static void main(String[] args) throws Exception {
""" + quickstart + "\n}}", encoding="utf-8")
        mdc = directory / "MdcBridge.java"
        mdc.write_text(bridge, encoding="utf-8")
        subprocess.run(["javac", "--release", "8", "-proc:none", "-Xlint:-options", "-classpath",
                        os.pathsep.join([str(ROOT / "core/target/classes"), classpath]), str(source), str(mdc)],
                       cwd=directory, check=True)
        print(f"PASS: {lang} quickstart and MDC example")


def main() -> None:
    """Exercise all four overloads and their supported migration with and without Error Prone."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="also check declarations against this Git revision")
    args = parser.parse_args()
    if not (ROOT / "core/target/classes/io/github/monadrome/parallelinscope/GroupStart.class").is_file():
        raise RuntimeError("compile core before running the adoption compiler contract")
    with tempfile.TemporaryDirectory(prefix="stage-probe-") as tmp:
        directory = Path(tmp)
        cp = directory / "classpath"
        subprocess.run(["mvn", "-B", "-ntp", "-q", "-pl", "core", "dependency:build-classpath",
                        f"-Dmdep.outputFile={cp}"], cwd=ROOT, check=True)
        classpath = cp.read_text(encoding="utf-8").strip()
        if args.base:
            base = subprocess.check_output(
                ["git", "rev-parse", "--verify", "--end-of-options", args.base + "^{commit}"], cwd=ROOT, text=True
            ).strip()
            baseline = json.loads((ROOT / ".agents/project-baseline.json").read_text(encoding="utf-8"))
            version = baseline["developmentLine"].removeprefix("dev/v")
            previous = directory / "base"
            for source, target in (("core/src/main/java", previous), ("src/main/java", previous / "core")):
                if subprocess.check_output(["git", "ls-tree", base, "--", source], cwd=ROOT):
                    archive = subprocess.check_output(["git", "archive", base, source], cwd=ROOT)
                    with tarfile.open(fileobj=io.BytesIO(archive)) as sources:
                        sources.extractall(target, filter="data")
                    break
            subprocess.run(["java", "scripts/CheckJavaPolicy.java", ".", str(cp), version, str(previous)],
                           cwd=ROOT, check=True)
        verify_stages(directory, classpath)
        verify_recipes(directory, classpath)
    logs = ROOT / "target/adopt-compile-contract"
    logs.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="adopt-compile-") as temporary:
        for error_prone in (True, False):
            for forbidden in (False, True):
                name = ("error-prone" if error_prone else "javac") + ("-scheduled" if forbidden else "-finite")
                verify_probe(Path(temporary) / name, error_prone, forbidden, logs)


if __name__ == "__main__":
    main()
