#!/usr/bin/env python3
"""Ask a Fable model one open question through kiro-cli and save the answer as Markdown.

The run is isolated: kiro-cli starts in a fresh temporary directory holding a
read-only agent with no resources, so no AGENTS.md, steering, README, or skill
list reaches the model. The model reads the repository only through its tools.
If the runner's own parent disappears, the runner stops the model run, so a
killed session does not leave a paid run going.
"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import queue
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

SKILL_DIR = Path(__file__).resolve().parents[1]
PREAMBLE = SKILL_DIR / "templates" / "preamble.md"
EFFORTS = ("low", "medium", "high", "xhigh", "max")
SESSIONS = Path.home() / ".kiro" / "sessions" / "cli"
KILL_GRACE_SECONDS = 10

# Question shapes that ask for a verdict, a choice, a ranking, or approval.
VERDICT_PATTERNS = [
    r"\bshould (we|i|you|it|this|they)\b",
    r"\bwhich (option|one|approach|design|alternative|choice)\b.*\b(better|best|pick|choose|prefer)",
    r"\b(is|are) (it|this|that|these|those|the \w+) (good|bad|better|worse|ok|okay|correct|right|wrong|sound|fine)\b",
    r"\bgood or bad\b|\bbetter or worse\b|\bpros and cons\b.*\bverdict\b",
    r"\b(approve|approval|sign[- ]off|verdict|thumbs up)\b",
    r"\b(rank|ranking|score|grade|rate) (these|the|them|this|each)\b",
    r"\b(pick|choose|select) (one|the best|between)\b",
    r"\byes or no\b",
    r"\bdo you agree\b|\bam i right\b",
]

AGENT_CONFIG = {
    "name": "prophet",
    "description": "Read-only consultant with no preloaded resources",
    "prompt": None,
    "mcpServers": {},
    "includeMcpJson": False,
    "tools": ["read", "grep", "glob"],
    "allowedTools": ["read", "grep", "glob"],
    "resources": [],
    "toolsSettings": {},
    "hooks": [],
    "model": None,
}


def now() -> str:
    return dt.datetime.now().astimezone().isoformat(timespec="seconds")


def git(repo: Path, *args: str) -> str:
    out = subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True)
    return out.stdout.strip() if out.returncode == 0 else ""


def default_out_dir(repo: Path) -> Path:
    # The main checkout is shared by every worktree, so answers stay rereadable
    # from later sessions in any worktree. `.agents/*` is ignored by git.
    common = git(repo, "rev-parse", "--path-format=absolute", "--git-common-dir")
    main = Path(common).parent if common else repo
    return main / ".agents" / "prophet"


def lint(question: str) -> list[str]:
    lowered = question.lower()
    return [p for p in VERDICT_PATTERNS if re.search(p, lowered)]


def pick_model(requested: str | None) -> tuple[str, float | None]:
    out = subprocess.run(
        ["kiro-cli", "chat", "--list-models", "--format", "json"], capture_output=True, text=True
    )
    if out.returncode != 0:
        sys.exit(f"ERROR: kiro-cli chat --list-models failed: {out.stderr.strip()}")
    models = json.loads(out.stdout)["models"]
    by_id = {m["model_id"]: m for m in models}
    if requested:
        if requested not in by_id:
            sys.exit(f"ERROR: model {requested!r} is not offered; offered: {', '.join(by_id)}")
        return requested, by_id[requested].get("rate_multiplier")
    fables = [m for m in models if "fable" in m["model_id"].lower()]
    if not fables:
        sys.exit("ERROR: no Fable model offered by kiro-cli chat --list-models")

    def version(m: dict) -> tuple[int, ...]:
        return tuple(int(n) for n in re.findall(r"\d+", m["model_id"]))

    best = max(fables, key=version)
    return best["model_id"], best.get("rate_multiplier")


def slugify(text: str) -> str:
    words = re.findall(r"[a-z0-9]+", text.lower())[:8]
    return "-".join(words)[:60] or "question"


def yaml_value(value) -> str:
    # JSON scalars are valid YAML, which keeps quoting correct without a YAML library.
    return json.dumps(value, ensure_ascii=False)


class Run:
    def __init__(self) -> None:
        self.session_id: str | None = None
        self.engine: str | None = None
        self.effort_seen: str | None = None
        self.credits = 0.0
        self.metering_seen = False
        self.turn_ms: int | None = None
        self.status = "no-result"
        self.stop_reason: str | None = None
        self.final_text: str | None = None
        self.final_truncated = False
        self.chunks: list[str] = []
        self.tool_calls = 0
        self.error: str | None = None

    def feed(self, event: dict) -> None:
        kind, data = event.get("type"), event.get("data") or {}
        if kind == "runStarted":
            self.engine = data.get("engine")
        elif kind == "metadata":
            self.session_id = data.get("sessionId") or self.session_id
            effort = (data.get("reasoning") or {}).get("effort")
            if effort:
                self.effort_seen = effort
            for item in data.get("meteringUsage") or []:
                if item.get("value") is not None:
                    self.metering_seen = True
                    self.credits += float(item.get("value") or 0)
            if data.get("turnDurationMs") is not None:
                self.turn_ms = data["turnDurationMs"]
        elif kind == "sessionUpdate":
            self.session_id = data.get("sessionId") or self.session_id
            update = data.get("update") or {}
            tag = update.get("sessionUpdate")
            if tag == "agent_message_chunk":
                self.chunks.append((update.get("content") or {}).get("text") or "")
            elif tag == "tool_call":
                self.tool_calls += 1
                self.chunks = []  # text before a tool call is narration, not the answer
        elif kind == "runFinished":
            self.session_id = data.get("sessionId") or self.session_id
            self.status = data.get("status") or "unknown"
            self.stop_reason = data.get("stopReason")
            self.final_text = data.get("finalText")
            self.final_truncated = bool(data.get("finalTextTruncated"))
        elif kind == "runError":
            self.status = "error"
            self.error = data.get("message")


def wait_group(child: subprocess.Popen, seconds: float) -> bool:
    """Wait until the leader and every process in its group (the `kiro-cli acp` worker) exit."""
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        child.poll()
        try:
            os.killpg(child.pid, 0)
        except ProcessLookupError:
            child.wait()
            return True
        except PermissionError:
            pass
        time.sleep(0.2)
    return False


def session_record(session_id: str | None) -> dict:
    """Served model, effort override, and metering as kiro-cli stored them."""
    if not session_id:
        return {}
    path = SESSIONS / f"{session_id}.json"
    if not path.is_file():
        return {}
    try:
        state = json.loads(path.read_text(encoding="utf-8"))["session_state"]
    except (OSError, ValueError, KeyError):
        return {}
    turns = state.get("conversation_metadata", {}).get("user_turn_metadatas") or []
    overrides = (state.get("rts_model_state", {}).get("additional_fields") or {}).get("overrides") or {}
    effort = (overrides.get("output_config") or {}).get("effort") or (overrides.get("reasoning") or {}).get("effort")
    credits = sum(float(m.get("value") or 0) for t in turns for m in t.get("metering_usage") or [])
    return {
        "models": sorted({t.get("model") for t in turns if t.get("model")}),
        "effort": effort,
        "credits": credits,
    }


def last_assistant_text(session_id: str | None) -> str | None:
    if not session_id:
        return None
    path = SESSIONS / f"{session_id}.jsonl"
    if not path.is_file():
        return None
    text = None
    for line in path.read_text(encoding="utf-8").splitlines():
        try:
            rec = json.loads(line)
        except ValueError:
            continue
        if rec.get("kind") != "AssistantMessage":
            continue
        content = rec["data"].get("content", [])
        if any(c.get("kind") == "toolUse" for c in content):
            text = None  # narration before a tool call, not the answer
            continue
        parts = [c.get("data") for c in content if c.get("kind") == "text"]
        joined = "".join(p for p in parts if isinstance(p, str)).strip()
        if joined:
            text = joined
    return text


def resolve_proxy() -> None:
    """Adopt the login shell's kiro proxy variables when the caller has none."""
    if os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy"):
        return
    try:
        out = subprocess.run(
            ["zsh", "-ic", "kiro_proxy_env env"], capture_output=True, text=True, timeout=30,
            stdin=subprocess.DEVNULL, start_new_session=True,
        )
    except (OSError, subprocess.SubprocessError):
        return
    if out.returncode != 0:
        return
    for line in out.stdout.splitlines():
        name, sep, value = line.partition("=")
        if sep and value and name.lower() in ("http_proxy", "https_proxy", "no_proxy"):
            os.environ[name] = value


def main() -> int:
    parent = os.getppid()
    if parent == 1:
        sys.exit(
            "ERROR: the runner has no supervising process to watch; the caller exited before the "
            "runner started. Run it from a live shell, or use the harness's background execution."
        )
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--question-file", required=True, type=Path, help="Markdown file holding the question")
    ap.add_argument("--effort", default="medium", choices=EFFORTS)
    ap.add_argument("--model", help="kiro-cli model id; default: newest offered Fable model")
    ap.add_argument("--repo", type=Path, default=Path.cwd(), help="checkout the model may read")
    ap.add_argument("--out-dir", type=Path, help="default: <main checkout>/.agents/prophet")
    ap.add_argument("--timeout", type=int, default=1680, help="total seconds before the run is stopped")
    ap.add_argument("--idle-timeout", type=int, default=900, help="seconds without any event before stopping")
    ap.add_argument("--skip-lint", action="store_true", help="send even if the verdict lint matches")
    args = ap.parse_args()

    question = args.question_file.read_text(encoding="utf-8").strip()
    if not question:
        sys.exit("ERROR: the question file is empty")
    hits = lint(question)
    if hits and not args.skip_lint:
        print("LINT: the question reads as a request for a verdict, choice, ranking, or approval:")
        for h in hits:
            print(f"  matched /{h}/")
        print("Rewrite it as an open question about trade-offs, forces, or insights.")
        return 2

    resolve_proxy()
    if not (os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")):
        sys.exit(
            "ERROR: HTTPS_PROXY is not set and the login shell's kiro_proxy_env did not supply it. "
            "On this host kiro-cli needs the proxy; without it the backend answers "
            "'The model ... is not available'."
        )
    if shutil.which("kiro-cli") is None:
        sys.exit("ERROR: kiro-cli is not on PATH")

    repo = Path(git(args.repo, "rev-parse", "--show-toplevel") or args.repo).resolve()
    commit = git(repo, "rev-parse", "HEAD") or "unknown"
    dirty = bool(git(repo, "status", "--porcelain"))
    model, rate = pick_model(args.model)
    version = subprocess.run(["kiro-cli", "--version"], capture_output=True, text=True).stdout.strip()

    out_dir = (args.out_dir or default_out_dir(repo)).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    stamp = dt.datetime.now().strftime("%Y%m%d-%H%M%S")
    stem = out_dir / f"{stamp}-{slugify(question)}"
    answer_path = stem.with_suffix(".md")
    events_path = Path(f"{stem}.events.jsonl")
    stderr_path = Path(f"{stem}.stderr.log")

    prompt = PREAMBLE.read_text(encoding="utf-8").format(repo=repo, commit=commit, question=question)
    if os.getppid() != parent:
        sys.exit("ERROR: the parent process exited before the run started")

    workspace = Path(tempfile.mkdtemp(prefix="ask-prophet-"))
    (workspace / ".kiro" / "agents").mkdir(parents=True)
    (workspace / ".kiro" / "agents" / "prophet.json").write_text(json.dumps(AGENT_CONFIG), encoding="utf-8")

    cmd = [
        "kiro-cli", "chat", "--no-interactive", "--agent-engine", "v2", "--agent", "prophet",
        "--model", model, "--effort", args.effort, "--output-format", "stream-json", "--wrap", "never",
        prompt,
    ]
    started, t0 = now(), time.monotonic()
    run = Run()
    stop_cause: str | None = None

    with open(events_path, "w", encoding="utf-8") as events, open(stderr_path, "w", encoding="utf-8") as errf:
        child = subprocess.Popen(
            cmd, cwd=workspace, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=errf,
            text=True, start_new_session=True,  # own process group: the acp child dies with it
        )

        def stop_group(cause: str) -> None:
            nonlocal stop_cause
            stop_cause = stop_cause or cause
            for sig in (signal.SIGTERM, signal.SIGKILL):
                try:
                    os.killpg(child.pid, sig)
                except ProcessLookupError:
                    return
                if wait_group(child, KILL_GRACE_SECONDS):
                    return

        def on_signal(signum, _frame) -> None:
            raise KeyboardInterrupt(signal.Signals(signum).name)

        handled_signals = [
            sig for sig in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)
            if signal.getsignal(sig) != signal.SIG_IGN
        ]
        for sig in handled_signals:
            signal.signal(sig, on_signal)

        lines: queue.Queue = queue.Queue()
        reader = threading.Thread(target=lambda: [lines.put(l) for l in child.stdout] + [lines.put(None)], daemon=True)
        reader.start()
        last_event = time.monotonic()
        try:
            while True:
                if os.getppid() != parent:
                    stop_group("parent process exited")
                    break
                if time.monotonic() - t0 > args.timeout:
                    stop_group(f"timeout after {args.timeout}s")
                    break
                if time.monotonic() - last_event > args.idle_timeout:
                    stop_group(f"no event for {args.idle_timeout}s")
                    break
                try:
                    line = lines.get(timeout=1)
                except queue.Empty:
                    continue
                if line is None:
                    break
                last_event = time.monotonic()
                events.write(line)
                events.flush()
                try:
                    run.feed(json.loads(line))
                except ValueError:
                    continue
        except KeyboardInterrupt as exc:
            stop_group(f"interrupted by {exc.args[0] if exc.args else 'SIGINT'}")
        finally:
            for sig in handled_signals:
                signal.signal(sig, signal.SIG_DFL)
            if not wait_group(child, KILL_GRACE_SECONDS):
                stop_group("process group still alive after its last event")
    exit_code = child.returncode
    shutil.rmtree(workspace, ignore_errors=True)
    duration = round(time.monotonic() - t0, 1)

    stderr_text = stderr_path.read_text(encoding="utf-8")
    record = session_record(run.session_id)
    served_models = record.get("models") or []
    served_effort = record.get("effort") or run.effort_seen
    credits = record.get("credits") if record.get("credits") else (run.credits if run.metering_seen else None)

    # finalText joins every assistant message, including narration before tool calls
    # ("Let me read X"). The last assistant message is the answer itself.
    answer = last_assistant_text(run.session_id) or "".join(run.chunks).strip()
    if not answer and run.final_text and not run.final_truncated:
        answer = run.final_text.strip()

    problems = []
    if stop_cause:
        problems.append(f"stopped: {stop_cause}")
    if run.error:
        problems.append(f"runError: {run.error}")
        if "is not available" in run.error:
            problems.append("hint: check HTTPS_PROXY; without the proxy this host reports models as unavailable")
    if run.status != "success" and not stop_cause and not run.error:
        problems.append(f"run status {run.status!r}")
    if run.stop_reason not in (None, "end_turn"):
        problems.append(f"stop reason {run.stop_reason!r}")
    elif run.status == "success" and run.stop_reason != "end_turn":
        problems.append("stop reason missing")
    if run.status == "success" and not stop_cause and exit_code not in (0, None):
        problems.append(f"kiro-cli exit code {exit_code}")
    if "failed to set effort" in stderr_text:
        problems.append("kiro-cli could not set the requested effort (it falls back silently)")
    if served_effort and served_effort != args.effort:
        problems.append(f"served effort {served_effort!r} differs from requested {args.effort!r}")
    if not served_effort:
        problems.append("served effort not confirmed from the kiro-cli session record")
    if credits is None:
        problems.append("no credit metering reported")
    if served_models and served_models != [model]:
        problems.append(f"served model(s) {served_models} differ from requested {model!r}")
    if not served_models:
        problems.append("served model not confirmed from the kiro-cli session record")
    if run.engine != "v2":
        problems.append(f"engine {run.engine!r}, expected 'v2'")
    if not answer:
        problems.append("empty answer")
    status = "ok" if not problems else ("partial" if answer else "failed")

    meta = {
        "status": status,
        "problems": problems,
        "asked_at": started,
        "finished_at": now(),
        "duration_seconds": duration,
        "turn_duration_ms": run.turn_ms,
        "repo": str(repo),
        "commit": commit,
        "worktree_dirty": dirty,
        "model_requested": model,
        "model_served": served_models,
        "effort_requested": args.effort,
        "effort_served": served_effort,
        "credits": round(credits, 4) if credits is not None else None,
        "rate_multiplier": rate,
        "tool_calls": run.tool_calls,
        "engine": run.engine,
        "kiro_cli_version": version,
        "kiro_exit_code": exit_code,
        "session_id": run.session_id,
        "lint_skipped": bool(hits and args.skip_lint),
        "events_file": events_path.name,
        "stderr_file": stderr_path.name if stderr_text.strip() else None,
    }
    body = ["---"]
    body += [f"{k}: {yaml_value(v)}" for k, v in meta.items()]
    body += ["---", "", "# Question", "", question, "", "# Answer", "", answer or "_No answer was produced._", ""]
    answer_path.write_text("\n".join(body), encoding="utf-8")
    if not stderr_text.strip():
        stderr_path.unlink()

    print(json.dumps({"answer_file": str(answer_path), **{k: meta[k] for k in (
        "status", "problems", "model_served", "effort_served", "credits", "duration_seconds")}}))
    return 0 if status == "ok" else 1


if __name__ == "__main__":
    sys.exit(main())
