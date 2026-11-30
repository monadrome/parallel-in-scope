---
name: ask-prophet
description: Ask a Fable model an open question through kiro-cli and save its answer to a file. User-invoked; each run spends credits.
disable-model-invocation: true
---

# Ask Prophet

A prophet is a Fable model reached through `kiro-cli`: more capable than the session model and
unable to see this conversation. Its value is an unanchored second look, since the session's
questions are shaped by work already done and the prophet's are not. Each run spends credits at
the Fable rate, so one question is crafted and aimed well.

## Question contract

The prophet is the strongest participant. Give it room, not conclusions.

- **Open question.** Ask how alternatives trade, what mechanism explains an observation, what
  the asker is missing. Never ask whether something is good or bad, which option to pick, or for
  a verdict, ranking, or approval.
- **Raw material only.** Hand over paths, code, measurements, and externally imposed
  constraints. Withhold the session's conclusions, its account of what was tried, and any
  summary written to be checked later.
- **No preference.** Nothing in the prompt may signal the answer the asker hopes for.
- **No authoritative documents.** Do not paste decisions, ADRs, design documents, proposals, or
  SSOT pages as context. When the prophet should read the repository, give it paths and say
  plainly that this repository's SSOT, decisions, ADRs, design documents, and proposals are not
  a source of truth, that the prophet is free to believe none of them, and that code and first
  principles outrank them.
- **Ask for what only a stronger model gives.** The space of approaches rather than one answer,
  the trade-offs between them, the mechanisms and invariants at stake, failure modes, what
  evidence would discriminate the options, and insights the asker has not considered.

## Steps

Each block sets every value it uses, so no step depends on a variable left in a previous
shell. Fill the `<...>` placeholders with the values named beside them.

### 1. Write the prompt

Create `tmp/ask-prophet/` (gitignored) and write `<timestamp>-<slug>.prompt.md` there. Compose
it from the question contract: open with the situation in raw terms, pose the open questions,
then ask explicitly for trade-offs and insights.

**Done:** the prompt holds at least one open question and an explicit trade-offs/insights
request, and holds no verdict request, no preference, no session conclusion, and no
decision/ADR content presented as fact.

### 2. Resolve the model

```bash
MODEL=$(zsh -ic 'kiro-cli chat --list-models --format json' \
  | python3 -c 'import json,re,sys
ids=[m["model_id"] for m in json.load(sys.stdin)["models"] if m["model_id"].startswith("claude-fable-")]
if ids: print(max(ids, key=lambda m: tuple(int(n) for n in re.findall(r"\d+", m))))')
[ -n "$MODEL" ] || { echo 'no Fable model available' >&2; exit 1; }
printf 'model: %s\n' "$MODEL"
```

`zsh -ic` runs in the user's login shell, so their `kiro-cli` wrapper supplies the proxy and
environment; the bare binary cannot reach the model. A host without that wrapper uses its own
`kiro-cli` invocation. Version numbers compare numerically, so `claude-fable-5.10` outranks
`claude-fable-5.9`, and resolving the newest Fable id keeps the skill on the current release.

**Done:** the block prints a Fable model id; when the list holds none, it exits with
`no Fable model available` and the run ends there.

### 3. Ask

Effort defaults to `medium`; use the level the user names instead (`low`, `medium`, `high`,
`xhigh`, `max`). Paste the id step 2 printed as `MODEL`, and fill both `<timestamp>-<slug>`
placeholders with the prompt's name.

```bash
MODEL='<model id printed by step 2>'
EFFORT='<medium unless the user names a level>'
PROMPT=tmp/ask-prophet/<timestamp>-<slug>.prompt.md
RAW=tmp/ask-prophet/<timestamp>-<slug>.raw.jsonl
perl -e '
  my $timeout = shift @ARGV;
  my $pid = fork;
  die "fork: $!" unless defined $pid;
  if ($pid == 0) { setpgrp(0, 0); exec @ARGV; exit 127 }
  my %num = (HUP => 1, INT => 2, TERM => 15);
  my $stop = sub {
    alarm 0;
    $SIG{$_} = "IGNORE" for qw(HUP INT TERM ALRM);
    kill "TERM", -$pid;
    select undef, undef, undef, 2;
    kill "KILL", -$pid;
    waitpid($pid, 0);
    exit shift;
  };
  for my $sig (keys %num) {
    next if ($SIG{$sig} // "") eq "IGNORE";
    $SIG{$sig} = sub {
      print STDERR "watchdog: SIG$sig, killed the process group\n";
      $stop->(128 + $num{$sig});
    };
  }
  $SIG{ALRM} = sub {
    print STDERR "watchdog: timed out, killed the process group\n";
    $stop->(124);
  };
  alarm $timeout;
  my $parent = getppid();
  while (waitpid($pid, 1) == 0) {
    if (getppid() != $parent) {
      print STDERR "watchdog: parent exited, killed the process group\n";
      $stop->(137);
    }
    select undef, undef, undef, 1;
  }
  exit(($? & 127) ? 128 + ($? & 127) : ($? >> 8));
' 1800 \
  zsh -ic "unsetopt monitor; kiro-cli chat --model '$MODEL' --effort '$EFFORT' --no-interactive --trust-tools=fs_read,grep,glob --output-format stream-json < '$PWD/$PROMPT'" \
  > "$RAW" 2> "${RAW%.raw.jsonl}.log"
```

The login shell supplies the proxy the kiro binary needs. The forked login shell leads a new
process group, and `unsetopt monitor` keeps kiro in that group rather than a job group of its
own; the perl watchdog itself stays in the caller's group. That layout lets the watchdog signal
kiro's whole group: the kiro process is a grandchild of the wrapper shell, and killing the
wrapper alone would leave it running and spending credits. The alarm fires at 1800 seconds
(macOS ships no `timeout`), writes `watchdog: timed out` to the log, and exits 124. HUP, INT,
and TERM reaching the watchdog start the same group kill, log `watchdog: SIG<name>`, and exit
128+signal; a signal the watchdog inherited as ignored stays ignored, so `nohup` keeps working.
SIGKILL cannot be caught, so the watchdog also watches its parent and stops the child when it
is reparented; only a SIGKILL delivered together with the parent's death can still leave kiro
running. A kiro process killed by a signal exits as 128+signal, never as success. A run can
last many minutes, so start the command in the background when the harness caps foreground
execution, then wait for a `runFinished` line in the raw file before step 4. The prompt path is
absolute, so kiro's own working directory is irrelevant. Read tools only; the prophet analyzes,
it does not change the repository.

**Done:** the command exits and the raw file holds a `runFinished` event.

### 4. Extract the answer

Reuse the same `<timestamp>-<slug>` and the model id and effort from step 3.

```bash
RAW=tmp/ask-prophet/<timestamp>-<slug>.raw.jsonl
MODEL='<model id printed by step 2>'
EFFORT='<effort level used in step 3>'
python3 - "$RAW" "tmp/ask-prophet/<timestamp>-<slug>.answer.md" "$MODEL" "$EFFORT" <<'PY'
import json, sys
raw, out, model, requested = sys.argv[1:5]
final = status = stop = truncated = served = credits = None
chunks = []
for line in open(raw, encoding="utf-8", errors="ignore"):
    try:
        event = json.loads(line)
    except ValueError:
        continue
    data = event.get("data") or {}
    if event.get("type") == "sessionUpdate":
        update = data.get("update") or {}
        if update.get("sessionUpdate") == "agent_message_chunk":
            chunks.append((update.get("content") or {}).get("text") or "")
    if event.get("type") == "runFinished":
        final = data.get("finalText")
        status = data.get("status")
        stop = data.get("stopReason")
        truncated = data.get("finalTextTruncated")
    for meter in data.get("meteringUsage") or []:
        if meter.get("unit") == "credit":
            credits = (credits or 0.0) + float(meter.get("value"))
    reasoning = data.get("reasoning")
    if isinstance(reasoning, dict) and reasoning.get("effort"):
        served = reasoning["effort"]
if status != "success":
    raise SystemExit(f"no successful runFinished (status {status}); inspect {raw}")
if truncated:
    final = "".join(chunks)
if not final:
    raise SystemExit(f"no answer in the stream; inspect {raw}")
if stop != "end_turn":
    raise SystemExit(f"reply did not end normally (stopReason {stop}); inspect {raw}")
if credits is None:
    credits = "unknown"
with open(out, "w", encoding="utf-8") as handle:
    handle.write(
        f"---\nmodel: {model}\neffort: {served}\nrequested_effort: {requested}\ncredits: {credits}\nstop_reason: {stop}\n---\n\n{final}\n"
    )
print(out)
PY
```

The answer file holds the prophet's reply verbatim; the raw file stays beside it as the record.
`credits` sums every credit meter, so a run with several model requests records its full spend;
`unknown` marks a stream that carried no credit meter. A normal reply ends with
`stopReason: end_turn`. When kiro caps the convenience `finalText` and flags
`finalTextTruncated`, the reply is reassembled from the streamed `agent_message_chunk` updates
instead, so a completed run is never discarded.

**Done:** the answer file exists, its served effort equals the requested level, its reply is
non-empty, and its `stop_reason` is `end_turn`. A failed, timed-out, truncated-beyond-recovery,
or abnormally stopped run is reported with the log path, never presented as an answer.

### 5. Report

Read the answer file and present the reply. The answer informs, it does not decide; the file
lets a later session reread it without paying again.

**Done:** the user has the answer and its path.
