- **`Checkpoints$Wait#ended`, `ConditionalsBoundaryMutator`, line 787/index 14 (`>= 0` → `> 0`) — blocking.** This mutant is not equivalent. For `checkAwait(new CountDownLatch(1), 0, NANOSECONDS)` outside a scope, `System.nanoTime()` may equal `callerDeadline` after the first zero-time await returns `false`. The original returns `false`; the mutant retries, and if another thread counts down before that retry, it returns `true`. The record’s “one nanosecond earlier” argument compares different interleavings. **Fix:** classify it as unresolved, add a controllable caller-clock seam and deterministic equality-boundary race test, then rerun PIT and require the mutant to be killed.

Expected mutation-induced liveness failures: **approved**  
Equivalent SURVIVED mutants: **not approved**  
Unreachable SURVIVED mutant: **approved**  
Counts and changed-line disposition completeness: **approved**
