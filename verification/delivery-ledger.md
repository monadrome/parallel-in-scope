# Delivery ledger

## What the historical sample tells us

Among 127 selected deliveries from November 5 through December 12, 2026, 63 recorded
adversarial review. Of the 62 with a confirmed-cluster count, 36 had at least one
confirmed cluster. Nine of those 36 recorded no local gate failure. When assessing a
review rule, check what reviewers found on changes with clean local runs. A clean
run alone cannot tell us whether review would contribute.

Among records with usable counts, the contract route had 26 positive records
out of 43 and the concurrency route had 12 out of 25. Routes overlap. A confirmed
finding can concern documentation drift, as in the core diagnostic logging change.
Inspect the underlying finding before attributing a runtime failure to a change.

Count each delivery once across rounds. A positive count in any adversarial round
qualifies. Missing counts remain unknown. Of 79 records with a nonempty gate failure
map, 27 named either `mvn test` or `mvn-test`. Normalize command names before comparing
gates and separate expected regression failures, environmental problems and defects.
The records do not consistently identify unique bugs, severity, review cost or causality.
Do not use these frequencies to rank tools or estimate a project-wide defect rate.

Routine collection stopped. The report command still supports explicitly requested
samples. To reproduce this sample in a full clone, extract the tree immediately before
the commit that retired the records into a fresh directory.

```bash
retirement=$(git log -1 --format=%H --diff-filter=D -- ledger/2026-11-05-process-ledger.json)
test -n "$retirement" || exit 1
sample=$(mktemp -d)
git archive "${retirement}^" ledger/ | tar -x -C "$sample"
python3 scripts/process-metrics.py report --ledger "$sample/ledger"
```

The JSON files contain `reviews.adversarial[].clusters.confirmed` and `gates.failures`.
Use the original records for intersections between fields. The aggregate report alone
does not preserve every relationship.

## Report

```bash
python3 scripts/process-metrics.py report
python3 scripts/process-metrics.py report --json
```

Both commands read existing records without writing files. The report includes one row per
record, rule findings and dispositions, local gate failures and reviewer usage where available.
The records cover selected changes. Missing usage data makes total costs and comparisons
between reviewers unreliable. Finding counts across rounds can include the same problem more
than once.

For a broader evaluation, `--scan <directory>` adds review runs absent from the records.
It matches by benchmark run ID or refactoring plan head and can include undelivered work.
`--ci N` queries the last N GitHub Actions runs via `gh` for failures by workflow and job.

## When to record

Only collect new data for an explicit request to evaluate a specific workflow. Define the
question and sample first. For example, to assess whether a rule merits an automated check,
sample its findings and their dispositions. A request to review a change or to read a report
does not authorize new records or archives.

For historical comparisons, a code delivery changes Java sources or tests, build or CI
configuration, or executable scripts and tools. Earlier collection targeted non-mechanical
code deliveries, including issue-runner sessions.

After committing the changes in the sample, `record` writes `ledger/<date>-<topic>.json`
locally. Choose a unique topic and pass the starting ref if it differs from the branch
upstream. Include only evidence relevant to the evaluation. If recording a change with
skipped assurance, copy the disposition into `--note`. For a rule evaluation, set
`run_dir` to the refactoring review directory and adjust the topic and route for the sample.

```bash
python3 scripts/process-metrics.py record --topic rule-review --route other \
  --refactoring "$run_dir"
```

Use `--base` to override the upstream. Pass `--adversarial` once per run in round order,
including failures and timeouts. For [PIT verification](pit.md), pass `--pit` once per
selected archived XML file. A directory scan can include earlier attempts and renamed
reports in subdirectories. Use a directory only if every mutation report belongs in the
sample.

Move new local records outside the worktree before cleanup. Use `report --ledger <directory>`
to read them there. If the user also requests a review archive, omit raw logs, agent output,
snapshots and sensitive data. Preserve historical files.

## Fields

| Field | Source | Meaning |
|---|---|---|
| `routes` | self-reported | Task Routes rows that applied: `mechanical`, `defect`, `contract`, `concurrency`, `docs`, `dependency`, `release`, or `other` |
| `change` | git | Commit subjects of `--base..HEAD` and the diff's file, insertion, and deletion counts |
| `reviews.adversarial` | llm-review-bench run | Run status; per reviewer system: status, attempts, total duration, finding verdict counts, and usage from the newest evaluation; deduplicated cluster verdict counts |
| `reviews.refactoring` | refactoring-review run | Each merged finding's rules, tier, scope, `mechanizable` flag, and disposition from the report's Dispositions table (`applied`, `rejected`, `deferred`, `review`, `reverted`, or `unknown` when the report is missing or the cell does not start with one of these) |
| `gates.failures` | self-reported | Per required local check (Commands, Verification And Completion): runs that failed on this change before it passed. Count every failed run, including ones fixed within a minute |
| `pit` | `mutations.xml` | Raw status counts and the inconclusive count: every status other than `KILLED`, `SURVIVED`, `NO_COVERAGE`, and `NON_VIABLE`, per "Interpret every raw status" in [PIT verification](pit.md) |
| `interventions.asks` | self-reported | Times the agent stopped to ask the maintainer |
| `interventions.corrections` | self-reported | Times the user corrected the agent's behavior or output |
| `usage` | harness | Implementer total tokens and cost with its currency, only when the harness reports them |
| `notes` | self-reported | One line of context a later reader needs |

Missing implementer usage stays `null`. The script never estimates cost or combines
currencies. Omitted intervention counts default to zero.

## Limitations

- Gate failures and interventions are self-reported by the delivering agent.
  They are lower bounds when an agent forgets a count.
- Reviewer quality across systems belongs to the review benchmark's own
  leaderboard (part of the contributor's workflow); the ledger only carries each
  run's counts so they survive the run directory.
- Rule findings come only from refactoring-review. Adversarial review findings
  carry no rule identifier, so they count toward review yield, not the ranking.
- A high finding count alone does not select the next mechanical check. Weigh
  it against the cost of a miss and whether the rule is decidable from source;
  the `mechanizable` count records the detector's judgment of the latter.
- Assess escaped defects separately by linking later fixes to the reviewed changes.
