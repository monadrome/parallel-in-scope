from __future__ import annotations

import dataclasses
import json
import os
import re
import string
import subprocess
from pathlib import Path
from typing import Mapping, Optional, Sequence

from . import config as config_module
from . import schemas
from .proc import run_logged, terminate_process_group

PROMPTS = Path(__file__).resolve().parent / "prompts"
DENIED_TOOLS = (
    "Bash(git push:*)",
    "Bash(git remote:*)",
    "Bash(git config:*)",
    "Bash(gh:*)",
    "Bash(curl:*)",
    "Bash(wget:*)",
    "Bash(ssh:*)",
    "Bash(scp:*)",
    "WebFetch",
    "WebSearch",
)
READ_ONLY_TOOLS = "Read,Grep,Glob"


@dataclasses.dataclass
class AgentResult:
    ok: bool
    output: dict
    cost_usd: float = 0.0
    session_id: str = ""
    error: str = ""
    objection: str = ""


def render(name: str, values: Mapping[str, object]) -> str:
    template = string.Template((PROMPTS / f"{name}.md").read_text(encoding="utf-8"))
    return template.safe_substitute({k: str(v) for k, v in values.items()})


def agent_env(config, java_home: str = "") -> dict:
    env = dict(config_module.claude_provider_env())
    env.update(os.environ)
    empty_gh_config = Path(config.state_dir) / "gh-empty"
    empty_gh_config.mkdir(parents=True, exist_ok=True)
    env.update({
        "GH_TOKEN": "issue-agent-no-github-access",
        "GITHUB_TOKEN": "issue-agent-no-github-access",
        "GH_CONFIG_DIR": str(empty_gh_config),
        "GIT_TERMINAL_PROMPT": "0",
        "GIT_CONFIG_COUNT": "1",
        "GIT_CONFIG_KEY_0": "credential.helper",
        "GIT_CONFIG_VALUE_0": "",
    })
    env.pop("CLAUDECODE", None)
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = f"{java_home}/bin{os.pathsep}{env.get('PATH', '')}"
    return env


def parse_claude(raw: str) -> AgentResult:
    try:
        data = json.loads(raw)
    except ValueError as error:
        return AgentResult(False, {}, error=f"unparseable claude output: {error}")
    messages = data if isinstance(data, list) else [data]
    result = next((m for m in reversed(messages) if isinstance(m, dict) and m.get("type") == "result"), None)
    if result is None:
        return AgentResult(False, {}, error="claude produced no result message")
    output = result.get("structured_output")
    cost = float(result.get("total_cost_usd") or 0.0)
    session = result.get("session_id") or ""
    if result.get("is_error") or not isinstance(output, dict):
        reason = result.get("subtype") or "error"
        return AgentResult(False, {}, cost, session, f"claude ended with {reason}: {str(result.get('result'))[:500]}")
    return AgentResult(True, output, cost, session)


def claude(
    config,
    prompt: str,
    schema: dict,
    cwd: Path,
    log_path: Path,
    budget_usd: float,
    timeout_min: int,
    read_only: bool,
    resume: Optional[str] = None,
    java_home: str = "",
) -> AgentResult:
    args = [
        config.claude_bin, "-p", "--bare",
        "--model", config_module.resolve_claude_model(config),
        "--output-format", "json",
        "--json-schema", json.dumps(schema),
        "--strict-mcp-config",
        "--max-budget-usd", str(budget_usd),
    ]
    if resume:
        args += ["--resume", resume]
    if read_only:
        args += ["--restricted", "--tools", READ_ONLY_TOOLS, "--no-session-persistence"]
    else:
        args += ["--permission-mode", "bypassPermissions", "--disallowedTools", *DENIED_TOOLS]
    prompt_path = log_path.with_suffix(".prompt.md")
    prompt_path.parent.mkdir(parents=True, exist_ok=True)
    prompt_path.write_text(prompt, encoding="utf-8")
    raw_path = log_path.with_suffix(".json")
    env = agent_env(config, java_home)
    with prompt_path.open("r", encoding="utf-8") as source, raw_path.open("w", encoding="utf-8") as sink, log_path.open("w", encoding="utf-8") as errors:
        process = subprocess.Popen(
            args, cwd=cwd, env=env, stdin=source, stdout=sink, stderr=errors,
            start_new_session=True,
        )
        try:
            process.wait(timeout=timeout_min * 60)
        except subprocess.TimeoutExpired:
            terminate_process_group(process, grace=5)
            raise
        terminate_process_group(process)
        completed = subprocess.CompletedProcess(args, process.returncode)
    parsed = parse_claude(raw_path.read_text(encoding="utf-8"))
    if completed.returncode != 0 and parsed.ok:
        parsed.error = f"claude exited {completed.returncode}"
    return parsed


def codex_review(config, prompt: str, schema: dict, cwd: Path, log_path: Path, timeout_min: int) -> AgentResult:
    schema_path = log_path.with_suffix(".schema.json")
    output_path = log_path.with_suffix(".json")
    schema_path.parent.mkdir(parents=True, exist_ok=True)
    schema_path.write_text(json.dumps(schema), encoding="utf-8")
    args = [config.codex_bin, "exec", "-s", "read-only", "--ephemeral", "-C", str(cwd), "--output-schema", str(schema_path), "-o", str(output_path)]
    if config.codex_model:
        args += ["-m", config.codex_model]
    args.append(prompt)
    output_path.unlink(missing_ok=True)
    try:
        code = run_logged(args, log_path, cwd=cwd, env=agent_env(config), timeout=timeout_min * 60)
        status = f"codex exited {code}"
    except subprocess.TimeoutExpired:
        # run_logged has stopped the process group. Retain any objections it already wrote.
        code, status = None, "codex timed out"
    try:
        raw = output_path.read_bytes()
    except OSError as error:
        return AgentResult(False, {}, error=f"{status} without a verdict: {error}")
    try:
        text = raw.decode("utf-8")
    except UnicodeError:
        return AgentResult(False, incomplete_review(raw.decode("utf-8", errors="replace")), error="invalid UTF-8")
    output = parse_json_object(text)
    extra = review_prose(text, parsed=output is not None)
    if not review_envelope(output):
        evidence = incomplete_review(text)
        extra = "\n".join(filter(None, (extra, evidence.get("notes"))))
        return AgentResult(False, evidence, error=f"{status} without a parseable verdict", objection=extra)
    # Readable prose may contain an objection. Keep it visible without trying to
    # infer approval or refusal from natural language.
    if extra:
        return AgentResult(False, output, error=status, objection=extra)
    if code != 0:
        return AgentResult(False, output, error=status)
    return AgentResult(True, output)


def review_prose(text: str, *, parsed: bool) -> str:
    # Fence boundaries are independent of braces in the surrounding prose.
    fence = standalone_fence(text)
    if fence:
        prefix, _, suffix = fence
    elif parsed:
        prefix, suffix = text[:text.index("{")].strip(), text[text.rindex("}") + 1:].strip()
    else:
        return ""
    heading = r'(?:#{1,6}[ \t]+)?(?:code[ \t]+)?review(?:[ \t]+"?\[[A-Za-z0-9_.-]+\]"?)?:?'
    if re.fullmatch(heading, prefix, re.IGNORECASE):
        prefix = ""
    return "\n".join(filter(None, (prefix, suffix)))


def review_envelope(output: Optional[dict]) -> bool:
    if output is None or output.keys() - schemas.REVIEW["properties"].keys():
        return False
    findings = output.get("findings")
    if not isinstance(findings, list):
        return False
    for item in findings:
        if not isinstance(item, dict) or item.keys() != schemas.FINDING["properties"].keys():
            return False
        if not all(isinstance(value, str) for value in item.values()):
            return False
    assessment = output.get("assurance")
    return (isinstance(assessment, dict) and not assessment.keys() - {"decision", "reason"}
            and isinstance(assessment.get("decision"), str) and isinstance(assessment.get("reason"), str)
            and isinstance(output.get("notes"), str)
            and output.get("verdict") in ("clean", "changes-requested"))


def incomplete_review(text: str) -> dict:
    """A truncated response can supply objections but never approval."""
    def retain_values(pairs):
        result = {}
        for key, value in pairs:
            if key == "decision" and "run-required" in (value, result.get(key)):
                result[key] = "run-required"
            elif key == "reason" and key in result:
                result[key] = "\n".join(v for v in (result[key], value) if isinstance(v, str) and v.strip())
            else:
                result[key] = [result[key], value] if key in result else value
        return result

    decoder = json.JSONDecoder(object_pairs_hook=retain_values)
    evidence = {}
    veto = False
    for field in re.finditer(r'("(?:[^"\\]|\\.)*")\s*:\s*', text):
        try:
            key = json.loads(field[1])
        except ValueError:
            continue
        if key == "findings":
            items = complete_items(decoder, text, field.end())
            if items:
                evidence.setdefault("findings", []).extend(items)
            continue
        if key not in ("assurance", "decision", "verdict", "notes"):
            continue
        try:
            value, _ = decoder.raw_decode(text, field.end())
        except ValueError:
            if key != "assurance":
                continue
            # A final reason string can outlive its closing object delimiter.
            # This decoder is used only to retain objections.
            try:
                value = decoder.decode(text[field.end():].rstrip().removesuffix(",") + "}")
            except ValueError:
                continue
        if key == "assurance" and isinstance(value, dict) and value.get("decision") == "run-required":
            prior = evidence.get("assurance", {}).get("reason")
            if prior:
                value = retain_values([("decision", "run-required"), ("reason", prior), ("reason", value.get("reason"))])
            evidence["assurance"] = value
        if key == "notes" and isinstance(value, str) and value.strip():
            evidence["notes"] = "\n".join(filter(None, (evidence.get("notes"), value)))
        if key == "verdict" and value == "changes-requested":
            evidence["verdict"] = value
        if key == "decision" and value == "run-required":
            veto = True
    if veto and "assurance" not in evidence:
        evidence["assurance"] = {"decision": "run-required", "reason": "Possible veto in an incomplete response."}
    return evidence


def complete_items(decoder: json.JSONDecoder, text: str, start: int) -> list:
    """Recover whole findings on either side of a malformed item."""
    items = []
    delimiter = "["
    while text.startswith(delimiter, start):
        start += 1
        while start < len(text) and text[start].isspace():
            start += 1
        try:
            item, start = decoder.raw_decode(text, start)
        except ValueError:
            # Resume at a possible next object, without treating an incomplete
            # last object or the following top-level field as a finding.
            boundary = next_finding(text, start)
            if boundary is None:
                break
            start = boundary
            delimiter = ","
            continue
        items.append(item)
        while start < len(text) and text[start].isspace():
            start += 1
        delimiter = ","
    return items


def next_finding(text: str, start: int) -> Optional[int]:
    """Find the next object in this array, ignoring strings and inner arrays."""
    arrays = objects = 0
    for token in re.finditer(r'"(?:[^"\\]|\\.)*"|[{}\[\]]|,\s*(?=\{)', text[start:]):
        mark = token[0][0]
        if mark == "{":
            objects += 1
        elif mark == "}":
            objects = max(0, objects - 1)
            # Closing the broken item also ends any unclosed array inside it.
            if not objects and text.startswith("{", start):
                arrays = 0
        elif mark == "[":
            arrays += 1
        elif mark == "]":
            if not arrays and not objects:
                break
            arrays = max(0, arrays - 1)
        elif mark == "," and not arrays and not objects:
            return start + token.start()
    return None


def standalone_fence(text: str):
    # Only Markdown line endings delimit fences. JSON strings can contain U+2028.
    lines = re.split(r"\r\n?|\n", text)
    fences = [i for i, line in enumerate(lines) if re.match(r"^[ \t]*(?:`{3,}|~{3,})", line)]
    if len(fences) != 2:
        return None
    opening, closing = fences
    if (re.fullmatch(r" {0,3}```(?:json)?[ \t]*", lines[opening], re.IGNORECASE)
            and re.fullmatch(r" {0,3}```[ \t]*", lines[closing])):
        return ("\n".join(lines[:opening]).strip(), "\n".join(lines[opening + 1:closing]),
                "\n".join(lines[closing + 1:]).strip())
    return None


def parse_json_object(text: str) -> Optional[dict]:
    def unique_fields(pairs):
        result = dict(pairs)
        if len(result) != len(pairs):
            raise ValueError("duplicate review field")
        return result

    def prose(part):
        # A complete quoted phrase in a heading is independent of the payload.
        outside = re.sub(r'"(?:[^"\\]|\\.)*"', "", part)
        # A second object or a loose objection cannot be discarded as a heading.
        if any(c in outside for c in '"{}') or incomplete_review(part):
            return False
        depth = 0
        for token in outside:
            if token == "[":
                depth += 1
            elif token == "]":
                depth -= 1
                if depth < 0:
                    return False
        return depth == 0

    candidates = [text]
    fence = standalone_fence(text)
    if fence:
        prefix, payload, suffix = fence
        if prose(prefix) and prose(suffix):
            candidates.append(payload)
    elif "```" not in text and "~~~" not in text:
        start, end = text.find("{"), text.rfind("}")
        if 0 <= start < end and prose(text[:start]) and prose(text[end + 1:]):
            candidates.append(text[start:end + 1])
    for candidate in candidates:
        try:
            value = json.loads(candidate, object_pairs_hook=unique_fields)
        except ValueError:
            continue
        if isinstance(value, dict):
            return value
    return None


def tail(path: Path, limit: int = 3000) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace")[-limit:]
    except OSError:
        return ""


def joined(items: Sequence[str]) -> str:
    return "\n".join(f"- {item}" for item in items) if items else "- (none)"
