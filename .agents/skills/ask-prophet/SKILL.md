---
name: ask-prophet
description: Ask a Fable model, through kiro-cli, one open question about this repository and save its answer as a rereadable file. Invoked only explicitly by the user.
disable-model-invocation: true
---

# Ask prophet

The prophet is a Fable model reached through `kiro-cli`. It is more capable than you, so it gets
the questions you cannot answer well yourself: what forces are at play, what each trade-off
costs, what everyone here has stopped seeing. It reads the code itself and forms its own view;
your job is to aim it, run it, and keep the answer.

`scripts/ask_prophet.py` owns the mechanics: model choice, isolation from repository
instructions, the framing preamble in `templates/preamble.md`, watchdogs, signal handling, and
the answer file. Run it with `--help` for its options. `references/kiro-cli.md` records the
host behavior it relies on.

## 1. Settle the effort

Use `medium` unless the user named a level (`low`, `medium`, `high`, `xhigh`, `max`).
Pass it explicitly with `--effort`; the host's kiro-cli settings default Fable to `xhigh`, and
that default wins whenever the flag is missing or rejected.

_Done when_ one effort level is chosen and its source (default or the user's words) is known.

## 2. Write one open question

Write the question to a scratch file outside the repository (for example under `$TMPDIR`).
A question has three parts and nothing else:

- **Subject**: what the user is working on, in a sentence, with the code paths where reading
  should start (source and test files, packages, modules).
- **Ask**: one open question. Ask for the forces, the trade-offs and their costs, the failure
  modes, the assumptions worth attacking, or the questions the user should be asking instead.
- **Shape** (optional): a length bound or a focus the user asked for.

The prophet arrives with a clean mind, and the question keeps it that way:

- It stays open-ended. A request for a verdict, a choice among options, a ranking, a score, or an
  approval wastes the prophet; turn it into "what does each path cost and what would make it
  fail?" The script refuses questions that read as verdict requests (exit 2, `LINT:` lines);
  rewrite them. Use `--skip-lint` only when the matched phrase is not asking for a verdict
  (for example, a quoted identifier); the answer file records that it was skipped.
- It carries only the user's goal and pointers into code. Facts you checked, your conclusions,
  the user's preferences, and links to decision logs, ADRs, design documents, contracts, or
  proposals stay out; the preamble already tells the prophet that those documents are not a
  source of truth and that code and first principles outrank them.

_Done when_ the file holds one question with a subject that points at code, an open ask, and no
pre-checked facts, preferences, or document citations.

## 3. Run it

Run from the checkout the question is about:

```bash
python3 .agents/skills/ask-prophet/scripts/ask_prophet.py \
  --question-file "<absolute path of the question file>" --effort medium
```

On this host the kiro-cli binary needs the proxy; when `HTTPS_PROXY` is unset, the script adopts
the login shell's `kiro_proxy_env` variables and stops early only if that fails too.

- A medium run that reads a dozen files took about 2.5 minutes and 14 credits; Fable bills at
  6x and every file it reads grows the context it pays for. The script stops the run after
  28 minutes in total or 15 minutes without an event (`--timeout`, `--idle-timeout`).
- When your shell tool cannot wait that long, use the tool's background execution and read the
  log when the process exits. Do not launch the runner with a bare shell `&` from a shell that
  then exits: a runner that starts without a supervising process refuses to start, and one that
  loses the process that launched it stops the run, so a killed session never leaves a paid run
  going.

The script prints one JSON line: `answer_file`, `status`, `problems`, served model and effort,
`credits`, and duration. Exit 0 means `status: ok`.

_Done when_ the script has exited and its JSON line is read.

## 4. Keep and relay the answer

The answer file is Markdown under `<main checkout>/.agents/prophet/`, shared by every worktree
and ignored by git. Its front matter records the question's commit, the requested and served
model and effort, credits, duration, kiro-cli version, and session id; the raw event stream sits
beside it as `<name>.events.jsonl`.

- `ok`: tell the user the file path, the served model and effort, and the credits, then relay
  the answer's substance faithfully, its uncertainty included.
- `partial` or `failed`: report each entry in `problems` and the file path. Re-asking spends
  credits again, so ask the user before re-running.

The answer is input to the user's thinking, not a decision. Proposals in it wait for the user's
direction before anyone acts on them.

_Done when_ the user has the file path, the status, the served model, effort and credits, and
the answer or the problems.
