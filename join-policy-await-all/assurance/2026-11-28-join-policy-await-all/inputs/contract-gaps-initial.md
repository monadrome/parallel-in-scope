# Contract gaps

Initial gaps found while freezing `contract.md`; phase five appends findings below.

## Missing cancellation/failure attribution

- G-1: the per-element `CancellationReason` under `cancelOn` is not stated publicly. The scope
  reads `CANCELLED_BY_CALLER`; the elements read `CANCELLED_BY_PARENT_SCOPE` (they are cancelled by
  their scope's token), which only the internal contract describes. C-3 therefore asserts only
  that unfinished elements are `CANCELLED`.
- G-2: the `source()` of a scope-level `DEADLINE_EXCEEDED` or `CANCELLED_BY_CALLER` reason
  (scope name or member name) is not stated publicly.

## Missing concurrency interleavings or visibility guarantees

- G-3: the public API cannot force two `FAIL_FAST` element failures inside the cascade window
  (C-7 uncertainty); the deterministic evidence for C-7 is under `AWAIT_ALL`.
- G-4: whether a combine already running when a deadline fires is interrupted is the general
  combine contract, not part of this change.

## Missing lifecycle boundaries

- G-5: the user guide does not say whether `executionExitConfirmed()` can be false after an
  `AWAIT_ALL` scope returns; it follows the general rule (cancelled members may still be unwinding).
