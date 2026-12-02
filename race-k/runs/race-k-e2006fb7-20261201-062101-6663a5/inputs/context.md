# Review context: feat/race-k, round 6

Range: ea580435..e2006fb7. Implementer: claude-opus-5.5 (Claude). Do NOT read verification/contract-tests/.
Round-5 findings C01 (undocumented wait-graph edge) and C02 (fail-open freeze gate) are what
this commit addresses; earlier rounds are settled.

Attack surfaces: the documentation now lists raceK as an executor-wait admission point
(design/task-graph.md, ParRuntime Javadoc, docs/en|zh/reference/diagnostics.md): accurate and
consistent? Does the hardened gate fail closed? Do the new RequestCancellationTest and
BatchInputSnapshotTest cases assert contract behavior (k validated against the frozen snapshot,
admitted token released, cancelOn link severed) and are they deterministic?
