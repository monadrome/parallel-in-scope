# Verify the consumer's promise

Use the application's test framework and an isolated pool where scheduling matters. Prefer a controlled schedule over sleeping and hoping a task has started. Bound all test waits and release blocked fixtures in cleanup even after an assertion fails.

| Change | Exercise | Observe |
|---|---|---|
| Batch declaration (0.7.0 development) | Add an input after `map` and before `runAll()` or `raceK(k)` on the declaring thread. Track submissions and try to run the draft again. | No work starts during declaration. The terminal call sees the updated inputs. Reuse fails. |
| Batch order and limit | Block the first wave with latches. Count submissions at the executor and run tasks in reverse completion order. | The initial submission count stays within the window. Values follow input order. Worker count alone cannot detect an unbounded queue. |
| Failure policy | Start a sibling before causing a known failure. Repeat with independent outputs. | Fail-fast requests cancellation. Under await-all the independent output remains available. Check original cause and distinguish a successful null. |
| Race | Make one replica fail before two successes. Also make the target unreachable. | Winners follow acceptance order. The impossible case reports the deciding outcome. |
| Group | Complete distinct members in opposite orders. Fail one required input. | Reads stay associated with keys. A value-only combine needs all its inputs. |
| Cancellation or exit | Signal worker entry, hold it through cancellation and signal its final resource access separately. | Distinguish the returned outcome from actual exit. Test nested work separately by holding the inner worker past the outer return. A task cancelled before entry exercises a different path. |
| Shared future | Give two groups separate wrappers and cancel one before completing the producer. | The other caller still receives the value. |
| Scope inputs | Give a group a different trace from its saved snapshot. Compare a member with `inheritExcept(TENANT)` to one with `baseContext(saved.without(TENANT))`. | Both omit the tenant. Only the first sees the group's new trace. The combine still sees the tenant. |
| Binding lifetime | Hold a task past the terminal call with and without `revokeBindingsOnClose()`. Save a snapshot before close. | By default reads still work. With revocation, both live reads of a binding owned by the closing scope throw `IllegalStateException`. The saved snapshot still works. |
| Context | Reuse one worker for two requests with different trace IDs and a final probe. | Each sees its own binding. The worker's prior state is restored. |

For timeout fixtures and report assertions read the matching `docs/en/testing/testing-your-code.md`. To evaluate the library itself, the [verification design](https://github.com/monadrome/parallel-in-scope/blob/dev/v0.7.0/docs/en/testing/verification-design.md) explains what the development checks establish and where their evidence ends. Do not infer that a consumer integration passed from the library's own tests.
