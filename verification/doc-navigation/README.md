# Blind documentation navigation check

Use this manual check after regrouping topics or changing routes. It tests
whether a new reader starting at the root instructions can find a supported
answer. A correct answer can still reveal a misleading route.

## Run one question per session

From the repository root, export the committed revision without the questions,
answer key or hidden tests. Keep the facilitator's checkout outside the
reader's workspace. Leave a neutral note at the guide's path so the
maintenance link still resolves without giving away the answers.

```sh
snapshot=$(mktemp -d)
git archive HEAD -- . ':(exclude)verification/doc-navigation' ':(exclude)verification/contract-tests' | tar -x -C "$snapshot"
mkdir -p "$snapshot/verification/doc-navigation"
printf '%s\n' 'Facilitator materials are withheld during this exercise.' > "$snapshot/verification/doc-navigation/README.md"
```

Give each reader a fresh read-only session in the snapshot. Send only the
following prompt and **one** of the [eight questions](questions.md).
Do not share earlier answers or coach the reader.

> Read the root AGENTS.md first. Follow its routes and linked guides. You
> may look for a subject inside a named directory, search routed files and
> inspect configuration they point to. Stay in this snapshot. Do not search
> the entire tree, read source or tests, use history or the web, run builds,
> edit files or delegate. Answer in English in under 150 words. List the paths
> you opened in order, name the relevant heading or key and quote a short
> supporting passage. Flag conflicting guidance or anything you could not find.

## Score after all eight sessions

Check the actual files opened. Rerun a session that broke isolation or skipped
the starting point. Report two counts out of eight, keeping a short note on
each miss.

- **Supported answer** counts when the evidence covers every point below.
  Accept equivalent wording and alternate routes to authoritative sources.
- **Clear route** counts when the reader could reach the relevant evidence
  without hitting missing, stale or contradictory guidance. Count a conflict
  as a route miss even if the reader resolved it correctly.

| Question | Evidence to look for |
|---|---|
| 1 | [Maintenance principles](../../contributing/documentation.md) explain the owning contract, same commit, alternative, reason, cost and grounds to reconsider. |
| 2 | Trace [0015](../../design/decision-log.md#former-records) to [queue ownership](../../core/AGENTS.md#queue-boundary). Explain why the separate library owns the queue and why a local copy would break that boundary. |
| 3 | [Runtime coverage](../testing.md#test-runtimes) distinguishes compilation from running both consumers on Java 8. Explain the JUnit version constraint and when to revisit it. |
| 4 | [Concurrency cases](../testing.md#concurrency-cases) require a controlled race, allowed outcomes and independent evidence of body entry and exit. Explain why timing and future state alone fall short. |
| 5 | Check body suppression and the winning deadline cancellation against [terminal combine](../../design/task-group-terminal-combine.md) and both [English](../../docs/en/reference/diagnostics.md) and [Chinese](../../docs/zh/reference/diagnostics.md) diagnostics. |
| 6 | Distinguish [nested executor dependencies at admission](../../design/task-graph.md#admission-points) from simultaneous waits. Account for edges from different requests. |
| 7 | Check the order in [landing and deletion](../../design/proposal-lifecycle.md). Give remaining work a fresh ID and route first. In the implementation commit, move each landed decision’s motivation, invariants and rejection reasons to its owner. Keep the original marker in every receiving contract. Delete the original proposal and route in that commit. |
| 8 | Distinguish root coverage from the exact tests selected by [CI](../../.github/workflows/ci.yml). Include both prerequisite installs and the [full local test command](../../integrations/AGENTS.md). |

For comparisons, record the revision, reader model and effort with the scores
in the PR. Keep the questions, prompt and reader settings fixed across runs.
If an owning rule changes, update its scoring criteria with it.
