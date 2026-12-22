# ADR 0015: blocking-queues moves out of this repository

- Status: Superseded
- Date: 2026-11-15
- Decision scope: the source ownership and version cadence of `io.github.monadrome:blocking-queues`
- Stability: stable
- Category: non-core
- Supersedes: the same-repository reactor and version-synchronization parts of
  [ADR 0013](0013-standalone-blocking-queues-artifact.md) and the queue test location in
  [ADR 0001](0001-layered-cartesian-concurrency-testing.md)
- Superseded by: [current rule](../core/AGENTS.md#queue-boundary) and earlier partial changes in [ADR 0018](0018-executor-owned-queue-admission.md) (core adapter and dependency)

## Context

ADR 0013 split the general-purpose blocking queues into a standalone artifact, but their sources
stayed in this repository's Maven reactor, sharing core's version number. Since then the queues
gained their own repository, [monadrome/blocking-queues](https://github.com/monadrome/blocking-queues),
and released a `0.1.0` final version to Central from it; that release's sources are byte-identical
to this repository's module. Maintaining the same queue sources in two repositories creates two
sources of truth: every change to this repository's module has to be hand-synced to the standalone
repository, and the reactor's `0.5.0-SNAPSHOT` version line has already diverged from the
standalone repository's `0.1.x` line.

## Decision

- Delete this repository's `blocking-queues/` module; the queue sources, tests, contract
  (`design/draining-queue-contract.md`), and release process belong solely to
  [monadrome/blocking-queues](https://github.com/monadrome/blocking-queues).
- Core no longer ships an adapter or consumes the artifact ([ADR 0018](0018-executor-owned-queue-admission.md)).
  The standalone artifact retains its coordinates and package.

## Alternatives Considered

- Keeping the reactor module until the 0.5.0 release: two sources of truth keep coexisting, and
  module changes still need two-way synchronization.
- Core depending on the `0.5.0-SNAPSHOT` snapshot: couples core's build to the snapshot
  repository; the `0.1.0` final release's sources are identical to the module, so there is no
  reason to introduce a snapshot dependency.

## Consequences

Positive: the queues return to a single source of truth; this repository's build, CI, and review
scope no longer carry queue code; each artifact releases at its own cadence.

Costs: `mvn test` no longer runs the queue tests (they run in the standalone repository).
this repository's documentation links to the queue contract
become cross-repository absolute links.

## History

On 2026-12-18, ADR 0018 replaced the original decision to pin the queue dependency in
the parent POM and retain the adapter in core.
