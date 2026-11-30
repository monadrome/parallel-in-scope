# kiro-cli behavior behind ask-prophet

Verified on kiro-cli 3.7.1 on macOS on 2026-11-30, from `/tmp` and from this repository.
Re-verify after a kiro-cli upgrade; the runner reports status `partial` when a fact it depends
on stops holding.

## Model

`kiro-cli chat --list-models --format json` offers `claude-fable-5.1` (rate multiplier 6.0, 1M
context; its description says AWS retains inputs and outputs for abuse detection). The runner
picks the highest-versioned model id containing `fable`; `--model` overrides it.

## Engine

Headless runs use engine v2 (the `runStarted` event reports `"engine":"v2"`). The runner pins
`--agent-engine v2` and flags any other engine. Workspace agents in `<cwd>/.kiro/agents/` load
on v2 without a trust prompt.

## Effort

Fable accepts `low`, `medium`, `high`, `xhigh`, `max` (model default `high`). The user's
`~/.kiro/settings/cli.json` defaults it to `xhigh`, and `--effort medium` overrides that: the
stream metadata settles on `medium`, and the session record holds
`rts_model_state.additional_fields.overrides.output_config.effort = "medium"`.

An invalid level is not an error: kiro-cli warns `failed to set effort ...` on stderr, exits 0,
and serves the settings default. The runner restricts `--effort` to the five levels, treats that
warning as a problem, and compares the served effort with the requested one.

## Context isolation

The default `kiro_default` agent loads `AGENTS.md`, `README.md`, and `AmazonQ.md` from the cwd,
workspace and user skills, and `~/.kiro/steering/**`. Running kiro-cli in the repository would
hand the prophet this repository's instructions as context.

The runner instead runs kiro-cli in a fresh temporary directory holding a `prophet` agent with
`resources: []`, no MCP servers, no hooks, and only `read`, `grep`, `glob` (all in
`allowedTools`, so no prompts). Context usage dropped from 2.02% to 1.41% of 1M on the first
request. Absolute paths outside the cwd were readable with those tools. The temporary directory
is removed after the run.

## Output format

`--output-format stream-json` gives JSON Lines: `runStarted`, `metadata` (session id, effort,
`meteringUsage`, `turnDurationMs`), `sessionUpdate` (`agent_message_chunk`,
`agent_thought_chunk`, `tool_call`, `tool_call_update`), then `runFinished` (`status`,
`stopReason`, `finalText`, `finalTextTruncated`) or `runError`.

`finalText` concatenates every assistant message, including narration before tool calls ("Let me
read X"). The runner takes the answer from the last assistant message without a tool use in
`~/.kiro/sessions/cli/<session>.jsonl`, falling back to stream chunks after the last tool call,
then to `finalText`.

## Served model and session store

The stream never names the served model. The session record
`~/.kiro/sessions/cli/<session>.json` has `conversation_metadata.user_turn_metadatas[].model`;
the runner records it and flags a mismatch or an unconfirmed model. Every run leaves a session
under `~/.kiro/sessions/cli/`.

## Metering

`meteringUsage` is a list with one entry per model request in the turn, in credits; the runner
sums them. The stream sum and the session record's `metering_usage` matched to full precision in
a Fable run (14.0942 credits).

## Proxy

On this host the kiro-cli binary cannot reach the backend without
`HTTPS_PROXY=http://127.0.0.1:8118`; the login shell defines `kiro_proxy_env` to export the
proxy variables for one command. With them unset, kiro-cli exits 1 with `runError` "The model
'claude-haiku-5.5' is not available" and stderr "failed to set effort 'low': model does not
support additional fields". The error does not mention the network.

When `HTTPS_PROXY` is unset, the runner asks the login shell for the variables
(`zsh -ic 'kiro_proxy_env env'`) and adopts them, so the documented command stays a plain
`python3` call whose signals and parent are its own. The lookup runs in its own session with
stdin closed, so a backgrounded runner is not stopped by job control. It stops early only when
that lookup also fails, and adds a proxy hint to any "is not available" error.

## Processes and interruption

`kiro-cli chat` spawns a `kiro-cli acp --agent-engine=v2` worker in the same process group.
SIGTERM to the parent alone: exit 143, no `runFinished`, and the worker went away. SIGALRM to
the parent alone (`perl -e 'alarm ...'` wrapper): exit 142, the worker stayed alive for a while
and then exited on its own.

The runner starts kiro-cli in its own session (`start_new_session=True`), and on timeout, idle
timeout, SIGINT, SIGTERM, or SIGHUP it sends SIGTERM to the whole group, waits up to 10 seconds
for every member to exit, then SIGKILLs the group. A signal the runner inherited as ignored stays
ignored, so `nohup` keeps working. It requires a supervising process: a runner that starts with
no parent (for example `nohup ... &` from a shell that exits before the interpreter starts)
refuses to start, and one whose launcher disappears stops the group, so a killed session does
not leave a paid run going. Background runs therefore use the harness's background execution,
whose supervisor stays alive. The runner cannot stop kiro-cli if the runner itself is killed with
SIGKILL or stopped.

## Verification

| Case | Result |
|---|---|
| Verdict question ("Should we ... Which option is better?") | exit 2, two `LINT:` matches, no model call |
| `--effort extreme` | argparse rejects it |
| `HTTPS_PROXY` unset and the `kiro_proxy_env` lookup fails | stops before calling kiro-cli |
| Haiku, low, reads `pom.xml` | `ok`, served model and effort confirmed, 0.011 credits, 14 s, answer without narration |
| Haiku, SIGTERM to the runner after 12 s | `failed` ("interrupted by SIGTERM", "empty answer"), answer file written, no orphan worker |
| Haiku, `--timeout 14` | `failed` ("timeout after 14s"), no orphan worker |
| Haiku, parent shell killed after 3 s | `failed` ("stopped: parent process exited"), no orphan worker, 1.3 s |
| Fable, medium, open question about cancellation versus TTL snapshots in `core/` | `ok`, `claude-fable-5.1` at `medium`, 11 tool calls, 141 s, 14.09 credits |
| Haiku, low, reads `pom.xml` with `HTTPS_PROXY` unset, resolved through `kiro_proxy_env` | `ok`, served model and effort confirmed, 0.0721 credits, 38 s |
| Fake kiro-cli: no metering, no `stopReason`, exit 3 | `partial`; problems list the missing stop reason, the exit code, the missing meter, and the unconfirmed model; answer kept, credits `null` |
| Fake kiro-cli: SIGHUP inherited as ignored, HUP sent mid-run | run completes; the inherited ignore is respected |
| Fake kiro-cli, runner started with no supervising process | refuses to start; no kiro-cli run |
| Fake kiro-cli, backgrounded on a pty with `HTTPS_PROXY` unset | completes; the proxy lookup is not stopped by job control |

## Risks

- **Cost.** 14 credits for one medium question is about 0.14% of the 10,000-credit monthly KIRO
  POWER pool recorded in the user-level `llm-aware` registry, and cost grows with how much the
  prophet reads. The runner reports credits each time; there is no budget cap.
- **Session store coupling.** Served model, served effort, and the clean answer come from
  kiro-cli's undocumented session files. A kiro-cli upgrade that moves them makes the runner
  report "served model not confirmed" (status `partial`) rather than fail silently, but the
  answer would then fall back to stream chunks.
- **Engine v2.** The runner pins v2. If kiro-cli retires v2 for headless runs, the
  workspace-agent isolation and the event shapes need re-verifying on v3.
- **Lint is a heuristic.** The patterns catch common verdict shapes ("should we", "which option
  is better", "is it good", "approve", "rank these", "yes or no"); they will miss rephrasings
  and may flag a quoted identifier. `--skip-lint` is recorded in the answer file.
- **Read access is the whole repository.** The prophet may still read ADRs and design documents
  on its own; the preamble tells it they carry no authority. Denying them by path would also
  hide code-adjacent context and was not attempted.
- **Data retention.** Fable's model description says AWS retains inputs and outputs for abuse
  detection. Everything the prophet reads from the repository leaves the host.
- **Long runs and harness timeouts.** The default total timeout is 28 minutes to fit a 30-minute
  shell-tool limit; `xhigh`/`max` questions may need `--timeout` raised and a background run.
