#!/usr/bin/env python3
"""Validate repository-owned build, CI, site and verification inputs without executing them."""

from __future__ import annotations

from html.parser import HTMLParser
import json
from pathlib import Path
import re
import runpy
import sys
import xml.etree.ElementTree as ET

import yaml

ROOT = Path(__file__).resolve().parents[1]
CONSUMER = "verification/maven-central-consumer"
LIBRARY = "io.github.monadrome:parallel-in-scope"
INTEGRATION_LINES = {"io.github.resilience4j": "1.7.", "com.alibaba.csp": "1.8.", "org.springframework": "5.3."}


def read(path):
    return (ROOT / path).read_text(encoding="utf-8")


def config(path):
    # Keep YAML 1.2 keys like "on" intact, and never construct application-specific tags.
    return yaml.load(read(path), Loader=yaml.BaseLoader)


class Pom:
    def __init__(self, text):
        self.xml = ET.fromstring(text)
        for elem in self.xml.iter():
            elem.tag = elem.tag.split("}")[-1]
        self.properties = {child.tag: child.text for child in self.xml.findall("properties/*")}
        self.dependencies = self.coordinates("dependencies/dependency")

    def resolve(self, value):
        return re.sub(r"\$\{([^}]+)}", lambda m: self.properties.get(m[1], m[0]), value)

    def get(self, path):
        return self.resolve(self.xml.findtext(path, "").strip())

    def coordinates(self, path):
        return {self.resolve(d.findtext("groupId", "") + ":" + d.findtext("artifactId", "")):
                (self.resolve(d.findtext("version", "")), d.findtext("scope", "compile"))
                for d in self.xml.findall(path)}


def module_errors(name, pom, version, slf4j):
    deps = pom.dependencies
    if name != CONSUMER and pom.get("version") != version:
        yield f"expected development version {version}"
    for component, (number, scope) in deps.items():
        group = component.split(":")[0]
        if group in INTEGRATION_LINES and (name != "integrations" or not number.startswith(INTEGRATION_LINES[group])):
            yield f"standalone Java 8 integration boundary: {component}"
        if group == "org.openjdk.jmh":
            yield "JMH must stay in the opt-in benchmark project"
        if component in (LIBRARY + "-demo", LIBRARY + "-integrations"):
            yield f"reverse dependency on {component}"
        if component == "io.github.monadrome:blocking-queues" and name in (".", "core"):
            yield "core delegates admission to the executor"
        if name in (".", "core") and (group in ("org.slf4j", "ch.qos.logback")
                                      or component.startswith("org.apache.logging.log4j:log4j-slf4j")):
            if component != "org.slf4j:slf4j-api" and scope != "test":
                yield f"provider or bridge exported by library: {component}"

    if name in (".", "core"):
        yield from library_errors(name, pom, version, slf4j)
    else:
        yield from consumer_errors(name, pom, version, slf4j)


def library_errors(name, pom, version, slf4j):
    deps = pom.dependencies
    if pom.get("properties/java.release") != "8" or pom.get(".//requireJavaVersion/version") != "[25,)":
        yield "preserve Java 8 production target and JDK 25 build floor"
    if pom.xml.findall(".//plugin[artifactId='maven-shade-plugin']"):
        yield "benchmark shading belongs outside the library"
    if name == ".":
        if [m.text for m in pom.xml.findall("modules/module")] != ["core"]:
            yield "only core belongs in the default reactor"
        if pom.get("profiles/profile[id='benchmarks']/modules/module") != "verification/benchmarks":
            yield "keep benchmarks in their opt-in profile"
        return
    if pom.get("parent/version") != version or pom.get(".//configuration/release") != "8":
        yield "core parent version or compiler release drift"
    optional = {pom.resolve(d.findtext("groupId", "") + ":" + d.findtext("artifactId", ""))
                for d in pom.xml.findall("dependencies/dependency")
                if pom.resolve(d.findtext("optional", "false")).strip().lower() == "true"}
    for dep in ("org.jspecify:jspecify", "org.slf4j:slf4j-api"):
        if deps.get(dep, ("", ""))[1] != "compile" or dep in optional:
            yield f"{dep} must be compile visible"
    if not slf4j.startswith("2.0.") or deps.get("org.slf4j:slf4j-jdk14") != (slf4j, "test"):
        yield "use SLF4J 2.0 with the JDK bridge confined to tests"
    args = " ".join(arg.text or "" for arg in pom.xml.findall(".//compilerArgs/arg")).split()
    for flag in ("-Xplugin:ErrorProne", "-Xep:NullAway:ERROR", "-XepOpt:NullAway:OnlyNullMarked=true"):
        if flag not in args:
            yield f"missing compiler option {flag}"
    for path in (".//excludes/exclude", ".//execution[id='lincheck-test']//includes/include"):
        if "**/*LincheckTest.java" not in [e.text for e in pom.xml.findall(path)]:
            yield f"missing Lincheck selection in {path}"


def consumer_errors(name, pom, version, slf4j):
    deps = pom.dependencies
    if pom.xml.find("parent") is not None or pom.xml.find(".//systemPath") is not None:
        yield "standalone consumers must resolve the library as an artifact"
    for elem in pom.xml.iter():
        if elem.tag in ("source", "sourceDirectory", "testSourceDirectory", "additionalClasspathElement"):
            if re.search(r"core[/\\]src|\.\.[/\\].*src[/\\]|\.jar$", elem.text or ""):
                yield "source or jar injection into standalone consumer"
    if deps.get(LIBRARY, ("", ""))[0] != version:
        yield f"expected {LIBRARY} version {version}"
    binding = deps.get("org.slf4j:slf4j-simple", ("", ""))[0]
    if not binding or (name == "demo" and binding.split(".")[:2] != slf4j.split(".")[:2]):
        yield "missing application provider or incompatible demo logging version"
    if name != "integrations" and not deps.get("org.junit.jupiter:junit-jupiter", ("", ""))[0].startswith("5."):
        yield "keep JUnit 5 for Java 8 runtime tests"
    targets = ("source", "target") if name == CONSUMER else ("release",)
    if any(pom.get("properties/maven.compiler." + target) != "8" for target in targets):
        yield "consumer must target Java 8"


def build_errors(branch):
    version = branch.removeprefix("dev/v") + "-SNAPSHOT"
    slf4j = Pom(read("core/pom.xml")).dependencies.get("org.slf4j:slf4j-api", ("", ""))[0]
    for module in (".", "core", "demo", "integrations", CONSUMER):
        path = Path(module) / "pom.xml"
        for error in module_errors(module, Pom(read(path)), version, slf4j):
            yield f"{path}: {error}"
    exceptions = json.loads(read("scripts/dependency-audit-exceptions.json"))["exceptions"]
    for module in ("demo", "verification"):
        if not any(item.get("module") == module and item.get("component") == "org.junit.jupiter:junit-jupiter"
                   and item.get("reason") for item in exceptions):
            yield f"restore JUnit exception for {module}"
    for module in ("demo", "integrations"):
        doc = read(f"{module}/AGENTS.md")
        if branch not in doc or version not in doc:
            yield f"{module}/AGENTS.md: development version drift"


def steps(workflow):
    return [step for job in workflow["jobs"].values() for step in job.get("steps", [])]


def executable(step):
    if step.get("if") == "false" or step.get("continue-on-error") == "true":
        return ""
    return "\n".join(re.sub(r"(?:^|\s)#.*", "", line) for line in step.get("run", "").splitlines())


def commands(job):
    return "\n".join(executable(step) for step in job["steps"])


PR_EVENT = "github.event_name == 'pull_request'"
MERGE_BASE = 'BASE="$(git merge-base HEAD "origin/$GITHUB_BASE_REF")"'
PREVIOUS_HEAD = "${{ github.event.before }}"

# Pin the control flow as well as the command. In particular the audit uses
# set +e to publish its result and must propagate the saved status afterwards.
COMPILER = (
    'if [[ "$GITHUB_EVENT_NAME" == pull_request ]]; then',
    MERGE_BASE,
    'elif git cat-file -e "$PREVIOUS_HEAD^{commit}" 2>/dev/null; then',
    'BASE="$PREVIOUS_HEAD"',
    'else',
    'BASE="$(git rev-parse --verify HEAD^ 2>/dev/null || git rev-parse HEAD)"',
    'fi',
    'python3 scripts/check-adopt-compile-contract.py --base "$BASE"',
)
API = (
    MERGE_BASE,
    'git worktree add --detach "$RUNNER_TEMP/api-base" "$BASE"',
    '(cd "$RUNNER_TEMP/api-base" && mvn -B -ntp -Dmaven.test.skip=true compile)',
    'python3 scripts/check-api-surface.py --base-classes "$RUNNER_TEMP/api-base/core/target/classes" '
    '--head-classes core/target/classes --base "$BASE"',
)


def command_block(step):
    # Keep quoted spans intact. At argument boundaries, preserve the space
    # before the continuation regardless of whether a flag or its value follows.
    parts = re.split(r"""("[^"]*"|'[^']*')""", executable(step))
    for i in range(0, len(parts), 2):
        parts[i] = re.sub(r"(?<= )\\\n[ \t]*", "", parts[i])
    script = "".join(parts)
    return tuple(line.strip() for line in script.splitlines() if line.strip())


def job_errors(workflow, job_name, job_event, checkout_ref=None):
    job = workflow["jobs"][job_name]
    checkouts = [step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@")]
    if len(checkouts) != 1 or job["steps"][0] is not checkouts[0]:
        yield f"CI {job_name}: start with a single checkout"
    else:
        checkout = checkouts[0]
        inputs = checkout.get("with", {})
        if (condition(checkout) is not None or not blocking(checkout) or "repository" in inputs
                or inputs.get("ref") != checkout_ref or "path" in inputs
                or (job_name in {"docs", "verification-integrity", "build"} and inputs.get("fetch-depth") != "0")):
            yield f"CI {job_name}: restore checkout of the expected revision and history"
    if (condition(job) != job_event or not blocking(job) or "needs" in job
            or any(owner.get("defaults", {}).get("run") for owner in (workflow, job))):
        yield f"CI {job_name}: restore blocking job with trigger {job_event or 'all workflow events, including configured pushes'}"


def blocking_steps(job):
    for step in job["steps"]:
        if blocking(step) and "shell" not in step and "working-directory" not in step:
            yield step, command_block(step)


def missing_blocks(job_name, blocks, checks):
    # A single ordered pass also keeps execution evidence after the tests.
    remaining = iter(blocks)
    for event, block in checks:
        if (event, block) not in remaining:
            command = next((line for line in block if line.startswith("python3 ")), block[0])
            yield f"CI {job_name}: missing or misplaced command for {event or 'all job events, including configured pushes'}: {command}"
            return


def required_block_errors(workflow, job_name, job_event, checks, checkout_ref=None):
    yield from job_errors(workflow, job_name, job_event, checkout_ref)
    blocks = []
    for step, block in blocking_steps(workflow["jobs"][job_name]):
        if block == COMPILER and step.get("env", {}).get("PREVIOUS_HEAD") != PREVIOUS_HEAD:
            continue
        blocks.append((condition(step), block))
    yield from missing_blocks(job_name, blocks, checks)


def separate_check_errors(ci):
    yield from required_block_errors(ci, "verification-integrity", PR_EVENT, [
        (None, (MERGE_BASE, 'python3 scripts/check-verification-integrity.py --base "$BASE"')),
    ])
    yield from required_block_errors(ci, "build", None, [
        (None, ("mvn -B -ntp clean install",)),
        (None, ("python3 scripts/check-consumer-migration.py",)),
        (None, ("python3 scripts/check-java-bytecode.py core/target/classes --release 8",)),
        (None, ("python3 scripts/check-pit-inventory.py",)),
        (None, COMPILER),
        (None, ("python3 scripts/check-race-claims.py",)),
        (None, ("python3 scripts/check-java-bytecode.py demo/target/classes --release 8",)),
        (PR_EVENT, API),
    ])
    suite = "verification/contract-tests"
    yield from required_block_errors(ci, "hidden-contract-regression", None, [
        (None, ("python3 scripts/check-contract-tests.py",)),
        (None, (f"mvn -B -ntp -Pcontract-tests -pl {suite} spotless:check",)),
        (None, (f"mvn -B -ntp -Pcontract-tests -pl {suite} -am clean test",)),
        (None, (f"python3 scripts/check-contract-tests.py --reports {suite}/target/surefire-reports",)),
    ])


def dependency_audit_errors(audit, branch):
    triggers = audit.get("on")
    if not isinstance(triggers, dict) or not triggers.get("schedule") or "workflow_dispatch" not in triggers:
        yield "CI dependency audit needs schedule and manual triggers"
    ref = "${{ vars.DEV_BRANCH || '" + branch + "' }}"
    yield from required_block_errors(audit, "audit", None, [(None, (
        "set +e",
        f'python3 scripts/check-dependency-updates.py --format markdown --ref "{ref}" '
        '--timeout 10 --fail-on-unknown > "$RUNNER_TEMP/dependency-audit.md"',
        'status=$?',
        'cat "$RUNNER_TEMP/dependency-audit.md" >> "$GITHUB_STEP_SUMMARY"',
        'echo "status=$status" >> "$GITHUB_OUTPUT"',
        'exit "$status"',
    ))], checkout_ref=ref)


# Pin these small run blocks as a whole. Shell prefixes and control flow can
# disable a check even when the command itself is present on a separate line.
DOCS_CHECKS = (
    (None, (
        "python3 scripts/check-project-baseline.py",
        "python3 scripts/check-project-policy.py",
        "python3 scripts/check-demo-articles.py",
        "python3 scripts/check-design-content.py",
    )),
    *((None, (f"python3 scripts/check-{name}.py",)) for name in (
        "english-docs", "local-links", "design-routes", "adr", "proposal", "doc-refs")),
    (PR_EVENT, (
        MERGE_BASE,
        'python3 scripts/check-java-conventions.py --base "$BASE"',
        'python3 scripts/check-change-policy.py --base "$BASE"',
    )),
    (None, ("python3 -m unittest discover -s scripts -t scripts",)),
    (None, ("mkdocs build --strict --config-file mkdocs/mkdocs.yml",)),
    (None, ("python3 scripts/check-rendered-ids.py",)),
)


def blocking(item):
    return item.get("continue-on-error", "false") == "false"


def docs_ci_errors(ci, branch):
    events = ci["on"] if isinstance(ci.get("on"), dict) else {}
    push = events.get("push")
    if (not isinstance(push, dict) or set(push) != {"branches"}
            or not isinstance(push["branches"], list) or branch not in push["branches"]
            or any(not isinstance(name, str) or name.startswith("!") for name in push["branches"])
            or events.get("pull_request") not in ("", {})):
        yield "CI needs unfiltered pull requests and development branch pushes"

    group = ("${{ github.event_name }}-${{ github.workflow }}-"
             "${{ github.event_name == 'push' && github.run_id || github.ref }}")
    if ci.get("concurrency", {}).get("group") != group:
        yield "CI push ranges need independent concurrency groups"
    if "workflow_dispatch" not in events:
        yield "CI needs a manual trigger"
    yield from job_errors(ci, "docs", None)
    blocks = []
    range_step = False
    setup = set()
    for step, block in blocking_steps(ci["jobs"]["docs"]):
        blocks.append((condition(step), block))
        if condition(step) is None:
            setup.add(step.get("uses", "").partition("@")[0])
            if ({"actions/checkout", "actions/setup-python"} <= setup
                    and "python -m pip install -r mkdocs/requirements.txt" in block):
                setup.add("dependencies")
        if step.get("env", {}).get("PREVIOUS_HEAD") == PREVIOUS_HEAD and (
                condition(step) == f"github.event_name == 'workflow_dispatch' || github.ref == 'refs/heads/{branch}'"
                and {"actions/checkout", "actions/setup-python", "actions/setup-java", "dependencies"} <= setup
                and block == ("python3 scripts/check-all.py --ci-range",)):
            range_step = True
    if not range_step:
        yield "CI docs missing push and manual range check"
    yield from missing_blocks("docs", blocks, DOCS_CHECKS)


def ci_errors(branch):
    for item in config(".github/dependabot.yml")["updates"]:
        if item.get("target-branch") != branch:
            yield "Dependabot target branch drift"
    workflows = {p.stem: config(p) for p in (ROOT / ".github/workflows").glob("*.yml")}
    for name, workflow in workflows.items():
        if set(workflow.get("on") or []) & {"issues", "issue_comment"}:
            if any("issue-agent.py" in step.get("run", "") for step in steps(workflow)):
                yield f"{name}: issue event cannot launch the execution runner"
    ci = workflows["ci"]
    yield from docs_ci_errors(ci, branch)
    jobs = ci["jobs"]
    runtime = jobs["runtime-consumer"]
    if set(runtime["strategy"]["matrix"]["java-version"]) != {"8", "11", "17", "21", "25"}:
        yield "runtime consumer JDK matrix drift"
    for project in ("demo", CONSUMER):
        if not any(s.get("working-directory") == project and "test" in executable(s)
                   and "-Dparallel-in-scope.version=" in executable(s) and "MAVEN_BASEDIR" in s.get("env", {})
                   for s in runtime["steps"]):
            yield f"runtime test step missing for {project}"
    yield from separate_check_errors(ci)
    yield from dependency_audit_errors(workflows["dependency-audit"], branch)
    yield from snapshot_errors(workflows["snapshot"], branch)
    yield from release_errors(workflows["release"])


def condition(step):
    if "if" not in step:
        return None
    if not isinstance(step["if"], str):
        return ""
    value = step["if"].strip()
    if value.startswith("${{") and value.endswith("}}"):
        value = value[3:-2].strip()
    return re.sub(r"\s*==\s*", " == ", value)


def snapshot_errors(snapshot, branch):
    triggers = snapshot["on"]
    if (branch not in triggers["push"]["branches"] or "workflow_dispatch" not in triggers
            or not any(" */3 * *" in s["cron"] for s in triggers["schedule"])
            or not any(s.get("with", {}).get("ref") == branch for s in steps(snapshot))):
        yield "snapshot triggers or source branch drift"
    publish = steps(snapshot)
    ids = {s["id"]: i for i, s in enumerate(publish) if "id" in s}
    gate = ids["gate"]
    deploy = ids["deploy"]
    publish_when = "steps.gate.outputs.publish == 'yes'"
    if not ("lastUpdated" in executable(publish[gate]) and condition(publish[deploy]) == publish_when
            and any(condition(s) in (None, publish_when)
                    and "clean install" in executable(s) and "demo/pom.xml" in executable(s)
                    for s in publish[gate + 1:deploy])
            and any("steps.deploy.outcome" in str(s.get("env", {})) for s in publish[deploy + 1:])):
        yield "snapshot must check metadata and verify the build before deploy, then report its outcome"


def release_errors(workflow):
    release = steps(workflow)
    if not any('test "v$version" = "$RELEASE_TAG"' in executable(s) for s in release):
        yield "release must verify the Maven version against the tag"
    for step in release:
        if "gh release create" in step.get("run", "") and "!contains(env.RELEASE_TAG, '-SNAPSHOT')" not in step.get("if", ""):
            yield "snapshot tags cannot create a release"


def navigation(items):
    for item in items:
        if isinstance(item, str):
            yield item
        else:
            for value in item.values():
                if isinstance(value, list):
                    yield from navigation(value)
                else:
                    yield value


class QuickstartRedirect(HTMLParser):
    target = "../user-guide/#quickstart"

    def __init__(self):
        super().__init__()
        self.refreshes = []
        self.fallback = False

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if tag == "meta" and attributes.get("http-equiv") == "refresh":
            self.refreshes.append(attributes.get("content"))
        if tag == "a" and attributes.get("href") == self.target:
            self.fallback = True

    def valid(self):
        return self.refreshes == [f"0; url={self.target}"] and self.fallback


def site_errors():
    site = config("mkdocs/mkdocs.yml")
    plugins = {k: v for p in site["plugins"] if isinstance(p, dict) for k, v in p.items()}
    locales = {lang["locale"] for lang in plugins["i18n"]["languages"] if lang.get("build") == "true"}
    if not {"zh", "en"} <= locales:
        yield "mkdocs: keep both English and Chinese builds"
    pages = set(navigation(site["nav"]))
    for target in pages | {"user-guide.md"}:
        if "://" not in target and target.endswith(".md"):
            for lang in ("en", "zh"):
                if not (ROOT / "docs" / lang / target).is_file():
                    yield f"mkdocs: missing {lang}/{target}"
    quickstart_example = runpy.run_path(str(ROOT / "scripts/check-adopt-compile-contract.py"))["quickstart_example"]
    for lang in ("en", "zh"):
        guide = f"docs/{lang}/user-guide.md"
        if (ROOT / guide).is_file() and not quickstart_example(read(guide)):
            yield f"{guide}: missing quickstart section"
        redirect = f"docs/{lang}/quickstart/index.html"
        page = QuickstartRedirect()
        if (ROOT / redirect).is_file():
            page.feed(read(redirect))
            page.close()
        if not page.valid():
            yield f"{redirect}: missing quickstart redirect"
    if not any(key.startswith("zh-CN/") for key in plugins["redirects"]["redirect_maps"]):
        yield "mkdocs: missing legacy zh-CN redirects"
    release = re.search(r"(?m)^## \[([0-9]+\.[0-9]+\.[0-9]+)] - ", read("CHANGELOG.md"))[1]
    for name in ("README.md", "README.zh-CN.md"):
        doc = read(name)
        if f"<version>{release}</version>" not in doc or f"/blob/v{release}/docs/" not in doc:
            yield f"{name}: stable installation and release links must use {release}"


def race_errors(claims):
    seen = set()
    for claim in claims:
        key = claim["id"]
        if key in seen or not key or not claim.get("protocol") or not claim.get("claim"):
            yield f"invalid or duplicate race claim: {key}"
        seen.add(key)
        method = claim["method"]
        if method in {"needs-jcstress", "code-proof"}:
            if not claim.get("proof" if method == "code-proof" else "note"):
                yield f"{key}: missing evidence for gap"
            continue
        if method not in {"mutation", "existing-test"} or not claim.get("tests"):
            yield f"{key}: missing tests or invalid claim method"
            continue
        for test in claim["tests"].split(","):
            name, _, methods = test.partition("#")
            files = list((ROOT / "core/src/test/java").rglob(name + ".java"))
            if len(files) != 1:
                yield f"{key}: unknown or ambiguous test {name}"
            elif methods:
                text = read(files[0])
                for item in methods.split("+"):
                    if not re.search(r"\b" + re.escape(item) + r"\s*\(", text):
                        yield f"{key}: unknown test method {name}#{item}"
        if method != "mutation":
            continue
        sources = {}
        if not claim.get("mutations"):
            yield f"{key}: empty mutation list"
        for mutation in claim.get("mutations", []):
            path = Path(mutation.get("file", claim["file"]))
            if not (ROOT / path).resolve().is_relative_to(ROOT / "core/src/main/java"):
                yield f"{key}: mutation target outside core"
                continue
            if path not in sources:
                sources[path] = read(path)
            old, new = mutation["find"], mutation["replace"]
            if not old or old == new or sources[path].count(old) != 1:
                yield f"{key}: mutation must change exactly one match in {path}"
                break
            sources[path] = sources[path].replace(old, new, 1)


def verification_errors():
    yield from race_errors(json.loads(read("verification/race-claims/claims.json"))["claims"])
    config = json.loads(read("refactoring-review/config.json"))
    seen = set()
    for lens in config["lenses"]:
        if lens["id"] in seen or not (ROOT / "refactoring-review" / lens["file"]).is_file():
            yield f"duplicate or missing lens: {lens['id']}"
        seen.add(lens["id"])
    for rule in config["lenses"] + config["routes"]:
        if "changedLinePattern" in rule:
            re.compile(rule["changedLinePattern"])
        for target in rule.get("read", []):
            if not (ROOT / target.split("#")[0]).is_file():
                yield f"unknown refactoring route: {target}"
    re.compile(config["oracleLinePattern"])
    if not all(type(limit) in (int, float) and limit > 0 for limit in config["limits"].values()):
        yield "refactoring-review: limits must be positive numbers"
    for match in ET.fromstring(read("verification/spotbugs-exclude.xml")).findall("Match"):
        if match.find("Class") is None or match.find("Bug[@pattern]") is None:
            yield "SpotBugs: scope exclusions to a reviewed class and pattern"
    pit = read("scripts/run-pit-core.sh")
    if not re.search(r'(?m)^mutators="[^"]*\bVOID_METHOD_CALLS\b', pit) or not re.search(
            r"(?m)^\s*command=\(mvn .*test-compile .*:mutationCoverage", pit):
        yield "PIT: preserve test compilation, explicit goal and VOID_METHOD_CALLS"
    if re.search(r"(?m)^\s*[^#\n]*-D(?:historyInputLocation|withHistory=true)", pit):
        yield "PIT: history input is not final evidence"


def main():
    branch = json.loads(read(".agents/project-baseline.json"))["developmentLine"]
    errors = [*build_errors(branch), *ci_errors(branch), *site_errors(), *verification_errors()]
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print("Project policy: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
